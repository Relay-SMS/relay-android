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
 * Sticker Round B — the wire shapes of `sticker_packs`,
 * `sticker_pack_file_request`, `sticker_pack_file_chunk` and
 * `sticker_pack_file_error`, plus the pack markers on a send
 * entry. The desktop merges the full pack set wholesale and
 * pulls the files it is missing, so the field names are the
 * contract.
 */
class SyncProtocolStickerPacksTest {

    private val sha = "a".repeat(64)

    private fun samplePack() = SyncProtocol.SyncedStickerPack(
        id = "pack-1",
        title = "Cats",
        author = "Kristin",
        coverFile = "0.webp",
        createdAt = 1_732_800_000_000L,
        stickers = listOf(
            SyncProtocol.SyncedStickerPackItem(
                file = "0.webp",
                emoji = "😀",
                sizeBytes = 41_234L,
                sha256 = sha,
            ),
            SyncProtocol.SyncedStickerPackItem(
                file = "1.tgs",
                emoji = "🐱",
                sizeBytes = 9_876L,
                sha256 = null,
            ),
        ),
    )

    @Test fun `sticker_packs encodes the full pack set`() {
        val encoded = SyncProtocol.encodeStickerPacks(
            SyncProtocol.StickerPacks(packs = listOf(samplePack())),
        )
        val obj = Json.parseToJsonElement(encoded).jsonObject
        assertThat(obj["type"]?.jsonPrimitive?.content).isEqualTo("sticker_packs")
        val packs = obj["packs"]!!.jsonArray.map { it.jsonObject }
        assertThat(packs).hasSize(1)
        assertThat(packs[0]["id"]?.jsonPrimitive?.content).isEqualTo("pack-1")
        assertThat(packs[0]["title"]?.jsonPrimitive?.content).isEqualTo("Cats")
        assertThat(packs[0]["author"]?.jsonPrimitive?.content).isEqualTo("Kristin")
        assertThat(packs[0]["cover_file"]?.jsonPrimitive?.content).isEqualTo("0.webp")
        assertThat(packs[0]["created_at"]?.jsonPrimitive?.content)
            .isEqualTo("1732800000000")
        val stickers = packs[0]["stickers"]!!.jsonArray.map { it.jsonObject }
        assertThat(stickers).hasSize(2)
        assertThat(stickers[0]["file"]?.jsonPrimitive?.content).isEqualTo("0.webp")
        assertThat(stickers[0]["emoji"]?.jsonPrimitive?.content).isEqualTo("😀")
        assertThat(stickers[0]["size_bytes"]?.jsonPrimitive?.content).isEqualTo("41234")
        assertThat(stickers[0]["sha256"]?.jsonPrimitive?.content).isEqualTo(sha)
        assertThat(stickers[1]["file"]?.jsonPrimitive?.content).isEqualTo("1.tgs")
        // A sticker without a digest omits the key — never an
        // explicit null (the protocol-wide convention).
        assertThat(stickers[1].containsKey("sha256")).isFalse()
    }

    @Test fun `sticker_packs encodes an empty set and omits a missing author`() {
        val empty = Json.parseToJsonElement(
            SyncProtocol.encodeStickerPacks(SyncProtocol.StickerPacks(packs = emptyList())),
        ).jsonObject
        assertThat(empty["type"]?.jsonPrimitive?.content).isEqualTo("sticker_packs")
        assertThat(empty["packs"]!!.jsonArray).isEmpty()

        val noAuthor = Json.parseToJsonElement(
            SyncProtocol.encodeStickerPacks(
                SyncProtocol.StickerPacks(
                    packs = listOf(samplePack().copy(author = null)),
                ),
            ),
        ).jsonObject
        val pack = noAuthor["packs"]!!.jsonArray[0].jsonObject
        assertThat(pack.containsKey("author")).isFalse()
    }

    @Test fun `a Signal source key rides the snapshot and validates`() {
        val packId = "0123456789abcdef0123456789abcdef"
        val packKey = "ab".repeat(32)
        val pack = samplePack().copy(id = packId, signalPackKey = packKey)
        assertThat(pack.isValid()).isTrue()
        val encoded = SyncProtocol.encodeStickerPacks(
            SyncProtocol.StickerPacks(packs = listOf(pack)),
        )
        val obj = Json.parseToJsonElement(encoded).jsonObject
        val wire = obj["packs"]!!.jsonArray[0].jsonObject
        assertThat(wire["signal_pack_key"]?.jsonPrimitive?.content)
            .isEqualTo(packKey)
        // Absent for a custom pack — an older peer sees the
        // frame it knows.
        val plain = Json.parseToJsonElement(
            SyncProtocol.encodeStickerPacks(
                SyncProtocol.StickerPacks(packs = listOf(samplePack())),
            ),
        ).jsonObject
        assertThat(
            plain["packs"]!!.jsonArray[0].jsonObject
                .containsKey("signal_pack_key"),
        ).isFalse()
        // A key without its Signal pack id, or a malformed
        // key, is not a source a receiver could install from.
        assertThat(samplePack().copy(signalPackKey = packKey).isValid())
            .isFalse()
        assertThat(pack.copy(signalPackKey = "nope").isValid()).isFalse()
    }

    @Test fun `a Telegram set name rides the snapshot, malformed is dropped not fatal`() {
        val pack = samplePack().copy(telegramSetName = "Cats_By_Example")
        assertThat(pack.isValid()).isTrue()
        assertThat(pack.validTelegramSetName()).isEqualTo("Cats_By_Example")
        val encoded = SyncProtocol.encodeStickerPacks(
            SyncProtocol.StickerPacks(packs = listOf(pack)),
        )
        val wire = Json.parseToJsonElement(encoded).jsonObject["packs"]!!
            .jsonArray[0].jsonObject
        assertThat(wire["telegram_set_name"]?.jsonPrimitive?.content)
            .isEqualTo("Cats_By_Example")
        // Absent for a custom pack — an older peer sees the
        // frame it knows, and its omission never erases a
        // stored name on the receiver.
        val plain = Json.parseToJsonElement(
            SyncProtocol.encodeStickerPacks(
                SyncProtocol.StickerPacks(packs = listOf(samplePack())),
            ),
        ).jsonObject
        assertThat(
            plain["packs"]!!.jsonArray[0].jsonObject
                .containsKey("telegram_set_name"),
        ).isFalse()
        // A malformed name is dropped by the receiver's
        // mapping; the pack itself stays valid and syncs.
        val malformed = samplePack().copy(telegramSetName = "not a set name!")
        assertThat(malformed.isValid()).isTrue()
        assertThat(malformed.validTelegramSetName()).isNull()
        assertThat(
            samplePack().copy(telegramSetName = "a".repeat(65)).validTelegramSetName(),
        ).isNull()
    }

    @Test fun `a Relay catalog slug rides the snapshot, malformed is dropped not fatal`() {
        val pack = samplePack().copy(relayCatalogSlug = "kitty")
        assertThat(pack.isValid()).isTrue()
        assertThat(pack.validRelayCatalogSlug()).isEqualTo("kitty")
        val encoded = SyncProtocol.encodeStickerPacks(
            SyncProtocol.StickerPacks(packs = listOf(pack)),
        )
        val wire = Json.parseToJsonElement(encoded).jsonObject["packs"]!!
            .jsonArray[0].jsonObject
        assertThat(wire["relay_catalog_slug"]?.jsonPrimitive?.content)
            .isEqualTo("kitty")
        // Absent for a custom pack — an older peer sees the
        // frame it knows, and its omission never erases a
        // stored slug on the receiver.
        val plain = Json.parseToJsonElement(
            SyncProtocol.encodeStickerPacks(
                SyncProtocol.StickerPacks(packs = listOf(samplePack())),
            ),
        ).jsonObject
        assertThat(
            plain["packs"]!!.jsonArray[0].jsonObject
                .containsKey("relay_catalog_slug"),
        ).isFalse()
        // A malformed slug is dropped by the receiver's
        // mapping; the pack itself stays valid and syncs.
        val malformed = samplePack().copy(relayCatalogSlug = "Bad Slug!")
        assertThat(malformed.isValid()).isTrue()
        assertThat(malformed.validRelayCatalogSlug()).isNull()
        assertThat(
            samplePack().copy(relayCatalogSlug = "-kitty").validRelayCatalogSlug(),
        ).isNull()
        assertThat(
            samplePack().copy(relayCatalogSlug = "a".repeat(65)).validRelayCatalogSlug(),
        ).isNull()
    }

    @Test fun `sticker_pack_file_request parses`() {
        val parsed = SyncProtocol.parse(
            """{"type":"sticker_pack_file_request","pack_id":"pack-1","file":"0.webp"}""",
        )
        assertThat(parsed).isInstanceOf(SyncProtocol.Parsed.StickerPackFileRequest::class.java)
        val value = (parsed as SyncProtocol.Parsed.StickerPackFileRequest).value
        assertThat(value.packId).isEqualTo("pack-1")
        assertThat(value.file).isEqualTo("0.webp")
    }

    @Test fun `an unsafe sticker_pack_file_request still parses so the engine can answer`() {
        // No isValid gate at parse: a traversal-shaped request
        // is answered with a sticker_pack_file_error, not a
        // protocol violation that drops the session.
        val parsed = SyncProtocol.parse(
            """{"type":"sticker_pack_file_request","pack_id":"../etc","file":"passwd"}""",
        )
        assertThat(parsed).isInstanceOf(SyncProtocol.Parsed.StickerPackFileRequest::class.java)
    }

    @Test fun `sticker_pack_file_chunk encodes with the final digest`() {
        val encoded = SyncProtocol.encodeStickerPackFileChunk(
            SyncProtocol.StickerPackFileChunk(
                packId = "pack-1",
                file = "0.webp",
                offset = 65_536L,
                dataBase64Url = "AAEC",
                isFinal = true,
                sha256 = sha,
                sizeBytes = 65_539L,
            ),
        )
        val obj = Json.parseToJsonElement(encoded).jsonObject
        assertThat(obj["type"]?.jsonPrimitive?.content).isEqualTo("sticker_pack_file_chunk")
        assertThat(obj["pack_id"]?.jsonPrimitive?.content).isEqualTo("pack-1")
        assertThat(obj["file"]?.jsonPrimitive?.content).isEqualTo("0.webp")
        assertThat(obj["offset"]?.jsonPrimitive?.content).isEqualTo("65536")
        assertThat(obj["data_base64url"]?.jsonPrimitive?.content).isEqualTo("AAEC")
        assertThat(obj["final"]?.jsonPrimitive?.content).isEqualTo("true")
        assertThat(obj["sha256"]?.jsonPrimitive?.content).isEqualTo(sha)
        assertThat(obj["size_bytes"]?.jsonPrimitive?.content).isEqualTo("65539")
    }

    @Test fun `sticker_pack_file_error encodes the code`() {
        val encoded = SyncProtocol.encodeStickerPackFileError(
            SyncProtocol.StickerPackFileError(
                packId = "pack-1",
                file = "0.webp",
                code = SyncProtocol.StickerPackFileError.UNKNOWN_STICKER_FILE,
                message = "That sticker isn't on the phone.",
            ),
        )
        val obj = Json.parseToJsonElement(encoded).jsonObject
        assertThat(obj["type"]?.jsonPrimitive?.content).isEqualTo("sticker_pack_file_error")
        assertThat(obj["pack_id"]?.jsonPrimitive?.content).isEqualTo("pack-1")
        assertThat(obj["file"]?.jsonPrimitive?.content).isEqualTo("0.webp")
        assertThat(obj["code"]?.jsonPrimitive?.content).isEqualTo("unknown_sticker_file")
        assertThat(obj["message"]?.jsonPrimitive?.content)
            .isEqualTo("That sticker isn't on the phone.")
    }

    @Test fun `a pack sticker send entry carries the markers next to the upload`() {
        // The markers ride on send_message attachments; the
        // encode path is the desktop's, so pin the DTO shape
        // through a decode of the exact desktop entry.
        val parsed = SyncProtocol.parse(
            """
            {"type":"send_message","client_message_id":"cm-1","conversation_id":"123",
             "body":"","attachments":[{"upload_index":0,"mime_type":"application/x-tgsticker",
             "file_name":"sticker-0.tgs","width":512,"height":512,"sticker_emoji":"😀",
             "sticker_pack_id":"pack-1","sticker_file":"0.tgs"}]}
            """.trimIndent(),
        )
        assertThat(parsed).isInstanceOf(SyncProtocol.Parsed.SendMessage::class.java)
        val entry = (parsed as SyncProtocol.Parsed.SendMessage).value.attachments!!.single()
        assertThat(entry.uploadIndex).isEqualTo(0)
        assertThat(entry.mimeType).isEqualTo("application/x-tgsticker")
        assertThat(entry.fileName).isEqualTo("sticker-0.tgs")
        assertThat(entry.stickerEmoji).isEqualTo("😀")
        assertThat(entry.stickerPackId).isEqualTo("pack-1")
        assertThat(entry.stickerFile).isEqualTo("0.tgs")
    }

    @Test fun `pack validity rejects unsafe names and bad shapes`() {
        val good = SyncProtocol.StickerPacks(packs = listOf(samplePack()))
        assertThat(good.isValid()).isTrue()
        assertThat(SyncProtocol.StickerPacks(packs = emptyList()).isValid()).isTrue()

        fun withPack(pack: SyncProtocol.SyncedStickerPack) =
            SyncProtocol.StickerPacks(packs = listOf(pack)).isValid()

        assertThat(withPack(samplePack().copy(id = "../escape"))).isFalse()
        assertThat(withPack(samplePack().copy(id = ".hidden"))).isFalse()
        assertThat(withPack(samplePack().copy(title = "  "))).isFalse()
        assertThat(withPack(samplePack().copy(stickers = emptyList()))).isFalse()
        assertThat(
            withPack(
                samplePack().copy(
                    stickers = listOf(
                        SyncProtocol.SyncedStickerPackItem("0.webm", "😀", 10L, null),
                    ),
                ),
            ),
        ).isFalse()
        assertThat(
            withPack(
                samplePack().copy(
                    stickers = listOf(
                        SyncProtocol.SyncedStickerPackItem("0.webp", "😀", 10L, "not-hex"),
                    ),
                ),
            ),
        ).isFalse()
        assertThat(
            withPack(
                samplePack().copy(
                    stickers = listOf(
                        SyncProtocol.SyncedStickerPackItem("0.webp", "😀", 10L, null),
                        SyncProtocol.SyncedStickerPackItem("0.webp", "🐱", 10L, null),
                    ),
                ),
            ),
        ).isFalse()
    }

    @Test fun `chunk validity bounds offsets and payload`() {
        val good = SyncProtocol.StickerPackFileChunk(
            packId = "pack-1",
            file = "0.webp",
            offset = 0L,
            dataBase64Url = "AAEC",
            isFinal = false,
        )
        assertThat(good.isValid()).isTrue()
        assertThat(good.copy(packId = "../escape").isValid()).isFalse()
        assertThat(good.copy(offset = -1L).isValid()).isFalse()
        assertThat(
            good.copy(dataBase64Url = "A".repeat(90_001)).isValid(),
        ).isFalse()
    }

    // -- Tablet pack upload -------------------------------------------

    private fun uploadPack() = samplePack().copy(
        stickers = listOf(
            SyncProtocol.SyncedStickerPackItem("0.webp", "😀", 41_234L, sha),
            SyncProtocol.SyncedStickerPackItem("1.tgs", "🐱", 9_876L, "b".repeat(64)),
        ),
    )

    @Test fun `sticker_packs encodes the display order`() {
        val encoded = SyncProtocol.encodeStickerPacks(
            SyncProtocol.StickerPacks(
                packs = listOf(samplePack()),
                order = listOf("pack-1"),
            ),
        )
        val obj = Json.parseToJsonElement(encoded).jsonObject
        assertThat(obj["order"]!!.jsonArray.map { it.jsonPrimitive.content })
            .containsExactly("pack-1")
        // A duplicate or unsafe order id makes the frame invalid.
        assertThat(
            SyncProtocol.StickerPacks(
                packs = listOf(samplePack()),
                order = listOf("pack-1", "pack-1"),
            ).isValid(),
        ).isFalse()
        assertThat(
            SyncProtocol.StickerPacks(
                packs = listOf(samplePack()),
                order = listOf("../escape"),
            ).isValid(),
        ).isFalse()
    }

    @Test fun `sticker_pack_upload parses and validates claims`() {
        val good = SyncProtocol.StickerPackUpload(uploadPack())
        assertThat(good.isValid()).isTrue()
        val parsed = SyncProtocol.parse(
            """{"type":"sticker_pack_upload","pack":{"id":"pack-1","title":"Cats",""" +
                """"cover_file":"0.webp","created_at":5,"stickers":[""" +
                """{"file":"0.webp","emoji":"x","size_bytes":10,"sha256":"$sha"}]}}""",
        )
        assertThat(parsed)
            .isInstanceOf(SyncProtocol.Parsed.StickerPackUpload::class.java)

        // A missing digest, a zero size, and an over-cap total
        // are malformed announcements, never pulls.
        val noDigest = uploadPack().copy(
            stickers = listOf(
                SyncProtocol.SyncedStickerPackItem("0.webp", "😀", 10L, null),
            ),
        )
        assertThat(SyncProtocol.StickerPackUpload(noDigest).isValid()).isFalse()
        assertThat(
            SyncProtocol.parse(
                """{"type":"sticker_pack_upload","pack":{"id":"pack-1","title":"Cats",""" +
                    """"cover_file":"0.webp","created_at":5,"stickers":[""" +
                    """{"file":"0.webp","emoji":"x","size_bytes":10}]}}""",
            ),
        ).isEqualTo(SyncProtocol.Parsed.Malformed)
        val huge = uploadPack().copy(
            stickers = (0 until 20).map { index ->
                SyncProtocol.SyncedStickerPackItem(
                    "$index.webp",
                    "😀",
                    SyncProtocol.MAX_STICKER_PACK_FILE_BYTES,
                    sha,
                )
            },
        )
        assertThat(SyncProtocol.StickerPackUpload(huge).isValid()).isFalse()
    }

    @Test fun `pack write-back frames parse and validate`() {
        val rename = SyncProtocol.parse(
            """{"type":"rename_sticker_pack","pack_id":"pack-1","title":"Dogs"}""",
        )
        assertThat(rename)
            .isInstanceOf(SyncProtocol.Parsed.RenameStickerPack::class.java)
        assertThat(
            SyncProtocol.parse(
                """{"type":"rename_sticker_pack","pack_id":"../x","title":"Dogs"}""",
            ),
        ).isEqualTo(SyncProtocol.Parsed.Malformed)
        assertThat(
            SyncProtocol.parse(
                """{"type":"rename_sticker_pack","pack_id":"pack-1","title":"  "}""",
            ),
        ).isEqualTo(SyncProtocol.Parsed.Malformed)

        val remove = SyncProtocol.parse(
            """{"type":"remove_sticker_pack","pack_id":"pack-1"}""",
        )
        assertThat(remove)
            .isInstanceOf(SyncProtocol.Parsed.RemoveStickerPack::class.java)

        val reorder = SyncProtocol.parse(
            """{"type":"reorder_sticker_packs","order":["pack-2","pack-1"]}""",
        )
        assertThat(reorder)
            .isInstanceOf(SyncProtocol.Parsed.ReorderStickerPacks::class.java)
        assertThat(
            SyncProtocol.parse(
                """{"type":"reorder_sticker_packs","order":["pack-1","pack-1"]}""",
            ),
        ).isEqualTo(SyncProtocol.Parsed.Malformed)
        val reorderBuiltin = SyncProtocol.parse(
            """{"type":"reorder_sticker_packs","order":["pack-2","pack-1"],""" +
                """"builtin_after_pack_id":"pack-2"}""",
        ) as SyncProtocol.Parsed.ReorderStickerPacks
        assertThat(reorderBuiltin.value.builtinAfterPackId)
            .isEqualTo("pack-2")
        assertThat(
            SyncProtocol.parse(
                """{"type":"reorder_sticker_packs","order":["pack-1"],""" +
                    """"builtin_after_pack_id":"../x"}""",
            ),
        ).isEqualTo(SyncProtocol.Parsed.Malformed)
    }

    @Test fun `reversed chunk and error frames parse as upload answers`() {
        val chunk = SyncProtocol.parse(
            """{"type":"sticker_pack_file_chunk","pack_id":"pack-1","file":"0.webp",""" +
                """"offset":0,"data_base64url":"AAEC","final":true,""" +
                """"sha256":"$sha","size_bytes":3}""",
        )
        assertThat(chunk)
            .isInstanceOf(SyncProtocol.Parsed.StickerPackFileChunk::class.java)
        val error = SyncProtocol.parse(
            """{"type":"sticker_pack_file_error","pack_id":"pack-1","file":"0.webp",""" +
                """"code":"unknown_sticker_file","message":"gone"}""",
        )
        assertThat(error)
            .isInstanceOf(SyncProtocol.Parsed.StickerPackFileError::class.java)
    }

    @Test fun `upload result and pull request encode`() {
        val result = Json.parseToJsonElement(
            SyncProtocol.encodeStickerPackUploadResult(
                SyncProtocol.StickerPackUploadResult(
                    packId = "pack-1",
                    ok = true,
                    code = SyncProtocol.StickerPackUploadResult.INSTALLED,
                ),
            ),
        ).jsonObject
        assertThat(result["type"]?.jsonPrimitive?.content)
            .isEqualTo("sticker_pack_upload_result")
        assertThat(result["pack_id"]?.jsonPrimitive?.content).isEqualTo("pack-1")
        assertThat(result["ok"]?.jsonPrimitive?.content).isEqualTo("true")
        assertThat(result["code"]?.jsonPrimitive?.content).isEqualTo("installed")

        val pull = Json.parseToJsonElement(
            SyncProtocol.encodeStickerPackFileRequest(
                SyncProtocol.StickerPackFileRequest("pack-1", "0.webp"),
            ),
        ).jsonObject
        assertThat(pull["type"]?.jsonPrimitive?.content)
            .isEqualTo("sticker_pack_file_request")
    }

    @Test fun `sticker recents encode, parse and validate`() {
        val frame = Json.parseToJsonElement(
            SyncProtocol.encodeStickerRecents(
                SyncProtocol.StickerRecents(
                    recents = listOf(
                        SyncProtocol.SyncedStickerRecent("pack-1", "0.webp", "😀"),
                        // Built-in Relay Mix: file alone, no pack id.
                        SyncProtocol.SyncedStickerRecent(null, "12.webp", "😀"),
                    ),
                    updatedAt = 42L,
                ),
            ),
        ).jsonObject
        assertThat(frame["type"]?.jsonPrimitive?.content)
            .isEqualTo("sticker_recents")
        assertThat(frame["updated_at"]?.jsonPrimitive?.content).isEqualTo("42")

        val parsed = SyncProtocol.parse(
            """{"type":"set_sticker_recents","recents":[""" +
                """{"pack_id":"pack-1","file":"0.webp","emoji":"😀"},""" +
                """{"pack_id":null,"file":"12.webp","emoji":"😀"}],"updated_at":42}""",
        ) as SyncProtocol.Parsed.SetStickerRecents
        assertThat(parsed.value.recents).hasSize(2)
        assertThat(parsed.value.updatedAt).isEqualTo(42L)

        // The legacy emoji-only built-in shape still parses
        // (receivers drop it); it must not malform the frame.
        val legacy = SyncProtocol.parse(
            """{"type":"set_sticker_recents","recents":[""" +
                """{"pack_id":null,"file":null,"emoji":"🔥"}],"updated_at":43}""",
        ) as SyncProtocol.Parsed.SetStickerRecents
        assertThat(legacy.value.recents).hasSize(1)

        // Unsafe pack name, half-set pack/file, duplicate, negative marker.
        for (bad in listOf(
            """{"type":"set_sticker_recents","recents":[{"pack_id":"../x",""" +
                """ "file":"0.webp","emoji":"😀"}],"updated_at":1}""",
            """{"type":"set_sticker_recents","recents":[{"pack_id":"pack-1",""" +
                """ "emoji":"😀"}],"updated_at":1}""",
            """{"type":"set_sticker_recents","recents":[{"emoji":"🔥"},""" +
                """ {"emoji":"🔥"}],"updated_at":1}""",
            """{"type":"set_sticker_recents","recents":""" +
                """[{"file":"12.webp","emoji":"😀"},""" +
                """{"file":"12.webp","emoji":"😀"}],"updated_at":1}""",
            """{"type":"set_sticker_recents","recents":[],"updated_at":-1}""",
        )) {
            assertThat(SyncProtocol.parse(bad))
                .isEqualTo(SyncProtocol.Parsed.Malformed)
        }
        // An empty row is a real state (cleared).
        assertThat(
            SyncProtocol.parse(
                """{"type":"set_sticker_recents","recents":[],"updated_at":7}""",
            ),
        ).isInstanceOf(SyncProtocol.Parsed.SetStickerRecents::class.java)
    }
}
