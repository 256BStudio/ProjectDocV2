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

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        requestedOrientation = android.content.pm.ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
        window.setFlags(WindowManager.LayoutParams.FLAG_FULLSCREEN, WindowManager.LayoutParams.FLAG_FULLSCREEN)
        setContent { MaterialTheme(colorScheme = lightColorScheme(primary = Color(0xFF1558D6))) { ManualDocumentCaptureScreen(this, intent.getIntExtra("page_limit", 20)) } }
    }

    fun bind(view: PreviewView, onError: (String) -> Unit) {
        val future = ProcessCameraProvider.getInstance(this)
        future.addListener({
            runCatching {
                val provider = future.get()
                val preview = Preview.Builder().build().also { it.setSurfaceProvider(view.surfaceProvider) }
                val imageCapture = ImageCapture.Builder().setCaptureMode(ImageCapture.CAPTURE_MODE_MAXIMIZE_QUALITY).build()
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
    Column(Modifier.fillMaxSize().background(Color(0xFF071936))) {
        Row(Modifier.fillMaxWidth().padding(14.dp), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text("Manual Document Scan", color = Color.White, fontWeight = androidx.compose.ui.text.font.FontWeight.Bold, fontSize = 18.sp)
                Text("$count of $pageLimit pages captured", color = Color(0xFFD7E2F2), fontSize = 12.sp)
            }
            TextButton(onClick = { activity.setResult(android.app.Activity.RESULT_CANCELED); activity.finish() }) { Text("Cancel", color = Color.White) }
        }
        if (permitted) AndroidView(factory = { preview }, modifier = Modifier.weight(1f).fillMaxWidth())
        else Column(Modifier.weight(1f).fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.Center) {
            Text(error.ifBlank { "Allow camera access to scan documents." }, color = Color.White)
            Button(onClick = { permission.launch(Manifest.permission.CAMERA) }) { Text("Allow Camera") }
        }
        if (error.isNotBlank()) Text(error, color = Color(0xFFFFB4AB), modifier = Modifier.padding(horizontal = 16.dp))
        Row(Modifier.fillMaxWidth().padding(12.dp), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            OutlinedButton(onClick = { activity.removeLastPage(); count = activity.pageFiles().size }, enabled = count > 0, modifier = Modifier.weight(1f)) {
                Icon(Icons.Default.Delete, contentDescription = null); Spacer(Modifier.width(4.dp)); Text("Remove Last")
            }
            Button(onClick = { busy = true; activity.capturePage { file -> busy = false; if (file == null) error = "Capture failed." else { count = activity.pageFiles().size; error = "" } } },
                enabled = permitted && !busy && count < pageLimit, modifier = Modifier.weight(1f)) {
                if (busy) CircularProgressIndicator(Modifier.size(18.dp), color = Color.White, strokeWidth = 2.dp)
                else { Icon(Icons.Default.CameraAlt, contentDescription = null); Spacer(Modifier.width(4.dp)); Text("Capture Page") }
            }
        }
        Button(onClick = { activity.finishPdf() }, enabled = count > 0, modifier = Modifier.fillMaxWidth().padding(start = 12.dp, end = 12.dp, bottom = 14.dp)) {
            Text("Finish PDF • $count Page(s)")
        }
    }
}
