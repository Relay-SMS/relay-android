/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.ui.components

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInParent
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.dp
import androidx.compose.ui.zIndex

/**
 * Multi-row continuous drag reorder, shared by the category
 * rows and the sticker-pack rows (both full-width rows, one per
 * line). Reworked 2026-12-12 after Kristin's video showed the
 * old flow layout glitching: items overlapped and oscillated
 * because the list reordered live under the pointer and every
 * reorder moved the bounds the next insertion was computed
 * from.
 *
 * Now the order is HELD for the whole gesture. The dragged row
 * follows the finger vertically (with a shadow, above the
 * rest); the rows between its home slot and the insertion
 * point slide by exactly one row height to open a stable
 * placeholder gap; nothing else moves. The new order commits
 * once, on release, via [onReorder]. One gesture crosses as
 * many rows as the finger travels — it never drops early.
 *
 * The caller renders each item and applies the supplied handle
 * modifier to its drag handle (the menu icon); the rest of the
 * item keeps its own taps.
 */
@Composable
fun <T> DragReorderFlow(
    items: List<T>,
    keyOf: (T) -> String,
    onReorder: (List<T>) -> Unit,
    modifier: Modifier = Modifier,
    verticalSpacing: Int = 8,
    content: @Composable (item: T, dragging: Boolean, handle: Modifier) -> Unit,
) {
    var ordered by remember { mutableStateOf(items) }
    var draggingKey by remember { mutableStateOf<String?>(null) }
    var dragOffsetY by remember { mutableStateOf(0f) }
    var startCenterY by remember { mutableStateOf(0f) }
    var insertion by remember { mutableStateOf(-1) }
    val bounds = remember { mutableStateMapOf<String, PillRect>() }
    val spacingPx = with(LocalDensity.current) { verticalSpacing.dp.toPx() }
    LaunchedEffect(items) {
        if (draggingKey == null) ordered = items
    }
    val fromIndex = ordered.indexOfFirst { keyOf(it) == draggingKey }
    val draggedHeight = draggingKey?.let { bounds[it] }?.let { it.bottom - it.top } ?: 0f
    Column(
        modifier = modifier,
        verticalArrangement = Arrangement.spacedBy(verticalSpacing.dp),
    ) {
        for ((index, item) in ordered.withIndex()) {
            val key = keyOf(item)
            key(key) {
                val dragging = draggingKey == key
                val targetOffset = when {
                    dragging -> dragOffsetY
                    fromIndex < 0 || insertion < 0 -> 0f
                    fromIndex < insertion && index in (fromIndex + 1)..insertion ->
                        -(draggedHeight + spacingPx)
                    insertion < fromIndex && index in insertion until fromIndex ->
                        draggedHeight + spacingPx
                    else -> 0f
                }
                val animatedOffset by animateFloatAsState(
                    targetValue = if (dragging) 0f else targetOffset,
                    animationSpec = tween(durationMillis = 180),
                    label = "dragReorderSlide",
                )
                val offsetY = if (dragging) dragOffsetY else animatedOffset
                Box(
                    modifier = Modifier
                        .zIndex(if (dragging) 1f else 0f)
                        .graphicsLayer {
                            translationY = offsetY
                            shadowElevation = if (dragging) 12f else 0f
                            // Both row kinds are 24dp rounded; without
                            // the shape the layer casts a RECTANGULAR
                            // shadow, visible poking out behind the
                            // corners in light mode (Kristin 2026-12-13).
                            // clip stays false so the shadow can fall
                            // outside the row.
                            shape = RoundedCornerShape(24.dp)
                            clip = false
                        }
                        .onGloballyPositioned { coordinates ->
                            if (draggingKey == null) {
                                val position = coordinates.positionInParent()
                                bounds[key] = PillRect(
                                    key = key,
                                    left = position.x,
                                    top = position.y,
                                    right = position.x + coordinates.size.width,
                                    bottom = position.y + coordinates.size.height,
                                )
                            }
                        },
                ) {
                    content(
                        item,
                        dragging,
                        Modifier.pointerInput(key) {
                            detectDragGestures(
                                onDragStart = {
                                    draggingKey = key
                                    dragOffsetY = 0f
                                    val rect = bounds[key]
                                    startCenterY = rect?.centerY ?: 0f
                                    insertion = ordered.indexOfFirst { keyOf(it) == key }
                                },
                                onDragEnd = {
                                    val from = ordered.indexOfFirst { keyOf(it) == key }
                                    if (from >= 0 && insertion >= 0 && insertion != from) {
                                        ordered = ordered.toMutableList().apply {
                                            add(insertion.coerceIn(0, lastIndex), removeAt(from))
                                        }
                                        onReorder(ordered)
                                    }
                                    draggingKey = null
                                    dragOffsetY = 0f
                                    insertion = -1
                                },
                                onDragCancel = {
                                    draggingKey = null
                                    dragOffsetY = 0f
                                    insertion = -1
                                },
                            ) { change, dragAmount ->
                                change.consume()
                                dragOffsetY += dragAmount.y
                                val pointerY = startCenterY + dragOffsetY
                                val rects = ordered.mapNotNull { bounds[keyOf(it)] }
                                val others = rects.filter { it.key != key }
                                // Insertion = how many other rows'
                                // centres the pointer has passed.
                                insertion = others.count { pointerY > it.centerY }
                            }
                        },
                    )
                }
            }
        }
    }
}

/** One item's bounds in the flow's coordinates, for [dragInsertionIndex]. */
data class PillRect(
    val key: String,
    val left: Float,
    val top: Float,
    val right: Float,
    val bottom: Float,
) {
    val centerX: Float get() = (left + right) / 2f
    val centerY: Float get() = (top + bottom) / 2f
}

/**
 * The insertion index for a pointer at ([x], [y]) over wrapping
 * items — the desktop `dragInsertionIndex` twin: rows are the
 * items' vertical bands, the pointer picks the nearest row (so
 * dragging between rows, or past the last row, still lands
 * somewhere sane), then within the row the index is the first
 * item whose centre is right of the pointer. The dragged item's
 * own rect is skipped and the result indexes the list WITHOUT
 * it, matching a remove-then-insert reorder.
 */
internal fun dragInsertionIndex(
    rects: List<PillRect>,
    draggedKey: String,
    x: Float,
    y: Float,
): Int {
    val others = rects.filter { it.key != draggedKey }
    if (others.isEmpty()) return 0
    val rows = ArrayList<MutableList<PillRect>>()
    for (rect in others) {
        val row = rows.firstOrNull {
            rect.top < it.first().bottom && rect.bottom > it.first().top
        }
        if (row != null) row += rect else rows += mutableListOf(rect)
    }
    rows.sortBy { it.first().top }
    var bestRow = rows.first()
    var bestDistance = Float.MAX_VALUE
    for (row in rows) {
        val top = row.minOf { it.top }
        val bottom = row.maxOf { it.bottom }
        val distance = when {
            y < top -> top - y
            y > bottom -> y - bottom
            else -> 0f
        }
        if (distance < bestDistance) {
            bestDistance = distance
            bestRow = row
        }
    }
    val rowStart = others.indexOf(bestRow.first())
    for ((index, rect) in bestRow.withIndex()) {
        if (x < rect.centerX) return rowStart + index
    }
    return rowStart + bestRow.size
}
