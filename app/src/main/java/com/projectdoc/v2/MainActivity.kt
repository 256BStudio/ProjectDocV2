package com.projectdoc.v2

import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.RectF
import android.graphics.Paint
import android.graphics.pdf.PdfDocument
import android.graphics.pdf.PdfRenderer
import android.os.ParcelFileDescriptor
import java.io.ByteArrayOutputStream
import android.net.Uri
import android.os.Bundle
import android.os.Build
import android.provider.MediaStore
import android.webkit.WebView
import android.widget.FrameLayout
import android.view.ViewGroup
import android.webkit.WebViewClient
import android.webkit.WebChromeClient
import android.webkit.JavascriptInterface
import android.util.Log
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import androidx.lifecycle.lifecycleScope
import com.google.android.gms.auth.api.identity.AuthorizationRequest
import com.google.android.gms.auth.api.identity.AuthorizationResult
import com.google.android.gms.auth.api.identity.Identity
import com.google.android.gms.common.api.ApiException
import com.google.android.gms.common.api.Scope
import androidx.work.Constraints
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.activity.ComponentActivity
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.documentfile.provider.DocumentFile
import androidx.activity.compose.setContent
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.runtime.*
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.tween
import androidx.compose.ui.Alignment
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.google.mlkit.vision.documentscanner.GmsDocumentScanning
import com.google.mlkit.vision.documentscanner.GmsDocumentScannerOptions
import com.google.mlkit.vision.documentscanner.GmsDocumentScanningResult
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream

private val Navy = Color(0xFF1558D6)
private val DeepNavy = Color(0xFF0B2347)
private val Canvas = Color(0xFFF4F6F8)
private val Red = Color(0xFFC62828)
private val Green = Color(0xFF1B7F46)
private val Ink = Color(0xFF14191F)
private val Muted = Color(0xFF434E5B)

class MainActivity : ComponentActivity() {
    private val prefs by lazy { getSharedPreferences("projectdoc_v2", Context.MODE_PRIVATE) }
    private var resumeCounter by mutableIntStateOf(0)
    private var driveAccount by mutableStateOf("")
    private var localTreeUri: Uri? = null
    private var pendingLocalAction: (() -> Unit)? = null
    private val localFolderPicker = registerForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        if (uri != null) {
            runCatching {
                contentResolver.takePersistableUriPermission(
                    uri,
                    Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
                )
                localTreeUri = uri
                prefs.edit().putString("local_tree_uri", uri.toString()).apply()
                val selected = DocumentFile.fromTreeUri(this, uri)
                    ?: error("The selected phone folder is not available.")
                if (!selected.name.equals("ProjectDocV2", true)) {
                    selected.findFile("ProjectDocV2") ?: selected.createDirectory("ProjectDocV2")
                        ?: error("Cannot create the ProjectDocV2 folder in the selected location.")
                }
                android.widget.Toast.makeText(
                    this,
                    "Phone folder access saved. Project DOC files will be stored in one school folder.",
                    android.widget.Toast.LENGTH_LONG
                ).show()
                val continueAction = pendingLocalAction
                pendingLocalAction = null
                continueAction?.invoke()
            }.onFailure { error ->
                pendingLocalAction = null
                Log.e("ProjectDocStorage", "Unable to grant ProjectDocV2 folder access", error)
                android.widget.Toast.makeText(
                    this,
                    "Folder access failed: ${error.localizedMessage ?: "Please choose the ProjectDocV2 folder again."}",
                    android.widget.Toast.LENGTH_LONG
                ).show()
            }
        } else {
            pendingLocalAction = null
            android.widget.Toast.makeText(
                this,
                "Folder selection cancelled. No file was saved.",
                android.widget.Toast.LENGTH_SHORT
            ).show()
        }
    }

    private fun requestProjectDocFolder(onGranted: () -> Unit) {
        val saved = localTreeUri ?: prefs.getString("local_tree_uri", null)?.let(Uri::parse)
        if (saved != null && runCatching { DocumentFile.fromTreeUri(this, saved) }.getOrNull() != null) {
            localTreeUri = saved
            onGranted()
            return
        }
        pendingLocalAction = onGranted
        android.widget.Toast.makeText(
            this,
            "Choose Phone storage (or its ProjectDocV2 folder) once. Project DOC will create the Project, Lot, Region, Division and School folders inside it.",
            android.widget.Toast.LENGTH_LONG
        ).show()
        localFolderPicker.launch(null)
    }

    private lateinit var projectDocWebView: WebView
    private var webReady = false
    private var webRefreshActive = false
    private var webSyncStatus = "idle"
    private var lastWebSyncAt = 0L
    private var webProfile: DocProfile? = null
    private var webToken: String = ""
    private var webRefreshToken: String = ""
    private var webAssignments: List<SchoolAssignment> = emptyList()
    // Keep live Supabase evidence separate from the offline upload cache so existing
    // school/task submissions appear immediately on every assigned personnel device.
    private var webRemoteSubmissions: List<RemoteSubmission> = emptyList()
    private var webPeople: List<DocProfile> = emptyList()
    private var webAdminFiles: List<AdminFile> = emptyList()
    private var webAdminAssignments: List<AdminAssignment> = emptyList()
    private var webMetrics: JSONObject = JSONObject()
    private val webCatalog = mutableMapOf<String,List<String>>()
    private var photoResult: ((String) -> Unit)? = null
    private var photoGalleryResult: ((Uri) -> Unit)? = null
    private var galleryResult: ((Uri) -> Unit)? = null
    private var pdfResult: ((Uri) -> Unit)? = null
    private val camera = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        if(result.resultCode==RESULT_OK) {
            result.data?.getStringExtra("photo_path")?.let { photoResult?.invoke(it) }
            result.data?.getStringExtra("gallery_uri")?.let { photoGalleryResult?.invoke(Uri.parse(it)) }
        }
    }
    private val gallery = registerForActivityResult(ActivityResultContracts.GetContent()) { it?.let { u -> galleryResult?.invoke(u) } }
    private val manualScanner = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        if (result.resultCode == RESULT_OK) {
            result.data?.getStringExtra("manual_pdf_path")?.let { path -> pdfResult?.invoke(Uri.fromFile(File(path))) }
                ?: android.widget.Toast.makeText(this, "Manual scanner did not create a PDF.", android.widget.Toast.LENGTH_LONG).show()
        } else if (result.resultCode == RESULT_CANCELED) {
            android.widget.Toast.makeText(this, "Scan cancelled. No file was submitted.", android.widget.Toast.LENGTH_SHORT).show()
        }
    }
    private val driveAuthorization = registerForActivityResult(
        ActivityResultContracts.StartIntentSenderForResult()
    ) { result ->
        try {
            // Google Identity's AuthorizationClient returns its result in the intent.
            // Do not gate parsing on Android RESULT_OK: the authorization API's
            // documented flow extracts the AuthorizationResult directly from data.
            val authorization = Identity.getAuthorizationClient(this)
                .getAuthorizationResultFromIntent(result.data)
            completeDriveAuthorization(authorization)
        } catch (error: ApiException) {
            val message = when (error.statusCode) {
                13, 12501 -> "Google Drive permission was cancelled or denied."
                8 -> "Google returned INTERNAL_ERROR (8) while processing the authorization response."
                10 -> "Google reported DEVELOPER_ERROR (10) while processing the authorization response."
                else -> "Google Drive authorization response failed (${error.statusCode}: ${error.status.statusMessage ?: error.localizedMessage})."
            }
            showDriveAuthorizationDiagnostics(
                stage = "getAuthorizationResultFromIntent",
                failureText = message,
                error = error,
                activityResultCode = result.resultCode
            )
        } catch (error: Exception) {
            showDriveAuthorizationDiagnostics(
                stage = "authorization activity result processing",
                failureText = "Unable to complete Google Drive authorization: ${error.localizedMessage ?: "Unknown error"}",
                error = error,
                activityResultCode = result.resultCode
            )
        }
    }

    private fun showDriveAuthorizationDiagnostics(
        stage: String,
        failureText: String,
        error: Throwable,
        activityResultCode: Int? = null
    ) {
        val apiError = error as? ApiException
        val playServicesStatus = com.google.android.gms.common.GoogleApiAvailability
            .getInstance().isGooglePlayServicesAvailable(this)
        val playServicesVersion = runCatching {
            packageManager.getPackageInfo("com.google.android.gms", 0).versionName
        }.getOrNull()
        val diagnostics = buildString {
            appendLine("Project DOC Google Drive diagnostics")
            appendLine("Failure stage: $stage")
            appendLine("App package: $packageName")
            appendLine("Installed APK signing SHA-1: ${installedSigningSha1()}")
            appendLine("Google Play services availability: $playServicesStatus")
            appendLine("Google Play services version: ${playServicesVersion ?: "not detected"}")
            appendLine("Authorization status code: ${apiError?.statusCode ?: "not an ApiException"}")
            appendLine("Authorization status message: ${apiError?.status?.statusMessage ?: "none"}")
            appendLine("Activity result code: ${activityResultCode ?: "not applicable"}")
            appendLine("Exception type: ${error.javaClass.name}")
            appendLine("Exception message: ${error.localizedMessage ?: "none"}")
            appendLine("Requested scope: https://www.googleapis.com/auth/drive")
        }
        Log.e("ProjectDocDrive", diagnostics, error)
        runOnUiThread {
            android.app.AlertDialog.Builder(this)
                .setTitle("Google Drive Connection Failed")
                .setMessage("$failureText\\n\\n$diagnostics")
                .setPositiveButton("Copy Diagnostics") { _, _ ->
                    val clipboard = getSystemService(Context.CLIPBOARD_SERVICE)
                        as android.content.ClipboardManager
                    clipboard.setPrimaryClip(
                        android.content.ClipData.newPlainText(
                            "Project DOC Drive diagnostics",
                            diagnostics
                        )
                    )
                    android.widget.Toast.makeText(
                        this,
                        "Diagnostics copied. Paste them into the support chat.",
                        android.widget.Toast.LENGTH_LONG
                    ).show()
                }
                .setNegativeButton("Close", null)
                .show()
        }
    }

    private fun completeDriveAuthorization(authorization: AuthorizationResult) {
        val accessToken = authorization.accessToken
        if (accessToken.isNullOrBlank()) {
            android.widget.Toast.makeText(
                this,
                "Google did not return a Drive access token. Please reconnect Google Drive.",
                android.widget.Toast.LENGTH_LONG
            ).show()
            return
        }

        // This app needs Drive access only. Do not require OpenID/profile scopes or
        // a separate user-info request just to mark Drive as connected.
        driveAccount = "Google Drive"
        prefs.edit()
            .putString("drive_account", driveAccount)
            .putBoolean("drive_authorization_required", false)
            .apply()
        scheduleDriveSync()
        Log.i("ProjectDocDrive", "Google Drive authorization succeeded; an access token was returned.")
        android.widget.Toast.makeText(
            this,
            "Google Drive connected. Pending files will now sync.",
            android.widget.Toast.LENGTH_LONG
        ).show()
    }

    @Suppress("DEPRECATION")
    private fun installedSigningSha1(): String = runCatching {
        val packageInfo = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            packageManager.getPackageInfo(
                packageName,
                android.content.pm.PackageManager.GET_SIGNING_CERTIFICATES
            )
        } else {
            packageManager.getPackageInfo(
                packageName,
                android.content.pm.PackageManager.GET_SIGNATURES
            )
        }
        val signatures = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            packageInfo.signingInfo?.apkContentsSigners
        } else {
            packageInfo.signatures
        }
        val certificate = signatures?.firstOrNull()?.toByteArray()
            ?: return@runCatching "unavailable"
        java.security.MessageDigest.getInstance("SHA-1")
            .digest(certificate)
            .joinToString(":") { byte -> "%02X".format(byte) }
    }.getOrElse { "unavailable (${it.javaClass.simpleName})" }

    private fun connectDrive() {
        try {
            // Google recommends separating app authentication from API authorization.
            // Project DOC keeps its Supabase username/password login and asks Google
            // only for the Drive permissions needed for file synchronization.
            // Keep this identical to DriveSyncWorker: one API scope only.
            // The full Drive scope is required because Project DOC writes into an
            // existing configured root folder and manages nested school folders.
            val requestedScopes = listOf(
                Scope("https://www.googleapis.com/auth/drive")
            )
            val request = AuthorizationRequest.builder()
                .setRequestedScopes(requestedScopes)
                .build()

            Identity.getAuthorizationClient(this)
                .authorize(request)
                .addOnSuccessListener { authorization ->
                    if (authorization.hasResolution()) {
                        val pendingIntent = authorization.pendingIntent
                        if (pendingIntent == null) {
                            Log.e("ProjectDocDrive", "Authorization requires user consent but returned no PendingIntent")
                            android.widget.Toast.makeText(
                                this,
                                "Google requires additional permission, but no consent screen was returned. Please try again.",
                                android.widget.Toast.LENGTH_LONG
                            ).show()
                        } else {
                            driveAuthorization.launch(
                                IntentSenderRequest.Builder(pendingIntent.intentSender).build()
                            )
                        }
                    } else {
                        completeDriveAuthorization(authorization)
                    }
                }
                .addOnFailureListener { error ->
                    val apiError = error as? ApiException
                    val playServicesStatus = com.google.android.gms.common.GoogleApiAvailability
                        .getInstance().isGooglePlayServicesAvailable(this)
                    val playServicesVersion = runCatching {
                        packageManager.getPackageInfo("com.google.android.gms", 0).versionName
                    }.getOrNull()
                    Log.e(
                        "ProjectDocDrive",
                        "AuthorizationClient.authorize failed; errorClass=${error.javaClass.name}, " +
                            "statusCode=${apiError?.statusCode}, statusMessage=${apiError?.status?.statusMessage}, " +
                            "playServicesStatus=$playServicesStatus, playServicesVersion=$playServicesVersion, " +
                            "packageName=$packageName, requestedScopes=https://www.googleapis.com/auth/drive",
                        error
                    )
                    val failureText = when (apiError?.statusCode) {
                        8 -> "Google returned INTERNAL_ERROR (8) before showing the Drive permission screen."
                        10 -> "Google reported DEVELOPER_ERROR (10). The Android OAuth client configuration must match this installed app."
                        else -> "Google Drive authorization failed" +
                            (apiError?.let { " (${it.statusCode}: ${it.status.statusMessage})" }
                                ?: ": ${error.localizedMessage}")
                    }
                    val diagnostics = buildString {
                        appendLine("Project DOC Google Drive diagnostics")
                        appendLine("App package: $packageName")
                        appendLine("Installed APK signing SHA-1: ${installedSigningSha1()}")
                        appendLine("Google Play services availability: $playServicesStatus")
                        appendLine("Google Play services version: ${playServicesVersion ?: "not detected"}")
                        appendLine("Authorization status code: ${apiError?.statusCode ?: "not an ApiException"}")
                        appendLine("Authorization status message: ${apiError?.status?.statusMessage ?: "none"}")
                        appendLine("Exception type: ${error.javaClass.name}")
                        appendLine("Exception message: ${error.localizedMessage ?: "none"}")
                        appendLine("Requested scope: https://www.googleapis.com/auth/drive")
                    }
                    Log.e("ProjectDocDrive", diagnostics, error)
                    runOnUiThread {
                        android.app.AlertDialog.Builder(this)
                            .setTitle("Google Drive Connection Failed")
                            .setMessage("$failureText\n\n$diagnostics")
                            .setPositiveButton("Copy Diagnostics") { _, _ ->
                                val clipboard = getSystemService(Context.CLIPBOARD_SERVICE)
                                    as android.content.ClipboardManager
                                clipboard.setPrimaryClip(
                                    android.content.ClipData.newPlainText(
                                        "Project DOC Drive diagnostics",
                                        diagnostics
                                    )
                                )
                                android.widget.Toast.makeText(
                                    this,
                                    "Diagnostics copied. Paste them into the support chat.",
                                    android.widget.Toast.LENGTH_LONG
                                ).show()
                            }
                            .setNegativeButton("Close", null)
                            .show()
                    }
                }
        } catch (error: Exception) {
            Log.e("ProjectDocDrive", "Unable to start Google Drive authorization", error)
            android.widget.Toast.makeText(
                this,
                "Unable to start Google Drive authorization: ${error.localizedMessage ?: "Unknown error"}",
                android.widget.Toast.LENGTH_LONG
            ).show()
        }
    }
    private fun scheduleDriveSync() {
        val constraints=Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build()
        val request=OneTimeWorkRequestBuilder<DriveSyncWorker>().setConstraints(constraints).build()
        WorkManager.getInstance(this).enqueueUniqueWork("projectdoc-drive-sync",ExistingWorkPolicy.APPEND_OR_REPLACE,request)
    }
    private val scanner = registerForActivityResult(ActivityResultContracts.StartIntentSenderForResult()) { result ->
        if (result.resultCode == RESULT_OK) {
            GmsDocumentScanningResult.fromActivityResultIntent(result.data)?.pdf?.uri?.let { pdfResult?.invoke(it) }
                ?: android.widget.Toast.makeText(this, "The scanner did not return a PDF. Please scan again.", android.widget.Toast.LENGTH_LONG).show()
        } else if (result.resultCode == RESULT_CANCELED) {
            android.widget.Toast.makeText(this, "Scan cancelled. No file was submitted.", android.widget.Toast.LENGTH_SHORT).show()
        }
    }

    override fun onResume() {
        super.onResume()
        resumeCounter++
        if(prefs.getString("drive_account","").orEmpty().isNotBlank() && !prefs.getBoolean("drive_authorization_required", false)) scheduleDriveSync()
        if (webReady && webProfile != null) lifecycleScope.launch { refreshWebData() }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        driveAccount = prefs.getString("drive_account", "").orEmpty()
        WorkManager.getInstance(this).getWorkInfosForUniqueWorkLiveData("projectdoc-drive-sync").observe(this) { workInfos ->
            resumeCounter++
            val active = workInfos.any {
                it.state == androidx.work.WorkInfo.State.ENQUEUED ||
                    it.state == androidx.work.WorkInfo.State.RUNNING ||
                    it.state == androidx.work.WorkInfo.State.BLOCKED
            }
            if (active) {
                publishDriveSyncState(true, false, "Uploading files to Google Drive…")
            } else {
                when (workInfos.lastOrNull()?.state) {
                    androidx.work.WorkInfo.State.SUCCEEDED ->
                        publishDriveSyncState(false, true, "All queued files were uploaded to Google Drive.")
                    androidx.work.WorkInfo.State.FAILED ->
                        publishDriveSyncState(false, false, "Sync did not finish. Reconnect Google Drive or try again.")
                    androidx.work.WorkInfo.State.CANCELLED ->
                        publishDriveSyncState(false, false, "Sync was cancelled. Your local files are still saved.")
                    else -> Unit
                }
                if (workInfos.isNotEmpty() && webReady && webProfile != null) {
                    lifecycleScope.launch { refreshWebData() }
                }
            }
        }

        // Android 15 enforces edge-to-edge for current target SDKs. The WebView
        // host below consumes system-bar / cutout / keyboard insets before the
        // HTML viewport is laid out, so the reference design stays unobstructed.
        WindowCompat.setDecorFitsSystemWindows(window, false)
        window.statusBarColor = android.graphics.Color.TRANSPARENT
        window.navigationBarColor = android.graphics.Color.TRANSPARENT
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            window.isStatusBarContrastEnforced = false
            window.isNavigationBarContrastEnforced = false
        }
        WindowInsetsControllerCompat(window, window.decorView).apply {
            isAppearanceLightStatusBars = true
            isAppearanceLightNavigationBars = true
        }
        window.setSoftInputMode(android.view.WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)

        webProfile = SupabaseApi.parseProfile(prefs.getString("profile", "").orEmpty())
        lastWebSyncAt = webProfile?.id?.let { prefs.getLong("last_web_sync_at_$it", 0L) } ?: 0L
        webSyncStatus = webProfile?.id?.let { profileId ->
            prefs.getString("last_web_sync_status_$profileId", "idle").orEmpty().ifBlank { "idle" }
        } ?: "idle"
        webToken = prefs.getString("access_token", "").orEmpty()
        webRefreshToken = prefs.getString("refresh_token", "").orEmpty()
        webAssignments = readCachedAssignments()
        restoreCachedWebSnapshot()
        driveAccount = prefs.getString("drive_account", "").orEmpty()
        localTreeUri = prefs.getString("local_tree_uri", null)?.let(Uri::parse)

        mountProjectDocWebView()
    }

    private fun clean(s:String)=s.trim().replace(Regex("[^A-Za-z0-9 ._-]"),"").replace(Regex("\\s+")," ")
    private fun fileBase(s:SchoolAssignment,t:String):String { val category=when(t) { "Delivery Receipt (DR)"->"DR"; "Inspection and Acceptance Report (IAR)"->"IAR"; "Inventory Transfer Report (ITR)"->"ITR"; "Certificate of Complete Delivery (CCD)"->"CCD"; "Package/Item"->"Package Item"; else->t }; return "${clean(category)} ${clean(s.project)}_${clean(s.schoolId)}_${clean(s.schoolName)}" }
    private fun addPending(s:SchoolAssignment,t:String,name:String,mime:String,uri:String) = synchronized(ProjectDocQueueLock.lock) {
        val pendingOld = JSONArray(prefs.getString("pending_files","[]"))
        val completedOld = JSONArray(prefs.getString("completed_files","[]"))
        val deleteQueueOld = JSONArray(prefs.getString("delete_queue","[]"))
        val multipleAllowed = t.equals("Others", true)
        val matchingRows = mutableListOf<JSONObject>()
        val pendingKept = JSONArray()
        val completedKept = JSONArray()
        val deleteQueue = JSONArray()

        fun sameTask(row: JSONObject) =
            row.optLong("school_catalog_id") == s.schoolCatalogId &&
                row.optString("project").equals(s.project, true) &&
                row.optString("lot").equals(s.lot, true) &&
                row.optString("task").equals(t, true)

        fun deleteLocal(raw: String) {
            if (raw.isBlank() || raw == uri) return
            runCatching {
                if (raw.startsWith("content://")) contentResolver.delete(Uri.parse(raw), null, null)
                else File(raw).delete()
            }
        }

        if (!multipleAllowed) {
            for (i in 0 until pendingOld.length()) {
                val row = pendingOld.optJSONObject(i) ?: continue
                if (sameTask(row)) matchingRows += row else pendingKept.put(row)
            }
            for (i in 0 until completedOld.length()) {
                val row = completedOld.optJSONObject(i) ?: continue
                if (sameTask(row)) matchingRows += row else completedKept.put(row)
            }
        } else {
            for (i in 0 until pendingOld.length()) pendingOld.optJSONObject(i)?.let { pendingKept.put(it) }
            for (i in 0 until completedOld.length()) completedOld.optJSONObject(i)?.let { completedKept.put(it) }
        }

        // Reuse the existing Drive file for a recapture. Extra historical copies for
        // this task are queued for cleanup, so the task remains one file in Drive.
        val keepRemote = if (multipleAllowed) null else
            matchingRows.firstOrNull { it.optString("drive_file_id").isNotBlank() }
                ?: matchingRows.firstOrNull { it.optString("submission_id").isNotBlank() }
        val keepDriveId = keepRemote?.optString("drive_file_id").orEmpty()

        matchingRows.forEach { old ->
            deleteLocal(old.optString("local_uri"))
            val oldDriveId = old.optString("drive_file_id")
            if (oldDriveId.isNotBlank() && oldDriveId != keepDriveId) {
                val oldSubmissionId = old.optString("submission_id")
                val alreadyQueued = (0 until deleteQueueOld.length()).any { i ->
                    deleteQueueOld.optJSONObject(i)?.optString("drive_file_id") == oldDriveId
                } || (0 until deleteQueue.length()).any { i ->
                    deleteQueue.optJSONObject(i)?.optString("drive_file_id") == oldDriveId
                }
                if (!alreadyQueued) {
                    deleteQueue.put(JSONObject().put("drive_file_id", oldDriveId)
                        .put("submission_id", oldSubmissionId))
                }
            }
        }

        // If an older build queued deletion during a recapture, cancel that deletion
        // for the one Drive ID being retained and overwritten.
        for (i in 0 until deleteQueueOld.length()) {
            val row = deleteQueueOld.optJSONObject(i) ?: continue
            if (keepDriveId.isNotBlank() && row.optString("drive_file_id") == keepDriveId) continue
            deleteQueue.put(row)
        }

        val newRow = JSONObject()
            .put("assignment_id", s.id)
            .put("uploaded_by", SupabaseApi.parseProfile(prefs.getString("profile","").orEmpty())?.id.orEmpty())
            .put("school_catalog_id", s.schoolCatalogId)
            .put("assignment_type", s.type)
            .put("school_id", s.schoolId).put("school_name", s.schoolName)
            .put("project", s.project).put("lot", s.lot)
            .put("region", s.region).put("division", s.division)
            .put("task", t).put("file_name", name).put("mime_type", mime)
            .put("local_uri", uri).put("created_at", System.currentTimeMillis())

        if (keepRemote != null) {
            listOf("submission_id","drive_file_id","drive_web_url","drive_folder_id","drive_folder_path")
                .forEach { key -> keepRemote.optString(key).takeIf(String::isNotBlank)?.let { newRow.put(key, it) } }
        }
        val previousKey = keepRemote?.optString("submission_key").orEmpty()
        val submissionKey = previousKey.ifBlank {
            if (multipleAllowed) java.util.UUID.randomUUID().toString()
            else "${s.schoolCatalogId}:${s.project.lowercase()}:${s.lot.lowercase()}:${t.lowercase()}"
        }
        newRow.put("submission_key", submissionKey)
        pendingKept.put(newRow)

        prefs.edit()
            .putString("pending_files", pendingKept.toString())
            .putString("completed_files", completedKept.toString())
            .putString("delete_queue", deleteQueue.toString())
            .commit()
    }
    private fun removePending(s:SchoolAssignment,task:String):Boolean = synchronized(ProjectDocQueueLock.lock) {
        val pendingOld=JSONArray(prefs.getString("pending_files","[]"))
        val pendingKept=JSONArray()
        val completedOld=JSONArray(prefs.getString("completed_files","[]"))
        val completedKept=JSONArray()
        val deleteQueue=JSONArray(prefs.getString("delete_queue","[]"))
        var removed=false
        fun deleteLocal(raw:String) {
            runCatching { if(raw.startsWith("content://")) contentResolver.delete(Uri.parse(raw),null,null) else File(raw).delete() }
        }
        fun queueRemote(row:JSONObject) {
            val driveId=row.optString("drive_file_id")
            val submissionId=row.optString("submission_id")
            if(driveId.isNotBlank()) {
                val key="$driveId|$submissionId"
                val exists=(0 until deleteQueue.length()).any { i ->
                    val queued=deleteQueue.getJSONObject(i)
                    "${queued.optString("drive_file_id")}|${queued.optString("submission_id")}"==key
                }
                if(!exists) deleteQueue.put(JSONObject().put("drive_file_id",driveId).put("submission_id",submissionId))
            }
        }
        for(i in 0 until pendingOld.length()) {
            val row=pendingOld.getJSONObject(i)
            if(row.optLong("school_catalog_id")==s.schoolCatalogId &&
                row.optString("project").equals(s.project, true) &&
                row.optString("lot").equals(s.lot, true) &&
                row.optString("task").equals(task, true)) {
                deleteLocal(row.optString("local_uri")); queueRemote(row); removed=true
            }
            else pendingKept.put(row)
        }
        for(i in 0 until completedOld.length()) {
            val row=completedOld.getJSONObject(i)
            if(row.optLong("school_catalog_id")==s.schoolCatalogId && row.optString("task")==task) { deleteLocal(row.optString("local_uri")); queueRemote(row); removed=true }
            else completedKept.put(row)
        }
        prefs.edit().putString("pending_files",pendingKept.toString()).putString("completed_files",completedKept.toString()).putString("delete_queue",deleteQueue.toString()).apply()
        if(removed && deleteQueue.length()>0) scheduleDriveSync()
        removed
    }
    private fun removePendingFile(s:SchoolAssignment,task:String,fileName:String):Boolean = synchronized(ProjectDocQueueLock.lock) {
        val pendingOld=JSONArray(prefs.getString("pending_files","[]"))
        val pendingKept=JSONArray()
        val completedOld=JSONArray(prefs.getString("completed_files","[]"))
        val completedKept=JSONArray()
        val deleteQueue=JSONArray(prefs.getString("delete_queue","[]"))
        var removed=false
        fun deleteLocal(raw:String) {
            runCatching {
                if(raw.startsWith("content://")) contentResolver.delete(Uri.parse(raw),null,null)
                else File(raw).delete()
            }
        }
        fun queueRemote(row:JSONObject) {
            val driveId=row.optString("drive_file_id")
            val submissionId=row.optString("submission_id")
            if(driveId.isNotBlank()) {
                val key="$driveId|$submissionId"
                val exists=(0 until deleteQueue.length()).any { i ->
                    val queued=deleteQueue.getJSONObject(i)
                    "${queued.optString("drive_file_id")}|${queued.optString("submission_id")}"==key
                }
                if(!exists) deleteQueue.put(JSONObject().put("drive_file_id",driveId).put("submission_id",submissionId))
            }
        }
        fun matches(row:JSONObject):Boolean =
            row.optLong("school_catalog_id")==s.schoolCatalogId &&
            row.optString("project").equals(s.project, true) &&
            row.optString("lot").equals(s.lot, true) &&
            row.optString("task").equals(task, true) &&
            row.optString("file_name")==fileName
        for(i in 0 until pendingOld.length()) {
            val row=pendingOld.optJSONObject(i) ?: continue
            if(matches(row)) { deleteLocal(row.optString("local_uri")); queueRemote(row); removed=true }
            else pendingKept.put(row)
        }
        for(i in 0 until completedOld.length()) {
            val row=completedOld.optJSONObject(i) ?: continue
            if(matches(row)) { deleteLocal(row.optString("local_uri")); queueRemote(row); removed=true }
            else completedKept.put(row)
        }
        prefs.edit().putString("pending_files",pendingKept.toString())
            .putString("completed_files",completedKept.toString())
            .putString("delete_queue",deleteQueue.toString()).apply()
        if(removed && deleteQueue.length()>0) scheduleDriveSync()
        removed
    }

    // Persisted Storage Access Framework tree. The user selects Phone/ProjectDocV2
    // once; JPG and PDF files then share the same Project > Lot > Region > Division > School path.
    private fun schoolFolderRelativePath(s: SchoolAssignment): String =
        "${clean(s.project)}/${clean(s.lot)}/${clean(s.region)}/${clean(s.division)}/${clean(s.project)}_${clean(s.schoolId)}_${clean(s.schoolName)}"

    private fun projectDocTree(): DocumentFile {
        val uri = localTreeUri ?: prefs.getString("local_tree_uri", null)?.let(Uri::parse)
            ?: error("Choose the phone's ProjectDocV2 folder before saving files.")
        val selected = DocumentFile.fromTreeUri(this, uri)
            ?: error("The saved ProjectDocV2 phone folder is no longer available.")
        if (selected.name.equals("ProjectDocV2", true)) return selected
        return selected.findFile("ProjectDocV2")?.takeIf { it.isDirectory }
            ?: selected.createDirectory("ProjectDocV2")
            ?: error("Cannot create the ProjectDocV2 folder in the selected phone location.")
    }

    private fun schoolFolder(s: SchoolAssignment): DocumentFile {
        return schoolFolderRelativePath(s).split("/").fold(projectDocTree()) { parent, name ->
            parent.findFile(name)?.takeIf { it.isDirectory }
                ?: parent.createDirectory(name)
                ?: error("Cannot create school directory: $name")
        }
    }

    private fun writeLocalSchoolFile(name: String, mime: String, school: SchoolAssignment, source: File): String {
        if (!source.exists()) error("The file to save is missing.")
        if (source.length() > 9_900_000) error("File exceeds the 9.9 MB limit.")
        val folder = schoolFolder(school)
        folder.findFile(name)?.delete()
        val destination = folder.createFile(mime, name)
            ?: error("Cannot create $name in the ProjectDocV2 school folder.")
        try {
            source.inputStream().use { input ->
                contentResolver.openOutputStream(destination.uri, "w").use { output ->
                    if (output == null) error("Cannot open $name for writing.")
                    input.copyTo(output)
                    output.flush()
                }
            }
            val size = contentResolver.openFileDescriptor(destination.uri, "r")?.use { it.statSize }
                ?: source.length()
            if (size > 9_900_000) error("File exceeds the 9.9 MB limit.")
            return destination.uri.toString()
        } catch (error: Exception) {
            destination.delete()
            throw error
        }
    }

    private fun storePhoto(path: String, s: SchoolAssignment, t: String): String {
        val source = File(path)
        if (!source.exists()) error("Captured photo is missing.")
        if (source.length() > 9_900_000) {
            source.delete()
            error("Photo exceeds the 9.9 MB limit.")
        }
        val name = fileBase(s, t) + ".jpg"
        val localUri = writeLocalSchoolFile(name, "image/jpeg", s, source)
        source.delete()
        addPending(s, t, name, "image/jpeg", localUri)
        scheduleDriveSync()
        return name
    }

    private fun storeGallery(src: Uri, s: SchoolAssignment, t: String): String {
        val name = fileBase(s, t) + ".jpg"
        val bitmap = contentResolver.openInputStream(src)?.use { BitmapFactory.decodeStream(it) }
            ?: error("Cannot decode selected image.")
        val compressedFile = File(cacheDir, "projectdoc_gallery_${System.currentTimeMillis()}.jpg")
        try {
            var quality = 92
            do {
                FileOutputStream(compressedFile).use { output ->
                    if (!bitmap.compress(Bitmap.CompressFormat.JPEG, quality, output)) {
                        error("Cannot compress selected image.")
                    }
                }
                quality -= 8
            } while (compressedFile.length() > 9_900_000 && quality >= 64)
            if (compressedFile.length() > 9_900_000) error("Photo exceeds the 9.9 MB limit.")
            val localUri = writeLocalSchoolFile(name, "image/jpeg", s, compressedFile)
            addPending(s, t, name, "image/jpeg", localUri)
            scheduleDriveSync()
            return name
        } finally {
            bitmap.recycle()
            compressedFile.delete()
        }
    }

    private fun storePdf(src: Uri, s: SchoolAssignment, t: String, paperSize: String): String {
        val category = t.substringBefore("|")
        val filenameCategory = t.substringAfter("|", category)
        val name = fileBase(s, filenameCategory) + ".pdf"
        val resizedPdf = File(cacheDir, "projectdoc_${System.currentTimeMillis()}.pdf")
        val pfd = if (src.scheme == "file") {
            ParcelFileDescriptor.open(
                File(src.path ?: error("Missing PDF path")),
                ParcelFileDescriptor.MODE_READ_ONLY
            )
        } else {
            contentResolver.openFileDescriptor(src, "r") ?: error("Cannot open scanned PDF")
        }
        val renderer = PdfRenderer(pfd)
        val dimensions = when (paperSize) {
            "Letter" -> 612 to 792
            "8.5 x 14", "Legal" -> 612 to 1008
            else -> 595 to 842
        }
        val normalized = PdfDocument()
        try {
            FileOutputStream(resizedPdf).use { output ->
                for (index in 0 until renderer.pageCount) {
                    renderer.openPage(index).use { page ->
                        val targetWidth = dimensions.first * 2
                        val targetHeight = dimensions.second * 2
                        val scale = minOf(targetWidth.toFloat() / page.width, targetHeight.toFloat() / page.height)
                        val bitmapWidth = (page.width * scale).toInt().coerceAtLeast(1)
                        val bitmapHeight = (page.height * scale).toInt().coerceAtLeast(1)
                        val bitmap = Bitmap.createBitmap(bitmapWidth, bitmapHeight, Bitmap.Config.ARGB_8888)
                        page.render(bitmap, null, null, PdfRenderer.Page.RENDER_MODE_FOR_PRINT)
                        val info = PdfDocument.PageInfo.Builder(dimensions.first, dimensions.second, index + 1).create()
                        val outputPage = normalized.startPage(info)
                        outputPage.canvas.drawColor(android.graphics.Color.WHITE)
                        val fit = minOf(dimensions.first.toFloat() / bitmap.width, dimensions.second.toFloat() / bitmap.height)
                        val drawWidth = bitmap.width * fit
                        val drawHeight = bitmap.height * fit
                        val destination = RectF(
                            (dimensions.first - drawWidth) / 2f,
                            (dimensions.second - drawHeight) / 2f,
                            (dimensions.first + drawWidth) / 2f,
                            (dimensions.second + drawHeight) / 2f
                        )
                        outputPage.canvas.drawBitmap(
                            bitmap, null, destination,
                            Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
                        )
                        normalized.finishPage(outputPage)
                        bitmap.recycle()
                    }
                }
                normalized.writeTo(output)
            }
        } catch (error: Exception) {
            resizedPdf.delete()
            throw error
        } finally {
            normalized.close()
            renderer.close()
            pfd.close()
        }

        try {
            if (resizedPdf.length() > 9_900_000) {
                error("Scanned PDF exceeds the 9.9 MB limit. Reduce page count or rescan at a lower size.")
            }
            val localUri = writeLocalSchoolFile(name, "application/pdf", s, resizedPdf)
            addPending(s, category, name, "application/pdf", localUri)
            scheduleDriveSync()
            return name
        } finally {
            resizedPdf.delete()
        }
    }

    private fun mountProjectDocWebView() {
        val root = FrameLayout(this).apply {
            setBackgroundColor(android.graphics.Color.rgb(244, 246, 248))
            clipToPadding = false
        }

        val view = WebView(this)
        projectDocWebView = view
        view.setBackgroundColor(android.graphics.Color.rgb(244, 246, 248))
        view.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            allowFileAccess = true
            allowContentAccess = true
            builtInZoomControls = false
            displayZoomControls = false
            setSupportZoom(false)
            textZoom = 100
            loadWithOverviewMode = false
            useWideViewPort = false
        }
        view.webChromeClient = WebChromeClient()
        view.webViewClient = object : WebViewClient() {
            override fun onPageFinished(view: WebView, url: String?) {
                super.onPageFinished(view, url)
                webReady = true
                pushWebSnapshot(persist = false)
            }
        }
        view.addJavascriptInterface(ProjectDocJsBridge(), "ProjectDocNative")

        // Apply insets to the native WebView host, not the HTML document itself.
        // The CSS app-shell therefore receives the actual usable phone viewport.
        ViewCompat.setOnApplyWindowInsetsListener(root) { host, windowInsets ->
            val bars = windowInsets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()
            )
            val keyboard = windowInsets.getInsets(WindowInsetsCompat.Type.ime())
            host.setPadding(
                bars.left,
                bars.top,
                bars.right,
                maxOf(bars.bottom, keyboard.bottom)
            )
            WindowInsetsCompat.CONSUMED
        }

        root.addView(
            view,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        )
        setContentView(root)
        ViewCompat.requestApplyInsets(root)
        view.loadUrl("file:///android_asset/projectdoc/index.html")
    }

    private fun restoreCachedWebSnapshot() {
        val cached = prefs.getString("web_snapshot_cache", "").orEmpty()
        if (cached.isNotBlank()) {
            runCatching {
                val json = JSONObject(cached)
                webPeople = parsePeople(json.optJSONArray("accounts") ?: JSONArray())
                webAdminFiles = parseAdminFiles(json.optJSONArray("files") ?: JSONArray())
                webAdminAssignments = parseAdminAssignments(json.optJSONArray("activeAssignments") ?: JSONArray())
                webMetrics = json.optJSONObject("metrics") ?: JSONObject()
            }
        }
    }

    private fun readCachedAssignments(): List<SchoolAssignment> {
        val rows = JSONArray(prefs.getString("cached_assignments", "[]"))
        return buildList {
            for (i in 0 until rows.length()) {
                val o = rows.optJSONObject(i) ?: continue
                add(SchoolAssignment(
                    o.optString("id"), o.optLong("schoolCatalogId"), o.optString("project"),
                    o.optString("lot"), o.optString("region"), o.optString("division"),
                    o.optString("schoolId"), o.optString("schoolName"), o.optString("type")
                ))
            }
        }
    }

    private fun networkAvailable(): Boolean {
        return runCatching {
            val manager = getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
            val network = manager.activeNetwork ?: return false
            val capabilities = manager.getNetworkCapabilities(network) ?: return false
            capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
                capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
        }.getOrDefault(false)
    }

    private suspend fun refreshWebData() {
        // Several lifecycle events can request a refresh close together. Keep one
        // request active so an older response cannot overwrite a newer snapshot.
        if (webRefreshActive) return
        webRefreshActive = true
        try {
            val profile = webProfile ?: run {
                webSyncStatus = "idle"
                pushWebSnapshot(persist = false)
                return
            }
            if (!networkAvailable()) {
                // Preserve the last completed sync result; cached work stays available.
                webAssignments = readCachedAssignments()
                pushWebSnapshot(persist = false)
                return
            }

            // Refresh in the background without blocking or replacing the active panel.

            try {
                if (webRefreshToken.isNotBlank()) {
                    runCatching { SupabaseApi.refreshSession(webRefreshToken) }.onSuccess { session ->
                        webToken = session.optString("access_token", webToken)
                        webRefreshToken = session.optString("refresh_token", webRefreshToken)
                        prefs.edit().putString("access_token", webToken)
                            .putString("refresh_token", webRefreshToken).apply()
                    }
                }
                webAssignments = SupabaseApi.assignments(webToken, profile.id)
                val cached = JSONArray()
                webAssignments.forEach { s ->
                    cached.put(JSONObject().put("id", s.id).put("schoolCatalogId", s.schoolCatalogId)
                        .put("project", s.project).put("lot", s.lot).put("region", s.region)
                        .put("division", s.division).put("schoolId", s.schoolId)
                        .put("schoolName", s.schoolName).put("type", s.type))
                }
                prefs.edit().putString("cached_assignments", cached.toString()).apply()

                // Do not advance Last Synced unless every core dataset for this role
                // was retrieved successfully.
                var allDatasetsLoaded = true
                if (profile.role.equals("admin", true)) {
                    // Keep datasets independent so one failure does not discard other
                    // successful updates, but report the overall refresh as incomplete.
                    webPeople = runCatching { SupabaseApi.personnel(webToken) }
                        .getOrElse { error ->
                            allDatasetsLoaded = false
                            webMessage("Personnel refresh failed: ${error.message ?: "server error"}")
                            webPeople
                        }
                    webAdminFiles = runCatching { SupabaseApi.adminFiles(webToken) }
                        .getOrElse { error ->
                            allDatasetsLoaded = false
                            webMessage("Uploaded evidence refresh failed: ${error.message ?: "server error"}")
                            webAdminFiles
                        }
                    webAdminAssignments = runCatching { SupabaseApi.adminAssignments(webToken) }
                        .getOrElse { error ->
                            allDatasetsLoaded = false
                            webMessage("Assignment refresh failed: ${error.message ?: "server error"}")
                            webAdminAssignments
                        }
                    webMetrics = runCatching { SupabaseApi.adminOverview(webToken) }
                        .getOrElse { error ->
                            allDatasetsLoaded = false
                            webMessage("Overview metrics refresh failed: ${error.message ?: "server error"}")
                            webMetrics
                        }
                    webMetrics.put("uploaded", maxOf(webMetrics.optInt("uploaded"), webAdminFiles.size))
                } else {
                    runCatching { SupabaseApi.submissions(webToken, profile.id) }
                        .onSuccess { remoteRows ->
                            webRemoteSubmissions = remoteRows
                            val activeRows = remoteRows.filter { it.deletedAt.isBlank() && it.driveFileId.isNotBlank() }
                            Log.i("ProjectDocEvidence", "Supabase returned ${remoteRows.size} submissions for ${profile.username}; active Drive-backed rows=${activeRows.size}; school IDs=${activeRows.map { it.schoolCatalogId }.distinct()}")
                            val remoteIds = remoteRows.map { it.id }.toSet()
                            val remoteDone = JSONArray()
                            synchronized(ProjectDocQueueLock.lock) {
                                val oldCompleted = JSONArray(prefs.getString("completed_files", "[]"))
                                for (i in 0 until oldCompleted.length()) {
                                    val old = oldCompleted.optJSONObject(i) ?: continue
                                    val submissionId = old.optString("submission_id")
                                    if (submissionId.isBlank() || submissionId !in remoteIds) remoteDone.put(old)
                                }
                                activeRows.forEach { row ->
                                    remoteDone.put(JSONObject().put("submission_id", row.id).put("assignment_id", row.assignmentId)
                                        .put("school_catalog_id", row.schoolCatalogId).put("task", row.task)
                                        .put("file_name", row.fileName).put("mime_type", row.mimeType)
                                        .put("local_uri", row.localUri).put("drive_file_id", row.driveFileId)
                                        .put("drive_web_url", row.driveUrl).put("drive_folder_id", row.folderId)
                                        .put("drive_folder_path", row.folderPath))
                                }
                                prefs.edit().putString("completed_files", remoteDone.toString()).commit()
                            }
                        }
                        .onFailure { error ->
                            allDatasetsLoaded = false
                            Log.e("ProjectDocEvidence", "Personnel submissions refresh failed for ${profile.username}", error)
                            webMessage("Evidence refresh failed: ${error.message ?: "server error"}. Showing the last saved records.")
                        }
                }

                if (allDatasetsLoaded) {
                    lastWebSyncAt = System.currentTimeMillis()
                    webSyncStatus = "synced"
                    prefs.edit().putLong("last_web_sync_at_${profile.id}", lastWebSyncAt)
                        .putString("last_web_sync_status_${profile.id}", webSyncStatus).apply()
                } else {
                    webSyncStatus = "error"
                    prefs.edit().putString("last_web_sync_status_${profile.id}", webSyncStatus).apply()
                }
                pushWebSnapshot(persist = true)
            } catch (error: Exception) {
                webAssignments = readCachedAssignments()
                webSyncStatus = "error"
                prefs.edit().putString("last_web_sync_status_${profile.id}", webSyncStatus).apply()
                Log.e("ProjectDocRefresh", "Background data refresh failed for ${profile.username}", error)
                pushWebSnapshot(persist = false)
            }
        } finally {
            webRefreshActive = false
        }
    }

    private fun publishDriveSyncState(running: Boolean, succeeded: Boolean, message: String) {
        val quoted = JSONObject.quote(message)
        runOnUiThread {
            if (webReady && ::projectDocWebView.isInitialized) {
                projectDocWebView.evaluateJavascript(
                    "window.ProjectDoc && window.ProjectDoc.onSyncState($running,$succeeded,$quoted)", null
                )
            }
        }
    }

    private fun webMessage(message: String) {
        val quoted = JSONObject.quote(message)
        runOnUiThread {
            if (webReady && ::projectDocWebView.isInitialized) {
                projectDocWebView.evaluateJavascript("window.ProjectDoc && window.ProjectDoc.onNotice($quoted)", null)
            }
        }
    }

    private fun pushWebSnapshot(persist: Boolean) {
        val snapshot = buildWebSnapshot()
        if (persist) prefs.edit().putString("web_snapshot_cache", snapshot.toString()).apply()
        val quoted = JSONObject.quote(snapshot.toString())
        runOnUiThread {
            if (webReady && ::projectDocWebView.isInitialized) {
                projectDocWebView.evaluateJavascript("window.ProjectDoc && window.ProjectDoc.onSnapshot($quoted)", null)
            }
        }
    }

    private fun buildWebSnapshot(): JSONObject {
        val currentProfile = webProfile
        val isAdmin = currentProfile?.role.equals("admin", true)
        val pendingRows = JSONArray(prefs.getString("pending_files", "[]"))
        val completedRows = JSONArray(prefs.getString("completed_files", "[]"))
        val allLocalRows = JSONArray()
        for (i in 0 until pendingRows.length()) pendingRows.optJSONObject(i)?.let { allLocalRows.put(it) }
        for (i in 0 until completedRows.length()) completedRows.optJSONObject(i)?.let { allLocalRows.put(it) }

        val schoolGroups = linkedMapOf<String, MutableList<SchoolAssignment>>()
        if (!isAdmin) {
            webAssignments.forEach { assignment ->
                schoolGroups.getOrPut(assignment.schoolCatalogId.toString()) { mutableListOf() }.add(assignment)
            }
        } else {
            webAdminAssignments.forEach { assignment ->
                val key = "${assignment.project}|${assignment.lot}|${assignment.schoolId}|${assignment.schoolName}"
                val type = assignment.type
                schoolGroups.getOrPut(key) { mutableListOf() }.add(
                    SchoolAssignment(assignment.id, 0L, assignment.project, assignment.lot, assignment.region,
                        assignment.division, assignment.schoolId, assignment.schoolName, type)
                )
            }
        }

        fun localFilesFor(catalogId: Long, schoolId: String, project: String, lot: String, task: String): List<JSONObject> {
            val result = mutableListOf<JSONObject>()
            for (i in 0 until allLocalRows.length()) {
                val row = allLocalRows.optJSONObject(i) ?: continue
                val sameSchool = if (isAdmin) row.optString("school_id") == schoolId &&
                    row.optString("project") == project && row.optString("lot") == lot
                else row.optLong("school_catalog_id") == catalogId
                val rowTask = row.optString("task").trim()
                val matchesTask = if (task.equals("Others", true)) rowTask.startsWith("Others", true)
                    else rowTask.equals(task.trim(), true)
                if (sameSchool && matchesTask) result += row
            }
            return result
        }

        fun fileRowsForAdmin(schoolId: String, project: String, lot: String, task: String): List<AdminFile> {
            return webAdminFiles.filter { it.schoolId == schoolId && it.project == project &&
                it.lot == lot && (it.category.equals(task, true) ||
                (task == "Others" && it.category.startsWith("Others", true))) }
        }

        fun normalizedTask(value: String): String =
            value.lowercase().filter { it.isLetterOrDigit() }

        fun taskMatches(storedTask: String, requestedTask: String): Boolean {
            if (requestedTask.equals("Others", true)) return storedTask.startsWith("Others", true)
            val stored = normalizedTask(storedTask)
            val requested = normalizedTask(requestedTask)
            if (stored == requested) return true
            val aliases = when (requested) {
                "deliveryreceiptdr" -> setOf("dr", "deliveryreceipt")
                "inspectionandacceptancereportiar" -> setOf("iar", "inspectionandacceptancereport")
                "inventorytransferreportitr" -> setOf("itr", "inventorytransferreport")
                "certificateofcompletedeliveryccd" -> setOf("ccd", "certificateofcompletedelivery")
                "packageitem" -> setOf("package")
                else -> emptySet()
            }
            return stored in aliases
        }

        fun taskObject(catalogId: Long, schoolId: String, project: String, lot: String,
                       task: String, label: String = ""): JSONObject {
            val local = localFilesFor(catalogId, schoolId, project, lot, task)
            val remoteAdmin = if (isAdmin) fileRowsForAdmin(schoolId, project, lot, task) else emptyList()
            val coverageTasks = setOf("Package/Item", "Receiving Personnel", "Delivery Signage")
            val expectedType = if (task in coverageTasks) "coverage" else "scanner"
            val isFieldAccount = (currentProfile?.role ?: "").equals("field", ignoreCase = true)
            val remotePersonnel = if (!isAdmin) webRemoteSubmissions.filter { row ->
                row.schoolCatalogId == catalogId &&
                    (row.assignmentType.isBlank() || row.assignmentType.trim().equals(expectedType, true) || isFieldAccount) &&
                    row.deletedAt.isBlank() && row.fileName.isNotBlank() &&
                    taskMatches(row.task, task)
            } else emptyList()
            val names = mutableListOf<String>()
            local.forEach { it.optString("file_name").takeIf(String::isNotBlank)?.let(names::add) }
            remotePersonnel.forEach { it.fileName.takeIf(String::isNotBlank)?.let(names::add) }
            remoteAdmin.forEach { it.fileName.takeIf(String::isNotBlank)?.let(names::add) }
            val result = JSONObject().put("status", if (names.isNotEmpty()) "Submitted" else "Incomplete")
                .put("file", names.distinct().joinToString(", ")).put("size", "")
            if (label.isNotBlank()) result.put("label", label)
            return result
        }

        val schoolsJson = JSONArray()
        schoolGroups.values.forEach { group ->
            val first = group.first()
            val catalogId = first.schoolCatalogId
            val schoolId = first.schoolId
            val project = first.project
            val lot = first.lot
            val photoTasks = JSONObject()
            listOf("Package/Item", "Receiving Personnel", "Delivery Signage").forEach { task ->
                photoTasks.put(task, taskObject(catalogId, schoolId, project, lot, task))
            }
            val scanTasks = JSONObject()
            val scannerDefs = listOf(
                "DR" to ("Delivery Receipt (DR)" to "Delivery Receipt (DR)"),
                "IAR" to ("Inspection and Acceptance Report (IAR)" to "Inspection and Acceptance Report (IAR)"),
                "ITR" to ("Inventory Transfer Report (ITR)" to "Inventory Transfer Report (ITR)"),
                "CCD" to ("Certificate of Complete Delivery (CCD)" to "Certificate of Complete Delivery (CCD)")
            )
            scannerDefs.forEach { (key, pair) ->
                scanTasks.put(key, taskObject(catalogId, schoolId, project, lot, pair.first, pair.second))
            }
            val others = JSONArray()
            val otherRows = localFilesFor(catalogId, schoolId, project, lot, "Others")
            otherRows.forEach { row ->
                val fileName = row.optString("file_name")
                val tag = fileName.substringBefore(' ').ifBlank { "Other" }
                others.put(JSONObject().put("tag", tag).put("file", fileName).put("pages", 1).put("size", ""))
            }
            if (isAdmin) {
                fileRowsForAdmin(schoolId, project, lot, "Others").forEach { file ->
                    others.put(JSONObject().put("tag", file.fileName.substringBefore(' ')).put("file", file.fileName).put("pages", 1).put("size", ""))
                }
            }
            val types = group.map { it.type.lowercase() }.toSet()
            schoolsJson.put(JSONObject().put("id", schoolId).put("catalogId", catalogId)
                .put("name", first.schoolName).put("project", project).put("lot", lot)
                .put("region", first.region).put("division", first.division)
                .put("photoTasks", photoTasks).put("scanTasks", scanTasks).put("othersFiles", others)
                .put("assignmentTypes", JSONArray(types)))
        }

        val accountsJson = JSONArray()
        val assignmentsJson = JSONArray()
        if (isAdmin) {
            webPeople.filter { !it.role.equals("admin", true) }.forEach { person ->
                val projects = webAdminAssignments.filter { it.profileId == person.id }
                    .map { "${it.project} ${it.lot}" }.distinct()
                accountsJson.put(JSONObject().put("id", person.id).put("name", person.displayName)
                    .put("username", person.username).put("role", person.role).put("access", when (person.role.lowercase()) {
                        "coverage" -> "Coverage"; "scanner" -> "Scanner"; "field" -> "Field"; else -> person.role
                    }).put("active", person.active).put("assignedProjects", JSONArray(projects)))
            }
            webAdminAssignments.forEach { assignment ->
                assignmentsJson.put(JSONObject().put("id", assignment.id).put("profileId", assignment.profileId)
                    .put("displayName", assignment.displayName).put("username", assignment.username)
                    .put("role", assignment.role).put("type", assignment.type).put("project", assignment.project)
                    .put("lot", assignment.lot).put("region", assignment.region).put("division", assignment.division)
                    .put("schoolId", assignment.schoolId).put("schoolName", assignment.schoolName))
            }
        }

        val filesJson = JSONArray()
        if (isAdmin) {
            webAdminFiles.forEach { file ->
                filesJson.put(JSONObject().put("id", file.id).put("category", file.category)
                    .put("fileName", file.fileName).put("mimeType", file.mimeType).put("driveUrl", file.driveUrl)
                    .put("reviewStatus", file.reviewStatus).put("submittedAt", file.submittedAt)
                    .put("project", file.project).put("lot", file.lot).put("schoolId", file.schoolId)
                    .put("schoolName", file.schoolName).put("region", file.region).put("division", file.division)
                    .put("uploader", file.uploader))
            }
        } else {
            val seenEvidence = mutableSetOf<String>()
            fun addPersonnelEvidence(id: String, catalogId: Long, category: String, fileName: String,
                                     mimeType: String, driveUrl: String) {
                if (fileName.isBlank()) return
                val assignment = webAssignments.firstOrNull { it.schoolCatalogId == catalogId }
                val identity = id.ifBlank { "$catalogId|$category|$fileName" }
                if (!seenEvidence.add(identity)) return
                filesJson.put(JSONObject().put("id", id).put("category", category)
                    .put("fileName", fileName).put("mimeType", mimeType).put("driveUrl", driveUrl)
                    .put("reviewStatus", "Submitted").put("submittedAt", "")
                    .put("project", assignment?.project.orEmpty()).put("lot", assignment?.lot.orEmpty())
                    .put("schoolId", assignment?.schoolId.orEmpty()).put("schoolName", assignment?.schoolName.orEmpty())
                    .put("region", assignment?.region.orEmpty()).put("division", assignment?.division.orEmpty())
                    .put("uploader", currentProfile?.let { profile -> profile.displayName.ifBlank { profile.username } }.orEmpty()))
            }
            // Rebuild the evidence list from saved records while offline.
            for (i in 0 until completedRows.length()) {
                val row = completedRows.optJSONObject(i) ?: continue
                addPersonnelEvidence(row.optString("submission_id"), row.optLong("school_catalog_id"),
                    row.optString("task"), row.optString("file_name"), row.optString("mime_type"),
                    row.optString("drive_web_url"))
            }
            // Live Supabase rows remain the latest source when online.
            webRemoteSubmissions.forEach { row ->
                if (row.deletedAt.isBlank()) addPersonnelEvidence(row.id, row.schoolCatalogId, row.task,
                    row.fileName, row.mimeType, row.driveUrl)
            }
        }

        val queueBySchool = linkedMapOf<String, JSONObject>()
        for (i in 0 until pendingRows.length()) {
            val row = pendingRows.optJSONObject(i) ?: continue
            val key = row.optLong("school_catalog_id").toString()
            val entry = queueBySchool.getOrPut(key) {
                JSONObject().put("schoolId", row.optString("school_id")).put("name", row.optString("school_name"))
                    .put("project", row.optString("project")).put("lot", row.optString("lot"))
                    .put("files", 0)
            }
            entry.put("files", entry.optInt("files") + 1)
        }
        val queueJson = JSONArray()
        queueBySchool.values.forEach(queueJson::put)

        val catalogJson = JSONObject()
            .put("projects", JSONArray(webCatalog["project_name"] ?: emptyList<String>()))
            .put("lots", JSONArray(webCatalog["lot_name"] ?: emptyList<String>()))
            .put("regions", JSONArray(webCatalog["region"] ?: emptyList<String>()))
            .put("divisions", JSONArray(webCatalog["division"] ?: emptyList<String>()))

        val profileJson = if (currentProfile == null) JSONObject.NULL else JSONObject()
            .put("id", currentProfile.id).put("username", currentProfile.username)
            .put("displayName", currentProfile.displayName).put("role", currentProfile.role.lowercase())
            .put("active", currentProfile.active)

        return JSONObject().put("profile", profileJson).put("isOnline", networkAvailable())
            .put("driveConnected", prefs.getString("drive_account", "").orEmpty().isNotBlank())
            .put("introPlayed", prefs.getBoolean("intro_seen", false))
            .put("dataSyncStatus", webSyncStatus).put("lastSyncedAt", lastWebSyncAt)
            .put("accounts", accountsJson).put("schools", schoolsJson).put("files", filesJson)
            .put("offlineQueue", queueJson).put("activeAssignments", assignmentsJson)
            .put("metrics", webMetrics).put("catalog", catalogJson).put("pendingCount", pendingRows.length())
    }

    private fun parsePeople(rows: JSONArray): List<DocProfile> = buildList {
        for (i in 0 until rows.length()) {
            val o = rows.optJSONObject(i) ?: continue
            add(DocProfile(o.optString("id"), o.optString("username"), o.optString("name"),
                o.optString("role"), o.optBoolean("active", true)))
        }
    }

    private fun parseAdminFiles(rows: JSONArray): List<AdminFile> = buildList {
        for (i in 0 until rows.length()) {
            val o = rows.optJSONObject(i) ?: continue
            add(AdminFile(o.optString("id"), o.optString("category"), o.optString("fileName"),
                o.optString("mimeType"), o.optString("driveUrl"), o.optString("reviewStatus"),
                o.optString("submittedAt"), o.optString("project"), o.optString("lot"),
                o.optString("schoolId"), o.optString("schoolName"), o.optString("region"),
                o.optString("division"), o.optString("uploader")))
        }
    }

    private fun parseAdminAssignments(rows: JSONArray): List<AdminAssignment> = buildList {
        for (i in 0 until rows.length()) {
            val o = rows.optJSONObject(i) ?: continue
            add(AdminAssignment(o.optString("id"), o.optString("profileId"), o.optString("displayName"),
                o.optString("username"), o.optString("role"), o.optString("type"), o.optString("project"),
                o.optString("lot"), o.optString("region"), o.optString("division"),
                o.optString("schoolId"), o.optString("schoolName")))
        }
    }

    private inner class ProjectDocJsBridge {
        @JavascriptInterface fun getInitialState(): String {
            val raw = prefs.getString("web_snapshot_cache", "").orEmpty()
            if (raw.isNotBlank()) {
                return runCatching {
                    JSONObject(raw).put("isOnline", networkAvailable())
                        .put("driveConnected", prefs.getString("drive_account", "").orEmpty().isNotBlank())
                        .put("introPlayed", prefs.getBoolean("intro_seen", false))
                        .put("dataSyncStatus", webSyncStatus)
                        .put("lastSyncedAt", webProfile?.id?.let { prefs.getLong("last_web_sync_at_$it", lastWebSyncAt) } ?: lastWebSyncAt).toString()
                }.getOrElse { buildWebSnapshot().toString() }
            }
            return buildWebSnapshot().toString()
        }

        @JavascriptInterface fun login(username: String, password: String) {
            lifecycleScope.launch {
                try {
                    val result = SupabaseApi.login(username, password)
                    webProfile = result.profile
                    lastWebSyncAt = prefs.getLong("last_web_sync_at_${result.profile.id}", 0L)
                    webSyncStatus = prefs.getString("last_web_sync_status_${result.profile.id}", "idle")
                        .orEmpty().ifBlank { "idle" }
                    webToken = result.accessToken
                    webRefreshToken = result.refreshToken
                    prefs.edit().putString("profile", SupabaseApi.profileJson(result.profile))
                        .putString("access_token", result.accessToken).putString("refresh_token", result.refreshToken)
                        .apply()
                    // Open the workspace immediately. Cached assignments remain usable
                    // while fresh assignments and evidence are loaded in the background.
                    webAssignments = readCachedAssignments()
                    pushWebSnapshot(persist = false)
                    webMessage("Signed in as ${result.profile.displayName}.")
                    lifecycleScope.launch { refreshWebData() }
                } catch (error: Exception) {
                    val quoted = JSONObject.quote(error.message ?: "Sign in failed.")
                    runOnUiThread {
                        if (webReady) projectDocWebView.evaluateJavascript("window.ProjectDoc && window.ProjectDoc.onLoginError($quoted)", null)
                    }
                }
            }
        }

        @JavascriptInterface fun signOut() {
            webProfile = null
            webSyncStatus = "idle"
            lastWebSyncAt = 0L
            webToken = ""
            webRefreshToken = ""
            webAssignments = emptyList()
            webPeople = emptyList()
            webAdminFiles = emptyList()
            webAdminAssignments = emptyList()
            webMetrics = JSONObject()
            prefs.edit().remove("profile").remove("access_token").remove("refresh_token")
                .remove("cached_assignments").remove("web_snapshot_cache").apply()
            pushWebSnapshot(persist = false)
            webMessage("Signed out.")
        }

        @JavascriptInterface fun markIntroSeen() {
            prefs.edit().putBoolean("intro_seen", true).apply()
        }

        @JavascriptInterface fun refresh() {
            lifecycleScope.launch { refreshWebData() }
        }

        @JavascriptInterface fun loadCatalog(column: String, project: String, lot: String, region: String) {
            lifecycleScope.launch {
                runCatching { SupabaseApi.catalogValues(webToken, column, project, lot, region) }
                    .onSuccess { values ->
                        webCatalog[column] = values
                        val raw = JSONObject().put("values", JSONArray(values)).toString()
                        val qColumn = JSONObject.quote(column)
                        val qRaw = JSONObject.quote(raw)
                        runOnUiThread { if (webReady) projectDocWebView.evaluateJavascript("window.ProjectDoc && window.ProjectDoc.onCatalog($qColumn,$qRaw)", null) }
                    }.onFailure { webMessage(it.message ?: "Unable to load catalog values.") }
            }
        }

        @JavascriptInterface fun searchSchools(query: String, project: String, lot: String, region: String, division: String, offset: Int) {
            lifecycleScope.launch {
                runCatching { SupabaseApi.searchSchools(webToken, query, project, lot, region, division, offset) }
                    .onSuccess { rows ->
                        val json = JSONArray()
                        rows.forEach { s -> json.put(JSONObject().put("catalogId", s.id).put("sid", s.sid)
                            .put("name", s.name).put("project", s.project).put("lot", s.lot)
                            .put("region", s.region).put("division", s.division)) }
                        val raw = JSONObject.quote(JSONObject().put("schools", json).toString())
                        runOnUiThread { if (webReady) projectDocWebView.evaluateJavascript("window.ProjectDoc && window.ProjectDoc.onSchoolResults($raw)", null) }
                    }.onFailure { webMessage(it.message ?: "Unable to search schools.") }
            }
        }

        @JavascriptInterface fun assign(profileIdsJson: String, schoolIdsJson: String) {
            lifecycleScope.launch {
                runCatching {
                    SupabaseApi.adminAction(webToken, JSONObject().put("action", "assign_schools")
                        .put("profile_ids", JSONArray(profileIdsJson)).put("school_catalog_ids", JSONArray(schoolIdsJson)))
                }.onSuccess { refreshWebData(); webMessage("School assignments saved.") }
                    .onFailure { webMessage(it.message ?: "Assignment failed.") }
            }
        }

        @JavascriptInterface fun createAccount(name: String, username: String, password: String, role: String) {
            lifecycleScope.launch {
                runCatching {
                    SupabaseApi.adminAction(webToken, JSONObject().put("action", "create_personnel")
                        .put("full_name", name).put("username", username).put("password", password).put("role", role))
                }.onSuccess { refreshWebData(); webMessage("Personnel account created: $username") }
                    .onFailure { webMessage(it.message ?: "Account creation failed.") }
            }
        }

        @JavascriptInterface fun setAccountActive(id: String, active: Boolean) {
            lifecycleScope.launch {
                runCatching { SupabaseApi.adminAction(webToken, JSONObject().put("action", "set_active")
                    .put("profile_id", id).put("is_active", active)) }
                    .onSuccess { refreshWebData(); webMessage(if (active) "Account enabled." else "Account disabled.") }
                    .onFailure { webMessage(it.message ?: "Unable to change account status.") }
            }
        }

        @JavascriptInterface fun removeAccount(id: String) {
            lifecycleScope.launch {
                runCatching { SupabaseApi.adminAction(webToken, JSONObject().put("action", "remove_account").put("profile_id", id)) }
                    .onSuccess { refreshWebData(); webMessage("Account disabled. Submission history preserved.") }
                    .onFailure { webMessage(it.message ?: "Unable to remove account.") }
            }
        }

        @JavascriptInterface fun updateAccount(id: String, username: String, password: String) {
            lifecycleScope.launch {
                runCatching { SupabaseApi.adminAction(webToken, JSONObject().put("action", "update_credentials")
                    .put("profile_id", id).put("username", username).put("password", password)) }
                    .onSuccess { refreshWebData(); webMessage("Account credentials updated.") }
                    .onFailure { webMessage(it.message ?: "Unable to update credentials.") }
            }
        }

        @JavascriptInterface fun clearAssignments(id: String) {
            lifecycleScope.launch {
                runCatching { SupabaseApi.adminAction(webToken, JSONObject().put("action", "remove_assignments").put("profile_id", id)) }
                    .onSuccess { refreshWebData(); webMessage("Account assignments removed. Submitted files preserved.") }
                    .onFailure { webMessage(it.message ?: "Unable to clear assignments.") }
            }
        }

        @JavascriptInterface fun removeAssignment(id: String) {
            lifecycleScope.launch {
                runCatching { SupabaseApi.adminAction(webToken, JSONObject().put("action", "remove_assignments").put("assignment_id", id)) }
                    .onSuccess { refreshWebData(); webMessage("School assignment removed. Submitted files preserved.") }
                    .onFailure { webMessage(it.message ?: "Unable to remove assignment.") }
            }
        }

        @JavascriptInterface fun reviewFile(id: String, status: String) {
            lifecycleScope.launch {
                runCatching { SupabaseApi.reviewFile(webToken, id, status) }
                    .onSuccess { refreshWebData(); webMessage("File review updated.") }
                    .onFailure { webMessage(it.message ?: "Unable to update file review.") }
            }
        }

        @JavascriptInterface fun connectDrive() {
            this@MainActivity.runOnUiThread {
                this@MainActivity.connectDrive()
            }
        }

        @JavascriptInterface fun syncNow() {
            if (!networkAvailable()) {
                publishDriveSyncState(false, false, "Offline: files are safely stored on this phone and will sync when connected.")
                return
            }
            val queued = synchronized(ProjectDocQueueLock.lock) {
                JSONArray(prefs.getString("pending_files", "[]")).length() +
                    JSONArray(prefs.getString("delete_queue", "[]")).length()
            }
            if (queued == 0) {
                publishDriveSyncState(false, true, "Everything is already synced.")
                return
            }
            publishDriveSyncState(true, false, "Uploading files to Google Drive…")
            scheduleDriveSync()
        }

        @JavascriptInterface fun openFile(url: String) {
            if (url.isBlank()) return
            runOnUiThread {
                runCatching { startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url))) }
                    .onFailure { webMessage("Unable to open this file.") }
            }
        }

        @JavascriptInterface fun capturePhoto(catalogId: String, task: String) {
            val schoolId = catalogId.toLongOrNull() ?: return
            val assignment = webAssignments.firstOrNull {
                it.schoolCatalogId == schoolId && it.type.equals("coverage", true)
            }
            if (assignment == null) {
                webMessage("No Photo Coverage assignment is available for this school.")
                return
            }
            runOnUiThread {
                requestProjectDocFolder {
                    photoResult = { path ->
                        lifecycleScope.launch {
                            runCatching { storePhoto(path, assignment, task) }
                                .onSuccess { refreshWebData(); webMessage("Saved locally: $it") }
                                .onFailure { webMessage(it.message ?: "Could not save photo.") }
                        }
                    }
                    photoGalleryResult = { uri ->
                        lifecycleScope.launch {
                            runCatching { storeGallery(uri, assignment, task) }
                                .onSuccess { refreshWebData(); webMessage("Gallery photo saved locally: $it") }
                                .onFailure { webMessage(it.message ?: "Could not save selected image.") }
                        }
                    }
                    camera.launch(Intent(this@MainActivity, PhotoCaptureActivity::class.java))
                }
            }
        }

        @JavascriptInterface fun captureScanner(
            catalogId: String,
            taskKey: String,
            mode: String,
            pageLimit: Int,
            paperSize: String,
            otherTag: String,
            customName: String
        ) {
            val schoolId = catalogId.toLongOrNull() ?: return
            val assignment = webAssignments.firstOrNull {
                it.schoolCatalogId == schoolId && it.type.equals("scanner", true)
            }
            if (assignment == null) {
                webMessage("No Scanner assignment is available for this school.")
                return
            }
            val category = when (taskKey.uppercase()) {
                "DR" -> "Delivery Receipt (DR)"
                "IAR" -> "Inspection and Acceptance Report (IAR)"
                "ITR" -> "Inventory Transfer Report (ITR)"
                "CCD" -> "Certificate of Complete Delivery (CCD)"
                "OTHERS" -> "Others|${if (otherTag == "Custom") customName.ifBlank { "Custom" } else otherTag}"
                else -> taskKey
            }

            runOnUiThread {
                requestProjectDocFolder {
                    pdfResult = { uri ->
                        lifecycleScope.launch {
                            runCatching { storePdf(uri, assignment, category, paperSize) }
                                .onSuccess { refreshWebData(); webMessage("Scanned PDF saved locally: $it") }
                                .onFailure { webMessage(it.message ?: "Could not save scanned PDF.") }
                        }
                    }
                    if (mode.equals("Manual", true)) {
                        manualScanner.launch(
                            Intent(this@MainActivity, ManualDocumentCaptureActivity::class.java)
                                .putExtra("page_limit", pageLimit.coerceIn(1, 100))
                                .putExtra("paper_size", paperSize)
                        )
                    } else {
                        val options = GmsDocumentScannerOptions.Builder()
                            .setGalleryImportAllowed(true)
                            .setPageLimit(pageLimit.coerceIn(1, 100))
                            .setResultFormats(GmsDocumentScannerOptions.RESULT_FORMAT_PDF)
                            .setScannerMode(GmsDocumentScannerOptions.SCANNER_MODE_FULL)
                            .build()
                        GmsDocumentScanning.getClient(options)
                            .getStartScanIntent(this@MainActivity)
                            .addOnSuccessListener {
                                scanner.launch(IntentSenderRequest.Builder(it).build())
                            }
                            .addOnFailureListener { error ->
                                webMessage("Scanner could not start: ${error.localizedMessage ?: "Please try again."}")
                            }
                    }
                }
            }
        }

        @JavascriptInterface fun removeOtherFile(catalogId: String,fileName: String) {
            val id=catalogId.toLongOrNull() ?: return
            val assignment=webAssignments.firstOrNull { it.schoolCatalogId==id && it.type.equals("scanner",true) }
            if(assignment==null) { webMessage("No Scanner assignment found for this school."); return }
            lifecycleScope.launch {
                val removed=removePendingFile(assignment,"Others",fileName)
                refreshWebData()
                webMessage(if(removed) "Other document removed." else "File not found.")
            }
        }

        @JavascriptInterface fun removeSubmission(schoolId: String, task: String) {
            val assignment = webAssignments.firstOrNull {
                it.schoolId == schoolId && it.type.equals(if (task in listOf("Package/Item", "Receiving Personnel", "Delivery Signage")) "coverage" else "scanner", true)
            }
            if (assignment == null) { webMessage("No active assignment found for this task."); return }
            lifecycleScope.launch {
                val removed = removePending(assignment, task)
                refreshWebData()
                webMessage(if (removed) "Submission removed. Remote deletion has been queued when required." else "No submission found.")
            }
        }
    }
}

@Composable
private fun ProjectDocApp(
    prefs:android.content.SharedPreferences, resumeCounter:Int, onConnectDrive:()->Unit, driveAccount:String,
    onCamera:(((String)->Unit,(Uri)->Unit)->Unit), onGallery:(((Uri)->Unit)->Unit), onScanner:((String,Int,String,(Uri)->Unit)->Unit),
    savePhoto:(String,SchoolAssignment,String)->String, saveImage:(Uri,SchoolAssignment,String)->String, savePdf:(Uri,SchoolAssignment,String,String)->String, removeSubmission:(SchoolAssignment,String)->Boolean
) {
    var profile by remember { mutableStateOf(SupabaseApi.parseProfile(prefs.getString("profile",null).orEmpty())) }
    var introVisible by remember { mutableStateOf(profile==null && !prefs.getBoolean("intro_seen",false)) }
    var token by remember { mutableStateOf(prefs.getString("access_token","").orEmpty()) }
    var refreshToken by remember { mutableStateOf(prefs.getString("refresh_token","").orEmpty()) }
    var username by remember { mutableStateOf("") }; var password by remember { mutableStateOf("") }
    var message by remember { mutableStateOf("Sign in using the account issued by your Project DOC administrator.") }
    var busy by remember { mutableStateOf(false) }; var tab by remember { mutableStateOf("Overview") }
    var online by remember { mutableStateOf(true) }; var notice by remember { mutableStateOf("") }
    var assignments by remember { mutableStateOf(emptyList<SchoolAssignment>()) }
    var selectedSchool by remember { mutableStateOf<SchoolAssignment?>(null) }
    var done by remember { mutableStateOf(buildSet {
        listOf("pending_files","completed_files").forEach { key ->
            val queue=JSONArray(prefs.getString(key,"[]"))
            for(i in 0 until queue.length()) { val row=queue.getJSONObject(i); val sid=row.optLong("school_catalog_id"); val task=row.optString("task"); if(sid>0 && task.isNotBlank()) add("$sid:$task") }
        }
    }) }
    var pending by remember { mutableIntStateOf(JSONArray(prefs.getString("pending_files","[]")).length()) }
    val scope= rememberCoroutineScope()
    val pendingJson=prefs.getString("pending_files","[]").orEmpty()
    val uploadedFileCount=remember(resumeCounter) {
        val rows=JSONArray(prefs.getString("completed_files","[]"))
        (0 until rows.length()).count { rows.optJSONObject(it)?.optString("drive_file_id").orEmpty().isNotBlank() }
    }
    LaunchedEffect(resumeCounter) {
        pending=JSONArray(prefs.getString("pending_files","[]")).length()
        done=buildSet {
            listOf("pending_files","completed_files").forEach { key ->
                val queue=JSONArray(prefs.getString(key,"[]"))
                for(i in 0 until queue.length()) {
                    val row=queue.getJSONObject(i)
                    val sid=row.optLong("school_catalog_id")
                    val task=row.optString("task")
                    if(sid>0 && task.isNotBlank()) add("$sid:$task")
                }
            }
        }
    }

    fun loadAssignments() {
        val p=profile ?: return
        scope.launch {
            if (refreshToken.isNotBlank()) {
                runCatching { SupabaseApi.refreshSession(refreshToken) }.onSuccess { session ->
                    token=session.optString("access_token",token)
                    refreshToken=session.optString("refresh_token",refreshToken)
                    prefs.edit().putString("access_token",token).putString("refresh_token",refreshToken).apply()
                }
            }
            runCatching { SupabaseApi.assignments(token,p.id) }.onSuccess { rows ->
                assignments=rows
                online=true
                val cachedJson=JSONArray()
                rows.forEach { s ->
                    cachedJson.put(JSONObject().put("id",s.id).put("schoolCatalogId",s.schoolCatalogId)
                        .put("project",s.project).put("lot",s.lot).put("region",s.region)
                        .put("division",s.division).put("schoolId",s.schoolId)
                        .put("schoolName",s.schoolName).put("type",s.type))
                }
                prefs.edit().putString("cached_assignments",cachedJson.toString()).apply()
                runCatching { SupabaseApi.submissions(token,p.id) }.onSuccess { remoteRows ->
                    val remoteIds=remoteRows.map { it.id }.toSet()
                    val remoteDone=mutableSetOf<String>()
                    synchronized(ProjectDocQueueLock.lock) {
                        val merged=JSONArray()
                        val oldCompleted=JSONArray(prefs.getString("completed_files","[]"))
                        for(i in 0 until oldCompleted.length()) {
                            val old=oldCompleted.getJSONObject(i)
                            val submissionId=old.optString("submission_id")
                            if(submissionId.isBlank() || submissionId !in remoteIds) merged.put(old)
                        }
                        remoteRows.filter { it.deletedAt.isBlank() && it.driveFileId.isNotBlank() }.forEach { row ->
                            merged.put(JSONObject().put("submission_id",row.id).put("assignment_id",row.assignmentId)
                                .put("school_catalog_id",row.schoolCatalogId).put("task",row.task).put("file_name",row.fileName)
                                .put("mime_type",row.mimeType).put("local_uri",row.localUri).put("drive_file_id",row.driveFileId)
                                .put("drive_web_url",row.driveUrl).put("drive_folder_id",row.folderId).put("drive_folder_path",row.folderPath))
                            if(row.schoolCatalogId>0 && row.task.isNotBlank()) remoteDone += "${row.schoolCatalogId}:${row.task}"
                        }
                        prefs.edit().putString("completed_files",merged.toString()).commit()
                    }
                    done=done+remoteDone
                }
            }.onFailure { online=false; notice="Offline mode: using saved assignments." }
        }
    }
    LaunchedEffect(Unit) {
        if(introVisible) {
            delay(4300)
            prefs.edit().putBoolean("intro_seen",true).apply()
            introVisible=false
        }
    }

    LaunchedEffect(profile?.id,resumeCounter) {
        if(profile!=null) {
            val cached=JSONArray(prefs.getString("cached_assignments","[]"))
            assignments=buildList { for(i in 0 until cached.length()) { val o=cached.getJSONObject(i)
                add(SchoolAssignment(o.optString("id"),o.optLong("schoolCatalogId"),o.optString("project"),o.optString("lot"),o.optString("region"),o.optString("division"),o.optString("schoolId"),o.optString("schoolName"),o.optString("type")))
            } }
            loadAssignments()
        }
    }

    if(introVisible) IntroScreen() else if(profile==null) LoginScreen(username,{username=it},password,{password=it},message,busy) {
        if (busy) return@LoginScreen
        if(username.isBlank() || password.isBlank()) {
            message = "Enter your username and password."
        } else {
            busy = true
            message = "Signing in..."
            scope.launch {
                try {
                    val result = SupabaseApi.login(username, password)
                    profile = result.profile
                    token = result.accessToken
                    refreshToken = result.refreshToken
                    prefs.edit()
                        .putString("profile", SupabaseApi.profileJson(result.profile))
                        .putString("access_token", result.accessToken)
                        .putString("refresh_token", result.refreshToken)
                        .apply()
                    password = ""
                    message = "Signed in."
                } catch (error: Exception) {
                    message = error.message ?: "Sign in failed."
                } finally {
                    busy = false
                }
            }
        }
    } else if(profile!!.role=="admin") AdminPanel(profile!!,token,online,tab,{tab=it},notice,{notice=it},scope) {
        prefs.edit().remove("profile").remove("access_token").remove("refresh_token").remove("cached_assignments").apply()
        profile = null
        token = ""
        refreshToken = ""
        username = ""
        password = ""
        busy = false
        message = "Sign in using the account issued by your Project DOC administrator."
        assignments = emptyList()
        selectedSchool = null
        tab = "Overview"
    } else PersonnelPanel(profile!!,assignments,online,pending,pendingJson,uploadedFileCount,driveAccount,onConnectDrive,tab,{tab=it},selectedSchool,{selectedSchool=it;tab="Work"},
        onSignOut={
            prefs.edit().remove("profile").remove("access_token").remove("refresh_token").remove("cached_assignments").apply()
            profile = null
            token = ""
            refreshToken = ""
            username = ""
            password = ""
            busy = false
            message = "Sign in using the account issued by your Project DOC administrator."
            assignments = emptyList()
            selectedSchool = null
            tab = "Overview"
        },
        onCamera=onCamera,onGallery=onGallery,onScanner=onScanner,savePhoto=savePhoto,saveImage=saveImage,savePdf=savePdf,removeSubmission={ school,task -> val removed=removeSubmission(school,task); if(removed) done=done-"${school.schoolCatalogId}:$task"; pending=JSONArray(prefs.getString("pending_files","[]")).length(); removed },
        isDone={ school,task -> "${school.schoolCatalogId}:$task" in done },
        submissionState={ school,task ->
            val completed=JSONArray(prefs.getString("completed_files","[]"))
            val queued=JSONArray(prefs.getString("pending_files","[]"))
            fun containsTask(rows:JSONArray):Boolean=(0 until rows.length()).any { i -> rows.optJSONObject(i)?.let { it.optLong("school_catalog_id")==school.schoolCatalogId && it.optString("task")==task }==true }
            val hasUploaded=containsTask(completed)
            val hasPending=containsTask(queued)
            when { hasUploaded && hasPending->"Some Files Waiting to Sync"; hasUploaded->"Uploaded to Google Drive"; hasPending->"Saved on This Phone • Waiting to Sync"; else->"Not Yet Submitted" }
        },
        submissionFileName={ school,task ->
            val names=mutableListOf<String>()
            for(key in listOf("completed_files","pending_files")) {
                val rows=JSONArray(prefs.getString(key,"[]"))
                for(i in 0 until rows.length()) {
                    val row=rows.optJSONObject(i) ?: continue
                    if(row.optLong("school_catalog_id")==school.schoolCatalogId && row.optString("task")==task) {
                        val name=row.optString("file_name")
                        if(name.isNotBlank()) names += name
                    }
                }
            }
            names.distinct().joinToString(", ")
        },
        onSaved={ school,task -> done=done+"${school.schoolCatalogId}:$task"; pending=JSONArray(prefs.getString("pending_files","[]")).length() })
}

@Composable
private fun IntroScreen() {
    var showLogo by remember { mutableStateOf(false) }
    var moveLogo by remember { mutableStateOf(false) }
    var showWord by remember { mutableStateOf(false) }
    var fadeOut by remember { mutableStateOf(false) }
    var hideBackground by remember { mutableStateOf(false) }
    var typedWord by remember { mutableStateOf("") }
    LaunchedEffect(Unit) {
        delay(100)
        showLogo=true
        delay(1600)
        moveLogo=true
        showWord=true
        "ProjectDoc".forEach { character -> typedWord += character; delay(55) }
        delay(550)
        fadeOut=true
        delay(450)
        hideBackground=true
    }
    val logoAlpha by animateFloatAsState(if(!showLogo) 0f else if(fadeOut) 0f else 1f,animationSpec=tween(if(fadeOut)450 else 2200),label="pdLogoFade")
    val wordAlpha by animateFloatAsState(if(showWord&&!fadeOut)1f else 0f,animationSpec=tween(300),label="pdWordFade")
    val logoOffset by animateDpAsState(if(moveLogo)(-22).dp else 0.dp,animationSpec=tween(550),label="pdLogoMove")
    val backgroundAlpha by animateFloatAsState(if(hideBackground)0f else 1f,animationSpec=tween(1000),label="pdBackgroundFade")
    Box(Modifier.fillMaxSize().background(Canvas),contentAlignment=Alignment.Center) {
        Box(Modifier.fillMaxSize().background(Color.Black.copy(alpha=backgroundAlpha)))
        Column(horizontalAlignment=Alignment.CenterHorizontally,verticalArrangement=Arrangement.spacedBy(4.dp)) {
            Box(Modifier.size(92.dp).background(Color(0xFFF6F3EF),RoundedCornerShape(24.dp))
                .alpha(logoAlpha).offset(y=logoOffset),contentAlignment=Alignment.Center) {
                Image(painterResource(R.drawable.pd_logo),contentDescription="ProjectDoc PD logo",modifier=Modifier.fillMaxSize().padding(6.dp))
            }
            Text(typedWord,color=Color.White.copy(alpha=wordAlpha),fontSize=25.sp,fontWeight=FontWeight.SemiBold)
        }
    }
}

@Composable
private fun LoginScreen(
    u: String,
    onU: (String) -> Unit,
    p: String,
    onP: (String) -> Unit,
    msg: String,
    busy: Boolean,
    login: () -> Unit
) {
    Surface(Modifier.fillMaxSize(), color = Canvas) {
        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            Column(
                Modifier.fillMaxWidth()
                    .widthIn(max = 460.dp)
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = 20.dp, vertical = 18.dp),
                verticalArrangement = Arrangement.spacedBy(18.dp)
            ) {
                Row(
                    Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    Image(
                        painterResource(R.drawable.pd_logo),
                        contentDescription = "Project DOC Logo",
                        modifier = Modifier.size(54.dp)
                            .background(Color(0xFFF6F3EF), RoundedCornerShape(15.dp))
                            .padding(5.dp)
                    )
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Text("Project DOC", color = DeepNavy, fontSize = 19.sp, fontWeight = FontWeight.ExtraBold)
                        Text("Workspace Access", color = Navy, fontSize = 12.sp, fontWeight = FontWeight.Bold)
                    }
                }

                Column(
                    Modifier.fillMaxWidth()
                        .background(Color.White, RoundedCornerShape(24.dp))
                        .border(1.dp, Color(0xFFD0D8E2), RoundedCornerShape(24.dp))
                        .padding(horizontal = 20.dp, vertical = 22.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    Text("Workspace Login", color = DeepNavy, fontSize = 22.sp, fontWeight = FontWeight.Bold)
                    Text(
                        "Sign In Using the Account Issued by Your Project DOC Administrator",
                        color = Muted,
                        fontSize = 12.sp,
                        lineHeight = 17.sp
                    )
                    Spacer(Modifier.height(3.dp))
                    Text("Username", color = Muted, fontSize = 11.sp, fontWeight = FontWeight.Bold)
                    OutlinedTextField(
                        value = u,
                        onValueChange = onU,
                        modifier = Modifier.fillMaxWidth(),
                        singleLine = true,
                        placeholder = { Text("Enter your username", fontSize = 13.sp) },
                        shape = RoundedCornerShape(12.dp),
                        enabled = !busy,
                        colors = OutlinedTextFieldDefaults.colors(
                            focusedContainerColor = Color(0xFFEEF2F6),
                            unfocusedContainerColor = Color(0xFFEEF2F6),
                            focusedBorderColor = Navy,
                            unfocusedBorderColor = Color(0xFFD0D8E2)
                        )
                    )
                    Text("Password", color = Muted, fontSize = 11.sp, fontWeight = FontWeight.Bold)
                    OutlinedTextField(
                        value = p,
                        onValueChange = onP,
                        modifier = Modifier.fillMaxWidth(),
                        singleLine = true,
                        placeholder = { Text("Enter your password", fontSize = 13.sp) },
                        shape = RoundedCornerShape(12.dp),
                        enabled = !busy,
                        visualTransformation = PasswordVisualTransformation(),
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                        colors = OutlinedTextFieldDefaults.colors(
                            focusedContainerColor = Color(0xFFEEF2F6),
                            unfocusedContainerColor = Color(0xFFEEF2F6),
                            focusedBorderColor = Navy,
                            unfocusedBorderColor = Color(0xFFD0D8E2)
                        )
                    )
                    if (msg.isNotBlank()) {
                        Text(
                            msg,
                            color = if (msg.contains("failed", true) || msg.contains("enter", true)) Red else Muted,
                            fontSize = 11.sp,
                            lineHeight = 15.sp
                        )
                    }
                    Spacer(Modifier.height(3.dp))
                    Button(
                        onClick = login,
                        modifier = Modifier.fillMaxWidth().height(48.dp),
                        enabled = !busy,
                        shape = RoundedCornerShape(12.dp)
                    ) {
                        if (busy) {
                            CircularProgressIndicator(
                                Modifier.size(18.dp),
                                color = Color.White,
                                strokeWidth = 2.dp
                            )
                            Spacer(Modifier.width(9.dp))
                            Text("Signing In", fontWeight = FontWeight.Bold, fontSize = 13.sp)
                        } else {
                            Text("Login", fontWeight = FontWeight.Bold, fontSize = 13.sp)
                        }
                    }
                    Text(
                        "Account Registration Is Controlled by the Administrator.",
                        color = Muted,
                        fontSize = 10.sp,
                        textAlign = androidx.compose.ui.text.style.TextAlign.Center,
                        modifier = Modifier.fillMaxWidth().padding(top = 2.dp),
                        lineHeight = 14.sp
                    )
                }
                Text(
                    "Coverage and Scanned Files Management System",
                    color = Muted,
                    fontSize = 10.sp,
                    textAlign = androidx.compose.ui.text.style.TextAlign.Center,
                    modifier = Modifier.fillMaxWidth()
                )
            }
        }
    }
}

@Composable
private fun AdminPanel(p:DocProfile,token:String,online:Boolean,tab:String,setTab:(String)->Unit,notice:String,setNotice:(String)->Unit,scope:CoroutineScope,signOut:()->Unit) {
    var metrics by remember { mutableStateOf(JSONObject()) }; var people by remember { mutableStateOf(emptyList<DocProfile>()) }; var files by remember { mutableStateOf(emptyList<AdminFile>()) }; var activeAssignments by remember { mutableStateOf(emptyList<AdminAssignment>()) }; var assignmentSearch by remember { mutableStateOf("") }; var fileSearch by remember { mutableStateOf("") }
    val context=LocalContext.current
    val searchKeyboardOptions = remember { KeyboardOptions(keyboardType=KeyboardType.Text, imeAction=ImeAction.Search) }
    var fullName by remember { mutableStateOf("") }; var username by remember { mutableStateOf("") }; var password by remember { mutableStateOf("") }; var role by remember { mutableStateOf("coverage") }; var editingId by remember { mutableStateOf("") }; var editUsername by remember { mutableStateOf("") }; var editPassword by remember { mutableStateOf("") }
    var overviewSearch by remember { mutableStateOf("") }; var overviewExpanded by remember { mutableStateOf(false) }; var overviewPage by remember { mutableIntStateOf(0) }; var search by remember { mutableStateOf("") }; var project by remember { mutableStateOf("") }; var lot by remember { mutableStateOf("") }; var region by remember { mutableStateOf("") }; var division by remember { mutableStateOf("") }; var schoolSearch by remember { mutableStateOf("") }
    var schools by remember { mutableStateOf(emptyList<SchoolOption>()) }; var canLoadMoreSchools by remember { mutableStateOf(false) }; var pickedSchools by remember { mutableStateOf(setOf<Long>()) }; var pickedPeople by remember { mutableStateOf(setOf<String>()) }; var currentAssignmentsExpanded by remember { mutableStateOf(false) }
    var projectOptions by remember { mutableStateOf(emptyList<String>()) }
    var lotOptions by remember { mutableStateOf(emptyList<String>()) }
    var regionOptions by remember { mutableStateOf(emptyList<String>()) }
    var divisionOptions by remember { mutableStateOf(emptyList<String>()) }
    val tabs=listOf("Overview","Assign Projects","Accounts","Files")
    LaunchedEffect(token) {
        runCatching { SupabaseApi.catalogValues(token,"project_name") }.onSuccess { projectOptions=it }.onFailure { setNotice("Unable to load Project choices: ${it.message.orEmpty()}") }
    }
    LaunchedEffect(project) {
        lot=""; region=""; division=""; lotOptions=emptyList(); regionOptions=emptyList(); divisionOptions=emptyList()
        schools=emptyList(); pickedSchools=emptySet()
        if(project.isNotBlank()) runCatching { SupabaseApi.catalogValues(token,"lot_name",project=project) }.onSuccess { lotOptions=it }
    }
    LaunchedEffect(project,lot) {
        region=""; division=""; regionOptions=emptyList(); divisionOptions=emptyList(); schools=emptyList(); pickedSchools=emptySet()
        if(project.isNotBlank()&&lot.isNotBlank()) runCatching { SupabaseApi.catalogValues(token,"region",project=project,lot=lot) }.onSuccess { regionOptions=it }
    }
    LaunchedEffect(project,lot,region) {
        division=""; divisionOptions=emptyList(); schools=emptyList(); pickedSchools=emptySet()
        if(project.isNotBlank()&&lot.isNotBlank()&&region.isNotBlank()) runCatching { SupabaseApi.catalogValues(token,"division",project=project,lot=lot,region=region) }.onSuccess { divisionOptions=it }
    }
    LaunchedEffect(Unit) { runCatching { SupabaseApi.adminOverview(token) }.onSuccess{metrics=it}.onFailure{setNotice(it.message.orEmpty())}; runCatching{SupabaseApi.personnel(token)}.onSuccess{people=it}.onFailure{setNotice(it.message.orEmpty())}; runCatching{SupabaseApi.adminFiles(token)}.onSuccess{files=it}.onFailure{setNotice(it.message.orEmpty())}; runCatching{SupabaseApi.adminAssignments(token)}.onSuccess{activeAssignments=it}.onFailure{setNotice(it.message.orEmpty())} }
    Column(Modifier.fillMaxSize().background(Canvas)) {
        ProjectHeader("Admin Panel","Welcome, Project Admin","Manage Personnel, Assign Projects, View School Files",online,signOut)
        when(tab) {
            "Overview" -> LazyColumn(Modifier.weight(1f).padding(16.dp),verticalArrangement=Arrangement.spacedBy(12.dp)) {
                item{Text("Admin Control Center",color=Ink,fontSize=21.sp,fontWeight=FontWeight.Bold)}
                item{Row(horizontalArrangement=Arrangement.spacedBy(10.dp)){Metric("Active Personnel",metrics.optInt("personnel").toString(),Modifier.weight(1f));Metric("Active Lots",metrics.optInt("lots").toString(),Modifier.weight(1f))}}
                item{Row(horizontalArrangement=Arrangement.spacedBy(10.dp)){Metric("Assigned Schools",metrics.optInt("schools").toString(),Modifier.weight(1f));Metric("Drive Files",metrics.optInt("uploaded").toString(),Modifier.weight(1f))}}
                item{Heading("Active School Assignments")}
                item{OutlinedTextField(overviewSearch,{overviewSearch=it;overviewPage=0},Modifier.fillMaxWidth(),label={Text("Search Project, Lot, SID or School Name")},singleLine=true,keyboardOptions=searchKeyboardOptions)}
                val overviewRows = activeAssignments.groupBy { "${it.project}|${it.lot}|${it.schoolId}|${it.schoolName}" }.values.toList()
                    .filter { group -> overviewSearch.isBlank() || group.first().let { a -> listOf(a.project,a.lot,a.schoolId,a.schoolName).any { it.contains(overviewSearch,true) } } }
                val overviewPageCount = maxOf(1,(overviewRows.size+19)/20)
                val visibleOverviewRows = if(overviewExpanded) overviewRows.drop(overviewPage*20).take(20) else overviewRows.take(5)
                items(visibleOverviewRows) { group ->
                    val school=group.first()
                    val required=mutableSetOf<String>()
                    if(group.any{it.type.equals("coverage",true)}) required.addAll(listOf("Package/Item","Receiving Personnel","Delivery Signage"))
                    if(group.any{it.type.equals("scanner",true)}) required.addAll(listOf("Delivery Receipt (DR)","Inspection and Acceptance Report (IAR)","Inventory Transfer Report (ITR)","Certificate of Complete Delivery (CCD)"))
                    val uploaded=files.filter{it.project==school.project&&it.lot==school.lot&&it.schoolId==school.schoolId}.map{it.category}
                    val complete=required.isNotEmpty()&&required.all{task->uploaded.any{category->category.equals(task,true)||(task=="Others"&&category.startsWith("Others",true))}}
                    Column(Modifier.fillMaxWidth().background(Color(0xFFEEF2F6),RoundedCornerShape(12.dp)).border(1.dp,Color(0xFFD0D8E2),RoundedCornerShape(12.dp)).padding(12.dp),verticalArrangement=Arrangement.spacedBy(3.dp)){
                        Text("${school.schoolId} - ${school.schoolName}",fontWeight=FontWeight.Bold,color=Ink,fontSize=12.sp)
                        Text("${school.project} - ${school.lot} • ${school.region} • ${school.division}",fontSize=10.sp,color=Muted)
                        Text(if(complete)"Completed" else "In Progress",color=if(complete)Green else Red,fontWeight=FontWeight.Bold,fontSize=11.sp)
                    }
                }
                if(overviewRows.isEmpty()) item{Text("No active school assignments found.",color=Muted,fontSize=12.sp)}
                if(!overviewExpanded&&overviewRows.size>5) item{TextButton(onClick={overviewExpanded=true;overviewPage=0}){Text("Show All Active Assignments (${overviewRows.size})")}}
                if(overviewExpanded&&overviewRows.size>5) item{Row(Modifier.fillMaxWidth(),horizontalArrangement=Arrangement.SpaceBetween,verticalAlignment=Alignment.CenterVertically){
                    Text("Page ${overviewPage+1} of $overviewPageCount",color=Muted,fontSize=10.sp)
                    Row{TextButton(onClick={overviewPage=(overviewPage-1).coerceAtLeast(0)},enabled=overviewPage>0){Text("Previous")};TextButton(onClick={overviewPage=(overviewPage+1).coerceAtMost(overviewPageCount-1)},enabled=overviewPage<overviewPageCount-1){Text("Next")}}
                };TextButton(onClick={overviewExpanded=false}){Text("Show Less")}}
                if(notice.isNotBlank())item{Text(notice,color=Red,fontSize=12.sp)}
            }
            "Accounts" -> LazyColumn(Modifier.weight(1f).padding(16.dp),verticalArrangement=Arrangement.spacedBy(10.dp)) {
                item{Heading("Create Field Personnel")}
                item{OutlinedTextField(fullName,{fullName=it},Modifier.fillMaxWidth(),label={Text("Full Name")},singleLine=true)}
                item{OutlinedTextField(username,{username=it},Modifier.fillMaxWidth(),label={Text("Username")},singleLine=true)}
                item{OutlinedTextField(password,{password=it},Modifier.fillMaxWidth(),label={Text("Temporary Password (8+ characters)")},singleLine=true,visualTransformation=PasswordVisualTransformation())}
                item{Text("Personnel Access Type",fontWeight=FontWeight.SemiBold);Row{listOf("field" to "Field","coverage" to "Coverage","scanner" to "Scanner").forEach{(v,l)->FilterChip(role==v,{role=v},{Text(l)})}}}
                item{Button(onClick={scope.launch{runCatching{SupabaseApi.adminAction(token,JSONObject().put("action","create_personnel").put("full_name",fullName).put("username",username).put("password",password).put("role",role))}.onSuccess{setNotice("Account created: $username");fullName="";username="";password="";people=SupabaseApi.personnel(token)}.onFailure{setNotice(it.message.orEmpty())}}},Modifier.fillMaxWidth()){Text("Create Personnel Account")}}
                item{Heading("Active Personnel")};item{OutlinedTextField(search,{search=it},Modifier.fillMaxWidth(),label={Text("Search by Username")},singleLine=true,keyboardOptions=searchKeyboardOptions)}
                items(people.filter{it.role!="admin"&&(search.isBlank()||it.username.contains(search,true)||it.displayName.contains(search,true))}){person->
                    Column(verticalArrangement=Arrangement.spacedBy(6.dp)) {
                        PersonRow(person,
                            onToggle={scope.launch{runCatching{SupabaseApi.adminAction(token,JSONObject().put("action","set_active").put("profile_id",person.id).put("is_active",!person.active))}.onSuccess{people=SupabaseApi.personnel(token);setNotice("Account updated.")}.onFailure{setNotice(it.message.orEmpty())}}},
                            onRemove={scope.launch{runCatching{SupabaseApi.adminAction(token,JSONObject().put("action","remove_account").put("profile_id",person.id))}.onSuccess{people=SupabaseApi.personnel(token);setNotice("Account disabled; submission history preserved.")}.onFailure{setNotice(it.message.orEmpty())}}},
                            onClear={scope.launch{runCatching{SupabaseApi.adminAction(token,JSONObject().put("action","remove_assignments").put("profile_id",person.id))}.onSuccess{setNotice("All active school assignments removed.")}.onFailure{setNotice(it.message.orEmpty())}}},
                            onEdit={editingId=person.id;editUsername=person.username;editPassword=""}
                        )
                        if(editingId==person.id) Column(Modifier.fillMaxWidth().background(Color.White,RoundedCornerShape(12.dp)).padding(12.dp),verticalArrangement=Arrangement.spacedBy(8.dp)) {
                            Text("Edit Credentials",fontWeight=FontWeight.Bold,color=Ink)
                            OutlinedTextField(editUsername,{editUsername=it},Modifier.fillMaxWidth(),label={Text("Username")},singleLine=true)
                            OutlinedTextField(editPassword,{editPassword=it},Modifier.fillMaxWidth(),label={Text("New Password (leave blank to keep current)")},singleLine=true,visualTransformation=PasswordVisualTransformation())
                            Row(horizontalArrangement=Arrangement.spacedBy(8.dp)) {
                                OutlinedButton(onClick={editingId="";editPassword=""},modifier=Modifier.weight(1f)){Text("Cancel")}
                                Button(onClick={scope.launch{runCatching{SupabaseApi.adminAction(token,JSONObject().put("action","update_credentials").put("profile_id",person.id).put("username",editUsername).put("password",editPassword))}.onSuccess{people=SupabaseApi.personnel(token);setNotice("Credentials updated.");editingId="";editPassword=""}.onFailure{setNotice(it.message.orEmpty())}}},modifier=Modifier.weight(1f)){Text("Save Changes")}
                            }
                        }
                    }
                }
                if(notice.isNotBlank())item{Text(notice,color=Navy,fontSize=12.sp)}
            }
            "Assign Projects" -> LazyColumn(Modifier.weight(1f).padding(16.dp),verticalArrangement=Arrangement.spacedBy(9.dp)) {
                item{Heading("Assign Projects")}
                item{
                    Column(Modifier.fillMaxWidth().background(Color.White,RoundedCornerShape(24.dp))
                        .border(1.dp,Color(0xFFD0D8E2),RoundedCornerShape(24.dp)).padding(15.dp),
                        verticalArrangement=Arrangement.spacedBy(9.dp)) {
                        Heading("1. Select Project Details")
                        Row(horizontalArrangement=Arrangement.spacedBy(8.dp)) {
                            Column(Modifier.weight(1f)) { CatalogChoice("Project",project,projectOptions,true){project=it} }
                            Column(Modifier.weight(1f)) { CatalogChoice("Lot",lot,lotOptions,project.isNotBlank()){lot=it} }
                        }
                        Row(horizontalArrangement=Arrangement.spacedBy(8.dp)) {
                            Column(Modifier.weight(1f)) { CatalogChoice("Region",region,regionOptions,lot.isNotBlank()){region=it} }
                            Column(Modifier.weight(1f)) { CatalogChoice("Division",division,divisionOptions,region.isNotBlank()){division=it} }
                        }
                    }
                }
                item{OutlinedTextField(schoolSearch,{schoolSearch=it},Modifier.fillMaxWidth(),label={Text("5. Search Schools by SID or Name")},singleLine=true,enabled=division.isNotBlank(),keyboardOptions=searchKeyboardOptions)}
                item{OutlinedButton(onClick={scope.launch{runCatching{SupabaseApi.searchSchools(token,schoolSearch,project,lot,region,division,0)}.onSuccess{schools=it;canLoadMoreSchools=it.size==100;pickedSchools=emptySet()}.onFailure{setNotice(it.message.orEmpty())}}},Modifier.fillMaxWidth(),enabled=division.isNotBlank()){Text("Search School Catalog")}}
                if(canLoadMoreSchools) item{OutlinedButton(onClick={scope.launch{runCatching{SupabaseApi.searchSchools(token,schoolSearch,project,lot,region,division,schools.size)}.onSuccess{next->schools=schools+next;canLoadMoreSchools=next.size==100}.onFailure{setNotice(it.message.orEmpty())}}},Modifier.fillMaxWidth()){Text("Load More Schools")}}
                item {
                    Row(
                        Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        Text("Schools (${schools.size})", fontWeight = FontWeight.Bold, modifier = Modifier.weight(1f))
                        Button(
                            onClick = { pickedSchools = schools.map { it.id }.toSet() },
                            enabled = schools.isNotEmpty(),
                            contentPadding = PaddingValues(horizontal = 10.dp, vertical = 7.dp)
                        ) { Text("Select All", fontSize = 10.sp) }
                        OutlinedButton(
                            onClick = { pickedSchools = emptySet() },
                            enabled = pickedSchools.isNotEmpty(),
                            contentPadding = PaddingValues(horizontal = 10.dp, vertical = 7.dp)
                        ) { Text("Unselect All", fontSize = 10.sp) }
                    }
                }
                items(schools){s->Row(Modifier.fillMaxWidth().background(Color.White,RoundedCornerShape(12.dp)).clickable{pickedSchools=if(s.id in pickedSchools)pickedSchools-s.id else pickedSchools+s.id}.padding(8.dp),verticalAlignment=Alignment.CenterVertically){
                    Checkbox(s.id in pickedSchools,{v->pickedSchools=if(v)pickedSchools+s.id else pickedSchools-s.id})
                    Column{Text("${s.sid} - ${s.name}",fontWeight=FontWeight.Bold,fontSize=12.sp);Text("${s.project} - ${s.lot} • ${s.region} • ${s.division}",fontSize=10.sp,color=Muted)}
                }}
                item{Heading("Assign To Personnel")}
                item {
                    Row(
                        Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        Text("Accounts", fontWeight = FontWeight.Bold, modifier = Modifier.weight(1f))
                        Button(
                            onClick = { pickedPeople = people.filter { it.active && it.role != "admin" }.map { it.id }.toSet() },
                            enabled = people.any { it.active && it.role != "admin" },
                            contentPadding = PaddingValues(horizontal = 10.dp, vertical = 7.dp)
                        ) { Text("Select All", fontSize = 10.sp) }
                        OutlinedButton(
                            onClick = { pickedPeople = emptySet() },
                            enabled = pickedPeople.isNotEmpty(),
                            contentPadding = PaddingValues(horizontal = 10.dp, vertical = 7.dp)
                        ) { Text("Unselect All", fontSize = 10.sp) }
                    }
                }
                items(people.filter{it.role!="admin"}){person->
                    Row(Modifier.fillMaxWidth().background(Color(0xFFEEF2F6),RoundedCornerShape(12.dp))
                        .border(1.dp,Color(0xFFD0D8E2),RoundedCornerShape(12.dp)).padding(8.dp),
                        verticalAlignment=Alignment.CenterVertically) {
                        Checkbox(person.id in pickedPeople,{v->pickedPeople=if(v)pickedPeople+person.id else pickedPeople-person.id},enabled=person.active)
                        Column(Modifier.weight(1f),verticalArrangement=Arrangement.spacedBy(2.dp)) {
                            Text(person.displayName,fontWeight=FontWeight.Bold,color=Ink,fontSize=12.sp)
                            Text("@${person.username}",fontSize=10.sp,color=Muted,fontStyle=androidx.compose.ui.text.font.FontStyle.Italic)
                        }
                        Column(horizontalAlignment=Alignment.End,verticalArrangement=Arrangement.spacedBy(3.dp)) {
                            Text(person.role.replaceFirstChar{it.uppercase()},fontSize=10.sp,color=Navy,fontWeight=FontWeight.Bold)
                            Text(if(person.active)"Active" else "Inactive",fontSize=10.sp,
                                color=if(person.active)Green else Red,fontWeight=FontWeight.Bold)
                        }
                    }
                }
                item{Button(onClick={scope.launch{runCatching{SupabaseApi.adminAction(token,JSONObject().put("action","assign_schools").put("profile_ids",JSONArray(pickedPeople)).put("school_catalog_ids",JSONArray(pickedSchools)))}.onSuccess{setNotice("Assignments saved.");pickedPeople=emptySet();pickedSchools=emptySet();activeAssignments=SupabaseApi.adminAssignments(token);metrics=SupabaseApi.adminOverview(token)}.onFailure{setNotice(it.message.orEmpty())}}},enabled=pickedSchools.isNotEmpty()&&pickedPeople.isNotEmpty(),modifier=Modifier.fillMaxWidth()){Text("Assign Selected Schools")}}
                item{TextButton(onClick={currentAssignmentsExpanded=!currentAssignmentsExpanded},modifier=Modifier.fillMaxWidth()) {
                    Text(if(currentAssignmentsExpanded)"Hide Current Active School Assignments ▲" else "View Current Active School Assignments ▼")
                }}
                if(currentAssignmentsExpanded) {
                    item{OutlinedTextField(assignmentSearch,{assignmentSearch=it},Modifier.fillMaxWidth(),label={Text("Search by Personnel, SID, School or Project")},singleLine=true,keyboardOptions=searchKeyboardOptions)}
                    items(activeAssignments.filter { a -> val q=assignmentSearch.trim(); q.isBlank() || listOf(a.displayName,a.username,a.project,a.lot,a.schoolId,a.schoolName,a.region,a.division,a.type).any{it.contains(q,true)} }) { assignment ->
                        Row(Modifier.fillMaxWidth().background(Color(0xFFEEF2F6),RoundedCornerShape(12.dp))
                            .border(1.dp,Color(0xFFD0D8E2),RoundedCornerShape(12.dp)).padding(10.dp),verticalAlignment=Alignment.CenterVertically) {
                            Column(Modifier.weight(1f),verticalArrangement=Arrangement.spacedBy(2.dp)) {
                                Text("${assignment.schoolId} - ${assignment.schoolName}",fontWeight=FontWeight.Bold,color=Ink,fontSize=11.sp)
                                Text("${assignment.project} - ${assignment.lot} • ${assignment.region} • ${assignment.division}",fontSize=9.sp,color=Muted)
                                Text("${assignment.displayName} (@${assignment.username}) • ${assignment.type.uppercase()}",fontSize=10.sp,color=Navy)
                            }
                            TextButton(onClick={scope.launch{runCatching{SupabaseApi.adminAction(token,JSONObject().put("action","remove_assignments").put("assignment_id",assignment.id))}.onSuccess{activeAssignments=SupabaseApi.adminAssignments(token);metrics=SupabaseApi.adminOverview(token);setNotice("School assignment removed. Submitted files were preserved.")}.onFailure{setNotice(it.message.orEmpty())}}}) { Text("Remove",color=Red,fontSize=10.sp) }
                        }
                    }
                }
                if(notice.isNotBlank())item{Text(notice,color=Navy,fontSize=12.sp)}
            }
            else -> LazyColumn(Modifier.weight(1f).padding(16.dp),verticalArrangement=Arrangement.spacedBy(10.dp)){
                item{Heading("School Files")}
                item{OutlinedTextField(fileSearch,{fileSearch=it},Modifier.fillMaxWidth(),label={Text("Search Project, Lot, SID, School or File")},singleLine=true,keyboardOptions=searchKeyboardOptions)}
                items(files.filter { f -> val q=fileSearch.trim(); q.isBlank() || listOf(f.project,f.lot,f.schoolId,f.schoolName,f.fileName,f.category).any{it.contains(q,true)} }) { file ->
                    Column(Modifier.fillMaxWidth().background(Color.White,RoundedCornerShape(14.dp)).padding(12.dp)) {
                        Row(verticalAlignment=Alignment.CenterVertically) {
                            Icon(if(file.mimeType=="application/pdf") Icons.Default.PictureAsPdf else Icons.Default.Image,"File type",tint=Navy)
                            Spacer(Modifier.width(8.dp))
                            Column(Modifier.weight(1f)) {
                                Text("${file.schoolId} - ${file.schoolName}",fontWeight=FontWeight.Bold,color=Ink,fontSize=12.sp)
                                Text("${file.project} - ${file.lot} • ${file.region} • ${file.division}",fontSize=10.sp,color=Muted)
                            }
                        }
                        Spacer(Modifier.height(6.dp))
                        Text(file.category,fontWeight=FontWeight.Bold,color=Navy,fontSize=12.sp)
                        Text(file.fileName,color=Ink,fontSize=11.sp)
                        Text("Uploaded By: ${file.uploader}",color=Muted,fontSize=10.sp)
                        Text("Review Status: ${file.reviewStatus}",color=if(file.reviewStatus=="Approved")Green else if(file.reviewStatus=="Needs Revision")Red else Navy,fontWeight=FontWeight.Bold,fontSize=11.sp)
                        Row(horizontalArrangement=Arrangement.spacedBy(6.dp)) {
                            OutlinedButton(onClick={if(file.driveUrl.isNotBlank()) runCatching{context.startActivity(Intent(Intent.ACTION_VIEW,Uri.parse(file.driveUrl)))}.onFailure{setNotice("Unable to open Drive file.")} },enabled=file.driveUrl.isNotBlank(),modifier=Modifier.weight(1f)){Text("View File",fontSize=10.sp)}
                            OutlinedButton(onClick={scope.launch{runCatching{SupabaseApi.reviewFile(token,file.id,"Approved")}.onSuccess{files=SupabaseApi.adminFiles(token);metrics=SupabaseApi.adminOverview(token);setNotice("File approved.")}.onFailure{setNotice(it.message.orEmpty())}}},modifier=Modifier.weight(1f)){Text("Approve",fontSize=10.sp)}
                            OutlinedButton(onClick={scope.launch{runCatching{SupabaseApi.reviewFile(token,file.id,"Needs Revision")}.onSuccess{files=SupabaseApi.adminFiles(token);metrics=SupabaseApi.adminOverview(token);setNotice("Marked for revision.")}.onFailure{setNotice(it.message.orEmpty())}}},modifier=Modifier.weight(1f)){Text("Needs Revision",fontSize=9.sp)}
                        }
                    }
                }
                if(files.isEmpty()) item{Text("No uploaded submissions found yet.",color=Muted)}
                if(notice.isNotBlank()) item{Text(notice,color=Navy,fontSize=11.sp)}
            }
        }
        Row(Modifier.fillMaxWidth().background(Color.White).border(1.dp,Color(0xFFD0D8E2)).padding(horizontal=6.dp,vertical=6.dp),horizontalArrangement=Arrangement.spacedBy(4.dp)) { tabs.forEach { t -> val active=tab==t; Column(Modifier.weight(1f).clickable { setTab(t) }.background(if(active)Color(0xFFE6EEFF) else Color.Transparent,RoundedCornerShape(12.dp)).padding(vertical=7.dp),horizontalAlignment=Alignment.CenterHorizontally,verticalArrangement=Arrangement.spacedBy(3.dp)) { Icon(when(t){"Overview"->Icons.Default.Dashboard;"Assign Projects"->Icons.Default.Assignment;"Accounts"->Icons.Default.People;else->Icons.Default.Folder},contentDescription=t,tint=if(active)Navy else Muted,modifier=Modifier.size(18.dp)); Text(if(t=="Assign Projects")"Assign" else t,fontSize=9.sp,fontWeight=FontWeight.SemiBold,color=if(active)Navy else Muted) } } }
    }
}

@Composable
private fun PersonnelPanel(
    p:DocProfile,assignments:List<SchoolAssignment>,online:Boolean,pending:Int,pendingJson:String,uploadedCount:Int,driveAccount:String,onConnectDrive:()->Unit,tab:String,setTab:(String)->Unit,
    selected:SchoolAssignment?,select:(SchoolAssignment)->Unit,onSignOut:()->Unit,
    onCamera:(((String)->Unit,(Uri)->Unit)->Unit),onGallery:(((Uri)->Unit)->Unit),onScanner:((String,Int,String,(Uri)->Unit)->Unit),
    savePhoto:(String,SchoolAssignment,String)->String,saveImage:(Uri,SchoolAssignment,String)->String,savePdf:(Uri,SchoolAssignment,String,String)->String,removeSubmission:(SchoolAssignment,String)->Boolean,
    isDone:(SchoolAssignment,String)->Boolean,submissionState:(SchoolAssignment,String)->String,submissionFileName:(SchoolAssignment,String)->String,onSaved:(SchoolAssignment,String)->Unit
) {
    val searchKeyboardOptions = remember { KeyboardOptions(keyboardType=KeyboardType.Text, imeAction=ImeAction.Search) }
    var search by remember{mutableStateOf("")};var filter by remember{mutableStateOf("All Schools")};var message by remember{mutableStateOf("")};var instructionTask by remember{mutableStateOf("")};var otherType by remember{mutableStateOf("SN")};var customOther by remember{mutableStateOf("")};var pageLimit by remember{mutableIntStateOf(20)};var paperSize by remember{mutableStateOf("A4")};var scannerMode by remember{mutableStateOf("Automatic")}
    val canPhoto=p.role=="coverage"||p.role=="field";val canScan=p.role=="scanner"||p.role=="field"
    val schools=assignments.filter{(p.role=="field")||(canPhoto&&it.type=="coverage")||(canScan&&it.type=="scanner")}.distinctBy{it.schoolCatalogId}
    val tasks=buildList{if(canPhoto)addAll(listOf("Package/Item","Receiving Personnel","Delivery Signage"));if(canScan)addAll(listOf("Delivery Receipt (DR)","Inspection and Acceptance Report (IAR)","Inventory Transfer Report (ITR)","Certificate of Complete Delivery (CCD)","Others"))}
    var page by remember{mutableIntStateOf(0)}
    var queueExpanded by remember{mutableStateOf(false)}
    var queuePage by remember{mutableIntStateOf(0)}
    val pendingBySchool=remember(pendingJson) {
        val rows=JSONArray(pendingJson)
        val grouped=linkedMapOf<String,JSONObject>()
        for(i in 0 until rows.length()) {
            val row=rows.optJSONObject(i) ?: continue
            val key=row.optString("school_catalog_id").ifBlank { row.optString("school_id") }
            val entry=grouped.getOrPut(key) {
                JSONObject().put("school_id",row.optString("school_id"))
                    .put("school_name",row.optString("school_name")).put("project",row.optString("project"))
                    .put("files",0)
            }
            entry.put("files",entry.optInt("files")+1)
        }
        grouped.values.toList()
    }
    val queuePages=maxOf(1,(pendingBySchool.size+19)/20)
    val visibleQueue=if(queueExpanded) pendingBySchool.drop(queuePage*20).take(20) else pendingBySchool.take(5)
    LaunchedEffect(search,filter){page=0}
    val shown=schools.filter{s->
        (search.isBlank()||listOf(s.project,s.lot,s.schoolId,s.schoolName,s.region,s.division).any{it.contains(search,true)}) &&
        when(filter){"Incomplete"->tasks.any{!isDone(s,it)};"Submitted"->tasks.isNotEmpty()&&tasks.all{isDone(s,it)};else->true}
    }
    val visibleSchools=shown.drop(page*20).take(20)
    Column(Modifier.fillMaxSize().background(Canvas)) {
        if(tab!="Work") ProjectHeader("Field Operations","Welcome, ${p.displayName}","Tasks Summary, View Assigned Schools, Capture and Upload Assigned Tasks",online,onSignOut,
            trailingText=if(pending>0) "$pending File(s) Waiting" else null)
        if(tab=="Work"&&selected!=null){
            Column(Modifier.weight(1f)){
                val completed=tasks.count{isDone(selected,it)}
                Column(Modifier.fillMaxWidth().padding(horizontal=12.dp,vertical=8.dp)
                    .background(Color.White,RoundedCornerShape(24.dp)).border(1.dp,Color(0xFFD0D8E2),RoundedCornerShape(24.dp))
                    .padding(horizontal=15.dp,vertical=13.dp),verticalArrangement=Arrangement.spacedBy(6.dp)) {
                    Row(Modifier.fillMaxWidth(),verticalAlignment=Alignment.CenterVertically) {
                        TextButton(onClick={setTab("Assigned Schools")},contentPadding=PaddingValues(horizontal=6.dp,vertical=3.dp)) {
                            Icon(Icons.Default.ArrowBack,contentDescription=null,modifier=Modifier.size(14.dp))
                            Spacer(Modifier.width(3.dp)); Text("Assigned Schools",fontSize=11.sp)
                        }
                        Spacer(Modifier.weight(1f))
                        Surface(color=Color(0xFFE6EEFF),shape=RoundedCornerShape(999.dp)) {
                            Text("ID: ${selected.schoolId}",color=Navy,fontSize=10.sp,fontWeight=FontWeight.Bold,
                                modifier=Modifier.padding(horizontal=9.dp,vertical=5.dp))
                        }
                    }
                    Text(selected.schoolName,fontWeight=FontWeight.Bold,color=Ink,fontSize=17.sp)
                    Text("${selected.project} - ${selected.lot} - ${selected.division}",fontSize=10.sp,color=Muted,
                        fontStyle=androidx.compose.ui.text.font.FontStyle.Italic)
                    Column(Modifier.fillMaxWidth().padding(top=4.dp),verticalArrangement=Arrangement.spacedBy(5.dp)) {
                        Row(verticalAlignment=Alignment.CenterVertically) {
                            Text("Evidence Checklist",fontWeight=FontWeight.Bold,fontSize=11.sp,color=Ink,modifier=Modifier.weight(1f))
                            Text("$completed of ${tasks.size} Completed",color=Ink,fontWeight=FontWeight.Bold,fontSize=11.sp)
                        }
                        val progress=if(tasks.isEmpty()) 0f else completed.toFloat()/tasks.size.toFloat()
                        Box(Modifier.fillMaxWidth().height(8.dp).background(Color(0xFFDFE6EE),RoundedCornerShape(999.dp))) {
                            Box(Modifier.fillMaxHeight().fillMaxWidth(progress).background(Navy,RoundedCornerShape(999.dp)))
                        }
                    }
                }
                LazyColumn(Modifier.weight(1f).padding(12.dp),verticalArrangement=Arrangement.spacedBy(9.dp)){
                    items(tasks){task->
                        val photo=task=="Package/Item"||task=="Receiving Personnel"||task=="Delivery Signage"
                        val complete=isDone(selected,task)
                        Column(Modifier.fillMaxWidth().background(Color(0xFFEEF2F6),RoundedCornerShape(12.dp))
                            .border(1.dp,Color(0xFFD0D8E2),RoundedCornerShape(12.dp)).padding(11.dp)){
                            Row(verticalAlignment=Alignment.CenterVertically){Text(task,fontWeight=FontWeight.Black,color=Ink,modifier=Modifier.weight(1f));IconButton(onClick={instructionTask=task}){Icon(Icons.Default.Info,"Instructions",tint=Muted)}}
                            Text(if(photo)"Delivered Boxes & Equipments" else "Scanned Document • PDF",fontSize=10.sp,color=Muted)
                            if(!photo) {
                                Text("Scanner Capture Mode",fontSize=10.sp,fontWeight=FontWeight.Bold,color=Ink)
                                Row(horizontalArrangement=Arrangement.spacedBy(5.dp)) {
                                    listOf("Automatic","Manual").forEach { mode -> FilterChip(scannerMode==mode,{scannerMode=mode},{Text(mode,fontSize=9.sp)}) }
                                }
                                Text(if(scannerMode=="Automatic") "ML Scanner • Auto capture • Crop • Rotate • Filters • Cleanup" else "Manual Camera • Capture each page • Remove last page • Build PDF",fontSize=9.sp,color=Navy,fontWeight=FontWeight.SemiBold)
                                Row(horizontalArrangement=Arrangement.spacedBy(5.dp)) {
                                    listOf(5,10,20,30).forEach { limit -> FilterChip(pageLimit==limit,{pageLimit=limit},{Text("${limit} Pages",fontSize=9.sp)}) }
                                }
                                Text("PDF Paper Size",fontSize=10.sp,fontWeight=FontWeight.Bold,color=Ink)
                                Row(horizontalArrangement=Arrangement.spacedBy(5.dp)) {
                                    listOf("A4","Letter","8.5 x 14").forEach { size -> FilterChip(paperSize==size,{paperSize=size},{Text(size,fontSize=9.sp)}) }
                                }
                            }
                            if(task=="Others") {
                                Text("Other Document Type",fontSize=10.sp,fontWeight=FontWeight.Bold,color=Ink)
                                Row(horizontalArrangement=Arrangement.spacedBy(4.dp)) {
                                    listOf("SN","ID","Memo","Autho","Custom Task").forEach { value -> FilterChip(otherType==value,{otherType=value},{Text(value,fontSize=9.sp)}) }
                                }
                                if(otherType=="Custom Task") OutlinedTextField(customOther,{customOther=it},Modifier.fillMaxWidth(),label={Text("Custom Task Name")},singleLine=true)
                            }
                            val submissionStatus=submissionState(selected,task)
                            val fileName=submissionFileName(selected,task)
                            Surface(
                                color=if(submissionStatus=="Uploaded to Google Drive")Color(0xFFE6F4EC) else if(complete)Color(0xFFE6EEFF) else Color(0xFFFDECEA),
                                shape=RoundedCornerShape(999.dp),
                                border=androidx.compose.foundation.BorderStroke(1.dp,if(submissionStatus=="Uploaded to Google Drive")Color(0xFFB7E1C7) else if(complete)Color(0xFFC2D6FF) else Color(0xFFF3C1BE))
                            ) {
                                Text("Status: $submissionStatus",color=if(submissionStatus=="Uploaded to Google Drive")Green else if(complete)Navy else Red,
                                    fontWeight=FontWeight.Bold,fontSize=10.sp,modifier=Modifier.padding(horizontal=8.dp,vertical=4.dp))
                            }
                            Text("File Name: ${fileName.ifBlank{"—"}}",fontSize=10.sp,color=Muted)
                            Row(horizontalArrangement=Arrangement.spacedBy(6.dp)){
                                OutlinedButton(onClick={if(removeSubmission(selected,task))message="Local submission removed." else message="No local file found."},enabled=complete,modifier=Modifier.weight(1f)){Text("Remove Submission",fontSize=9.sp)}
                                Button(onClick={
                                    val taskSchool=assignments.firstOrNull{it.schoolCatalogId==selected.schoolCatalogId && it.type==if(photo)"coverage" else "scanner"} ?: selected
                                    if(photo) onCamera(
                                        { b -> runCatching{savePhoto(b,taskSchool,task)}.onSuccess{onSaved(selected,task);message="Saved locally: $it"}.onFailure{message=it.message.orEmpty()} },
                                        { uri -> runCatching{saveImage(uri,taskSchool,task)}.onSuccess{onSaved(selected,task);message="Saved locally: $it"}.onFailure{message=it.message.orEmpty()} }
                                    )
                                    else onScanner(scannerMode,pageLimit,paperSize){u->
                                        val documentName=if(task=="Others") "Others|" + (if(otherType=="Custom Task") customOther.ifBlank{"Custom Task"} else otherType) else task
                                        runCatching{savePdf(u,taskSchool,documentName,paperSize)}.onSuccess{onSaved(selected,task);message="Saved locally: $it"}.onFailure{message=it.message.orEmpty()}
                                    }
                                },modifier=Modifier.weight(1f)){Text(if(photo) { if(complete) "Retake" else "Capture" } else if(task=="Others") "Add File" else if(complete) "Retake Scan" else "Open Scanner",fontSize=10.sp)}
                            }
                        }
                    }
                    if(message.isNotBlank())item{Text(message,color=Navy,fontSize=11.sp)}
                }
            }
        } else when(tab){
            "Overview"->LazyColumn(Modifier.weight(1f).padding(12.dp),verticalArrangement=Arrangement.spacedBy(12.dp)){
                item{
                    Row(horizontalArrangement=Arrangement.spacedBy(9.dp)) {
                        Metric("Total Assigned Schools",schools.size.toString(),Modifier.weight(1f))
                        Metric("Total Synced / Uploaded",uploadedCount.toString(),Modifier.weight(1f))
                    }
                }
                item{
                    Row(horizontalArrangement=Arrangement.spacedBy(9.dp)) {
                        Metric("Unsynced / Pending",pending.toString(),Modifier.weight(1f))
                        Column(Modifier.weight(1f).background(Color(0xFFEEF2F6),RoundedCornerShape(18.dp))
                            .border(1.dp,Color(0xFFD0D8E2),RoundedCornerShape(18.dp)).padding(11.dp),
                            verticalArrangement=Arrangement.spacedBy(5.dp)) {
                            Row(verticalAlignment=Alignment.CenterVertically) {
                                Text("Google Drive",fontSize=11.sp,fontWeight=FontWeight.Bold,color=Ink,modifier=Modifier.weight(1f))
                                Box(Modifier.size(8.dp).background(if(driveAccount.isBlank())Red else Green,RoundedCornerShape(50.dp)))
                            }
                            Text(if(driveAccount.isBlank())"Disconnected" else "Connected",fontSize=11.sp,
                                color=if(driveAccount.isBlank())Red else Green,fontWeight=FontWeight.Bold)
                            OutlinedButton(onClick=onConnectDrive,contentPadding=PaddingValues(horizontal=8.dp,vertical=5.dp)) {
                                Text(if(driveAccount.isBlank())"Sign In Google" else "Reconnect",fontSize=9.sp)
                            }
                        }
                    }
                }
                item{
                    Column(Modifier.fillMaxWidth().background(Color.White,RoundedCornerShape(24.dp))
                        .border(1.dp,Color(0xFFD0D8E2),RoundedCornerShape(24.dp)).padding(15.dp),
                        verticalArrangement=Arrangement.spacedBy(9.dp)) {
                        Row(verticalAlignment=Alignment.CenterVertically) {
                            Column(Modifier.weight(1f)) {
                                Text("Offline Upload Queue",fontSize=14.sp,fontWeight=FontWeight.Bold,color=Ink)
                                Text("$pending File(s) Waiting",fontSize=11.sp,color=Muted,
                                    fontStyle=androidx.compose.ui.text.font.FontStyle.Italic)
                            }
                            if(pending>0) Text("LOCAL",fontSize=9.sp,fontWeight=FontWeight.Bold,color=Navy,
                                modifier=Modifier.background(Color(0xFFE6EEFF),RoundedCornerShape(999.dp)).padding(horizontal=8.dp,vertical=4.dp))
                        }
                        if(visibleQueue.isEmpty()) {
                            Text("No pending files on this phone.",color=Muted,fontSize=11.sp,
                                modifier=Modifier.fillMaxWidth().padding(vertical=8.dp),
                                textAlign=androidx.compose.ui.text.style.TextAlign.Center)
                        } else {
                            visibleQueue.forEach { q ->
                                Column(Modifier.fillMaxWidth().background(Color(0xFFEEF2F6),RoundedCornerShape(12.dp))
                                    .border(1.dp,Color(0xFFD0D8E2),RoundedCornerShape(12.dp)).padding(10.dp),
                                    verticalArrangement=Arrangement.spacedBy(3.dp)) {
                                    Row(verticalAlignment=Alignment.CenterVertically) {
                                        Text("(${q.optString("school_id")}) ${q.optString("school_name")}",
                                            color=Ink,fontSize=12.sp,fontWeight=FontWeight.Bold,modifier=Modifier.weight(1f))
                                        Text("${q.optInt("files")} Waiting",color=Color(0xFF9A5700),fontSize=10.sp,fontWeight=FontWeight.Bold)
                                    }
                                    Text("Phone Storage > ${q.optString("project")}_${q.optString("school_id")}_${q.optString("school_name")}",
                                        color=Muted,fontSize=10.sp,fontStyle=androidx.compose.ui.text.font.FontStyle.Italic)
                                }
                            }
                        }
                        if(pendingBySchool.size>5) {
                            TextButton(onClick={queueExpanded=!queueExpanded;queuePage=0},modifier=Modifier.fillMaxWidth()) {
                                Text(if(queueExpanded)"Show Less ▲" else "Show All (${pendingBySchool.size}) ▼")
                            }
                        }
                        if(queueExpanded&&queuePages>1) {
                            Row(Modifier.fillMaxWidth(),horizontalArrangement=Arrangement.SpaceBetween,verticalAlignment=Alignment.CenterVertically) {
                                Text("Page ${queuePage+1} of $queuePages",fontSize=10.sp,color=Muted)
                                Row {
                                    TextButton(onClick={queuePage=(queuePage-1).coerceAtLeast(0)},enabled=queuePage>0){Text("Previous")}
                                    TextButton(onClick={queuePage=(queuePage+1).coerceAtMost(queuePages-1)},enabled=queuePage<queuePages-1){Text("Next")}
                                }
                            }
                        }
                    }
                }
                if(message.isNotBlank())item{Text(message,color=Navy,fontSize=11.sp)}
            }
            else->LazyColumn(Modifier.weight(1f).padding(14.dp),verticalArrangement=Arrangement.spacedBy(9.dp)){
                item{OutlinedTextField(search,{search=it},Modifier.fillMaxWidth(),label={Text("Search Assigned Schools")},singleLine=true,keyboardOptions=searchKeyboardOptions)}
                item{Row(horizontalArrangement=Arrangement.spacedBy(5.dp)){listOf("All Schools","Incomplete","Submitted").forEach{v->FilterChip(filter==v,{filter=v},{Text(v,fontSize=10.sp)})}}}
                items(visibleSchools){s->val completed=tasks.count{isDone(s,it)};val complete=tasks.isNotEmpty()&&completed==tasks.size;Column(Modifier.fillMaxWidth().background(Color.White,RoundedCornerShape(24.dp)).border(1.dp,Color(0xFFD0D8E2),RoundedCornerShape(24.dp)).padding(13.dp)){
                    Text("${s.schoolId} - ${s.schoolName}",fontWeight=FontWeight.Bold,color=Ink,fontSize=13.sp);Text("${s.project} - ${s.lot}",color=Muted,fontSize=10.sp);Text("Region: ${s.region} • Division: ${s.division}",color=Muted,fontSize=10.sp)
                    Text("$completed of ${tasks.size} Completed",color=Navy,fontSize=10.sp,fontWeight=FontWeight.Bold)
                    Text("Status: ${if(complete)"Completed" else "Incomplete"}",color=if(complete)Green else Red,fontSize=11.sp,fontWeight=FontWeight.Bold)
                    Spacer(Modifier.height(7.dp));Button(onClick={select(s)},Modifier.fillMaxWidth()){Text(if(p.role=="coverage")"Start Photo Coverage" else if(p.role=="scanner")"Start Document Scanner" else "Start Work")}
                }}
                item{Row(Modifier.fillMaxWidth(),horizontalArrangement=Arrangement.SpaceBetween,verticalAlignment=Alignment.CenterVertically){Text("Page ${page+1} of ${maxOf(1,(shown.size+19)/20)}",color=Muted,fontSize=10.sp);Row{TextButton(onClick={page=(page-1).coerceAtLeast(0)},enabled=page>0){Text("Previous")};TextButton(onClick={page=(page+1).coerceAtMost(((shown.size-1).coerceAtLeast(0))/20)},enabled=(page+1)*20<shown.size){Text("Next")}}}}
                if(shown.isEmpty())item{Text("No assigned schools match this search.",color=Muted)}
            }
        }
        if(instructionTask.isNotBlank()) {
            val instruction=when(instructionTask) {
                "Package/Item" -> "Capture a clear landscape photo of the delivered packages, boxes, or equipment. Keep labels and the delivered items visible."
                "Receiving Personnel" -> "Capture the receiving personnel at the delivery location. Make sure the person and handover context are clearly visible."
                "Delivery Signage" -> "Capture the delivery location signage so the school or delivery site can be identified."
                "Delivery Receipt (DR)" -> "Scan every page of the signed Delivery Receipt. Check page order, crop edges, and text readability before saving."
                "Inspection and Acceptance Report (IAR)" -> "Scan every page of the Inspection and Acceptance Report, including signatures and attachments."
                "Inventory Transfer Report (ITR)" -> "Scan every page of the Inventory Transfer Report and verify that all item details are readable."
                "Certificate of Complete Delivery (CCD)" -> "Scan the complete Certificate of Complete Delivery, including all pages and signatures."
                else -> "Choose the correct document type, scan all required pages, and check page order and readability before saving. You may add multiple files under Others."
            }
            AlertDialog(onDismissRequest={instructionTask=""},title={Text(instructionTask)},text={Text(instruction)},confirmButton={TextButton(onClick={instructionTask=""}){Text("Got It")}})
        }
        Row(Modifier.fillMaxWidth().background(Color.White).border(1.dp,Color(0xFFD0D8E2)).padding(horizontal=6.dp,vertical=6.dp),horizontalArrangement=Arrangement.spacedBy(4.dp)) { listOf("Overview","Assigned Schools","Work").forEach { v -> val active=tab==v; Column(Modifier.weight(1f).clickable { if(v!="Work"||selected!=null)setTab(v) }.background(if(active)Color(0xFFE6EEFF) else Color.Transparent,RoundedCornerShape(12.dp)).padding(vertical=7.dp),horizontalAlignment=Alignment.CenterHorizontally,verticalArrangement=Arrangement.spacedBy(3.dp)) { Icon(when(v){"Overview"->Icons.Default.Dashboard;"Assigned Schools"->Icons.Default.School;else->Icons.Default.Work},contentDescription=v,tint=if(active)Navy else Muted,modifier=Modifier.size(18.dp)); Text(if(v=="Assigned Schools")"Assigned" else v,fontSize=9.sp,fontWeight=FontWeight.SemiBold,color=if(active)Navy else Muted) } } }
    }
}

private fun onGalleryForTask(
    launch:(((Uri)->Unit)->Unit),school:SchoolAssignment,task:String,save:(Uri,SchoolAssignment,String)->String,
    done:(SchoolAssignment,String)->Boolean,saved:(SchoolAssignment,String)->Unit,notice:(String)->Unit
):()->Unit = {
    launch { uri -> runCatching{save(uri,school,task)}.onSuccess{saved(school,task);notice("Saved locally: $it")}.onFailure{notice(it.message.orEmpty())} }
}

@Composable
private fun ProjectHeader(kicker:String,welcome:String,subtitle:String,online:Boolean,onSignOut:()->Unit,trailingText:String?=null) {
    Surface(
        modifier=Modifier.fillMaxWidth().padding(start=12.dp,end=12.dp,top=12.dp,bottom=6.dp),
        color=Color.White,shape=RoundedCornerShape(24.dp),
        border=androidx.compose.foundation.BorderStroke(1.dp,Color(0xFFD0D8E2))
    ) {
        Column(Modifier.padding(horizontal=15.dp,vertical=13.dp),verticalArrangement=Arrangement.spacedBy(5.dp)) {
            Row(verticalAlignment=Alignment.CenterVertically) {
                Row(Modifier.weight(1f),verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(7.dp)) {
                    Image(painterResource(R.drawable.pd_logo),contentDescription="PD",
                        modifier=Modifier.size(26.dp).background(Color(0xFFF6F3EF),RoundedCornerShape(8.dp)).padding(2.dp))
                    Text(kicker.uppercase(),color=Navy,fontSize=11.sp,fontWeight=FontWeight.Bold,letterSpacing=0.5.sp)
                }
                TextButton(onClick=onSignOut,contentPadding=PaddingValues(horizontal=8.dp,vertical=3.dp)) {
                    Icon(Icons.Default.Logout,contentDescription=null,tint=Muted,modifier=Modifier.size(14.dp))
                    Spacer(Modifier.width(4.dp))
                    Text("Sign Out",color=Ink,fontSize=11.sp,fontWeight=FontWeight.Bold)
                }
            }
            Row(verticalAlignment=Alignment.Bottom) {
                Column(Modifier.weight(1f)) {
                    Text(welcome,color=Ink,fontSize=17.sp,fontWeight=FontWeight.Bold)
                    Text(subtitle,color=Muted,fontSize=10.sp,fontStyle=androidx.compose.ui.text.font.FontStyle.Italic,lineHeight=13.sp)
                }
                Surface(color=Color(0xFFEEF2F6),shape=RoundedCornerShape(999.dp),
                    border=androidx.compose.foundation.BorderStroke(1.dp,Color(0xFFD0D8E2))) {
                    Row(Modifier.padding(horizontal=10.dp,vertical=6.dp),verticalAlignment=Alignment.CenterVertically) {
                        Box(Modifier.size(8.dp).background(if(online)Green else Red,RoundedCornerShape(50.dp)))
                        Spacer(Modifier.width(6.dp))
                        Text(if(online)"Online" else "Offline",color=Ink,fontSize=11.sp,fontWeight=FontWeight.Bold)
                    }
                }
            }
            if(!trailingText.isNullOrBlank()) Text(trailingText,color=Muted,fontSize=10.sp,
                fontStyle=androidx.compose.ui.text.font.FontStyle.Italic)
        }
    }
}

@Composable
private fun CatalogChoice(label:String,selected:String,options:List<String>,enabled:Boolean,onSelect:(String)->Unit) {
    var expanded by remember(label,selected) { mutableStateOf(false) }
    Column(Modifier.fillMaxWidth()) {
        Text(label,color=Ink,fontWeight=FontWeight.SemiBold,fontSize=11.sp)
        Box(Modifier.fillMaxWidth()) {
            OutlinedButton(onClick={expanded=true},enabled=enabled&&options.isNotEmpty(),modifier=Modifier.fillMaxWidth(),
                shape=RoundedCornerShape(12.dp),contentPadding=PaddingValues(horizontal=14.dp,vertical=13.dp)) {
                Text(selected.ifBlank { if(enabled) "Choose $label" else "Choose previous level first" },
                    modifier=Modifier.weight(1f),textAlign=androidx.compose.ui.text.style.TextAlign.Start,color=if(selected.isBlank())Muted else Ink)
                Icon(Icons.Default.ArrowDropDown,"Choose $label")
            }
            DropdownMenu(expanded=expanded,onDismissRequest={expanded=false},modifier=Modifier.fillMaxWidth(0.88f).heightIn(max=320.dp)) {
                options.forEach { option ->
                    DropdownMenuItem(text={Text(option)},onClick={expanded=false;onSelect(option)})
                }
            }
        }
    }
}

@Composable private fun Metric(label:String,value:String,modifier:Modifier=Modifier){
    Column(modifier.background(Color(0xFFEEF2F6),RoundedCornerShape(18.dp))
        .border(1.dp,Color(0xFFD0D8E2),RoundedCornerShape(18.dp)).padding(11.dp)) {
        Text(value,color=Ink,fontWeight=FontWeight.ExtraBold,fontSize=23.sp)
        Text(label,color=Muted,fontSize=10.sp,lineHeight=13.sp)
    }
}
@Composable private fun Heading(text:String){Text(text,color=Ink,fontWeight=FontWeight.Bold,fontSize=16.sp)}
@Composable private fun PersonRow(p:DocProfile,onToggle:(()->Unit)?=null,onRemove:(()->Unit)?=null,onClear:(()->Unit)?=null,onEdit:(()->Unit)?=null){
    Column(Modifier.fillMaxWidth().background(Color(0xFFEEF2F6),RoundedCornerShape(12.dp))
        .border(1.dp,Color(0xFFD0D8E2),RoundedCornerShape(12.dp)).padding(11.dp)){
        Row(verticalAlignment=Alignment.CenterVertically){Column(Modifier.weight(1f)){Text(p.displayName,fontWeight=FontWeight.Bold,color=Ink,fontSize=12.sp);Text("@${p.username}",color=Muted,fontSize=10.sp)};Text(p.role.uppercase(),color=Navy,fontWeight=FontWeight.Bold,fontSize=10.sp)}
        Row(verticalAlignment=Alignment.CenterVertically){Text(if(p.active)"Active" else "Inactive",color=if(p.active)Green else Red,fontSize=10.sp,modifier=Modifier.weight(1f));if(onEdit!=null)TextButton(onClick=onEdit){Text("Edit")};if(onClear!=null)TextButton(onClick=onClear){Text("Clear Assignments")};if(onToggle!=null)TextButton(onClick=onToggle){Text(if(p.active)"Disable" else "Enable")};if(onRemove!=null)TextButton(onClick=onRemove){Text("Remove",color=Red)}}
    }
}
