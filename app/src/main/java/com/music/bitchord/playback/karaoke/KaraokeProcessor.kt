package com.music.bitchord.playback.karaoke

import com.music.bitchord.playback.audio.AudioBlock
import com.music.bitchord.playback.audio.FloatAudioProcessor
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Karaoke stage: takes the lead vocal out of the middle of the stereo picture
 * and puts as much of it back as the listener asks for.
 *
 * ## Why there is no model here
 *
 * A separation network needs seconds of audio before it can answer anything, so
 * it cannot live in the playback path. Either the track waits for it -- a pause
 * at the start of every song, and on a phone that runs the model slower than
 * the song, a pause that never ends -- or the stage gives up part way through
 * and every later block is stamped by the audio it was holding, which moves the
 * track. Both of those were shipped, and both were wrong.
 *
 * This stage answers sample by sample. It has no window, no queue and no
 * deadline, so there is nothing to wait for and nothing to skip: the frames it
 * is handed are the frames it returns, always.
 *
 * ## What it does
 *
 * A lead vocal is almost always mixed to the centre, equally in both channels,
 * and it sits between roughly [LOW_HZ] and [HIGH_HZ]. So:
 *
 * ```
 * mid  = (left + right) / 2
 * band = mid, filtered to that range
 * out  = left - g * band, right - g * band      g = 1 - vocalGain
 * ```
 *
 * The band filter is linear phase, and left and right are delayed by its group
 * delay before the subtraction, so the two line up exactly: inside the band the
 * subtraction is a cancellation rather than an approximation, and the residual
 * is the filter's passband ripple. A minimum-phase filter cannot do this -- its
 * phase turns by tens of degrees across the vocal range, which is most of the
 * vocal still audible.
 *
 * What survives is everything outside the band: the bass and the kick below it,
 * the cymbals above it. Anything else centred in the vocal range goes with the
 * voice, and a mono track cannot be done this way at all, which is why one
 * bypasses the stage.
 *
 * ## Cost
 *
 * [TAPS] multiply-adds per sample, one channel of filtering, no allocation
 * after [configure]. Nothing that can fail to start, nothing to download.
 */
class KaraokeProcessor : FloatAudioProcessor {

    /** Whether the listener has karaoke switched on. */
    @Volatile
    var enabled: Boolean = false

    /** How much of the separated vocal is mixed back in: 0 silent, 1 untouched. */
    @Volatile
    var vocalGain: Float = DEFAULT_VOCAL_GAIN
        set(value) {
            field = value.coerceIn(0f, 1f)
        }

    private var sampleRate = 0
    private var stereo = false

    private var kernel = FloatArray(0)
    private var taps = 0
    private var half = 0

    /** Mids not yet through the filter: [taps] - 1 of history, then the block. */
    private var midHistory = FloatArray(0)

    /** Left and right held back by the filter's group delay, so they line up with it. */
    private var leftHistory = FloatArray(0)
    private var rightHistory = FloatArray(0)

    /** How much of the band is being taken out right now, 0..1, smoothed. */
    private var removed = 0f

    /**
     * How much of the output is the untouched, undelayed mix, 1..0, while the
     * stage takes over or hands back. The stage's output is [half] frames later
     * than its input, so switching between the two is a crossfade rather than a
     * jump of eleven milliseconds.
     */
    private var blend = 1f

    /** Per-sample approach to the targets, so a switch is a fade and not a click. */
    private var smoothing = 1f

    /** True while this stage can change the signal. */
    val isActive: Boolean
        get() = enabled && stereo && sampleRate > 0 && taps > 0

    /** Frames by which an active stage delays its output. */
    val latencyFrames: Int
        get() = if (taps > 0) half else 0

    override fun configure(sampleRate: Int, channelCount: Int) {
        this.sampleRate = sampleRate
        this.stereo = channelCount == 2
        val nyquist = sampleRate / 2.0
        val low = minOf(LOW_HZ, nyquist * 0.25)
        val high = minOf(HIGH_HZ, nyquist * 0.9)
        taps = TAPS
        half = (taps - 1) / 2
        kernel = designBandPass(low, high, sampleRate.toDouble(), taps)
        midHistory = FloatArray(taps - 1 + MAX_BLOCK_FRAMES)
        leftHistory = FloatArray(half + MAX_BLOCK_FRAMES)
        rightHistory = FloatArray(half + MAX_BLOCK_FRAMES)
        removed = 0f
        blend = 1f
        smoothing = (1.0 - exp(-1.0 / (SMOOTHING_SECONDS * sampleRate))).toFloat()
    }

    override fun process(block: AudioBlock) {
        val frames = block.frameCount
        if (frames == 0 || frames > MAX_BLOCK_FRAMES) return
        val target = if (isActive) 1f - vocalGain else 0f
        // Nothing to take out, nothing left fading, and already handing the mix
        // straight through: the block holds what should come out, so it is not
        // touched. The histories are still fed, so switching on later has the
        // audio it needs to line up with.
        if (target == 0f && removed == 0f && blend == 0f) {
            remember(block)
            return
        }

        val samples = block.samples
        val blendTarget = if (target == 0f) 1f else 0f
        var gain = removed
        var mix = blend
        val step = smoothing
        val historyOffset = taps - 1
        val kernel = this.kernel
        val mid = this.midHistory
        val left = this.leftHistory
        val right = this.rightHistory
        val size = taps

        for (frame in 0 until frames) {
            val index = frame * 2
            val l = samples[index]
            val r = samples[index + 1]
            mid[historyOffset + frame] = (l + r) * 0.5f
            left[half + frame] = l
            right[half + frame] = r

            var band = 0f
            var tap = historyOffset + frame
            for (k in 0 until size) {
                band += kernel[k] * mid[tap - k]
            }

            gain += (target - gain) * step
            mix += (blendTarget - mix) * step
            val wetLeft = left[frame] - gain * band
            val wetRight = right[frame] - gain * band
            samples[index] = l * mix + wetLeft * (1f - mix)
            samples[index + 1] = r * mix + wetRight * (1f - mix)
        }

        removed = gain
        blend = mix
        shiftHistory(frames)
    }

    override fun flush() {
        // A seek lands somewhere else in the song; the filter's memory of the
        // old position would ring into the new one.
        java.util.Arrays.fill(midHistory, 0f)
        java.util.Arrays.fill(leftHistory, 0f)
        java.util.Arrays.fill(rightHistory, 0f)
    }

    override fun reset() {
        sampleRate = 0
        stereo = false
        kernel = FloatArray(0)
        taps = 0
        half = 0
        midHistory = FloatArray(0)
        leftHistory = FloatArray(0)
        rightHistory = FloatArray(0)
        removed = 0f
        blend = 1f
        smoothing = 1f
    }

    /** Feeds the histories without filtering, for the bypassed case. */
    private fun remember(block: AudioBlock) {
        val frames = block.frameCount
        val samples = block.samples
        val historyOffset = taps - 1
        for (frame in 0 until frames) {
            val index = frame * 2
            midHistory[historyOffset + frame] = (samples[index] + samples[index + 1]) * 0.5f
            leftHistory[half + frame] = samples[index]
            rightHistory[half + frame] = samples[index + 1]
        }
        shiftHistory(frames)
    }

    /** Keeps the last [taps] - 1 mids and [half] left/right samples at the front. */
    private fun shiftHistory(frames: Int) {
        val keepMid = taps - 1
        if (keepMid > 0) System.arraycopy(midHistory, frames, midHistory, 0, keepMid)
        if (half > 0) {
            System.arraycopy(leftHistory, frames, leftHistory, 0, half)
            System.arraycopy(rightHistory, frames, rightHistory, 0, half)
        }
    }

    companion object {
        /** Quiet enough to sing over, loud enough to find the melody. */
        const val DEFAULT_VOCAL_GAIN = 0.15f

        /** Below this the bass and the kick live, and they are centred too. */
        private const val LOW_HZ = 250.0

        /** Above this the cymbals live, and a vocal has little left up there. */
        private const val HIGH_HZ = 7_000.0

        /**
         * Long enough that the band edges are steep at 44.1 kHz (about 310 Hz
         * of transition, so the notch reaches down to ~95 Hz) and short enough
         * that the delay it costs, 5.8 ms, is inaudible.
         */
        private const val TAPS = 511

        /** Kaiser's beta: about 80 dB down in the stopband. */
        private const val BETA = 7.0

        /** Long enough not to click, short enough to feel immediate. */
        private const val SMOOTHING_SECONDS = 0.02

        /** The largest block the sink is ever configured with. */
        private const val MAX_BLOCK_FRAMES = 8192

        /**
         * Windowed-sinc bandpass, linear phase: the impulse response is
         * symmetric, so every frequency is delayed by exactly (taps - 1) / 2.
         */
        private fun designBandPass(lowHz: Double, highHz: Double, fs: Double, taps: Int): FloatArray {
            val middle = (taps - 1) / 2
            val low = lowHz / fs
            val high = highHz / fs
            val h = FloatArray(taps)
            val normalisation = besselI0(BETA)
            for (n in 0 until taps) {
                val k = (n - middle).toDouble()
                val ideal = 2.0 * high * sinc(2.0 * high * k) - 2.0 * low * sinc(2.0 * low * k)
                val ratio = k / middle
                val window = besselI0(BETA * sqrt((1.0 - ratio * ratio).coerceAtLeast(0.0))) / normalisation
                h[n] = (ideal * window).toFloat()
            }
            return h
        }

        private fun sinc(x: Double): Double =
            if (abs(x) < 1e-9) 1.0 else sin(PI * x) / (PI * x)

        private fun besselI0(x: Double): Double {
            var sum = 1.0
            var term = 1.0
            val quarter = x * x / 4.0
            for (k in 1..30) {
                term *= quarter / (k * k)
                sum += term
            }
            return sum
        }
    }
}
