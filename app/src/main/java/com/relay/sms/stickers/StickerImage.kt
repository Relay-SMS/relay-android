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
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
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
import coil.decode.VideoFrameDecoder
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
import com.relay.sms.domain.model.Attachment
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import timber.log.Timber
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.nio.ByteBuffer
import java.security.MessageDigest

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

/**
 * Shared Coil loader for stickers: GIF + (API 28+) animated
 * WebP decoding. ONE process-wide loader, so its memory cache
 * is shared by every preview: a per-preview loader (the old
 * `remember(context)` shape) gave each bubble its own empty
 * cache, and expanding a photo stack — the front photo's
 * composition identity changes from stack card to member
 * bubble — re-decoded the front photo from scratch, painting
 * the dark fallback tile for ~100ms and crossfading back
 * (Kristin's group-SMS video 2026-12-05: the front photo
 * flashes dark on open). With the shared cache the expanded
 * front/peeks are memory hits and paint on the first frame.
 */
@Composable
fun rememberStickerImageLoader(): ImageLoader {
    val context = LocalContext.current
    return remember(context) { stickerImageLoader(context) }
}

/** The one shared loader (see [rememberStickerImageLoader]). */
@Volatile
private var sharedStickerImageLoader: ImageLoader? = null

/**
 * The shared sticker [ImageLoader], built once on the
 * application context so the singleton never holds an
 * activity. Coil loaders are thread-safe and designed to be
 * shared; per-request cache policies (the notes/encrypted
 * disk-cache opt-out) still apply on top.
 */
fun stickerImageLoader(context: android.content.Context): ImageLoader =
    sharedStickerImageLoader ?: synchronized(StickerImageLoaderLock) {
        sharedStickerImageLoader ?: ImageLoader.Builder(context.applicationContext)
            .components {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                    add(ImageDecoderDecoder.Factory())
                }
                add(GifDecoder.Factory())
                // Video first frames decode through the SAME
                // loader (and memory cache) as stills: the
                // staged chip, optimistic tile and real bubble
                // must share one cache or each transition
                // re-decodes through a grey tile (Kristin
                // 2026-12-22). The decoder only claims video
                // mime types, so stills are unaffected.
                add(VideoFrameDecoder.Factory())
            }
            .build()
            .also { sharedStickerImageLoader = it }
    }

/** Lock for building [sharedStickerImageLoader] exactly once. */
private object StickerImageLoaderLock

/**
 * The one shared Coil loader for video first frames. Each
 * video bubble used to build its own loader
 * (`remember(context)`), so its memory cache died with the
 * bubble: scrolling a video out and back re-extracted the
 * frame from scratch and the preview sat grey, then snapped
 * in (Kristin 2026-12-05). One process-wide loader — the
 * same shape as the shared sticker loader — makes the
 * scroll-back a memory hit that paints on the first frame.
 * Built on the application context so the singleton never
 * holds an activity; per-request cache policies (the
 * notes/encrypted disk-cache opt-out) still apply on top.
 */
@Composable
internal fun rememberVideoImageLoader(): ImageLoader {
    val context = LocalContext.current
    return remember(context) { videoImageLoader(context) }
}

internal fun videoImageLoader(context: android.content.Context): ImageLoader =
    // One shared loader for stills AND video frames (see
    // [stickerImageLoader]): separate loaders meant separate
    // memory caches, so the bitmap the staged chip decoded
    // was invisible to the optimistic tile and again to the
    // real bubble — grey tile, then flash, on every send
    // (Kristin 2026-12-22).
    stickerImageLoader(context)

/**
 * Stable cache identity for a video first frame across scroll
 * remounts: the attachment's source + size, so the shared
 * loader's memory cache hits even though the bubble (and its
 * request) is rebuilt. A file that lands/grows at the same
 * path changes size and reloads. Pure, unit-tested.
 */
internal fun videoFrameCacheKey(attachment: Attachment): String =
    "video-frame:${attachment.localUri}:${attachment.sizeBytes}"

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
    // Stable identity for this sticker across scroll remounts:
    // a decrypted/chunked ByteArray is a fresh instance every
    // time its bubble re-enters composition, so keying the
    // sniff (or Coil's memory cache) on the instance restarted
    // the whole decode on every fast scroll past it — the
    // sticker vanished, then snapped back and jumped the
    // thread (Kristin 2026-12-05). Content/path identity makes
    // the remount a cache hit instead.
    val cacheKey = remember(model) { stickerModelCacheKey(model) }
    val bytes by produceState<ByteArray?>(
        initialValue = cacheKey?.let { StickerBytesCache.get(it) },
        cacheKey,
    ) {
        val cached = cacheKey?.let { StickerBytesCache.get(it) }
        if (cached != null) {
            value = cached
        } else {
            // Clear first: a composition reused for a different
            // sticker must not keep showing the previous bytes
            // while the new model is sniffed.
            value = null
            value = withContext(Dispatchers.IO) { readStickerBytes(context, model) }
            // Only file/Uri models are retained: their bytes are
            // already on disk unencrypted. A ByteArray model is
            // decrypted plaintext (notes / encrypted / chunked)
            // and is not kept past its bubble.
            val read = value
            if (read != null && cacheKey != null && model !is ByteArray) {
                StickerBytesCache.put(cacheKey, read)
            }
        }
    }
    val loaded = bytes
    // The plain Coil render: static stickers, the API 26–27
    // animated-WebP still, and the fallback while an animated
    // decode runs or if it fails (a still first frame beats a
    // blank tile — and beats the layout collapse a
    // render-nothing decode state caused).
    val coilFallback: @Composable () -> Unit = {
        CoilStickerImage(
            model,
            imageLoader,
            contentDescription,
            Modifier.fillMaxSize(),
            effectiveContentScale,
            error,
            fallback,
            cacheKey,
        )
    }
    // The caller's modifier owns the tile size in EVERY state
    // (sniffing, decoding, animating, failed): the animated
    // branches used to render nothing while decoding, so the
    // bubble collapsed to its minimum and the thread jumped
    // when the sticker reappeared.
    Box(modifier = modifier) {
        when {
            loaded != null && isApng(loaded) ->
                ApngImage(
                    loaded,
                    contentDescription,
                    Modifier.fillMaxSize(),
                    effectiveContentScale,
                    coilFallback,
                )
            loaded != null && detectStickerFormat(loaded)?.extension == "tgs" ->
                TgsImage(loaded, Modifier.fillMaxSize(), effectiveContentScale, coilFallback)
            loaded != null &&
                Build.VERSION.SDK_INT >= Build.VERSION_CODES.P &&
                isAnimatedWebP(loaded) ->
                AnimatedWebPImage(
                    model,
                    loaded,
                    contentDescription,
                    Modifier.fillMaxSize(),
                    effectiveContentScale,
                    coilFallback,
                )
            else -> coilFallback()
        }
    }
}

/**
 * Stable cache identity for a sticker [model] across scroll
 * remounts (see [StickerImage]): file path + length + mtime,
 * Uri string, or a content hash for decrypted bytes. Null for
 * a model shape with no stable identity. Pure, unit-tested.
 */
internal fun stickerModelCacheKey(model: Any?): String? = when (model) {
    is ByteArray ->
        "bytes:${model.size}:" +
            MessageDigest.getInstance("SHA-256").digest(model)
                .joinToString("") { "%02x".format(it) }
    is File -> "file:${model.absolutePath}:${model.length()}:${model.lastModified()}"
    is Uri -> "uri:$model"
    is String -> File(model).let {
        "file:${it.absolutePath}:${it.length()}:${it.lastModified()}"
    }
    else -> null
}

/**
 * Bounded process-wide cache of sniffed sticker bytes for
 * file/Uri models, so a scroll remount knows the format on
 * its first frame instead of re-reading the file off disk
 * (and flashing the Coil still, then blank, then animated).
 * LRU by access, capped by total bytes and entry count;
 * decrypted ByteArray models are never stored here.
 */
private object StickerBytesCache {
    private val entries = LinkedHashMap<String, ByteArray>(16, 0.75f, true)
    private var totalBytes = 0L

    @Synchronized
    fun get(key: String): ByteArray? = entries[key]

    @Synchronized
    fun put(key: String, bytes: ByteArray) {
        entries.remove(key)?.let { totalBytes -= it.size }
        entries[key] = bytes
        totalBytes += bytes.size
        val iterator = entries.entries.iterator()
        while (
            (totalBytes > MAX_CACHED_STICKER_BYTES || entries.size > MAX_CACHED_STICKERS) &&
            iterator.hasNext()
        ) {
            totalBytes -= iterator.next().value.size
            iterator.remove()
        }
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
 * neither belongs in Coil's disk cache — the shared loader's
 * memory cache still applies, keyed on [cacheKey] so a fresh
 * decrypted ByteArray instance hits the still frame decoded on
 * the previous scroll pass instead of re-decoding from blank.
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
    cacheKey: String?,
) {
    val context = LocalContext.current
    AsyncImage(
        model = ImageRequest.Builder(context)
            .data(model)
            .memoryCacheKey(cacheKey)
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
        // Decoding: keep the Coil still frame up. Rendering
        // nothing here blanked the sticker (and collapsed its
        // bubble) on every scroll remount until the fresh
        // drawable landed.
        animated == null -> fallback()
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
    // Decoding: keep the Coil still frame up instead of
    // blanking the tile until every frame is composited.
    val result = decoded ?: run {
        fallback()
        return
    }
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
    fallback: @Composable () -> Unit,
) {
    val json = remember(bytes) { parseTelegramSticker(bytes)?.json }
    val composition by rememberLottieComposition(LottieCompositionSpec.JsonString(json ?: "{}"))
    // No composition yet (or unparseable): the Coil still,
    // never a blank tile.
    if (json == null || composition == null) {
        fallback()
        return
    }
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

/** [StickerBytesCache] bounds: a thread's worth of stickers, no more. */
private const val MAX_CACHED_STICKER_BYTES = 16L * 1024L * 1024L
private const val MAX_CACHED_STICKERS = 16
