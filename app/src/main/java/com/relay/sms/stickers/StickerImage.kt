/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.stickers

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.ImageDecoder
import android.graphics.Paint
import android.graphics.PorterDuff
import android.graphics.PorterDuffXfermode
import android.graphics.Rect
import android.graphics.drawable.AnimatedImageDrawable
import android.net.Uri
import android.os.Build
import android.widget.ImageView
import androidx.annotation.RequiresApi
import androidx.compose.foundation.Image
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.painter.Painter
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.viewinterop.AndroidView
import coil.ImageLoader
import coil.compose.AsyncImage
import coil.decode.GifDecoder
import coil.decode.ImageDecoderDecoder
import coil.request.CachePolicy
import coil.request.ImageRequest
import com.airbnb.lottie.LottieCompositionFactory
import com.airbnb.lottie.LottieDrawable
import com.airbnb.lottie.compose.LottieAnimation
import com.airbnb.lottie.compose.LottieCompositionSpec
import com.airbnb.lottie.compose.LottieConstants
import com.airbnb.lottie.compose.rememberLottieComposition
import com.relay.sms.data.stickers.ApngBlendOp
import com.relay.sms.data.stickers.ApngDisposeOp
import com.relay.sms.data.stickers.apngLoopFinished
import com.relay.sms.data.stickers.detectStickerFormat
import com.relay.sms.data.stickers.isAnimatedWebP
import com.relay.sms.data.stickers.isApng
import com.relay.sms.data.stickers.parseApng
import com.relay.sms.data.stickers.parseTelegramSticker
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import timber.log.Timber
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.nio.ByteBuffer

/**
 * The one sticker rendering path, shared by the drawer, the pack
 * view and the thread bubble:
 *
 * - Animated WebP animates through the platform `ImageDecoder`
 *   on API 28+, rendered by a platform [ImageView] (see
 *   [AnimatedWebPImage] for why Coil is bypassed); on API 26–27
 *   it shows the static first frame (min SDK is 26).
 * - APNG animates through the own-code parser/compositor below
 *   (Android has no APNG decoder).
 * - Telegram `.tgs` animates through Lottie (already in the tree
 *   for the splash logo; local rendering, no network).
 * - Everything else is a plain Coil image through the same loader.
 */

/** Shared Coil loader for stickers: GIF + (API 28+) animated WebP decoding. */
@Composable
fun rememberStickerImageLoader(): ImageLoader {
    val context = LocalContext.current
    return remember(context) { stickerImageLoader(context) }
}

/** Builds the shared sticker [ImageLoader] (see [rememberStickerImageLoader]). */
fun stickerImageLoader(context: android.content.Context): ImageLoader =
    ImageLoader.Builder(context)
        .components {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                add(ImageDecoderDecoder.Factory())
            }
            add(GifDecoder.Factory())
        }
        .build()

/**
 * Renders one sticker from a [File], [ByteArray], [Uri] or path
 * model, animating APNG / .tgs / animated WebP as above. Bytes are
 * read off the main thread only to sniff the format; a model whose
 * bytes cannot be read falls back to plain Coil rendering.
 *
 * A sticker's whole canvas always fits inside the caller's box:
 * [ContentScale.Crop] is coerced to [ContentScale.Fit] here, at
 * the one rendering path, so no surface (thread, drawer, pack
 * view, staged chip) can crop an animated frame whose artwork
 * moves toward a canvas edge (Kristin 2026-12-04: a thumbs-up
 * cut off at the top). Photos keep their own crop path and never
 * render through here.
 */
@Composable
fun StickerImage(
    model: Any?,
    contentDescription: String?,
    modifier: Modifier = Modifier,
    contentScale: ContentScale = ContentScale.Fit,
    error: Painter? = null,
    fallback: Painter? = null,
) {
    val effectiveContentScale = stickerContentScale(contentScale)
    val context = LocalContext.current
    val imageLoader = rememberStickerImageLoader()
    val bytes by produceState<ByteArray?>(initialValue = null, model) {
        value = withContext(Dispatchers.IO) { readStickerBytes(context, model) }
    }
    val loaded = bytes
    // The plain Coil render: static stickers, the API 26–27
    // animated-WebP still, and the fallback when an animated
    // decode fails (a still first frame beats a blank tile).
    val coilFallback: @Composable () -> Unit = {
        CoilStickerImage(
            model,
            imageLoader,
            contentDescription,
            modifier,
            effectiveContentScale,
            error,
            fallback,
        )
    }
    when {
        loaded != null && isApng(loaded) ->
            ApngImage(loaded, contentDescription, modifier, effectiveContentScale, coilFallback)
        loaded != null && detectStickerFormat(loaded)?.extension == "tgs" ->
            TgsImage(loaded, modifier, effectiveContentScale)
        loaded != null &&
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.P &&
            isAnimatedWebP(loaded) ->
            AnimatedWebPImage(
                model,
                loaded,
                contentDescription,
                modifier,
                effectiveContentScale,
                coilFallback,
            )
        else -> coilFallback()
    }
}

/**
 * The scale a sticker actually renders at: never
 * [ContentScale.Crop] (see [StickerImage]). Pure, unit-tested.
 */
internal fun stickerContentScale(requested: ContentScale): ContentScale =
    if (requested == ContentScale.Crop) ContentScale.Fit else requested

/**
 * The plain Coil sticker render. The disk cache is disabled: the
 * source is already a local file (drawer / pack view) or decrypted
 * plaintext handed over as bytes (thread / notes override), and
 * neither belongs in Coil's disk cache — the memory cache of the
 * per-composition loader still applies.
 */
@Composable
private fun CoilStickerImage(
    model: Any?,
    imageLoader: ImageLoader,
    contentDescription: String?,
    modifier: Modifier,
    contentScale: ContentScale,
    error: Painter?,
    fallback: Painter?,
) {
    val context = LocalContext.current
    AsyncImage(
        model = ImageRequest.Builder(context)
            .data(model)
            .diskCachePolicy(CachePolicy.DISABLED)
            .build(),
        imageLoader = imageLoader,
        contentDescription = contentDescription,
        contentScale = contentScale,
        modifier = modifier,
        error = error,
        fallback = fallback,
    )
}

/** Reads a sticker model's bytes for format sniffing; null when unreadable or oversized. */
private fun readStickerBytes(context: android.content.Context, model: Any?): ByteArray? =
    runCatching {
        when (model) {
            is ByteArray -> model
            is File -> model.takeIf { it.length() in 1..MAX_SNIFF_BYTES }?.readBytes()
            is Uri -> context.contentResolver.openInputStream(model)?.use { readBytesCapped(it) }
            is String -> File(model).takeIf { it.length() in 1..MAX_SNIFF_BYTES }?.readBytes()
            else -> null
        }
    }.getOrNull()

/** Reads [input] fully, or null once it passes [MAX_SNIFF_BYTES] (never buffers past the cap). */
private fun readBytesCapped(input: InputStream): ByteArray? {
    val out = ByteArrayOutputStream()
    val buffer = ByteArray(SNIFF_READ_CHUNK_BYTES)
    while (true) {
        val read = input.read(buffer)
        if (read < 0) break
        out.write(buffer, 0, read)
        if (out.size() > MAX_SNIFF_BYTES) return null
    }
    return out.toByteArray().takeIf { it.isNotEmpty() }
}

/**
 * Animated WebP playback (API 28+): the platform `ImageDecoder`
 * produces an [AnimatedImageDrawable], rendered by a platform
 * [ImageView] instead of through Coil/Compose.
 *
 * Why not Coil: the previous path (Coil's `ImageDecoderDecoder`
 * wrapping the drawable in its `ScaleDrawable`, drawn by
 * Coil-Compose's accompanist `DrawablePainter`) rendered the
 * first frame statically in the drawer and the thread — the
 * frames only changed when a fast scroll forced a redraw, i.e.
 * the animation clock ran but no invalidation reached the
 * Compose canvas (verified on device; the exact link in that
 * chain that drops the invalidation is a GUESS — the decoder
 * was registered, the files keep their frames, and GIFs animate
 * through Coil's separate `MovieDrawable` path, which proves
 * nothing about this one). An [ImageView] is the canonical
 * host for an [AnimatedImageDrawable]: it owns the drawable
 * callback, scheduling and invalidation natively, and each
 * composition decodes its OWN drawable instance, so no
 * memory-cache sharing can steal the callback either.
 *
 * Visible-only: the lazy grids / thread list only compose
 * visible items, and [DisposableEffect] stops the drawable
 * when the item leaves composition. A failed decode (or a
 * bytes model on API 28–29, where `ImageDecoder` has no
 * byte-array source yet) falls back to the Coil still.
 */
@RequiresApi(Build.VERSION_CODES.P)
@Composable
private fun AnimatedWebPImage(
    model: Any?,
    bytes: ByteArray,
    contentDescription: String?,
    modifier: Modifier,
    contentScale: ContentScale,
    fallback: @Composable () -> Unit,
) {
    val context = LocalContext.current
    var drawable by remember(bytes) { mutableStateOf<AnimatedImageDrawable?>(null) }
    var failed by remember(bytes) { mutableStateOf(false) }
    LaunchedEffect(bytes) {
        val decoded = withContext(Dispatchers.Default) {
            decodeAnimatedWebP(context, model, bytes)
        }
        if (decoded == null) failed = true else drawable = decoded
    }
    val animated = drawable
    when {
        failed -> fallback()
        animated == null -> Unit // Decoding: the caller's modifier already reserves the tile.
        else -> {
            DisposableEffect(animated) {
                onDispose { animated.stop() }
            }
            AndroidView(
                factory = { viewContext ->
                    ImageView(viewContext).apply {
                        scaleType = contentScale.toImageViewScaleType()
                        // Start on attach, stop on detach: starting
                        // an AnimatedImageDrawable before its host
                        // view is attached can leave it running-but-
                        // unscheduled (static first frame), and lazy
                        // grids recycle cells by detaching them.
                        addOnAttachStateChangeListener(
                            object : android.view.View.OnAttachStateChangeListener {
                                override fun onViewAttachedToWindow(view: android.view.View) {
                                    val current = (view as ImageView).drawable
                                        as? AnimatedImageDrawable
                                    if (current != null && !current.isRunning) current.start()
                                }

                                override fun onViewDetachedFromWindow(view: android.view.View) {
                                    ((view as ImageView).drawable as? AnimatedImageDrawable)
                                        ?.stop()
                                }
                            },
                        )
                    }
                },
                update = { view ->
                    view.contentDescription = contentDescription
                    view.scaleType = contentScale.toImageViewScaleType()
                    if (view.drawable !== animated) view.setImageDrawable(animated)
                    // Post so the start lands after attach/layout
                    // when update runs ahead of both.
                    view.post { if (!animated.isRunning) animated.start() }
                },
                modifier = modifier,
            )
        }
    }
}

/**
 * Decodes an animated WebP to its [AnimatedImageDrawable],
 * looping forever (the previous Coil path forced the same).
 * File / Uri models decode from their source on every API 28+;
 * a bytes model needs the `ByteBuffer` source (API 30+), so on
 * API 28–29 it returns null and the caller shows the still.
 * Null on any failure.
 */
@RequiresApi(Build.VERSION_CODES.P)
private fun decodeAnimatedWebP(
    context: android.content.Context,
    model: Any?,
    bytes: ByteArray,
): AnimatedImageDrawable? = runCatching {
    val source = when {
        model is File -> ImageDecoder.createSource(model)
        model is Uri -> ImageDecoder.createSource(context.contentResolver, model)
        model is String -> ImageDecoder.createSource(File(model))
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.R ->
            ImageDecoder.createSource(ByteBuffer.wrap(bytes))
        else -> return@runCatching null
    }
    (ImageDecoder.decodeDrawable(source) as? AnimatedImageDrawable)?.apply {
        repeatCount = AnimatedImageDrawable.REPEAT_INFINITE
    }
}.getOrNull()

/**
 * The [ImageView] scale type matching a Compose [ContentScale].
 * No crop arm: [stickerContentScale] already coerced Crop to Fit,
 * so an animated sticker can never center-crop here either.
 */
private fun ContentScale.toImageViewScaleType(): ImageView.ScaleType = when (this) {
    ContentScale.FillBounds -> ImageView.ScaleType.FIT_XY
    ContentScale.Inside -> ImageView.ScaleType.CENTER_INSIDE
    ContentScale.None -> ImageView.ScaleType.CENTER
    else -> ImageView.ScaleType.FIT_CENTER
}

/**
 * APNG playback: composite every frame once, then loop with each
 * frame's delay. The loop only runs while composed (the lazy
 * grids / thread list compose visible items only), and a decode
 * that yields no frames falls back to the Coil still instead of
 * a blank tile.
 */
@Composable
private fun ApngImage(
    bytes: ByteArray,
    contentDescription: String?,
    modifier: Modifier,
    contentScale: ContentScale,
    fallback: @Composable () -> Unit,
) {
    val decoded by produceState<Pair<List<ApngDisplayFrame>, Int>?>(
        initialValue = null,
        bytes,
    ) {
        value = withContext(Dispatchers.Default) { decodeApng(bytes) }
    }
    val result = decoded ?: return // Decoding: the caller's modifier already reserves the tile.
    // Diagnostic (Kristin 2026-12-03, still not animated after
    // the loop fix): one line per APNG decode so a device log
    // shows whether ApngImage is reached and how many frames
    // survived compositing.
    LaunchedEffect(result) {
        Timber.d(
            "ApngImage decoded frames=%d loopCount=%d bytes=%d",
            result.first.size,
            result.second,
            bytes.size,
        )
    }
    val frames = result.first
    if (frames.isEmpty()) {
        // Parse/composite yielded nothing: the Coil still below
        // is why such a sticker looks static, so say so in the
        // log instead of failing silently.
        Timber.w("ApngImage no frames decoded bytes=%d, showing still", bytes.size)
        fallback()
        return
    }
    val loopCount = result.second
    var index by remember(frames) { mutableIntStateOf(0) }
    LaunchedEffect(frames) {
        if (frames.size <= 1) return@LaunchedEffect
        // APNG loopCount 0 means loop forever (the Signal norm) —
        // counting DOWN from it ran zero passes and froze every
        // such sticker on frame 0. Count completed passes up and
        // let [apngLoopFinished] decide (never, for 0).
        var loopsCompleted = 0
        while (!apngLoopFinished(loopCount, loopsCompleted)) {
            for (i in frames.indices) {
                index = i
                delay(frames[i].delayMs)
            }
            loopsCompleted++
        }
        index = frames.lastIndex
    }
    Image(
        bitmap = frames[index.coerceIn(frames.indices)].bitmap.asImageBitmap(),
        contentDescription = contentDescription,
        contentScale = contentScale,
        modifier = modifier,
    )
}

/** One composited APNG frame ready to display. */
private data class ApngDisplayFrame(val bitmap: Bitmap, val delayMs: Long)

/**
 * Composites an APNG's frames onto a canvas honouring each frame's
 * position, blend op (SOURCE clears the rect first, OVER alpha-
 * blends) and dispose op (NONE keeps, BACKGROUND clears the rect,
 * PREVIOUS restores the pre-frame canvas). Empty on any failure —
 * the caller then falls back to the Coil still rather than a
 * broken tile; the import validation already proved the file
 * decodable in shape.
 */
private fun decodeApng(bytes: ByteArray): Pair<List<ApngDisplayFrame>, Int> = runCatching {
    val animation = parseApng(bytes) ?: return@runCatching emptyList<ApngDisplayFrame>() to 0
    val canvasBitmap = Bitmap.createBitmap(animation.width, animation.height, Bitmap.Config.ARGB_8888)
    val canvas = Canvas(canvasBitmap)
    val clearPaint = Paint().apply { xfermode = PorterDuffXfermode(PorterDuff.Mode.CLEAR) }
    val drawPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    val display = mutableListOf<ApngDisplayFrame>()
    for (frame in animation.frames.take(MAX_APNG_FRAMES)) {
        val frameBitmap = BitmapFactory.decodeByteArray(frame.pngBytes, 0, frame.pngBytes.size)
            ?: continue
        val previous = if (frame.disposeOp == ApngDisposeOp.PREVIOUS) {
            canvasBitmap.copy(Bitmap.Config.ARGB_8888, false)
        } else {
            null
        }
        val rect = Rect(frame.x, frame.y, frame.x + frame.width, frame.y + frame.height)
        if (frame.blendOp == ApngBlendOp.SOURCE) canvas.drawRect(rect, clearPaint)
        canvas.drawBitmap(frameBitmap, frame.x.toFloat(), frame.y.toFloat(), drawPaint)
        frameBitmap.recycle()
        display += ApngDisplayFrame(canvasBitmap.copy(Bitmap.Config.ARGB_8888, false), frame.delayMs)
        when (frame.disposeOp) {
            ApngDisposeOp.NONE -> Unit
            ApngDisposeOp.BACKGROUND -> canvas.drawRect(rect, clearPaint)
            ApngDisposeOp.PREVIOUS -> previous?.let { snapshot ->
                canvas.drawBitmap(
                    snapshot,
                    0f,
                    0f,
                    Paint().apply {
                        xfermode = PorterDuffXfermode(PorterDuff.Mode.SRC)
                    },
                )
                snapshot.recycle()
            }
        }
    }
    canvasBitmap.recycle()
    display to animation.loopCount
}.getOrDefault(emptyList<ApngDisplayFrame>() to 0)

/** Telegram `.tgs` playback through Lottie, looping forever. */
@Composable
private fun TgsImage(
    bytes: ByteArray,
    modifier: Modifier,
    contentScale: ContentScale,
) {
    val json = remember(bytes) { parseTelegramSticker(bytes)?.json }
    val composition by rememberLottieComposition(LottieCompositionSpec.JsonString(json ?: "{}"))
    if (json == null) return
    LottieAnimation(
        composition = composition,
        iterations = LottieConstants.IterateForever,
        contentScale = contentScale,
        modifier = modifier,
    )
}

/**
 * The first composited APNG frame as PNG bytes, for plain MMS
 * (animation travels Relay-to-Relay only). Null on failure.
 */
fun apngFirstFramePng(bytes: ByteArray): ByteArray? =
    decodeApng(bytes).first.firstOrNull()?.bitmap?.let { bitmap ->
        runCatching {
            val out = ByteArrayOutputStream()
            check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, out)) { "PNG compress failed" }
            out.toByteArray()
        }.getOrNull()
    }

/**
 * The first frame of a `.tgs` sticker rendered to PNG bytes, for
 * plain MMS. Null on failure. Guarded end to end like every other
 * Bitmap path (plain-JVM stubs throw).
 */
fun tgsFirstFramePng(bytes: ByteArray): ByteArray? = runCatching {
    val info = parseTelegramSticker(bytes) ?: return@runCatching null
    val composition = LottieCompositionFactory.fromJsonStringSync(info.json, null).value
        ?: return@runCatching null
    val bitmap = Bitmap.createBitmap(info.width, info.height, Bitmap.Config.ARGB_8888)
    try {
        val drawable = LottieDrawable()
        drawable.composition = composition
        drawable.setBounds(0, 0, info.width, info.height)
        drawable.progress = 0f
        drawable.draw(Canvas(bitmap))
        val out = ByteArrayOutputStream()
        check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, out)) { "PNG compress failed" }
        out.toByteArray()
    } finally {
        bitmap.recycle()
    }
}.getOrNull()

/**
 * Cap on the bytes read to sniff (and, for APNG / .tgs /
 * animated WebP, to render) a sticker. Animated stickers import
 * at any size, so the old 2 MB cap silently rendered a larger
 * animated sticker as a Coil still; 8 MB covers realistic packs
 * (Signal caps stickers at 300 KB) without buffering unbounded
 * files per grid cell.
 */
private const val MAX_SNIFF_BYTES = 8L * 1024L * 1024L
private const val SNIFF_READ_CHUNK_BYTES = 8 * 1024
private const val MAX_APNG_FRAMES = 240
