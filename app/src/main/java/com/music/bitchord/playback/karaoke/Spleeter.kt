package com.music.bitchord.playback.karaoke

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/**
 * How a song's voice is told apart, best first.
 *
 * [FULL] and [LIGHT] need the Spleeter download; [QUICK] runs anywhere, in
 * seconds a song. The rung can change from one chunk to the next, and the worst
 * one used is kept with the stem.
 */
enum class KaraokeSeparation {
    /** Spleeter's two networks, the voice's and the backing's, weighed against each other. */
    Full,

    /** The voice's network alone: half the work, a little more of the backing goes with the voice. */
    Light,

    /**
     * No network: what sits in the middle of the stereo picture, in the voice's
     * range. Anything else in the middle in that range goes too, and a mono
     * song cannot be done this way.
     */
    Quick,
}

/** One Spleeter network: `[channels, 1, frames, bins]` magnitudes in, the same shape out. */
fun interface MaskNet {
    /** [magnitudes] is channel-major: `(channel * frames + frame) * bins + bin`. */
    fun magnitudes(magnitudes: FloatArray, channels: Int, frames: Int, bins: Int): FloatArray?
}

/**
 * Deezer's Spleeter (2 stems), driven the way Prism drives it.
 *
 * The song goes in a bit at a time ([feed]) and the vocals come back as soon as
 * they are final, so a separation can start playing before the song is done.
 * Each channel's spectrum (4096-point, hop 1024, periodic Hann) goes through
 * both networks [FRAMES] frames (~11.9 s) at a time; their outputs make a soft
 * mask that is applied to the mix's own spectrum, so the vocals keep the mix's
 * phase. The networks only see up to ~11 kHz, and above that each frame uses
 * the mask's average over its top band, so sibilants go with the voice.
 *
 * [method] says which networks make the mask, or none. With [separate] false the
 * mask is all ones and the whole mix comes back, which is how the transforms
 * are tested without a model.
 */
class Spleeter(
    private val vocals: MaskNet? = null,
    private val accompaniment: MaskNet? = null,
    private val separate: Boolean = true,
) {

    /** How the next chunk's vocals are told apart. */
    var method: KaraokeSeparation = when {
        accompaniment != null -> KaraokeSeparation.Full
        vocals != null -> KaraokeSeparation.Light
        else -> KaraokeSeparation.Quick
    }

    /** How the last chunk's vocals were told apart. */
    var ran: KaraokeSeparation = method
        private set

    /** Called after each chunk with how long it took, in milliseconds. */
    var onChunk: ((Long) -> Unit)? = null

    // In padded coordinates: index 0 is the first of PAD zeros, so the song's
    // first sample lands where the first window expects it.
    private var input = FloatArray(PAD * 2 + 2 * (FRAMES * HOP + N_FFT))
    private var inFrames = PAD
    private var inStart = 0L
    private var chunk = 0
    private var outStart = 0L
    private var accumulator = FloatArray(0)
    private var fed = 0L
    private var emitted = 0L

    /** Adds [frames] of interleaved stereo to the song being separated. */
    fun feed(interleaved: FloatArray, frames: Int) {
        if (frames <= 0) return
        val need = (inFrames + frames) * 2
        if (need > input.size) input = input.copyOf(max(need, input.size * 2))
        System.arraycopy(interleaved, 0, input, inFrames * 2, frames * 2)
        inFrames += frames
        fed += frames
    }

    /** Everything the song still owes, the last chunk padded with silence. */
    fun finish(): FloatArray {
        val pieces = ArrayList<FloatArray>()
        while (emitted < fed) {
            val needed = (chunkEnd(chunk) - (inStart + inFrames)).coerceAtLeast(0)
            if (needed > 0) appendSilence(needed.toInt())
            pieces += runChunk()
        }
        return pieces.fold(FloatArray(0)) { all, piece -> all + piece }
    }

    /** Every chunk that is final: call after [feed], play what comes back. */
    fun drain(): FloatArray {
        val pieces = ArrayList<FloatArray>()
        while (inStart + inFrames >= chunkEnd(chunk)) pieces += runChunk()
        return pieces.fold(FloatArray(0)) { all, piece -> all + piece }
    }

    /** The padded index past the last sample chunk [index]'s frames need. */
    private fun chunkEnd(index: Int) = ((index + 1) * FRAMES - 1) * HOP + N_FFT

    private fun appendSilence(frames: Int) {
        val need = (inFrames + frames) * 2
        if (need > input.size) input = input.copyOf(max(need, input.size * 2))
        java.util.Arrays.fill(input, inFrames * 2, (inFrames + frames) * 2, 0f)
        inFrames += frames
    }

    private fun runChunk(): FloatArray {
        val started = System.nanoTime()
        val first = chunk * FRAMES
        val window = HannWindow()
        val real = Array(2) { DoubleArray(N_FFT) }
        val imag = Array(2) { DoubleArray(N_FFT) }
        val fft = KaraokeFft(N_FFT)
        val spectrumRe = Array(2) { Array(FRAMES) { FloatArray(SPEC) } }
        val spectrumIm = Array(2) { Array(FRAMES) { FloatArray(SPEC) } }
        val magnitudes = FloatArray(2 * FRAMES * BINS)

        for (frame in 0 until FRAMES) {
            val from = ((first + frame) * HOP - inStart).toInt()
            for (channel in 0 until 2) {
                val re = real[channel]
                val im = imag[channel]
                for (index in 0 until N_FFT) {
                    re[index] = (input.getOrElse((from + index) * 2 + channel) { 0f } * window[index]).toDouble()
                    im[index] = 0.0
                }
                fft.transform(re, im)
                for (bin in 0 until SPEC) {
                    spectrumRe[channel][frame][bin] = re[bin].toFloat()
                    spectrumIm[channel][frame][bin] = im[bin].toFloat()
                    if (bin < BINS) {
                        magnitudes[(channel * FRAMES + frame) * BINS + bin] =
                            sqrt(re[bin] * re[bin] + im[bin] * im[bin]).toFloat()
                    }
                }
            }
        }

        val mask = if (separate) masks(magnitudes, spectrumRe, spectrumIm) else null

        // Masked spectra back to sound, overlap-added.
        ensureAccumulator(chunkEnd(chunk).toLong())
        for (frame in 0 until FRAMES) {
            for (channel in 0 until 2) {
                val re = real[channel]
                val im = imag[channel]
                var extension = 1f
                if (mask != null) {
                    var sum = 0f
                    for (bin in EXT_FROM until BINS) sum += mask[(channel * FRAMES + frame) * BINS + bin]
                    extension = sum / (BINS - EXT_FROM)
                }
                for (bin in 0 until SPEC) {
                    val share = when {
                        mask == null -> 1f
                        bin < BINS -> mask[(channel * FRAMES + frame) * BINS + bin]
                        else -> extension
                    }
                    re[bin] = spectrumRe[channel][frame][bin] * share.toDouble()
                    im[bin] = spectrumIm[channel][frame][bin] * share.toDouble()
                    if (bin > 0 && bin < N_FFT / 2) {
                        re[N_FFT - bin] = re[bin]
                        im[N_FFT - bin] = -im[bin]
                    }
                }
                fft.transform(re, im, inverse = true)
                val at = ((first + frame) * HOP - outStart).toInt()
                for (index in 0 until N_FFT) {
                    accumulator[(at + index) * 2 + channel] += (re[index] * window[index]).toFloat()
                }
            }
        }

        chunk++
        val finalUpTo = chunk.toLong() * FRAMES * HOP
        val ready = (finalUpTo - outStart).toInt().coerceAtLeast(0)
        val out = FloatArray(ready * 2)
        var written = 0
        for (index in 0 until ready) {
            val padded = outStart + index
            val song = padded - PAD
            if (song < 0 || song >= fed) continue
            out[written * 2] = (accumulator[index * 2] / NORM).toFloat()
            out[written * 2 + 1] = (accumulator[index * 2 + 1] / NORM).toFloat()
            written++
        }

        // Slide both buffers along: the accumulator past what was emitted, the
        // input past what no later window will reach.
        System.arraycopy(accumulator, ready * 2, accumulator, 0, accumulator.size - ready * 2)
        java.util.Arrays.fill(accumulator, accumulator.size - ready * 2, accumulator.size, 0f)
        outStart = finalUpTo
        val keepFrom = (chunk.toLong() * FRAMES * HOP - inStart).toInt().coerceIn(0, inFrames)
        System.arraycopy(input, keepFrom * 2, input, 0, (inFrames - keepFrom) * 2)
        inFrames -= keepFrom
        inStart += keepFrom
        emitted += written
        onChunk?.invoke((System.nanoTime() - started) / 1_000_000)
        return out.copyOf(written * 2)
    }

    private fun ensureAccumulator(frames: Long) {
        val want = (frames - outStart).toInt().coerceAtLeast(0) + N_FFT
        if (accumulator.size < want * 2) {
            val grown = FloatArray(want * 2)
            System.arraycopy(accumulator, 0, grown, 0, accumulator.size)
            accumulator = grown
        }
    }

    /** The vocals' share of each bin in this chunk, by [method]. */
    private fun masks(
        magnitudes: FloatArray,
        spectrumRe: Array<Array<FloatArray>>,
        spectrumIm: Array<Array<FloatArray>>,
    ): FloatArray {
        val how = method
        if (how == KaraokeSeparation.Quick || vocals == null) {
            ran = KaraokeSeparation.Quick
            return centreMasks(spectrumRe, spectrumIm)
        }
        val voice = vocals.magnitudes(magnitudes, 2, FRAMES, BINS)
            ?: return centreMasks(spectrumRe, spectrumIm)
        val backing = accompaniment.takeIf { how == KaraokeSeparation.Full }
            ?.magnitudes(magnitudes, 2, FRAMES, BINS)
        if (backing == null) {
            ran = KaraokeSeparation.Light
            return FloatArray(voice.size) { index ->
                (voice[index] / (magnitudes[index] + EPS)).coerceIn(0f, 1f)
            }
        }
        ran = KaraokeSeparation.Full
        return FloatArray(voice.size) { index ->
            val v = voice[index] * voice[index]
            val a = backing[index] * backing[index]
            (v + EPS / 2) / (v + a + EPS)
        }
    }

    /**
     * What is centred in the stereo picture and in the voice's range.
     *
     * A bin counts as the middle by how alike left and right are there --
     * `Re(L·R̄)` over the power -- smoothed over its neighbours so a single bin
     * does not flicker, and scaled by the band so nothing outside the voice's
     * range is touched. A chunk with nothing on the sides is mono and has no
     * middle to take out.
     */
    private fun centreMasks(
        spectrumRe: Array<Array<FloatArray>>,
        spectrumIm: Array<Array<FloatArray>>,
    ): FloatArray {
        val mask = FloatArray(2 * FRAMES * BINS)
        val centre = FloatArray(FRAMES * BINS)
        val power = FloatArray(FRAMES * BINS)
        var all = 0.0
        var side = 0.0
        for (frame in 0 until FRAMES) {
            for (bin in 0 until BINS) {
                val lr = spectrumRe[0][frame][bin]
                val li = spectrumIm[0][frame][bin]
                val rr = spectrumRe[1][frame][bin]
                val ri = spectrumIm[1][frame][bin]
                val index = frame * BINS + bin
                centre[index] = lr * rr + li * ri
                power[index] = (lr * lr + li * li + rr * rr + ri * ri) / 2f
                all += power[index]
                side += power[index] - centre[index]
            }
        }
        if (side <= MONO * all) return mask
        for (frame in 0 until FRAMES) {
            for (bin in 0 until BINS) {
                var c = 0f
                var p = 0f
                for (neighbourFrame in max(0, frame - 1)..min(FRAMES - 1, frame + 1)) {
                    for (neighbourBin in max(0, bin - 1)..min(BINS - 1, bin + 1)) {
                        val index = neighbourFrame * BINS + neighbourBin
                        c += centre[index]
                        p += power[index]
                    }
                }
                val share = ((c / (p + EPS) - CENTRE_FROM) / (1f - CENTRE_FROM)).coerceIn(0f, 1f)
                val value = share * band[bin]
                mask[(0 * FRAMES + frame) * BINS + bin] = value
                mask[(1 * FRAMES + frame) * BINS + bin] = value
            }
        }
        return mask
    }

    private fun HannWindow(): DoubleArray =
        DoubleArray(N_FFT) { 0.5 - 0.5 * cos(2.0 * PI * it / N_FFT) }

    companion object {
        const val RATE = 44_100
        const val N_FFT = 4096
        const val HOP = 1024
        const val BINS = 1024
        const val FRAMES = 512
        private const val SPEC = N_FFT / 2 + 1

        /** Leading zeros, so the song's first sample is covered by four frames like every other. */
        private const val PAD = N_FFT - HOP
        private const val EPS = 1e-10f

        /** Sum of the squared window over the overlapping frames (periodic Hann at 75 % overlap). */
        private const val NORM = 1.5

        /** Above this bin (~9.6 kHz) the networks have nothing to say; the band's average stands in. */
        private const val EXT_FROM = 896

        /** How alike left and right must be to begin to count as the middle. */
        internal const val CENTRE_FROM = 0.6f

        /** A chunk with less sound on the sides than this share is mono. */
        private const val MONO = 1e-3

        /** The voice's range: from 250 Hz (faded in from 120) to 7 kHz (faded out by 11). */
        private val band = FloatArray(BINS) { bin ->
            val hz = bin.toFloat() * RATE / N_FFT
            when {
                hz < 120f -> 0f
                hz < 250f -> (hz - 120f) / 130f
                hz <= 7_000f -> 1f
                hz < 11_000f -> 1f - (hz - 7_000f) / 4_000f
                else -> 0f
            }
        }
    }
}
