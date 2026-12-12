/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.ui.components

import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInParent
import androidx.compose.ui.unit.dp
import androidx.compose.ui.zIndex

/**
 * Categories overhaul — multi-row continuous drag reorder, shared
 * by the category pills and the sticker-pack rows: items wrap
 * over as many rows as they need (a full-width row is a row of
 * one), and one drag gesture moves an item left/right inside a
 * row and up/down across rows with no row-boundary dead zone.
 * The dragged item follows the finger on BOTH axes — it never
 * sticks to the left edge or to its row while the list reorders
 * live underneath it; the final order persists on drag end via
 * [onReorder].
 *
 * The caller renders each item and applies the supplied handle
 * modifier to its drag handle (the menu icon); the rest of the
 * item keeps its own taps.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun <T> DragReorderFlow(
    items: List<T>,
    keyOf: (T) -> String,
    onReorder: (List<T>) -> Unit,
    modifier: Modifier = Modifier,
    horizontalSpacing: Int = 8,
    verticalSpacing: Int = 8,
    content: @Composable (item: T, dragging: Boolean, handle: Modifier) -> Unit,
) {
    var ordered by remember { mutableStateOf(items) }
    var draggingKey by remember { mutableStateOf<String?>(null) }
    var pointer by remember { mutableStateOf(Offset.Zero) }
    val bounds = remember { mutableStateMapOf<String, PillRect>() }
    LaunchedEffect(items) {
        if (draggingKey == null) ordered = items
    }
    FlowRow(
        modifier = modifier,
        horizontalArrangement = Arrangement.spacedBy(horizontalSpacing.dp),
        verticalArrangement = Arrangement.spacedBy(verticalSpacing.dp),
    ) {
        for (item in ordered) {
            val key = keyOf(item)
            key(key) {
                val dragging = draggingKey == key
                val slot = bounds[key]
                val translation = if (dragging && slot != null) {
                    Offset(pointer.x - slot.centerX, pointer.y - slot.centerY)
                } else {
                    Offset.Zero
                }
                Box(
                    modifier = Modifier
                        .zIndex(if (dragging) 1f else 0f)
                        .graphicsLayer {
                            translationX = translation.x
                            translationY = translation.y
                        }
                        .onGloballyPositioned { coordinates ->
                            val position = coordinates.positionInParent()
                            bounds[key] = PillRect(
                                key = key,
                                left = position.x,
                                top = position.y,
                                right = position.x + coordinates.size.width,
                                bottom = position.y + coordinates.size.height,
                            )
                        },
                ) {
                    content(
                        item,
                        dragging,
                        Modifier.pointerInput(key) {
                            detectDragGestures(
                                onDragStart = {
                                    draggingKey = key
                                    bounds[key]?.let {
                                        pointer = Offset(it.centerX, it.centerY)
                                    }
                                },
                                onDragEnd = {
                                    draggingKey = null
                                    onReorder(ordered)
                                },
                                onDragCancel = {
                                    draggingKey = null
                                    onReorder(ordered)
                                },
                            ) { change, dragAmount ->
                                change.consume()
                                pointer += dragAmount
                                val rects = ordered.mapNotNull { bounds[keyOf(it)] }
                                val index = dragInsertionIndex(
                                    rects,
                                    key,
                                    pointer.x,
                                    pointer.y,
                                )
                                val from = ordered.indexOfFirst { keyOf(it) == key }
                                if (from >= 0 && index != from) {
                                    ordered = ordered.toMutableList().apply {
                                        add(index.coerceIn(0, lastIndex), removeAt(from))
                                    }
                                }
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
