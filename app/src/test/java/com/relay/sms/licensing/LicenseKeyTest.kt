/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.licensing

import com.google.common.truth.Truth.assertThat
import org.bouncycastle.crypto.generators.Ed25519KeyPairGenerator
import org.bouncycastle.crypto.params.Ed25519KeyGenerationParameters
import org.bouncycastle.crypto.params.Ed25519PrivateKeyParameters
import org.bouncycastle.crypto.params.Ed25519PublicKeyParameters
import org.bouncycastle.crypto.signers.Ed25519Signer
import org.junit.jupiter.api.Test
import java.security.SecureRandom
import java.util.Base64

/**
 * Barebones licensing — signed offline keys. A throwaway keypair stands
 * in for the backend issuer (never shipped); the embedded kid-1 public
 * key is Kristin's real backend key, so a throwaway-signed key must
 * refuse as a bad signature under the default verifier, and nothing in
 * the app can mint a valid key.
 */
class LicenseKeyTest {

    private val keyPair = Ed25519KeyPairGenerator().apply {
        init(Ed25519KeyGenerationParameters(SecureRandom()))
    }.generateKeyPair()
    private val privateKey = keyPair.private as Ed25519PrivateKeyParameters
    private val publicKeyBase64: String = Base64.getEncoder()
        .encodeToString((keyPair.public as Ed25519PublicKeyParameters).encoded)

    private fun mint(payloadJson: String): String {
        val payload = Base64.getUrlEncoder().withoutPadding()
            .encodeToString(payloadJson.toByteArray(Charsets.UTF_8))
        val signed = "RELAY1.$payload".toByteArray(Charsets.US_ASCII)
        val signer = Ed25519Signer()
        signer.init(true, privateKey)
        signer.update(signed, 0, signed.size)
        val signature = Base64.getUrlEncoder().withoutPadding()
            .encodeToString(signer.generateSignature())
        return "RELAY1.$payload.$signature"
    }

    @Test
    fun `a correctly signed pro key verifies with its claims`() {
        val key = mint("""{"v":1,"tier":"pro","exp":1893456000000,"sub":"sub_123"}""")
        val result = LicenseKey.verify(key, publicKeyBase64)
        assertThat(result).isInstanceOf(LicenseKey.Result.Valid::class.java)
        val claims = (result as LicenseKey.Result.Valid).claims
        assertThat(claims.tier).isEqualTo("pro")
        assertThat(claims.expiresAtMs).isEqualTo(1893456000000L)
        assertThat(claims.subject).isEqualTo("sub_123")
    }

    @Test
    fun `a lifetime cloud key verifies without expiry`() {
        val key = mint("""{"v":1,"tier":"cloud"}""")
        val result = LicenseKey.verify(key, publicKeyBase64)
        val claims = (result as LicenseKey.Result.Valid).claims
        assertThat(claims.tier).isEqualTo("cloud")
        assertThat(claims.expiresAtMs).isNull()
    }

    @Test
    fun `a tampered payload fails the signature`() {
        val key = mint("""{"v":1,"tier":"pro","exp":1000}""")
        val parts = key.split(".")
        val forgedPayload = Base64.getUrlEncoder().withoutPadding()
            .encodeToString("""{"v":1,"tier":"cloud"}""".toByteArray(Charsets.UTF_8))
        val forged = "RELAY1.$forgedPayload.${parts[2]}"
        assertThat(LicenseKey.verify(forged, publicKeyBase64))
            .isEqualTo(LicenseKey.Result.BadSignature)
    }

    @Test
    fun `a key signed by another keypair fails`() {
        val other = Ed25519KeyPairGenerator().apply {
            init(Ed25519KeyGenerationParameters(SecureRandom()))
        }.generateKeyPair()
        val otherPublic = Base64.getEncoder()
            .encodeToString((other.public as Ed25519PublicKeyParameters).encoded)
        val key = mint("""{"v":1,"tier":"pro"}""")
        assertThat(LicenseKey.verify(key, otherPublic))
            .isEqualTo(LicenseKey.Result.BadSignature)
    }

    @Test
    fun `malformed keys are refused as malformed`() {
        assertThat(LicenseKey.verify("hello", publicKeyBase64))
            .isEqualTo(LicenseKey.Result.Malformed)
        assertThat(LicenseKey.verify("RELAY1.@@@.@@@", publicKeyBase64))
            .isEqualTo(LicenseKey.Result.Malformed)
        assertThat(LicenseKey.verify("", publicKeyBase64))
            .isEqualTo(LicenseKey.Result.Malformed)
    }

    @Test
    fun `an unknown tier is refused even when signed`() {
        val key = mint("""{"v":1,"tier":"gold"}""")
        assertThat(LicenseKey.verify(key, publicKeyBase64))
            .isEqualTo(LicenseKey.Result.UnknownTier)
    }

    @Test
    fun `embedded kid-1 public key is present and throwaway keys fail`() {
        assertThat(LicenseKey.LICENSE_PUBLIC_KEY_BASE64)
            .isEqualTo("/YYi3aXJ4j5eqgVjFOrjSL8rmxneMmkcZyWqGhvlaIk=")
        assertThat(Base64.getDecoder().decode(LicenseKey.LICENSE_PUBLIC_KEY_BASE64))
            .hasLength(32)
        val key = mint("""{"v":1,"kid":1,"tier":"pro","gen":1}""")
        assertThat(LicenseKey.verify(key))
            .isEqualTo(LicenseKey.Result.BadSignature)
    }

    @Test
    fun `a scanned bare signed key is extracted as-is`() {
        val key = mint("""{"v":1,"tier":"pro"}""")
        assertThat(LicenseKey.extractFromQrText(key)).isEqualTo(key)
    }

    @Test
    fun `a scanned website key is extracted as-is`() {
        assertThat(LicenseKey.extractFromQrText("RLY-AB12-CD34-EF56-GH78"))
            .isEqualTo("RLY-AB12-CD34-EF56-GH78")
    }

    @Test
    fun `a key wrapped in a URL or sentence is still found`() {
        val key = mint("""{"v":1,"tier":"pro"}""")
        assertThat(
            LicenseKey.extractFromQrText("https://getrelaysms.com/activate?key=$key"),
        ).isEqualTo(key)
        assertThat(
            LicenseKey.extractFromQrText("Your Relay Pro key: RLY-AB12-CD34-EF56-GH78 — enjoy!"),
        ).isEqualTo("RLY-AB12-CD34-EF56-GH78")
    }

    @Test
    fun `a QR code with no Relay key extracts nothing`() {
        assertThat(LicenseKey.extractFromQrText("https://example.com/menu")).isNull()
        assertThat(LicenseKey.extractFromQrText("WIFI:T:WPA;S:home;P:secret;;")).isNull()
        assertThat(LicenseKey.extractFromQrText("")).isNull()
        assertThat(LicenseKey.extractFromQrText("RLY-short")).isNull()
    }
}
