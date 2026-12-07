/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.ui.components

// The departing-captions slot that lived here was removed
// 2026-12-06 (SMS group expansion flash, round 3): keeping
// non-leader captions under the first photo while they shrank
// duplicated each member's own caption during the spill, and
// the height animation it served jittered the texts above
// the group. Expansion is final-height with a transform
// grow/slide reveal now; each caption rides its own photo
// from the first expanded frame. This file stays as a stub
// so the removal rides the next push as a content change.
