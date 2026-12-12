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
