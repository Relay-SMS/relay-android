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
import androidx.compose.material.icons.outlined.PhotoCamera
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.relay.sms.R
import com.relay.sms.data.local.datastore.OwnProfileStore
import com.relay.sms.profile.OwnProfileRepository
import com.relay.sms.ui.components.RelayAvatar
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
 * the name is EDITABLE here (a text field, saved on Done or
 * when focus leaves), and the badge opens the gallery picker
 * or the camera.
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
    val focusManager = LocalFocusManager.current
    var badgeMenuOpen by remember { mutableStateOf(false) }
    // The name field holds its own text until saved: typing
    // must not write DataStore on every keystroke (each write
    // would push the profile to every encrypted peer).
    var nameText by remember(profile.displayName) { mutableStateOf(profile.displayName ?: "") }
    var nameDirty by remember { mutableStateOf(false) }
    fun saveNameIfDirty() {
        if (!nameDirty) return
        nameDirty = false
        onSaveName(nameText.ifBlank { null })
    }
    // Leaving the screen (back, or a sub-screen) saves a
    // still-dirty name — typing a name and backing out without
    // Done must not lose it.
    androidx.compose.runtime.DisposableEffect(Unit) {
        onDispose { saveNameIfDirty() }
    }
    val galleryPicker = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.PickVisualMedia(),
    ) { uri: Uri? ->
        if (uri == null) return@rememberLauncherForActivityResult
        scope.launch {
            val result = onSaveAvatarUri(uri)
            if (result is OwnProfileRepository.AvatarSaveResult.InvalidImage) {
                onInvalidAvatarPick()
            }
        }
    }
    val cameraLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.TakePicturePreview(),
    ) { bitmap: Bitmap? ->
        scope.launch {
            val result = onSaveAvatarBitmap(bitmap)
            if (result is OwnProfileRepository.AvatarSaveResult.InvalidImage) {
                onInvalidAvatarPick()
            }
        }
    }
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(top = 24.dp, bottom = 8.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Box {
            RelayAvatar(
                label = profile.displayName ?: ownNumber ?: "",
                size = 96.dp,
                customUri = avatarFilePath,
            )
            Box(
                modifier = Modifier
                    .align(Alignment.BottomEnd)
                    .size(28.dp)
                    .clip(CircleShape)
                    .background(cs.surface)
                    .clickable {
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
        RelayTextField(
            value = nameText,
            onValueChange = { value ->
                nameText = value
                nameDirty = true
            },
            placeholder = stringResource(R.string.profile_display_name_hint),
            singleLine = true,
            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
            keyboardActions = KeyboardActions(onDone = {
                saveNameIfDirty()
                focusManager.clearFocus()
            }),
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 32.dp),
        )
        if (ownNumber != null) {
            Text(
                text = ownNumber,
                style = RelayText.Timestamp,
                color = cs.onSurfaceVariant,
                textAlign = TextAlign.Center,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.padding(top = 8.dp, start = 32.dp, end = 32.dp),
            )
        }
    }
}
