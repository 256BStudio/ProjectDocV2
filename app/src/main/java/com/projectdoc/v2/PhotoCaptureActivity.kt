package com.projectdoc.v2

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.BitmapFactory
import android.os.Bundle
import android.view.WindowManager
import android.view.OrientationEventListener
import androidx.compose.ui.platform.LocalDensity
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
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CameraAlt
import androidx.compose.material.icons.filled.PhotoLibrary
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import java.io.File

class PhotoCaptureActivity : ComponentActivity() {
    private var imageCapture: ImageCapture? = null
    var landscapePosition by mutableStateOf(false)
        private set
    private var orientationListener: OrientationEventListener? = null
    private val galleryPicker = registerForActivityResult(ActivityResultContracts.GetContent()) { uri ->
        if (uri != null) {
            setResult(RESULT_OK, Intent().putExtra("gallery_uri", uri.toString()))
            finish()
        }
    }

    fun openGallery() { galleryPicker.launch("image/*") }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        requestedOrientation = android.content.pm.ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE
        WindowCompat.setDecorFitsSystemWindows(window, false)
        window.setFlags(WindowManager.LayoutParams.FLAG_FULLSCREEN, WindowManager.LayoutParams.FLAG_FULLSCREEN)
        window.navigationBarColor = android.graphics.Color.TRANSPARENT
        WindowInsetsControllerCompat(window, window.decorView).isAppearanceLightNavigationBars = false
        orientationListener = object : OrientationEventListener(this) {
            override fun onOrientationChanged(orientation: Int) {
                if (orientation == ORIENTATION_UNKNOWN) return
                val valid = orientation in 60..120 || orientation in 240..300
                if (landscapePosition != valid) landscapePosition = valid
            }
        }
        setContent { MaterialTheme(colorScheme = lightColorScheme(primary = Color(0xFF143B75))) { PhotoCaptureScreen(this) } }
    }

    override fun onResume() {
        super.onResume()
        orientationListener?.enable()
    }

    override fun onPause() {
        orientationListener?.disable()
        super.onPause()
    }

    override fun onDestroy() {
        orientationListener?.disable()
        super.onDestroy()
    }
    }

    fun bindCamera(view: PreviewView, onError: (String) -> Unit) {
        val providerFuture = ProcessCameraProvider.getInstance(this)
        providerFuture.addListener({
            runCatching {
                val provider = providerFuture.get()
                val preview = Preview.Builder().build().also { it.setSurfaceProvider(view.surfaceProvider) }
                val captureUseCase = ImageCapture.Builder()
                    .setCaptureMode(ImageCapture.CAPTURE_MODE_MAXIMIZE_QUALITY)
                    .setJpegQuality(90)
                    .setTargetRotation(view.display.rotation)
                    .build()
                imageCapture = captureUseCase
                provider.unbindAll()
                provider.bindToLifecycle(this, CameraSelector.DEFAULT_BACK_CAMERA, preview, captureUseCase)
            }.onFailure { onError(it.message ?: "Camera could not start.") }
        }, ContextCompat.getMainExecutor(this))
    }

    fun capture(onComplete: (File?) -> Unit) {
        val capture = imageCapture ?: run { onComplete(null); return }
        val file = File(cacheDir, "projectdoc_${System.currentTimeMillis()}.jpg")
        val options = ImageCapture.OutputFileOptions.Builder(file).build()
        capture.takePicture(options, ContextCompat.getMainExecutor(this), object : ImageCapture.OnImageSavedCallback {
            override fun onImageSaved(output: ImageCapture.OutputFileResults) { onComplete(file) }
            override fun onError(exception: ImageCaptureException) { onComplete(null) }
        })
    }

    fun submit(file: File) {
        setResult(RESULT_OK, Intent().putExtra("photo_path", file.absolutePath))
        finish()
    }
}

@Composable
private fun PhotoCaptureScreen(activity: PhotoCaptureActivity) {
    var permitted by remember { mutableStateOf(ContextCompat.checkSelfPermission(activity, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) }
    var captured by remember { mutableStateOf<File?>(null) }
    var error by remember { mutableStateOf("") }
    val previewView = remember { PreviewView(activity).apply { scaleType = PreviewView.ScaleType.FIT_CENTER } }
    val permissionLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        permitted = granted
        if (!granted) error = "Camera permission is required to capture evidence."
    }

    LaunchedEffect(permitted) { if (permitted && captured == null) activity.bindCamera(previewView) { error = it } }
    val bitmap = remember(captured) {
        captured?.let {
            val options = BitmapFactory.Options().apply { inSampleSize = 4 }
            BitmapFactory.decodeFile(it.absolutePath, options)
        }
    }

    Box(Modifier.fillMaxSize().background(Color.Black)) {
        if (captured == null && permitted) {
            // FIT_CENTER keeps the complete sensor frame visible instead of cropping/zooming it.
            AndroidView(factory = { previewView }, modifier = Modifier.fillMaxSize())
        } else if (captured != null && bitmap != null) {
            Image(bitmap.asImageBitmap(), contentDescription = "Photo preview", modifier = Modifier.fillMaxSize(), contentScale = ContentScale.Fit)
        }

        // Keep the preview full-bleed, but place every interactive control inside safe
        // drawing insets so the shutter never sits beneath Android's gesture/navigation bar.
        Box(Modifier.fillMaxSize().windowInsetsPadding(WindowInsets.safeDrawing)) {
            if (!permitted && captured == null) {
                Column(Modifier.align(Alignment.Center), horizontalAlignment = Alignment.CenterHorizontally) {
                    Text(error.ifBlank { "Allow camera access to continue." }, color = Color.White)
                    Button(onClick = { permissionLauncher.launch(Manifest.permission.CAMERA) }) { Text("Allow Camera") }
                }
            }

            if (captured == null && permitted) {
                Text("1x Wide • Full Frame • No Zoom", color=Color.White, fontSize=11.sp,
                    modifier=Modifier.align(Alignment.TopCenter).padding(top=12.dp)
                        .background(Color(0xCC071936),RoundedCornerShape(8.dp)).padding(horizontal=10.dp,vertical=6.dp))
                IconButton(
                    onClick = { if(activity.landscapePosition) activity.capture { file -> if(file != null) captured=file else error="Photo capture failed." } },
                    enabled = activity.landscapePosition,
                    modifier = Modifier.align(Alignment.CenterEnd).padding(end=16.dp).size(66.dp)
                        .background(if(activity.landscapePosition) Color.White else Color(0xFF8A96A8), CircleShape)
                ) {
                    Icon(Icons.Default.CameraAlt, "Capture Photo", tint = Color(0xFF1558D6), modifier = Modifier.size(34.dp))
                }
                IconButton(onClick={if(activity.landscapePosition) activity.openGallery()},
                    enabled=activity.landscapePosition,
                    modifier=Modifier.align(Alignment.BottomEnd).padding(end=16.dp,bottom=14.dp)
                        .size(48.dp).background(Color(0xEEFFFFFF),CircleShape)) {
                    Icon(Icons.Default.PhotoLibrary,"Open Gallery",tint=Color(0xFF14191F),modifier=Modifier.size(24.dp))
                }
            } else if (captured != null) {
                Row(Modifier.align(Alignment.BottomCenter).fillMaxWidth().background(Color(0xCC071936)).padding(14.dp),
                    horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
                    OutlinedButton(onClick = { captured?.delete(); captured = null; error = "" }, modifier = Modifier.weight(1f),
                        colors = ButtonDefaults.outlinedButtonColors(contentColor = Color.White)) { Text("Retake") }
                    Button(onClick = { captured?.let { activity.submit(it) } }, modifier = Modifier.weight(1f)) { Text("Submit Photo") }
                }
            }

            Text("PROJECT DOC • PHOTO COVERAGE", color = Color.White, fontSize = 10.sp,
                modifier = Modifier.align(Alignment.TopStart).padding(12.dp).background(Color(0xCC071936), RoundedCornerShape(8.dp)).padding(8.dp))

            if (!activity.landscapePosition) {
                Box(Modifier.fillMaxSize().background(Color(0xB8071936)), contentAlignment = Alignment.Center) {
                    Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(8.dp),
                        modifier = Modifier.padding(28.dp)) {
                        Text("ROTATE YOUR PHONE", color=Color.White, fontSize=18.sp, fontWeight=androidx.compose.ui.text.font.FontWeight.ExtraBold)
                        Text("Photo Coverage requires Landscape orientation. Capture and Gallery are locked until you rotate your phone.", 
                            color=Color(0xFFE7EDF7), fontSize=13.sp, textAlign=androidx.compose.ui.text.style.TextAlign.Center)
                    }
                }
            }
        }
    }
}
