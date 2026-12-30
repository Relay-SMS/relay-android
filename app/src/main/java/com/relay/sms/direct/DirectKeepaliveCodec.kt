/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.direct

import java.nio.ByteBuffer

/**
 * Lightweight keepalive ping/pong over the direct channel
 * (Kristin log, 2026-12-29). Established host-to-host
 * connections over Wi-Fi + VPN kept going ICE-disconnected
 * ~20-27s after connect, recovering for a few seconds,
 * then disconnecting again on a ~26s cycle until ICE
 * failed. ICE consent checks already probe the selected
 * pair, so a silent path means those probes (or their
 * replies) stopped crossing — a sleeping Wi-Fi radio, a
 * VPN/NAT UDP mapping expiring, or the peer process being
 * frozen in the background are the candidate causes, and
 * the log cannot separate them yet.
 *
 * A tiny data-channel ping is the cheapest experiment that
 * also helps in two of those three cases: outbound traffic
 * wakes this phone's radio and refreshes its UDP mapping,
 * and the peer's pong does the same on its side. It cannot
 * wake a frozen peer process — nothing can — so if drops
 * continue with pongs flowing until the disconnect, the
 * cause is elsewhere and the advanced log's ping/pong
 * counters will say so.
 *
 * Discipline: a ping is sent only when no real inbound
 * packet has arrived for
 * [DirectExtrasPolicy.KEEPALIVE_QUIET_MS], so active
 * typing/texting never pays for it. Ping/pong never reset
 * the idle teardown and never count as extras carried:
 * the connection still dies after five idle minutes, so
 * the radio-wake cost is bounded to the idle tail of a
 * connection real activity started. An older build drops
 * the unknown type in its packet gate and never pongs;
 * that is harmless — the sender just gets no pong and the
 * connection behaves exactly as today.
 */
object DirectKeepaliveCodec {

    const val TYPE_PING: Byte = 0x17
    const val TYPE_PONG: Byte = 0x18

    private const val VERSION: Byte = 0x01
    private val MAGIC: ByteArray = byteArrayOf(0x52, 0x4C, 0x59, 0x48)
    private const val HEADER_SIZE = 6
    private const val SEQ_SIZE = 8

    fun encodePing(seq: Long): ByteArray = encode(TYPE_PING, seq)

    fun encodePong(seq: Long): ByteArray = encode(TYPE_PONG, seq)

    /** Sequence of a ping packet, or null when not a ping. */
    fun decodePing(bytes: ByteArray): Long? = decode(bytes, TYPE_PING)

    /** Sequence of a pong packet, or null when not a pong. */
    fun decodePong(bytes: ByteArray): Long? = decode(bytes, TYPE_PONG)

    private fun encode(type: Byte, seq: Long): ByteArray {
        val out = ByteArray(HEADER_SIZE + SEQ_SIZE)
        MAGIC.copyInto(out, 0)
        out[4] = VERSION
        out[5] = type
        ByteBuffer.wrap(out, HEADER_SIZE, SEQ_SIZE).putLong(seq)
        return out
    }

    private fun decode(bytes: ByteArray, type: Byte): Long? {
        if (bytes.size != HEADER_SIZE + SEQ_SIZE) return null
        if (!bytes.copyOfRange(0, 4).contentEquals(MAGIC)) return null
        if (bytes[4] != VERSION || bytes[5] != type) return null
        return ByteBuffer.wrap(bytes, HEADER_SIZE, SEQ_SIZE).long
    }
}
