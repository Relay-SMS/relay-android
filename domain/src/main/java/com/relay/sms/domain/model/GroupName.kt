package com.relay.sms.domain.model

import com.relay.sms.core.ext.stripInvisibleChars

/**
 * v1.28.3 — **le nom qu'on donne à un groupe.**
 *
 * Round 71 — le nom ne reste PLUS sur ce téléphone : il se
 * synchronise entre les membres Relay du groupe (paquet de nom
 * de groupe `0x0B`, voir
 * [com.relay.sms.e2e.GroupNamePacket]) — tout le monde voit le
 * même nom, et n'importe quel membre peut le modifier (dernier
 * écrivain gagne). Il prime toujours sur tout ce qu'on calcule
 * ([GroupTitle]) tant qu'il existe, et il s'applique aussi aux
 * groupes SMS/MMS ordinaires (pas seulement chiffrés).
 *
 * Une seule règle de normalisation, ici, pour les deux entrées (menu du fil, appui long dans
 * la liste) : espaces rognés, caractères invisibles retirés (un nom importé d'une vCard peut
 * porter un U+202E qui inverse le rendu de la barre de titre), [MAX] caractères. Vide, c'est
 * `null` : « retirer le nom » n'est pas un cas à part, c'est un nom vide.
 */
object GroupName {

    const val MAX: Int = 40

    /**
     * Round 71 — le nom voyage aussi en SMS de données `0x0B`,
     * un seul segment de 140 octets : en-tête (6) + id de groupe
     * (16) + horodatage (8) + longueur (1), il reste 109 octets
     * pour le nom. Un nom de 40 caractères en caractères de
     * 4 octets fait 160 octets : la normalisation plafonne donc
     * aussi les octets UTF-8 — le nom stocké est toujours le nom
     * du fil, et celui qui renomme converge avec les membres sur
     * la même chaîne.
     */
    const val MAX_UTF8_BYTES: Int = 109

    fun normalize(raw: String?): String? =
        raw?.stripInvisibleChars()?.trim()
            ?.let { takeCodePoints(it, MAX) }
            ?.let { truncateUtf8(it, MAX_UTF8_BYTES) }
            ?.takeIf { it.isNotBlank() }

    /**
     * Round 71 — prend les [maxCodePoints] premiers points de
     * code, pas les `Char` UTF-16 : `String.take(MAX)` compte
     * les unités UTF-16, donc 40 emoji (80 unités) devenaient
     * 20 emoji avant même le plafond d'octets. Un emoji vaut
     * un caractère ici, comme dans le dialogue de renommage.
     */
    private fun takeCodePoints(text: String, maxCodePoints: Int): String {
        var index = 0
        var count = 0
        while (index < text.length && count < maxCodePoints) {
            index += Character.charCount(text.codePointAt(index))
            count++
        }
        return text.substring(0, index)
    }

    /**
     * Tronque [text] à [maxBytes] octets UTF-8, sur une
     * frontière de caractère — jamais au milieu d'un caractère
     * multi-octets (un emoji coupé deviendrait un remplacement
     * invalide côté récepteur). Pur, testable sur JVM simple.
     */
    fun truncateUtf8(text: String, maxBytes: Int): String {
        var bytes = 0
        var end = 0
        var index = 0
        while (index < text.length) {
            val codePoint = text.codePointAt(index)
            val size = when {
                codePoint < 0x80 -> 1
                codePoint < 0x800 -> 2
                codePoint < 0x10000 -> 3
                else -> 4
            }
            if (bytes + size > maxBytes) break
            bytes += size
            index += Character.charCount(codePoint)
            end = index
        }
        return text.substring(0, end)
    }
}
