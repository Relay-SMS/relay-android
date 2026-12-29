/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.ui.screens.thread

import android.content.Context
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalContext
import com.relay.sms.core.result.Outcome
import com.relay.sms.domain.model.Attachment
import com.relay.sms.domain.model.Message
import com.relay.sms.e2e.E2eMediaResolver
import com.relay.sms.ui.components.ProbedImageDimensions
import com.relay.sms.ui.components.probeStickerDimensions
import dagger.hilt.android.EntryPointAccessors
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Header dimensions + transparency verdict for unclassified
 * sticker candidates that could stack (see
 * [isUnclassifiedStickerCandidate] /
 * [stickerCandidateProbeTargets]), keyed by attachment id.
 * Grouping excludes a candidate until its verdict lands here:
 * transparent/animated sticker-shaped then stays out of every
 * stack and renders bare through the tile's own probe cache
 * (this probe fills that cache too), while a larger real
 * PNG/WebP photo — and a fully opaque sticker-sized one
 * (Maria's bunny greeting cards, Kristin 2026-12-28) — groups
 * once classified, so an already-grouped sticker/photo pair
 * un-groups on update and a real photo pair re-groups a beat
 * after the thread opens instead of never.
 *
 * Plain candidates probe their local/system bytes' header.
 * Encrypted candidates decrypt to memory (the only way to
 * read the header — the stored bytes are ciphertext), probe
 * the header, and wipe the plaintext; only candidates beside
 * a stackable neighbour are touched, never the whole window.
 * A failed probe records nothing: the candidate stays out of
 * stacks (the safe side — a sticker must never group) and
 * the tile keeps its own rendering probe.
 */
@Composable
internal fun rememberStickerCandidateDimensions(
    messages: List<Message>,
    keyNames: Map<String, String?>,
    hiddenIds: Set<Long>,
    knownPhotoIds: Set<Long>,
): Map<Long, ProbedImageDimensions> {
    val context = LocalContext.current
    val resolver = remember(context) {
        EntryPointAccessors.fromApplication(
            context.applicationContext,
            E2eMediaResolverEntryPoint::class.java,
        ).mediaResolver()
    }
    val dimensions = remember { mutableStateMapOf<Long, ProbedImageDimensions>() }
    val attempted = remember { mutableSetOf<Long>() }
    // Effective forms for target selection: encrypted photos
    // resolve through their landed key name, exactly like the
    // grouping pass; plain messages stand as stored.
    val effective = remember(messages, keyNames, hiddenIds) {
        messages.filter { it.id !in hiddenIds }
            .mapNotNull { message ->
                encryptedPhotoEffectiveMessage(message, keyNames)
                    ?.let { message.id to it }
            }
            .toMap()
    }
    val targets = remember(messages, effective, hiddenIds, knownPhotoIds) {
        stickerCandidateProbeTargets(
            messages,
            hiddenIds = hiddenIds,
            effectiveMessages = effective,
            knownPhotoIds = knownPhotoIds,
        )
    }
    LaunchedEffect(targets) {
        for (target in targets) {
            val stored = messages.firstOrNull { it.id == target.id }
            if (stored != null) {
                for (attachment in target.attachments) {
                    if (attachment.id !in dimensions &&
                        attempted.add(attachment.id)
                    ) {
                        val probed = probeCandidate(
                            context,
                            resolver,
                            stored,
                            attachment,
                        )
                        if (probed != null) {
                            dimensions[attachment.id] = probed
                        }
                    }
                }
            }
        }
    }
    return dimensions
}

/** One candidate attachment's header dimensions + verdict, or null. */
private suspend fun probeCandidate(
    context: Context,
    resolver: E2eMediaResolver,
    stored: Message,
    attachment: Attachment,
): ProbedImageDimensions? {
    if (!stored.encrypted || !stored.isIncoming) {
        return withContext(Dispatchers.IO) {
            probeStickerDimensions(
                context,
                attachment,
                modelOverride = null,
                hasOverride = false,
            )
        }
    }
    val storedAttachment = stored.attachments
        .firstOrNull { it.id == attachment.id }
        ?: return null
    return when (val res = resolver.decryptToMemory(storedAttachment)) {
        is Outcome.Success -> try {
            withContext(Dispatchers.IO) {
                probeStickerDimensions(
                    context,
                    attachment,
                    res.value,
                    hasOverride = true,
                )
            }
        } finally {
            res.value.fill(0)
        }
        is Outcome.Failure -> null
    }
}
