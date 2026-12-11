/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.domain.reaction

/**
 * The kind of media a reaction targets when the reacted message has
 * no text body to quote. A bare `Reacted 👍` carries no target at
 * all, so the receiver folded it onto the most recent message —
 * Kristin 2026-12-10: her partner liked an HD video, a sticker
 * landed after it, and the thumbs-up showed on the sticker.
 * Naming the medium (`Liked a video`) lets the receiver bind the
 * most recent message OF THAT KIND instead.
 */
enum class ReactionTargetMedia(val nounPhrase: String) {
    IMAGE("an image"),
    VIDEO("a video"),
    STICKER("a sticker"),
    GIF("a GIF"),
    AUDIO("a voice message"),
    ATTACHMENT("an attachment"),
    ;

    companion object {
        /** The kind named by a tapback noun phrase, or null. */
        fun fromNounPhrase(phrase: String): ReactionTargetMedia? = when (phrase) {
            "an image", "a photo" -> IMAGE
            "a video" -> VIDEO
            "a sticker" -> STICKER
            "a GIF" -> GIF
            "a voice message", "an audio message" -> AUDIO
            "an attachment" -> ATTACHMENT
            else -> null
        }

        /**
         * Classify one attachment by mime type + effective file
         * name. The name wins for chunk parts (octet-stream
         * `relay-media-…-<i>-of-<n>.mp4.part` / `relay-sticker-…`)
         * and sticker sends (`sticker-…`), whose mime alone reads
         * as a generic image or octet-stream.
         */
        fun classify(mimeType: String?, fileName: String?): ReactionTargetMedia {
            val name = fileName?.lowercase().orEmpty()
            val mime = mimeType?.lowercase().orEmpty()
            return when {
                name.startsWith("relay-sticker-") || name.startsWith("sticker-") ||
                    name.endsWith(".tgs") || mime == "application/x-tgsticker" -> STICKER
                mime == "image/gif" || name.endsWith(".gif") ||
                    name.contains(".gif.") -> GIF
                mime.startsWith("video/") || VIDEO_EXTENSIONS.any {
                    name.endsWith(".$it") || name.contains(".$it.")
                } -> VIDEO
                mime.startsWith("audio/") || AUDIO_EXTENSIONS.any {
                    name.endsWith(".$it") || name.contains(".$it.")
                } -> AUDIO
                mime.startsWith("image/") || IMAGE_EXTENSIONS.any {
                    name.endsWith(".$it") || name.contains(".$it.")
                } -> IMAGE
                else -> ATTACHMENT
            }
        }

        private val VIDEO_EXTENSIONS = listOf("mp4", "mov", "mkv", "webm", "3gp", "avi", "m4v")
        private val AUDIO_EXTENSIONS = listOf("m4a", "mp3", "ogg", "opus", "aac", "wav", "amr")
        private val IMAGE_EXTENSIONS = listOf("jpg", "jpeg", "png", "webp", "heic", "heif", "bmp")
    }
}
