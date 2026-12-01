/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.ui.components

import androidx.compose.ui.graphics.Color

/**
 * Round 71 — one group member's avatar, as a message bubble or the
 * typing row shows it: the contact photo when known, else initials
 * from the label ([RelayAvatar] renders both, the grey person glyph
 * when the sender is not a contact at all).
 *
 * Measured on Kristin's group screenshot (390x869, dark mode): the
 * circles are 27px across and the header avatar beside them is
 * 36px for a 37dp circle in code, so 1dp is ~0.97px in the image
 * and the circles are 28dp. The message avatar's centre sits 4dp
 * right and 8dp above the bubble's bottom-left corner, so it
 * overlaps the corner and hangs 6dp below the bubble's bottom edge;
 * the typing avatars overlap each other by 6px (~6dp), each one
 * starting 22dp after the previous.
 * Round 72 — the message avatar grows to 32dp (her design's
 * avatar is slightly bigger than the built 28dp one; the typing
 * avatars keep 28dp), its centre 8dp right and 8dp above the
 * corner, hanging 10dp below the bottom edge.
 *
 * [ringColor] is the cut-out ring's colour (see
 * [ConversationBackground.avatarRingColor]): `null` = the theme
 * background ring (the default), a colour = the ring in that
 * colour (a solid background colour, where the cut-out still works
 * and the ring stays invisible on the background itself), and
 * [Color.Transparent] = no ring at all — over a background IMAGE,
 * where a flat ring would paint a halo over the photo. Round 72 —
 * the "ring" is a solid backing circle BEHIND the avatar, not a
 * border stroke on top of it (the stroke rendered pixelated on
 * black); the three colour cases are unchanged. The ring
 * rides the avatar (not a bubble parameter) because the bubbles
 * sit at Detekt's 20-parameter limit and the next addition there
 * needs a bundle: the avatar IS the bundle.
 *
 * Lives in its own file because Detekt's MatchingDeclarationName
 * counts only the public class-like top-level declaration: a
 * shared type in a file named after a composable trips it.
 */
data class GroupMessageAvatar(
    val label: String,
    val photoUri: String?,
    val isUnknownContact: Boolean,
    val ringColor: Color? = null,
)
