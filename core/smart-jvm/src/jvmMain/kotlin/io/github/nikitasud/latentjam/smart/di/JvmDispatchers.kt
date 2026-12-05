/*
 * Copyright (c) 2026 LatentJam Project
 * SPDX-License-Identifier: Apache-2.0
 */
package io.github.nikitasud.latentjam.smart.di

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers

internal actual fun createPlatformSmartEngineDispatcher(): CoroutineDispatcher = Dispatchers.IO.limitedParallelism(1)

internal actual fun createPlatformMapLayoutDispatcher(): CoroutineDispatcher = Dispatchers.Default.limitedParallelism(1)
