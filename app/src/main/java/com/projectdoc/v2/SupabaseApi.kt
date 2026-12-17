package com.projectdoc.v2

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.TimeUnit

data class DocProfile(val id: String, val username: String, val displayName: String, val role: String, val active: Boolean)
data class SchoolAssignment(
    val id: String, val schoolCatalogId: Long, val project: String, val lot: String,
    val region: String, val division: String, val schoolId: String, val schoolName: String, val type: String
)
data class LoginResult(val accessToken: String, val refreshToken: String, val profile: DocProfile)

object SupabaseApi {
    private val client = OkHttpClient.Builder().connectTimeout(15, TimeUnit.SECONDS).readTimeout(25, TimeUnit.SECONDS).build()
    private val jsonType = "application/json; charset=utf-8".toMediaType()
    private val base get() = BuildConfig.SUPABASE_URL.trimEnd('/')
    private val key get() = BuildConfig.SUPABASE_PUBLISHABLE_KEY

    private fun request(path: String, token: String? = null, method: String = "GET", body: String? = null): Request {
        val builder = Request.Builder().url("$base$path").addHeader("apikey", key).addHeader("Accept", "application/json")
        builder.addHeader("Authorization", "Bearer ${token ?: key}")
        when (method) {
            "POST" -> builder.post((body ?: "{}").toRequestBody(jsonType))
            "PATCH" -> builder.patch((body ?: "{}").toRequestBody(jsonType))
            "DELETE" -> builder.delete((body ?: "").toRequestBody(jsonType))
            else -> builder.get()
        }
        return builder.build()
    }

    private suspend fun execute(req: Request): String = withContext(Dispatchers.IO) {
        client.newCall(req).execute().use { response ->
            val content = response.body?.string().orEmpty()
            if (!response.isSuccessful) {
                val message = runCatching {
                    val obj = JSONObject(content)
                    obj.optString("message").ifBlank { obj.optString("error_description") }
                }.getOrDefault("")
                throw IllegalStateException(message.ifBlank { "Server request failed (${response.code})." })
            }
            content
        }
    }

    suspend fun login(username: String, password: String): LoginResult {
        val result = JSONObject(execute(request("/functions/v1/projectdoc-login", method = "POST",
            body = JSONObject().put("username", username.trim()).put("password", password).toString())))
        val p = result.getJSONObject("profile")
        return LoginResult(result.getString("access_token"), result.optString("refresh_token"),
            DocProfile(p.getString("id"), p.optString("username", username), p.optString("display_name", username),
                p.optString("role", "coverage"), p.optBoolean("is_active", true)))
    }

    suspend fun assignments(token: String, profileId: String): List<SchoolAssignment> {
        val path = "/rest/v1/assignments?select=id,school_catalog_id,assignment_type,school_catalog(project_name,lot_name,region,division,school_id,school_name)&assigned_to=eq.$profileId&is_active=eq.true&order=created_at.desc"
        val array = JSONArray(execute(request(path, token)))
        return buildList {
            for (i in 0 until array.length()) {
                val row = array.getJSONObject(i)
                val school = row.optJSONObject("school_catalog") ?: JSONObject()
                add(SchoolAssignment(row.optString("id"), row.optLong("school_catalog_id"),
                    school.optString("project_name"), school.optString("lot_name"), school.optString("region"),
                    school.optString("division"), school.optString("school_id"), school.optString("school_name"),
                    row.optString("assignment_type")))
            }
        }
    }

    suspend fun adminAction(token: String, action: JSONObject): JSONObject =
        JSONObject(execute(request("/functions/v1/projectdoc-admin", token, "POST", action.toString())))

    suspend fun adminOverview(token: String): JSONObject {
        val profiles = JSONArray(execute(request("/rest/v1/profiles?select=id&is_active=eq.true", token)))
        val assignments = JSONArray(execute(request("/rest/v1/assignments?select=id,school_catalog_id&is_active=eq.true", token)))
        val submissions = JSONArray(execute(request("/rest/v1/submissions?select=id&drive_file_id=not.is.null", token)))
        return JSONObject().put("personnel", profiles.length()).put("assignments", assignments.length()).put("uploaded", submissions.length())
    }

    fun profileJson(profile: DocProfile): String = JSONObject().put("id", profile.id).put("username", profile.username)
        .put("display_name", profile.displayName).put("role", profile.role).put("is_active", profile.active).toString()

    fun parseProfile(raw: String): DocProfile? = runCatching {
        val o = JSONObject(raw)
        DocProfile(o.getString("id"), o.getString("username"), o.getString("display_name"), o.getString("role"), o.optBoolean("is_active", true))
    }.getOrNull()
}
