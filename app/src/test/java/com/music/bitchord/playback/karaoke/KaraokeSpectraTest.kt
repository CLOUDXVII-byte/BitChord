package com.music.bitchord.playback.karaoke

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Which half of the split a model answers with, checked on the numbers.
 *
 * The two UVR families disagree: the small exports predict the vocal and the
 * large ones the instrumental, and reading the answer the wrong way round does
 * not fail loudly -- it plays the isolated lead instead of the backing track.
 */
class KaraokeSpectraTest {

    private val channels = KaraokeSpectra.CHANNELS
    private val fullBins = 5
    private val dimF = 3
    private val frames = 2

    private fun mix() = FloatArray(channels * fullBins * frames) { it.toFloat() }

    private fun predicted() = FloatArray(channels * dimF * frames) { 100f + it }

    @Test
    fun `an instrumental model's answer replaces the low band`() {
        val spectrum = mix()
        val answer = predicted()

        KaraokeSpectra.merge(spectrum, answer, fullBins, dimF, frames, predictsVocal = false)

        for (channel in 0 until channels) {
            for (index in 0 until dimF * frames) {
                assertEquals(
                    answer[channel * dimF * frames + index],
                    spectrum[channel * fullBins * frames + index],
                    0f,
                )
            }
        }
    }

    @Test
    fun `a vocal model's answer is subtracted from the mix`() {
        val spectrum = mix()
        val before = spectrum.copyOf()
        val answer = predicted()

        KaraokeSpectra.merge(spectrum, answer, fullBins, dimF, frames, predictsVocal = true)

        for (channel in 0 until channels) {
            for (index in 0 until dimF * frames) {
                val destination = channel * fullBins * frames + index
                assertEquals(
                    before[destination] - answer[channel * dimF * frames + index],
                    spectrum[destination],
                    0f,
                )
            }
        }
    }

    @Test
    fun `bins above the model's band keep the mix`() {
        for (predictsVocal in listOf(true, false)) {
            val spectrum = mix()
            val before = spectrum.copyOf()

            KaraokeSpectra.merge(spectrum, predicted(), fullBins, dimF, frames, predictsVocal)

            for (channel in 0 until channels) {
                for (bin in dimF until fullBins) {
                    for (frame in 0 until frames) {
                        val index = channel * fullBins * frames + bin * frames + frame
                        assertEquals(before[index], spectrum[index], 0f)
                    }
                }
            }
        }
    }
}
