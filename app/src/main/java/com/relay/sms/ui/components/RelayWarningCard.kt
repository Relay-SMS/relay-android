/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.relay.sms.R
import com.relay.sms.ui.theme.RelayText

/**
 * Shared warning card (Kristin 2026-12-22, screenshot spec): soft
 * error-tinted surface, 24dp corners, small icon-in-circle + small
 * title on the top row, body under it, and right-aligned actions
 * (text action, then a filled pill) when the warning has any.
 * No large headline. The X renders only when [onDismiss] is given,
 * so ongoing states (carrier cooldown, safety timer) cannot be
 * dismissed away. Colours are the scheme error container pair, so
 * light mode is the screenshot's pale pink with dark text and dark
 * mode is the deep red container with pale text.
 */
@Composable
fun RelayWarningCard(
    icon: ImageVector,
    title: String,
    body: String,
    modifier: Modifier = Modifier,
    onClick: (() -> Unit)? = null,
    onDismiss: (() -> Unit)? = null,
    secondaryActionText: String? = null,
    onSecondaryAction: (() -> Unit)? = null,
    primaryActionText: String? = null,
    onPrimaryAction: (() -> Unit)? = null,
) {
    val scheme = MaterialTheme.colorScheme
    Column(
        modifier = modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(24.dp))
            .background(scheme.errorContainer)
            .then(
                if (onClick != null) {
                    Modifier
                        .clickable(onClick = onClick)
                        .semantics { role = Role.Button }
                } else {
                    Modifier
                },
            )
            .padding(start = 20.dp, end = 20.dp, top = 16.dp, bottom = 20.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Box(
                modifier = Modifier
                    .size(28.dp)
                    .clip(CircleShape)
                    .background(scheme.error),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    imageVector = icon,
                    contentDescription = null,
                    tint = scheme.onError,
                    modifier = Modifier.size(16.dp),
                )
            }
            Text(
                text = title,
                style = RelayText.Preview.copy(fontWeight = FontWeight.Medium),
                color = scheme.onErrorContainer,
                modifier = Modifier
                    .weight(1f)
                    .padding(start = 10.dp),
            )
            if (onDismiss != null) {
                Box(
                    modifier = Modifier
                        .size(32.dp)
                        .clip(CircleShape)
                        .clickable(onClick = onDismiss)
                        .semantics { role = Role.Button },
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        imageVector = Icons.Outlined.Close,
                        contentDescription = stringResource(
                            R.string.conversations_contacts_banner_dismiss,
                        ),
                        tint = scheme.onErrorContainer,
                        modifier = Modifier.size(20.dp),
                    )
                }
            }
        }
        Spacer(Modifier.height(10.dp))
        Text(
            text = body,
            style = RelayText.Preview.copy(fontSize = 15.sp, lineHeight = 21.sp),
            color = scheme.onErrorContainer.copy(alpha = 0.85f),
        )
        if (secondaryActionText != null || primaryActionText != null) {
            Spacer(Modifier.height(12.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.End,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (secondaryActionText != null && onSecondaryAction != null) {
                    TextButton(
                        onClick = onSecondaryAction,
                        modifier = Modifier.heightIn(min = 40.dp),
                        colors = ButtonDefaults.textButtonColors(
                            contentColor = scheme.error,
                        ),
                        contentPadding = PaddingValues(horizontal = 16.dp),
                    ) {
                        Text(
                            text = secondaryActionText,
                            style = RelayText.ButtonText.copy(
                                fontWeight = FontWeight.Medium,
                                fontSize = 15.sp,
                            ),
                        )
                    }
                }
                if (primaryActionText != null && onPrimaryAction != null) {
                    Button(
                        onClick = onPrimaryAction,
                        modifier = Modifier.heightIn(min = 40.dp),
                        shape = RoundedCornerShape(50),
                        colors = ButtonDefaults.buttonColors(
                            containerColor = scheme.error,
                            contentColor = scheme.onError,
                        ),
                        contentPadding = PaddingValues(
                            horizontal = 20.dp,
                            vertical = 10.dp,
                        ),
                    ) {
                        Text(
                            text = primaryActionText,
                            style = RelayText.ButtonText.copy(
                                fontWeight = FontWeight.Medium,
                                fontSize = 15.sp,
                            ),
                        )
                    }
                }
            }
        }
    }
}
