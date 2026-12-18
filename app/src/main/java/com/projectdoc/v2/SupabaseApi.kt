package com.projectdoc.v2

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.net.URLEncoder
import java.util.concurrent.TimeUnit

data class DocProfile(val id: String, val username: String, val displayName: String, val role: String, val active: Boolean)
data class SchoolAssignment(
    val id: String, val schoolCatalogId: Long, val project: String, val lot: String,
    val region: String, val division: String, val schoolId: String, val schoolName: String, val type: String
)
data class SchoolOption(val id: Long, val project: String, val lot: String, val region: String, val division: String, val sid: String, val name: String)
data class AdminFile(val id:String,val category:String,val fileName:String,val mimeType:String,val driveUrl:String,val reviewStatus:String,val submittedAt:String,val project:String,val lot:String,val schoolId:String,val schoolName:String,val region:String,val division:String,val uploader:String)
data class AdminAssignment(val id:String,val profileId:String,val displayName:String,val username:String,val role:String,val type:String,val project:String,val lot:String,val region:String,val division:String,val schoolId:String,val schoolName:String)
data class RemoteSubmission(val id:String,val assignmentId:String,val schoolCatalogId:Long,val assignmentType:String,val task:String,val fileName:String,val mimeType:String,val driveFileId:String,val driveUrl:String,val folderId:String,val folderPath:String,val localUri:String,val deletedAt:String)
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
                    obj.optString("message").ifBlank { obj.optString("error_description") }.ifBlank { obj.optString("error") }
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

    suspend fun refreshSession(refreshToken: String): JSONObject {
        return JSONObject(execute(request("/auth/v1/token?grant_type=refresh_token", method = "POST",
            body = JSONObject().put("refresh_token", refreshToken).toString())))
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

    suspend fun personnel(token: String): List<DocProfile> {
        val array = JSONArray(execute(request("/rest/v1/profiles?select=id,username,display_name,role,is_active&order=display_name.asc", token)))
        return buildList {
            for (i in 0 until array.length()) {
                val p = array.getJSONObject(i)
                add(DocProfile(p.optString("id"), p.optString("username"), p.optString("display_name"), p.optString("role"), p.optBoolean("is_active")))
            }
        }
    }

    suspend fun catalogValues(token:String, column:String, project:String="", lot:String="", region:String=""):List<String> {
        require(column in setOf("project_name","lot_name","region","division")) { "Unsupported school catalog field." }
        val values=linkedSetOf<String>()
        var offset=0
        while(offset<30000) {
            val params=mutableListOf("select=$column","limit=1000","offset=$offset","order=$column.asc")
            if(project.isNotBlank()) params += "project_name=eq.${URLEncoder.encode(project,"UTF-8")}"
            if(lot.isNotBlank()) params += "lot_name=eq.${URLEncoder.encode(lot,"UTF-8")}"
            if(region.isNotBlank()) params += "region=eq.${URLEncoder.encode(region,"UTF-8")}"
            val rows=JSONArray(execute(request("/rest/v1/school_catalog?${params.joinToString("&")}",token)))
            for(i in 0 until rows.length()) rows.optJSONObject(i)?.optString(column)?.trim()?.takeIf{it.isNotBlank()}?.let{values.add(it)}
            if(rows.length()<1000) break
            offset+=1000
        }
        return values.sortedWith(String.CASE_INSENSITIVE_ORDER)
    }

    suspend fun searchSchools(token: String, search: String, project: String, lot: String, region: String, division: String, offset:Int=0): List<SchoolOption> {
        val params = mutableListOf("select=id,project_name,lot_name,region,division,school_id,school_name", "limit=100", "offset=$offset", "order=school_name.asc")
        if (project.isNotBlank()) params += "project_name=eq.${URLEncoder.encode(project, "UTF-8")}"
        if (lot.isNotBlank()) params += "lot_name=eq.${URLEncoder.encode(lot, "UTF-8")}"
        if (region.isNotBlank()) params += "region=eq.${URLEncoder.encode(region, "UTF-8")}"
        if (division.isNotBlank()) params += "division=eq.${URLEncoder.encode(division, "UTF-8")}"
        if (search.isNotBlank()) {
            val safe = search.replace(",", " ").trim()
            params += "or=(school_id.ilike.*${URLEncoder.encode(safe, "UTF-8")}*,school_name.ilike.*${URLEncoder.encode(safe, "UTF-8")}*)"
        }
        val array = JSONArray(execute(request("/rest/v1/school_catalog?${params.joinToString("&")}", token)))
        return buildList {
            for (i in 0 until array.length()) {
                val s = array.getJSONObject(i)
                add(SchoolOption(s.optLong("id"), s.optString("project_name"), s.optString("lot_name"), s.optString("region"),
                    s.optString("division"), s.optString("school_id"), s.optString("school_name")))
            }
        }
    }

    suspend fun submissions(token:String,profileId:String):List<RemoteSubmission> {
        // RLS limits this response to the admin, uploader, or current active assignees
        // for the same school and task. Do not filter by uploaded_by: work follows
        // the school when it is reassigned and follows the account across devices.
        val path="/rest/v1/submissions?select=id,assignment_id,school_catalog_id,assignment_type,category,file_name,mime_type,drive_file_id,drive_web_url,drive_folder_id,drive_folder_path,local_uri,deleted_at&order=submitted_at.desc&limit=1000"
        val rows=JSONArray(execute(request(path,token)))
        return buildList {
            for(i in 0 until rows.length()) {
                val row=rows.getJSONObject(i)
                add(RemoteSubmission(row.optString("id"),row.optString("assignment_id"),row.optLong("school_catalog_id"),
                    row.optString("assignment_type"),row.optString("category"),row.optString("file_name"),row.optString("mime_type"),row.optString("drive_file_id"),
                    row.optString("drive_web_url"),row.optString("drive_folder_id"),row.optString("drive_folder_path"),
                    row.optString("local_uri"),if (row.isNull("deleted_at")) "" else row.optString("deleted_at")))
            }
        }
    }

    suspend fun adminAssignments(token: String): List<AdminAssignment> {
        val path="/rest/v1/assignments?select=id,assigned_to,assignment_type,profiles!assignments_assigned_to_fkey(display_name,username,role),school_catalog(project_name,lot_name,region,division,school_id,school_name)&is_active=eq.true&order=created_at.desc&limit=500"
        val rows=JSONArray(execute(request(path,token)))
        return buildList {
            for(i in 0 until rows.length()) {
                val row=rows.getJSONObject(i)
                val person=row.optJSONObject("profiles") ?: JSONObject()
                val school=row.optJSONObject("school_catalog") ?: JSONObject()
                add(AdminAssignment(row.optString("id"),row.optString("assigned_to"),person.optString("display_name"),
                    person.optString("username"),person.optString("role"),row.optString("assignment_type"),
                    school.optString("project_name"),school.optString("lot_name"),school.optString("region"),
                    school.optString("division"),school.optString("school_id"),school.optString("school_name")))
            }
        }
    }

    suspend fun adminFiles(token: String): List<AdminFile> {
        // Resolve evidence to the school_catalog row directly. Do not depend on the
        // original assignment embed: submissions belong to the school/task even when
        // the assignment is later reassigned to another personnel account.
        val path="/rest/v1/submissions?select=id,school_catalog_id,assignment_type,category,file_name,mime_type,drive_web_url,review_status,submitted_at,profiles!submissions_uploaded_by_fkey(display_name,username),school_catalog(project_name,lot_name,region,division,school_id,school_name)&deleted_at=is.null&drive_file_id=not.is.null&order=submitted_at.desc&limit=1000"
        val rows=JSONArray(execute(request(path,token)))
        return buildList {
            for(i in 0 until rows.length()) {
                val row=rows.getJSONObject(i)
                val school=row.optJSONObject("school_catalog") ?: JSONObject()
                val uploader=row.optJSONObject("profiles") ?: JSONObject()
                add(AdminFile(row.optString("id"),row.optString("category"),row.optString("file_name"),row.optString("mime_type"),
                    row.optString("drive_web_url"),row.optString("review_status"),row.optString("submitted_at"),
                    school.optString("project_name"),school.optString("lot_name"),school.optString("school_id"),
                    school.optString("school_name"),school.optString("region"),school.optString("division"),
                    uploader.optString("display_name",uploader.optString("username"))))
            }
        }
    }

    suspend fun reviewFile(token:String,id:String,status:String,note:String="") {
        execute(request("/rest/v1/submissions?id=eq.$id",token,"PATCH",
            JSONObject().put("review_status",status).put("review_note",note).toString()))
    }

    suspend fun adminAction(token: String, action: JSONObject): JSONObject {
        val kind = action.optString("action")
        when (kind) {
            "create_personnel" -> {
                val body = JSONObject().put("display_name", action.optString("full_name"))
                    .put("username", action.optString("username")).put("password", action.optString("password"))
                    .put("role", action.optString("role"))
                return JSONObject(execute(request("/functions/v1/create-field-user", token, "POST", body.toString())))
            }
            "set_active" -> {
                val id = action.optString("profile_id")
                val body = JSONObject().put("user_id",id).put("action",if(action.optBoolean("is_active"))"reactivate" else "deactivate")
                return JSONObject(execute(request("/functions/v1/manage-field-user",token,"POST",body.toString())))
            }
            "remove_account" -> {
                val id = action.optString("profile_id")
                val body = JSONObject().put("user_id",id).put("action","deactivate")
                val result = JSONObject(execute(request("/functions/v1/manage-field-user",token,"POST",body.toString())))
                execute(request("/rest/v1/assignments?assigned_to=eq.$id", token, "PATCH", JSONObject().put("is_active", false).toString()))
                return result.put("preserved_submissions", true)
            }
            "update_credentials" -> {
                val body=JSONObject().put("user_id",action.optString("profile_id"))
                    .put("action","update_credentials").put("username",action.optString("username"))
                    .put("password",action.optString("password"))
                return JSONObject(execute(request("/functions/v1/manage-field-user",token,"POST",body.toString())))
            }
            "remove_assignments" -> {
                val assignmentId = action.optString("assignment_id")
                val id = action.optString("profile_id")
                val school = action.optLong("school_catalog_id", 0L)
                val path = if (assignmentId.isNotBlank()) "/rest/v1/assignments?id=eq.$assignmentId"
                    else "/rest/v1/assignments?assigned_to=eq.$id" + if (school > 0) "&school_catalog_id=eq.$school" else ""
                execute(request(path, token, "PATCH", JSONObject().put("is_active", false).toString()))
                return JSONObject().put("success", true)
            }
            "assign_schools" -> {
                val ids = action.optJSONArray("profile_ids") ?: JSONArray()
                val schoolIds = action.optJSONArray("school_catalog_ids") ?: JSONArray()
                if (ids.length() == 0 || schoolIds.length() == 0) throw IllegalArgumentException("Select personnel and schools first.")
                val people = personnel(token).associateBy { it.id }
                val actor = JSONObject(execute(request("/auth/v1/user", token))).optString("id")
                val schoolValues = (0 until schoolIds.length()).map { schoolIds.getLong(it) }
                val profileValues = (0 until ids.length()).map { ids.getString(it) }
                val schoolFilter = schoolValues.joinToString(",")
                val peopleFilter = profileValues.joinToString(",")
                val existing = JSONArray(execute(request(
                    "/rest/v1/assignments?select=id,school_catalog_id,assigned_to,assignment_type,is_active&assigned_to=in.($peopleFilter)&school_catalog_id=in.($schoolFilter)",
                    token
                )))
                val existingByKey = mutableMapOf<String, Pair<String, Boolean>>()
                for (i in 0 until existing.length()) {
                    val row = existing.getJSONObject(i)
                    val key = "${row.optLong("school_catalog_id")}:${row.optString("assigned_to")}:${row.optString("assignment_type")}"
                    existingByKey[key] = row.optString("id") to row.optBoolean("is_active")
                }
                val rows = JSONArray()
                var reactivated = 0
                for (id in profileValues) {
                    val person = people[id] ?: continue
                    if (!person.active || person.role == "admin") continue
                    val types = when (person.role) { "field" -> listOf("coverage", "scanner"); "coverage" -> listOf("coverage"); "scanner" -> listOf("scanner"); else -> emptyList() }
                    for (schoolId in schoolValues) for (type in types) {
                        val key = "$schoolId:$id:$type"
                        val old = existingByKey[key]
                        if (old == null) rows.put(JSONObject()
                            .put("school_catalog_id", schoolId).put("assigned_to", id)
                            .put("assignment_type", type).put("assigned_by", actor).put("is_active", true))
                        else if (!old.second) {
                            execute(request("/rest/v1/assignments?id=eq.${old.first}", token, "PATCH", JSONObject().put("is_active", true).put("assigned_by", actor).toString()))
                            reactivated++
                        }
                    }
                }
                if (rows.length() > 0) execute(request("/rest/v1/assignments", token, "POST", rows.toString()))
                return JSONObject().put("success", true).put("assignments_created", rows.length()).put("reactivated", reactivated)
            }
        }
        throw IllegalArgumentException("Unsupported administrator action.")
    }

    suspend fun adminOverview(token: String): JSONObject {
        val profiles = JSONArray(execute(request("/rest/v1/profiles?select=id&is_active=eq.true&role=neq.admin", token)))
        val assignments = JSONArray(execute(request("/rest/v1/assignments?select=id,school_catalog_id,school_catalog(project_name,lot_name)&is_active=eq.true", token)))
        val submissions = JSONArray(execute(request("/rest/v1/submissions?select=id,drive_file_id,review_status,sync_status&deleted_at=is.null", token)))
        val uniqueSchools = mutableSetOf<Long>()
        val uniqueLots = mutableSetOf<String>()
        for (i in 0 until assignments.length()) {
            val row = assignments.getJSONObject(i)
            uniqueSchools += row.optLong("school_catalog_id")
            row.optJSONObject("school_catalog")?.let { school -> val project=school.optString("project_name"); val lot=school.optString("lot_name"); if(lot.isNotBlank()) uniqueLots += "$project|$lot" }
        }
        var uploaded=0
        var pendingReview=0
        var failed=0
        for(i in 0 until submissions.length()) {
            val row=submissions.getJSONObject(i)
            if(row.optString("drive_file_id").isNotBlank()) uploaded++
            if(row.optString("drive_file_id").isNotBlank() && row.optString("review_status")=="Pending Review") pendingReview++
            if(row.optString("sync_status")=="failed" || row.optString("review_status")=="Upload Failed") failed++
        }
        return JSONObject().put("personnel", profiles.length()).put("assignments", assignments.length())
            .put("schools", uniqueSchools.size).put("lots", uniqueLots.size).put("uploaded", uploaded)
            .put("pending_review",pendingReview).put("failed",failed)
    }

    fun profileJson(profile: DocProfile): String = JSONObject().put("id", profile.id).put("username", profile.username)
        .put("display_name", profile.displayName).put("role", profile.role).put("is_active", profile.active).toString()

    fun parseProfile(raw: String): DocProfile? = runCatching {
        val o = JSONObject(raw)
        DocProfile(o.getString("id"), o.getString("username"), o.getString("display_name"), o.getString("role"), o.optBoolean("is_active", true))
    }.getOrNull()
}
