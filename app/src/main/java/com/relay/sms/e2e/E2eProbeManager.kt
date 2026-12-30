/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.e2e

import com.relay.sms.core.ext.canonicalPhone
import com.relay.sms.data.local.db.dao.ConversationDao
import com.relay.sms.data.sms.SimSelfNumber
import com.relay.sms.di.ApplicationScope
import com.relay.sms.domain.model.PhoneAddress
import com.relay.sms.domain.repository.BlockedNumberRepository
import com.relay.sms.domain.settings.AppSettingsSource
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import timber.log.Timber
import javax.inject.Inject
import javax.inject.Singleton
import com.relay.sms.data.local.db.entity.E2ePeerState as StoredPeerState

/**
 * Probe orchestration (design §2.3–§2.4): the "automatic" half of
 * "Relay to Relay auto-encrypts".
 *
 * A probe is a 70-byte data SMS carrying our identity keys. It goes out
 * on three triggers — opening a 1:1 thread ([onThreadOpened]) and sending
 * a 1:1 message ([probeForSend]) — plus, since round 58, opening a
 * GROUP thread ([onThreadOpened] group branch, [probeGroupMembers]):
 * group encryption rides on the pairwise sessions, so each member who
 * is not already ENCRYPTED gets one probe through the same per-address
 * path (same budget, toggle, blocked/invalid gates). The probe is for
 * a peer in state UNKNOWN, PROBING, or NOT_RELAY, gated by the probe
 * budget (at most 3 attempts per 30 days, at least 24 hours apart,
 * owned by [E2ePeerRepository]) and by eligibility ([E2eProbePolicy]:
 * real phone number, not blocked).
 *
 * On the state gate: the design's trigger text names UNKNOWN /
 * NOT_RELAY, but the budget only makes sense if a PROBING peer with
 * attempts left is re-probed (the repository always records a probe as
 * PROBING, so a strict UNKNOWN/NOT_RELAY gate would make attempts 2–3
 * unreachable and the 3-attempt budget dead code). The state machine
 * ([E2ePeerStateMachine.canProbe]) is the authority here: every
 * non-ENCRYPTED state is probeable within the budget, and the 3rd
 * attempt flips the peer to NOT_RELAY until the window elapses —
 * for automatic probes. A manual retry (round 44) leaves the
 * peer PROBING even at 3 attempts: the probe is in flight, so
 * "Checking if…" is the honest state, and the panel must not
 * flop back to "Tap to retry" the moment the user taps Retry.
 *
 * The decrypt-failure re-probe ([reprobeAfterDecryptFailure]) is the
 * one path that probes an ENCRYPTED peer: an undecryptable message from
 * a known contact usually means they reinstalled, and the re-probe
 * re-establishes the session (design §3.5, §4.4). It is a RESCUE, not
 * discovery: the undecryptable encrypted message is itself proof the
 * peer runs Relay, so neither the discovery toggle nor the probe
 * budget gates it (both dead-ended healing for a peer whose session
 * desynced on upgrade — discovery defaults OFF since round 63, and a
 * spent budget stalls rescue for up to 30 days). A short per-peer
 * throttle ([RESCUE_MIN_INTERVAL_MS]) keeps a burst of undecryptable
 * messages from spending a probe per message, and the probe carries
 * the manual flag so the receiver's one-bundle-per-day limit cannot
 * refuse the rescue bundle (the same justification as the automatic
 * fallback's manual-flagged probe).
 *
 * The evidence probe ([probeForEvidence], 2026-12-05) is the same
 * shape for invite-link / first-text-marker proof: the incoming
 * text proves the sender runs Relay, so discovery and budget do
 * not gate it and it carries the manual wire flag — but it never
 * probes an ENCRYPTED peer (that session already works; a marked
 * plain text from a reinstalled peer reaches it only after the
 * peer-left downgrade), and a one-per-day throttle
 * ([EVIDENCE_MIN_INTERVAL_MS]) bounds repeated or spoofed markers.
 * The saved-contacts sweep ([probeForSweep]) is the opposite: an
 * ordinary automatic probe, toggle- and budget-gated, data SMS
 * only — no visible `RLYH:` text ever goes to a contact who may
 * not run Relay.
 *
 * Round 40 — the discovery toggle (Encryption settings, default
 * OFF since round 63, opt-in): when OFF, this phone stops SENDING
 * probes ([gateFor] refuses); inbound handshakes stay fully active
 * (answering probes, receiving bundles, decrypting), so encryption
 * still starts when the other side initiates. The gate lives in
 * [gateFor], so it covers all three triggers, including the
 * decrypt-failure re-probe. An unreadable setting fails CLOSED
 * (no probes): the probe is not invisible — on an iPhone it shows
 * up as a garbled text — so a broken settings read must not
 * silently start probing.
 *
 * Round 41 — the manual retry (Details panel encryption-row tap):
 * an explicit user tap sends ONE probe now, bypassing the budget
 * and the discovery toggle (the tap is consent for this one SMS).
 * The other gates still apply (real number, not blocked, not
 * already ENCRYPTED), and a failed send still records
 * `e2e-probe-send` — the manual path goes through the same sender.
 *
 * Round 42 — the manual retry records its failures: a tap that did
 * nothing used to leave no trace anywhere (the Boolean was
 * discarded, the exception Timber-only, and Timber is a no-op in
 * release). [retryProbe] now runs the detailed core
 * ([probeConversationDetailed]) and records every non-[Sent]
 * outcome in the error log under `e2e-manual-retry`, gated or
 * failed, with the reason — fixed messages, no addresses. Success
 * records nothing (the state flip to PROBING is the signal).
 * Automatic probes record too (round 57): every automatic gate
 * refusal under `e2e-probe-gated` (with the gate reason, the
 * trigger, and the address) and every automatic send under
 * `e2e-probe-sent` (with the attempt count, the channel, the
 * trigger, and the address) — see [recordAutomaticResult]. A
 * failed automatic send records nothing here: the sender already
 * recorded the radio refusal under the kind's failure tag.
 *
 * Round 42 — the peer row is keyed by the NORMALIZED address (see
 * [E2ePeerRepository]): the probe used to write under the raw
 * conversation form while the thread UI observed the normalized
 * form, so a peer whose number was stored with formatting never
 * showed its state change in the panel.
 *
 * Round 45 — the second manual retry ([retryProbeViaSms], Details
 * panel "Send via SMS"): the same one-probe-now shape as
 * [retryProbe], but the probe travels as a single `RLYH:` text
 * instead of a data SMS — for peers whose data SMS never arrive.
 * The two retries are separate buttons, one transport each; the
 * detailed cores take a [HandshakeChannel] and share everything
 * else (gates, budget, the round-44 PROBING rule, the
 * `e2e-manual-retry` recording). Automatic probing stays
 * data-SMS-only.
 *
 * Round 47 — a manual probe carries the manual flag (bit 7 of the
 * type byte, [E2eHandshake]): the RECEIVER bypasses its
 * one-bundle-per-sender-per-day rate limit for it. The sender-side
 * budget bypass alone did not help — the receiver's limit still
 * blocked the bundle reply, so a retry failed unless both phones
 * reset timing first. Both retry buttons mark their probes
 * ([manual] flows through the shared detailed core, so the data
 * and text retries and the desktop retry command all mark theirs);
 * ordinary automatic probes are never marked manual (the rescue
 * and evidence probes above are the exceptions — proof, not
 * discovery).
 *
 * Round 48 — the same funnel carries the media-capability
 * declaration for ALREADY-ENCRYPTED peers: a probe to one is
 * refused ([ProbeGate.AlreadyEncrypted]), but the trigger is
 * still a contact point, so the detailed core sends our
 * declaration instead when we have not announced to them yet
 * ([E2eMediaCapabilityManager.announceIfNeeded]). That is what
 * covers sessions established before round 48 — no establishment
 * event ever fires for them again, so without this hook they
 * would never learn we can do encrypted media. Manual retries
 * never announce (the tap is about the key exchange, and the
 * panel only offers it for non-ENCRYPTED peers).
 *
 * Round 63 — the automatic re-probe schedule (round 60) is
 * REMOVED: a probe that goes out unanswered is no longer
 * re-probed 4 times in the first hour. The schedule was itself a
 * leak multiplier — up to 5 visible texts to a non-Relay iPhone
 * contact in the first hour of every probe round, and a
 * Doze-deferred catch-up could fire all 4 retries in one minute.
 * Its justification ("a data-SMS probe is invisible to a
 * non-Relay phone") is false on iPhone, where a data SMS shows
 * up as a garbled text. One probe per automatic attempt now, at
 * most 3 per 30 days, at least 24 hours apart (the budget below);
 * a dropped probe waits for the next attempt or a manual retry.
 * The removed pieces: `E2eProbeRetryPolicy`, `E2eProbeRetryScheduler`
 * (both deleted), the `E2eProbeRetryWorker` (deleted), the retry branch
 * in [probeAddressDetailed], `retryUnansweredHandshake`, and
 * `E2ePeerRepository.recordRetryProbeSent` (deleted). The
 * `retry_attempts` / `retry_window_started_at` peer columns are
 * RETAINED, unwritten and unread, to avoid a Room schema bump —
 * see [E2ePeerEntity]. The same probe send still arms the
 * fallback worker (round 58's worker was armed only on bundle
 * receipt, never when WE probed).
 *
 * Desktop encryption-box update — the manual retry is now
 * result-aware on both surfaces: [retryProbeDetailed] runs the
 * detailed core and returns the outcome (the fire-and-forget
 * buttons and the desktop `retry_e2e_probe` command share it),
 * and [ProbeResult.Sent] carries whether the send consumed the
 * last probe-budget slot ([ProbeResult.Sent.budgetExhausted]).
 * A manual retry BYPASSES the budget ([gateFor] returns before
 * the budget check), so a manual retry can never be REFUSED for
 * budget reasons — but it still CONSUMES budget, and the send
 * that spends the last slot is the moment the user should hear
 * about the reset (Settings → Advanced → "Reset encryption
 * timing"): automatic checks for that contact are paused until
 * the window elapses.
 *
 * All entry points are fire-and-forget (non-suspend, own scope): a
 * probe must never delay opening a thread or sending a message. The
 * suspend cores ([probeConversation], [probeAddress],
 * [probeGroupMembers]) are the testable surface. Probes serialize on
 * one mutex: a thread-open racing a send must not spend two attempts
 * on the same peer.
 *
 * The account manager is taken lazily: resolving it provisions
 * [E2eCrypto] (the first native call loads the crypto library, and
 * the Account load that follows does Keystore + database I/O), and
 * this manager is injected into the thread ViewModel — it must be
 * cheap to construct on the main thread. Resolution happens inside the
 * background probe coroutine.
 */

/**
 * The outcome of one probe attempt (round 42): the manual path
 * needs the REASON a probe did not go out, not just a Boolean, so
 * a tap that does nothing leaves a trace in the error log.
 */
sealed interface ProbeResult {
    /**
     * The probe went out. [budgetExhausted] is true when this
     * send consumed the last probe-budget slot (attempts reached
     * [E2ePeerRepository.MAX_PROBE_ATTEMPTS] — automatic checks
     * for the contact are paused until the window elapses). A
     * manual retry can never be REFUSED for budget reasons
     * (the gate lifts the budget for manual retries), but it
     * still consumes budget, so the flag is what tells the
     * user the reset exists.
     */
    data class Sent(val budgetExhausted: Boolean = false) : ProbeResult

    /** No probe went out: the attempt was refused before sending. */
    data class Gated(val reason: ProbeGate) : ProbeResult

    /** The send was attempted but the radio refused it. */
    data object SendFailed : ProbeResult
}

/**
 * Why a probe attempt was refused before sending. [label] is the
 * fixed, PII-free wording recorded in the error log.
 */
enum class ProbeGate(val label: String) {
    /** No conversation exists for the id. */
    NoConversation("no conversation"),

    /** The conversation is not 1:1 (group, or no address). */
    NotOneToOne("not a 1:1 conversation"),

    /** The address is not a phone number (short code, service, empty). */
    InvalidAddress("not a phone number"),

    /** The number is blocked. */
    Blocked("number is blocked"),

    /** The peer is already ENCRYPTED (and the re-probe did not lift it). */
    AlreadyEncrypted("already encrypted"),

    /** The probe budget is exhausted (automatic probes only — a manual retry lifts it). */
    BudgetExhausted("probe budget exhausted"),

    /**
     * Round 59 — the last probe was less than 24 hours ago
     * (automatic probes only — a manual retry lifts it). Split
     * out of [BudgetExhausted]: the two refusals used to share
     * one reason, so the error log said "probe budget exhausted"
     * when the budget was not spent.
     */
    ProbeTooSoon("probe sent too recently"),

    /** The discovery toggle is off (automatic probes only — a manual retry lifts it). */
    DiscoveryOff("discovery is off"),

    /**
     * The carrier is blocking messages to this address
     * (2026-12-11): automatic probes pause until the backoff
     * lifts — probe traffic into a carrier block only deepens
     * it. A manual retry lifts it, like the budget.
     */
    CarrierBlocked("carrier is blocking messages"),
}

/**
 * What triggered an automatic probe. [label] is the fixed,
 * PII-free wording recorded in the error log alongside the
 * outcome (see [E2eProbeManager.recordAutomaticResult]).
 * Manual retries carry no trigger: they record under
 * `e2e-manual-retry` instead, with no automatic event.
 */
enum class ProbeTrigger(val label: String) {
    /** Opening a 1:1 thread ([E2eProbeManager.onThreadOpened]). */
    THREAD_OPEN("thread-open"),

    /** Opening a group thread ([E2eProbeManager.probeGroupMembers]). */
    GROUP_THREAD_OPEN("group-thread-open"),

    /** Sending a 1:1 message ([E2eProbeManager.probeForSend]). */
    SEND("send"),

    /** An undecryptable message ([E2eProbeManager.reprobeAfterDecryptFailure]). */
    DECRYPT_FAILURE("decrypt-failure re-probe"),

    /** A plain SMS from an ENCRYPTED peer ([E2eProbeManager.reprobeAfterPeerLeft]). */
    PEER_LEFT("peer-left re-probe"),

    /** Invite-link / first-text-marker evidence ([E2eProbeManager.probeForEvidence]). */
    RELAY_EVIDENCE("relay-evidence"),

    /** The saved-contacts auto-probe sweep ([E2eProbeManager.probeForSweep]). */
    AUTO_PROBE_SWEEP("auto-probe sweep"),
}

@Singleton
class E2eProbeManager @Inject constructor(
    private val conversationDao: ConversationDao,
    private val blockedRepo: BlockedNumberRepository,
    private val peers: E2ePeerRepository,
    private val accountManager: dagger.Lazy<E2eAccountManager>,
    private val dataSmsSender: E2eDataSmsSender,
    private val settings: AppSettingsSource,
    @ApplicationScope private val scope: CoroutineScope,
    private val recorder: E2eFailureRecorder,
    private val mediaCapability: E2eMediaCapabilityManager,
    // Round 58 — the gated automatic `RLYH:` fallback
    // ([E2eAutoFallback]): the thread-open evaluation backstop
    // (see [onThreadOpened]). Nullable with a null default so the
    // existing manager tests — which construct the manager by hand
    // — keep compiling untouched; Hilt always provides the real
    // fallback.
    private val autoFallback: E2eAutoFallback? = null,
    // Round 58 — group-thread probing ([probeGroupMembers]) needs
    // our own number to exclude it from the member list (settings
    // first, SIM fallback — the same order as
    // [E2eGroupSessionManager.ownNumber]). Nullable with a null
    // default, same reason as [autoFallback]; Hilt always
    // provides the real one.
    private val simSelfNumber: SimSelfNumber? = null,
    // Profile self-heal on thread open: when an ENCRYPTED
    // peer's pushed name/avatar never arrived, ask for it via
    // a boot-status request (the answer carries the profile).
    // Nullable, same precedent as [autoFallback].
    private val peerProfileStore: com.relay.sms.data.local.datastore.PeerProfileStore? = null,
    // Announce-on-enter: entering a Relay conversation (or
    // the list) announces our own changed profile to the
    // peer, the mirror of the requestMissingProfile ask.
    // Lazy + nullable, same precedent as the stores above.
    private val profileSender: dagger.Lazy<ProfileSender>? = null,
    // Lazy, not direct: BootStatusRequester depends (via the
    // group session manager) on E2eSendManager, which depends on
    // this manager — a direct edge here closes a Dagger cycle.
    // Resolved only when a missing profile actually needs asking.
    private val bootStatusRequester: dagger.Lazy<BootStatusRequester>,
    // Carrier blocking (2026-12-11): automatic probes and
    // profile bursts pause while the carrier blocks an address.
    // Nullable with a null default, same precedent as
    // [autoFallback]; Hilt always provides the real store.
    private val carrierBlockStore:
    com.relay.sms.system.carrier.CarrierBlockStore? = null,
    // Decrypt-failure session recovery on thread open
    // (2026-12-15): the placeholder lookup and the
    // kept-ciphertext retry. Lazy + nullable, same precedent
    // as [autoFallback]; Hilt always provides both. The
    // handler is lazy so resolving it never provisions crypto
    // on a thread open that has nothing to recover.
    private val messageDao:
    com.relay.sms.data.local.db.dao.MessageDao? = null,
    private val handshakeHandler: dagger.Lazy<E2eHandshakeHandler>? = null,
    // Persisted automatic-signal clocks (2026-12-17 unlock
    // +8): the profile-request backoff must survive a
    // process restart, or every unlock re-asks. Nullable
    // for hand-built tests (in-memory clock).
    signalClock: AutomaticSignalClock? = null,
) {
    private val probeMutex = Mutex()

    // Thread-open and thread-visible both fire the profile
    // self-heal on a first open, concurrently. The throttle
    // clock is stamped only after an accepted send, so both
    // racers read "due" and both sent (Kristin 2026-12-26:
    // duplicate 23-byte profile requests 15 ms apart, counted
    // as Status requests). Serializing the whole check+send
    // makes the second racer see the stamped clock and wait.
    private val profileRequestMutex = Mutex()

    private val clock: AutomaticSignalClock =
        signalClock ?: AutomaticSignalClock(null as java.io.File?)

    private companion object {
        /** Error-log tag for manual-retry failures (round 42). */
        const val MANUAL_RETRY_TAG = "e2e-manual-retry"

        /** Error-log tag for automatic gate refusals (round 57). */
        const val AUTO_GATED_TAG = "e2e-probe-gated"

        /** Error-log tag for automatic probe sends (round 57). */
        const val AUTO_SENT_TAG = "e2e-probe-sent"

        /**
         * Minimum spacing between decrypt-failure rescue probes to
         * one peer: a burst of undecryptable messages fires one
         * rescue, and a lost bundle is retried by the next failure
         * after this interval. The spacing reads the persisted
         * peer row's last-probe time, so it survives restarts.
         * One day (2026-12-17, Kristin): one rescue probe per
         * decrypt incident — if that probe does not heal the
         * session, repeating it hourly only spends SMS. The
         * first rescue still fires immediately; automatic
         * repeats wait a full day, and a manual Retry or the
         * thread-open rescue remains available sooner.
         */
        const val RESCUE_MIN_INTERVAL_MS: Long = 24 * 60 * 60 * 1000L

        /**
         * A probe sent moments ago is already asking for a
         * fresh bundle; a rescue inside this spacing would
         * only duplicate it and spend another SMS.
         */
        const val RESCUE_RECENT_PROBE_SPACING_MS: Long = 60_000L

        /**
         * Manual Retry anti-spam cooldown (2026-12-17,
         * Kristin): a manual tap bypasses every automatic
         * limit (budget, discovery, carrier pause, the
         * one-rescue incident marker, already-encrypted),
         * but taps are spaced by this much so hammering
         * Retry cannot become a probe fountain. Persisted
         * in the signal clock, so it survives restarts.
         */
        const val MANUAL_RETRY_COOLDOWN_MS: Long = 5 * 60 * 1000L

        /**
         * Minimum spacing between evidence probes to one peer: an
         * invite link or first-text marker proves Relay, but a
         * repeated (or spoofed) marker must not become a probe
         * fountain — one evidence probe per peer per day.
         */
        const val EVIDENCE_MIN_INTERVAL_MS: Long = 24 * 60 * 60 * 1000L
    }

    // Last accepted profile ask per canonical peer lives in
    // the persisted [clock] ("profile-req:<peer>", count =
    // consecutive unanswered asks, stamp = profile stamp
    // held at that ask). See [ProfileRequestPolicy].

    /**
     * Profile self-heal on thread open: an ENCRYPTED peer is
     * asked to re-send its profile when what we hold is
     * missing or incomplete ([ProfileRequestPacket] carries
     * the known timestamp/hash, so an unchanged profile
     * earns silence, never a packet back), throttled per
     * peer. A complete stored profile is NOT re-asked on
     * entry — it seeds the clock and the lost-change-burst
     * safety net re-asks at most weekly ([ProfileRequestPolicy],
     * 2026-12-17: no handshake for a profile held whole).
     * No record at all keeps the boot-status request an
     * older peer understands.
     */
    private suspend fun requestMissingProfile(conversationId: Long, address: String) {
        profileRequestMutex.withLock {
            requestMissingProfileLocked(conversationId, address)
        }
    }

    private suspend fun requestMissingProfileLocked(conversationId: Long, address: String) {
        // Carrier blocking (2026-12-11): no profile-repair
        // traffic into a carrier block.
        if (carrierBlockStore?.isAutomaticBlocked() == true || settings.hydratedOrNull()?.sending?.carrierSafeMode == true) return
        val store = peerProfileStore
        val encrypted =
            runCatching { peers.state(address) }.getOrNull() == StoredPeerState.ENCRYPTED
        if (store != null && encrypted) {
            val canonical = address.canonicalPhone()
            val record = runCatching { store.flow.first()[canonical] }.getOrNull()
            val hash = record?.avatarHashHex
            val hasAvatarFile = hash != null &&
                store.avatarFile(canonical, hash) != null
            val now = System.currentTimeMillis()
            val knownStamp = record?.updatedAtMs ?: 0L
            val previous = clock.get("profile-req:$canonical")
            val complete = record != null && (hash == null || hasAvatarFile)
            val decision = ProfileRequestPolicy.decide(
                complete = complete,
                knownStamp = knownStamp,
                previous = previous,
                now = now,
            )
            if (decision == ProfileRequestPolicy.Decision.SEED) {
                // Held whole: record the stamp, send nothing.
                // The weekly safety net runs from here.
                clock.put(
                    "profile-req:$canonical",
                    AutomaticSignalClock.Entry(now, count = 0, stamp = knownStamp),
                )
            }
            if (decision == ProfileRequestPolicy.Decision.SEND) {
                // Stamp the throttle ONLY on an accepted send:
                // a refused request (radio off, no service)
                // previously still consumed the 5-minute
                // window, so the next thread open could not
                // retry the repair.
                val accepted = runCatching {
                    bootStatusRequester.get().requestProfile(
                        address = address,
                        conversationId = conversationId,
                        knownUpdatedAtMs = record?.updatedAtMs ?: 0L,
                        knownAvatarHashHex = hash,
                        hasAvatarFile = hasAvatarFile,
                    )
                }.getOrDefault(false)
                // PII-free diagnostic: whether the repair
                // request left the phone, and what shape of
                // record it was repairing (never the address,
                // name, or hash).
                Timber.i(
                    "E2E: profile refresh request accepted=%s record=%s avatarFile=%s",
                    accepted,
                    record != null,
                    hasAvatarFile,
                )
                if (accepted) {
                    val streak = if (previous?.stamp == knownStamp) {
                        previous.count + 1
                    } else {
                        0
                    }
                    clock.put(
                        "profile-req:$canonical",
                        AutomaticSignalClock.Entry(now, streak, knownStamp),
                    )
                }
            }
        }
    }

    /**
     * Announce-on-enter (Kristin's proposal): entering a
     * Relay conversation sends our current profile to the
     * peer when it changed since the last announce — the
     * mirror of [requestMissingProfile], so an avatar
     * changed while the peer was away lands on the next
     * conversation either side opens, not only on the next
     * edit. The sender dedupes unchanged announces and
     * gates on ENCRYPTED.
     */
    private suspend fun announceProfile(address: String) {
        // Carrier blocking (2026-12-11): no profile/avatar
        // burst into a carrier block.
        if (carrierBlockStore?.isAutomaticBlocked() == true || settings.hydratedOrNull()?.sending?.carrierSafeMode == true) return
        val sender = profileSender?.get() ?: return
        val subId = runCatching { settings.hydratedOrNull()?.sending?.defaultSubId }
            .getOrNull()
        runCatching { sender.announceIfChanged(address, subId) }
            .onFailure { Timber.w(it, "E2E: profile announce failed") }
    }

    /**
     * Thread-open trigger (design §2.4): opening a thread is intent
     * to talk, so the session is usually live by the time the user hits
     * send. Called by the thread ViewModel; non-suspend by contract.
     * The ViewModel gates it once per ViewModel and hub-only; this
     * function dispatches on the conversation: a 1:1 thread probes
     * its single peer ([probeConversation]), a group thread probes
     * each member who is not already ENCRYPTED ([probeGroupMembers])
     * — group encryption rides on the pairwise sessions, so a
     * member whose 1:1 handshake never started blocks the group,
     * and the group open is the moment to start it. Probing a
     * group never probes our own number (see [probeGroupMembers]).
     *
     * Round 58 — the same open also evaluates the automatic
     * fallback gate ([checkAutoFallback]): the backstop for a pair
     * already stalled when the app updates (no new bundle reply
     * will arm a worker for them) and for a worker that skipped
     * as "not stalled yet" (a data-SMS probe sent after it was
     * armed). The fallback check never logs a skip — it runs on
     * every open — only a send is recorded. For a group the
     * fallback is evaluated per member ([checkAutoFallbackForGroup]).
     */
    fun onThreadOpened(conversationId: Long) {
        scope.launch {
            val conversation =
                runCatching { conversationDao.findById(conversationId) }.getOrNull()
            val addresses = conversation?.let {
                PhoneAddress.list(it.addressesCsv).map { address -> address.raw }
            }.orEmpty()
            if (addresses.size > 1) {
                // Group members' profiles too: a member whose
                // avatar never arrived had no repair trigger
                // from the group thread at all.
                addresses.forEach { address ->
                    runCatching { requestMissingProfile(conversationId, address) }
                        .onFailure {
                            Timber.w(it, "E2E: group profile request failed")
                        }
                    announceProfile(address)
                }
                runCatching { probeGroupMembers(addresses) }
                    .onFailure { Timber.w(it, "E2E: group probe on thread open failed") }
                runCatching { checkAutoFallbackForGroup(addresses) }
                    .onFailure { Timber.w(it, "E2E: auto fallback check on group thread open failed") }
            } else {
                runCatching { probeConversation(conversationId, trigger = ProbeTrigger.THREAD_OPEN) }
                    .onFailure { Timber.w(it, "E2E: probe on thread open failed") }
                runCatching { checkAutoFallback(conversationId) }
                    .onFailure { Timber.w(it, "E2E: auto fallback check on thread open failed") }
                addresses.singleOrNull()?.let { address ->
                    runCatching { requestMissingProfile(conversationId, address) }
                        .onFailure { Timber.w(it, "E2E: profile request on thread open failed") }
                    announceProfile(address)
                    runCatching { recoverDecryptFailedOnThreadOpen(address) }
                        .onFailure {
                            Timber.w(it, "E2E: decrypt-failure recovery on thread open failed")
                        }
                }
            }
        }
    }

    /**
     * Decrypt-failure session recovery on thread open
     * (2026-12-15, Kristin: the session must heal itself, no
     * manual retry). A placeholder whose rescue probe was
     * refused when the message failed — carrier cooldown, the
     * rescue throttle — used to sit in the thread forever:
     * nothing re-fired the rescue until the peer sent another
     * undecryptable message. Opening the thread now:
     *
     * 1. retries the kept ciphertext against the current
     *    sessions (local only, no traffic — a bundle that
     *    landed since the failure may already have healed it);
     * 2. if placeholders remain, fires the rescue re-probe
     *    when [DecryptFailureRecoveryPolicy
     *    .shouldRescueOnThreadOpen] allows — a failure newer
     *    than the last probe, or one retry a day for a lost
     *    bundle. Every existing gate still applies inside
     *    [probeAddress] (carrier block, blocked, invalid
     *    address, the one-hour rescue throttle), so this
     *    never probes into a carrier block.
     *
     * Only an ENCRYPTED peer: a non-ENCRYPTED peer is already
     * probed by the ordinary thread-open path above.
     */
    private suspend fun recoverDecryptFailedOnThreadOpen(address: String) {
        val dao = messageDao ?: return
        if (peers.state(address) != StoredPeerState.ENCRYPTED) return
        val placeholders = listOf(address, address.canonicalPhone())
            .distinct()
            .flatMap { dao.findDecryptFailed(it) }
            .distinctBy { it.id }
        if (placeholders.isEmpty()) return
        handshakeHandler?.get()?.retryDecryptFailed(address)
        val remaining = listOf(address, address.canonicalPhone())
            .distinct()
            .flatMap { dao.findDecryptFailed(it) }
            .distinctBy { it.id }
        if (remaining.isEmpty()) return
        val shouldRescue = DecryptFailureRecoveryPolicy.shouldRescueOnThreadOpen(
            newestPlaceholderAtMs = remaining.maxOf { it.date },
            lastProbeAtMs = peers.getPeer(address)?.lastProbeAt,
            nowMs = System.currentTimeMillis(),
        )
        if (shouldRescue) {
            probeAddress(
                address,
                subId = null,
                allowEncrypted = true,
                rescue = true,
                trigger = ProbeTrigger.DECRYPT_FAILURE,
            )
        }
    }

    /**
     * When the one automatic rescue for the current decrypt
     * incident went out, or null when no incident is open.
     * The thread banner keys on this: no rescue sent, no
     * "couldn't be repaired automatically" claim — an old
     * placeholder alone never raises it (Kristin 2026-12-17).
     */
    fun rescueIncidentAt(address: String): Long? =
        clock.get(
            AutomaticSignalClock.RESCUE_INCIDENT_PREFIX +
                address.canonicalPhone(),
        )?.atMs

    /** Whether the user dismissed the banner for [incidentAtMs]. */
    fun rescueBannerDismissed(address: String, incidentAtMs: Long): Boolean =
        clock.get(
            AutomaticSignalClock.RESCUE_BANNER_DISMISSED_PREFIX +
                address.canonicalPhone(),
        )?.stamp == incidentAtMs

    /** Records the banner dismissal for [incidentAtMs] (once per incident). */
    fun dismissRescueBanner(address: String, incidentAtMs: Long) {
        clock.put(
            AutomaticSignalClock.RESCUE_BANNER_DISMISSED_PREFIX +
                address.canonicalPhone(),
            AutomaticSignalClock.Entry(
                atMs = System.currentTimeMillis(),
                stamp = incidentAtMs,
            ),
        )
    }

    /**
     * Thread-visibility re-fire of the profile self-heal:
     * returning to an already-open thread (resume, back from
     * another screen) asks again for each member's profile,
     * throttled per peer inside [requestMissingProfile].
     * The thread-open trigger alone ran once per ViewModel,
     * so a profile that changed (or whose repair send was
     * refused) while the thread sat open in the back stack
     * never re-asked until the thread was recreated.
     * Profile only — no probe, no fallback evaluation: a
     * resume is not a new intent to talk. Hub-only gating
     * is the caller's, like [onThreadOpened].
     */
    fun onThreadVisible(conversationId: Long) {
        scope.launch {
            val conversation =
                runCatching { conversationDao.findById(conversationId) }.getOrNull()
            val addresses = conversation?.let {
                PhoneAddress.list(it.addressesCsv).map { address -> address.raw }
            }.orEmpty()
            addresses.forEach { address ->
                runCatching { requestMissingProfile(conversationId, address) }
                    .onFailure {
                        Timber.w(it, "E2E: profile request on thread visible failed")
                    }
                announceProfile(address)
            }
        }
    }

    /**
     * Round 58 — group-thread probing (design §2.4): probes every
     * member of [addresses] through the same per-address core as a
     * 1:1 probe ([probeAddressDetailed]), so every gate applies per
     * member exactly as it does for 1:1 probes — the probe budget,
     * the discovery toggle, blocked/invalid-address gates, and the
     * already-ENCRYPTED skip (which still runs the round-48
     * media-capability announcement for that member). One probe per
     * member: the list is deduped by canonical address, and our own
     * number is excluded (the thread's addresses should not hold
     * it — see [E2eGroupStateProvider] — but the exclusion is the
     * guard if it ever does). Members are probed in list order,
     * serially under the probe mutex; one member's gate or send
     * failure never stops the others.
     */
    suspend fun probeGroupMembers(
        addresses: List<String>,
        now: Long = System.currentTimeMillis(),
    ) {
        val own = ownNumber()
        val subId = runCatching { settings.hydratedOrNull()?.sending?.defaultSubId }
            .getOrNull()
        addresses
            .distinctBy { it.canonicalPhone() }
            .filter { own == null || it.canonicalPhone() != own }
            .forEach { address ->
                probeAddressDetailed(
                    address,
                    subId,
                    now = now,
                    trigger = ProbeTrigger.GROUP_THREAD_OPEN,
                )
            }
    }

    /**
     * Our own number (canonical), from settings first, then the
     * SIM — the same order as [E2eGroupSessionManager.ownNumber].
     * Null when neither knows it: the exclusion in
     * [probeGroupMembers] then skips nothing, and the thread's
     * addresses are the members by construction.
     */
    private suspend fun ownNumber(): String? {
        val fromSettings = settings.hydratedOrNull()?.sending?.userMsisdn
            ?.takeIf { it.isNotBlank() }?.canonicalPhone()
        if (fromSettings != null) return fromSettings
        return simSelfNumber?.ownNumber(null)?.takeIf { it.isNotBlank() }?.canonicalPhone()
    }

    /**
     * Round 58 — the automatic fallback backstop (design §2.4):
     * resolves the conversation to its single 1:1 address and
     * evaluates the fallback gate ([E2eAutoFallback.maybeSend]).
     * Groups and missing conversations are skipped silently (the
     * fallback is 1:1 only), and a null [autoFallback] — the
     * hand-constructed tests — skips the check entirely.
     */
    private suspend fun checkAutoFallback(conversationId: Long) {
        val fallback = autoFallback ?: return
        val conversation = conversationDao.findById(conversationId) ?: return
        val address = PhoneAddress.list(conversation.addressesCsv).map { it.raw }.singleOrNull()
            ?: return
        fallback.maybeSend(address)
    }

    /**
     * Round 58 — the group form of [checkAutoFallback]: evaluates
     * the fallback gate per member address. The fallback's evidence
     * and stall are per peer, so a stalled group-member handshake
     * is rescued exactly like a 1:1 one. Our own number, if
     * present, skips harmlessly (no peer row, no evidence — the
     * gate refuses it); a null [autoFallback] skips the check
     * entirely.
     */
    private suspend fun checkAutoFallbackForGroup(addresses: List<String>) {
        val fallback = autoFallback ?: return
        addresses.forEach { address -> fallback.maybeSend(address) }
    }

    /**
     * Send-path trigger (design §2.4): covers sends that never opened
     * the thread (notification reply, desktop, scheduled). Called by
     * the send hook when the peer is not ENCRYPTED; non-suspend.
     */
    fun probeForSend(address: String, subId: Int?) {
        scope.launch {
            runCatching { probeAddress(address, subId, trigger = ProbeTrigger.SEND) }
                .onFailure { Timber.w(it, "E2E: probe on send failed") }
        }
    }

    /**
     * Decrypt-failure re-probe (design §3.5): an undecryptable message
     * from a known contact usually means they reinstalled. Probes even
     * an ENCRYPTED peer, as a rescue: the discovery toggle and the
     * probe budget do not gate it (see the class KDoc), only the
     * rescue throttle does.
     */
    /**
     * In-process rescue coalescing (2026-12-17): canonical peer
     * to the last rescue attempt that sent or was refused as
     * too soon. A burst of undecryptable sets — dozens in one
     * repair pass — used to launch one coroutine and one
     * error-log entry per set; now repeats inside
     * [RESCUE_MIN_INTERVAL_MS] return silently before any
     * work. The persisted gate in [gateFor] (the peer row's
     * last-probe time) is the bound that survives restarts;
     * this map only stops the in-process flood. A carrier
     * block does NOT stamp the map, so the rescue can still
     * fire once the block lifts.
     */
    private val lastRescueAttemptAt = java.util.concurrent.ConcurrentHashMap<String, Long>()

    fun reprobeAfterDecryptFailure(address: String, subId: Int?) {
        val key = address.canonicalPhone()
        val last = lastRescueAttemptAt[key]
        if (last != null &&
            System.currentTimeMillis() - last < RESCUE_MIN_INTERVAL_MS
        ) {
            return
        }
        scope.launch {
            runCatching {
                val result = probeAddressDetailed(
                    address,
                    subId,
                    allowEncrypted = true,
                    rescue = true,
                    trigger = ProbeTrigger.DECRYPT_FAILURE,
                )
                val coalesce = result is ProbeResult.Sent ||
                    (
                        result is ProbeResult.Gated &&
                            result.reason == ProbeGate.ProbeTooSoon
                        )
                if (coalesce) {
                    lastRescueAttemptAt[key] = System.currentTimeMillis()
                }
            }.onFailure { Timber.w(it, "E2E: re-probe after decrypt failure failed") }
        }
    }

    /**
     * Peer-left re-probe (round 41): a plain SMS text arrived from an
     * ENCRYPTED peer, so they lost Relay — the peer is already UNKNOWN
     * by the time this runs, and the re-probe resumes E2E if they
     * reinstall. Automatic recovery, not a manual retry: the budget
     * and the discovery toggle still apply (no `manual` bypass).
     */
    fun reprobeAfterPeerLeft(address: String, subId: Int?) {
        scope.launch {
            runCatching { probeAddress(address, subId, trigger = ProbeTrigger.PEER_LEFT) }
                .onFailure { Timber.w(it, "E2E: re-probe after peer left failed") }
        }
    }

    /**
     * Evidence probe (invite link / first-text marker): the
     * incoming text itself proves the sender runs Relay, so — like
     * the decrypt-failure rescue — neither the discovery toggle nor
     * the probe budget gates it, and it carries the manual wire
     * flag so the receiver's one-bundle-per-day limit cannot block
     * the connection. The address, blocked, and already-ENCRYPTED
     * gates still apply, plus a one-per-day evidence throttle.
     * Data SMS only: evidence never sends a visible `RLYH:` text.
     * Suspend (the import worker and the live receiver both call
     * it in a coroutine); returns `true` when a probe went out.
     */
    suspend fun probeForEvidence(address: String, subId: Int?): Boolean =
        probeAddress(
            address,
            subId,
            trigger = ProbeTrigger.RELAY_EVIDENCE,
            evidence = true,
        )

    /**
     * One auto-probe-sweep probe: an ordinary automatic probe (the
     * discovery toggle and the 3-per-30-days budget gate it, data
     * SMS only), tagged with the sweep trigger for the error log.
     * Returns the detailed outcome so the sweep can stop on
     * [ProbeGate.DiscoveryOff] and move past per-peer refusals.
     */
    suspend fun probeForSweep(address: String, subId: Int?): ProbeResult =
        probeAddressDetailed(
            address,
            subId,
            trigger = ProbeTrigger.AUTO_PROBE_SWEEP,
        )

    /**
     * Manual retry (round 41, Details panel encryption-row tap): the
     * user asked to retry the key exchange now, so ONE probe goes out
     * immediately, bypassing the budget and the discovery toggle. The
     * other gates still apply (real number, not blocked, not already
     * ENCRYPTED). Fire-and-forget, like the other triggers.
     *
     * Round 42 — failures are recorded in the error log (see
     * [recordManualResult]): a tap that does nothing used to leave
     * no trace anywhere.
     */
    fun retryProbe(conversationId: Long) {
        manualRetry(conversationId, HandshakeChannel.DATA_SMS)
    }

    /**
     * Manual retry over regular SMS (round 45, Details panel "Send
     * via SMS"): the same one-probe-now shape as [retryProbe], but
     * the probe travels as a single `RLYH:` text instead of a data
     * SMS — for peers whose data SMS never arrive. Same gates
     * (manual lifts the budget and the discovery toggle only), same
     * budget accounting, same `e2e-manual-retry` failure recording.
     * Fire-and-forget, like the other triggers.
     */
    fun retryProbeViaSms(conversationId: Long) {
        manualRetry(conversationId, HandshakeChannel.TEXT_SMS)
    }

    /**
     * Shared fire-and-forget core of the two manual retries: runs
     * the detailed retry ([retryProbeDetailed]) and lets it record
     * every non-[ProbeResult.Sent] outcome in the error log (round
     * 42). A thrown error is recorded too, like before.
     */
    private fun manualRetry(conversationId: Long, channel: HandshakeChannel) {
        scope.launch {
            runCatching { retryProbeDetailed(conversationId, channel) }
                .onFailure { error ->
                    recorder.record(MANUAL_RETRY_TAG, error)
                    Timber.w(error, "E2E: manual probe retry failed")
                }
        }
    }

    /**
     * Suspend manual retry (desktop encryption-box update): the
     * same one-probe-now core as [manualRetry] — detailed core on
     * the chosen [channel], `e2e-manual-retry` recording on every
     * non-[ProbeResult.Sent] outcome — but the outcome is
     * RETURNED, so the caller can tell the user what happened:
     * the thread ViewModel shows a snackbar, and the desktop
     * `retry_e2e_probe` command answers `action_result` with the
     * mapped code. The fire-and-forget buttons route through here
     * too, so the recording lives in exactly one place.
     */
    suspend fun retryProbeDetailed(
        conversationId: Long,
        channel: HandshakeChannel = HandshakeChannel.DATA_SMS,
    ): ProbeResult {
        val result = probeConversationDetailed(conversationId, manual = true, channel = channel)
        recordManualResult(result)
        return result
    }

    /**
     * Records a manual retry that did not send (round 42). Success
     * records nothing — the state flip to PROBING is the signal —
     * and automatic probes never reach this (they use
     * [recordAutomaticResult] instead). Fixed messages only, no
     * addresses; the recorder's per-process dedupe collapses
     * repeated failed taps into one entry, which is all the
     * diagnosis needs.
     */
    private fun recordManualResult(result: ProbeResult) {
        when (result) {
            is ProbeResult.Sent -> Unit
            is ProbeResult.Gated -> recorder.recordEvent(
                MANUAL_RETRY_TAG,
                "Manual retry refused: ${result.reason.label}.",
            )
            ProbeResult.SendFailed -> recorder.recordEvent(
                MANUAL_RETRY_TAG,
                "Manual retry failed: the probe could not be sent.",
            )
        }
    }

    /**
     * Records a NON-manual probe outcome (round 57): every
     * automatic gate refusal under `e2e-probe-gated` (with the
     * gate reason, the trigger, and the address) and every
     * automatic send under `e2e-probe-sent` (with the attempt
     * count, the channel, the trigger, and the address). A failed
     * send records nothing here — the sender already recorded the
     * radio refusal under the kind's failure tag. Events are
     * never deduped, so each attempt leaves its own entry.
     * [address] is null only where no single address exists (a
     * missing conversation, or one that is not 1:1) — those
     * refusals record without one. Callers pass the result only
     * when `manual` is false: manual outcomes record under
     * `e2e-manual-retry` instead ([recordManualResult]) and must
     * never double-record.
     */
    private fun recordAutomaticResult(
        result: ProbeResult,
        trigger: ProbeTrigger?,
        channel: HandshakeChannel? = null,
        attempts: Int = 0,
        address: String? = null,
    ) {
        when (result) {
            is ProbeResult.Sent -> {
                val detail = listOfNotNull(
                    "attempt=$attempts",
                    channel?.let { "channel=${it.name}" },
                    trigger?.let { "trigger=${it.label}" },
                    "budget exhausted".takeIf { result.budgetExhausted },
                ).joinToString(", ")
                val to = address?.let { " to $it" } ?: ""
                recorder.recordEvent(AUTO_SENT_TAG, "Automatic probe sent$to ($detail).")
            }
            is ProbeResult.Gated -> {
                // 2026-12-17 — a too-soon refusal is the throttle
                // working, not a failure: recording every one
                // flooded the error log with dozens of identical
                // entries per repair pass and buried real
                // failures. The sent probe is already logged.
                // 2026-12-29 — discovery off is the user's own
                // setting working as chosen (Kristin): every
                // thread open/send logged a refusal, which is
                // noise, not diagnosis. Log nothing for it.
                if (result.reason == ProbeGate.ProbeTooSoon ||
                    result.reason == ProbeGate.DiscoveryOff
                ) {
                    return
                }
                val triggerText = trigger?.let { " (trigger=${it.label})" } ?: ""
                val forAddress = address?.let { " for $it" } ?: ""
                recorder.recordEvent(
                    AUTO_GATED_TAG,
                    "Automatic probe refused$forAddress: ${result.reason.label}$triggerText.",
                )
            }
            ProbeResult.SendFailed -> Unit
        }
    }

    /**
     * Probes the single address of a conversation, if probeable.
     * Returns `true` when a probe data SMS went out. [manual] lifts
     * the budget and discovery-toggle gates for an explicit user
     * retry (round 41).
     */
    suspend fun probeConversation(
        conversationId: Long,
        now: Long = System.currentTimeMillis(),
        manual: Boolean = false,
        trigger: ProbeTrigger? = null,
    ): Boolean =
        probeConversationDetailed(conversationId, now, manual, trigger = trigger) is ProbeResult.Sent

    /**
     * Detailed core of [probeConversation]: resolves the conversation
     * to its single address, then probes it. [ProbeResult.Gated] with
     * [ProbeGate.NoConversation] / [ProbeGate.NotOneToOne] when the
     * conversation is missing or not 1:1. [channel] picks the
     * transport (round 45): data SMS by default, regular SMS for the
     * "Send via SMS" manual retry. [trigger] names the automatic
     * entry point for the error log (round 57); manual callers
     * leave it null and record under `e2e-manual-retry` instead.
     */
    suspend fun probeConversationDetailed(
        conversationId: Long,
        now: Long = System.currentTimeMillis(),
        manual: Boolean = false,
        channel: HandshakeChannel = HandshakeChannel.DATA_SMS,
        trigger: ProbeTrigger? = null,
    ): ProbeResult {
        val conversation = conversationDao.findById(conversationId)
        if (conversation == null) {
            val result = ProbeResult.Gated(ProbeGate.NoConversation)
            if (!manual) recordAutomaticResult(result, trigger)
            return result
        }
        val addresses = PhoneAddress.list(conversation.addressesCsv).map { it.raw }
        if (addresses.size != 1) {
            val result = ProbeResult.Gated(ProbeGate.NotOneToOne)
            if (!manual) recordAutomaticResult(result, trigger)
            return result
        }
        val address = addresses.first()
        // The probe leaves on the same subscription the thread's sends
        // use (design §11.1): the default SMS subscription from
        // settings, `null` (system default) when unreadable.
        val subId = runCatching { settings.hydratedOrNull()?.sending?.defaultSubId }
            .getOrNull()
        return probeAddressDetailed(
            address,
            subId,
            // A manual Retry on an ENCRYPTED-but-broken peer
            // is exactly the decrypt-failure case (2026-12-17):
            // the already-encrypted gate must not refuse it.
            allowEncrypted = manual,
            now = now,
            manual = manual,
            channel = channel,
            trigger = trigger,
        )
    }

    /**
     * Probes one address, if probeable. Returns `true` when a probe data
     * SMS went out. [allowEncrypted] lifts the ENCRYPTED exclusion for
     * the decrypt-failure re-probe only. [manual] lifts the budget and
     * discovery-toggle gates for an explicit user retry (round 41);
     * [rescue] lifts the same gates for the decrypt-failure re-probe
     * (the undecryptable message is the evidence — see the class KDoc)
     * and marks the probe manual on the wire; the address, blocked,
     * ENCRYPTED, and rescue-throttle gates still apply.
     */
    suspend fun probeAddress(
        address: String,
        subId: Int?,
        allowEncrypted: Boolean = false,
        manual: Boolean = false,
        now: Long = System.currentTimeMillis(),
        trigger: ProbeTrigger? = null,
        rescue: Boolean = false,
        evidence: Boolean = false,
    ): Boolean = probeAddressDetailed(
        address,
        subId,
        allowEncrypted,
        manual,
        now,
        trigger = trigger,
        rescue = rescue,
        evidence = evidence,
    ) is ProbeResult.Sent

    /**
     * Detailed core of [probeAddress]: the same probe, with the
     * outcome instead of a Boolean. The manual path ([retryProbe],
     * [retryProbeViaSms]) records the non-[ProbeResult.Sent]
     * outcomes in the error log; the automatic triggers record
     * their gated and sent outcomes too (round 57 — see
     * [recordAutomaticResult]), with the [trigger] naming the
     * entry point. [channel] picks the transport (round 45):
     * data SMS by default, regular SMS for the "Send via SMS"
     * manual retry — the gates, the budget accounting, and the
     * round-44 PROBING rule are identical on both channels.
     */
    suspend fun probeAddressDetailed(
        address: String,
        subId: Int?,
        allowEncrypted: Boolean = false,
        manual: Boolean = false,
        now: Long = System.currentTimeMillis(),
        channel: HandshakeChannel = HandshakeChannel.DATA_SMS,
        trigger: ProbeTrigger? = null,
        rescue: Boolean = false,
        evidence: Boolean = false,
    ): ProbeResult = probeMutex.withLock {
        val state = peers.state(address)
        val gate = gateFor(address, state, allowEncrypted, manual, rescue, evidence, now)
        if (gate != null) {
            // Round 48 — an ENCRYPTED peer refuses the probe, but
            // the trigger is still a contact point: send our
            // media-capability declaration when we have not
            // announced to them yet (one-shot per peer — the
            // announced flag makes a repeat trigger a no-op).
            // Best-effort and never throws; the probe result is
            // unchanged. Manual retries never announce (see the
            // class KDoc).
            if (gate == ProbeGate.AlreadyEncrypted && !manual) {
                mediaCapability.announceIfNeeded(address, subId, now)
            }
            val result = ProbeResult.Gated(gate)
            if (!manual) recordAutomaticResult(result, trigger, address = address)
            return@withLock result
        }
        // Lazy account creation: the first probe sent (or received) is
        // the first E2E use, and the identity is created here — users
        // who never use E2E pay nothing (design §4.1).
        val keys = accountManager.get().ensureAccount()
        // Round 47 — a manual probe carries the manual flag, so the
        // receiver bypasses its bundle rate limit for it. The
        // decrypt-failure rescue carries it too: the peer already
        // answered a probe within the day in exactly the desync
        // case, and a rate-limited bundle would dead-end healing
        // for a day (the automatic fallback's justification).
        // Other automatic probes are never marked manual.
        val probe = E2eHandshake.encodeProbe(
            keys.curve25519,
            keys.ed25519,
            manual = manual || rescue || evidence,
        )
        val sent = when (channel) {
            HandshakeChannel.DATA_SMS -> dataSmsSender.sendDataMessage(
                address = address,
                subId = subId,
                port = E2eHandshake.E2E_DATA_SMS_PORT,
                data = probe,
            )
            HandshakeChannel.TEXT_SMS -> dataSmsSender.sendTextMessage(
                address = address,
                subId = subId,
                text = E2eHandshakeSms.encode(probe),
            )
        }
        // A failed send must not consume budget: record only after the
        // radio accepted the probe. No probe-manager event here:
        // the sender already recorded the radio refusal under the
        // kind's failure tag.
        if (!sent) return@withLock ProbeResult.SendFailed
        peers.recordProbeSent(address, now)
        // One automatic rescue per incident (2026-12-17,
        // Kristin): a sent rescue stamps the persisted
        // incident marker; gateFor refuses every later
        // automatic rescue for this peer until the incident
        // clears (session healed / placeholders recovered)
        // or the user taps Retry. No daily repeats.
        if (rescue) {
            clock.put(
                AutomaticSignalClock.RESCUE_INCIDENT_PREFIX + address.canonicalPhone(),
                AutomaticSignalClock.Entry(now),
            )
        }
        if (manual) {
            clock.put(
                AutomaticSignalClock.MANUAL_RETRY_PREFIX + address.canonicalPhone(),
                AutomaticSignalClock.Entry(now),
            )
            // A manual Retry resets the incident: if it does
            // not heal and a fresh failure arrives, one new
            // automatic rescue is allowed.
            clock.remove(AutomaticSignalClock.RESCUE_INCIDENT_PREFIX + address.canonicalPhone())
        }
        // The 3rd unanswered attempt exhausts the budget: the peer
        // becomes NOT_RELAY until the window elapses (state machine
        // `onProbeSent`). Re-read: the repository owns the counting.
        // Round 44 — automatic probes only: a manual retry leaves
        // the peer PROBING, so the panel shows "Checking if…" while
        // the probe the user just asked for is in flight (flipping
        // to NOT_RELAY here made the Retry tap feel broken — the box
        // flashed PROBING then flopped back). The manual retry still
        // consumes budget (recordProbeSent bumped the attempts
        // above); only the immediate state flip is skipped, and the
        // NOT_RELAY conclusion still applies to automatic probes.
        val peerAfterSend = peers.getPeer(address)
        val attempts = peerAfterSend?.probeAttempts ?: 0
        // Desktop encryption-box update — the send that spends
        // the last budget slot: automatic checks for this contact
        // are paused until the window elapses, and the caller
        // (phone snackbar, desktop dialog) tells the user about
        // the reset. The flag rides on the result for manual AND
        // automatic sends; automatic callers ignore it.
        val budgetExhausted = attempts >= E2ePeerRepository.MAX_PROBE_ATTEMPTS
        // A rescue probe never flips the peer to NOT_RELAY: the peer
        // provably runs Relay (it sent the undecryptable message),
        // and the ENCRYPTED state is preserved while rescue flies.
        // An evidence probe likewise: the invite/marker proved
        // Relay, so exhausting the budget must not conclude
        // NOT_RELAY.
        val provenRelay = manual || rescue || evidence
        if (!provenRelay && budgetExhausted) {
            peers.setState(address, StoredPeerState.NOT_RELAY, now)
        }
        // Round 60 — arm the automatic fallback's 10-second check
        // on every probe send, not only on bundle receipt: the
        // worker re-checks the evidence gate at run time, so arming
        // is safe, and a stalled handshake that HAS evidence is
        // rescued ~10 seconds after OUR probe instead of waiting
        // for a bundle that may never arrive. Best-effort: a
        // scheduling failure must not fail a probe that already
        // went out (the thread-open backstop covers a lost arm).
        runCatching { autoFallback?.schedule(address) }
            .onFailure { Timber.w(it, "E2E: fallback arm failed") }
        Timber.i("E2E: probe sent (state=%s, attempts=%d)", state, attempts)
        val result = ProbeResult.Sent(budgetExhausted = budgetExhausted)
        if (!manual) {
            recordAutomaticResult(result, trigger, channel, attempts, address = address)
        }
        result
    }

    /**
     * Eligibility + state + budget, in one place (see the class KDoc):
     * the gate refusing this probe, or null when it may go out.
     * Round 41 — a manual retry is explicit consent for this one
     * probe: the budget and the discovery toggle do not apply.
     * Round 40 — the discovery toggle (Encryption settings, default
     * OFF since round 63, opt-in): OFF stops outbound probes. An
     * unreadable store fails CLOSED: the default is OFF, and a cold
     * process must not silently start probing — the probe shows up
     * as a garbled text on an iPhone. The decrypt-failure rescue is
     * the one exception: its peer is proven Relay by the
     * undecryptable message itself, so discovery and budget do not
     * apply — only the rescue throttle does.
     */
    private suspend fun gateFor(
        address: String,
        state: StoredPeerState,
        allowEncrypted: Boolean,
        manual: Boolean,
        rescue: Boolean,
        evidence: Boolean,
        now: Long,
    ): ProbeGate? {
        // The settings read happens only after the address, blocked
        // and ENCRYPTED gates pass (and never for a manual retry):
        // a settings read must not precede a cheap refusal.
        val lastProbeAt = if (rescue || evidence) {
            peers.getPeer(address)?.lastProbeAt
        } else {
            null
        }
        return when {
            !E2eProbePolicy.isProbeableAddress(address) -> ProbeGate.InvalidAddress
            blockedRepo.isBlocked(address) -> ProbeGate.Blocked
            state == StoredPeerState.ENCRYPTED && !allowEncrypted ->
                ProbeGate.AlreadyEncrypted
            manual && clock.get(AutomaticSignalClock.MANUAL_RETRY_PREFIX + address.canonicalPhone())
                ?.let { now - it.atMs < MANUAL_RETRY_COOLDOWN_MS } == true ->
                ProbeGate.ProbeTooSoon
            manual -> null
            // Carrier blocking (2026-12-11): every automatic
            // probe — thread-open, send, rescue, evidence,
            // sweep — pauses while the carrier blocks this
            // address. Placed after the manual lift: an explicit
            // Retry tap is the user's call.
            carrierBlockStore?.isAutomaticBlocked(now) == true ->
                ProbeGate.CarrierBlocked
            // One automatic rescue per incident, persisted:
            // the marker, not a clock, is the bound — a
            // still-broken session never earns a daily probe.
            rescue && clock.get(AutomaticSignalClock.RESCUE_INCIDENT_PREFIX + address.canonicalPhone()) != null ->
                ProbeGate.ProbeTooSoon
            rescue && lastProbeAt != null &&
                now - lastProbeAt < RESCUE_RECENT_PROBE_SPACING_MS ->
                ProbeGate.ProbeTooSoon
            rescue -> null
            // Evidence (invite link / first-text marker) proves
            // Relay like the rescue does: discovery and budget do
            // not gate it, only the one-per-day evidence throttle.
            evidence && lastProbeAt != null &&
                now - lastProbeAt < EVIDENCE_MIN_INTERVAL_MS ->
                ProbeGate.ProbeTooSoon
            evidence -> null
            settings.hydratedOrNull()?.sending?.carrierSafeMode == true ->
                ProbeGate.CarrierBlocked
            !(settings.hydratedOrNull()?.encryption?.autoDiscoverRelayContacts ?: false) ->
                ProbeGate.DiscoveryOff
            else -> peers.canProbeReason(address, now)
        }
    }
}
