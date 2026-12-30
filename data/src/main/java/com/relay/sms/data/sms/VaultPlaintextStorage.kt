/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.data.sms

import com.relay.sms.core.ext.canonicalPhone
import com.relay.sms.data.local.db.dao.ConversationDao
import com.relay.sms.data.local.db.dao.MessageDao
import com.relay.sms.data.local.db.entity.ConversationEntity
import com.relay.sms.data.local.db.entity.MessageEntity
import com.relay.sms.domain.model.MessageDirection
import com.relay.sms.domain.model.MessageStatus
import com.relay.sms.domain.model.MessageType
import com.relay.sms.domain.settings.AppSettingsSource
import timber.log.Timber
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Vault suppression for readable Android SMS storage
 * (Kristin, 2026-12-29): an encrypted text in a Vault
 * conversation never leaves a plaintext row in the system
 * provider, whatever the readable-storage toggle says —
 * ciphertext fragments (SMS-carried) or no row at all
 * (direct-carried) instead. The live send/receive paths
 * check the conversation's Vault flag before writing; this
 * class owns the two history transitions:
 *
 *  - [scrubConversations] on move-IN: deletes every
 *    readable provider copy of the conversation's encrypted
 *    texts (linked rows, plus the unlinked per-member
 *    copies an encrypted group send leaves). Fragment rows
 *    stay — they are ciphertext.
 *  - [restoreConversations] on move-OUT: with the toggle
 *    ON, readable storage resumes for the history too —
 *    a linked fragment row is rewritten to the readable
 *    text (siblings dropped), a missing copy is written
 *    and linked, an existing readable copy is left alone.
 *    Toggle OFF restores nothing; ciphertext stays.
 *
 * Limits, deliberate: only visible encrypted SMS texts
 * (no media, reactions, control payloads, placeholders, or
 * hidden tracking rows); an unlinked fragment set whose
 * set id is unknown (toggle-off history) can remain beside
 * a restored readable row, because deleting fragments by
 * date alone could delete another message's set; plain
 * SMS/MMS in a Vault thread keep their provider rows —
 * the carrier copy is inherently readable and Relay
 * cannot unwrite it.
 */
@Singleton
class VaultPlaintextStorage @Inject constructor(
    private val conversationDao: ConversationDao,
    private val messageDao: MessageDao,
    private val telephonyReader: TelephonyReader,
    private val settings: AppSettingsSource,
) {

    /** Move-in: remove readable provider copies. Best-effort per row. */
    suspend fun scrubConversations(conversationIds: Collection<Long>) {
        for (id in conversationIds.distinct()) {
            runCatching { scrubConversation(id) }
                .onFailure { Timber.w(it, "Vault plaintext scrub failed") }
        }
    }

    /** Move-out: readable storage resumes when the toggle is ON. */
    suspend fun restoreConversations(conversationIds: Collection<Long>) {
        // Fail closed: unreadable settings restore nothing.
        val enabled = settings.hydratedOrNull()
            ?.encryption?.plaintextSystemStorage ?: false
        if (!enabled) return
        for (id in conversationIds.distinct()) {
            runCatching { restoreConversation(id) }
                .onFailure { Timber.w(it, "Vault plaintext restore failed") }
        }
    }

    private suspend fun scrubConversation(conversationId: Long) {
        val conversation = conversationDao.findById(conversationId) ?: return
        val members = memberAddresses(conversation)
        for (message in visibleEncryptedTexts(conversationId)) {
            scrubMessage(conversation, members, message)
        }
    }

    private suspend fun scrubMessage(
        conversation: ConversationEntity,
        members: List<String>,
        message: MessageEntity,
    ) {
        val linked = message.telephonyUri?.takeIf { it.isNotBlank() }
        if (linked != null) {
            val body = telephonyReader.providerSmsBody(linked)
            if (body != null && !body.startsWith(FRAGMENT_PREFIX)) {
                if (telephonyReader.deleteProviderSms(linked)) {
                    messageDao.setTelephonyUri(message.id, null)
                }
                return
            }
            if (body != null) return // fragment row: ciphertext, stays
            // Linked row already gone: fall through to the
            // matching-copy sweep below.
            messageDao.setTelephonyUri(message.id, null)
        }
        // Unlinked readable copies: an encrypted group send
        // leaves one per member; a failed link can leave one
        // for a 1:1 text. Delete at most one exact copy per
        // address so identical repeated texts each scrub
        // their own.
        val addresses = if (isGroup(conversation, members) &&
            message.direction == MessageDirection.OUTGOING
        ) {
            members
        } else {
            listOf(message.address)
        }
        for (address in addresses) {
            telephonyReader.deleteOneProviderSmsMatching(
                address = address,
                body = message.body,
                date = message.date,
                incoming = message.direction == MessageDirection.INCOMING,
            )
        }
    }

    private suspend fun restoreConversation(conversationId: Long) {
        val conversation = conversationDao.findById(conversationId) ?: return
        // A conversation that raced back into the Vault
        // restores nothing.
        if (conversation.inVault) return
        val members = memberAddresses(conversation)
        for (message in visibleEncryptedTexts(conversationId)) {
            restoreMessage(conversation, members, message)
        }
    }

    private suspend fun restoreMessage(
        conversation: ConversationEntity,
        members: List<String>,
        message: MessageEntity,
    ) {
        val undelivered = message.direction ==
            MessageDirection.OUTGOING &&
            message.status !in RESTORABLE_OUTGOING
        val expired = message.expiresAt != null &&
            message.expiresAt <= System.currentTimeMillis()
        if (undelivered || expired) return
        val linked = message.telephonyUri?.takeIf { it.isNotBlank() }
        if (linked != null) {
            val body = telephonyReader.providerSmsBody(linked)
            when {
                body == null -> messageDao.setTelephonyUri(message.id, null)
                body.startsWith(FRAGMENT_PREFIX) -> {
                    telephonyReader.replaceFragmentWithPlaintext(
                        telephonyUri = linked,
                        address = message.address,
                        fragmentMessageId = fragmentMessageIdOf(body),
                        plaintext = message.body,
                    )
                    return
                }
                else -> return // already readable
            }
        }
        if (isGroup(conversation, members) &&
            message.direction == MessageDirection.OUTGOING
        ) {
            // Per-member sent-box copies, deduped by exact
            // address + body + date.
            for (member in members) {
                val existing = telephonyReader.findProviderSmsMatching(
                    address = member,
                    body = message.body,
                    date = message.date,
                    incoming = false,
                )
                if (existing == null) {
                    telephonyReader.insertSentSms(
                        address = member,
                        body = message.body,
                        date = message.date,
                        subId = message.subId,
                    )
                }
            }
            return
        }
        val incoming = message.direction == MessageDirection.INCOMING
        val existing = telephonyReader.findProviderSmsMatching(
            address = message.address,
            body = message.body,
            date = message.date,
            incoming = incoming,
        )
        val uri = existing ?: if (incoming) {
            telephonyReader.insertInboxSms(
                address = message.address,
                body = message.body,
                date = message.date,
                subId = message.subId,
                read = message.read,
            )?.toString()
        } else {
            telephonyReader.insertSentSms(
                address = message.address,
                body = message.body,
                date = message.date,
                subId = message.subId,
            )
        }
        if (uri != null) messageDao.setTelephonyUri(message.id, uri)
    }

    private suspend fun visibleEncryptedTexts(
        conversationId: Long,
    ): List<MessageEntity> =
        messageDao.findByConversation(conversationId).filter { message ->
            message.encrypted &&
                !message.decryptFailed &&
                !message.hidden &&
                message.type == MessageType.SMS &&
                message.attachmentsCount == 0 &&
                message.body.isNotBlank()
        }

    private fun memberAddresses(
        conversation: ConversationEntity,
    ): List<String> = conversation.addressesCsv
        .split(';', ',')
        .map { it.trim() }
        .filter { it.isNotBlank() }
        .distinctBy { it.canonicalPhone() }

    private fun isGroup(
        conversation: ConversationEntity,
        members: List<String>,
    ): Boolean = members.size > 1 ||
        conversation.addressesCsv.contains(';')

    private fun fragmentMessageIdOf(body: String): String? =
        body.removePrefix(FRAGMENT_PREFIX)
            .substringBefore(':')
            .takeIf { it.isNotBlank() && it != body }

    private companion object {
        const val FRAGMENT_PREFIX = "RLY1:"
        val RESTORABLE_OUTGOING = setOf(
            MessageStatus.SENT,
            MessageStatus.DELIVERED,
        )
    }
}
