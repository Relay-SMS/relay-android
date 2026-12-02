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
import android.graphics.Paint
import android.graphics.PorterDuff
import android.graphics.PorterDuffXfermode
import android.graphics.Rect
import android.net.Uri
import android.os.Build
import androidx.compose.foundation.Image
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import coil.ImageLoader
import coil.compose.AsyncImage
import coil.decode.GifDecoder
import coil.decode.ImageDecoderDecoder
import coil.request.ImageRequest
import com.airbnb.lottie.LottieCompositionFactory
import com.airbnb.lottie.LottieDrawable
import com.airbnb.lottie.compose.LottieAnimation
import com.airbnb.lottie.compose.LottieCompositionSpec
import com.airbnb.lottie.compose.LottieConstants
import com.airbnb.lottie.compose.rememberLottieComposition
import com.relay.sms.data.stickers.ApngBlendOp
import com.relay.sms.data.stickers.ApngDisposeOp
import com.relay.sms.data.stickers.detectStickerFormat
import com.relay.sms.data.stickers.isApng
import com.relay.sms.data.stickers.parseApng
import com.relay.sms.data.stickers.parseTelegramSticker
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.File

/**
 * The one sticker rendering path, shared by the drawer, the pack
 * view and the thread bubble:
 *
 * - Animated WebP animates through Coil's [ImageDecoderDecoder]
 *   on API 28+ (the platform `ImageDecoder`); on API 26–27 it
 *   shows the static first frame (min SDK is 26).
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
 */
@Composable
fun StickerImage(
    model: Any?,
    contentDescription: String?,
    modifier: Modifier = Modifier,
    contentScale: ContentScale = ContentScale.Fit,
) {
    val context = LocalContext.current
    val imageLoader = rememberStickerImageLoader()
    val bytes by produceState<ByteArray?>(initialValue = null, model) {
        value = withContext(Dispatchers.IO) { readStickerBytes(context, model) }
    }
    val loaded = bytes
    when {
        loaded != null && isApng(loaded) -> ApngImage(loaded, contentDescription, modifier, contentScale)
        loaded != null && detectStickerFormat(loaded)?.extension == "tgs" ->
            TgsImage(loaded, modifier, contentScale)
        else -> AsyncImage(
            model = ImageRequest.Builder(context).data(model).build(),
            imageLoader = imageLoader,
            contentDescription = contentDescription,
            contentScale = contentScale,
            modifier = modifier,
        )
    }
}

/** Reads a sticker model's bytes for format sniffing; null when unreadable or oversized. */
private fun readStickerBytes(context: android.content.Context, model: Any?): ByteArray? =
    runCatching {
        when (model) {
            is ByteArray -> model
            is File -> model.takeIf { it.length() in 1..MAX_SNIFF_BYTES }?.readBytes()
            is Uri -> context.contentResolver.openInputStream(model)?.use { it.readBytes() }
                ?.takeIf { it.size <= MAX_SNIFF_BYTES }
            is String -> File(model).takeIf { it.length() in 1..MAX_SNIFF_BYTES }?.readBytes()
            else -> null
        }
    }.getOrNull()

/** APNG playback: composite every frame once, then loop with each frame's delay. */
@Composable
private fun ApngImage(
    bytes: ByteArray,
    contentDescription: String?,
    modifier: Modifier,
    contentScale: ContentScale,
) {
    val decoded by produceState<Pair<List<ApngDisplayFrame>, Int>>(
        initialValue = emptyList<ApngDisplayFrame>() to 0,
        bytes,
    ) {
        value = withContext(Dispatchers.Default) { decodeApng(bytes) }
    }
    val frames = decoded.first
    var index by remember(frames) { mutableIntStateOf(0) }
    LaunchedEffect(frames) {
        if (frames.size <= 1) return@LaunchedEffect
        var loopsLeft = decoded.second
        while (loopsLeft != 0) {
            for (i in frames.indices) {
                index = i
                delay(frames[i].delayMs)
            }
            if (loopsLeft > 0) loopsLeft--
        }
        index = frames.lastIndex
    }
    if (frames.isEmpty()) return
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
 * the caller then shows nothing rather than a broken tile; the
 * import validation already proved the file decodable in shape.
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

private const val MAX_SNIFF_BYTES = 2L * 1024L * 1024L
private const val MAX_APNG_FRAMES = 240
