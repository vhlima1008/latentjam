/*
 * Copyright (c) 2026 LatentJam Project
 * SPDX-License-Identifier: Apache-2.0
 */
package io.github.nikitasud.latentjam.smart

import io.github.nikitasud.latentjam.smart.text.ArtistKnowledge
import io.github.nikitasud.latentjam.smart.text.JvmOnnxTextEncoder
import io.github.nikitasud.latentjam.smart.text.MusicEntityResolver
import io.github.nikitasud.latentjam.smart.text.TextEncoder
import org.koin.core.module.Module
import org.koin.dsl.module
import java.util.Calendar
import java.util.GregorianCalendar
import kotlin.math.max

public actual fun heapHeadroomBytes(): Long {
    val runtime = Runtime.getRuntime()
    return max(0L, runtime.maxMemory() - (runtime.totalMemory() - runtime.freeMemory()))
}

public actual fun smartEngineBackendModule(): Module = module {
    single<EmbeddingBackend> { JvmEmbeddingBackend(get()) }
}

public actual fun smartChainInputsModule(): Module = module {
    single<SmartClock> {
        object : SmartClock {
            override fun timeFeatures(): FloatArray {
                val calendar = GregorianCalendar.getInstance()
                return io.github.nikitasud.latentjam.smart.chain.PredictorRuntime.timeFeatures(
                    hourOfDay = calendar.get(Calendar.HOUR_OF_DAY),
                    dayOfWeek = (calendar.get(Calendar.DAY_OF_WEEK) + 5) % 7,
                )
            }
        }
    }
}

internal fun modelDirectory(): java.nio.file.Path =
    System.getenv("LATENTJAM_MODEL_DIR")?.takeIf(String::isNotBlank)?.let(java.nio.file.Path::of)
        ?: java.nio.file.Path.of("/opt/latentjam/models")

internal fun modelBytes(name: String): ByteArray? =
    runCatching { modelDirectory().resolve(name).takeIf(java.nio.file.Files::isRegularFile)?.let(java.nio.file.Files::readAllBytes) }
        .getOrNull()

internal fun javaModelVersion(name: String): String? =
    runCatching { modelDirectory().resolve(name).takeIf(java.nio.file.Files::isRegularFile)?.let(java.nio.file.Files::readString)?.trim() }
        .getOrNull()

internal fun jvmTextAssetsModule(): Module = module {
    single<TextEncoder> { JvmOnnxTextEncoder() }
    single {
        MusicEntityResolver {
            modelBytes("music_entities_250k.bin")?.let { io.github.nikitasud.latentjam.smart.text.AssetBytes.of(it) }
        }
    }
    single {
        ArtistKnowledge(
            get(),
            loadPack = {
                modelBytes("artist_knowledge.bin")?.let { io.github.nikitasud.latentjam.smart.text.AssetBytes.of(it) }
            },
            loadAdapter = { modelBytes("artist_adapter.bin") },
        )
    }
}
