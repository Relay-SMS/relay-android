package com.relay.sms.domain.mms

import com.relay.sms.core.result.AppError
import com.relay.sms.core.result.Outcome
import java.io.File

/**
 * Port domaine : encode et dispatche un MMS via la pile télésphonie (`SmsManager`).
 *
 * Les use-cases [com.relay.sms.domain.usecase.SendMediaMmsUseCase] et
 * [com.relay.sms.domain.usecase.SendVoiceMmsUseCase] en dépendent. L'implémentation
 * [com.relay.sms.data.mms.MmsSender] encode le PDU (`m-send.req`), le partage via
 * `FileProvider` et câble le `PendingIntent` de suivi — détails Android hors du port, qui ne
 * manipule que [File] (JDK) + [MmsAttachment] (domaine).
 */
interface MmsDispatcher {

    /**
     * Encode et dispatche un MMS vocal ([audioFile]). Retourne dès que `SmsManager` prend la main ;
     * le statut SENT/FAILED final arrive de façon asynchrone via le receiver système.
     */
    suspend fun sendVoiceMms(
        localMessageId: Long,
        recipients: List<String>,
        audioFile: File,
        mimeType: String,
        subId: Int? = null,
        requestDeliveryReport: Boolean = false,
    ): Outcome<Unit>

    /** Encode et dispatche un MMS multimédia ([attachments] + [textBody] optionnel). */
    suspend fun sendMediaMms(
        localMessageId: Long,
        recipients: List<String>,
        attachments: List<MmsAttachment>,
        textBody: String? = null,
        subId: Int? = null,
        requestDeliveryReport: Boolean = false,
    ): Outcome<Unit>

    /**
     * Invisible one-part MMS (avatar fast path): no Room row,
     * no system-store writeback — the part is internal Relay
     * traffic the receiver intercepts before any bubble or
     * notification. Default fails, so test doubles and the
     * NoOp dispatcher keep the SMS path.
     */
    suspend fun sendInvisibleMms(
        recipient: String,
        fileName: String,
        mimeType: String,
        bytes: ByteArray,
        subId: Int? = null,
    ): Outcome<Unit> = Outcome.Failure(AppError.Validation("MMS unavailable"))

    companion object {
        /**
         * Plain no-op dispatcher: every send fails. The default for
         * use-case constructors, so tests that never touch MMS keep
         * compiling — the plain path is byte-identical to the
         * pre-MMS-retry behavior. Hilt always provides the real
         * [com.relay.sms.data.mms.MmsSender] (bound in
         * `RepositoryModule`).
         */
        val NoOp: MmsDispatcher = object : MmsDispatcher {
            override suspend fun sendVoiceMms(
                localMessageId: Long,
                recipients: List<String>,
                audioFile: File,
                mimeType: String,
                subId: Int?,
                requestDeliveryReport: Boolean,
            ): Outcome<Unit> = Outcome.Failure(AppError.Validation("MMS unavailable"))

            override suspend fun sendMediaMms(
                localMessageId: Long,
                recipients: List<String>,
                attachments: List<MmsAttachment>,
                textBody: String?,
                subId: Int?,
                requestDeliveryReport: Boolean,
            ): Outcome<Unit> = Outcome.Failure(AppError.Validation("MMS unavailable"))
        }
    }
}
