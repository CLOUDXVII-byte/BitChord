package com.music.bitchord.playback.karaoke

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

/**
 * Radix-2 complex FFT, unscaled, for the alignment search.
 *
 * The playback stage's only use for it is cross-correlating two seconds of what
 * is playing against the stem, which is a few hundred thousand multiply-adds
 * done directly and a rounding error's worth done this way. Sizes are powers of
 * two by construction, so nothing else is needed.
 */
internal class KaraokeFft(private val size: Int) {

    private val cosTable = DoubleArray(size / 2) { cos(2.0 * PI * it / size) }
    private val sinTable = DoubleArray(size / 2) { sin(2.0 * PI * it / size) }

    init {
        require(size > 1 && size and (size - 1) == 0) { "size must be a power of two" }
    }

    fun transform(re: DoubleArray, im: DoubleArray, inverse: Boolean = false) {
        require(re.size >= size && im.size >= size)
        var j = 0
        for (i in 1 until size) {
            var bit = size shr 1
            while (j and bit != 0) {
                j = j xor bit
                bit = bit shr 1
            }
            j = j or bit
            if (i < j) {
                val tr = re[i]; re[i] = re[j]; re[j] = tr
                val ti = im[i]; im[i] = im[j]; im[j] = ti
            }
        }
        var length = 2
        while (length <= size) {
            val step = size / length
            for (start in 0 until size step length) {
                var k = 0
                for (offset in 0 until length / 2) {
                    val wr = cosTable[k]
                    val wi = if (inverse) sinTable[k] else -sinTable[k]
                    val a = start + offset
                    val b = a + length / 2
                    val xr = re[b] * wr - im[b] * wi
                    val xi = re[b] * wi + im[b] * wr
                    re[b] = re[a] - xr
                    im[b] = im[a] - xi
                    re[a] += xr
                    im[a] += xi
                    k += step
                }
            }
            length = length shl 1
        }
        if (inverse) {
            val scale = 1.0 / size
            for (index in 0 until size) {
                re[index] *= scale
                im[index] *= scale
            }
        }
    }
}
