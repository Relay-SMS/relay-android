package com.relay.sms.domain.model

import com.google.common.truth.Truth.assertThat
import org.junit.jupiter.api.Test

/** v1.28.3 — la règle unique du nom de groupe, pour les deux entrées (fil et liste). */
class GroupNameTest {

    @Test
    fun `rogne, plafonne a 40 et retire les invisibles`() {
        assertThat(GroupName.normalize("  Famille  ")).isEqualTo("Famille")
        assertThat(GroupName.normalize("a".repeat(60))).hasLength(40)
        assertThat(GroupName.normalize("Fam\u202Eille")).isEqualTo("Famille")
    }

    /** Vide, c'est « pas de nom » : retirer le nom n'est pas un cas à part. */
    @Test
    fun `vide ou blanc rend null`() {
        assertThat(GroupName.normalize(null)).isNull()
        assertThat(GroupName.normalize("")).isNull()
        assertThat(GroupName.normalize("   ")).isNull()
    }

    /** Round 71 — le nom tient dans 109 octets UTF-8, même en caractères multi-octets. */
    @Test
    fun `plafonne a 109 octets utf-8 sur une frontiere de caractere`() {
        // 40 caractères CJK = 120 octets : tronqué à 36 caractères (108 octets).
        assertThat(GroupName.normalize("家".repeat(40))).isEqualTo("家".repeat(36))
        // 40 emoji = 160 octets : tronqué à 27 emoji (108 octets), jamais coupé en deux.
        assertThat(GroupName.normalize("😀".repeat(40))).isEqualTo("😀".repeat(27))
        // Un nom ASCII de 40 caractères tient tel quel.
        assertThat(GroupName.normalize("a".repeat(40))).hasLength(40)
    }

    @Test
    fun `truncateUtf8 ne coupe jamais un caractere multi-octets`() {
        assertThat(GroupName.truncateUtf8("ab😀cd", 3)).isEqualTo("ab")
        assertThat(GroupName.truncateUtf8("ab😀cd", 6)).isEqualTo("ab😀")
        assertThat(GroupName.truncateUtf8("ab😀cd", 100)).isEqualTo("ab😀cd")
    }
}
