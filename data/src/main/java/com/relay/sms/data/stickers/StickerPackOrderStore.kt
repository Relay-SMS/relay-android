/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.data.stickers

import kotlinx.coroutines.flow.MutableStateFlow
import java.io.File

/** The manual pack order file (`pack-order.txt`), same shape. */
internal class StickerPackOrderStore(private val packsDir: () -> File) {

    val manualOrder = MutableStateFlow<List<String>?>(null)

    private fun orderFile(): File = File(packsDir(), PACK_ORDER_FILE_NAME)

    fun read(): List<String> = runCatching {
        orderFile().readLines().map { it.trim() }.filter { it.isNotEmpty() }
    }.getOrDefault(emptyList())

    fun write(order: List<String>) {
        runCatching {
            orderFile().parentFile?.mkdirs()
            orderFile().writeText(order.joinToString("\n", postfix = "\n"))
        }
        manualOrder.value = order
    }
}

internal const val PACK_ORDER_FILE_NAME = "pack-order.txt"

/**
 * The hub's display order into the local manual order. A
 * pending local reorder wins until the snapshot carries
 * exactly that order (the hub confirmed it); local-only
 * packs (not yet uploaded, or conflicted) keep their
 * relative place in the merged order. An empty [order] is
 * an older hub that sends none: the local order stands.
 * Top-level so the repository class stays under the
 * function-count ceiling.
 */
internal fun applySnapshotOrder(
    order: List<String>,
    snapshotIds: Set<String>,
    localIds: Set<String>,
    packsDir: File,
    orderStore: StickerPackOrderStore,
) {
    val cleanOrder = order.distinct().filter { it in snapshotIds }
    if (cleanOrder.isEmpty()) return
    val pendingOrder = packsDir.readPendingOrder()
    if (pendingOrder != null) {
        if (pendingOrder == cleanOrder) {
            packsDir.clearPendingOrderFile()
        } else {
            return
        }
    }
    val localOnly = localIds - snapshotIds
    orderStore.write(mergeSnapshotOrder(orderStore.read(), cleanOrder, localOnly))
}

/**
 * Merges the hub's snapshot order with this device's
 * local-only packs: the snapshot order stands, and each
 * local-only pack keeps the place it held in the previous
 * local order (clamped to the merged list), so a pack that
 * has not uploaded yet does not jump to the end on the first
 * snapshot after linking. Pure, unit-tested.
 */
internal fun mergeSnapshotOrder(
    previousOrder: List<String>,
    snapshotOrder: List<String>,
    localOnlyIds: Set<String>,
): List<String> {
    val merged = snapshotOrder.distinct().toMutableList()
    for ((index, id) in previousOrder.withIndex()) {
        if (id in localOnlyIds && id !in merged) {
            merged.add(minOf(index, merged.size), id)
        }
    }
    for (id in localOnlyIds.sorted()) {
        if (id !in merged) merged += id
    }
    return merged
}
