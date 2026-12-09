/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.ui.screens.settings

import android.graphics.Bitmap
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Edit
import androidx.compose.material.icons.outlined.PhotoCamera
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.layout.layoutId
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.relay.sms.R
import com.relay.sms.core.ext.formatPhoneNumberForDisplay
import com.relay.sms.data.local.datastore.OwnProfileStore
import com.relay.sms.profile.OwnProfileRepository
import com.relay.sms.ui.components.RelayAvatar
import com.relay.sms.ui.components.RelayDialog
import com.relay.sms.ui.components.RelayPillButton
import com.relay.sms.ui.components.RelayTextButton
import com.relay.sms.ui.components.RelayTextField
import com.relay.sms.ui.theme.RelayText
import kotlinx.coroutines.launch

/**
 * Round 74 — the own profile section at the TOP of the
 * Settings landing (mobile + tablet): the user's OWN avatar,
 * display name, and number — the same block as the Details
 * screen's header ([DetailsAvatarBlock] in the details panel:
 * 96dp avatar with the camera badge at its bottom-right, the
 * name under it, the number under that), adapted to Settings:
 * the badge opens the gallery picker or the camera.
 *
 * The name is DISPLAY-ONLY here — there is no input box. Until
 * the user sets a name, the placeholder "Your name" shows (in
 * the hint colour) and nothing is pushed to contacts: the
 * placeholder is never sent and never shown as the name. The
 * edit icon at the right of the name opens a popup to enter a
 * name; saving there is the ONLY path that writes (and pushes)
 * a name — an empty save clears it. The number is US-formatted,
 * and the gap below it matches the Details panel with an
 * encryption row (32dp: DetailsAvatarBlock bottom 8dp +
 * DetailsActionRows top 24dp).
 *
 * The avatar file comes from [OwnProfileRepository] (filesDir,
 * resized to at most 512 px); the name and hash come from
 * [profile] (DataStore). The phone is the source of truth — on
 * a linked device (tablet) the same section shows the hub's
 * profile, and an edit here goes through the write-back (see
 * [SettingsViewModel.setProfileName]).
 *
 * A picked image that is not a usable image fails soft:
 * [onInvalidAvatarPick] fires and the previous avatar stays
 * (the screen shows "That image couldn't be used").
 */
@Composable
internal fun ProfileSection(
    profile: OwnProfileStore.OwnProfile,
    avatarFilePath: String?,
    ownNumber: String?,
    onSaveName: (String?) -> Unit,
    onSaveAvatarUri: suspend (Uri) -> OwnProfileRepository.AvatarSaveResult,
    onSaveAvatarBitmap: suspend (Bitmap?) -> OwnProfileRepository.AvatarSaveResult,
    onRemoveAvatar: () -> Unit,
    onInvalidAvatarPick: () -> Unit,
) {
    val cs = MaterialTheme.colorScheme
    val scope = rememberCoroutineScope()
    var badgeMenuOpen by remember { mutableStateOf(false) }
    // True while a picked avatar is being resized/stored
    // (off Main, in the repository): spinner centred in the
    // avatar circle, badge inert until it finishes.
    var avatarProcessing by remember { mutableStateOf(false) }
    // The name popup: opened by the edit icon, pre-filled with
    // the current name (or empty). Saving there is the only path
    // that calls [onSaveName] — the "Your name" placeholder
    // never is.
    var editNameOpen by remember { mutableStateOf(false) }
    var nameDraft by remember { mutableStateOf("") }
    val nameFocusRequester = remember { FocusRequester() }
    val displayName = profile.displayName
    val galleryPicker = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.PickVisualMedia(),
    ) { uri: Uri? ->
        if (uri == null) return@rememberLauncherForActivityResult
        scope.launch {
            avatarProcessing = true
            try {
                val result = onSaveAvatarUri(uri)
                if (result is OwnProfileRepository.AvatarSaveResult.InvalidImage) {
                    onInvalidAvatarPick()
                }
            } finally {
                avatarProcessing = false
            }
        }
    }
    val cameraLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.TakePicturePreview(),
    ) { bitmap: Bitmap? ->
        scope.launch {
            avatarProcessing = true
            try {
                val result = onSaveAvatarBitmap(bitmap)
                if (result is OwnProfileRepository.AvatarSaveResult.InvalidImage) {
                    onInvalidAvatarPick()
                }
            } finally {
                avatarProcessing = false
            }
        }
    }
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(top = 24.dp, bottom = 32.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Box {
            RelayAvatar(
                label = profile.displayName ?: ownNumber ?: "",
                size = 96.dp,
                customUri = avatarFilePath,
                // The avatar file path never changes on a
                // re-pick; the hash does. Versioning the image
                // cache by it makes the new photo show as soon
                // as the save lands, instead of after leaving
                // and re-entering Settings.
                photoVersion = profile.avatarHashHex,
            )
            if (avatarProcessing) {
                Box(
                    modifier = Modifier
                        .size(96.dp)
                        .clip(CircleShape)
                        .background(cs.scrim.copy(alpha = 0.35f)),
                    contentAlignment = Alignment.Center,
                ) {
                    CircularProgressIndicator(
                        color = cs.onPrimary,
                        modifier = Modifier.size(36.dp),
                    )
                }
            }
            Box(
                modifier = Modifier
                    .align(Alignment.BottomEnd)
                    .size(28.dp)
                    .clip(CircleShape)
                    .background(cs.surface)
                    .clickable(enabled = !avatarProcessing) {
                        if (avatarFilePath == null) {
                            galleryPicker.launch(
                                PickVisualMediaRequest(
                                    ActivityResultContracts.PickVisualMedia.ImageOnly,
                                ),
                            )
                        } else {
                            badgeMenuOpen = true
                        }
                    }
                    .semantics { role = Role.Button },
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    Icons.Outlined.PhotoCamera,
                    contentDescription = stringResource(R.string.profile_change_avatar),
                    tint = cs.onSurfaceVariant,
                    modifier = Modifier.size(16.dp),
                )
            }
            DropdownMenu(
                expanded = badgeMenuOpen,
                onDismissRequest = { badgeMenuOpen = false },
            ) {
                DropdownMenuItem(
                    text = { Text(stringResource(R.string.appearance_pick_avatar)) },
                    onClick = {
                        badgeMenuOpen = false
                        galleryPicker.launch(
                            PickVisualMediaRequest(
                                ActivityResultContracts.PickVisualMedia.ImageOnly,
                            ),
                        )
                    },
                )
                DropdownMenuItem(
                    text = { Text(stringResource(R.string.profile_take_photo)) },
                    onClick = {
                        badgeMenuOpen = false
                        cameraLauncher.launch(null)
                    },
                )
                DropdownMenuItem(
                    text = { Text(stringResource(R.string.appearance_reset_avatar)) },
                    onClick = {
                        badgeMenuOpen = false
                        onRemoveAvatar()
                    },
                )
            }
        }
        Spacer(Modifier.height(12.dp))
        // Name row: the name centered, the edit icon at the
        // right end. A custom Layout keeps the row exactly as
        // tall as the name text (ThreadTitle, 21dp line height):
        // in a plain Box the 48dp IconButton set the height and
        // the centered name left 13.5dp of empty space below it,
        // so the rendered name-to-number gap was 17.5dp against
        // the Details panel's 4dp (same styles, number padded
        // 4dp under a 21dp name line). Here the pen overlays the
        // name line without adding height, so the gap matches
        // Details exactly. The pen's centre lines up with the
        // Settings rows' chevron centres, measured from the
        // code: a chevron sits inside a group segment inset
        // 16dp from the screen edge (RelayGroupItem), the row
        // pads 16dp more (RelaySettingRow), and the 24dp
        // chevron's centre is 12dp further in — 44dp from the
        // right edge in all. The pen's 48dp IconButton is
        // placed with a 20dp end offset, so its centre (and
        // the 20dp pen glyph's centre) is 20 + 24 = 44dp from
        // the edge, on the chevron line. (The old 6dp offset
        // put the centre at 30dp, visibly right of the
        // chevrons in Kristin's crop.) The name's 64dp side
        // padding keeps a long name clear of the pen.
        Layout(
            modifier = Modifier.fillMaxWidth(),
            content = {
                Text(
                    text = displayName?.takeIf { it.isNotBlank() }
                        ?: stringResource(R.string.profile_display_name_placeholder),
                    style = RelayText.ThreadTitle,
                    color = if (displayName.isNullOrBlank()) cs.onSurfaceVariant else cs.onSurface,
                    textAlign = TextAlign.Center,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier
                        .layoutId("name")
                        .padding(horizontal = 64.dp),
                )
                IconButton(
                    onClick = {
                        nameDraft = profile.displayName ?: ""
                        editNameOpen = true
                    },
                    modifier = Modifier.layoutId("pen"),
                ) {
                    Icon(
                        Icons.Outlined.Edit,
                        contentDescription = stringResource(R.string.action_edit),
                        tint = cs.onSurfaceVariant,
                        modifier = Modifier.size(20.dp),
                    )
                }
            },
        ) { measurables, constraints ->
            val loose = constraints.copy(minWidth = 0, minHeight = 0)
            val name = measurables.first { it.layoutId == "name" }.measure(loose)
            val pen = measurables.first { it.layoutId == "pen" }.measure(loose)
            layout(constraints.maxWidth, name.height) {
                name.placeRelative((constraints.maxWidth - name.width) / 2, 0)
                pen.placeRelative(
                    constraints.maxWidth - 20.dp.roundToPx() - pen.width,
                    (name.height - pen.height) / 2,
                )
            }
        }
        if (ownNumber != null) {
            Text(
                text = ownNumber.formatPhoneNumberForDisplay(),
                style = RelayText.Timestamp,
                color = cs.onSurfaceVariant,
                textAlign = TextAlign.Center,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.padding(top = 4.dp, start = 32.dp, end = 32.dp),
            )
        }
    }
    if (editNameOpen) {
        // Autofocus the field when the popup opens (UX standard).
        LaunchedEffect(Unit) { nameFocusRequester.requestFocus() }
        RelayDialog(
            onDismissRequest = { editNameOpen = false },
            title = stringResource(R.string.profile_display_name_placeholder),
            content = {
                RelayTextField(
                    value = nameDraft,
                    onValueChange = { nameDraft = it },
                    placeholder = stringResource(R.string.profile_display_name_hint),
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
                    keyboardActions = KeyboardActions(onDone = {
                        onSaveName(nameDraft.ifBlank { null })
                        editNameOpen = false
                    }),
                    focusRequester = nameFocusRequester,
                    modifier = Modifier.fillMaxWidth(),
                )
            },
            confirmButton = {
                RelayPillButton(
                    text = stringResource(R.string.action_save),
                    onClick = {
                        onSaveName(nameDraft.ifBlank { null })
                        editNameOpen = false
                    },
                )
            },
            dismissButton = {
                RelayTextButton(
                    text = stringResource(R.string.action_cancel),
                    onClick = { editNameOpen = false },
                )
            },
        )
    }
}
