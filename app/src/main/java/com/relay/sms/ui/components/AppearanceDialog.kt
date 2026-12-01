/*
 * Copyright 2026 Relay Messaging (modifications). Relay's modifications
 * to this file are proprietary to Relay Messaging and are not licensed
 * under the Apache License 2.0. See LICENSE-RELAY for the terms. The
 * original work is copyright its respective holders and is licensed
 * under the Apache License 2.0. See LICENSE.
 */

package com.relay.sms.ui.components

import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import coil.compose.AsyncImage
import com.relay.sms.R
import com.relay.sms.ui.theme.BackgroundChoice
import com.relay.sms.ui.theme.BubbleColorPalette
import com.relay.sms.ui.theme.BubbleGradient
import com.relay.sms.ui.theme.ConversationBackground
import com.relay.sms.ui.theme.brandBlue
import com.relay.sms.ui.theme.onBrandBlue
import java.io.File

/**
 * Chat colors and background — the per-conversation outgoing-bubble colour picker,
 * the desktop picker's mobile twin (same name, same swatch
 * presentation). The user picks one of [BubbleColorPalette.OPTIONS]
 * (a WCAG-safe palette, no free picker, so white text always
 * contrasts); BRAND_BLUE means "default" and saves as `null`.
 *
 * Round 71 item 14 — a second section picks a GRADIENT instead
 * ([BubbleGradient.GRADIENTS]): a subtle viewport-anchored shading
 * of the outgoing bubbles (top visible bubble darker, bottom
 * visible lighter — see [BubbleGradient]). A gradient and a solid
 * colour are mutually exclusive: picking one clears the other, and
 * picking BRAND_BLUE clears both. The gradient saves as its preset
 * id (`bubbleGradientId`); the solid saves as its ARGB.
 *
 * The contact avatar used to live here too (v1.11.0); it moved to
 * the camera badge on the details side panel's avatar, which owns
 * the gallery pick + persistable-URI flow now.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun AppearanceDialog(
    currentBubbleColorArgb: Int?,
    onDismiss: () -> Unit,
    onConfirm: (bubbleColorArgb: Int?, bubbleGradientId: String?) -> Unit,
    /** Round 71 item 14 — the conversation's current gradient preset id, or null. */
    currentBubbleGradientId: String? = null,
    /**
     * Round 71 item 14 — notes have no gradient (their colour does
     * not sync and their bubbles never interpolate): the gradient
     * section is hidden for them instead of showing a pick that
     * would be silently dropped.
     */
    showGradients: Boolean = true,
    /**
     * Round 71 (item 15) — the conversation's current custom
     * background, or null for the default theme background. The
     * Background section only renders when [onBackgroundConfirm]
     * is given (notes pass none: backgrounds are per-conversation
     * threads only, like gradients). [currentBackgroundImageFile]
     * is the resolved stored image file for the preview, or null.
     */
    currentBackground: ConversationBackground? = null,
    currentBackgroundImageFile: File? = null,
    onBackgroundConfirm: ((BackgroundChoice) -> Unit)? = null,
) {
    val palette = BubbleColorPalette.OPTIONS
    // BRAND_BLUE en première position = sélection équivalente à reset (null
    // → bleu marque). On normalise le state local au défaut si current=null.
    var pickedColor by remember(currentBubbleColorArgb) {
        mutableStateOf(currentBubbleColorArgb?.let { Color(it) } ?: BubbleColorPalette.BRAND_BLUE)
    }
    // Round 71 item 14 — the picked gradient preset id, or null for a
    // solid colour. The two sections are one radio group: picking in
    // one clears the other (see the onClick handlers below).
    var pickedGradientId by remember(currentBubbleGradientId) {
        mutableStateOf(currentBubbleGradientId)
    }
    // Round 71 (item 15) — the Background section's own picks. An
    // image and a solid colour exclude each other (picking one
    // clears the other); [pickedBrightness] is null until the user
    // drags the slider, which means "per-theme default". Picking a
    // new image resets it to that default. [backgroundCleared]
    // is the Remove button. The section only reports on Save when
    // something here actually changed, so a colour-only Save never
    // resets a background.
    var pickedBgColorArgb: Int? by remember(currentBackground) {
        mutableStateOf(currentBackground?.colorArgb)
    }
    var pendingImageUri: Uri? by remember { mutableStateOf(null) }
    var pickedBrightness: Float? by remember(currentBackground) {
        mutableStateOf(currentBackground?.brightness)
    }
    var backgroundCleared: Boolean by remember(currentBackground) { mutableStateOf(false) }
    val imagePicker = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.PickVisualMedia(),
    ) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        pendingImageUri = uri
        pickedBgColorArgb = null
        backgroundCleared = false
        pickedBrightness = null
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.appearance_dialog_title)) },
        text = {
            // Three sections now (colours, gradients, background):
            // scroll so the picker stays usable on small screens.
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState()),
            ) {
                Text(
                    text = stringResource(R.string.appearance_section_bubble_color),
                    style = MaterialTheme.typography.titleSmall,
                )
                Spacer(Modifier.height(8.dp))
                // v1.11.0 audit U3 — FlowRow pour s'adapter aux petits écrans
                // (320dp Galaxy A03s, Redmi 9A) où 8 × 36dp chips dépassaient
                // la largeur disponible dans un AlertDialog (margins 48dp).
                val pickedArgb = pickedColor.toArgb()
                // The solids and the gradients are ONE radio group in ONE
                // row now (no separate "Gradient" section): the gradient
                // chips sit after the solids, and their stronger chip
                // shading (see GradientChip) makes them read as gradients
                // at a glance. Hidden for notes ([showGradients] = false).
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    palette.forEach { option ->
                        val name = stringResource(option.nameRes)
                        // Round 71 item 14 — no solid shows selected
                        // while a gradient is picked: the two sections
                        // are one radio group.
                        val isSelected = pickedGradientId == null &&
                            option.color.toArgb() == pickedArgb
                        // Round 20 — the BRAND_BLUE chip means "default", and
                        // the default bubble is dynamic when dynamic colours
                        // are on, so the chip previews [brandBlue] (with its
                        // [onBrandBlue] check) instead of the fixed `#1E4FD8`.
                        // The pick itself still stores BRAND_BLUE, which the
                        // save below maps back to `null` (reset to default).
                        val isBrandDefault = option.color == BubbleColorPalette.BRAND_BLUE
                        ColorChip(
                            color = if (isBrandDefault) brandBlue() else option.color,
                            checkTint = if (isBrandDefault) onBrandBlue() else Color.White,
                            selected = isSelected,
                            contentName = name,
                            onClick = {
                                pickedColor = option.color
                                pickedGradientId = null
                            },
                        )
                    }
                    // The gradient chips: the same closed picker, one
                    // circle shading top → bottom, like the thread
                    // does. Picking a gradient clears the solid pick;
                    // the confirm below saves the preset id with a
                    // null colour. No free picker here either.
                    if (showGradients) {
                        BubbleGradient.GRADIENTS.forEach { preset ->
                            val name = stringResource(preset.nameRes)
                            GradientChip(
                                preset = preset,
                                selected = pickedGradientId == preset.id,
                                contentName = name,
                                onClick = { pickedGradientId = preset.id },
                            )
                        }
                    }
                }
                // Round 71 (item 15) — the Background section: an
                // image from the device (the primary custom
                // background), a solid colour from the same preset
                // palette, or Remove back to the default. The
                // brightness slider and the live preview only show
                // for an image background — a solid colour is flat
                // and needs no dimming. Hidden for notes (no
                // [onBackgroundConfirm]).
                if (onBackgroundConfirm != null) {
                    val hasBackground = currentBackground != null ||
                        pendingImageUri != null || pickedBgColorArgb != null
                    // A stored image shows only when no solid colour
                    // is picked over it; a pending pick always shows.
                    val storedImageVisible = currentBackground?.imagePath != null &&
                        pickedBgColorArgb == null
                    val showsImage = !backgroundCleared &&
                        (pendingImageUri != null || storedImageVisible)
                    Spacer(Modifier.height(16.dp))
                    Text(
                        text = stringResource(R.string.appearance_section_background),
                        style = MaterialTheme.typography.titleSmall,
                    )
                    Spacer(Modifier.height(8.dp))
                    if (showsImage) {
                        BackgroundPreview(
                            imageModel = pendingImageUri ?: currentBackgroundImageFile,
                            brightness = pickedBrightness,
                        )
                        Spacer(Modifier.height(8.dp))
                        Text(
                            text = stringResource(R.string.appearance_background_brightness),
                            style = MaterialTheme.typography.titleSmall,
                        )
                        Slider(
                            value = pickedBrightness ?: ConversationBackground.DEFAULT_BRIGHTNESS,
                            onValueChange = { pickedBrightness = it },
                            valueRange = 0f..1f,
                        )
                    }
                    // The background colour swatches: the same preset
                    // palette, no label — the section title above
                    // already says what they are.
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        palette.forEach { option ->
                            val name = stringResource(option.nameRes)
                            val isBrandDefault = option.color == BubbleColorPalette.BRAND_BLUE
                            ColorChip(
                                color = if (isBrandDefault) brandBlue() else option.color,
                                checkTint = if (isBrandDefault) onBrandBlue() else Color.White,
                                selected = pickedBgColorArgb == option.color.toArgb(),
                                contentName = name,
                                onClick = {
                                    pickedBgColorArgb = option.color.toArgb()
                                    pendingImageUri = null
                                    backgroundCleared = false
                                },
                            )
                        }
                    }
                    Spacer(Modifier.height(12.dp))
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        OutlinedButton(
                            onClick = {
                                imagePicker.launch(
                                    PickVisualMediaRequest(
                                        ActivityResultContracts.PickVisualMedia.ImageOnly,
                                    ),
                                )
                            },
                            shape = RoundedCornerShape(50),
                        ) {
                            Text(stringResource(R.string.appearance_background_choose_image))
                        }
                        if (hasBackground && !backgroundCleared) {
                            TextButton(
                                onClick = {
                                    backgroundCleared = true
                                    pickedBgColorArgb = null
                                    pendingImageUri = null
                                    pickedBrightness = null
                                },
                                shape = RoundedCornerShape(50),
                            ) {
                                Text(stringResource(R.string.appearance_background_clear))
                            }
                        }
                    }
                }
            }
        },
        confirmButton = {
            // Feedback round 7 — pill shape, non-bold label, like the other
            // large buttons app-wide.
            Button(
                onClick = {
                    // Sélection BRAND_BLUE = équivalent à reset couleur côté persistance.
                    // Round 71 item 14 — the gradient wins when one is
                    // picked: it saves with a null colour (mutually
                    // exclusive). Otherwise a solid saves with a null
                    // gradient, and BRAND_BLUE clears both.
                    val gradientToSave = pickedGradientId
                    val argbToSave = when {
                        gradientToSave != null -> null
                        pickedColor.toArgb() == BubbleColorPalette.BRAND_BLUE.toArgb() -> null
                        else -> pickedColor.toArgb()
                    }
                    onConfirm(argbToSave, gradientToSave)
                    // Round 71 (item 15) — the background only
                    // reports when the section was actually touched,
                    // so a colour/gradient-only Save never resets
                    // it. The choice carries the slider value with
                    // an image; a new image resets it to the
                    // per-theme default (`null`) unless dragged.
                    val newImageUri = pendingImageUri
                    val newBgColorArgb = pickedBgColorArgb
                    val backgroundTouched = backgroundCleared || newImageUri != null ||
                        newBgColorArgb != currentBackground?.colorArgb ||
                        pickedBrightness != currentBackground?.brightness
                    if (backgroundTouched) {
                        val choice = when {
                            backgroundCleared -> BackgroundChoice.None
                            newImageUri != null ->
                                BackgroundChoice.NewImage(newImageUri, pickedBrightness)
                            newBgColorArgb != null ->
                                BackgroundChoice.SolidColor(newBgColorArgb)
                            currentBackground?.imagePath != null ->
                                BackgroundChoice.KeepImage(pickedBrightness)
                            else -> BackgroundChoice.None
                        }
                        onBackgroundConfirm?.invoke(choice)
                    }
                },
                shape = RoundedCornerShape(50),
                colors = ButtonDefaults.buttonColors(
                    containerColor = brandBlue(),
                    contentColor = onBrandBlue(),
                ),
            ) {
                Text(
                    stringResource(R.string.action_save),
                    fontWeight = FontWeight.Normal,
                )
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss, shape = RoundedCornerShape(50)) {
                Text(stringResource(R.string.action_cancel))
            }
        },
    )
}

/**
 * Round 71 (item 15) — the live preview for the Background
 * section: the image (a freshly picked URI, else the stored file)
 * with the current dimming overlay on top, so dragging the
 * brightness slider shows the dimming change right here in the
 * picker — the thread behind the dialog is covered while it is
 * open, so an in-dialog preview is the live feedback. The same
 * [ConversationBackground] overlay math as the thread itself, so
 * the preview never disagrees with the render.
 */
@Composable
private fun BackgroundPreview(
    imageModel: Any?,
    brightness: Float?,
) {
    val isDark = MaterialTheme.colorScheme.background.luminance() < 0.5f
    val preview = ConversationBackground(imagePath = "preview", brightness = brightness)
    val alpha = preview.overlayAlpha(isDark) ?: 0f
    val overlay = preview.overlayColor(isDark)
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .height(120.dp)
            .clip(RoundedCornerShape(12.dp)),
    ) {
        if (imageModel != null) {
            AsyncImage(
                model = imageModel,
                contentDescription = null,
                contentScale = ContentScale.Crop,
                modifier = Modifier.fillMaxSize(),
            )
        }
        if (overlay != null && alpha > 0f) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(overlay.copy(alpha = alpha)),
            )
        }
    }
}

/**
 * Round 71 item 14 — a gradient swatch for the picker: the same
 * 36dp circle as [ColorChip], but filled with the preset's own
 * vertical gradient (top colour at the top, bottom colour at the
 * bottom — the direction the thread shades), so the swatch previews
 * what the thread will look like. Same TalkBack shape as a solid
 * chip (name + "selected", radio-button role); the check is white,
 * like on every palette colour (both gradient ends are calibrated
 * WCAG AA against white).
 */
@Composable
private fun GradientChip(
    preset: BubbleGradient.Preset,
    selected: Boolean,
    contentName: String,
    onClick: () -> Unit,
) {
    val borderColor = MaterialTheme.colorScheme.onSurface
    val selectedSuffix = if (selected) {
        " " + stringResource(com.relay.sms.R.string.appearance_color_selected)
    } else {
        ""
    }
    // The chip gradient is deliberately STRONGER than the thread
    // gradient: the preset's two ends are close (same family, a small
    // lightness step — the thread gradient is subtle by design, and
    // both ends must stay WCAG AA vs white text), so at 36dp the
    // chip read as a flat solid. Pushing the top toward black and
    // the bottom toward white by 30% makes the chip clearly read as
    // a gradient at a glance, in the same hue family. The BUBBLE
    // gradient is unchanged — only the picker's preview is stronger.
    val chipTop = lerp(preset.top, Color.Black, 0.3f)
    val chipBottom = lerp(preset.bottom, Color.White, 0.3f)
    Box(
        modifier = Modifier
            .size(36.dp)
            .semantics {
                contentDescription = contentName + selectedSuffix
                this.selected = selected
                role = Role.RadioButton
            }
            .background(
                Brush.linearGradient(colors = listOf(chipTop, chipBottom)),
                CircleShape,
            )
            .then(
                if (selected) Modifier.border(
                    width = 2.dp,
                    color = borderColor,
                    shape = CircleShape,
                ) else Modifier,
            )
            .clickable(onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        if (selected) {
            Icon(
                painter = painterResource(R.drawable.ic_checkmark),
                contentDescription = null,
                tint = Color.White,
                modifier = Modifier.size(20.dp),
            )
        }
    }
}

@Composable
private fun ColorChip(
    color: Color,
    selected: Boolean,
    contentName: String,
    onClick: () -> Unit,
    /**
     * Round 20 — tint of the check on a selected chip. White by default
     * (every palette colour is calibrated against white); the caller passes
     * [onBrandBlue] for the BRAND_BLUE chip, whose fill is the dynamic
     * primary when dynamic colours are on.
     */
    checkTint: Color = Color.White,
) {
    val borderColor = MaterialTheme.colorScheme.onSurface
    // v1.11.0 audit U1 — a11y TalkBack : un Box cliquable sans nom n'est pas
    // accessible aux malvoyants. On pose un contentDescription explicite +
    // role + selected pour que TalkBack annonce "Bleu marque, sélectionnée"
    // au lieu de "non étiqueté".
    val selectedSuffix = if (selected) {
        " " + stringResource(com.relay.sms.R.string.appearance_color_selected)
    } else {
        ""
    }
    Box(
        modifier = Modifier
            .size(36.dp)
            .semantics {
                contentDescription = contentName + selectedSuffix
                this.selected = selected
                role = Role.RadioButton
            }
            .background(color, CircleShape)
            .then(
                if (selected) Modifier.border(
                    width = 2.dp,
                    color = borderColor,
                    shape = CircleShape,
                ) else Modifier,
            )
            .clickable(onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        if (selected) {
            Icon(
                painter = painterResource(R.drawable.ic_checkmark),
                contentDescription = null,
                tint = checkTint,
                modifier = Modifier.size(20.dp),
            )
        }
    }
}
