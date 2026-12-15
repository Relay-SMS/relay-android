/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.ui.components

import android.Manifest
import android.os.SystemClock
import android.util.Size
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import androidx.camera.core.Preview
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.google.accompanist.permissions.ExperimentalPermissionsApi
import com.google.accompanist.permissions.PermissionStatus
import com.google.accompanist.permissions.rememberPermissionState
import com.google.zxing.BarcodeFormat
import com.google.zxing.BinaryBitmap
import com.google.zxing.DecodeHintType
import com.google.zxing.MultiFormatReader
import com.google.zxing.PlanarYUVLuminanceSource
import com.google.zxing.common.GlobalHistogramBinarizer
import com.google.zxing.common.HybridBinarizer
import com.relay.sms.R
import com.relay.sms.system.settings.ouvrirLaFicheDeLApplication
import timber.log.Timber
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * The shared QR scanner (pairing codes and license keys): a
 * full-screen black view with the camera preview, a centred frame
 * to aim with, and the hint (or the scan error) at the bottom. The
 * camera permission is requested here, at the moment it is needed —
 * never earlier. Decoding is entirely on-device (CameraX + ZXing
 * core, no Play Services).
 */
@OptIn(ExperimentalMaterial3Api::class, ExperimentalPermissionsApi::class)
@Composable
fun QrScannerScreen(
    title: String,
    hint: String,
    scanError: String?,
    scannerEnabled: Boolean = true,
    snackbarHost: SnackbarHostState? = null,
    onQrScanned: (String) -> Unit,
    onClose: () -> Unit,
) {
    val camera = rememberPermissionCamera()
    // Shown once the scanner has run a while without decoding
    // anything, so the user knows the scanner is alive but the code
    // is not being recognised — hold steady, move closer, or show
    // the code again. Reset on every new attempt (a code scanned, an
    // error shown, or scanning paused), so it never lingers.
    var showNotRecognized by remember { mutableStateOf(false) }
    // Round 68 — the bound analysis resolution the scanner was
    // running at when it gave up, surfaced with the hint so a
    // failure is diagnosable from the device without ADB.
    var notRecognizedResolution by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(scanError, scannerEnabled) {
        showNotRecognized = false
        notRecognizedResolution = null
    }
    Scaffold(
        containerColor = Color.Black,
        topBar = {
            TopAppBar(
                title = {
                    Text(
                        title,
                        color = Color.White,
                    )
                },
                navigationIcon = {
                    IconButton(onClick = onClose) {
                        Icon(
                            Icons.AutoMirrored.Outlined.ArrowBack,
                            contentDescription = stringResource(R.string.action_back),
                            tint = Color.White,
                        )
                    }
                },
                colors = TopAppBarDefaults.topAppBarColors(containerColor = Color.Black),
            )
        },
        snackbarHost = { snackbarHost?.let { RelaySnackbarHost(it) } },
    ) { padding ->
        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .background(Color.Black),
            contentAlignment = Alignment.Center,
        ) {
            if (camera.granted) {
                CameraQrPreview(
                    enabled = scannerEnabled,
                    onQrText = onQrScanned,
                    onNoDecode = { resolution ->
                        notRecognizedResolution = resolution
                        showNotRecognized = true
                    },
                    modifier = Modifier.fillMaxSize(),
                )
                // The aim frame: a bordered square in the middle of the
                // preview. It is a guide only — ZXing reads the whole
                // frame, so a code slightly off-centre still scans.
                Box(
                    modifier = Modifier
                        .size(SCAN_FRAME_SIZE_DP.dp)
                        .border(2.dp, Color.White.copy(alpha = 0.8f), RoundedCornerShape(24.dp)),
                )
                Column(
                    horizontalAlignment = Alignment.CenterHorizontally,
                    modifier = Modifier
                        .align(Alignment.BottomCenter)
                        .fillMaxWidth()
                        .padding(start = 32.dp, end = 32.dp, bottom = 48.dp),
                ) {
                    if (scanError != null) {
                        Text(
                            text = scanError,
                            color = Color.White,
                            style = MaterialTheme.typography.bodyMedium,
                            textAlign = TextAlign.Center,
                        )
                        Spacer(Modifier.size(12.dp))
                    }
                    Text(
                        text = hint,
                        color = Color.White.copy(alpha = 0.7f),
                        style = MaterialTheme.typography.bodyMedium,
                        textAlign = TextAlign.Center,
                    )
                    if (showNotRecognized) {
                        Spacer(Modifier.size(8.dp))
                        // Round 68 — the bound resolution rides
                        // with the hint (no new string: the
                        // resolution is diagnostics, not copy).
                        val hint = stringResource(R.string.qr_scan_not_recognized)
                        Text(
                            text = notRecognizedResolution?.let { "$hint ($it)" } ?: hint,
                            color = Color.White.copy(alpha = 0.7f),
                            style = MaterialTheme.typography.bodyMedium,
                            textAlign = TextAlign.Center,
                        )
                    }
                }
            } else {
                Column(
                    horizontalAlignment = Alignment.CenterHorizontally,
                    modifier = Modifier.padding(horizontal = 32.dp),
                ) {
                    Text(
                        text = stringResource(R.string.qr_scan_camera_needed),
                        color = Color.White,
                        style = MaterialTheme.typography.bodyLarge,
                        textAlign = TextAlign.Center,
                    )
                    Spacer(Modifier.size(24.dp))
                    RelayPrimaryButton(
                        text = stringResource(R.string.qr_scan_allow_camera),
                        onClick = camera.request,
                    )
                }
            }
        }
    }
}

/** The CAMERA permission, requested at scan time (accompanist, as elsewhere in the app). */
@Stable
private class CameraPermission(
    val granted: Boolean,
    val request: () -> Unit,
)

/**
 * Mirrors [com.relay.sms.ui.components.rememberPermissionLocalisation]:
 * after two denials Android answers instantly without showing a dialog,
 * so a denial that arrives faster than a human could tap it means the
 * permission can only be granted from the app's system page — open it
 * instead of leaving a dead button.
 */
@OptIn(ExperimentalPermissionsApi::class)
@Composable
private fun rememberPermissionCamera(): CameraPermission {
    val context = LocalContext.current
    val requestStarted = remember { mutableLongStateOf(0L) }
    val state = rememberPermissionState(
        permission = Manifest.permission.CAMERA,
        onPermissionResult = { granted ->
            val instant = SystemClock.elapsedRealtime() - requestStarted.longValue <
                QR_SEUIL_SANS_DIALOGUE_MS
            if (!granted && instant) {
                ouvrirLaFicheDeLApplication(context)
            }
        },
    )
    return CameraPermission(
        granted = state.status == PermissionStatus.Granted,
        request = {
            requestStarted.longValue = SystemClock.elapsedRealtime()
            state.launchPermissionRequest()
        },
    )
}

/**
 * CameraX preview + ZXing decoding. The preview binds to the activity
 * lifecycle, the analyzer runs on its own thread, and both are torn
 * down when the scanner leaves composition — the camera must not keep
 * running (and draining the battery) after the user closes the
 * scanner. Decoding pauses while [enabled] is false (a code is already
 * waiting for the user's confirm), and resumes when it is dismissed.
 * The analysis stream runs at 1280x720, not CameraX's 640x480
 * default: the dense pairing QR (version 9, 53x53 modules) is only
 * ~3.5 px per module at 640x480, below what ZXing reliably decodes
 * off a monitor — at 1280x720 it is ~7 px. [onNoDecode] fires once
 * the scanner has run a while without decoding anything, so the
 * screen can tell the user to hold steady; it carries the bound
 * frame resolution (`"1280x720"`) for the hint.
 */
@Composable
private fun CameraQrPreview(
    enabled: Boolean,
    onQrText: (String) -> Unit,
    onNoDecode: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val previewView = remember {
        PreviewView(context).apply {
            scaleType = PreviewView.ScaleType.FILL_CENTER
        }
    }
    val analysisExecutor = remember { Executors.newSingleThreadExecutor() }
    val enabledState = rememberUpdatedState(enabled)
    val onQrTextState = rememberUpdatedState(onQrText)
    val onNoDecodeState = rememberUpdatedState(onNoDecode)
    var cameraProvider by remember { mutableStateOf<ProcessCameraProvider?>(null) }
    var bindFailed by remember { mutableStateOf(false) }
    val disposed = remember { AtomicBoolean(false) }

    DisposableEffect(Unit) {
        onDispose {
            disposed.set(true)
            cameraProvider?.unbindAll()
            analysisExecutor.shutdown()
        }
    }

    LaunchedEffect(Unit) {
        val providerFuture = ProcessCameraProvider.getInstance(context)
        providerFuture.addListener(
            {
                if (disposed.get()) return@addListener
                val provider = runCatching { providerFuture.get() }.getOrNull()
                if (provider == null) {
                    bindFailed = true
                    return@addListener
                }
                cameraProvider = provider
                val preview = Preview.Builder().build().also {
                    it.setSurfaceProvider(previewView.surfaceProvider)
                }
                val analysis = ImageAnalysis.Builder()
                    .setResolutionSelector(
                        ResolutionSelector.Builder()
                            .setResolutionStrategy(
                                ResolutionStrategy(
                                    Size(ANALYSIS_WIDTH, ANALYSIS_HEIGHT),
                                    ResolutionStrategy.FALLBACK_RULE_CLOSEST_HIGHER_THEN_LOWER,
                                ),
                            )
                            .build(),
                    )
                    .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                    .build()
                    .also {
                        it.setAnalyzer(
                            analysisExecutor,
                            QrCodeAnalyzer(
                                isEnabled = { enabledState.value },
                                onQrText = { text -> onQrTextState.value(text) },
                                onNoDecode = { resolution ->
                                    onNoDecodeState.value(resolution)
                                },
                            ),
                        )
                    }
                runCatching {
                    provider.unbindAll()
                    provider.bindToLifecycle(
                        lifecycleOwner,
                        CameraSelector.DEFAULT_BACK_CAMERA,
                        preview,
                        analysis,
                    )
                }.onSuccess {
                    Timber.d("QR scanner bound, analysis target ${ANALYSIS_WIDTH}x$ANALYSIS_HEIGHT")
                }.onFailure {
                    bindFailed = true
                }
            },
            ContextCompat.getMainExecutor(context),
        )
    }

    Box(modifier = modifier, contentAlignment = Alignment.Center) {
        AndroidView(factory = { previewView }, modifier = Modifier.fillMaxSize())
        if (bindFailed) {
            Text(
                text = stringResource(R.string.qr_scan_camera_error),
                color = Color.White,
                style = MaterialTheme.typography.bodyMedium,
                textAlign = TextAlign.Center,
                modifier = Modifier.padding(horizontal = 32.dp),
            )
        }
    }
}

/** Y-plane bytes plus their dimensions after a rotation. */
internal data class RotatedYuv(
    val data: ByteArray,
    val width: Int,
    val height: Int,
)

/** Y-plane bytes plus their dimensions after 2x downsampling. */
internal data class DownsampledYuv(
    val data: ByteArray,
    val width: Int,
    val height: Int,
)

/**
 * Round 68 — downsamples Y-plane bytes 2x by averaging each 2x2
 * block (a box low-pass). An odd edge keeps its partial block
 * (averaged over the pixels that exist). Pure function, no
 * Android APIs — the regression test drives it directly, and
 * [QrCodeAnalyzer] uses it for the moiré retry: the average
 * attenuates the high-frequency LCD moiré that defeats ZXing's
 * binarizers at full resolution, while QR modules survive.
 */
internal fun downsampleYuv2x(data: ByteArray, width: Int, height: Int): DownsampledYuv {
    val newWidth = (width + 1) / 2
    val newHeight = (height + 1) / 2
    val downsampled = ByteArray(newWidth * newHeight)
    for (y in 0 until newHeight) {
        for (x in 0 until newWidth) {
            var sum = 0
            var count = 0
            for (dy in 0 until 2) {
                for (dx in 0 until 2) {
                    val sx = x * 2 + dx
                    val sy = y * 2 + dy
                    if (sx < width && sy < height) {
                        sum += data[sy * width + sx].toInt() and 0xFF
                        count++
                    }
                }
            }
            downsampled[y * newWidth + x] = (sum / count).toByte()
        }
    }
    return DownsampledYuv(downsampled, newWidth, newHeight)
}

/**
 * Rotates compacted Y-plane bytes 90 degrees counter-clockwise.
 * Returns the rotated bytes with swapped dimensions (new width is the
 * old height, new height is the old width). Pure function, no Android
 * APIs — the regression test drives it directly.
 *
 * This exists because ZXing's `PlanarYUVLuminanceSource` does not
 * support `rotateCounterClockwise()`: it inherits the base method,
 * which unconditionally throws `UnsupportedOperationException` — and
 * calling it on a portrait frame killed the app on the first frame
 * (2026-11-13). Never rotate via the source; rotate the bytes.
 */
internal fun rotateYuv90CounterClockwise(
    data: ByteArray,
    width: Int,
    height: Int,
): RotatedYuv {
    val newWidth = height
    val rotated = ByteArray(data.size)
    for (y in 0 until height) {
        for (x in 0 until width) {
            // Source pixel (x, y) lands at (y, width - 1 - x).
            rotated[(width - 1 - x) * newWidth + y] = data[y * width + x]
        }
    }
    return RotatedYuv(rotated, newWidth, width)
}

/**
 * Decodes QR codes from the camera's YUV frames with ZXing core —
 * pure Java, on-device, no Play Services (ML Kit is forbidden here:
 * the phone has no Play Services, and the app claims no tracking).
 *
 * Only the Y (luminance) plane is read, and only QR codes are looked
 * for: pairing codes and license keys are the only things it is for.
 * Frames are rotated back to upright from
 * `imageInfo.rotationDegrees` before decoding, so the code scans in
 * any orientation. The rotation is done on the Y bytes themselves
 * ([rotateYuv90CounterClockwise]): ZXing's `PlanarYUVLuminanceSource`
 * does NOT support `rotateCounterClockwise()` — it inherits the base
 * method, which unconditionally throws — so the source must be built
 * from already-upright bytes.
 *
 * The hints are honoured only because decoding goes through
 * `decodeWithState`: plain `decode()` clears them — ZXing 3.5.4's
 * `MultiFormatReader.decode` calls `setHints(null)` on every frame,
 * which would drop TRY_HARDER and the QR-only format list and leave
 * the reader trying every format with no hints at all.
 *
 * Round 68 — a third decode attempt on a 2x-downsampled frame
 * (see [decodeDownsampled]): LCD moiré — the monitor's grid
 * beating against the sensor pitch — defeats both binarizers at
 * full resolution on some sensors (the OnePlus test phone), while
 * the 2x2 box average attenuates the high-frequency interference
 * and the modules survive it. The full-res attempts stay first,
 * so the path that works today (Pixel 8) is untouched.
 */
private class QrCodeAnalyzer(
    private val isEnabled: () -> Boolean,
    private val onQrText: (String) -> Unit,
    private val onNoDecode: (String) -> Unit = {},
) : ImageAnalysis.Analyzer {

    private val reader = MultiFormatReader().apply {
        setHints(
            mapOf(
                DecodeHintType.POSSIBLE_FORMATS to listOf(BarcodeFormat.QR_CODE),
                DecodeHintType.TRY_HARDER to true,
            ),
        )
    }

    /** True once the first frame's size has been logged. */
    private var resolutionLogged = false

    /** Most recent frame's size, for the no-decode log and hint. */
    private var lastFrameWidth = 0
    private var lastFrameHeight = 0

    /** Elapsed-realtime ms of the first undecodable frame of the current run, 0 when none. */
    private var noDecodeSinceMs = 0L

    /** Elapsed-realtime ms the no-decode log and hint last fired, 0 when never. */
    private var lastNoDecodeLogMs = 0L

    override fun analyze(image: ImageProxy) {
        try {
            lastFrameWidth = image.width
            lastFrameHeight = image.height
            logFrameResolutionOnce(image)
            if (!isEnabled()) {
                resetNoDecodeTracking()
                return
            }
            // A bad frame must never kill the app: the analyzer
            // runs on a background executor thread, where an
            // uncaught exception kills the whole process. A
            // failed frame is just skipped — the next frame
            // follows in milliseconds.
            val text = runCatching { decode(image) }.getOrNull()
            if (text != null) {
                resetNoDecodeTracking()
                onQrText(text)
            } else {
                trackNoDecode()
            }
        } finally {
            // Every frame must be closed, decoded or not — a leaked
            // frame stalls the pipeline.
            image.close()
        }
    }

    /**
     * Logs the real analysis resolution once, from the first frame
     * that arrives: the bound resolution is what decides whether a
     * dense code is decodable, and the requested target alone does
     * not prove what the device actually delivered.
     */
    private fun logFrameResolutionOnce(image: ImageProxy) {
        if (resolutionLogged) return
        resolutionLogged = true
        Timber.d("QR scanner: analysing frames at ${image.width}x${image.height}")
    }

    /**
     * Tracks a run of frames that decoded nothing. Once the run
     * passes [NO_DECODE_HINT_DELAY_MS], logs (at most every
     * [NO_DECODE_LOG_INTERVAL_MS]) and reports it, so a scanner
     * that is alive but cannot read the code leaves on-device
     * evidence instead of failing silently — and the screen can
     * tell the user to hold steady. A decode, or scanning being
     * paused, resets the run.
     */
    private fun trackNoDecode() {
        val now = SystemClock.elapsedRealtime()
        if (noDecodeSinceMs == 0L) {
            noDecodeSinceMs = now
            return
        }
        if (now - noDecodeSinceMs < NO_DECODE_HINT_DELAY_MS) return
        if (now - lastNoDecodeLogMs < NO_DECODE_LOG_INTERVAL_MS) return
        lastNoDecodeLogMs = now
        // Round 68 — the bound resolution rides with the log and
        // the hint: the next failure is diagnosable from the
        // device, without ADB.
        val resolution = "${lastFrameWidth}x$lastFrameHeight"
        Timber.d(
            "QR scanner: no code decoded after ${(now - noDecodeSinceMs) / 1000}s of frames " +
                "at $resolution",
        )
        onNoDecode(resolution)
    }

    private fun resetNoDecodeTracking() {
        noDecodeSinceMs = 0L
        lastNoDecodeLogMs = 0L
    }

    /**
     * One decode attempt against [bitmap]. Uses `decodeWithState`,
     * not `decode`: `decode()` clears the hints set in the
     * constructor (see the class doc), which would drop TRY_HARDER
     * and the QR-only format list on the first frame.
     */
    private fun decodeBitmap(bitmap: BinaryBitmap): String? =
        runCatching { reader.decodeWithState(bitmap).text }.getOrNull()

    private fun decode(image: ImageProxy): String? {
        val plane = image.planes[0]
        val width = image.width
        val height = image.height
        val rowStride = plane.rowStride
        val buffer = plane.buffer
        // Round 68 — the spec minimum: YUV_420_888 only guarantees
        // `rowStride * (height - 1) + width` bytes for the Y plane
        // (the last row is unpadded). The old `rowStride * height`
        // guard rejected every frame from a HAL that allocates
        // exactly the minimum.
        if (buffer.remaining() < rowStride * (height - 1) + width) return null
        val yuv = ByteArray(buffer.remaining())
        buffer.get(yuv)
        // The Y plane's rows may be padded (rowStride > width): compact
        // them before handing the bytes to ZXing.
        var data = if (rowStride == width) {
            yuv
        } else {
            val compact = ByteArray(width * height)
            for (y in 0 until height) {
                yuv.copyInto(compact, y * width, y * rowStride, y * rowStride + width)
            }
            compact
        }
        var frameWidth = width
        var frameHeight = height
        // Rotate the Y bytes back to upright BEFORE building the
        // source: ZXing's PlanarYUVLuminanceSource throws on
        // rotateCounterClockwise(), so the source must be built from
        // already-upright bytes.
        repeat(image.imageInfo.rotationDegrees / 90) {
            val rotated = rotateYuv90CounterClockwise(data, frameWidth, frameHeight)
            data = rotated.data
            frameWidth = rotated.width
            frameHeight = rotated.height
        }
        val source = PlanarYUVLuminanceSource(
            data,
            frameWidth,
            frameHeight,
            0,
            0,
            frameWidth,
            frameHeight,
            false,
        )
        // HybridBinarizer first (best on clean frames); a frame it
        // cannot binarize — glare or moiré off a monitor — gets a
        // second chance with the global threshold, then a third on
        // the 2x-downsampled frame (round 68), before giving up.
        return decodeBitmap(BinaryBitmap(HybridBinarizer(source)))
            ?: decodeBitmap(BinaryBitmap(GlobalHistogramBinarizer(source)))
            ?: decodeDownsampled(data, frameWidth, frameHeight)
    }

    /**
     * Round 68 — the moiré retry: a 2x-downsampled copy of the
     * frame (each 2x2 block averaged — a box low-pass) decoded
     * with HybridBinarizer. The average attenuates the
     * high-frequency LCD moiré that defeats both binarizers at
     * full resolution, while the QR modules — several pixels
     * wide even downsampled — survive it. Runs only after both
     * full-res attempts fail, so clean frames never pay for it.
     */
    private fun decodeDownsampled(data: ByteArray, width: Int, height: Int): String? {
        val downsampled = downsampleYuv2x(data, width, height)
        val source = PlanarYUVLuminanceSource(
            downsampled.data,
            downsampled.width,
            downsampled.height,
            0,
            0,
            downsampled.width,
            downsampled.height,
            false,
        )
        return decodeBitmap(BinaryBitmap(HybridBinarizer(source)))
    }
}

/** Side of the square aim frame in the scanner, in dp. */
private const val SCAN_FRAME_SIZE_DP = 264

/** Analysis-stream target: 1280x720, not CameraX's 640x480 default (see [CameraQrPreview]). */
private const val ANALYSIS_WIDTH = 1280
private const val ANALYSIS_HEIGHT = 720

/** No-decode run length before the scanner reports it (log + "hold steady" hint). */
private const val NO_DECODE_HINT_DELAY_MS = 5_000L

/** Minimum gap between repeated no-decode logs while the run continues. */
private const val NO_DECODE_LOG_INTERVAL_MS = 10_000L

/**
 * A dialog shown and refused by a human takes far longer than this —
 * see [com.relay.sms.ui.components.rememberPermissionLocalisation]
 * for why the threshold exists.
 */
private const val QR_SEUIL_SANS_DIALOGUE_MS = 400L
