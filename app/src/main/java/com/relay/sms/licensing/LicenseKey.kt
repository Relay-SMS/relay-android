/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.licensing

import com.relay.sms.domain.licensing.TIER_CLOUD
import com.relay.sms.domain.licensing.TIER_PRO
import org.bouncycastle.crypto.params.Ed25519PublicKeyParameters
import org.bouncycastle.crypto.signers.Ed25519Signer
import java.util.Base64

/**
 * Signed offline license keys — the verification half only.
 *
 * A key is `RELAY1.<payload>.<signature>`, both parts base64url without
 * padding. The payload is a small JSON object, e.g.
 * `{"v":1,"tier":"pro","exp":1893456000000,"sub":"…"}` (`exp` omitted for
 * a lifetime license; `sub` is the backend's opaque subscription id). The
 * signature is Ed25519 over the ASCII bytes of `RELAY1.<payload>`, made
 * with a private key that lives only on the licensing backend (the
 * Stripe-driven issuer, not built yet). The app embeds only the public
 * key, so a key cannot be forged from anything in this repo or in the
 * APK — there is deliberately no shared secret and no hardcoded valid
 * key.
 *
 * [LICENSE_PUBLIC_KEY_BASE64] is EMPTY until the backend keypair exists.
 * While it is empty every key is refused with
 * [LicenseKeyResult.VerificationUnavailable] — the license screen says
 * activation is not available yet instead of pretending a key is wrong.
 * Shipping the real public key is a one-line change here (and the mirror
 * constant on desktop); keys issued before that cannot exist, because
 * only the backend can sign them.
 */
object LicenseKey {

    /** Base64 (standard, padded) of the 32-byte Ed25519 public key. */
    const val LICENSE_PUBLIC_KEY_BASE64: String = ""

    private const val PREFIX = "RELAY1"
    private const val PUBLIC_KEY_BYTES = 32
    private const val SIGNATURE_BYTES = 64

    /** The claims inside a verified key. */
    data class Claims(
        val tier: String,
        val expiresAtMs: Long?,
        val subject: String?,
    )

    /** Why a key was accepted or refused. */
    sealed interface Result {
        data class Valid(val claims: Claims) : Result

        /** No backend public key is embedded yet — nothing can verify. */
        data object VerificationUnavailable : Result

        /** Not shaped like a Relay license key at all. */
        data object Malformed : Result

        /** Well-formed, but the signature does not check out. */
        data object BadSignature : Result

        /** Signature fine, but the tier claim is not one we sell. */
        data object UnknownTier : Result
    }

    /**
     * Pulls a license key out of scanned QR text. The site encodes
     * the bare key, but a QR wrapping it in a URL or a sentence
     * still scans: the first key-shaped token wins. Both key shapes
     * are recognised — the signed offline `RELAY1.…` key this file
     * verifies and the website-issued `RLY-XXXX-…` key — so the
     * scanner can fill the field either way and activation decides.
     * Null when the code holds no Relay key at all.
     */
    fun extractFromQrText(text: String): String? =
        QR_KEY_REGEX.find(text)?.value

    private val QR_KEY_REGEX = Regex(
        "RELAY1\\.[A-Za-z0-9_-]+\\.[A-Za-z0-9_-]+" +
            "|RLY-[A-Z0-9]{4}-[A-Z0-9]{4}-[A-Z0-9]{4}-[A-Z0-9]{4}",
    )

    /**
     * Verifies [key] against [publicKeyBase64] (the embedded key by
     * default; injectable so tests can sign with a throwaway keypair —
     * a test keypair is never shipped). Expiry is NOT checked here: an
     * expired-but-genuine key still verifies, and the entitlement
     * evaluation decides it grants nothing, so the UI can say "expired"
     * rather than "invalid".
     */
    fun verify(
        key: String,
        publicKeyBase64: String = LICENSE_PUBLIC_KEY_BASE64,
    ): Result {
        val publicKey = decodePublicKey(publicKeyBase64)
        val parts = key.trim().split(".")
        val payloadBytes = parts.getOrNull(1)?.let(::decodeBase64Url)
        val signature = parts.getOrNull(2)?.let(::decodeBase64Url)
        val wellFormed = parts.size == 3 && parts[0] == PREFIX &&
            payloadBytes != null && signature?.size == SIGNATURE_BYTES
        return when {
            publicKey == null -> Result.VerificationUnavailable
            !wellFormed -> Result.Malformed
            !verifyEd25519(
                publicKey,
                "$PREFIX.${parts[1]}".toByteArray(Charsets.US_ASCII),
                signature!!,
            ) -> Result.BadSignature
            else -> when (val claims = parseClaims(payloadBytes!!)) {
                null -> Result.Malformed
                else -> if (claims.tier == TIER_PRO || claims.tier == TIER_CLOUD) {
                    Result.Valid(claims)
                } else {
                    Result.UnknownTier
                }
            }
        }
    }

    private fun decodePublicKey(base64: String): ByteArray? {
        if (base64.isBlank()) return null
        val bytes = runCatching { Base64.getDecoder().decode(base64) }.getOrNull()
        return bytes?.takeIf { it.size == PUBLIC_KEY_BYTES }
    }

    private fun decodeBase64Url(value: String): ByteArray? =
        runCatching { Base64.getUrlDecoder().decode(value) }.getOrNull()

    /**
     * Ed25519 verification via BouncyCastle's lightweight API — the same
     * choice as `sync/Ed25519.kt` (the platform's EdDSA needs API 33,
     * minSdk is 26). Any malformed input is simply false.
     */
    private fun verifyEd25519(
        publicKey: ByteArray,
        message: ByteArray,
        signature: ByteArray,
    ): Boolean = runCatching {
        val signer = Ed25519Signer()
        signer.init(false, Ed25519PublicKeyParameters(publicKey))
        signer.update(message, 0, message.size)
        signer.verifySignature(signature)
    }.getOrDefault(false)

    /**
     * Reads the payload claims without a JSON dependency on the exact
     * shape: the backend emits flat JSON, so three anchored extractions
     * are enough and anything else is malformed. `v` must be 1.
     */
    private fun parseClaims(payloadBytes: ByteArray): Claims? {
        val json = runCatching { String(payloadBytes, Charsets.UTF_8) }.getOrNull()
            ?: return null
        val version = Regex(""""v"\s*:\s*(\d+)""").find(json)
            ?.groupValues?.get(1)?.toIntOrNull()
        if (version != 1) return null
        val tier = Regex(""""tier"\s*:\s*"([a-z]+)"""").find(json)
            ?.groupValues?.get(1) ?: return null
        val expires = Regex(""""exp"\s*:\s*(\d+)""").find(json)
            ?.groupValues?.get(1)?.toLongOrNull()
        val subject = Regex(""""sub"\s*:\s*"([^"]*)"""").find(json)
            ?.groupValues?.get(1)
        return Claims(tier = tier, expiresAtMs = expires, subject = subject)
    }
}
