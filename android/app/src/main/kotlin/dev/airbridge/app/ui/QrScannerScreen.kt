package dev.airbridge.app.ui

import android.Manifest
import android.content.ClipboardManager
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
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.outlined.CameraAlt
import androidx.compose.material.icons.outlined.ContentPaste
import androidx.compose.material.icons.outlined.ExpandLess
import androidx.compose.material.icons.outlined.ExpandMore
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.google.zxing.BarcodeFormat
import com.google.zxing.BinaryBitmap
import com.google.zxing.DecodeHintType
import com.google.zxing.MultiFormatReader
import com.google.zxing.NotFoundException
import com.google.zxing.PlanarYUVLuminanceSource
import com.google.zxing.common.GlobalHistogramBinarizer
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
    val scope = rememberCoroutineScope()
    val pairingState by container.state.pairing.collectAsStateWithLifecycle()
    var manualText by rememberSaveable { mutableStateOf("") }
    var errorMessage by remember { mutableStateOf<String?>(null) }
    var pairing by remember { mutableStateOf(false) }
    var pairingJob by remember { mutableStateOf<Job?>(null) }

    var cameraGranted by remember {
        mutableStateOf(
            ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) ==
                PackageManager.PERMISSION_GRANTED
        )
    }
    val cameraPermission = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted -> cameraGranted = granted }

    var manualExpanded by rememberSaveable {
        mutableStateOf(!cameraGranted || manualText.isNotBlank())
    }

    LaunchedEffect(cameraGranted) {
        if (!cameraGranted) manualExpanded = true
    }

    LaunchedEffect(errorMessage) {
        if (errorMessage != null) manualExpanded = true
    }

    LaunchedEffect(manualText) {
        if (manualText.isNotBlank()) manualExpanded = true
    }

    LaunchedEffect(pairingState) {
        when (pairingState) {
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

    val pairingStatus = when (pairingState) {
        is PairingState.InProgress -> "Connecting to Mac…"
        is PairingState.WaitingForApproval -> "Confirm pairing on your Mac…"
        else -> null
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Color.Black)
    ) {
        if (cameraGranted) {
            CameraQrPreview(
                onQr = { pair(it) },
                modifier = Modifier.fillMaxSize()
            )
        } else {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(horizontal = 32.dp)
                    .padding(bottom = 180.dp),
                verticalArrangement = Arrangement.Center,
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                Icon(
                    imageVector = Icons.Outlined.CameraAlt,
                    contentDescription = null,
                    tint = Color.White.copy(alpha = 0.9f),
                    modifier = Modifier.size(32.dp)
                )
                Spacer(Modifier.height(20.dp))
                Text(
                    "Camera access needed",
                    style = MaterialTheme.typography.titleLarge,
                    color = Color.White
                )
                Spacer(Modifier.height(8.dp))
                Text(
                    "Allow camera permission to scan the pairing QR code on your Mac.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = Color.White.copy(alpha = 0.78f),
                    textAlign = TextAlign.Center
                )
                Spacer(Modifier.height(24.dp))
                // The scanner is always on black, so its button stays white in both themes.
                Button(
                    onClick = { cameraPermission.launch(Manifest.permission.CAMERA) },
                    shape = MaterialTheme.shapes.medium,
                    colors = ButtonDefaults.buttonColors(
                        containerColor = Color.White,
                        contentColor = Color.Black
                    ),
                    contentPadding = PaddingValues(horizontal = 24.dp, vertical = 14.dp)
                ) {
                    Text("Allow camera", style = MaterialTheme.typography.labelLarge)
                }
            }
        }

        // Floating top bar
        Row(
            modifier = Modifier
                .align(Alignment.TopCenter)
                .fillMaxWidth()
                .statusBarsPadding()
                .padding(horizontal = 12.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Surface(
                onClick = onBack,
                modifier = Modifier.size(48.dp),
                shape = CircleShape,
                color = Color.Black.copy(alpha = 0.48f),
                contentColor = Color.White
            ) {
                Box(contentAlignment = Alignment.Center) {
                    Icon(
                        imageVector = Icons.AutoMirrored.Outlined.ArrowBack,
                        contentDescription = "Back",
                        modifier = Modifier.size(22.dp)
                    )
                }
            }
            Text(
                "Pair with Mac",
                style = MaterialTheme.typography.titleLarge,
                color = Color.White
            )
        }

        // Bottom overlay stack: floating status pill + collapsible manual-entry surface
        Column(
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .fillMaxWidth()
                .imePadding(),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            if (pairing || cameraGranted) {
                Surface(
                    modifier = Modifier.padding(horizontal = 20.dp, vertical = 14.dp),
                    shape = RoundedCornerShape(50),
                    color = Color.Black.copy(alpha = 0.62f),
                    contentColor = Color.White
                ) {
                    if (pairing) {
                        Row(
                            modifier = Modifier.padding(
                                start = 14.dp,
                                end = 6.dp,
                                top = 6.dp,
                                bottom = 6.dp
                            ),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(10.dp)
                        ) {
                            CircularProgressIndicator(
                                strokeWidth = 2.dp,
                                modifier = Modifier.size(16.dp),
                                color = Color.White
                            )
                            Text(
                                pairingStatus ?: "Pairing…",
                                style = MaterialTheme.typography.labelLarge,
                                color = Color.White
                            )
                            TextButton(
                                onClick = { cancelPairing() },
                                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 0.dp)
                            ) {
                                Text("Cancel", color = Color.White)
                            }
                        }
                    } else {
                        Text(
                            "Point camera at the QR code on your Mac",
                            style = MaterialTheme.typography.labelLarge,
                            color = Color.White,
                            modifier = Modifier.padding(horizontal = 16.dp, vertical = 10.dp)
                        )
                    }
                }
            }

            Surface(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(topStart = 28.dp, topEnd = 28.dp),
                color = MaterialTheme.colorScheme.surfaceContainerLow,
                contentColor = MaterialTheme.colorScheme.onSurface
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .navigationBarsPadding()
                ) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable { manualExpanded = !manualExpanded }
                            .padding(horizontal = 24.dp, vertical = 12.dp),
                        horizontalAlignment = Alignment.CenterHorizontally
                    ) {
                        Box(
                            modifier = Modifier
                                .width(32.dp)
                                .height(4.dp)
                                .clip(RoundedCornerShape(50))
                                .background(MaterialTheme.colorScheme.outline.copy(alpha = 0.6f))
                        )
                        Spacer(Modifier.height(12.dp))
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                "Paste pairing code manually",
                                style = MaterialTheme.typography.titleSmall,
                                color = MaterialTheme.colorScheme.onSurface,
                                modifier = Modifier.weight(1f)
                            )
                            Icon(
                                imageVector = if (manualExpanded) {
                                    Icons.Outlined.ExpandMore
                                } else {
                                    Icons.Outlined.ExpandLess
                                },
                                contentDescription = if (manualExpanded) "Collapse" else "Expand",
                                tint = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }

                    AnimatedVisibility(
                        visible = manualExpanded,
                        enter = expandVertically() + fadeIn(),
                        exit = shrinkVertically() + fadeOut()
                    ) {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(start = 20.dp, end = 20.dp, bottom = 20.dp, top = 4.dp),
                            verticalArrangement = Arrangement.spacedBy(12.dp)
                        ) {
                            OutlinedTextField(
                                value = manualText,
                                onValueChange = {
                                    manualText = it
                                    if (errorMessage != null) errorMessage = null
                                },
                                modifier = Modifier.fillMaxWidth(),
                                shape = MaterialTheme.shapes.medium,
                                colors = airBridgeFieldColors(),
                                label = { Text("airbridge://pair?…") },
                                minLines = 2,
                                maxLines = 4,
                                isError = errorMessage != null,
                                trailingIcon = {
                                    IconButton(
                                        onClick = {
                                            val clip = try {
                                                val manager = context.getSystemService(
                                                    ClipboardManager::class.java
                                                )
                                                manager?.primaryClip
                                                    ?.takeIf { it.itemCount > 0 }
                                                    ?.getItemAt(0)
                                                    ?.coerceToText(context)
                                                    ?.toString()
                                            } catch (_: Exception) {
                                                null
                                            }
                                            if (!clip.isNullOrBlank()) {
                                                manualText = clip
                                                errorMessage = null
                                            }
                                        }
                                    ) {
                                        Icon(
                                            imageVector = Icons.Outlined.ContentPaste,
                                            contentDescription = "Paste"
                                        )
                                    }
                                }
                            )
                            errorMessage?.let {
                                Text(
                                    it,
                                    color = MaterialTheme.colorScheme.error,
                                    style = MaterialTheme.typography.bodySmall
                                )
                            }
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(12.dp)
                            ) {
                                val buttonModifier = Modifier
                                    .weight(1f)
                                    .heightIn(min = 52.dp)
                                if (!cameraGranted) {
                                    FilledTonalButton(
                                        onClick = { cameraPermission.launch(Manifest.permission.CAMERA) },
                                        modifier = buttonModifier,
                                        shape = MaterialTheme.shapes.medium
                                    ) {
                                        Text("Allow camera", style = MaterialTheme.typography.labelLarge)
                                    }
                                }
                                if (pairing) {
                                    Button(
                                        onClick = { cancelPairing() },
                                        modifier = buttonModifier,
                                        shape = MaterialTheme.shapes.medium
                                    ) {
                                        Text("Cancel", style = MaterialTheme.typography.labelLarge)
                                    }
                                } else {
                                    Button(
                                        onClick = { pair(manualText) },
                                        modifier = buttonModifier,
                                        shape = MaterialTheme.shapes.medium,
                                        enabled = manualText.isNotBlank()
                                    ) {
                                        Text("Pair", style = MaterialTheme.typography.labelLarge)
                                    }
                                }
                            }
                        }
                    }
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

/** Dark translucent viewfinder scrim with a transparent rounded-square cutout and corner brackets. */
@Composable
private fun ScanFrameOverlay(modifier: Modifier = Modifier) {
    Canvas(
        modifier = modifier.graphicsLayer(compositingStrategy = CompositingStrategy.Offscreen)
    ) {
        val boxSize = minOf(size.width, size.height) * 0.66f
        val left = (size.width - boxSize) / 2f
        val top = (size.height - boxSize) * 0.38f
        val right = left + boxSize
        val bottom = top + boxSize
        val cornerRadius = 24.dp.toPx()
        val bracketLength = 34.dp.toPx()
        val strokeWidth = 3.dp.toPx()

        drawRect(color = Color.Black.copy(alpha = 0.56f))

        drawRoundRect(
            color = Color.Transparent,
            topLeft = Offset(left, top),
            size = Size(boxSize, boxSize),
            cornerRadius = CornerRadius(cornerRadius, cornerRadius),
            blendMode = BlendMode.Clear
        )

        val brackets = Path().apply {
            // Top-left
            moveTo(left, top + bracketLength)
            lineTo(left, top + cornerRadius)
            quadraticTo(left, top, left + cornerRadius, top)
            lineTo(left + bracketLength, top)

            // Top-right
            moveTo(right - bracketLength, top)
            lineTo(right - cornerRadius, top)
            quadraticTo(right, top, right, top + cornerRadius)
            lineTo(right, top + bracketLength)

            // Bottom-right
            moveTo(right, bottom - bracketLength)
            lineTo(right, bottom - cornerRadius)
            quadraticTo(right, bottom, right - cornerRadius, bottom)
            lineTo(right - bracketLength, bottom)

            // Bottom-left
            moveTo(left + bracketLength, bottom)
            lineTo(left + cornerRadius, bottom)
            quadraticTo(left, bottom, left, bottom - cornerRadius)
            lineTo(left, bottom - bracketLength)
        }

        drawPath(
            path = brackets,
            color = Color.White,
            style = Stroke(
                width = strokeWidth,
                cap = StrokeCap.Round,
                join = StrokeJoin.Round
            )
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
