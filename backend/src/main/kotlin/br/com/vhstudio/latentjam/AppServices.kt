/*
 * Copyright (c) 2026 LatentJam Project
 * SPDX-License-Identifier: Apache-2.0
 */
package br.com.vhstudio.latentjam

import br.com.vhstudio.latentjam.music.CatalogRepository
import br.com.vhstudio.latentjam.music.IndexJobManager
import br.com.vhstudio.latentjam.music.LibraryScanner
import br.com.vhstudio.latentjam.music.PostgresIndexStore
import br.com.vhstudio.latentjam.music.UserMusicRepository
import br.com.vhstudio.latentjam.metadata.MetadataService
import br.com.vhstudio.latentjam.security.AuthService
import br.com.vhstudio.latentjam.recommendations.RecommendationRepository
import br.com.vhstudio.latentjam.recommendations.RecommendationService
import io.github.nikitasud.latentjam.smart.AUDIO_MODEL_VERSION
import io.github.nikitasud.latentjam.smart.IndexStore
import io.github.nikitasud.latentjam.smart.SimilarityEngine
import io.github.nikitasud.latentjam.smart.SmartEngineConfig
import io.github.nikitasud.latentjam.smart.smartChainInputsModule
import io.github.nikitasud.latentjam.smart.smartEngineBackendModule
import io.github.nikitasud.latentjam.smart.text.smartTextEncoderModule
import io.github.nikitasud.latentjam.smart.di.smartEngineBTextQualifier
import io.github.nikitasud.latentjam.smart.di.smartEnergyQualifier
import io.github.nikitasud.latentjam.smart.di.smartEngineModule
import io.github.nikitasud.latentjam.smart.di.smartTextIndexQualifier
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import org.koin.core.KoinApplication
import org.koin.core.context.startKoin
import org.koin.core.qualifier.named
import org.koin.dsl.module
import java.util.concurrent.atomic.AtomicBoolean
import javax.sql.DataSource

internal class AppServices(val config: AppConfig) : AutoCloseable {
    val database = Database(config)
    val dataSource: DataSource = database.dataSource
    val catalog = CatalogRepository(dataSource)
    val scanner = LibraryScanner(config, catalog)
    val userMusic = UserMusicRepository(dataSource)
    val auth = AuthService(config, dataSource)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val koinApplication: KoinApplication
    val engine: SimilarityEngine
    val indexJobs: IndexJobManager
    val metadata: MetadataService
    val recommendations: RecommendationService
    private val initialized = AtomicBoolean(false)

    init {
        database.migrate()
        koinApplication = startKoin {
            allowOverride(true)
            modules(
                smartEngineModule,
                smartEngineBackendModule(),
                smartTextEncoderModule(),
                smartChainInputsModule(),
                module {
                    single { config }
                    single<DataSource> { dataSource }
                    single<SmartEngineConfig> {
                        SmartEngineConfig(
                            embeddingDim = 960,
                            modelVersion = AUDIO_MODEL_VERSION,
                            continueAfterExhaustion = true,
                            judgedScoring = true,
                            artistRunPenalty = 1f,
                            queueClassPenalty = 1f,
                            artistSets = true,
                            themeWeights = listOf(0.6910f, 0.5599f, 1.6095f, 0f, 0.8016f, 0.0988f, 1.0009f, -3.2116f),
                            themeSlots = 25,
                            themeBonus = 1.5f,
                            judgedCorrection = false,
                            engineB = true,
                        )
                    }
                    single<IndexStore> { PostgresIndexStore(get(), "audio") }
                    single<IndexStore>(smartTextIndexQualifier) { PostgresIndexStore(get(), "text") }
                    single<IndexStore>(smartEnergyQualifier) { PostgresIndexStore(get(), "energy") }
                    single<IndexStore>(smartEngineBTextQualifier) { PostgresIndexStore(get(), "semantic_text") }
                    // Layout state is platform presentation data and is not used in the Web experience.
                },
            )
        }
        engine = koinApplication.koin.get()
        metadata = MetadataService(config.metadata, dataSource, catalog, scanner, scope)
        metadata.repository.syncLocalCatalog(catalog.allAvailable())
        indexJobs = IndexJobManager(config, dataSource, catalog, scanner, engine, scope, metadata.repository)
        recommendations = RecommendationService(
            RecommendationRepository(dataSource), catalog, userMusic, metadata, engine, config.musicRoot, scope, ::ensureEngine,
        )
        metadata.start()
        scope.launch {
            runCatching { engine.initialize().getOrThrow() }
                .onSuccess { initialized.set(true) }
                .onFailure { failure ->
                    System.err.println("LatentJam SMART initialization failed: ${failure::class.simpleName}")
                }
        }
    }

    suspend fun ensureEngine() {
        if (initialized.get()) return
        engine.initialize().getOrElse { throw IllegalStateException("SMART engine is unavailable", it) }
        initialized.set(true)
    }

    override fun close() {
        scope.coroutineContext[kotlinx.coroutines.Job]?.cancel()
        koinApplication.close()
        database.close()
    }
}
