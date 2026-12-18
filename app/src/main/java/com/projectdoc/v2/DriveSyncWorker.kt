package com.projectdoc.v2

import android.content.Context
import android.net.Uri
import com.google.android.gms.auth.api.identity.AuthorizationRequest
import com.google.android.gms.auth.api.identity.Identity
import com.google.android.gms.common.api.Scope
import com.google.android.gms.tasks.Tasks
import android.util.Log
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.URLEncoder
import java.util.UUID
import java.util.concurrent.TimeUnit

object ProjectDocQueueLock { val lock = Any() }

class DriveSyncWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    private val http = OkHttpClient.Builder().connectTimeout(25, TimeUnit.SECONDS).readTimeout(90, TimeUnit.SECONDS).build()
    private val jsonType = "application/json; charset=utf-8".toMediaType()
    private val prefs = applicationContext.getSharedPreferences("projectdoc_v2", Context.MODE_PRIVATE)

    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        try {
            normalizeTaskQueues()
            val queue = synchronized(ProjectDocQueueLock.lock) { JSONArray(prefs.getString("pending_files", "[]")) }
            val deletes = synchronized(ProjectDocQueueLock.lock) { JSONArray(prefs.getString("delete_queue", "[]")) }
            val snapshotUris=(0 until queue.length()).map { queue.getJSONObject(it).optString("local_uri") }.toSet()
            val snapshotDeleteKeys=(0 until deletes.length()).map { deletes.getJSONObject(it).let { row -> "${row.optString("drive_file_id")}|${row.optString("submission_id")}" } }.toSet()
            if (queue.length() == 0 && deletes.length() == 0) return@withContext Result.success()
            // Reacquire a short-lived Drive token through the modern AuthorizationClient.
            // Previously granted scopes are returned without another consent screen.
            val authorizationRequest = AuthorizationRequest.builder()
                .setRequestedScopes(listOf(Scope("https://www.googleapis.com/auth/drive")))
                .build()
            val authorization = Tasks.await(
                Identity.getAuthorizationClient(applicationContext).authorize(authorizationRequest)
            )
            if (authorization.hasResolution()) {
                // A worker cannot display Google's consent UI. Ask the user to reconnect
                // Drive from the app, where the PendingIntent can be presented safely.
                prefs.edit().putBoolean("drive_authorization_required", true).apply()
                Log.w("ProjectDocDrive", "Drive authorization requires user interaction; waiting for reconnect.")
                return@withContext Result.failure()
            }
            val googleToken = authorization.accessToken
                ?.takeIf { it.isNotBlank() }
                ?: return@withContext Result.retry()
            prefs.edit().putBoolean("drive_authorization_required", false).apply()
            var supabaseToken = prefs.getString("access_token", "").orEmpty()
            if (supabaseToken.isBlank()) return@withContext Result.retry()
            supabaseToken = refreshSupabaseToken(supabaseToken)

            var failed = false
            val remainingDeletes = JSONArray()
            for (i in 0 until deletes.length()) {
                val item = deletes.getJSONObject(i)
                try {
                    val fileId = item.optString("drive_file_id")
                    if (fileId.isNotBlank()) deleteDriveFile(fileId, googleToken)
                    val submissionId = item.optString("submission_id")
                    if (submissionId.isNotBlank()) markSubmissionDeleted(submissionId, supabaseToken)
                } catch (_: Exception) {
                    failed = true
                    remainingDeletes.put(item)
                }
            }
            synchronized(ProjectDocQueueLock.lock) {
                val current=JSONArray(prefs.getString("delete_queue","[]"))
                val currentKeys=(0 until current.length()).map { current.getJSONObject(it).let { row -> "${row.optString("drive_file_id")}|${row.optString("submission_id")}" } }.toSet()
                val merged=JSONArray()
                for(i in 0 until remainingDeletes.length()) {
                    val row=remainingDeletes.getJSONObject(i)
                    val key="${row.optString("drive_file_id")}|${row.optString("submission_id")}"
                    if(key in currentKeys) merged.put(row)
                }
                for(i in 0 until current.length()) {
                    val row=current.getJSONObject(i)
                    val key="${row.optString("drive_file_id")}|${row.optString("submission_id")}"
                    if(key !in snapshotDeleteKeys) merged.put(row)
                }
                prefs.edit().putString("delete_queue",merged.toString()).commit()
            }

            val remaining = JSONArray()
            for (i in 0 until queue.length()) {
                val item = queue.getJSONObject(i)
                try {
                    val localUri = item.optString("local_uri")
                    val bytes = if (localUri.startsWith("content://")) {
                        applicationContext.contentResolver.openInputStream(Uri.parse(localUri))?.use { it.readBytes() }
                            ?: throw IllegalStateException("Local file is missing.")
                    } else File(localUri).takeIf { it.exists() }?.readBytes() ?: throw IllegalStateException("Local file is missing.")
                    if (bytes.size > 9_900_000) throw IllegalStateException("File exceeds the 9.9 MB limit.")

                    var driveFileId = item.optString("drive_file_id")
                    var driveUrl = item.optString("drive_web_url")
                    var folderId = item.optString("drive_folder_id")
                    var folderPath = item.optString("drive_folder_path")
                    val taskName = item.optString("task")
                    val submissionKey = item.optString("submission_key").ifBlank {
                        // Match MainActivity.addPending so a recapture queued while this
                        // worker is running shares the exact same task identity.
                        if (taskName.equals("Others", true)) {
                            val identity = "${item.optLong("school_catalog_id")}:Others:${item.optString("file_name")}:${item.optLong("created_at")}"
                            java.security.MessageDigest.getInstance("SHA-256").digest(identity.toByteArray())
                                .joinToString("") { byte -> "%02x".format(byte) }
                        } else "${item.optLong("school_catalog_id")}:${item.optString("project").lowercase()}:${item.optString("lot").lowercase()}:${taskName.lowercase()}"
                    }
                    item.put("submission_key", submissionKey)

                    // All file types are stored directly inside the school folder.
                    // Never create separate task subfolders.
                    if (folderId.isBlank()) {
                        val segments = listOf(
                            item.optString("project"), item.optString("lot"), item.optString("region"),
                            item.optString("division"),
                            "${item.optString("project")}_${item.optString("school_id")}_${item.optString("school_name")}"
                        ).map { it.ifBlank { "Uncategorized" } }
                        var parent = BuildConfig.DRIVE_ROOT_FOLDER_ID
                        val path = mutableListOf("ProjectDocV2")
                        for (segment in segments) { parent = findOrCreateFolder(parent, segment, googleToken); path += segment }
                        folderId = parent
                        folderPath = path.joinToString("/")
                    }

                    if (driveFileId.isBlank()) {
                        // Recover a file created by a previous interrupted attempt before
                        // creating anything new. This prevents duplicate Drive files.
                        driveFileId = findBySubmissionKey(folderId, submissionKey, googleToken).orEmpty()
                    }
                    val uploaded = if (driveFileId.isBlank()) {
                        upload(folderId, item.optString("file_name"), item.optString("mime_type"), bytes, googleToken, submissionKey)
                    } else {
                        updateDriveFile(driveFileId, item.optString("mime_type"), bytes, googleToken)
                    }
                    if (driveFileId.isBlank()) driveFileId = uploaded.optString("id")
                    if (driveFileId.isBlank()) throw IllegalStateException("Drive did not return a file ID.")
                    driveUrl = uploaded.optString("webViewLink", driveUrl)
                    item.put("drive_file_id", driveFileId).put("drive_web_url", driveUrl)
                        .put("drive_folder_id", folderId).put("drive_folder_path", folderPath)

                    // Checkpoint the Drive identity by submission key, not by local URI:
                    // a recapture may replace the local file while this worker is running.
                    synchronized(ProjectDocQueueLock.lock) {
                        val latest = JSONArray(prefs.getString("pending_files", "[]"))
                        val checkpoint = JSONArray()
                        for (j in 0 until latest.length()) {
                            val current = latest.getJSONObject(j)
                            val matches = current.optString("submission_key") == submissionKey ||
                                (current.optString("submission_key").isBlank() && current.optString("local_uri") == localUri)
                            if (matches) {
                                current.put("submission_key", submissionKey)
                                current.put("drive_file_id", driveFileId).put("drive_web_url", driveUrl)
                                current.put("drive_folder_id", folderId).put("drive_folder_path", folderPath)
                            }
                            checkpoint.put(current)
                        }
                        prefs.edit().putString("pending_files", checkpoint.toString()).commit()
                    }

                    val now = java.time.Instant.now().toString()
                    val submission = JSONObject()
                        .put("assignment_id", item.getString("assignment_id"))
                        .put("uploaded_by", item.getString("uploaded_by"))
                        .put("school_catalog_id", item.optLong("school_catalog_id"))
                        .put("assignment_type", item.optString("assignment_type").ifBlank { item.optString("type") })
                        .put("category", taskName)
                        .put("file_name", item.getString("file_name"))
                        .put("mime_type", item.optString("mime_type"))
                        .put("drive_file_id", driveFileId).put("drive_web_url", driveUrl)
                        .put("drive_folder_id", folderId).put("drive_folder_path", folderPath)
                        .put("local_uri", localUri).put("file_size_bytes", bytes.size)
                        .put("submitted_at", now)
                        .put("sync_status", "synced").put("updated_at", now)
                    // Prefer the stable Supabase row ID carried by a recapture queue.
                    // Fall back to the Drive ID lookup to recover from interrupted syncs.
                    val existingSubmission = item.optString("submission_id").takeIf { it.isNotBlank() }
                        ?: submissionExists(driveFileId, supabaseToken)
                    val submissionId = existingSubmission ?: insertSubmission(submission, supabaseToken)
                    if (existingSubmission != null) updateSubmission(existingSubmission, submission, supabaseToken)
                    var completedRecord = JSONObject(item.toString())
                    var supersededByRecapture = false
                    val stillQueued = synchronized(ProjectDocQueueLock.lock) {
                        val latest = JSONArray(prefs.getString("pending_files", "[]"))
                        val next = JSONArray()
                        var found = false
                        var sameVersion = false
                        for (j in 0 until latest.length()) {
                            val current = latest.getJSONObject(j)
                            val matches = current.optString("submission_key") == submissionKey ||
                                (current.optString("submission_key").isBlank() && current.optString("local_uri") == localUri)
                            if (matches) {
                                current.put("submission_id", submissionId)
                                current.put("drive_file_id", driveFileId).put("drive_web_url", driveUrl)
                                current.put("drive_folder_id", folderId).put("drive_folder_path", folderPath)
                                found = true
                                if (current.optString("local_uri") == localUri) {
                                    sameVersion = true
                                    completedRecord = JSONObject(current.toString())
                                } else {
                                    // A newer capture replaced the local file while this
                                    // upload was in flight. Keep it pending so the next worker
                                    // overwrites this same Drive ID with the newest bytes.
                                    supersededByRecapture = true
                                }
                            }
                            next.put(current)
                        }
                        prefs.edit().putString("pending_files", next.toString()).commit()
                        if (sameVersion) saveCompleted(completedRecord, submissionId, driveFileId, driveUrl, folderId, folderPath)
                        found
                    }
                    if(!stillQueued) {
                        deleteDriveFile(driveFileId,googleToken)
                        markSubmissionDeleted(submissionId,supabaseToken)
                        continue
                    }
                    if (supersededByRecapture) continue
                } catch (_: Exception) {
                    failed = true
                    remaining.put(item)
                }
            }
            synchronized(ProjectDocQueueLock.lock) {
                val latest=JSONArray(prefs.getString("pending_files","[]"))
                val latestUris=(0 until latest.length()).map { latest.getJSONObject(it).optString("local_uri") }.toSet()
                val merged=JSONArray()
                for(i in 0 until remaining.length()) {
                    val row=remaining.getJSONObject(i)
                    if(row.optString("local_uri") in latestUris) merged.put(row)
                }
                for(i in 0 until latest.length()) {
                    val row=latest.getJSONObject(i)
                    if(row.optString("local_uri") !in snapshotUris) merged.put(row)
                }
                prefs.edit().putString("pending_files",merged.toString()).commit()
            }
            val moreWork=synchronized(ProjectDocQueueLock.lock) {
                JSONArray(prefs.getString("pending_files","[]")).length()>0 ||
                    JSONArray(prefs.getString("delete_queue","[]")).length()>0
            }
            if (failed || remaining.length() > 0 || remainingDeletes.length() > 0 || moreWork) Result.retry() else Result.success()
        } catch (error: Exception) {
            Log.e("ProjectDocDrive", "Drive synchronization failed while obtaining authorization or syncing files", error)
            Result.retry()
        }
    }

    /**
     * Collapse legacy duplicate uploads into one record per school + project + lot + task.
     * "Others" is explicitly multi-file and is never grouped. If the newest record is
     * pending, reuse one prior Drive file ID and queue every extra remote copy for deletion.
     */
    private fun normalizeTaskQueues() = synchronized(ProjectDocQueueLock.lock) {
        val pendingOld = JSONArray(prefs.getString("pending_files", "[]"))
        val completedOld = JSONArray(prefs.getString("completed_files", "[]"))
        val deleteOld = JSONArray(prefs.getString("delete_queue", "[]"))
        val pendingKeep = JSONArray()
        val completedKeep = JSONArray()
        val grouped = linkedMapOf<String, MutableList<Pair<Boolean, JSONObject>>>()

        fun taskKey(row: JSONObject): String? {
            val task = row.optString("task")
            if (task.isBlank() || task.equals("Others", true)) return null
            val school = row.optLong("school_catalog_id")
            if (school <= 0L) return null
            return listOf(
                school.toString(),
                row.optString("project").lowercase(),
                row.optString("lot").lowercase(),
                task.lowercase()
            ).joinToString("|")
        }

        for (i in 0 until pendingOld.length()) {
            val row = pendingOld.optJSONObject(i) ?: continue
            val key = taskKey(row)
            if (key == null) pendingKeep.put(row)
            else grouped.getOrPut(key) { mutableListOf() }.add(true to row)
        }
        for (i in 0 until completedOld.length()) {
            val row = completedOld.optJSONObject(i) ?: continue
            val key = taskKey(row)
            if (key == null) completedKeep.put(row)
            else grouped.getOrPut(key) { mutableListOf() }.add(false to row)
        }

        val retainedDriveIds = mutableSetOf<String>()
        val duplicateDeletes = linkedMapOf<String, JSONObject>()
        for ((_, records) in grouped) {
            val chosenPair = records.maxByOrNull { it.second.optLong("created_at") } ?: continue
            val chosen = chosenPair.second
            val remote = if (chosen.optString("drive_file_id").isNotBlank()) chosen
                else records.map { it.second }
                    .filter { it.optString("drive_file_id").isNotBlank() }
                    .maxByOrNull { it.optLong("created_at") }
            val keepId = remote?.optString("drive_file_id").orEmpty()
            if (keepId.isNotBlank()) retainedDriveIds += keepId

            records.map { it.second }.forEach { row ->
                val driveId = row.optString("drive_file_id")
                if (driveId.isNotBlank() && driveId != keepId) {
                    val submissionId = row.optString("submission_id")
                    val deleteKey = "$driveId|$submissionId"
                    if (!duplicateDeletes.containsKey(deleteKey)) {
                        duplicateDeletes[deleteKey] =
                            JSONObject().put("drive_file_id", driveId).put("submission_id", submissionId)
                    }
                }
            }

            val output = JSONObject(chosen.toString())
            if (remote != null) {
                listOf("submission_id", "drive_file_id", "drive_web_url", "drive_folder_id", "drive_folder_path")
                    .forEach { field ->
                        val value = remote.optString(field)
                        if (value.isNotBlank()) output.put(field, value)
                    }
            }
            if (output.optString("submission_key").isBlank()) {
                output.put(
                    "submission_key",
                    "${output.optLong("school_catalog_id")}:${output.optString("project").lowercase()}:${output.optString("lot").lowercase()}:${output.optString("task").lowercase()}"
                )
            }
            if (chosenPair.first) pendingKeep.put(output) else completedKeep.put(output)
        }

        val deletesKeep = JSONArray()
        val seenDeleteKeys = mutableSetOf<String>()
        for (i in 0 until deleteOld.length()) {
            val row = deleteOld.optJSONObject(i) ?: continue
            val driveId = row.optString("drive_file_id")
            if (driveId.isBlank() || driveId in retainedDriveIds) continue
            val key = "$driveId|${row.optString("submission_id")}"
            if (seenDeleteKeys.add(key)) deletesKeep.put(row)
        }
        duplicateDeletes.forEach { (key, row) ->
            if (seenDeleteKeys.add(key) && row.optString("drive_file_id") !in retainedDriveIds) deletesKeep.put(row)
        }

        prefs.edit()
            .putString("pending_files", pendingKeep.toString())
            .putString("completed_files", completedKeep.toString())
            .putString("delete_queue", deletesKeep.toString())
            .commit()
    }

    private fun refreshSupabaseToken(current: String): String {
        val refresh = prefs.getString("refresh_token", "").orEmpty()
        if (refresh.isBlank()) return current
        val body = JSONObject().put("refresh_token", refresh).toString().toRequestBody(jsonType)
        val request = Request.Builder().url("${BuildConfig.SUPABASE_URL.trimEnd('/')}/auth/v1/token?grant_type=refresh_token")
            .header("apikey", BuildConfig.SUPABASE_PUBLISHABLE_KEY).post(body).build()
        return http.newCall(request).execute().use { response ->
            if (!response.isSuccessful) return@use current
            val data = JSONObject(response.body?.string().orEmpty())
            val access = data.optString("access_token", current)
            prefs.edit().putString("access_token", access).putString("refresh_token", data.optString("refresh_token", refresh)).commit()
            access
        }
    }

    private fun saveCompleted(item: JSONObject, submissionId: String, fileId: String, webUrl: String, folderId: String, folderPath: String) {
        synchronized(ProjectDocQueueLock.lock) {
            val all = JSONArray(prefs.getString("completed_files", "[]"))
            val record = JSONObject(item.toString()).put("submission_id", submissionId).put("drive_file_id", fileId)
                .put("drive_web_url", webUrl).put("drive_folder_id", folderId).put("drive_folder_path", folderPath)
            var replaced = false
            val next = JSONArray()
            for (i in 0 until all.length()) {
                val old = all.getJSONObject(i)
                if (old.optString("drive_file_id") == fileId) { next.put(record); replaced = true } else next.put(old)
            }
            if (!replaced) next.put(record)
            prefs.edit().putString("completed_files", next.toString()).commit()
        }
    }

    private fun findOrCreateFolder(parentId: String, name: String, token: String): String {
        val escaped = name.replace("'", "\\'")
        val query = "'$parentId' in parents and name='$escaped' and mimeType='application/vnd.google-apps.folder' and trashed=false"
        val url = "https://www.googleapis.com/drive/v3/files?q=${URLEncoder.encode(query, "UTF-8")}&fields=files(id,name)&pageSize=10"
        val response = http.newCall(Request.Builder().url(url).header("Authorization", "Bearer $token").get().build()).execute().use {
            val raw = it.body?.string().orEmpty()
            if (!it.isSuccessful) throw IllegalStateException("Drive folder search failed (${it.code}).")
            JSONObject(raw)
        }
        val found = response.optJSONArray("files")
        if (found != null && found.length() > 0) return found.getJSONObject(0).getString("id")
        val metadata = JSONObject().put("name", name).put("mimeType", "application/vnd.google-apps.folder").put("parents", JSONArray().put(parentId))
        val created = http.newCall(Request.Builder().url("https://www.googleapis.com/drive/v3/files?fields=id")
            .header("Authorization", "Bearer $token").post(metadata.toString().toRequestBody(jsonType)).build()).execute().use {
            val raw = it.body?.string().orEmpty()
            if (!it.isSuccessful) throw IllegalStateException("Drive folder creation failed (${it.code}).")
            JSONObject(raw)
        }
        return created.getString("id")
    }

    private fun findBySubmissionKey(parentId: String, submissionKey: String, token: String): String? {
        val escaped = submissionKey.replace("\\", "\\\\").replace("'", "\\'")
        val query = "'$parentId' in parents and appProperties has { key='projectdoc_submission_key' and value='$escaped' } and trashed=false"
        val url = "https://www.googleapis.com/drive/v3/files?q=${URLEncoder.encode(query, "UTF-8")}&fields=files(id,name,webViewLink)&pageSize=5"
        return http.newCall(Request.Builder().url(url).header("Authorization", "Bearer $token").get().build()).execute().use {
            val raw = it.body?.string().orEmpty()
            if (!it.isSuccessful) throw IllegalStateException("Drive idempotency lookup failed (${it.code}).")
            JSONObject(raw).optJSONArray("files")?.optJSONObject(0)?.optString("id")?.takeIf(String::isNotBlank)
        }
    }

    private fun updateDriveFile(fileId: String, mime: String, bytes: ByteArray, token: String): JSONObject {
        val url = "https://www.googleapis.com/upload/drive/v3/files/${URLEncoder.encode(fileId, "UTF-8")}?uploadType=media&fields=id,webViewLink"
        val request = Request.Builder().url(url).header("Authorization", "Bearer $token")
            .patch(bytes.toRequestBody(mime.ifBlank { "application/octet-stream" }.toMediaType())).build()
        return http.newCall(request).execute().use {
            val raw = it.body?.string().orEmpty()
            if (!it.isSuccessful) throw IllegalStateException("Drive file overwrite failed (${it.code}).")
            JSONObject(raw)
        }
    }

    private fun upload(parentId: String, name: String, mime: String, bytes: ByteArray, token: String, submissionKey: String): JSONObject {
        val boundary = "projectdoc-${UUID.randomUUID()}"
        val metadata = JSONObject().put("name", name).put("parents", JSONArray().put(parentId))
            .put("appProperties", JSONObject().put("projectdoc_submission_key", submissionKey))
        val body = ByteArrayOutputStream()
        body.write("--$boundary\r\nContent-Type: application/json; charset=UTF-8\r\n\r\n".toByteArray())
        body.write(metadata.toString().toByteArray())
        body.write("\r\n--$boundary\r\nContent-Type: ${mime.ifBlank { "application/octet-stream" }}\r\n\r\n".toByteArray())
        body.write(bytes)
        body.write("\r\n--$boundary--".toByteArray())
        val type = "multipart/related; boundary=$boundary".toMediaType()
        val request = Request.Builder().url("https://www.googleapis.com/upload/drive/v3/files?uploadType=multipart&fields=id,webViewLink")
            .header("Authorization", "Bearer $token").post(body.toByteArray().toRequestBody(type)).build()
        return http.newCall(request).execute().use {
            val raw = it.body?.string().orEmpty()
            if (!it.isSuccessful) throw IllegalStateException("Drive upload failed (${it.code}).")
            JSONObject(raw)
        }
    }

    private fun submissionExists(fileId: String, token: String): String? {
        val url = "${BuildConfig.SUPABASE_URL.trimEnd('/')}/rest/v1/submissions?select=id&drive_file_id=eq.${URLEncoder.encode(fileId, "UTF-8")}&limit=1"
        val request = Request.Builder().url(url).header("apikey", BuildConfig.SUPABASE_PUBLISHABLE_KEY).header("Authorization", "Bearer $token").get().build()
        return http.newCall(request).execute().use { response ->
            if (!response.isSuccessful) throw IllegalStateException("Unable to verify uploaded file record.")
            val rows = JSONArray(response.body?.string().orEmpty())
            if (rows.length() > 0) rows.getJSONObject(0).optString("id") else null
        }
    }

    private fun updateSubmission(id: String, data: JSONObject, token: String) {
        // Keep the original uploader attribution when another assigned account recaptures.
        val body = JSONObject(data.toString()).apply {
            remove("uploaded_by")
            put("updated_at", java.time.Instant.now().toString())
        }
        val request = Request.Builder()
            .url("${BuildConfig.SUPABASE_URL.trimEnd('/')}/rest/v1/submissions?id=eq.${URLEncoder.encode(id, "UTF-8")}")
            .header("apikey", BuildConfig.SUPABASE_PUBLISHABLE_KEY)
            .header("Authorization", "Bearer $token")
            .header("Content-Type", "application/json")
            .patch(body.toString().toRequestBody(jsonType)).build()
        http.newCall(request).execute().use {
            if (!it.isSuccessful) throw IllegalStateException("Unable to update existing submission record (${it.code}).")
        }
    }

    private fun insertSubmission(data: JSONObject, token: String): String {
        val request = Request.Builder().url("${BuildConfig.SUPABASE_URL.trimEnd('/')}/rest/v1/submissions")
            .header("apikey", BuildConfig.SUPABASE_PUBLISHABLE_KEY).header("Authorization", "Bearer $token")
            .header("Content-Type", "application/json").header("Prefer", "return=representation")
            .post(data.toString().toRequestBody(jsonType)).build()
        return http.newCall(request).execute().use {
            val raw = it.body?.string().orEmpty()
            if (!it.isSuccessful) throw IllegalStateException("Submission record failed (${it.code}): $raw")
            JSONArray(raw).optJSONObject(0)?.optString("id").orEmpty()
        }
    }

    private fun deleteDriveFile(fileId: String, token: String) {
        val request = Request.Builder().url("https://www.googleapis.com/drive/v3/files/${URLEncoder.encode(fileId, "UTF-8")}")
            .header("Authorization", "Bearer $token").delete().build()
        http.newCall(request).execute().use {
            if (!it.isSuccessful && it.code != 404) throw IllegalStateException("Drive delete failed (${it.code}).")
        }
    }

    private fun markSubmissionDeleted(id: String, token: String) {
        val now = java.time.Instant.now().toString()
        val body = JSONObject().put("deleted_at", now).put("sync_status", "deleted").put("updated_at", now)
        val request = Request.Builder().url("${BuildConfig.SUPABASE_URL.trimEnd('/')}/rest/v1/submissions?id=eq.${URLEncoder.encode(id, "UTF-8")}")
            .header("apikey", BuildConfig.SUPABASE_PUBLISHABLE_KEY).header("Authorization", "Bearer $token")
            .header("Content-Type", "application/json").patch(body.toString().toRequestBody(jsonType)).build()
        http.newCall(request).execute().use {
            if (!it.isSuccessful) throw IllegalStateException("Unable to update deleted submission record.")
        }
    }
}
