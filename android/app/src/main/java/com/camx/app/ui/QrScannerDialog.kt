package com.camx.app.ui

import android.os.Handler
import android.os.Looper
import android.util.Size
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.camx.app.PcSettings
import com.camx.app.parseQrPayload
import com.google.zxing.BarcodeFormat
import com.google.zxing.BinaryBitmap
import com.google.zxing.DecodeHintType
import com.google.zxing.MultiFormatReader
import com.google.zxing.NotFoundException
import com.google.zxing.PlanarYUVLuminanceSource
import com.google.zxing.common.HybridBinarizer
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

@Composable
fun QrScannerDialog(
    onScanned: (PcSettings) -> Unit,
    onDismiss: () -> Unit,
) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val mainHandler = remember { Handler(Looper.getMainLooper()) }
    val executor = remember {
        Executors.newSingleThreadExecutor { r -> Thread(r, "CamX-QrScan").apply { isDaemon = true } }
    }
    val handled = remember { AtomicBoolean(false) }

    var statusText by remember { mutableStateOf("Apuntá la cámara al código QR que muestra la página de CamX en Windows.") }
    var errorText by remember { mutableStateOf<String?>(null) }
    var cameraProviderRef by remember { mutableStateOf<ProcessCameraProvider?>(null) }

    DisposableEffect(Unit) {
        onDispose {
            try {
                cameraProviderRef?.unbindAll()
            } catch (_: Throwable) {
            }
            executor.shutdown()
        }
    }

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false),
    ) {
        Surface(
            modifier = Modifier
                .fillMaxWidth()
                .padding(16.dp),
            shape = RoundedCornerShape(20.dp),
            color = MaterialTheme.colorScheme.surface,
            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
        ) {
            Column(
                modifier = Modifier.padding(18.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Text("Escanear QR de Windows", fontWeight = FontWeight.SemiBold, fontSize = 18.sp)
                Text(statusText, color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 13.sp)

                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .aspectRatio(1f)
                        .clip(RoundedCornerShape(14.dp))
                        .background(Color.Black),
                    contentAlignment = Alignment.Center,
                ) {
                    AndroidView(
                        modifier = Modifier.fillMaxSize(),
                        factory = { ctx ->
                            val previewView = PreviewView(ctx).apply {
                                scaleType = PreviewView.ScaleType.FILL_CENTER
                            }
                            val future = ProcessCameraProvider.getInstance(ctx)
                            future.addListener(
                                {
                                    try {
                                        val provider = future.get()
                                        cameraProviderRef = provider
                                        provider.unbindAll()

                                        val preview = Preview.Builder().build().also {
                                            it.surfaceProvider = previewView.surfaceProvider
                                        }
                                        val reader = MultiFormatReader().apply {
                                            setHints(
                                                mapOf(
                                                    DecodeHintType.POSSIBLE_FORMATS to listOf(BarcodeFormat.QR_CODE),
                                                    DecodeHintType.TRY_HARDER to true,
                                                ),
                                            )
                                        }
                                        val analysis = ImageAnalysis.Builder()
                                            .setTargetResolution(Size(960, 720))
                                            .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                                            .build()
                                        analysis.setAnalyzer(executor) { image ->
                                            decodeQrFromImage(
                                                image = image,
                                                reader = reader,
                                                handled = handled,
                                                onValid = { settings ->
                                                    mainHandler.post { onScanned(settings) }
                                                },
                                                onInvalidQr = {
                                                    mainHandler.post {
                                                        statusText = "QR detectado, pero no corresponde a CamX."
                                                    }
                                                },
                                            )
                                        }

                                        provider.bindToLifecycle(
                                            lifecycleOwner,
                                            CameraSelector.DEFAULT_BACK_CAMERA,
                                            preview,
                                            analysis,
                                        )
                                    } catch (e: Exception) {
                                        mainHandler.post {
                                            errorText = "No se pudo abrir la cámara para escanear: ${e.message ?: "error"}"
                                        }
                                    }
                                },
                                ContextCompat.getMainExecutor(ctx),
                            )
                            previewView
                        },
                    )

                    Box(
                        modifier = Modifier
                            .size(210.dp)
                            .border(2.dp, CamxAccent, RoundedCornerShape(16.dp)),
                    )
                }

                if (!errorText.isNullOrBlank()) {
                    Text(errorText.orEmpty(), color = CamxDanger, fontSize = 12.sp)
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.End,
                ) {
                    OutlinedButton(onClick = onDismiss) {
                        Text("Cancelar")
                    }
                }
            }
        }
    }
}

private fun decodeQrFromImage(
    image: ImageProxy,
    reader: MultiFormatReader,
    handled: AtomicBoolean,
    onValid: (PcSettings) -> Unit,
    onInvalidQr: () -> Unit,
) {
    try {
        if (handled.get()) return
        val yPlane = image.planes.firstOrNull() ?: return
        val width = image.width
        val height = image.height
        val rowStride = yPlane.rowStride
        val buffer = yPlane.buffer
        val data = ByteArray(width * height)
        if (rowStride == width) {
            buffer.get(data, 0, data.size)
        } else {
            val row = ByteArray(rowStride)
            for (y in 0 until height) {
                val toRead = if (y == height - 1) minOf(rowStride, buffer.remaining()) else rowStride
                buffer.get(row, 0, toRead)
                System.arraycopy(row, 0, data, y * width, width)
            }
        }
        val source = PlanarYUVLuminanceSource(data, width, height, 0, 0, width, height, false)
        val bitmap = BinaryBitmap(HybridBinarizer(source))
        val text = try {
            reader.decodeWithState(bitmap).text
        } catch (_: NotFoundException) {
            return
        } finally {
            reader.reset()
        }
        val parsed = parseQrPayload(text)
        if (parsed != null) {
            if (handled.compareAndSet(false, true)) {
                onValid(parsed)
            }
        } else {
            onInvalidQr()
        }
    } catch (_: Throwable) {
        // Ignoramos frames malformados.
    } finally {
        image.close()
    }
}
