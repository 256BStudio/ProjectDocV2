package com.projectdoc.v2

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.pdf.PdfDocument
import android.os.Bundle
import android.view.WindowManager
import android.view.OrientationEventListener
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageCapture
import androidx.camera.core.ImageCaptureException
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CameraAlt
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import java.io.File

class ManualDocumentCaptureActivity : ComponentActivity() {
    private var capture: ImageCapture? = null
    private val pages = mutableListOf<File>()
    var portraitPosition by mutableStateOf(false)
        private set
    private var orientationListener: OrientationEventListener? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        requestedOrientation = android.content.pm.ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
        WindowCompat.setDecorFitsSystemWindows(window, false)
        window.setFlags(WindowManager.LayoutParams.FLAG_FULLSCREEN, WindowManager.LayoutParams.FLAG_FULLSCREEN)
        window.navigationBarColor = android.graphics.Color.TRANSPARENT
        WindowInsetsControllerCompat(window, window.decorView).isAppearanceLightNavigationBars = false
        orientationListener = object : OrientationEventListener(this) {
            override fun onOrientationChanged(orientation: Int) {
                if (orientation == ORIENTATION_UNKNOWN) return
                val valid = orientation >= 330 || orientation <= 30 || orientation in 150..210
                if (portraitPosition != valid) portraitPosition = valid
            }
        }
        setContent { MaterialTheme(colorScheme = lightColorScheme(primary = Color(0xFF1558D6))) { ManualDocumentCaptureScreen(this, intent.getIntExtra("page_limit", 20)) } }
    }

    override fun onResume() {
        super.onResume()
        orientationListener?.enable()
    }

    override fun onPause() {
        orientationListener?.disable()
        super.onPause()
    }
    }

    fun bind(view: PreviewView, onError: (String) -> Unit) {
        val future = ProcessCameraProvider.getInstance(this)
        future.addListener({
            runCatching {
                val provider = future.get()
                val preview = Preview.Builder().build().also { it.setSurfaceProvider(view.surfaceProvider) }
                val imageCapture = ImageCapture.Builder()
                    .setCaptureMode(ImageCapture.CAPTURE_MODE_MAXIMIZE_QUALITY)
                    .setTargetRotation(view.display.rotation)
                    .build()
                capture = imageCapture
                provider.unbindAll()
                provider.bindToLifecycle(this, CameraSelector.DEFAULT_BACK_CAMERA, preview, imageCapture)
            }.onFailure { onError(it.message ?: "Camera could not start.") }
        }, ContextCompat.getMainExecutor(this))
    }

    fun capturePage(onResult: (File?) -> Unit) {
        val useCase = capture ?: run { onResult(null); return }
        val file = File(cacheDir, "projectdoc_page_${System.currentTimeMillis()}.jpg")
        useCase.takePicture(ImageCapture.OutputFileOptions.Builder(file).build(), ContextCompat.getMainExecutor(this),
            object : ImageCapture.OnImageSavedCallback {
                override fun onImageSaved(output: ImageCapture.OutputFileResults) { pages.add(file); onResult(file) }
                override fun onError(exception: ImageCaptureException) { file.delete(); onResult(null) }
            })
    }

    fun pageFiles(): List<File> = pages.toList()
    fun removeLastPage() { pages.removeLastOrNull()?.delete() }

    fun finishPdf() {
        if (pages.isEmpty()) return
        val size = intent.getStringExtra("paper_size") ?: "A4"
        val dimensions = when (size) { "Letter" -> 612 to 792; "8.5 x 14", "Legal" -> 612 to 1008; else -> 595 to 842 }
        val document = PdfDocument()
        try {
            pages.forEachIndexed { index, file ->
                val info = PdfDocument.PageInfo.Builder(dimensions.first, dimensions.second, index + 1).create()
                val page = document.startPage(info)
                page.canvas.drawColor(android.graphics.Color.WHITE)
                val bitmap = BitmapFactory.decodeFile(file.absolutePath) ?: error("Unable to read captured page.")
                val fit = minOf(dimensions.first.toFloat() / bitmap.width, dimensions.second.toFloat() / bitmap.height)
                val width = bitmap.width * fit
                val height = bitmap.height * fit
                val destination = RectF((dimensions.first - width) / 2f, (dimensions.second - height) / 2f,
                    (dimensions.first + width) / 2f, (dimensions.second + height) / 2f)
                page.canvas.drawBitmap(bitmap, null, destination, Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG))
                document.finishPage(page)
                bitmap.recycle()
            }
            val output = File(cacheDir, "projectdoc_manual_${System.currentTimeMillis()}.pdf")
            output.outputStream().use { document.writeTo(it) }
            setResult(RESULT_OK, Intent().putExtra("manual_pdf_path", output.absolutePath))
            finish()
        } catch (error: Exception) {
            android.widget.Toast.makeText(this, error.message ?: "Could not create PDF.", android.widget.Toast.LENGTH_LONG).show()
        } finally {
            document.close()
        }
    }

    override fun onDestroy() {
        if (!isChangingConfigurations) pages.forEach { it.delete() }
        super.onDestroy()
    }
}

@Composable
private fun ManualDocumentCaptureScreen(activity: ManualDocumentCaptureActivity, pageLimit: Int) {
    var permitted by remember { mutableStateOf(ContextCompat.checkSelfPermission(activity, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) }
    var count by remember { mutableIntStateOf(0) }
    var error by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    val preview = remember { PreviewView(activity).apply { scaleType = PreviewView.ScaleType.FIT_CENTER } }
    val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        permitted = granted
        if (!granted) error = "Camera permission is required."
    }
    LaunchedEffect(permitted) { if (permitted) activity.bind(preview) { error = it } }

    Box(Modifier.fillMaxSize().background(Color.Black)) {
        if (permitted) {
            // Preserve the entire camera frame; FIT_CENTER does not crop into or digitally zoom.
            AndroidView(factory = { preview }, modifier = Modifier.fillMaxSize())
        }

        Box(Modifier.fillMaxSize().windowInsetsPadding(WindowInsets.safeDrawing)) {
            if (!permitted) {
                Column(Modifier.align(Alignment.Center).padding(24.dp),
                    horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text(error.ifBlank { "Allow camera access to scan documents." }, color = Color.White)
                    Button(onClick = { permission.launch(Manifest.permission.CAMERA) }) { Text("Allow Camera") }
                }
            } else {
                Column(Modifier.fillMaxSize(), verticalArrangement = Arrangement.SpaceBetween) {
                    Row(
                        Modifier.fillMaxWidth().background(Color(0xD9071936), RoundedCornerShape(bottomStart = 18.dp, bottomEnd = 18.dp))
                            .padding(horizontal = 14.dp, vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(Modifier.weight(1f)) {
                            Text("Manual Document Scan", color = Color.White,
                                fontWeight = androidx.compose.ui.text.font.FontWeight.Bold, fontSize = 17.sp)
                            Text("$count of $pageLimit pages captured • Full Frame • No Zoom",
                                color = Color(0xFFD7E2F2), fontSize = 11.sp)
                        }
                        TextButton(onClick = { activity.setResult(android.app.Activity.RESULT_CANCELED); activity.finish() }) {
                            Text("Cancel", color = Color.White)
                        }
                    }

                    Column(
                        Modifier.fillMaxWidth().background(Color(0xE6071936), RoundedCornerShape(topStart = 18.dp, topEnd = 18.dp))
                            .padding(horizontal = 12.dp, vertical = 10.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        if (error.isNotBlank()) Text(error, color = Color(0xFFFFB4AB), fontSize = 11.sp)
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                            OutlinedButton(
                                onClick = { activity.removeLastPage(); count = activity.pageFiles().size },
                                enabled = count > 0 && !busy && activity.portraitPosition,
                                modifier = Modifier.weight(1f)
                            ) {
                                Icon(Icons.Default.Delete, contentDescription = null)
                                Spacer(Modifier.width(4.dp))
                                Text("Remove Last")
                            }
                            Button(
                                onClick = {
                                    if (activity.portraitPosition) {
                                        busy = true
                                        activity.capturePage { file ->
                                            busy = false
                                            if (file == null) error = "Capture failed."
                                            else { count = activity.pageFiles().size; error = "" }
                                        }
                                    }
                                },
                                enabled = activity.portraitPosition && !busy && count < pageLimit,
                                modifier = Modifier.weight(1f)
                            ) {
                                if (busy) CircularProgressIndicator(Modifier.size(18.dp), color = Color.White, strokeWidth = 2.dp)
                                else { Icon(Icons.Default.CameraAlt, contentDescription = null); Spacer(Modifier.width(4.dp)); Text("Capture Page") }
                            }
                        }
                        Button(
                            onClick = { if (activity.portraitPosition) activity.finishPdf() },
                            enabled = activity.portraitPosition && count > 0 && !busy,
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Text("Finish PDF • $count Page(s)")
                        }
                    }
                }
            }

            if (!activity.portraitPosition) {
                Box(Modifier.fillMaxSize().background(Color(0xB8071936)), contentAlignment = Alignment.Center) {
                    Column(
                        modifier = Modifier.padding(28.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Text("ROTATE YOUR PHONE", color = Color.White, fontSize = 18.sp,
                            fontWeight = androidx.compose.ui.text.font.FontWeight.ExtraBold)
                        Text(
                            "Document Scanner requires Portrait orientation. Capture, Remove, and Finish PDF are locked until your phone is upright.",
                            color = Color(0xFFE7EDF7), fontSize = 13.sp,
                            textAlign = androidx.compose.ui.text.style.TextAlign.Center
                        )
                    }
                }
            }
        }
    }
}
