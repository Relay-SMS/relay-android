package com.relay.sms.domain.sender

/**
 * Port domaine : enregistre un SMS **sortant** dans la boîte « Envoyés » du fournisseur système
 * (`content://sms`), pour qu'il apparaisse dans les autres applications SMS.
 *
 * [com.relay.sms.domain.usecase.SendSmsUseCase] en dépend. L'implémentation
 * [com.relay.sms.data.sms.TelephonyReader] renvoie l'URI système sous forme de **chaîne** —
 * `domain/` reste sans import `android.net.Uri`.
 */
interface SentSmsRecorder {

    /**
     * Insère un SMS envoyé et renvoie l'URI système (`content://sms/…`) sous forme de chaîne, ou
     * `null` si l'insertion a échoué. La chaîne est mémorisée sur la ligne miroir Room.
     */
    fun insertSentSms(
        address: String,
        body: String,
        date: Long,
        threadId: Long? = null,
        subId: Int? = null,
    ): String?

    /**
     * Inserts several sent SMS to the same address at once — the
     * encrypted fragment set, whose per-fragment provider inserts
     * were part of the send lag. The default loops [insertSentSms]
     * (fakes and simple implementations keep working unchanged);
     * the real implementation overrides it with one bulk insert.
     * No URIs come back: fragment rows are never referenced by URI.
     */
    fun insertSentSmsBatch(
        address: String,
        bodies: List<String>,
        date: Long,
        subId: Int? = null,
    ) {
        bodies.forEach { body -> insertSentSms(address, body, date, subId = subId) }
    }
}
