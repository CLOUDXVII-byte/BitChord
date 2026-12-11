package com.music.bitchord.playback.karaoke

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import android.util.Log
import java.nio.FloatBuffer

/**
 * One Spleeter network as a [MaskNet], over ONNX Runtime.
 *
 * The bundle is fp16, but the graph's input and output are fp32: ONNX Runtime
 * casts around the weights itself, which is why the arrays here are the plain
 * magnitudes the driver already has.
 */
class OnnxMaskNet(
    private val environment: OrtEnvironment,
    private val session: OrtSession,
) : MaskNet {

    override fun magnitudes(magnitudes: FloatArray, channels: Int, frames: Int, bins: Int): FloatArray? =
        runCatching {
            val shape = longArrayOf(channels.toLong(), 1L, frames.toLong(), bins.toLong())
            OnnxTensor.createTensor(environment, FloatBuffer.wrap(magnitudes), shape).use { input ->
                session.run(mapOf(session.inputNames.first() to input)).use { result ->
                    val tensor = result[0] as OnnxTensor
                    val buffer = tensor.floatBuffer
                    FloatArray(buffer.remaining()).also { buffer.get(it) }
                }
            }
        }.onFailure {
            Log.w(TAG, "Spleeter network failed", it)
            KaraokeLog.failure("NET", "inference failed", it)
        }.getOrNull()

    private companion object {
        const val TAG = "OnnxMaskNet"
    }
}

/**
 * The Spleeter pair, opened once and kept for the life of the process.
 *
 * Opening a session maps tens of megabytes and takes a moment, so it happens
 * once per process rather than once per song, and a failure is remembered
 * rather than retried on every track.
 */
object KaraokeNet {

    private const val TAG = "KaraokeNet"

    private val lock = Any()
    private var environment: OrtEnvironment? = null
    private var voice: OrtSession? = null
    private var backing: OrtSession? = null
    private var broken = false

    /** The two networks, or null when the bundle is not here or ONNX Runtime will not start. */
    fun open(): Pair<MaskNet, MaskNet>? = synchronized(lock) {
        if (broken) {
            KaraokeLog.event("NET", "asked again after a failure; not retrying")
            return null
        }
        val started = System.currentTimeMillis()
        val env = environment ?: runCatching { OrtEnvironment.getEnvironment() }
            .onFailure { Log.w(TAG, "ONNX Runtime did not start", it) }
            .getOrNull()
            ?.also { environment = it }
            ?: run { broken = true; return null }
        val voiceFile = KaraokeModels.vocals()?.takeIf { it.isFile } ?: return null
        val backingFile = KaraokeModels.accompaniment()?.takeIf { it.isFile } ?: return null
        val v = voice ?: runCatching { env.createSession(voiceFile.absolutePath, options()) }
            .onFailure {
                Log.w(TAG, "The voice network did not open", it)
                KaraokeLog.failure("NET", "voice network did not open", it)
            }
            .getOrNull()
            ?.also { voice = it }
            ?: run { broken = true; return null }
        val b = backing ?: runCatching { env.createSession(backingFile.absolutePath, options()) }
            .onFailure {
                Log.w(TAG, "The backing network did not open", it)
                KaraokeLog.failure("NET", "backing network did not open", it)
            }
            .getOrNull()
            ?.also { backing = it }
            ?: run { broken = true; return null }
        KaraokeLog.event("NET", "sessions open in ${System.currentTimeMillis() - started} ms")
        OnnxMaskNet(env, v) to OnnxMaskNet(env, b)
    }

    /**
     * Two threads, full graph optimisation, no NNAPI: the networks are small
     * and the phone is also playing the song. How hard the hardware is asked to
     * work is a knob worth having, but it is not one to guess at before the
     * thing works.
     */
    private fun options() = OrtSession.SessionOptions().apply {
        setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT)
        setIntraOpNumThreads(2)
    }
}
