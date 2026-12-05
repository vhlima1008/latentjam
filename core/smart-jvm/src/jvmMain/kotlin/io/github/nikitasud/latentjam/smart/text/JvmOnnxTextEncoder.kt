/*
 * Copyright (c) 2026 LatentJam Project
 * SPDX-License-Identifier: Apache-2.0
 */
package io.github.nikitasud.latentjam.smart.text

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import io.github.nikitasud.latentjam.smart.EngineError
import io.github.nikitasud.latentjam.smart.SmartEngineException
import io.github.nikitasud.latentjam.smart.modelBytes
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.nio.LongBuffer
import kotlin.math.sqrt

/** JVM tensor adapter for the original common tokenizer and text-vector contract. */
internal class JvmOnnxTextEncoder : TextEncoder {
    private var session: OrtSession? = null
    private var tokenizer: BertWordPieceTokenizer? = null

    override suspend fun load(): Result<Unit> = withContext(Dispatchers.IO) {
        if (session != null && tokenizer != null) return@withContext Result.success(Unit)
        try {
            tokenizer = modelBytes("text_vocab.txt")?.decodeToString()?.lineSequence()?.let {
                BertWordPieceTokenizer(BertWordPieceTokenizer.parseVocab(it), maxLen = TextEncoder.MAX_TOKENS)
            } ?: error("Text tokenizer vocabulary is missing")
            val model = modelBytes("text_encoder.onnx") ?: error("Text encoder model is missing")
            val options = OrtSession.SessionOptions().apply {
                setExecutionMode(OrtSession.SessionOptions.ExecutionMode.SEQUENTIAL)
                setIntraOpNumThreads(1)
                setInterOpNumThreads(1)
                setCPUArenaAllocator(false)
            }
            session = try {
                environment().createSession(model, options)
            } finally {
                options.close()
            }
            Result.success(Unit)
        } catch (failure: Throwable) {
            close()
            Result.failure(SmartEngineException(EngineError.BackendFailure("Unable to load the LatentJam text model", failure)))
        }
    }

    override fun encode(metadata: String): FloatArray? {
        if (metadata.isBlank()) return null
        val activeSession = session ?: return null
        val ids = (tokenizer ?: return null).encode(metadata)
        val shape = longArrayOf(1L, ids.size.toLong())
        val tensors = ArrayList<OnnxTensor>(3)
        return try {
            tensors += OnnxTensor.createTensor(environment(), LongBuffer.wrap(LongArray(ids.size) { ids[it].toLong() }), shape)
            tensors += OnnxTensor.createTensor(environment(), LongBuffer.wrap(LongArray(ids.size) { 1L }), shape)
            tensors += OnnxTensor.createTensor(environment(), LongBuffer.wrap(LongArray(ids.size) { 0L }), shape)
            activeSession.run(
                mapOf("input_ids" to tensors[0], "attention_mask" to tensors[1], "token_type_ids" to tensors[2]),
            ).use { result ->
                @Suppress("UNCHECKED_CAST")
                meanPoolNormalize((result[0].value as Array<Array<FloatArray>>)[0])
            }
        } catch (_: Throwable) {
            null
        } finally {
            tensors.forEach { runCatching { it.close() } }
        }
    }

    override fun close() {
        runCatching { session?.close() }
        session = null
        tokenizer = null
    }

    private fun meanPoolNormalize(tokens: Array<FloatArray>): FloatArray {
        val pooled = FloatArray(TextEncoder.TEXT_DIM)
        for (token in tokens) for (dimension in pooled.indices) pooled[dimension] += token[dimension]
        val scale = 1f / tokens.size
        var squared = 0.0
        for (index in pooled.indices) {
            pooled[index] *= scale
            squared += pooled[index].toDouble() * pooled[index]
        }
        val norm = sqrt(squared).toFloat()
        if (!norm.isFinite() || norm <= 1e-12f) return FloatArray(0)
        for (index in pooled.indices) pooled[index] /= norm
        return pooled
    }

    private fun environment(): OrtEnvironment = OrtEnvironment.getEnvironment().also { it.setTelemetry(false) }
}
