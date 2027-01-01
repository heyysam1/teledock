package com.teledock.app.ui

import android.util.Log
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.google.mlkit.vision.barcode.BarcodeScanning
import com.google.mlkit.vision.barcode.common.Barcode
import com.google.mlkit.vision.common.InputImage
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/** CameraX preview + ML Kit QR decoding for pairing. */
@Composable
fun QrScanner(onCode: (String) -> Unit, modifier: Modifier = Modifier) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val delivered = remember { AtomicBoolean(false) }
    // Set on dispose; the async camera-provider listener and the analyzer
    // check it so nothing binds (or scans) after the scanner has left the
    // screen, however late the provider future completes.
    val disposed = remember { AtomicBoolean(false) }
    val executor = remember { Executors.newSingleThreadExecutor() }
    val scanner = remember { BarcodeScanning.getClient() }
    val cameraProvider = remember {
        java.util.concurrent.atomic.AtomicReference<ProcessCameraProvider?>(null)
    }

    DisposableEffect(Unit) {
        onDispose {
            // Flag first: a provider listener that runs after this must not
            // bind the camera back on.
            disposed.set(true)
            // Release the camera as soon as the scanner leaves the screen.
            cameraProvider.get()?.unbindAll()
            scanner.close()
            executor.shutdown()
        }
    }

    AndroidView(
        modifier = modifier,
        factory = { ctx ->
            val previewView = PreviewView(ctx).apply {
                scaleType = PreviewView.ScaleType.FILL_CENTER
            }
            val providerFuture = ProcessCameraProvider.getInstance(ctx)
            providerFuture.addListener({
                if (disposed.get()) return@addListener
                // Get can fail (camera provider init error) or be
                // interrupted; either way there is no camera to bind, so log
                // and leave the preview empty instead of crashing.
                val provider = try {
                    providerFuture.get()
                } catch (e: Exception) {
                    Log.w("QrScanner", "camera provider unavailable", e)
                    return@addListener
                }
                if (disposed.get()) return@addListener
                cameraProvider.set(provider)
                val preview = Preview.Builder().build().also {
                    it.setSurfaceProvider(previewView.surfaceProvider)
                }
                val analysis = ImageAnalysis.Builder()
                    .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                    .build()
                analysis.setAnalyzer(executor) { proxy ->
                    if (disposed.get()) {
                        proxy.close()
                        return@setAnalyzer
                    }
                    analyze(proxy, scanner) { raw ->
                        if (delivered.compareAndSet(false, true)) {
                            previewView.post { if (!disposed.get()) onCode(raw) }
                        }
                    }
                }
                runCatching {
                    if (!disposed.get()) {
                        provider.unbindAll()
                        provider.bindToLifecycle(
                            lifecycleOwner,
                            CameraSelector.DEFAULT_BACK_CAMERA,
                            preview,
                            analysis
                        )
                    }
                }.onFailure { Log.w("QrScanner", "camera bind failed", it) }
            }, ContextCompat.getMainExecutor(ctx))
            previewView
        }
    )
}

@androidx.camera.core.ExperimentalGetImage
private fun analyze(
    proxy: ImageProxy,
    scanner: com.google.mlkit.vision.barcode.BarcodeScanner,
    onCode: (String) -> Unit
) {
    val mediaImage = proxy.image
    if (mediaImage == null) {
        proxy.close()
        return
    }
    val image = InputImage.fromMediaImage(mediaImage, proxy.imageInfo.rotationDegrees)
    scanner.process(image)
        .addOnSuccessListener { barcodes ->
            barcodes.firstOrNull { it.format == Barcode.FORMAT_QR_CODE }
                ?.rawValue?.let(onCode)
        }
        .addOnCompleteListener { proxy.close() }
}
