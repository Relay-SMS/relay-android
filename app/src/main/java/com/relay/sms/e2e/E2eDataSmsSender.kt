/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.e2e

import android.app.PendingIntent
import android.content.Context
import android.os.Build
import android.os.Looper
import android.telephony.SmsManager
import android.telephony.SubscriptionManager
import com.relay.sms.data.sms.PhoneNumberWireFormatter
import dagger.hilt.android.qualifiers.ApplicationContext
import timber.log.Timber
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Sends the handshake data SMS (probe / bundle) on port
 * [E2eHandshake.E2E_DATA_SMS_PORT] (design §2.1).
 *
 * A data SMS is invisible and never stored in the system inbox, so a
 * probe to a phone without Relay is silently dropped by the OS — the
 * recipient sees nothing and pays nothing. No new permission:
 * SEND_SMS is already held.
 *
 * Round 45 — the same handshake packets can also go out as regular
 * SMS ([sendTextMessage]): one `RLYH:` text each, for peers whose
 * data SMS never arrive. A text handshake SMS is still NOT a
 * message: it goes straight to the radio, never through the
 * message store — the receiver intercepts it before any insert.
 *
 * The send returns as soon as the radio accepts the call (no
 * delivery intent — the handshake is idempotent: a lost probe is
 * re-probed within the budget, a lost bundle is re-requested by
 * the next probe). Round 43 — a sent intent observes the radio's
 * verdict ([E2eDataSmsSentReceiver]): a send the radio silently
 * rejects after accepting the call now leaves a trace, instead of
 * looking exactly like a peer without Relay. Returns `false` when
 * the radio refuses the send (no SIM, airplane mode) so the caller
 * does not consume probe budget or the bundle-reply rate limit on
 * a send that never left the phone.
 *
 * The radio call is a binder transaction that can block for
 * seconds (ANR 2026-12-04: the main thread sat in
 * `ISms.sendDataForSubscriber` for over 5 s on a presence send
 * when re-entering a thread). It must never run on the main
 * thread: a call made from the main thread is queued onto the
 * sender's own background thread instead, in call order, and
 * returns `true` once queued — the send itself, and any failure
 * recording, happens there. Off-main callers keep the
 * synchronous verdict above, so probe-budget and bundle
 * rate-limit accounting is unchanged.
 */
interface E2eDataSmsSender {

    /**
     * Sends [data] as one data-SMS segment to [address] on [port],
     * from the subscription [subId] (`null` = the system default).
     * [kind] tags a failed send in the error log (probe vs bundle
     * reply — the two share this one send path, and a failed
     * bundle used to read as a probe failure). Returns `true`
     * when the radio accepted the send.
     */
    fun sendDataMessage(
        address: String,
        subId: Int?,
        port: Int,
        data: ByteArray,
        kind: DataSmsKind = DataSmsKind.PROBE,
    ): Boolean

    /**
     * Sends [text] as one regular SMS to [address], from the
     * subscription [subId] (`null` = the system default). Round 45
     * — the handshake fallback transport: the text is an
     * [E2eHandshakeSms]-encoded packet, one single-part SMS. Round
     * 48 — also the media key-message transport: the text is one
     * `RLY1:` fragment of a MEDIA_KEY payload. Same contract as
     * [sendDataMessage] (sent intent, failure tag by [kind],
     * `true` when the radio accepted the send) — and, like the
     * data path, it never touches the message store, and its sent
     * intent carries no message-row id (the async verdict lands
     * in [E2eDataSmsSentReceiver], never in the message-status
     * receivers — a key fragment must not flip an MMS row's
     * status).
     */
    fun sendTextMessage(
        address: String,
        subId: Int?,
        text: String,
        kind: DataSmsKind = DataSmsKind.PROBE,
    ): Boolean
}

/**
 * Which E2E message an SMS carries. The failure tag in the error
 * log differs by kind: a failed bundle reply used to be recorded
 * under `e2e-probe-send` (one shared send path, one unconditional
 * tag), so it read as a probe failure — now each kind carries its
 * own tag and the failures are separable.
 */
enum class DataSmsKind(val failureTag: String) {
    /** A probe (the outbound key-exchange opener). */
    PROBE("e2e-probe-send"),

    /** A bundle reply (the answer to a probe). */
    BUNDLE("e2e-bundle-send"),

    /**
     * Round 58 — an automatic fallback probe (a regular-SMS
     * `RLYH:` probe sent by [E2eAutoFallback] when the data-SMS
     * handshake with a peer that provably runs Relay is stalled).
     * The same wire format as a manual probe, but its own kind so
     * a failed or accepted fallback send is separable from an
     * ordinary probe in the error log.
     */
    AUTO_FALLBACK("e2e-auto-fallback-send"),

    /**
     * Round 54 — one fragment of a group media key message (an
     * `RLY1:` fragment of a GROUP_MEDIA_KEY payload, regular SMS
     * only). Unlike [MEDIA_KEY], the fragments are built by the
     * group session manager (one identical set for every member)
     * and fanned out here, not encrypted per member.
     */
    GROUP_MEDIA_KEY("e2e-group-media-key-send"),

    /**
     * Round 48 (renamed round 49) — a capability declaration
     * (the 0x03 handshake packet, either channel): media
     * capability in round 48, media + group capability from
     * round 49 — one packet announces both.
     */
    CAPABILITY("e2e-capability-send"),

    /**
     * Round 48 — one fragment of a media key message (an `RLY1:`
     * fragment of a MEDIA_KEY payload, regular SMS only).
     */
    MEDIA_KEY("e2e-media-key-send"),

    /**
     * Round 49 — one fragment of a sender-key distribution (an
     * `RLY1:` fragment of a SENDER_KEY payload, regular SMS
     * only).
     */
    SENDER_KEY("e2e-sender-key-send"),

    /**
     * Round 49 — one fragment of a group key request (an `RLY1:`
     * fragment of a GROUP_KEY_REQUEST payload, regular SMS only).
     */
    GROUP_KEY_REQUEST("e2e-group-key-request-send"),
    GROUP_LEAVE("e2e-group-leave-send"),

    /**
     * Round 67 — one fragment of a 1:1 media key request (an
     * `RLY1:` fragment of a MEDIA_KEY_REQUEST payload, regular
     * SMS only).
     */
    MEDIA_KEY_REQUEST("e2e-media-key-request-send"),

    /**
     * Chunk recovery — one fragment of a 1:1 missing-chunk
     * request (an `RLY1:` fragment of a CHUNK_REQUEST payload,
     * regular SMS only).
     */
    CHUNK_REQUEST("e2e-chunk-request-send"),

    /**
     * Round 62 — a typing-indicator packet (a 7-byte data SMS on
     * the handshake port). Its own kind so a failed typing send
     * is separable from a failed probe in the error log.
     */
    TYPING("e2e-typing-send"),

    /**
     * Round 67 — a presence packet (a 7-byte data SMS on the
     * handshake port, type `0x06` — see [PresencePacket]). Its own
     * kind so a failed presence send is separable from a failed
     * typing send in the error log.
     */
    PRESENCE("e2e-presence-send"),

    /**
     * Round 73 — a last-viewed packet (a 15-byte data SMS on the
     * handshake port, type `0x0D` — see [LastViewedPacket] — or
     * the 31-byte group form, type `0x0E` — see
     * [GroupLastViewedPacket]). Its own kind so a failed
     * last-viewed send is separable from a failed presence send
     * in the error log.
     */
    LAST_VIEWED("e2e-last-viewed-send"),

    /**
     * Round 68 — a read-receipt packet (a 14-byte data SMS on
     * the handshake port, type `0x07` — see [ReadReceiptPacket]).
     * Its own kind so a failed receipt send is separable from a
     * failed presence send in the error log.
     */
    READ_RECEIPT("e2e-read-receipt-send"),

    /**
     * Round 70 — a boot status request (a 7-byte data SMS on the
     * handshake port, type `0x09` — see [BootStatusRequestPacket]).
     * Its own kind so a failed boot request send is separable
     * from a failed presence send in the error log.
     */
    BOOT_STATUS_REQUEST("e2e-boot-status-request-send"),

    /**
     * Round 71 — a group boot status request (a 23-byte data
     * SMS on the handshake port, type `0x0A` — see
     * [GroupBootStatusRequestPacket]). Its own kind so a failed
     * group request send is separable from a failed 1:1 request
     * in the error log.
     */
    GROUP_BOOT_STATUS_REQUEST("e2e-group-boot-status-request-send"),

    /**
     * Round 71 — a group-name packet (a variable-length data
     * SMS on the handshake port, type `0x0B` — see
     * [GroupNamePacket]). Its own kind so a failed group-name
     * send is separable from a failed group request send in the
     * error log.
     */
    GROUP_NAME("e2e-group-name-send"),

    /**
     * Round 74 — a profile packet (a variable-length data SMS
     * on the handshake port, type `0x0F` — see [ProfilePacket]).
     * Its own kind so a failed profile send is separable from a
     * failed probe send in the error log.
     */
    PROFILE("e2e-profile-send"),

    /**
     * Round 74 — one chunk of a profile avatar thumbnail (a
     * data SMS on the handshake port, type `0x10` — see
     * [ProfileAvatarChunkPacket]). Its own kind so a failed
     * chunk send is separable from a failed profile send in
     * the error log.
     */
    PROFILE_AVATAR("e2e-profile-avatar-send"),

    /**
     * Edit/delete — one fragment of an edit/delete mutation
     * payload (MESSAGE_EDIT / MESSAGE_DELETE, or the group
     * forms fanned out as one identical fragment set), regular
     * SMS only.
     */
    MESSAGE_MUTATION("e2e-message-mutation-send"),

    /**
     * Disappearing-messages setting sync — one fragment of a
     * DISAPPEARING_SETTING / GROUP_DISAPPEARING_SETTING
     * payload (flags2 bit 7), regular SMS only, one segment
     * per recipient.
     */
    DISAPPEARING_SETTING("e2e-disappearing-setting-send"),

    /**
     * Direct-extras WebRTC signaling — one fragment of a
     * WEBRTC_SIGNAL payload (flags3 bit 0), regular SMS only.
     * Counted in Diagnostics as direct setup, so setup cost is
     * never hidden inside another automatic bucket.
     */
    WEBRTC_SIGNAL("direct-webrtc-signal-send"),
}

/** The real sender over `SmsManager.sendDataMessage` / `sendTextMessage`. */
@Singleton
class E2eDataSmsSenderImpl @Inject constructor(
    @ApplicationContext private val context: Context,
    private val wireFormatter: PhoneNumberWireFormatter,
    private val recorder: E2eFailureRecorder,
    private val sentIntentFactory: E2eSentIntentFactory,
    // Diagnostic segment counter (2026-12-15): every packet
    // through here is one encrypted-communication SMS segment.
    // Nullable default for hand-constructed tests; Hilt
    // provides the real counter.
    private val smsCounter: com.relay.sms.data.carrier.EncryptedSmsCounter? = null,
    // Persisted deferrable-automatic budget (2026-12-29
    // carrier audit). Nullable for hand-constructed tests;
    // Hilt provides the shared clock.
    private val signalClock: AutomaticSignalClock? = null,
    // Carrier-episode extras gate (Kristin 2026-12-29):
    // during a cooldown every Relay extra pauses at this
    // choke point; normal SMS/MMS never passes through here.
    private val carrierBlockStore: com.relay.sms.system.carrier.CarrierBlockStore? = null,
) : E2eDataSmsSender {

    /**
     * The offload for main-thread calls (see the interface doc):
     * one daemon thread, so queued sends run in call order — a
     * presence VIEWING can never land after its STOP, a typing
     * START never after its STOP. Bounded queue: if the radio
     * binder wedges, heartbeats must not pile up without limit —
     * a full queue refuses the send (`false`) instead. Created
     * lazily, only when a main-thread call actually arrives.
     */
    private val mainThreadOffload: ThreadPoolExecutor by lazy {
        ThreadPoolExecutor(
            1,
            1,
            0L,
            TimeUnit.MILLISECONDS,
            LinkedBlockingQueue(MAIN_THREAD_QUEUE_CAPACITY),
        ) { runnable ->
            Thread(runnable, "e2e-data-sms-send").apply { isDaemon = true }
        }
    }

    override fun sendDataMessage(
        address: String,
        subId: Int?,
        port: Int,
        data: ByteArray,
        kind: DataSmsKind,
    ): Boolean = send(
        address,
        subId,
        kind,
        "Data SMS send failed (port=$port)",
        HandshakeChannel.DATA_SMS,
        data.size,
        port,
    ) { manager, destination, sentIntent ->
        manager.sendDataMessage(
            destination,
            // scAddress: null — let the radio pick the service centre.
            null,
            // The port is an unsigned 16-bit value carried in a
            // `short`: 47832 wraps to a negative short here and the
            // telephony stack reads it back unsigned (`& 0xFFFF`)
            // when building the PDU — the standard pattern for data
            // SMS ports above 32767.
            port.toShort(),
            data,
            sentIntent,
            null,
        )
    }

    override fun sendTextMessage(
        address: String,
        subId: Int?,
        text: String,
        kind: DataSmsKind,
    ): Boolean = send(
        address,
        subId,
        kind,
        "Text SMS send failed",
        HandshakeChannel.TEXT_SMS,
        text.length,
        null,
    ) { manager, destination, sentIntent ->
        manager.sendTextMessage(
            destination,
            // scAddress: null — let the radio pick the service centre.
            null,
            text,
            sentIntent,
            null,
        )
    }

    /**
     * Shared send core for both handshake transports: resolves the
     * subscription-aware manager, formats the destination to E.164,
     * attaches the sent intent, and records a sanitized failure on
     * a synchronous throw. [radioSend] performs the actual radio
     * call (data or text) with the resolved manager, the formatted
     * destination, and the sent intent.
     *
     * Round 43 — the sent intent, so a radio that silently rejects
     * the send leaves a trace (the verdict lands in
     * E2eDataSmsSentReceiver; RESULT_OK now records too — see
     * [E2eDataSmsSentHandler]). The Boolean return is unchanged:
     * true = no synchronous throw. A null factory result falls
     * back to fire-and-forget.
     *
     * Radio acceptance is recorded as an event
     * (`e2e-sms-accepted`, kind + channel + byte/char length +
     * port for data, and the destination address — round 57
     * consistency: every per-sender event carries the sender's
     * address, a phone number already in the user's threads) —
     * a different layer from the handler-side
     * `e2e-bundle-sent` event ([E2eHandshakeHandler] records that
     * one after this call returns true, and only for bundles), so
     * the names stay distinct. The synchronous-failure recording
     * is unchanged (sanitized, no address — the raw exception's
     * message may carry the destination on some builds).
     *
     * [failureLabel] is the fixed, PII-free wording for the failure
     * (data vs text): a failed text send must not read as a data
     * send. No address in the log line (design §8.3): the port +
     * the error class are enough to diagnose a dead radio.
     */
    private fun send(
        address: String,
        subId: Int?,
        kind: DataSmsKind,
        failureLabel: String,
        channel: HandshakeChannel,
        length: Int,
        port: Int?,
        radioSend: (manager: SmsManager, destination: String, sentIntent: PendingIntent?) -> Unit,
    ): Boolean {
        // Deferrable automatic budget, checked before the
        // main-thread offload so a dropped send reports
        // false to the caller (announced flags stay clear
        // and a later trigger re-fires). See
        // AutomaticSendBudget for the carrier rationale.
        if (isCarrierPausedExtra(kind) &&
            carrierBlockStore?.isAutomaticBlocked() == true
        ) {
            recorder.recordEvent(
                CARRIER_PAUSED_TAG,
                "Automatic ${kind.name} send paused: carrier cooldown.",
            )
            return false
        }
        if (!AutomaticSendBudget.tryAcquire(signalClock, kind)) {
            recorder.recordEvent(
                BUDGET_DROPPED_TAG,
                "Automatic ${kind.name} send dropped: " +
                    "deferrable budget empty (carrier pacing).",
            )
            return false
        }
        // Never block the main thread on the radio binder (ANR
        // 2026-12-04): queue the whole send — manager resolution,
        // formatting, radio call, recording — onto the offload
        // thread and report queued as accepted. The callers that
        // run on main (presence / typing / read receipts from the
        // thread ViewModel, group variants included) already
        // treat their group/client paths as optimistic-true with
        // a heartbeat retry, so this matches their contract.
        if (isMainThread()) {
            return try {
                mainThreadOffload.execute {
                    sendBlocking(address, subId, kind, failureLabel, channel, length, port, radioSend)
                }
                true
            } catch (t: RejectedExecutionException) {
                Timber.w(t, "E2E: %s (offload queue full)", failureLabel)
                false
            }
        }
        return sendBlocking(address, subId, kind, failureLabel, channel, length, port, radioSend)
    }

    /**
     * Whether the caller is on the Android main thread. Plain-JVM
     * unit tests run against stubbed framework classes whose
     * methods throw — that reads as "not main", keeping the
     * synchronous path (and its verdict) under test.
     */
    private fun isMainThread(): Boolean =
        runCatching { Looper.myLooper() != null && Looper.myLooper() == Looper.getMainLooper() }
            .getOrDefault(false)

    /** The blocking send core — see [send] for the threading contract. */
    private fun sendBlocking(
        address: String,
        subId: Int?,
        kind: DataSmsKind,
        failureLabel: String,
        channel: HandshakeChannel,
        length: Int,
        port: Int?,
        radioSend: (manager: SmsManager, destination: String, sentIntent: PendingIntent?) -> Unit,
    ): Boolean {
        return try {
            val manager = subscriptionAwareManager(subId)
            // E.164 normalization (same as the message text path): a
            // foreign SIM texting a national number must still route.
            val wireDestination = wireFormatter.toWireFormat(address, subId)
            radioSend(manager, wireDestination, sentIntentFactory.sentIntent(kind, address))
            // Radio accepted the segment: count it (see
            // EncryptedSmsCounter for the exact semantics).
            smsCounter?.recordSegment(
                if (kind == DataSmsKind.MEDIA_KEY || kind == DataSmsKind.GROUP_MEDIA_KEY) {
                    com.relay.sms.data.carrier.EncryptedSmsCategory.MEDIA_KEY
                } else {
                    com.relay.sms.data.carrier.EncryptedSmsCategory.INTERNAL
                },
                address,
                internalBucketFor(kind),
            )
            recorder.recordEvent(
                ACCEPTED_TAG,
                acceptanceMessage(kind, channel, length, port, address),
            )
            true
        } catch (t: Exception) {
            Timber.w(t, "E2E: %s", failureLabel)
            // Round 40 — the same failure in the local error log, so a
            // phone that cannot send handshake SMS leaves a trace: a
            // failed probe otherwise looks exactly like a peer without
            // Relay. Covers probe and bundle-reply sends alike — both
            // go through here — tagged by [kind], so a failed bundle
            // reads as a bundle failure, not a probe failure.
            // Sanitized: the raw exception's message may carry the
            // destination address on some builds, so only the
            // exception's class travels — no message, no cause chain
            // (the formatter would print both).
            recorder.record(
                kind.failureTag,
                E2eCryptoException("$failureLabel: ${t.javaClass.simpleName}"),
            )
            false
        }
    }

    /**
     * Relay extras paused during a carrier cooldown (Kristin
     * 2026-12-29: stop all Relay extras, normal texts
     * untouched). User-authored mutations, disappearing
     * settings and group leave stay allowed — they are the
     * user's own actions, and edit/delete already prefer the
     * direct channel. Media-key fragments stay allowed so a
     * transfer already dispatching is not orphaned; new HD
     * sends gate at dispatch (effectiveChunkedHdSending).
     */
    private fun isCarrierPausedExtra(kind: DataSmsKind): Boolean =
        when (kind) {
            DataSmsKind.MESSAGE_MUTATION,
            DataSmsKind.DISAPPEARING_SETTING,
            DataSmsKind.GROUP_LEAVE,
            DataSmsKind.MEDIA_KEY,
            DataSmsKind.GROUP_MEDIA_KEY -> false
            else -> true
        }

    /**
     * The Diagnostics breakdown bucket for one [kind]
     * (2026-12-16): which automatic-signal row this segment
     * lands in, so the screen can name what is spending the
     * carrier cap. Null for the media-key kinds — those count
     * in their own category, never as automatic. Exhaustive
     * on purpose: a new kind must pick its row here.
     */
    private fun internalBucketFor(
        kind: DataSmsKind,
    ): com.relay.sms.data.carrier.InternalSignalBucket? = when (kind) {
        DataSmsKind.PRESENCE ->
            com.relay.sms.data.carrier.InternalSignalBucket.PRESENCE
        DataSmsKind.TYPING ->
            com.relay.sms.data.carrier.InternalSignalBucket.TYPING
        DataSmsKind.READ_RECEIPT, DataSmsKind.LAST_VIEWED ->
            com.relay.sms.data.carrier.InternalSignalBucket.READ_RECEIPTS
        DataSmsKind.PROFILE, DataSmsKind.PROFILE_AVATAR ->
            com.relay.sms.data.carrier.InternalSignalBucket.PROFILE_AVATAR
        DataSmsKind.MESSAGE_MUTATION, DataSmsKind.DISAPPEARING_SETTING ->
            com.relay.sms.data.carrier.InternalSignalBucket.MUTATIONS
        DataSmsKind.MEDIA_KEY, DataSmsKind.GROUP_MEDIA_KEY -> null
        DataSmsKind.PROBE, DataSmsKind.AUTO_FALLBACK ->
            com.relay.sms.data.carrier.InternalSignalBucket.PROBES
        DataSmsKind.BUNDLE ->
            com.relay.sms.data.carrier.InternalSignalBucket.BUNDLES
        DataSmsKind.CAPABILITY ->
            com.relay.sms.data.carrier.InternalSignalBucket.CAPABILITY
        DataSmsKind.SENDER_KEY, DataSmsKind.GROUP_KEY_REQUEST,
        DataSmsKind.GROUP_LEAVE ->
            com.relay.sms.data.carrier.InternalSignalBucket.GROUP_KEYS
        DataSmsKind.MEDIA_KEY_REQUEST, DataSmsKind.CHUNK_REQUEST ->
            com.relay.sms.data.carrier.InternalSignalBucket.KEY_REQUESTS
        DataSmsKind.BOOT_STATUS_REQUEST,
        DataSmsKind.GROUP_BOOT_STATUS_REQUEST, DataSmsKind.GROUP_NAME ->
            com.relay.sms.data.carrier.InternalSignalBucket.STATUS_REQUESTS
        DataSmsKind.WEBRTC_SIGNAL ->
            com.relay.sms.data.carrier.InternalSignalBucket.DIRECT_SETUP
    }

    private companion object {
        /** Error-log tag for a carrier-paused extra send. */
        const val CARRIER_PAUSED_TAG = "carrier-cooldown-paused"

        /** Error-log tag for a budget-dropped automatic send. */
        const val BUDGET_DROPPED_TAG = "automatic-budget-dropped"

        /** Error-log tag for every radio-accepted handshake send. */
        const val ACCEPTED_TAG = "e2e-sms-accepted"

        /** Bound on queued main-thread sends — see [mainThreadOffload]. */
        const val MAIN_THREAD_QUEUE_CAPACITY = 64
    }

    /**
     * The acceptance-event message: kind + channel + length, and
     * the port for data SMS (a text send has none) — and the
     * destination address, so the event names the peer (round 57
     * consistency: every per-sender event carries the address).
     * Fixed text otherwise — no payload.
     */
    private fun acceptanceMessage(
        kind: DataSmsKind,
        channel: HandshakeChannel,
        length: Int,
        port: Int?,
        address: String,
    ): String = when (channel) {
        HandshakeChannel.DATA_SMS ->
            "Data SMS accepted by radio to $address (kind=${kind.name}, port=$port, bytes=$length)."
        HandshakeChannel.TEXT_SMS ->
            "Text SMS accepted by radio to $address (kind=${kind.name}, chars=$length)."
    }

    /**
     * Mirrors [com.relay.sms.data.sms.SmsSenderImpl]'s subscription
     * resolution (API 31+ system-service factory, legacy helpers below).
     * The probe must leave on the same subscription the conversation
     * uses (design §11.1): a probe from the wrong SIM would present the
     * wrong sender number to the peer.
     */
    private fun subscriptionAwareManager(subId: Int?): SmsManager {
        val effective = effectiveSmsSubId(subId)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val sm = context.getSystemService(SmsManager::class.java)
            return if (effective == null) sm else sm.createForSubscriptionId(effective)
        }
        return if (effective == null) defaultManager() else managerFor(effective)
    }

    @Suppress("DEPRECATION")
    private fun defaultManager(): SmsManager = SmsManager.getDefault()

    @Suppress("DEPRECATION")
    private fun managerFor(subId: Int): SmsManager {
        val effectiveSubId = if (subId == SubscriptionManager.INVALID_SUBSCRIPTION_ID) {
            SubscriptionManager.getDefaultSmsSubscriptionId()
        } else {
            subId
        }
        return SmsManager.getSmsManagerForSubscriptionId(effectiveSubId)
    }
}

/**
 * The subscription a send actually uses: null (system
 * default) for both "no subscription chosen" and
 * INVALID_SUBSCRIPTION_ID. The legacy branch always
 * normalized -1 to the default SMS subscription, but the
 * API 31+ branch passed it to `createForSubscriptionId`,
 * binding the manager to an invalid subscription — the
 * direct-extras offer path flattened its nullable subId
 * to -1 and its fragments were rejected with
 * RESULT_NO_DEFAULT_SMS_APP while every null-subId send
 * (presence, media key, disappearing setting) worked
 * (Kristin, 2026-12-28). Pure so the rule is testable.
 */
internal fun effectiveSmsSubId(subId: Int?): Int? =
    subId?.takeIf { it != SubscriptionManager.INVALID_SUBSCRIPTION_ID }
