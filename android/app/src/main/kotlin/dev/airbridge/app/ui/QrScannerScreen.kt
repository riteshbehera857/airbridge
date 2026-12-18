package dev.airbridge.app.ui

import android.Manifest
import android.content.pm.PackageManager
import android.os.Handler
import android.os.Looper
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.camera.core.CameraSelector
import androidx.camera.core.ExperimentalGetImage
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import androidx.camera.core.Preview
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.google.zxing.BarcodeFormat
import com.google.zxing.BinaryBitmap
import com.google.zxing.DecodeHintType
import com.google.zxing.common.GlobalHistogramBinarizer
import com.google.zxing.MultiFormatReader
import com.google.zxing.NotFoundException
import com.google.zxing.PlanarYUVLuminanceSource
import com.google.zxing.common.HybridBinarizer
import dev.airbridge.app.AppContainer
import dev.airbridge.app.PairingState
import dev.airbridge.core.PairingUri
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicReference

/** How long a freshly delivered QR value stays "already seen" before it may be re-delivered. */
private const val QR_VALUE_TTL_MILLIS = 3_000L

@Composable
fun QrScannerScreen(
    container: AppContainer,
    onBack: () -> Unit,
    onPaired: () -> Unit
) {
    val context = LocalContext.current
    val scope = androidx.compose.runtime.rememberCoroutineScope()
    val pairingState by container.state.pairing.collectAsStateWithLifecycle()
    var manualText by rememberSaveable { mutableStateOf("") }
    var errorMessage by remember { mutableStateOf<String?>(null) }
    var pairing by remember { mutableStateOf(false) }
    var pairingJob: Job? = null

    var cameraGranted by remember {
        mutableStateOf(
            ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) ==
                PackageManager.PERMISSION_GRANTED
        )
    }
    val cameraPermission = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted -> cameraGranted = granted }

    LaunchedEffect(pairingState) {
        when (val state = pairingState) {
            is PairingState.Succeeded -> {
                pairing = false
                onPaired()
            }

            is PairingState.Idle -> pairing = false

            else -> Unit
        }
    }

    fun cancelPairing() {
        pairingJob?.cancel()
        pairingJob = null
        pairing = false
        container.state.setPairing(PairingState.Idle)
    }

    fun pair(value: String) {
        if (pairing) return
        val uri = try {
            PairingUri.parse(value.trim())
        } catch (error: Exception) {
            errorMessage = error.message ?: "Invalid pairing code"
            return
        }
        errorMessage = null
        pairing = true
        pairingJob = scope.launch {
            try {
                container.pairWith(uri)
            } catch (error: Throwable) {
                if (error is CancellationException) throw error
                // Surface the failure directly; the container also records PairingState.Failed.
                errorMessage = error.message ?: "Pairing failed"
            } finally {
                pairing = false
                pairingJob = null
            }
        }
    }

    val pairingStatus = when (val state = pairingState) {
        is PairingState.InProgress -> "Connecting to Mac…"
        is PairingState.WaitingForApproval -> "Confirm pairing on your Mac…"
        else -> null
    }

    Column(Modifier.fillMaxSize()) {
        Row(
            Modifier
                .fillMaxWidth()
                .padding(horizontal = 8.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            IconButton(onClick = onBack) {
                Icon(Icons.AutoMirrored.Outlined.ArrowBack, contentDescription = "Back")
            }
            Text("Pair with your Mac", style = MaterialTheme.typography.titleLarge)
        }

        Box(
            Modifier
                .fillMaxWidth()
                .weight(1f)
                .background(Color.Black)
        ) {
            if (cameraGranted) {
                CameraQrPreview(onQr = { pair(it) }, modifier = Modifier.fillMaxSize())
            } else {
                Column(
                    Modifier
                        .fillMaxSize()
                        .padding(24.dp),
                    verticalArrangement = Arrangement.Center,
                    horizontalAlignment = Alignment.CenterHorizontally
                ) {
                    Text(
                        "Camera access is needed to scan the pairing QR code.",
                        color = Color.White
                    )
                    Spacer(Modifier.height(12.dp))
                    Button(onClick = { cameraPermission.launch(Manifest.permission.CAMERA) }) {
                        Text("Allow camera")
                    }
                }
            }
        }

        Column(
            Modifier
                .fillMaxWidth()
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Text(
                "Or paste the pairing URI from your Mac",
                style = MaterialTheme.typography.titleSmall
            )
            OutlinedTextField(
                value = manualText,
                onValueChange = { manualText = it },
                modifier = Modifier.fillMaxWidth(),
                label = { Text("airbridge://pair?…") },
                minLines = 2,
                maxLines = 4,
                isError = errorMessage != null
            )
            errorMessage?.let {
                Text(
                    it,
                    color = MaterialTheme.colorScheme.error,
                    style = MaterialTheme.typography.bodySmall
                )
            }
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                OutlinedButton(
                    onClick = { cameraPermission.launch(Manifest.permission.CAMERA) },
                    modifier = Modifier.weight(1f),
                    enabled = !cameraGranted
                ) {
                    Text("Camera")
                }
                if (pairing) {
                    Button(onClick = { cancelPairing() }) {
                        Text("Cancel")
                    }
                } else {
                    Button(
                        onClick = { pair(manualText) },
                        modifier = Modifier.weight(1f),
                        enabled = manualText.isNotBlank()
                    ) {
                        Text("Pair")
                    }
                }
            }
            if (pairing) {
                pairingStatus?.let {
                    Text(
                        it,
                        style = MaterialTheme.typography.bodyMedium
                    )
                }
            }
        }
    }
}

@Composable
private fun CameraQrPreview(
    onQr: (String) -> Unit,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val previewView = remember {
        PreviewView(context).apply { scaleType = PreviewView.ScaleType.FILL_CENTER }
    }
    val executor = remember { Executors.newSingleThreadExecutor() }
    val lastValue = remember { AtomicReference<String?>(null) }
    val mainHandler = remember { Handler(Looper.getMainLooper()) }
    val currentOnQr by rememberUpdatedState(onQr)
    val multiFormatReader = remember { MultiFormatReader() }
    val resolutionSelector = remember {
        ResolutionSelector.Builder()
            .setResolutionStrategy(
                ResolutionStrategy(
                    android.util.Size(1280, 720),
                    ResolutionStrategy.FALLBACK_RULE_CLOSEST_HIGHER_THEN_LOWER
                )
            )
            .build()
    }

    DisposableEffect(lifecycleOwner) {
        val future = ProcessCameraProvider.getInstance(context)
        val listener = Runnable {
            val provider = try {
                future.get()
            } catch (_: Exception) {
                return@Runnable
            }
            val preview = Preview.Builder().build().also {
                it.setSurfaceProvider(previewView.surfaceProvider)
            }
            val analysis = ImageAnalysis.Builder()
                .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                .setResolutionSelector(resolutionSelector)
                .build()
            analysis.setAnalyzer(executor) { proxy ->
                val value = try {
                    decodeQr(proxy, multiFormatReader)
                } finally {
                    proxy.close()
                }
                if (value != null) {
                    if (lastValue.getAndSet(value) != value) {
                        mainHandler.post { currentOnQr(value) }
                        // Expire the value so the same code can be re-scanned.
                        mainHandler.postDelayed({ lastValue.set(null) }, QR_VALUE_TTL_MILLIS)
                    }
                } else {
                    // Reset so a previously seen code can be re-detected.
                    lastValue.set(null)
                }
            }
            try {
                provider.unbindAll()
                provider.bindToLifecycle(
                    lifecycleOwner,
                    CameraSelector.DEFAULT_BACK_CAMERA,
                    preview,
                    analysis
                )
            } catch (_: Exception) {
                // No camera or already bound elsewhere.
            }
        }
        future.addListener(listener, ContextCompat.getMainExecutor(context))

        onDispose {
            executor.shutdown()
            runCatching { ProcessCameraProvider.getInstance(context).get().unbindAll() }
        }
    }

    Box(modifier = modifier) {
        AndroidView(factory = { previewView }, modifier = Modifier.fillMaxSize())
        ScanFrameOverlay(modifier = Modifier.fillMaxSize())
    }
}

/** Subtle centered scan-frame reticle drawn over the camera preview. */
@Composable
private fun ScanFrameOverlay(modifier: Modifier = Modifier) {
    Canvas(modifier) {
        val inset = minOf(size.width, size.height) * 0.1f
        drawRect(
            color = Color.White.copy(alpha = 0.4f),
            topLeft = Offset(inset, inset),
            size = size.copy(width = size.width - inset * 2, height = size.height - inset * 2)
        )
    }
}

@androidx.annotation.OptIn(ExperimentalGetImage::class)
private fun decodeQr(proxy: ImageProxy, reader: MultiFormatReader): String? {
    val image = proxy.image ?: return null
    val width = proxy.width
    val height = proxy.height
    if (width <= 0 || height <= 0) return null

    val plane = image.planes[0]
    val buffer = plane.buffer
    buffer.rewind()
    val rowStride = plane.rowStride
    val pixelStride = plane.pixelStride
    val luminance = ByteArray(width * height)

    if (pixelStride == 1 && rowStride == width) {
        buffer.get(luminance, 0, minOf(luminance.size, buffer.remaining().toInt()))
    } else {
        val row = ByteArray(rowStride)
        var offset = 0
        for (y in 0 until height) {
            val toRead = minOf(rowStride, buffer.remaining())
            if (toRead <= 0) break
            buffer.get(row, 0, toRead)
            var x = 0
            while (x < width && offset < luminance.size) {
                val index = x * pixelStride
                if (index >= toRead) break
                luminance[offset++] = row[index]
                x++
            }
        }
    }

    val (rotated, rotatedWidth, rotatedHeight) = rotateLuminance(
        luminance,
        width,
        height,
        proxy.imageInfo.rotationDegrees
    )
    val source = PlanarYUVLuminanceSource(
        rotated,
        rotatedWidth,
        rotatedHeight,
        0,
        0,
        rotatedWidth,
        rotatedHeight,
        false
    )
    val hints = mapOf(
        DecodeHintType.POSSIBLE_FORMATS to listOf(BarcodeFormat.QR_CODE),
        DecodeHintType.TRY_HARDER to true
    )
    tryDecode(source, reader, hints)?.let { return it }
    val cropped = centerCropPlanarSource(rotated, rotatedWidth, rotatedHeight)
    if (cropped != null) {
        tryDecode(cropped, reader, hints)?.let { return it }
    }
    return null
}

/**
 * Decodes with both binarizers (Hybrid then GlobalHistogram) on a single source.
 * A single [MultiFormatReader] is reused across all attempts.
 */
private fun tryDecode(
    source: PlanarYUVLuminanceSource,
    reader: MultiFormatReader,
    hints: Map<DecodeHintType, Any>
): String? {
    for (binarizer in listOf(HybridBinarizer(source), GlobalHistogramBinarizer(source))) {
        try {
            return reader.decode(BinaryBitmap(binarizer), hints).text
        } catch (_: NotFoundException) {
            // Try the next binarizer.
        } catch (_: Exception) {
            // Try the next binarizer.
        }
    }
    return null
}

/** Center-cropped copy of the luminance, used as a fallback for backlit screens. */
private fun centerCropPlanarSource(
    data: ByteArray,
    width: Int,
    height: Int
): PlanarYUVLuminanceSource? {
    val size = minOf(width, height) / 2
    if (size <= 0) return null
    val x0 = (width - size) / 2
    val y0 = (height - size) / 2
    val cropped = ByteArray(size * size)
    for (y in 0 until size) {
        System.arraycopy(data, (y0 + y) * width + x0, cropped, y * size, size)
    }
    return PlanarYUVLuminanceSource(cropped, size, size, 0, 0, size, size, false)
}

private fun rotateLuminance(
    data: ByteArray,
    width: Int,
    height: Int,
    degrees: Int
): Triple<ByteArray, Int, Int> {
    when (degrees) {
        90 -> {
            val out = ByteArray(data.size)
            for (y in 0 until height) {
                for (x in 0 until width) {
                    out[x * height + (height - 1 - y)] = data[y * width + x]
                }
            }
            return Triple(out, height, width)
        }

        180 -> {
            val out = ByteArray(data.size)
            for (y in 0 until height) {
                for (x in 0 until width) {
                    out[(height - 1 - y) * width + (width - 1 - x)] = data[y * width + x]
                }
            }
            return Triple(out, width, height)
        }

        270 -> {
            val out = ByteArray(data.size)
            for (y in 0 until height) {
                for (x in 0 until width) {
                    out[(width - 1 - x) * height + y] = data[y * width + x]
                }
            }
            return Triple(out, height, width)
        }

        else -> return Triple(data, width, height)
    }
}
