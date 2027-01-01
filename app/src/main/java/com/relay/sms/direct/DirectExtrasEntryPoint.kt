/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.direct

import dagger.hilt.EntryPoint
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent

/**
 * Hilt entry point for the direct-extras manager where the
 * constructor is at the Detekt parameter cap (thread
 * ViewModel). Callers resolve lazily and treat failure as
 * "no direct channel" (JVM unit tests with a mocked context).
 */
@EntryPoint
@InstallIn(SingletonComponent::class)
interface DirectExtrasEntryPoint {

    fun directExtrasManager(): DirectExtrasManager

    fun wholeFileDirectSender(): WholeFileDirectSender

    fun directStreamProgressStore(): DirectStreamProgressStore

    fun directMediaReceiver(): DirectMediaReceiver
}
