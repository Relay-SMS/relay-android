/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.e2e

/**
 * The probe / bundle handshake packets (design §2.2), carried by data SMS
 * on port [E2E_DATA_SMS_PORT]. Data SMS is invisible and never stored in
 * the system inbox, so a probe to a phone without Relay is silently
 * dropped by the OS — the recipient sees nothing.
 *
 * Round 45 — the same packets can also travel as regular SMS
 * ([E2eHandshakeSms]): one `RLYH:` text each, for peers whose data
 * SMS never arrive. A bundle reply follows the probe's arrival
 * channel ([HandshakeChannel]) — symmetric, no extra signalling.
 *
 * Both packets share a header — magic `RLYH` (4 bytes) + version `0x01`
 * (1 byte) + type (1 byte) — and both fit in one 140-byte data-SMS
 * segment:
 *
 *     Probe:  "RLYH" 0x01 0x01 <curve32> <ed32>                    = 70 bytes
 *     Bundle: "RLYH" 0x01 0x02 <curve32> <ed32> <one-time-key32>   = 102 bytes
 *
 * Round 47 — the manual flag: bit 7 (`0x80`) of the type byte marks a
 * probe the user sent by tapping Retry in the Details panel (or the
 * desktop retry command). A manual probe's type byte is `0x81`; an
 * automatic probe's stays `0x01`. The flag lives inside the packet,
 * so both transports carry it unchanged — the data-SMS bytes and the
 * `RLYH:` base64 text are the same 70 bytes, and the text form stays
 * 101 chars. The receiver ([E2eHandshakeHandler]) bypasses its
 * one-bundle-per-sender-per-day rate limit for a manual probe: the
 * sender-side budget bypass alone did not help, because the
 * receiver's limit still blocked the bundle reply and the retry
 * failed unless both phones reset timing first. Automatic probes
 * are NEVER marked manual — the limit still guards against probe
 * spam. A manual bundle send still consumes the limit (the reply
 * timestamp is recorded), so the NEXT automatic probe is gated.
 *
 * Version note: a build from before round 47 drops a manual probe —
 * `0x81` is not a type it knows — so a manual retry against a peer
 * on an old build gets no reply until they update. Automatic probes
 * are byte-identical to before, so the automatic handshake with old
 * builds is unaffected. There is no spare byte for a signal an old
 * build would ignore: every header byte is validated (magic,
 * version, type, exact length) and the key bytes are real keys.
 *
 * Round 48 — the capability declaration (type `0x03`): "I can send
 * and receive encrypted media" (flags bit 0). It is a NEW packet
 * type, not a flag inside the probe/bundle — those packets have no
 * spare byte (see above), so the signal could not ride inside
 * them. It is sent AFTER the session is established (see
 * [E2eMediaCapabilityManager]), on the same channel the handshake
 * used ([HandshakeChannel]).
 *
 * Round 49 — flags bit 1 declares encrypted groups ("I can send
 * and receive encrypted group messages", design §13). The packet
 * was designed for this: the flags byte's remaining bits were
 * reserved so a future capability could ride the same packet
 * without a new type. One declaration carries both bits, so a
 * single send announces both capabilities — and a build from
 * before round 49 reads only bit 0, ignoring bit 1 exactly as its
 * decoder was written to (reserved bits ignored).
 *
 * Round 54 — flags bit 2 declares encrypted group media ("I can
 * send and receive encrypted media in groups", design §13.7):
 * the group bit alone no longer implies it. A round-49 build
 * reads bits 0–1 and ignores bit 2, so it still declares (and is
 * read as) group-capable while never claiming group media — the
 * gate is what keeps a group-media key from reaching it.
 *
 * Chunk recovery — flags bit 3 declares missing-chunk requests
 * ("I can send and receive CHUNK_REQUEST payloads", see
 * [E2eChunkRequestMessage]): a stalled chunked transfer's
 * receiver may ask the sender to re-send the parts that never
 * landed. An older build reads bits 0–2 and ignores bit 3
 * exactly as its decoder was written to (reserved bits
 * ignored), so it never claims chunk recovery — and the new
 * payload is only ever sent to a peer that declared bit 3, so
 * no old build ever receives a payload type it would turn into
 * a placeholder.
 *
 * Edit/delete — flags bit 4 declares edit/delete-for-everyone
 * ("I can send and receive identified texts and edit/delete
 * mutations"): an older build reads bits 0–3 and ignores bit 4,
 * so it never claims edit/delete — and identified envelopes and
 * mutation payloads are only ever sent to a peer that declared
 * bit 4 (a group only when EVERY member did), so an old build
 * keeps receiving the legacy text payload and never an unknown
 * type.
 *
 * WebRTC extras — flags and flags2 are both full, so the
 * capability rides a third payload byte, flags3 (the byte after
 * flags2), bit 0: "I can carry presence / typing / read extras
 * over a WebRTC data channel". An older build reads flags and
 * flags2 and ignores the rest of the probe-sized padding, so it
 * never claims WebRTC extras — and no WebRTC extras signalling
 * is ever sent to a peer that did not declare flags3 bit 0.
 * Flags3 bit 1 declares direct text: "I can receive a 1:1
 * encrypted text over the direct channel and ack it after
 * the durable insert". Same rule — an older build ignores
 * the bit, never claims it, and its texts keep the SMS path.
 * Flags3 bit 2 declares direct media: "I can receive 1:1
 * encrypted media parts (with their key payloads) over the
 * direct channel and ack after the durable insert". Same
 * rule — an older build never claims it, and its media
 * keeps the key-SMS + MMS path. Bits 3-7 of flags3 are
 * reserved for future capabilities.
 *
 * The declaration is deliberately PROBE-SIZED (70 bytes, flags in
 * the first payload byte, the rest zeroes) — not the 6-byte header
 * alone. An old build drops an unknown packet type silently on the
 * data-SMS path ([decode] returns null), but on the `RLYH:` text
 * path the old gate ([E2eHandshakeSmsGate]) only swallows texts
 * whose decoded length is 70 or 102 bytes
 * ([E2eHandshakeSms.isHandshakeSms]) — anything else falls through
 * to the plain-text insert path and would surface as a visible
 * `RLYH:…` gibberish bubble on the old build. At 70 bytes the
 * declaration passes the old gate's length check, the old
 * [decode] returns null for the unknown type, and the text is
 * swallowed (system inbox only, never a bubble) — silent on both
 * channels, on every old build. The size costs nothing: one data
 * segment either way, and the `RLYH:` text stays one 101-char
 * segment, like a probe.
 *
 * No signature on the reply: this is TOFU — a man-in-the-middle who swaps
 * the whole bundle defeats any signature on it anyway. Detection is the
 * safety-number verification ([E2eSafetyNumber]). The Olm pre-key message
 * itself is authenticated, so a forged bundle yields a session that fails
 * to decrypt and is dropped.
 *
 * Pure Kotlin, no Android APIs — fully unit-testable on the JVM.
 */
object E2eHandshake {

    /** Data-SMS port for the handshake (adjacent to the sync port 47831). */
    const val E2E_DATA_SMS_PORT: Int = 47832

    /** Total size of a probe packet, in bytes. */
    const val PROBE_SIZE: Int = 70

    /** Total size of a bundle-reply packet, in bytes. */
    const val BUNDLE_SIZE: Int = 102

    /**
     * Total size of a capability declaration packet, in bytes
     * (round 48). Deliberately probe-sized: see the class KDoc for
     * why a shorter packet would surface as visible gibberish on
     * old builds on the `RLYH:` text path.
     */
    const val CAPABILITY_SIZE: Int = PROBE_SIZE

    /**
     * Total size of a typing-indicator packet, in bytes (round
     * 62): the 6-byte header + 1 state byte. Deliberately NOT
     * probe-sized: typing never travels as `RLYH:` text (a
     * transient signal is not worth a real SMS segment, and a
     * 7-byte text packet would fall through an old build's
     * handshake gate — which only swallows 70- and 102-byte
     * texts — and surface as a visible gibberish bubble), so
     * the probe-sized padding the capability packet needs does
     * not apply here. Data SMS only.
     */
    const val TYPING_SIZE: Int = 7

    /**
     * Total size of a group typing-indicator packet, in bytes
     * (round 65): the 6-byte header + the 16-byte group id + 1
     * state byte. Data SMS only, on the handshake port — like the
     * 1:1 typing packet, it never travels as `RLYH:` text.
     */
    const val GROUP_TYPING_SIZE: Int = 23

    /** The group id carried in a group typing packet, in bytes. */
    const val GROUP_ID_BYTES: Int = 16

    private const val HEADER_SIZE: Int = 6
    private const val VERSION: Byte = 0x01
    private const val TYPE_PROBE: Byte = 0x01
    private const val TYPE_BUNDLE: Byte = 0x02
    private const val TYPE_CAPABILITY: Byte = 0x03

    /**
     * Round 62 — typing indicator (see [HandshakePacket.Typing]).
     * A new type, not a capability bit: typing is a transient
     * presence signal, not a capability, and it needs its own
     * state byte.
     */
    private const val TYPE_TYPING: Byte = 0x04

    /**
     * Round 65 — group typing indicator (see
     * [HandshakePacket.GroupTyping]). A new type: the 1:1 typing
     * frame carries no group id, so a group thread needs its own
     * frame — the same 6-byte header, the 16-byte group id, and
     * the state byte. The sender is the data-SMS origin address,
     * as for the 1:1 frame.
     */
    private const val TYPE_GROUP_TYPING: Byte = 0x05

    /**
     * Flags byte offset inside a capability packet: the first
     * payload byte, right after the 6-byte header. Bit 0
     * ([MEDIA_FLAG]) says the sender handles encrypted media;
     * bit 1 ([GROUP_FLAG], round 49) says the sender handles
     * encrypted groups; bit 2 ([GROUP_MEDIA_FLAG], round 54)
     * says the sender handles encrypted media in groups; bit 3
     * ([CHUNK_RECOVERY_FLAG]) says the sender handles
     * missing-chunk requests; bit 4 ([EDIT_DELETE_FLAG]) says
     * the sender handles identified texts and edit/delete
     * mutations; bit 5 ([MEDIA_DELETE_FLAG]) says the sender
     * stores media message UUIDs for delete-for-everyone;
     * bit 6 ([AVATAR_MMS_FLAG]) says the sender intercepts
     * avatar-MMS parts invisibly; bit 7 ([GROUP_LEAVE_FLAG])
     * says the sender handles group Leave. Flags2, the byte
     * after flags, is likewise full (bits 0-7, ending with
     * disappearing-messages sync at bit 7), so flags3 — the
     * byte after flags2, at this offset + 2 — carries the next
     * capabilities: bit 0 ([WEBRTC_EXTRAS_FLAG]) says the
     * sender can carry extras over WebRTC, bit 1
     * ([DIRECT_TEXT_FLAG]) says the sender can receive a 1:1
     * text over that channel, bit 2 ([DIRECT_MEDIA_FLAG])
     * says it can receive 1:1 encrypted media over that
     * channel, bit 3 ([DIRECT_MEDIA_STREAM_V2_FLAG]) says
     * it can receive that media as a whole-file stream
     * instead of MMS-sized chunks, and bits 4-7 are reserved
     * (zero today) so a future capability can ride the same
     * packet without a new type.
     */
    private const val CAPABILITY_FLAGS_OFFSET: Int = HEADER_SIZE

    /** Flags bit 0: the sender can send and receive encrypted media. */
    private const val MEDIA_FLAG: Int = 0x01

    /** Flags bit 1 (round 49): the sender can send and receive encrypted groups. */
    private const val GROUP_FLAG: Int = 0x02

    /** Flags bit 2 (round 54): the sender can send and receive encrypted media in groups. */
    private const val GROUP_MEDIA_FLAG: Int = 0x04

    /** Flags bit 3: the sender can send and receive missing-chunk requests. */
    private const val CHUNK_RECOVERY_FLAG: Int = 0x08

    /** Flags bit 4: the sender can send and receive edit/delete mutations. */
    private const val EDIT_DELETE_FLAG: Int = 0x10

    /** Flags bit 5: the sender stores media message UUIDs for delete-for-everyone. */
    private const val MEDIA_DELETE_FLAG: Int = 0x20

    /** Flags bit 6: the sender intercepts avatar-MMS parts invisibly. */
    private const val AVATAR_MMS_FLAG: Int = 0x40
    private const val GROUP_LEAVE_FLAG: Int = 0x80

    /** Flags2 (byte after flags) bit 0: group rejoin after Leave. */
    private const val GROUP_REJOIN_FLAG: Int = 0x01

    /** Flags2 bit 1: one transfer-key envelope per chunked transfer. */
    private const val TRANSFER_KEY_FLAG: Int = 0x02

    /** Flags2 bit 2: compact (v3) single-file media key messages. */
    private const val COMPACT_MEDIA_KEY_FLAG: Int = 0x04

    /**
     * Flags2 bit 3: compact binary packets (2026-12-18) — binary
     * media keys (v4/v5 + transfer envelope), identified/edit/delete,
     * sender-key distribution, leave/rejoin, chunk request/cancel
     * and reply envelopes. One bit for the whole era: it had not
     * shipped when the later forms joined it, so a peer declaring
     * it decodes every compact form; a peer without it only ever
     * receives the legacy JSON forms.
     */
    private const val COMPACT_BINARY_FLAG: Int = 0x08

    /** Flags2 bit 4: sender asks receiver to announce back even if fully announced. */
    private const val ANNOUNCE_BACK_REQUEST_FLAG: Int = 0x10

    /** Flags2 bit 5: slim v7 transfer envelope (decode only; 53B, still 2 segments). */
    private const val SLIM_TRANSFER_V7_FLAG: Int = 0x20

    /** Flags2 bit 6: slim v8 one-segment transfer envelope (37B, 16-byte master). */
    private const val SLIM_TRANSFER_FLAG: Int = 0x40

    /** Flags2 bit 7: disappearing-messages setting sync (payload 0x14/0x15, tag 0xC9). */
    private const val DISAPPEARING_FLAG: Int = 0x80

    /** Flags3 (byte after flags2) bit 0: WebRTC extras transport. */
    private const val WEBRTC_EXTRAS_FLAG: Int = 0x01

    /** Flags3 bit 1: 1:1 encrypted text over the direct channel. */
    private const val DIRECT_TEXT_FLAG: Int = 0x02

    /** Flags3 bit 2: 1:1 encrypted media over the direct channel. */
    private const val DIRECT_MEDIA_FLAG: Int = 0x04

    /** Flags3 bit 3: 1:1 encrypted media as a whole-file direct stream. */
    private const val DIRECT_MEDIA_STREAM_V2_FLAG: Int = 0x08

    /**
     * Bit 7 of the type byte: set on a probe the user sent by tapping
     * Retry (round 47). A non-const val — `0x80` does not fit a Byte
     * literal, so the const form cannot spell it.
     */
    private val MANUAL_FLAG: Byte = 0x80.toByte()

    /** The type byte with the flag bit masked out — the packet type itself. */
    private const val TYPE_MASK: Byte = 0x7F

    private val MAGIC: ByteArray = byteArrayOf(0x52, 0x4C, 0x59, 0x48) // "RLYH"

    /**
     * A decoded handshake packet. The key-carrying classes are plain
     * classes (not data classes): data-class equality on [ByteArray]
     * is referential, which would silently break key comparisons.
     * [Capability] carries no keys, so a data class is safe there.
     */
    sealed interface HandshakePacket {

        /**
         * A probe: "I run Relay, here are my identity keys".
         * [manual] is true when the user sent this probe by tapping
         * Retry (round 47) — the receiver bypasses its bundle
         * rate limit for it. Automatic probes are never manual.
         */
        class Probe(
            /** Our / their Curve25519 identity key (32 bytes). */
            val curveKey: ByteArray,
            /** Our / their Ed25519 identity key (32 bytes). */
            val edKey: ByteArray,
            val manual: Boolean = false,
        ) : HandshakePacket {

            init {
                require(curveKey.size == E2E_KEY_LENGTH) { "curve key must be 32 bytes" }
                require(edKey.size == E2E_KEY_LENGTH) { "ed key must be 32 bytes" }
            }

            override fun equals(other: Any?): Boolean {
                if (this === other) return true
                if (other !is Probe) return false
                return curveKey.contentEquals(other.curveKey) &&
                    edKey.contentEquals(other.edKey) &&
                    manual == other.manual
            }

            override fun hashCode(): Int {
                var result = curveKey.contentHashCode()
                result = 31 * result + edKey.contentHashCode()
                result = 31 * result + manual.hashCode()
                return result
            }

            override fun toString(): String =
                "Probe(<32-byte curve key>, <32-byte ed key>, manual=$manual)"
        }

        /** A bundle reply: identity keys + one one-time public key. */
        class Bundle(
            /** Our / their Curve25519 identity key (32 bytes). */
            val curveKey: ByteArray,
            /** Our / their Ed25519 identity key (32 bytes). */
            val edKey: ByteArray,
            val oneTimeKey: ByteArray,
        ) : HandshakePacket {

            init {
                require(curveKey.size == E2E_KEY_LENGTH) { "curve key must be 32 bytes" }
                require(edKey.size == E2E_KEY_LENGTH) { "ed key must be 32 bytes" }
                require(oneTimeKey.size == E2E_KEY_LENGTH) { "one-time key must be 32 bytes" }
            }

            override fun equals(other: Any?): Boolean {
                if (this === other) return true
                if (other !is Bundle) return false
                return curveKey.contentEquals(other.curveKey) &&
                    edKey.contentEquals(other.edKey) &&
                    oneTimeKey.contentEquals(other.oneTimeKey)
            }

            override fun hashCode(): Int {
                var result = curveKey.contentHashCode()
                result = 31 * result + edKey.contentHashCode()
                result = 31 * result + oneTimeKey.contentHashCode()
                return result
            }

            override fun toString(): String =
                "Bundle(<32-byte curve key>, <32-byte ed key>, <32-byte one-time key>)"
        }

        /**
         * A capability declaration (round 48, extended round 49,
         * round 54, chunk recovery): "I can send and receive
         * encrypted media" (flags bit 0), "I can send and
         * receive encrypted groups" (flags bit 1, round 49), "I
         * can send and receive encrypted media in groups" (flags
         * bit 2, round 54), and "I can send and receive
         * missing-chunk requests" (flags bit 3), and "I can send
         * and receive edit/delete mutations" (flags bit 4). Sent
         * after the
         * session is established, on the
         * handshake channel — the receiver records the sender's
         * capabilities and needs no reply beyond its own
         * declaration (see [E2eMediaCapabilityManager]). Carries
         * no keys: the sender's address identifies the peer, and
         * the session already exists. A data class is safe here —
         * the fields are Booleans, no [ByteArray] equality trap.
         */
        data class Capability(
            /** True when the sender handles encrypted media (flags bit 0). */
            val mediaCapable: Boolean,
            /**
             * True when the sender handles encrypted groups
             * (flags bit 1, round 49). Defaults to false so a
             * declaration built before round 49 still decodes.
             */
            val groupCapable: Boolean = false,
            /**
             * True when the sender handles encrypted media in
             * groups (flags bit 2, round 54). Defaults to false
             * so a declaration built before round 54 still
             * decodes — a round-49 build never claims it, so a
             * group with one stays plain for media.
             */
            val groupMediaCapable: Boolean = false,
            /**
             * True when the sender handles missing-chunk
             * requests (flags bit 3). Defaults to false so a
             * declaration built before chunk recovery still
             * decodes — an older build never claims it, so no
             * CHUNK_REQUEST payload is ever sent to it.
             */
            val chunkRecoveryCapable: Boolean = false,
            /**
             * True when the sender handles identified texts and
             * edit/delete mutations (flags bit 4). Defaults to
             * false so a declaration built before edit/delete
             * still decodes — an older build never claims it, so
             * it only ever receives legacy text payloads.
             */
            val editDeleteCapable: Boolean = false,
            /**
             * True when the sender stores the stable UUID in
             * media key messages (flags bit 5), so its media
             * can be deleted for everyone. Defaults false: an
             * older build never claims it and receives media
             * with no UUID.
             */
            val mediaDeleteCapable: Boolean = false,
            /**
             * True when the sender intercepts avatar-MMS parts
             * (flags bit 6) before any bubble/notification, so
             * a whole thumbnail may ride one MMS. Defaults
             * false: an older build never claims it and only
             * ever receives avatar chunks by SMS.
             */
            val avatarMmsCapable: Boolean = false,
            /** Group Leave (flags bit 7). */
            val groupLeaveCapable: Boolean = false,
            /** Group rejoin (flags2 bit 0). */
            val groupRejoinCapable: Boolean = false,
            /** Transfer-key envelope (flags2 bit 1). */
            val transferKeyCapable: Boolean = false,
            /** Compact v3 media key (flags2 bit 2). */
            val compactMediaKeyCapable: Boolean = false,
            /** Compact binary packets incl. binary media key (flags2 bit 3). */
            val compactBinaryCapable: Boolean = false,
            /** Sender requests an announce-back (flags2 bit 4). */
            val announceBackRequested: Boolean = false,
            /** Slim v8 transfer envelope (flags2 bit 6). Bit 5 (v7) alone does not set this. */
            val slimTransferCapable: Boolean = false,
            /** Disappearing-messages setting sync (flags2 bit 7). */
            val disappearingCapable: Boolean = false,
            /**
             * WebRTC extras transport (flags3 bit 0). Defaults
             * to false so a declaration built before flags3
             * existed still decodes — an older build leaves
             * that padding byte zero and never claims it, so
             * no WebRTC extras signalling is sent to it.
             */
            val webrtcExtrasCapable: Boolean = false,
            /**
             * Direct text (flags3 bit 1). Defaults to false so
             * a declaration built before direct text existed
             * still decodes — an older build never claims it,
             * so its texts keep the encrypted SMS path.
             */
            val directTextCapable: Boolean = false,
            /**
             * Direct media (flags3 bit 2). Defaults to false
             * so a declaration built before direct media
             * existed still decodes — an older build never
             * claims it, so its media keeps key SMS + MMS.
             */
            val directMediaCapable: Boolean = false,
            /**
             * Direct media stream v2 (flags3 bit 3). Defaults
             * to false so a declaration built before whole-file
             * direct streaming existed still decodes — an older
             * build never claims it, so its direct media keeps
             * the chunked transfer.
             */
            val directMediaStreamV2Capable: Boolean = false,
        ) : HandshakePacket

        /**
         * Round 62 — a typing indicator: "the sender is typing
         * right now" ([typing] true) or "the sender stopped"
         * (false). A presence signal, not message content: it
         * travels in the CLEAR on the handshake channel, like a
         * capability declaration — encrypting each keystroke
         * heartbeat through Olm would cost a session operation
         * per event and would fail entirely before a session
         * exists, while the exposed bit ("typing now") is the
         * same metadata the carrier sees from traffic timing
         * anyway. The sender's address identifies the peer; the
         * receiver resolves the 1:1 conversation from it and
         * expires the indicator without a heartbeat (see
         * [com.relay.sms.e2e.TypingIndicatorManager]). 1:1 only:
         * the frame carries no group id, so the sender never
         * sends it from a group thread — groups use
         * [HandshakePacket.GroupTyping] instead (round 65). A data
         * class is safe here — the field is a Boolean, no
         * [ByteArray] equality trap.
         */
        data class Typing(
            /** True while the sender is typing, false when they stopped. */
            val typing: Boolean,
        ) : HandshakePacket

        /**
         * Round 65 — a group typing indicator: "the sender is
         * typing right now in this group" ([typing] true) or "the
         * sender stopped" (false). The group form of [Typing]: the
         * 1:1 frame carries no group id, so a group thread needs
         * its own frame — the group id ([groupIdHex], the 16-byte
         * id from [E2eGroupWireFormat.deriveGroupIdHex], hex)
         * says WHICH group, and the data-SMS origin address says
         * WHO is typing (the receiver resolves the sender's name
         * from that address). Same rules as the 1:1 frame: a
         * presence signal in the CLEAR on the handshake channel,
         * data SMS only, gated on the group being encrypted (the
         * sender checks) and on the toggle (both sides). A data
         * class is safe here — the fields are a String and a
         * Boolean, no [ByteArray] equality trap.
         */
        data class GroupTyping(
            /** The group id, 32 lowercase hex chars (16 bytes). */
            val groupIdHex: String,
            /** True while the sender is typing, false when they stopped. */
            val typing: Boolean,
        ) : HandshakePacket
    }

    /**
     * Encode a probe packet (70 bytes). [manual] sets the flag bit
     * (round 47): the type byte becomes `0x81` instead of `0x01`,
     * telling the receiver to bypass its bundle rate limit for
     * this probe. Only a user-initiated retry sets it — automatic
     * probes always encode with the default `false`.
     */
    fun encodeProbe(curveKey: ByteArray, edKey: ByteArray, manual: Boolean = false): ByteArray {
        require(curveKey.size == E2E_KEY_LENGTH) { "curve key must be 32 bytes" }
        require(edKey.size == E2E_KEY_LENGTH) { "ed key must be 32 bytes" }
        val type = if (manual) (TYPE_PROBE.toInt() or MANUAL_FLAG.toInt()).toByte() else TYPE_PROBE
        return encode(type, curveKey, edKey, null)
    }

    /** Encode a bundle-reply packet (102 bytes). */
    fun encodeBundle(curveKey: ByteArray, edKey: ByteArray, oneTimeKey: ByteArray): ByteArray {
        require(curveKey.size == E2E_KEY_LENGTH) { "curve key must be 32 bytes" }
        require(edKey.size == E2E_KEY_LENGTH) { "ed key must be 32 bytes" }
        require(oneTimeKey.size == E2E_KEY_LENGTH) { "one-time key must be 32 bytes" }
        return encode(TYPE_BUNDLE, curveKey, edKey, oneTimeKey)
    }

    /**
     * Encode a capability declaration packet (round 48, 70 bytes
     * — probe-sized, see the class KDoc): the header, the flags
     * byte with bits 0 (media), 1 (groups, round 49), 2 (group
     * media, round 54), 3 (chunk recovery), 4 (edit/delete)
     * 5 (media delete) and 6 (avatar MMS) set, the full flags2
     * byte, flags3 bits 0 (WebRTC extras), 1 (direct text),
     * 2 (direct media) and 3 (direct media stream v2), and
     * zeroes.
     * Sent after the
     * session is established, never before — a declaration from
     * a peer with no session is meaningless, and the receiver
     * only trusts it alongside an ENCRYPTED state.
     */
    fun encodeCapabilityDeclaration(announceBackRequested: Boolean = false): ByteArray {
        return ByteArray(CAPABILITY_SIZE).apply {
            MAGIC.copyInto(this, 0)
            this[4] = VERSION
            this[5] = TYPE_CAPABILITY
            this[CAPABILITY_FLAGS_OFFSET] =
                (
                    MEDIA_FLAG or GROUP_FLAG or GROUP_MEDIA_FLAG or
                        CHUNK_RECOVERY_FLAG or EDIT_DELETE_FLAG or MEDIA_DELETE_FLAG or
                        AVATAR_MMS_FLAG or GROUP_LEAVE_FLAG
                    )
                    .toByte()
            this[CAPABILITY_FLAGS_OFFSET + 1] =
                (
                    GROUP_REJOIN_FLAG or TRANSFER_KEY_FLAG or
                        COMPACT_MEDIA_KEY_FLAG or COMPACT_BINARY_FLAG or
                        SLIM_TRANSFER_V7_FLAG or SLIM_TRANSFER_FLAG or DISAPPEARING_FLAG or
                        (if (announceBackRequested) ANNOUNCE_BACK_REQUEST_FLAG else 0)
                    )
                    .toByte()
            this[CAPABILITY_FLAGS_OFFSET + 2] =
                (
                    WEBRTC_EXTRAS_FLAG or DIRECT_TEXT_FLAG or DIRECT_MEDIA_FLAG or
                        DIRECT_MEDIA_STREAM_V2_FLAG
                    )
                    .toByte()
        }
    }

    /**
     * Encode a typing-indicator packet (round 62, 7 bytes): the
     * header plus one state byte — `0x01` while the sender is
     * typing, `0x00` when they stopped. Data SMS only, on the
     * handshake port.
     */
    fun encodeTyping(typing: Boolean): ByteArray {
        return ByteArray(TYPING_SIZE).apply {
            MAGIC.copyInto(this, 0)
            this[4] = VERSION
            this[5] = TYPE_TYPING
            this[HEADER_SIZE] = if (typing) 0x01 else 0x00
        }
    }

    /**
     * Encode a group typing-indicator packet (round 65, 23
     * bytes): the header, the 16-byte group id, and one state
     * byte — `0x01` while the sender is typing, `0x00` when they
     * stopped. Data SMS only, on the handshake port. The group id
     * must be well-formed ([E2eGroupWireFormat.isValidGroupIdHex]);
     * anything else is a caller bug, not a packet worth sending.
     */
    fun encodeGroupTyping(groupIdHex: String, typing: Boolean): ByteArray {
        require(E2eGroupWireFormat.isValidGroupIdHex(groupIdHex)) {
            "group id must be 32 lowercase hex chars"
        }
        val groupId = groupIdHex.hexToBytes() ?: error("group id must be 32 lowercase hex chars")
        return ByteArray(GROUP_TYPING_SIZE).apply {
            MAGIC.copyInto(this, 0)
            this[4] = VERSION
            this[5] = TYPE_GROUP_TYPING
            groupId.copyInto(this, HEADER_SIZE)
            this[HEADER_SIZE + GROUP_ID_BYTES] = if (typing) 0x01 else 0x00
        }
    }

    /**
     * Why a packet failed to decode — the diagnostic half of
     * [decodeWithReason]. Never carries payload bytes: only the
     * failure kind, so the handler can record it visibly in the
     * error log without leaking key material.
     */
    enum class DecodeFailureReason {
        /** Fewer than [HEADER_SIZE] bytes — not even a header. */
        TOO_SHORT,

        /** First four bytes are not `RLYH`. */
        BAD_MAGIC,

        /** Version byte is not `0x01`. */
        BAD_VERSION,

        /** Type byte (flag bit masked out) is not probe / bundle / capability / typing / group typing. */
        UNKNOWN_TYPE,

        /** A known type whose total length is not its packet size. */
        WRONG_LENGTH,
    }

    /**
     * A decode outcome: either a packet, or the reason it is not
     * one. [decode] delegates to this so existing callers are
     * unaffected; the handler uses this form so a dropped packet
     * can be logged with its reason instead of silently vanishing.
     */
    sealed interface DecodeResult {
        /** The bytes decoded to a packet. */
        data class Packet(val packet: HandshakePacket) : DecodeResult

        /** The bytes are not one of our packets, and why. */
        data class Failure(val reason: DecodeFailureReason) : DecodeResult
    }

    /**
     * Decode a received packet, carrying the failure reason.
     * Returns [DecodeResult.Packet] for a probe, bundle,
     * capability declaration, typing indicator, or group typing
     * indicator, and [DecodeResult.Failure] for anything else
     * (bad magic, version, type, or length) — the receiver drops
     * those, and records the reason. Never throws on input.
     */
    fun decodeWithReason(bytes: ByteArray): DecodeResult {
        val headerFailure = when {
            bytes.size < HEADER_SIZE -> DecodeFailureReason.TOO_SHORT
            !bytes.copyOfRange(0, 4).contentEquals(MAGIC) -> DecodeFailureReason.BAD_MAGIC
            bytes[4] != VERSION -> DecodeFailureReason.BAD_VERSION
            else -> null
        }
        if (headerFailure != null) return DecodeResult.Failure(headerFailure)
        // Round 47 — bit 7 of the type byte is the manual flag.
        // Mask it out for the type dispatch; the flag rides on the
        // decoded Probe below. The flag is meaningless on a bundle,
        // so a bundle with the bit set still decodes as a bundle
        // (lenient — a future bundle flag must not break decoding).
        val typeByte = bytes[5]
        val maskedType = (typeByte.toInt() and TYPE_MASK.toInt()).toByte()
        val packet = when (maskedType) {
            TYPE_PROBE -> decodeProbe(bytes, isManual(typeByte))
            TYPE_BUNDLE -> decodeBundle(bytes)
            TYPE_CAPABILITY -> decodeCapability(bytes)
            TYPE_TYPING -> decodeTyping(bytes)
            TYPE_GROUP_TYPING -> decodeGroupTyping(bytes)
            else -> null
        }
        return when {
            packet != null -> DecodeResult.Packet(packet)
            maskedType != TYPE_PROBE &&
                maskedType != TYPE_BUNDLE &&
                maskedType != TYPE_CAPABILITY &&
                maskedType != TYPE_TYPING &&
                maskedType != TYPE_GROUP_TYPING ->
                DecodeResult.Failure(DecodeFailureReason.UNKNOWN_TYPE)
            // A known type whose decoder returned null: the total
            // length is not that packet's size.
            else -> DecodeResult.Failure(DecodeFailureReason.WRONG_LENGTH)
        }
    }

    /**
     * Decode a received packet. Returns null for anything that is not one
     * of our packets (bad magic, version, type, or length) — the receiver
     * drops those silently, since a random data SMS to this port is not
     * our business. Never throws on input. Delegates to
     * [decodeWithReason]; callers that need the failure reason use
     * that form directly.
     */
    fun decode(bytes: ByteArray): HandshakePacket? {
        return when (val result = decodeWithReason(bytes)) {
            is DecodeResult.Packet -> result.packet
            is DecodeResult.Failure -> null
        }
    }

    /** True when the type byte carries the manual flag (bit 7 set). */
    private fun isManual(typeByte: Byte): Boolean =
        (typeByte.toInt() and MANUAL_FLAG.toInt()) != 0

    private fun encode(type: Byte, curveKey: ByteArray, edKey: ByteArray, oneTimeKey: ByteArray?): ByteArray {
        val size = if (oneTimeKey == null) PROBE_SIZE else BUNDLE_SIZE
        return ByteArray(size).apply {
            MAGIC.copyInto(this, 0)
            this[4] = VERSION
            this[5] = type
            curveKey.copyInto(this, HEADER_SIZE)
            edKey.copyInto(this, HEADER_SIZE + E2E_KEY_LENGTH)
            oneTimeKey?.copyInto(this, HEADER_SIZE + 2 * E2E_KEY_LENGTH)
        }
    }

    private fun decodeProbe(bytes: ByteArray, manual: Boolean): HandshakePacket.Probe? =
        if (bytes.size != PROBE_SIZE) {
            null
        } else {
            HandshakePacket.Probe(
                curveKey = bytes.copyOfRange(HEADER_SIZE, HEADER_SIZE + E2E_KEY_LENGTH),
                edKey = bytes.copyOfRange(HEADER_SIZE + E2E_KEY_LENGTH, PROBE_SIZE),
                manual = manual,
            )
        }

    private fun decodeBundle(bytes: ByteArray): HandshakePacket.Bundle? =
        if (bytes.size != BUNDLE_SIZE) {
            null
        } else {
            HandshakePacket.Bundle(
                curveKey = bytes.copyOfRange(HEADER_SIZE, HEADER_SIZE + E2E_KEY_LENGTH),
                edKey = bytes.copyOfRange(
                    HEADER_SIZE + E2E_KEY_LENGTH,
                    HEADER_SIZE + 2 * E2E_KEY_LENGTH,
                ),
                oneTimeKey = bytes.copyOfRange(HEADER_SIZE + 2 * E2E_KEY_LENGTH, BUNDLE_SIZE),
            )
        }

    /**
     * Decode a capability declaration: exactly [CAPABILITY_SIZE]
     * bytes, flags, flags2 and flags3 bits 0-3 (WebRTC extras,
     * direct text, direct media, direct media stream v2) read
     * leniently — reserved bits (flags3 bits 4-7 today)
     * are for future capabilities and must not break decoding
     * when a newer build sets them. A declaration from a build
     * before flags3 leaves that byte zero, so it decodes as
     * not WebRTC-extras-capable.
     */
    private fun decodeCapability(bytes: ByteArray): HandshakePacket.Capability? =
        if (bytes.size != CAPABILITY_SIZE) {
            null
        } else {
            HandshakePacket.Capability(
                mediaCapable = (bytes[CAPABILITY_FLAGS_OFFSET].toInt() and MEDIA_FLAG) != 0,
                groupCapable = (bytes[CAPABILITY_FLAGS_OFFSET].toInt() and GROUP_FLAG) != 0,
                groupMediaCapable = (bytes[CAPABILITY_FLAGS_OFFSET].toInt() and GROUP_MEDIA_FLAG) != 0,
                chunkRecoveryCapable = (bytes[CAPABILITY_FLAGS_OFFSET].toInt() and CHUNK_RECOVERY_FLAG) != 0,
                editDeleteCapable = (bytes[CAPABILITY_FLAGS_OFFSET].toInt() and EDIT_DELETE_FLAG) != 0,
                mediaDeleteCapable = (bytes[CAPABILITY_FLAGS_OFFSET].toInt() and MEDIA_DELETE_FLAG) != 0,
                avatarMmsCapable = (bytes[CAPABILITY_FLAGS_OFFSET].toInt() and AVATAR_MMS_FLAG) != 0,
                groupLeaveCapable = (bytes[CAPABILITY_FLAGS_OFFSET].toInt() and GROUP_LEAVE_FLAG) != 0,
                groupRejoinCapable = (bytes[CAPABILITY_FLAGS_OFFSET + 1].toInt() and GROUP_REJOIN_FLAG) != 0,
                transferKeyCapable = (bytes[CAPABILITY_FLAGS_OFFSET + 1].toInt() and TRANSFER_KEY_FLAG) != 0,
                compactMediaKeyCapable =
                (bytes[CAPABILITY_FLAGS_OFFSET + 1].toInt() and COMPACT_MEDIA_KEY_FLAG) != 0,
                compactBinaryCapable =
                (bytes[CAPABILITY_FLAGS_OFFSET + 1].toInt() and COMPACT_BINARY_FLAG) != 0,
                announceBackRequested =
                (bytes[CAPABILITY_FLAGS_OFFSET + 1].toInt() and ANNOUNCE_BACK_REQUEST_FLAG) != 0,
                slimTransferCapable =
                (bytes[CAPABILITY_FLAGS_OFFSET + 1].toInt() and SLIM_TRANSFER_FLAG) != 0,
                disappearingCapable =
                (bytes[CAPABILITY_FLAGS_OFFSET + 1].toInt() and DISAPPEARING_FLAG) != 0,
                webrtcExtrasCapable =
                (bytes[CAPABILITY_FLAGS_OFFSET + 2].toInt() and WEBRTC_EXTRAS_FLAG) != 0,
                directTextCapable =
                (bytes[CAPABILITY_FLAGS_OFFSET + 2].toInt() and DIRECT_TEXT_FLAG) != 0,
                directMediaCapable =
                (bytes[CAPABILITY_FLAGS_OFFSET + 2].toInt() and DIRECT_MEDIA_FLAG) != 0,
                directMediaStreamV2Capable =
                (bytes[CAPABILITY_FLAGS_OFFSET + 2].toInt() and DIRECT_MEDIA_STREAM_V2_FLAG) != 0,
            )
        }

    /**
     * Decode a typing-indicator packet: exactly [TYPING_SIZE]
     * bytes. The state byte reads leniently — only `0x01` means
     * typing, anything else means stopped — so a future state
     * value degrades to "stopped" instead of breaking decoding.
     */
    private fun decodeTyping(bytes: ByteArray): HandshakePacket.Typing? =
        if (bytes.size != TYPING_SIZE) {
            null
        } else {
            HandshakePacket.Typing(typing = bytes[HEADER_SIZE].toInt() == 0x01)
        }

    /**
     * Decode a group typing-indicator packet: exactly
     * [GROUP_TYPING_SIZE] bytes. The state byte reads leniently,
     * like the 1:1 frame — only `0x01` means typing, anything
     * else means stopped. The group id is the 16 bytes after the
     * header, hex-encoded; a packet of the right length always
     * carries a well-formed id (16 bytes are 32 hex chars by
     * construction).
     */
    private fun decodeGroupTyping(bytes: ByteArray): HandshakePacket.GroupTyping? =
        if (bytes.size != GROUP_TYPING_SIZE) {
            null
        } else {
            HandshakePacket.GroupTyping(
                groupIdHex = bytes.copyOfRange(HEADER_SIZE, HEADER_SIZE + GROUP_ID_BYTES).toHex(),
                typing = bytes[HEADER_SIZE + GROUP_ID_BYTES].toInt() == 0x01,
            )
        }

    /** Bytes as lowercase hex, no separator — the group-id form. */
    private fun ByteArray.toHex(): String =
        joinToString("") { "%02x".format(it.toInt() and 0xFF) }

    /** Hex (even length, any case) back to bytes; null when malformed. */
    private fun String.hexToBytes(): ByteArray? {
        if (length % 2 != 0) return null
        return runCatching {
            ByteArray(length / 2) { i ->
                substring(i * 2, i * 2 + 2).toInt(16).toByte()
            }
        }.getOrNull()
    }
}

/**
 * Which transport carried (or will carry) a handshake packet
 * (round 45). A bundle reply follows the probe's arrival channel,
 * and a manual retry picks one channel per button — symmetric, no
 * extra signalling. Automatic probing stays data-SMS-only.
 */
enum class HandshakeChannel {
    /** Port-addressed data SMS (the original handshake transport). */
    DATA_SMS,

    /** Regular SMS, `RLYH:` + base64 (the round-45 fallback). */
    TEXT_SMS,
}
