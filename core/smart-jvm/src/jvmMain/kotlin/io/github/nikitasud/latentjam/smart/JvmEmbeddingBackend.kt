/*
 * Copyright (c) 2026 LatentJam Project
 * SPDX-License-Identifier: Apache-2.0
 */
package io.github.nikitasud.latentjam.smart

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import io.github.nikitasud.latentjam.smart.WindowCoverage.Use
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.koin.core.module.Module
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import kotlin.math.abs
import kotlin.math.sqrt

/** Linux decoder and ONNX Runtime host for the original 960-dimensional LatentJam encoder. */
internal class JvmEmbeddingBackend(private val config: SmartEngineConfig) : EmbeddingBackend {
    private var engineInferenceLock: Mutex? = null
    private val fallbackInferenceLock = Mutex()
    @Volatile private var audioSession: OrtSession? = null
    @Volatile private var semanticSession: OrtSession? = null
    private val audioPath: Path by lazy {
        config.modelLocator?.takeIf(String::isNotBlank)?.let(Path::of)?.let { configured ->
            if (Files.isDirectory(configured)) configured.resolve(ENCODER_FILE) else configured
        } ?: modelDirectory().resolve(ENCODER_FILE)
    }
    private val semanticPath: Path by lazy { modelDirectory().resolve(SEMANTIC_FILE) }
    private val customOpsPath: Path by lazy {
        Path.of(System.getenv("LATENTJAM_ORT_OPERATORS")?.takeIf(String::isNotBlank) ?: "/opt/latentjam/lib/libljq4.so")
    }

    override fun takeInferenceLock(lock: Mutex): Boolean {
        check(engineInferenceLock == null) { "One similarity engine per backend" }
        engineInferenceLock = lock
        return true
    }

    override suspend fun loadModel(): Result<Unit> = withContext(Dispatchers.IO) {
        if (audioSession != null) return@withContext Result.success(Unit)
        try {
            check(Files.isRegularFile(audioPath)) { "Audio model is missing: $audioPath" }
            check(Files.isRegularFile(customOpsPath)) { "LatentJam Q4 ONNX operator is missing: $customOpsPath" }
            val options = sessionOptions(customOpsPath)
            audioSession = try {
                ortEnvironment().createSession(audioPath.toString(), options)
            } finally {
                options.close()
            }
            Result.success(Unit)
        } catch (failure: Throwable) {
            Result.failure(SmartEngineException(EngineError.BackendFailure("Unable to load the LatentJam audio model", failure)))
        }
    }

    override suspend fun loadSemanticModel(): Result<Unit> = withContext(Dispatchers.IO) {
        if (semanticSession != null) return@withContext Result.success(Unit)
        try {
            check(Files.isRegularFile(semanticPath)) { "Semantic model is missing: $semanticPath" }
            val encoderVersion = modelDirectory().resolve("embedding_version.txt").let(Files::readString).trim()
            val semanticVersion = modelDirectory().resolve("semantic_version.txt").let(Files::readString)
            val fittedOn = Regex("(?m)^encoder=([^\\r\\n]+)").find(semanticVersion)?.groupValues?.get(1)?.trim()
            check(fittedOn == encoderVersion) { "Semantic head and audio encoder versions differ" }
            val options = sessionOptions(null)
            semanticSession = try {
                ortEnvironment().createSession(semanticPath.toString(), options)
            } finally {
                options.close()
            }
            Result.success(Unit)
        } catch (failure: Throwable) {
            Result.failure(SmartEngineException(EngineError.BackendFailure("Unable to load the LatentJam semantic head", failure)))
        }
    }

    override suspend fun embed(descriptor: TrackDescriptor): Result<FloatArray> = withContext(Dispatchers.IO) {
        val activeSession = audioSession ?: return@withContext modelUnavailable()
        val media = descriptor.audioUri?.let(::pathFromAudioUri)
            ?: return@withContext invalidAudio("The indexed track has no local audio file")
        if (!Files.isRegularFile(media)) return@withContext invalidAudio("The indexed audio file is unavailable")
        try {
            val pooled = FloatArray(config.embeddingDim)
            var successful = 0
            val starts = windowStartsMs(descriptor.durationMs)
            val singleWindow = WindowCoverage.isSingleWindow(descriptor.durationMs)
            for (start in starts) {
                currentCoroutineContext().ensureActive()
                val decoded = decodeWindow(media, start) ?: continue
                when (WindowCoverage.use(decoded.validSamples, decoded.samples.size, singleWindow)) {
                    Use.AS_DECODED -> Unit
                    Use.REPEATED -> WindowCoverage.repeat(decoded.samples, decoded.validSamples)
                    Use.DROPPED -> continue
                }
                val vector = inferWithGainRetries(activeSession, decoded.samples)
                if (vector != null) {
                    for (index in pooled.indices) pooled[index] += vector[index]
                    successful++
                }
            }
            if (successful == 0 && descriptor.durationMs?.let { it > WINDOW_MS } == true) {
                val head = decodeWindow(media, 0L)
                if (head != null && head.validSamples > 0) {
                    WindowCoverage.repeat(head.samples, head.validSamples)
                    val vector = inferWithGainRetries(activeSession, head.samples)
                    if (vector != null) {
                        for (index in pooled.indices) pooled[index] += vector[index]
                        successful++
                    }
                }
            }
            if (successful == 0 || !normalizeInPlace(pooled)) {
                return@withContext invalidAudio("FFmpeg could not produce a usable audio embedding")
            }
            Result.success(pooled)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Throwable) {
            Result.failure(SmartEngineException(EngineError.BackendFailure("Audio embedding failed", failure)))
        }
    }

    override suspend fun classify(embeddings: List<FloatArray>): Result<List<FloatArray>> = withContext(Dispatchers.IO) {
        if (embeddings.isEmpty()) return@withContext Result.success(emptyList())
        val activeSession = semanticSession ?: return@withContext modelUnavailableSemantic()
        if (embeddings.any { it.size != config.embeddingDim || it.any { value -> !value.isFinite() } }) {
            return@withContext Result.failure(SmartEngineException(EngineError.BackendFailure("Invalid semantic model input")))
        }
        try {
            val flat = FloatArray(embeddings.size * config.embeddingDim)
            embeddings.forEachIndexed { row, vector -> vector.copyInto(flat, row * config.embeddingDim) }
            val tensor = OnnxTensor.createTensor(
                ortEnvironment(), FloatBuffer.wrap(flat), longArrayOf(embeddings.size.toLong(), config.embeddingDim.toLong()),
            )
            try {
                activeSession.run(mapOf("embedding" to tensor)).use { result ->
                    @Suppress("UNCHECKED_CAST")
                    val rows = result[0].value as Array<FloatArray>
                    Result.success(rows.map { it.copyOf() })
                }
            } finally {
                tensor.close()
            }
        } catch (failure: Throwable) {
            Result.failure(SmartEngineException(EngineError.BackendFailure("Semantic inference failed", failure)))
        }
    }

    override fun close() {
        runCatching { audioSession?.close() }
        runCatching { semanticSession?.close() }
        audioSession = null
        semanticSession = null
    }

    private suspend fun inferWithGainRetries(session: OrtSession, source: FloatArray): FloatArray? =
        (engineInferenceLock ?: fallbackInferenceLock).withLock {
        for (gain in INFERENCE_GAINS) {
            currentCoroutineContext().ensureActive()
            val input = if (gain == 1f) source else FloatArray(source.size) { source[it] * gain }
            val tensor = OnnxTensor.createTensor(ortEnvironment(), FloatBuffer.wrap(input), longArrayOf(1L, WINDOW_SAMPLES.toLong()))
            try {
                val vector = session.run(mapOf("waveform" to tensor)).use { result ->
                    @Suppress("UNCHECKED_CAST")
                    (result[0].value as Array<FloatArray>)[0].copyOf()
                }
                if (vector.size == config.embeddingDim && normalizeCheck(vector)) return@withLock vector
            } finally {
                tensor.close()
            }
        }
            null
        }

    private suspend fun decodeWindow(path: Path, startMs: Long): DecodedWindow? {
        val ffmpeg = System.getenv("FFMPEG_BIN")?.takeIf(String::isNotBlank) ?: "ffmpeg"
        val seconds = String.format(java.util.Locale.ROOT, "%.3f", startMs / 1000.0)
        val command = listOf(
            ffmpeg, "-nostdin", "-hide_banner", "-loglevel", "error", "-threads", "1", "-filter_threads", "1", "-ss", seconds,
            "-i", path.toString(), "-t", "10", "-map", "0:a:0", "-vn", "-ac", "1", "-ar", SAMPLE_RATE.toString(),
            "-f", "f32le", "-acodec", "pcm_f32le", "pipe:1",
        )
        val process = try {
            ProcessBuilder(command).redirectError(ProcessBuilder.Redirect.DISCARD).start()
        } catch (failure: IOException) {
            throw IllegalStateException("FFmpeg is unavailable", failure)
        }
        val reader = CompletableFuture.supplyAsync {
            process.inputStream.use { it.readNBytes(MAX_PCM_BYTES + 4096) }
        }
        return try {
            if (!process.waitFor(DECODE_TIMEOUT_SECONDS, TimeUnit.SECONDS)) {
                process.destroyForcibly()
                reader.cancel(true)
                return null
            }
            currentCoroutineContext().ensureActive()
            val bytes = reader.get(2, TimeUnit.SECONDS)
            if (process.exitValue() != 0 || bytes.size < 4) return null
            val count = minOf(bytes.size / 4, WINDOW_SAMPLES)
            val samples = FloatArray(WINDOW_SAMPLES)
            val buffer = ByteBuffer.wrap(bytes, 0, count * 4).order(ByteOrder.LITTLE_ENDIAN)
            for (index in 0 until count) {
                val sample = buffer.float
                samples[index] = if (sample.isFinite()) sample.coerceIn(-1f, 1f) else 0f
            }
            DecodedWindow(samples, count)
        } catch (cancelled: CancellationException) {
            process.destroyForcibly()
            reader.cancel(true)
            throw cancelled
        } catch (failure: Throwable) {
            process.destroyForcibly()
            reader.cancel(true)
            null
        } finally {
            process.inputStream.close()
            if (process.isAlive) process.destroyForcibly()
        }
    }

    private fun sessionOptions(customOps: Path?): OrtSession.SessionOptions = OrtSession.SessionOptions().apply {
        setExecutionMode(OrtSession.SessionOptions.ExecutionMode.SEQUENTIAL)
        setIntraOpNumThreads(configuredOrtThreads("ORT_INTRA_OP_THREADS"))
        setInterOpNumThreads(configuredOrtThreads("ORT_INTER_OP_THREADS"))
        setCPUArenaAllocator(false)
        if (customOps != null) {
            val absolutePath = customOps.toRealPath()
            pinCustomOpsLibrary(absolutePath)
            registerCustomOpLibrary(absolutePath.toString())
        }
    }

    private fun pinCustomOpsLibrary(path: Path) {
        synchronized(loadedCustomOpsLibraries) {
            if (loadedCustomOpsLibraries.add(path)) {
                try {
                    // Closing SessionOptions releases ORT's dlopen handle; keep this path loaded for
                    // the lifetime of the JVM because the live session still holds its callbacks.
                    System.load(path.toString())
                } catch (failure: Throwable) {
                    loadedCustomOpsLibraries.remove(path)
                    throw failure
                }
            }
        }
    }

    private fun configuredOrtThreads(name: String): Int =
        System.getenv(name)?.toIntOrNull()?.coerceIn(1, 2) ?: 1

    private fun windowStartsMs(durationMs: Long?): List<Long> = if (durationMs == null || durationMs <= WINDOW_MS) {
        listOf(0L)
    } else {
        val span = durationMs - WINDOW_MS
        WINDOW_POSITIONS.map { (span * it).toLong() }
    }

    private fun pathFromAudioUri(value: String): Path =
        if (value.startsWith("file:")) Path.of(java.net.URI(value)) else Path.of(value)

    private fun normalizeInPlace(vector: FloatArray): Boolean {
        var sum = 0.0
        for (value in vector) {
            if (!value.isFinite()) return false
            sum += value.toDouble() * value
        }
        val norm = sqrt(sum).toFloat()
        if (!norm.isFinite() || norm <= 0f) return false
        for (index in vector.indices) vector[index] /= norm
        return true
    }

    private fun normalizeCheck(vector: FloatArray): Boolean {
        var sum = 0.0
        for (value in vector) {
            if (!value.isFinite()) return false
            sum += value.toDouble() * value
        }
        return sqrt(sum).isFinite() && sum > 0.0
    }

    private fun invalidAudio(detail: String): Result<FloatArray> =
        Result.failure(SmartEngineException(EngineError.InvalidAudio(detail)))

    private fun modelUnavailable(): Result<FloatArray> =
        Result.failure(SmartEngineException(EngineError.ModelUnavailable))

    private fun modelUnavailableSemantic(): Result<List<FloatArray>> =
        Result.failure(SmartEngineException(EngineError.ModelUnavailable))

    private data class DecodedWindow(val samples: FloatArray, val validSamples: Int)

    private companion object {
        const val ENCODER_FILE = "mnv4_audio.onnx"
        const val SEMANTIC_FILE = "universal_semantic_head.onnx"
        const val SAMPLE_RATE = 32_000
        const val WINDOW_SAMPLES = 320_000
        const val WINDOW_MS = 10_000L
        const val MAX_PCM_BYTES = WINDOW_SAMPLES * 4
        const val DECODE_TIMEOUT_SECONDS = 45L
        const val INPUT_NAME = "waveform"
        val WINDOW_POSITIONS = listOf(0.2, 0.5, 0.8)
        val INFERENCE_GAINS = listOf(1f, 0.5f, 0.25f)
        private val loadedCustomOpsLibraries = mutableSetOf<Path>()

        fun ortEnvironment(): OrtEnvironment = OrtEnvironment.getEnvironment().also { it.setTelemetry(false) }
    }
}
