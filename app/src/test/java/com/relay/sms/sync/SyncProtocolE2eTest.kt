/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.sync

import com.google.common.truth.Truth.assertThat
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Test

/**
 * Round 42 — the wire shapes of `e2e_safety_numbers`,
 * `e2e_notices`, `set_e2e_verified` and `retry_e2e_probe`, plus
 * the `address` echo on `action_result`. The phone is the source
 * of truth for the safety-number + notice sets; the desktop
 * replaces its own sets wholesale.
 */
class SyncProtocolE2eTest {

    @Test fun `e2e_safety_numbers encodes the full peer set`() {
        val encoded = SyncProtocol.encodeE2eSafetyNumbers(
            SyncProtocol.E2eSafetyNumbers(
                peers = listOf(
                    SyncedE2ePeer(
                        address = "+33612345678",
                        state = "encrypted",
                        safetyNumber = "12345 67890 12345 67890 12345 67890 " +
                            "12345 67890 12345 67890 12345 67890",
                        verified = true,
                    ),
                    SyncedE2ePeer(
                        address = "+33687654321",
                        state = "probing",
                        safetyNumber = null,
                        verified = false,
                    ),
                ),
            ),
        )
        val obj = Json.parseToJsonElement(encoded).jsonObject
        assertThat(obj["type"]?.jsonPrimitive?.content).isEqualTo("e2e_safety_numbers")
        val peers = obj["peers"]!!.jsonArray.map { it.jsonObject }
        assertThat(peers).hasSize(2)
        assertThat(peers[0]["address"]?.jsonPrimitive?.content).isEqualTo("+33612345678")
        assertThat(peers[0]["state"]?.jsonPrimitive?.content).isEqualTo("encrypted")
        assertThat(peers[0]["safety_number"]?.jsonPrimitive?.content).startsWith("12345 67890")
        assertThat(peers[0]["verified"]?.jsonPrimitive?.content).isEqualTo("true")
        // A peer without keys carries no number: nulls are omitted
        // on encode (the protocol-wide convention), so the key is
        // absent — never an explicit null.
        assertThat(peers[1].containsKey("safety_number")).isFalse()
        assertThat(peers[1]["state"]?.jsonPrimitive?.content).isEqualTo("probing")
    }

    @Test fun `e2e_safety_numbers encodes an empty set`() {
        val encoded = SyncProtocol.encodeE2eSafetyNumbers(
            SyncProtocol.E2eSafetyNumbers(peers = emptyList()),
        )
        val obj = Json.parseToJsonElement(encoded).jsonObject
        assertThat(obj["type"]?.jsonPrimitive?.content).isEqualTo("e2e_safety_numbers")
        assertThat(obj["peers"]!!.jsonArray).isEmpty()
    }

    @Test fun `e2e_notices encodes notices with decimal-string ids`() {
        val encoded = SyncProtocol.encodeE2eNotices(
            SyncProtocol.E2eNotices(
                notices = listOf(
                    SyncedE2eNotice(
                        id = "12",
                        conversationId = "123",
                        kind = "activated",
                        date = 1_793_000_000_000L,
                    ),
                    SyncedE2eNotice(
                        id = "13",
                        conversationId = "123",
                        kind = "key_changed_verified",
                        date = 1_793_000_100_000L,
                    ),
                ),
            ),
        )
        val obj = Json.parseToJsonElement(encoded).jsonObject
        assertThat(obj["type"]?.jsonPrimitive?.content).isEqualTo("e2e_notices")
        val notices = obj["notices"]!!.jsonArray.map { it.jsonObject }
        assertThat(notices).hasSize(2)
        assertThat(notices[0]["id"]?.jsonPrimitive?.content).isEqualTo("12")
        assertThat(notices[0]["conversation_id"]?.jsonPrimitive?.content).isEqualTo("123")
        assertThat(notices[0]["kind"]?.jsonPrimitive?.content).isEqualTo("activated")
        assertThat(notices[0]["date"]?.jsonPrimitive?.content).isEqualTo("1793000000000")
        assertThat(notices[1]["kind"]?.jsonPrimitive?.content).isEqualTo("key_changed_verified")
    }

    @Test fun `e2e_notices encodes an empty set`() {
        val encoded = SyncProtocol.encodeE2eNotices(
            SyncProtocol.E2eNotices(notices = emptyList()),
        )
        val obj = Json.parseToJsonElement(encoded).jsonObject
        assertThat(obj["type"]?.jsonPrimitive?.content).isEqualTo("e2e_notices")
        assertThat(obj["notices"]!!.jsonArray).isEmpty()
    }

    @Test fun `set_e2e_verified parses`() {
        assertThat(SyncProtocol.parse("""{"type":"set_e2e_verified","address":"+33612345678","verified":true}"""))
            .isEqualTo(
                SyncProtocol.Parsed.SetE2eVerified(
                    SyncProtocol.SetE2eVerified(address = "+33612345678", verified = true),
                ),
            )
    }

    @Test fun `set_e2e_verified without verified is malformed`() {
        // Like `set_muted`'s `value`, the flag is required — a
        // missing flag is never a silent unverify.
        assertThat(SyncProtocol.parse("""{"type":"set_e2e_verified","address":"+33612345678"}"""))
            .isEqualTo(SyncProtocol.Parsed.Malformed)
    }

    @Test fun `set_e2e_verified without an address is malformed`() {
        assertThat(SyncProtocol.parse("""{"type":"set_e2e_verified","verified":true}"""))
            .isEqualTo(SyncProtocol.Parsed.Malformed)
    }

    @Test fun `retry_e2e_probe parses`() {
        assertThat(SyncProtocol.parse("""{"type":"retry_e2e_probe","address":"+33612345678"}"""))
            .isEqualTo(
                SyncProtocol.Parsed.RetryE2eProbe(
                    SyncProtocol.RetryE2eProbe(address = "+33612345678"),
                ),
            )
    }

    @Test fun `retry_e2e_probe without an address is malformed`() {
        assertThat(SyncProtocol.parse("""{"type":"retry_e2e_probe"}"""))
            .isEqualTo(SyncProtocol.Parsed.Malformed)
    }

    @Test fun `retry_e2e_probe parses the alternate method`() {
        assertThat(
            SyncProtocol.parse(
                """{"type":"retry_e2e_probe","address":"+33612345678","method":"alternate"}""",
            ),
        ).isEqualTo(
            SyncProtocol.Parsed.RetryE2eProbe(
                SyncProtocol.RetryE2eProbe(address = "+33612345678", method = "alternate"),
            ),
        )
    }

    @Test fun `retry_e2e_probe without a method defaults to null`() {
        val parsed = SyncProtocol.parse(
            """{"type":"retry_e2e_probe","address":"+33612345678"}""",
        ) as SyncProtocol.Parsed.RetryE2eProbe
        assertThat(parsed.value.method).isNull()
    }

    @Test fun `send_presence parses with viewing and timestamp`() {
        assertThat(
            SyncProtocol.parse(
                """{"type":"send_presence","conversation_id":"123","viewing":true,"t":1732800000000}""",
            ),
        ).isEqualTo(
            SyncProtocol.Parsed.SendPresence(
                SyncProtocol.SendPresence(
                    conversationId = "123",
                    viewing = true,
                    t = 1732800000000L,
                ),
            ),
        )
    }

    @Test fun `send_presence parses state and read claim`() {
        val parsed = SyncProtocol.parse(
            "{\"type\":\"send_presence\",\"conversation_id\":\"123\"," +
                "\"viewing\":true,\"t\":1732800000000,\"state\":\"scrolled\"," +
                "\"read_up_to\":1732799999000," +
                "\"e2e_message_id\":\"123e4567-e89b-12d3-a456-426614174000\"}",
        )
        assertThat(parsed).isEqualTo(
            SyncProtocol.Parsed.SendPresence(
                SyncProtocol.SendPresence(
                    "123",
                    true,
                    1732800000000L,
                    state = "scrolled",
                    readUpTo = 1732799999000L,
                    e2eMessageId = "123e4567-e89b-12d3-a456-426614174000",
                ),
            ),
        )
    }

    @Test fun `send_presence without a timestamp defaults to zero`() {
        val parsed = SyncProtocol.parse(
            """{"type":"send_presence","conversation_id":"123","viewing":false}""",
        ) as SyncProtocol.Parsed.SendPresence
        assertThat(parsed.value.t).isEqualTo(0L)
    }

    @Test fun `send_presence without viewing is malformed`() {
        assertThat(SyncProtocol.parse("""{"type":"send_presence","conversation_id":"123"}"""))
            .isEqualTo(SyncProtocol.Parsed.Malformed)
    }

    // -- Round 73: encryption_settings + set_encryption_setting --------

    @Test fun `encryption_settings encodes the four toggles`() {
        val encoded = SyncProtocol.encodeEncryptionSettings(
            SyncProtocol.EncryptionSettings(
                autoDiscover = false,
                typingIndicators = true,
                presenceIndicators = true,
                readReceipts = false,
            ),
        )
        val obj = Json.parseToJsonElement(encoded).jsonObject
        assertThat(obj["type"]?.jsonPrimitive?.content).isEqualTo("encryption_settings")
        assertThat(obj["auto_discover_relay_contacts"]?.jsonPrimitive?.content).isEqualTo("false")
        assertThat(obj["typing_indicators"]?.jsonPrimitive?.content).isEqualTo("true")
        assertThat(obj["presence_indicators"]?.jsonPrimitive?.content).isEqualTo("true")
        assertThat(obj["read_receipts"]?.jsonPrimitive?.content).isEqualTo("false")
    }

    @Test fun `set_encryption_setting parses`() {
        assertThat(
            SyncProtocol.parse(
                """{"type":"set_encryption_setting","setting":"read_receipts","value":false}""",
            ),
        ).isEqualTo(
            SyncProtocol.Parsed.SetEncryptionSetting(
                SyncProtocol.SetEncryptionSetting(setting = "read_receipts", value = false),
            ),
        )
    }

    @Test fun `set_encryption_setting without value is malformed`() {
        assertThat(
            SyncProtocol.parse(
                """{"type":"set_encryption_setting","setting":"read_receipts"}""",
            ),
        ).isEqualTo(SyncProtocol.Parsed.Malformed)
    }

    @Test fun `set_encryption_setting without setting is malformed`() {
        assertThat(SyncProtocol.parse("""{"type":"set_encryption_setting","value":true}"""))
            .isEqualTo(SyncProtocol.Parsed.Malformed)
    }

    @Test fun `encryption_settings carries HD and avatar fallback, defaults when absent`() {
        val encoded = SyncProtocol.encodeEncryptionSettings(
            SyncProtocol.EncryptionSettings(
                autoDiscover = false,
                typingIndicators = true,
                presenceIndicators = true,
                readReceipts = true,
                avatarSmsFallback = true,
                hdPhotosVideos = false,
                directExtras = false,
                smsFallbackExtras = true,
                plaintextSystemStorage = false,
            ),
        )
        val obj = Json.parseToJsonElement(encoded).jsonObject
        assertThat(obj["avatar_sms_fallback"]?.jsonPrimitive?.content)
            .isEqualTo("true")
        assertThat(obj["hd_photos_videos"]?.jsonPrimitive?.content)
            .isEqualTo("false")
        assertThat(obj["direct_extras"]?.jsonPrimitive?.content)
            .isEqualTo("false")
        assertThat(obj["sms_fallback_extras"]?.jsonPrimitive?.content)
            .isEqualTo("true")
        assertThat(obj["plaintext_system_storage"]?.jsonPrimitive?.content)
            .isEqualTo("false")
        // An older hub omits both: avatar off, HD on.
        val defaults = SyncProtocol.EncryptionSettings(
            autoDiscover = false,
            typingIndicators = true,
            presenceIndicators = true,
            readReceipts = true,
        )
        assertThat(defaults.avatarSmsFallback).isFalse()
        assertThat(defaults.hdPhotosVideos).isTrue()
        // An older hub omits both direct-extras toggles too:
        // direct on, SMS fallback off.
        assertThat(defaults.directExtras).isTrue()
        assertThat(defaults.smsFallbackExtras).isFalse()
        assertThat(defaults.plaintextSystemStorage).isTrue()
        assertThat(
            SyncProtocol.parse(
                """{"type":"set_encryption_setting","setting":"hd_photos_videos","value":false}""",
            ),
        ).isEqualTo(
            SyncProtocol.Parsed.SetEncryptionSetting(
                SyncProtocol.SetEncryptionSetting(
                    setting = "hd_photos_videos",
                    value = false,
                ),
            ),
        )
    }

    // -- Messaging diagnostics ----------------------------------------

    @Test fun `messaging_diagnostics encodes the hub counts`() {
        val encoded = SyncProtocol.encodeMessagingDiagnostics(
            SyncProtocol.MessagingDiagnostics(
                month = "2026-12",
                plainSegments = 300,
                userMessageSegments = 120,
                internalSegments = 46,
                internalPresenceSegments = 30,
                internalTypingSegments = 4,
                internalReadReceiptSegments = 3,
                internalProfileAvatarSegments = 2,
                internalHandshakeKeySegments = 5,
                internalMutationSegments = 1,
                internalOtherSegments = 1,
                mediaKeySegments = 6,
                mmsDispatched = 9,
                encryptedMessagesSent = 80,
                cycleStart = "2026-12-01",
                nextReset = "2027-01-01",
                resetDay = 1,
                repairRuns = 2,
                repairAttempted = 4,
                repairRecovered = 3,
                repairFailed = 1,
                repairSmsSegments = 0,
                directSetupSmsSegments = 2,
                directExtrasCarried = 40,
                directTextsCarried = 12,
                directConnectedMinutes = 17,
                fallbackExtrasSmsSegments = 1,
                fallbackExtrasSuppressed = 6,
                perAddressSegments = mapOf(
                    "5551234567" to 400L,
                    "5557654321" to 75L,
                ),
            ),
        )
        val obj = Json.parseToJsonElement(encoded).jsonObject
        assertThat(obj["type"]?.jsonPrimitive?.content)
            .isEqualTo("messaging_diagnostics")
        assertThat(obj["plain_segments"]?.jsonPrimitive?.content)
            .isEqualTo("300")
        assertThat(obj["user_message_segments"]?.jsonPrimitive?.content)
            .isEqualTo("120")
        assertThat(obj["internal_segments"]?.jsonPrimitive?.content)
            .isEqualTo("46")
        // The per-kind automatic breakdown rides along
        // (2026-12-16) and sums to the automatic total.
        assertThat(obj["internal_presence_segments"]?.jsonPrimitive?.content)
            .isEqualTo("30")
        assertThat(obj["internal_typing_segments"]?.jsonPrimitive?.content)
            .isEqualTo("4")
        assertThat(obj["internal_read_receipt_segments"]?.jsonPrimitive?.content)
            .isEqualTo("3")
        assertThat(obj["internal_profile_avatar_segments"]?.jsonPrimitive?.content)
            .isEqualTo("2")
        assertThat(obj["internal_handshake_key_segments"]?.jsonPrimitive?.content)
            .isEqualTo("5")
        assertThat(obj["internal_mutation_segments"]?.jsonPrimitive?.content)
            .isEqualTo("1")
        assertThat(obj["internal_other_segments"]?.jsonPrimitive?.content)
            .isEqualTo("1")
        assertThat(obj["reset_day"]?.jsonPrimitive?.content).isEqualTo("1")
        // Repair stats ride along for linked devices
        // (2026-12-17); repair SMS must stay 0.
        assertThat(obj["repair_runs"]?.jsonPrimitive?.content).isEqualTo("2")
        assertThat(obj["repair_attempted"]?.jsonPrimitive?.content).isEqualTo("4")
        assertThat(obj["repair_recovered"]?.jsonPrimitive?.content).isEqualTo("3")
        assertThat(obj["repair_failed"]?.jsonPrimitive?.content).isEqualTo("1")
        assertThat(obj["repair_sms_segments"]?.jsonPrimitive?.content).isEqualTo("0")
        // Direct-extras measurement rides along (2026-12-26).
        assertThat(obj["direct_setup_sms_segments"]?.jsonPrimitive?.content)
            .isEqualTo("2")
        assertThat(obj["direct_extras_carried"]?.jsonPrimitive?.content)
            .isEqualTo("40")
        assertThat(obj["direct_texts_carried"]?.jsonPrimitive?.content)
            .isEqualTo("12")
        assertThat(obj["direct_connected_minutes"]?.jsonPrimitive?.content)
            .isEqualTo("17")
        assertThat(obj["fallback_extras_sms_segments"]?.jsonPrimitive?.content)
            .isEqualTo("1")
        assertThat(obj["fallback_extras_suppressed"]?.jsonPrimitive?.content)
            .isEqualTo("6")
        // Per-address counts ride along for the linked
        // devices' thread header pill (canonical keys).
        val perAddress = obj["per_address"]?.jsonObject
        assertThat(perAddress?.get("5551234567")?.jsonPrimitive?.content)
            .isEqualTo("400")
        assertThat(perAddress?.get("5557654321")?.jsonPrimitive?.content)
            .isEqualTo("75")
    }

    @Test fun `messaging_diagnostics without per_address parses as null map`() {
        // A hub predating per-address counts: the frame still
        // parses, the map is null, and receivers hide the
        // thread pill instead of showing a made-up 0.
        val legacy = SyncProtocol.json.decodeFromString(
            SyncProtocol.MessagingDiagnostics.serializer(),
            "{\"month\":\"2026-12\",\"user_message_segments\":1," +
                "\"internal_segments\":2,\"media_key_segments\":0," +
                "\"mms_dispatched\":0,\"encrypted_messages_sent\":1," +
                "\"cycle_start\":\"2026-12-01\",\"next_reset\":\"2027-01-01\"," +
                "\"reset_day\":1}",
        )
        assertThat(legacy.perAddressSegments).isNull()
        // A hub predating direct texts reads as zero carried.
        assertThat(legacy.directTextsCarried).isEqualTo(0L)
        assertThat(legacy.isValid()).isTrue()
        // A negative per-address count is malformed.
        assertThat(
            legacy.copy(perAddressSegments = mapOf("5551234567" to -1L))
                .isValid(),
        ).isFalse()
    }

    @Test fun `diagnostics write-backs parse, bad reset day is malformed`() {
        assertThat(
            SyncProtocol.parse(
                """{"type":"request_messaging_diagnostics"}""",
            ),
        ).isInstanceOf(
            SyncProtocol.Parsed.RequestMessagingDiagnostics::class.java,
        )
        assertThat(
            SyncProtocol.parse(
                """{"type":"set_diagnostics_reset_day","reset_day":15}""",
            ),
        ).isEqualTo(
            SyncProtocol.Parsed.SetDiagnosticsResetDay(
                SyncProtocol.SetDiagnosticsResetDay(resetDay = 15),
            ),
        )
        assertThat(
            SyncProtocol.parse(
                """{"type":"set_diagnostics_reset_day","reset_day":32}""",
            ),
        ).isEqualTo(SyncProtocol.Parsed.Malformed)
        assertThat(
            SyncProtocol.parse(
                """{"type":"reset_messaging_diagnostics"}""",
            ),
        ).isInstanceOf(
            SyncProtocol.Parsed.ResetMessagingDiagnostics::class.java,
        )
    }

    // -- Display-settings sync: display_settings + set_display_setting --------

    @Test fun `display_settings encodes the three display values`() {
        val encoded = SyncProtocol.encodeDisplaySettings(
            SyncProtocol.DisplaySettings(
                showAvatars = false,
                showCategories = true,
                previewLines = 1,
                linkPreviewsEnabled = false,
            ),
        )
        val obj = Json.parseToJsonElement(encoded).jsonObject
        assertThat(obj["type"]?.jsonPrimitive?.content).isEqualTo("display_settings")
        assertThat(obj["show_avatars"]?.jsonPrimitive?.content).isEqualTo("false")
        assertThat(obj["show_categories"]?.jsonPrimitive?.content).isEqualTo("true")
        assertThat(obj["preview_lines"]?.jsonPrimitive?.content).isEqualTo("1")
        assertThat(obj["link_previews_enabled"]?.jsonPrimitive?.content).isEqualTo("false")
    }

    // -- Vault-PIN sync: vault_pin ------------------------------------

    @Test fun `vault_pin encodes the enabled gate with its verifier`() {
        val encoded = SyncProtocol.encodeVaultPin(
            SyncProtocol.VaultPin(
                enabled = true,
                verifier = SyncProtocol.VaultPinVerifier(
                    algorithm = "PBKDF2-HMAC-SHA512",
                    saltBase64 = "AAECAwQFBgcICQoLDA0ODw==",
                    hashBase64 = "ICEiIyQlJicoKSorLC0uLzAxMjM0NTY3ODk6Ozw9Pj8=",
                    iterations = 210_000,
                ),
            ),
        )
        val obj = Json.parseToJsonElement(encoded).jsonObject
        assertThat(obj["type"]?.jsonPrimitive?.content).isEqualTo("vault_pin")
        assertThat(obj["vault_pin_enabled"]?.jsonPrimitive?.content).isEqualTo("true")
        val verifier = obj["vault_pin_verifier"]?.jsonObject
        assertThat(verifier?.get("algorithm")?.jsonPrimitive?.content)
            .isEqualTo("PBKDF2-HMAC-SHA512")
        assertThat(verifier?.get("salt_base64")?.jsonPrimitive?.content)
            .isEqualTo("AAECAwQFBgcICQoLDA0ODw==")
        assertThat(verifier?.get("hash_base64")?.jsonPrimitive?.content)
            .isEqualTo("ICEiIyQlJicoKSorLC0uLzAxMjM0NTY3ODk6Ozw9Pj8=")
        assertThat(verifier?.get("iterations")?.jsonPrimitive?.content)
            .isEqualTo("210000")
    }

    @Test fun `vault_pin encodes the disabled gate with an explicit null verifier`() {
        val encoded = SyncProtocol.encodeVaultPin(
            SyncProtocol.VaultPin(enabled = false, verifier = null),
        )
        val obj = Json.parseToJsonElement(encoded).jsonObject
        assertThat(obj["type"]?.jsonPrimitive?.content).isEqualTo("vault_pin")
        assertThat(obj["vault_pin_enabled"]?.jsonPrimitive?.content).isEqualTo("false")
        assertThat(obj.containsKey("vault_pin_verifier")).isTrue()
        assertThat(obj["vault_pin_verifier"]?.jsonPrimitive?.content).isEqualTo("null")
    }

    @Test fun `set_display_setting parses a toggle`() {
        assertThat(
            SyncProtocol.parse(
                """{"type":"set_display_setting","setting":"show_avatars","value":false}""",
            ),
        ).isEqualTo(
            SyncProtocol.Parsed.SetDisplaySetting(
                SyncProtocol.SetDisplaySetting.forToggle("show_avatars", false),
            ),
        )
    }

    @Test fun `set_display_setting parses preview_lines`() {
        assertThat(
            SyncProtocol.parse(
                """{"type":"set_display_setting","setting":"preview_lines","value":1}""",
            ),
        ).isEqualTo(
            SyncProtocol.Parsed.SetDisplaySetting(
                SyncProtocol.SetDisplaySetting.forPreviewLines(1),
            ),
        )
    }

    @Test fun `set_display_setting without value is malformed`() {
        assertThat(
            SyncProtocol.parse("""{"type":"set_display_setting","setting":"show_avatars"}"""),
        ).isEqualTo(SyncProtocol.Parsed.Malformed)
    }

    @Test fun `set_display_setting without setting is malformed`() {
        assertThat(SyncProtocol.parse("""{"type":"set_display_setting","value":true}"""))
            .isEqualTo(SyncProtocol.Parsed.Malformed)
    }

    @Test fun `set_display_setting with a boolean for preview_lines is malformed`() {
        assertThat(
            SyncProtocol.parse(
                """{"type":"set_display_setting","setting":"preview_lines","value":true}""",
            ),
        ).isEqualTo(SyncProtocol.Parsed.Malformed)
    }

    @Test fun `set_display_setting with a number for a toggle is malformed`() {
        assertThat(
            SyncProtocol.parse(
                """{"type":"set_display_setting","setting":"show_categories","value":2}""",
            ),
        ).isEqualTo(SyncProtocol.Parsed.Malformed)
    }

    @Test fun `set_display_setting with preview_lines outside 1 or 2 is malformed`() {
        assertThat(
            SyncProtocol.parse(
                """{"type":"set_display_setting","setting":"preview_lines","value":3}""",
            ),
        ).isEqualTo(SyncProtocol.Parsed.Malformed)
    }

    @Test fun `set_display_setting with an unknown setting parses for the handler to refuse`() {
        assertThat(
            SyncProtocol.parse(
                """{"type":"set_display_setting","setting":"carrier_pigeon","value":true}""",
            ),
        ).isEqualTo(
            SyncProtocol.Parsed.SetDisplaySetting(
                SyncProtocol.SetDisplaySetting.forToggle("carrier_pigeon", true),
            ),
        )
    }

    @Test fun `action_result carries budget_exhausted only when set`() {
        val withFlag = Json.parseToJsonElement(
            SyncProtocol.encodeActionResult(
                SyncProtocol.ActionResult(
                    action = "retry_e2e_probe",
                    address = "+33612345678",
                    ok = true,
                    budgetExhausted = true,
                ),
            ),
        ).jsonObject
        assertThat(withFlag["budget_exhausted"]?.jsonPrimitive?.content).isEqualTo("true")

        val withoutFlag = Json.parseToJsonElement(
            SyncProtocol.encodeActionResult(
                SyncProtocol.ActionResult(
                    action = "retry_e2e_probe",
                    address = "+33612345678",
                    ok = true,
                ),
            ),
        ).jsonObject
        assertThat(withoutFlag.containsKey("budget_exhausted")).isFalse()
    }

    @Test fun `action_result echoes the address for the E2E commands`() {
        val encoded = SyncProtocol.encodeActionResult(
            SyncProtocol.ActionResult(
                action = "set_e2e_verified",
                address = "+33612345678",
                ok = true,
            ),
        )
        val obj = Json.parseToJsonElement(encoded).jsonObject
        assertThat(obj["type"]?.jsonPrimitive?.content).isEqualTo("action_result")
        assertThat(obj["action"]?.jsonPrimitive?.content).isEqualTo("set_e2e_verified")
        assertThat(obj["address"]?.jsonPrimitive?.content).isEqualTo("+33612345678")
        assertThat(obj["ok"]?.jsonPrimitive?.content).isEqualTo("true")
        assertThat(obj.containsKey("conversation_id")).isFalse()
    }

    @Test fun `e2e_safety_numbers from the client side is unknown`() {
        // The phone only SENDS `e2e_safety_numbers` — an inbound
        // one is not a frame the server accepts.
        assertThat(SyncProtocol.parse("""{"type":"e2e_safety_numbers","peers":[]}"""))
            .isEqualTo(SyncProtocol.Parsed.Unknown("e2e_safety_numbers"))
    }

    @Test fun `e2e_notices from the client side is unknown`() {
        // The phone only SENDS `e2e_notices` — an inbound one is
        // not a frame the server accepts.
        assertThat(SyncProtocol.parse("""{"type":"e2e_notices","notices":[]}"""))
            .isEqualTo(SyncProtocol.Parsed.Unknown("e2e_notices"))
    }

    @Test fun `an explicit null safety_number still decodes as absent`() {
        // Belt and braces for the desktop's lenient reader: a
        // `null` where the phone omits the key decodes the same
        // way (the field is nullable with a null default).
        val decoded = Json.decodeFromString<SyncedE2ePeer>(
            """{"address":"+33612345678","state":"unknown","safety_number":null,"verified":false}""",
        )
        assertThat(decoded.safetyNumber).isNull()
        assertThat(decoded).isEqualTo(
            Json.decodeFromString<SyncedE2ePeer>(
                """{"address":"+33612345678","state":"unknown","verified":false}""",
            ),
        )
    }
}
