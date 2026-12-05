/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.data.mms

import com.google.common.truth.Truth.assertThat
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File

/**
 * Round 33 follow-up — the sticker marker must survive the durable
 * promotion too: `promoteToDurable` used to rename EVERYTHING to
 * `out-<timestamp>-<uuid>.<ext>`, stripping the `sticker-` prefix
 * the staged copy had just preserved, so the mirror still stored a
 * marker-less filename and the Photos tab's filename arm never
 * fired. A staged sticker now promotes to
 * `sticker-out-<timestamp>-<uuid>.<ext>`.
 *
 * Item 9 — with a usable display name the durable copy keeps the
 * original filename instead: `my report.pdf` stays `my report.pdf`
 * (sanitized like the sync uploader's `stagedFileName`), and a name
 * already present in the dir gets `" (2)"`, `" (3)"`, … via
 * [resolveDurableTarget]. The pure function only names the
 * candidate — two promotions of the same display name return the
 * same candidate; the collision suffix is the caller's job.
 */
class DurableAttachmentFileNameTest {

    @Test
    fun `a display name is kept as the durable name`() {
        val name = durableAttachmentFileName("1793123456789-a1b2c3d4.jpg", "jpg", "my photo.jpg")

        assertThat(name).isEqualTo("my photo.jpg")
    }

    @Test
    fun `a display name without an extension gains the staged extension`() {
        val name = durableAttachmentFileName("1793123456789-a1b2c3d4.pdf", "pdf", "my report")

        assertThat(name).isEqualTo("my report.pdf")
    }

    @Test
    fun `a display name with a different extension keeps the staged extension`() {
        val name = durableAttachmentFileName("1793123456789-a1b2c3d4.pdf", "pdf", "notes.txt")

        assertThat(name).isEqualTo("notes.pdf")
    }

    @Test
    fun `path separators and control chars are stripped from the display name`() {
        val name = durableAttachmentFileName("x.jpg", "jpg", "../evil\u0001name.jpg")

        assertThat(name).isEqualTo("evilname.jpg")
    }

    @Test
    fun `a display-name stem longer than 100 chars is capped`() {
        val name = durableAttachmentFileName("x.pdf", "pdf", "a".repeat(150) + ".pdf")

        assertThat(name).isEqualTo("a".repeat(100) + ".pdf")
    }

    @Test
    fun `a blank display name falls back to the generated out- name`() {
        val name = durableAttachmentFileName("1793123456789-a1b2c3d4.jpg", "jpg", "   ")

        assertThat(name).startsWith("out-")
        assertThat(name).endsWith(".jpg")
    }

    @Test
    fun `a dot-only display name falls back to the generated out- name`() {
        val name = durableAttachmentFileName("1793123456789-a1b2c3d4.jpg", "jpg", "..")

        assertThat(name).startsWith("out-")
        assertThat(name).endsWith(".jpg")
    }

    @Test
    fun `a staged sticker keeps the sticker- prefix in the durable name`() {
        val name = durableAttachmentFileName("sticker-1793123456789-a1b2c3d4.png", "png")

        assertThat(name).startsWith("sticker-out-")
        assertThat(name).endsWith(".png")
        assertThat(name).contains("sticker")
    }

    @Test
    fun `a desktop-sent sticker name keeps the prefix`() {
        val name = durableAttachmentFileName("sticker-0.png", "png")

        assertThat(name).startsWith("sticker-out-")
        assertThat(name).endsWith(".png")
    }

    @Test
    fun `the sticker prefix match is case-insensitive`() {
        val name = durableAttachmentFileName("STICKER-1.png", "png")

        assertThat(name).startsWith("sticker-")
    }

    @Test
    fun `a sticker display name is kept without doubling the prefix`() {
        val name = durableAttachmentFileName("1793123456789-a1b2c3d4.png", "png", "sticker-0.png")

        assertThat(name).isEqualTo("sticker-0.png")
    }

    @Test
    fun `a staged sticker with a plain display name earns the prefix`() {
        val name = durableAttachmentFileName("sticker-1793123456789-a1b2c3d4.png", "png", "cool.png")

        assertThat(name).isEqualTo("sticker-cool.png")
    }

    @Test
    fun `a staged photo gets the plain out- name`() {
        val name = durableAttachmentFileName("1793123456789-a1b2c3d4.jpg", "jpg")

        assertThat(name).startsWith("out-")
        assertThat(name).doesNotContain("sticker")
        assertThat(name).endsWith(".jpg")
    }

    @Test
    fun `a blank extension falls back to bin`() {
        val name = durableAttachmentFileName("sticker-1793123456789-a1b2c3d4.png", "")

        assertThat(name).startsWith("sticker-out-")
        assertThat(name).endsWith(".bin")
    }

    @Test
    fun `a blank extension with a display name falls back to bin`() {
        val name = durableAttachmentFileName("sticker-1793123456789-a1b2c3d4.png", "", "sticker-0.png")

        assertThat(name).isEqualTo("sticker-0.bin")
    }

    @Test
    fun `two promotions without a display name get different durable names`() {
        val first = durableAttachmentFileName("sticker-0.png", "png")
        val second = durableAttachmentFileName("sticker-0.png", "png")

        assertThat(first).isNotEqualTo(second)
    }

    @Test
    fun `two promotions of the same display name return the same candidate`() {
        val first = durableAttachmentFileName("a.jpg", "jpg", "same.jpg")
        val second = durableAttachmentFileName("b.jpg", "jpg", "same.jpg")

        assertThat(first).isEqualTo(second)
    }

    @Test
    fun `a free candidate is used as-is`(@TempDir dir: File) {
        assertThat(resolveDurableTarget(dir, "report.pdf").name).isEqualTo("report.pdf")
    }

    @Test
    fun `a taken name gets (2) before the extension`(@TempDir dir: File) {
        File(dir, "report.pdf").createNewFile()

        assertThat(resolveDurableTarget(dir, "report.pdf").name).isEqualTo("report (2).pdf")
    }

    @Test
    fun `collisions count up`(@TempDir dir: File) {
        File(dir, "report.pdf").createNewFile()
        File(dir, "report (2).pdf").createNewFile()

        assertThat(resolveDurableTarget(dir, "report.pdf").name).isEqualTo("report (3).pdf")
    }

    @Test
    fun `a name without an extension gets (2) at the end`(@TempDir dir: File) {
        File(dir, "README").createNewFile()

        assertThat(resolveDurableTarget(dir, "README").name).isEqualTo("README (2)")
    }

    @Test
    fun `a chunk wire name resolves to itself on collision`(@TempDir dir: File) {
        // A missing-chunk re-send stages the chunk under its exact
        // wire name while the original durable copy still sits in
        // the dir: a " (2)" suffix would make the name unparseable
        // as a chunk, so the target is the name itself (callers
        // replace the earlier copy in place).
        val chunk = "relay-media-0123456789abcdef0123456789abcdef-2-of-3.mp4.part"
        File(dir, chunk).createNewFile()

        assertThat(resolveDurableTarget(dir, chunk).name).isEqualTo(chunk)
    }

    @Test
    fun `a sticker pack chunk wire name resolves to itself on collision`(@TempDir dir: File) {
        val chunk = "relay-sticker-pack-0123456789abcdef0123456789abcdef-1-of-2.zippart"
        File(dir, chunk).createNewFile()

        assertThat(resolveDurableTarget(dir, chunk).name).isEqualTo(chunk)
    }
}
