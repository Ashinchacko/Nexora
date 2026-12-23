package io.nexora.mock.auth.ui

import android.Manifest
import android.app.Activity
import android.content.ContextWrapper
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Rect
import android.os.Handler
import android.os.Looper
import android.view.PixelCopy
import android.view.View
import android.view.Window
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.google.zxing.BarcodeFormat
import com.google.zxing.BinaryBitmap
import com.google.zxing.DecodeHintType
import com.google.zxing.RGBLuminanceSource
import com.google.zxing.ReaderException
import com.google.zxing.client.android.Intents
import com.google.zxing.common.HybridBinarizer
import com.google.zxing.qrcode.QRCodeReader
import com.journeyapps.barcodescanner.CameraPreview
import com.journeyapps.barcodescanner.DecoratedBarcodeView
import com.journeyapps.barcodescanner.DefaultDecoderFactory
import io.nexora.mock.auth.Pairing
import io.nexora.mock.auth.ScannedPairing
import io.nexora.mock.design.MotionTextButton
import io.nexora.mock.design.NexoraShape
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlin.coroutines.resume
import kotlin.coroutines.suspendCoroutine

@Composable
internal fun PairingQrScanner(
    onPairing: (ScannedPairing) -> Unit,
    onManual: () -> Unit,
    onBack: () -> Unit,
) {
    val context = LocalContext.current
    val cameraAvailable = context.packageManager.hasSystemFeature(PackageManager.FEATURE_CAMERA_ANY)
    var requested by rememberSaveable { mutableStateOf(false) }
    var granted by remember {
        mutableStateOf(ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED)
    }
    val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {
        granted = it
    }
    LaunchedEffect(cameraAvailable, granted) {
        if (cameraAvailable && !granted && !requested) {
            requested = true
            permission.launch(Manifest.permission.CAMERA)
        }
    }

    Text("Scan QR code", style = MaterialTheme.typography.headlineSmall)
    when {
        !cameraAvailable -> Text("This device has no camera. Enter the server details manually.")
        granted -> CameraPairingView(onPairing)
        requested -> Text("Allow camera access to scan the QR code, or enter the server details manually.")
    }
    if (cameraAvailable && !granted && requested) {
        MotionTextButton(onClick = { permission.launch(Manifest.permission.CAMERA) }) { Text("Allow camera") }
    }
    MotionTextButton(onClick = onManual) { Text("Enter details manually") }
    MotionTextButton(onClick = onBack) { Text("Back") }
}

@Composable
private fun CameraPairingView(onPairing: (ScannedPairing) -> Unit) {
    val context = LocalContext.current
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val window = remember(context) {
        generateSequence(context) { (it as? ContextWrapper)?.baseContext }
            .filterIsInstance<Activity>().firstOrNull()?.window
    }
    val latestOnPairing by rememberUpdatedState(onPairing)
    var message by remember { mutableStateOf<String?>(null) }
    var lightOn by remember { mutableStateOf(false) }
    var cameraFailed by remember { mutableStateOf(false) }
    var accepted by remember { mutableStateOf(false) }
    var lastResult by remember { mutableStateOf<String?>(null) }
    val hasFlash = context.packageManager.hasSystemFeature(PackageManager.FEATURE_CAMERA_FLASH)
    val scanner = remember(context) {
        DecoratedBarcodeView(context).apply {
            statusView.visibility = View.GONE
            viewFinder.setLaserVisibility(false)
            setDecoderFactory(DefaultDecoderFactory(
                listOf(BarcodeFormat.QR_CODE),
                mapOf(DecodeHintType.TRY_HARDER to true),
                null,
                Intents.Scan.MIXED_SCAN,
            ))
            cameraSettings.isAutoFocusEnabled = true
            cameraSettings.isContinuousFocusEnabled = true
            barcodeView.addStateListener(object : CameraPreview.StateListener {
                override fun previewSized() = Unit
                override fun previewStarted() = Unit
                override fun previewStopped() = Unit
                override fun cameraClosed() = Unit
                override fun cameraError(error: Exception) {
                    cameraFailed = true
                    message = "The camera could not open. Enter the server details manually."
                }
            })
        }
    }
    fun handleResult(value: String?) {
        if (accepted || value == null || value == lastResult) return
        lastResult = value
        runCatching { Pairing.scan(value) }.onSuccess { pairing ->
            accepted = true
            scanner.pause()
            latestOnPairing(pairing)
        }.onFailure {
            message = "This QR code is invalid. Scan the code from your Nexora installer."
        }
    }

    DisposableEffect(scanner, lifecycle) {
        scanner.decodeContinuous { result -> handleResult(result?.text) }
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_RESUME -> if (!accepted && !cameraFailed) scanner.resume()
                Lifecycle.Event.ON_PAUSE -> scanner.pause()
                else -> Unit
            }
        }
        lifecycle.addObserver(observer)
        onDispose {
            accepted = true
            lifecycle.removeObserver(observer)
            scanner.barcodeView.stopDecoding()
            scanner.pause()
        }
    }
    LaunchedEffect(scanner, lifecycle, cameraFailed, window) {
        if (window == null) return@LaunchedEffect
        // Some camera drivers expose different crops to the decoder and the rendered preview.
        while (!accepted && !cameraFailed) {
            delay(1_000)
            if (!accepted && lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) {
                handleResult(decodeRenderedQr(window, scanner))
            }
        }
    }

    if (!cameraFailed) {
        Text("Center the Nexora pairing code in the frame.", color = MaterialTheme.colorScheme.onSurfaceVariant)
        AndroidView(
            factory = { scanner },
            modifier = Modifier.fillMaxWidth().height(280.dp).clip(NexoraShape.Small),
        )
        if (hasFlash) {
            MotionTextButton(onClick = {
                lightOn = !lightOn
                if (lightOn) scanner.setTorchOn() else scanner.setTorchOff()
            }) { Text(if (lightOn) "Turn flashlight off" else "Turn flashlight on") }
        }
    }
    message?.let {
        Text(it, Modifier.semantics { liveRegion = LiveRegionMode.Polite },
            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
    }
}

private suspend fun decodeRenderedQr(window: Window, preview: View): String? {
    if (!preview.isAttachedToWindow || preview.width == 0 || preview.height == 0) return null
    val width = minOf(640, preview.width)
    val height = (width * preview.height / preview.width).coerceAtLeast(1)
    val position = IntArray(2)
    preview.getLocationInWindow(position)
    val area = Rect(position[0], position[1], position[0] + preview.width, position[1] + preview.height)
    val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
    return try {
        val copied = suspendCoroutine { continuation ->
            try {
                PixelCopy.request(window, area, bitmap, { continuation.resume(it == PixelCopy.SUCCESS) },
                    Handler(Looper.getMainLooper()))
            } catch (_: IllegalArgumentException) {
                continuation.resume(false)
            }
        }
        if (!copied) return null
        withContext(Dispatchers.Default) {
            val pixels = IntArray(width * height)
            bitmap.getPixels(pixels, 0, width, 0, 0, width, height)
            val source = RGBLuminanceSource(width, height, pixels)
            val hints = mapOf(DecodeHintType.TRY_HARDER to true)
            try {
                QRCodeReader().decode(BinaryBitmap(HybridBinarizer(source)), hints).text
            } catch (_: ReaderException) {
                null
            }
        }
    } finally {
        bitmap.recycle()
    }
}
