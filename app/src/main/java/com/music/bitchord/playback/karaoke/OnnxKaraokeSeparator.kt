package com.music.bitchord.playback.karaoke

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import ai.onnxruntime.TensorInfo
import android.util.Log
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs

/**
 * MDX-Net vocal separation through ONNX Runtime.
 *
 * ## What the model sees
 *
 * One window of stereo PCM goes through the native complex STFT
 * ([KaraokeSpectrogram]) and comes out as the model's `[1, 4, dim_f, frames]`
 * tensor. The graph answers for the low `dim_f` bins only -- that is how
 * MDX-Net is trained: it predicts the band below roughly 15 kHz and the caller
 * keeps the mix's own high band, where vocals carry little energy. Skipping
 * that step would make every karaoke track sound muffled, so the high bins are
 * copied back from the input spectrogram before the inverse transform.
 *
 * Whether the answer is the instrumental or the vocal is the export's choice,
 * not a property of MDX-Net: the half-size UVR models predict the vocal, the
 * larger ones the instrumental. [predictsVocal] says which, and the mix is
 * subtracted in the spectral domain when it is the vocal -- mixing up the two
 * plays the isolated lead instead of the karaoke track.
 *
 * ## Sizes come from the graph
 *
 * The window length, bin crop and frame count are read off the loaded model's
 * input shape rather than assumed. Exports differ, and a window that is one
 * frame short is fed to the network as something it was never trained on.
 *
 * ## Failing closed
 *
 * [open] returns null and [separate] returns null whenever anything is
 * unavailable -- no native STFT, no provider, a graph of an unexpected shape,
 * an inference error. The processor then plays that window untouched, so a
 * broken model costs the effect, never the music.
 */
class OnnxKaraokeSeparator private constructor(
    private val session: OrtSession,
    private val inputName: String,
    override val windowFrames: Int,
    override val overlapFrames: Int,
    private val dimF: Int,
    private val modelFrames: Int,
    private val fft: Int,
    private val hop: Int,
    private val predictsVocal: Boolean,
    /** Which execution provider the session opened on, for the settings line. */
    val provider: String,
) : KaraokeSeparator {

    private val environment = OrtEnvironment.getEnvironment()

    /**
     * One inference at a time.
     *
     * The same separator is attached to both players so a crossfade does not
     * open a second copy of the weights. Two separations running together
     * would also fight for the same NNAPI device, so they queue here instead.
     */
    private val inferenceLock = Any()

    private val fullBins = fft / 2 + 1
    private val modelInput = ByteBuffer
        .allocateDirect(kTensorChannels * dimF * modelFrames * Float.SIZE_BYTES)
        .order(ByteOrder.nativeOrder())
    private val modelOutput = FloatArray(kTensorChannels * dimF * modelFrames)

    override fun separate(interleaved: FloatArray, frames: Int): FloatArray? {
        if (frames != windowFrames || interleaved.size < frames * 2) return null

        // Every export is trained on windows that reach full scale, and a quiet
        // passage -- the intro of most tracks -- sits well below that, where the
        // network's answer drifts. Lift the window to full scale, separate, and
        // put the result back at the level it came in at.
        var peak = 0f
        for (index in 0 until frames * 2) {
            val magnitude = abs(interleaved[index])
            if (magnitude > peak) peak = magnitude
        }
        if (peak <= SILENCE) return interleaved.copyOf(frames * 2)
        val scale = 1f / peak

        val left = FloatArray(frames)
        val right = FloatArray(frames)
        for (frame in 0 until frames) {
            left[frame] = interleaved[frame * 2] * scale
            right[frame] = interleaved[frame * 2 + 1] * scale
        }

        val spectrum = KaraokeSpectrogram.stft(left, right, fft, hop, fullBins) ?: return null
        if (spectrum.size != kTensorChannels * fullBins * modelFrames) return null

        val predicted = infer(spectrum) ?: return null
        KaraokeSpectra.merge(spectrum, predicted, fullBins, dimF, modelFrames, predictsVocal)

        val instrumental = KaraokeSpectrogram.istft(
            spectrum,
            fullBins,
            modelFrames,
            windowFrames,
            fft,
            hop,
        ) ?: return null
        for (index in instrumental.indices) instrumental[index] *= peak
        return instrumental
    }

    private fun infer(spectrum: FloatArray): FloatArray? = synchronized(inferenceLock) {
        runCatching {
            // Rewound each call: the tensor borrows this buffer's memory, and a
            // view taken from a spent position would see no capacity at all.
            modelInput.clear()
            val floats = modelInput.asFloatBuffer()
            for (channel in 0 until kTensorChannels) {
                floats.put(spectrum, channel * fullBins * modelFrames, dimF * modelFrames)
            }
            val shape = longArrayOf(1L, kTensorChannels.toLong(), dimF.toLong(), modelFrames.toLong())
            // A fresh view at position 0: Android's FloatBuffer does not
            // declare the Java 9 covariant rewind(), see VocalTracker.
            OnnxTensor.createTensor(environment, modelInput.asFloatBuffer(), shape).use { tensor ->
                session.run(mapOf(inputName to tensor)).use { results ->
                    val output = results.get(0) as OnnxTensor
                    output.floatBuffer.get(modelOutput, 0, modelOutput.size)
                }
            }
            modelOutput.copyOf()
        }.onFailure {
            Log.w(TAG, "Karaoke inference failed", it)
        }.getOrNull()
    }

    override fun close() {
        runCatching { session.close() }
    }

    /** What [open] found: a session, or the reason it could not make one. */
    sealed interface OpenResult {
        data class Opened(val separator: OnnxKaraokeSeparator) : OpenResult
        data class Failed(val reason: String) : OpenResult
    }

    companion object {
        private const val TAG = "OnnxKaraokeSeparator"

        private const val kTensorChannels = 4

        /** Below this the window carries no signal worth separating. */
        private const val SILENCE = 1e-6f

        /** MDX-Net's usual analysis settings; the bin crop comes from the graph. */
        private const val DEFAULT_FFT = 6144
        private const val DEFAULT_HOP = 1024
        private const val DEFAULT_DIM_F = 2048
        private const val DEFAULT_FRAMES = 256

        /** 0.5 s of blend at 44.1 kHz, or a tenth of the window if that is shorter. */
        private const val MAX_OVERLAP_FRAMES = 22_050

        /**
         * Opens [modelFile] and reads its input shape.
         *
         * Returns null when the native front end is missing, no execution
         * provider would open the graph, or the graph is not the
         * `[1, 4, bins, frames]` shape the rest of this path assumes.
         */
        fun open(
            modelFile: File,
            predictsVocal: Boolean = false,
            threads: Int = 2,
        ): OpenResult {
            if (!KaraokeSpectrogram.available) {
                return fail("The native STFT library did not load")
            }
            if (!modelFile.isFile) {
                return fail("The model file is missing at ${modelFile.absolutePath}")
            }
            val failure = Failure()
            val (session, provider) = openSession(modelFile.absolutePath, threads, failure)
                ?: return fail(failure.message ?: "No execution provider would open the model")

            val inputName = session.inputNames.firstOrNull()
            val tensor = inputName?.let { session.inputInfo[it]?.info as? TensorInfo }
            val shape = tensor?.shape
            if (inputName == null || shape == null || shape.size != 4 || shape[1] != kTensorChannels.toLong()) {
                Log.w(TAG, "Model input is not [1, 4, bins, frames]: ${shape?.contentToString()}")
                runCatching { session.close() }
                return fail("Model input is ${shape?.contentToString()}, not [1, 4, bins, frames]")
            }

            val dimF = shape[2].takeIf { it > 0 }?.toInt() ?: DEFAULT_DIM_F
            val frames = shape[3].takeIf { it > 0 }?.toInt() ?: DEFAULT_FRAMES
            if (dimF > DEFAULT_FFT / 2 + 1 || frames < 2) {
                Log.w(TAG, "Model bins $dimF / frames $frames cannot be driven at fft $DEFAULT_FFT")
                runCatching { session.close() }
                return fail("Model bins $dimF / frames $frames cannot be driven at fft $DEFAULT_FFT")
            }

            // A centre-padded STFT of n samples yields n / hop + 1 frames, so
            // this is the window that produces exactly the model's width.
            val windowFrames = (frames - 1) * DEFAULT_HOP
            val overlap = minOf(windowFrames / 10, MAX_OVERLAP_FRAMES).coerceAtLeast(DEFAULT_HOP)
            Log.i(
                TAG,
                "Karaoke model ready: ${dimF}x$frames, window $windowFrames frames, provider $provider",
            )
            val separator = OnnxKaraokeSeparator(
                session = session,
                inputName = inputName,
                windowFrames = windowFrames,
                overlapFrames = overlap,
                dimF = dimF,
                modelFrames = frames,
                fft = DEFAULT_FFT,
                hop = DEFAULT_HOP,
                predictsVocal = predictsVocal,
                provider = provider,
            )
            // The first window through a fresh session pays for allocation and
            // kernel selection, which on a phone is long enough to lose the
            // opening seconds of the song. One throwaway pass moves that cost
            // here, before playback asks for anything.
            val started = System.nanoTime()
            runCatching { separator.separate(FloatArray(windowFrames * kTensorChannels), windowFrames) }
                .onFailure { Log.w(TAG, "Karaoke warm-up pass failed", it) }
            Log.i(TAG, "Karaoke warm-up took ${(System.nanoTime() - started) / 1_000_000}ms")
            return OpenResult.Opened(separator)
        }

        private fun fail(reason: String): OpenResult {
            Log.w(TAG, "Karaoke model will not run: $reason")
            return OpenResult.Failed(reason)
        }

        /** Carries the last provider error out of [openSession]. */
        private class Failure(var message: String? = null)

        /**
         * XNNPACK first, then the CPU provider. Each attempt is independent: a
         * provider that cannot take the graph leaves nothing behind for the
         * next one.
         *
         * NNAPI is deliberately not in this list. It accepts this graph on most
         * devices -- the driver partitions it and quietly runs the rest on the
         * CPU -- and then takes an order of magnitude longer per window than
         * XNNPACK does, which on a real-time path is worse than not having it:
         * the stage runs behind the music instead of ahead of it. A provider
         * that opens the model is not the same thing as one that keeps up with
         * it, and the only one this feature needs is the second.
         */
        private fun openSession(
            path: String,
            threads: Int,
            failure: Failure,
        ): Pair<OrtSession, String>? {
            val attempts = buildList {
                add(
                    "XNNPACK" to { options: OrtSession.SessionOptions ->
                        options.addXnnpack(mapOf("intra_op_num_threads" to threads.toString()))
                    },
                )
                add("CPU" to { _: OrtSession.SessionOptions -> })
            }
            val environment = OrtEnvironment.getEnvironment()
            for ((name, configure) in attempts) {
                val options = OrtSession.SessionOptions()
                val opened = runCatching {
                    options.setIntraOpNumThreads(threads)
                    options.setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT)
                    // The arena keeps every block it ever allocates for the life
                    // of the session, which a backgrounded music player cannot
                    // justify; same reasoning as the Automix trackers.
                    options.setCPUArenaAllocator(false)
                    options.setMemoryPatternOptimization(false)
                    configure(options)
                    environment.createSession(path, options)
                }
                opened.getOrNull()?.let { return it to name }
                val error = opened.exceptionOrNull()
                failure.message = "$name: ${error?.message ?: error?.javaClass?.simpleName}"
                Log.w(TAG, "$name could not open the karaoke model", error)
                runCatching { options.close() }
            }
            return null
        }
    }
}

/**
 * Writes a model's answer into a mix's spectrum, in place.
 *
 * Split out from the session so the arithmetic -- which half of the split a
 * given export gives back, and which bins it is allowed to touch -- can be
 * checked without weights.
 */
internal object KaraokeSpectra {

    const val CHANNELS = 4

    /**
     * Copies or subtracts [predicted] into [spectrum] for the low [dimF] bins
     * of each channel, leaving the bins above them as the mix had them.
     */
    fun merge(
        spectrum: FloatArray,
        predicted: FloatArray,
        fullBins: Int,
        dimF: Int,
        frames: Int,
        predictsVocal: Boolean,
    ) {
        val count = dimF * frames
        for (channel in 0 until CHANNELS) {
            val destination = channel * fullBins * frames
            val source = channel * dimF * frames
            if (predictsVocal) {
                for (index in 0 until count) spectrum[destination + index] -= predicted[source + index]
            } else {
                System.arraycopy(predicted, source, spectrum, destination, count)
            }
        }
    }
}
