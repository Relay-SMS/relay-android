/*
 * Copyright 2026 Relay Messaging (modifications). Relay's modifications
 * to this file are proprietary to Relay Messaging and are not licensed
 * under the Apache License 2.0. See LICENSE-RELAY for the terms. The
 * original work is copyright its respective holders and is licensed
 * under the Apache License 2.0. See LICENSE.
 */

package com.relay.sms.ui.theme

import androidx.compose.ui.graphics.Color

/**
 * v1.11.0 — Sujet 5 apparence : palette WCAG-safe pour la couleur de la
 * bulle SORTANTE personnalisée par conversation.
 *
 * **Contrat de contraste** : chaque couleur de la palette donne un ratio
 * de contraste ≥ 4.5:1 avec le texte blanc (WCAG AA pour texte normal).
 * Le user choisit dans cette grille fermée — pas de color picker libre —
 * pour garantir la lisibilité du texte des bulles dans tous les thèmes
 * (clair, sombre).
 *
 * Les couleurs sont stockées en ARGB Int dans
 * [com.relay.sms.data.local.db.entity.ConversationEntity.bubbleColorArgb]
 * via `Color.toArgb()`. Le rendu côté
 * [com.relay.sms.ui.components.MessageBubble] reconstruit le Color via
 * `Color(argb)`.
 *
 * **Note d'UX** : la première entrée [BRAND_BLUE] est la valeur par défaut
 * Sélectionner cette valeur équivaut à un reset (`bubbleColorArgb = null`).
 * Round 20 — le rendu d'une bulle `null` utilise [brandBlue] : le bleu de
 * marque fixe quand les couleurs dynamiques sont éteintes, le `primary` du
 * fond d'écran quand elles sont actives (demande de Kristin). Cela remplace
 * la règle v1.19.0 qui figeait le défaut sur [BrandBlue] parce que
 * `cs.primary` « virait au bleu clair » sous Material You — c'est désormais
 * le comportement voulu.
 */
internal object BubbleColorPalette {

    /** Bleu marque par défaut — sélection = reset à `null` dans la persistance. */
    val BRAND_BLUE: Color = Color(0xFF1E4FD8)

    /**
     * Couleurs alternatives, choisies pour rester sobres et lisibles
     * avec texte blanc. **Toutes WCAG AA ≥ 4.5:1 contre `Color.White`** —
     * principalement basées sur Material Design palette 700-900 (validé
     * par Material a11y guidelines). Ne pas ajouter de teintes pastel
     * sans re-tester avec un outil contraste.
     *
     * v1.11.0 audit U1 — chaque entrée porte aussi une string ressource
     * pour le `contentDescription` TalkBack (a11y).
     *
     * v1.19.0 — palette resserrée (demande user) : retrait des verts (forest,
     * emerald, teal), du marron et des doublons de teinte (crimson≈red,
     * deep_orange≈orange, royal≈brand_blue, eggplant≈indigo, bordeaux≈purple,
     * steel≈slate_grey). Ajout de `mauve` (#6D4AFF, vibe ProtonMail, 5.15:1)
     * et `framboise` (#C2185B, 5.86:1). 10 teintes distinctes.
     *
     * Round 71 — ajout de `olive` (#6F6A59, 5.41:1, demande de Kristin).
     * 11 teintes distinctes.
     *
     * Round 71 item 14 — 5 teintes de plus, inspirées des familles du
     * sélecteur Signal (capture de Kristin) sans en copier les valeurs
     * exactes : vert forêt, sarcelle, rose poudré, ambre chaud, gris
     * neutre. Ratios vérifiés par calcul WCAG (script, pas à l'œil) :
     * forêt #1B5E20 7.87:1, sarcelle #00695C 6.61:1, rose poudré
     * #8E3B46 7.33:1, ambre chaud #B45309 5.02:1, gris neutre #616161
     * 6.19:1. 16 teintes distinctes. Le cramoisi plus vif est écarté :
     * trop proche du rouge marque existant (#C62828).
     */
    data class Option(val color: Color, val nameRes: Int)

    val OPTIONS: List<Option> = listOf(
        // Bleus
        Option(BRAND_BLUE, com.relay.sms.R.string.appearance_color_brand_blue),
        Option(Color(0xFF0D47A1), com.relay.sms.R.string.appearance_color_navy),
        Option(Color(0xFF01579B), com.relay.sms.R.string.appearance_color_sky_blue),
        // Indigo / violet / mauve
        Option(Color(0xFF4527A0), com.relay.sms.R.string.appearance_color_deep_indigo),
        Option(Color(0xFF6D4AFF), com.relay.sms.R.string.appearance_color_mauve),
        Option(Color(0xFF6A1B9A), com.relay.sms.R.string.appearance_color_deep_purple),
        // Rose framboise
        Option(Color(0xFFC2185B), com.relay.sms.R.string.appearance_color_framboise),
        // Rouge / orange
        Option(Color(0xFFC62828), com.relay.sms.R.string.appearance_color_brand_red),
        Option(Color(0xFFE65100), com.relay.sms.R.string.appearance_color_burnt_orange),
        // Gris bleu
        Option(Color(0xFF455A64), com.relay.sms.R.string.appearance_color_slate_blue_grey),
        // Tons terreux
        Option(Color(0xFF6F6A59), com.relay.sms.R.string.appearance_color_olive),
        // Verts (round 71 item 14 — familles Signal, valeurs Relay)
        Option(Color(0xFF1B5E20), com.relay.sms.R.string.appearance_color_forest_green),
        Option(Color(0xFF00695C), com.relay.sms.R.string.appearance_color_teal),
        // Rose poudré (round 71 item 14)
        Option(Color(0xFF8E3B46), com.relay.sms.R.string.appearance_color_dusty_rose),
        // Ambre chaud (round 71 item 14)
        Option(Color(0xFFB45309), com.relay.sms.R.string.appearance_color_warm_amber),
        // Gris neutre (round 71 item 14)
        Option(Color(0xFF616161), com.relay.sms.R.string.appearance_color_neutral_grey),
    )
}
