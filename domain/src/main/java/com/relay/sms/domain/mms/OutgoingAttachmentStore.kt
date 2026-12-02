package com.relay.sms.domain.mms

import java.io.File

/**
 * Port domaine : promeut une pièce jointe MMS sortante depuis le cache volatil de staging vers le
 * stockage durable, juste avant que le message soit committé en base et dispatché.
 *
 * Les use-cases d'envoi MMS ([com.relay.sms.domain.usecase.SendMediaMmsUseCase],
 * [com.relay.sms.domain.usecase.SendVoiceMmsUseCase]) dépendent de ce port ; l'implémentation
 * [com.relay.sms.data.mms.OutgoingAttachmentStoreImpl] connaît les répertoires Android
 * (`cacheDir` / `filesDir`). Le port ne manipule que des [File] (JDK), donc `domain/` reste sans
 * import Android.
 */
interface OutgoingAttachmentStore {

    /**
     * Déplace [staged] vers le stockage durable et renvoie le [File] durable. Idempotent si le
     * fichier est déjà durable (renvoyé inchangé). Fail-open : renvoie [staged] tel quel en cas
     * d'échec IO, pour que l'envoi puisse tout de même se poursuivre.
     *
     * Item 9 — [displayName] is the user-facing original name (the
     * picked file's display name, or the wire `file_name` for a
     * linked-device upload). The durable copy keeps it instead of
     * the generated `out-…` name, so the sender's bubble, the
     * receiver's copy and the E2E media key all carry the original
     * name. `null` keeps the historical generated name.
     */
    fun promoteToDurable(staged: File, displayName: String? = null): File
}
