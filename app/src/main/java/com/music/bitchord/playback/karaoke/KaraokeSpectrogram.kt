package com.music.bitchord.playback.karaoke

import android.util.Log

/**
 * The native complex STFT the separation model reads and writes.
 *
 * Same shape of contract as the analyzer's front ends: the library is
 * optional, [available] is a fact rather than a fault, and every call answers
 * null instead of throwing when it cannot. That is what lets karaoke be a
 * feature the app offers rather than a dependency it requires.
 */
object KaraokeSpectrogram {

    val available: Boolean = runCatching { System.loadLibrary("bitchord_karaoke") }
        .onFailure { Log.w(TAG, "Karaoke STFT unavailable; karaoke will stay off", it) }
        .isSuccess

    /** Frames an STFT of [inputFrames] samples produces at this hop. */
    fun frameCount(inputFrames: Int, fft: Int, hop: Int): Int =
        if (available) runCatching { nativeFrameCount(inputFrames, fft, hop) }.getOrDefault(0) else 0

    /**
     * Complex spectrogram of planar stereo, as the model's
     * `[4, dimF, frames]` bin-major layout.
     */
    fun stft(left: FloatArray, right: FloatArray, fft: Int, hop: Int, dimF: Int): FloatArray? =
        if (available) runCatching { nativeStft(left, right, fft, hop, dimF) }.getOrNull() else null

    /** Inverse of [stft], returning interleaved stereo of [outputFrames] frames. */
    fun istft(
        values: FloatArray,
        dimF: Int,
        frames: Int,
        outputFrames: Int,
        fft: Int,
        hop: Int,
    ): FloatArray? =
        if (available) {
            runCatching { nativeIstft(values, dimF, frames, outputFrames, fft, hop) }.getOrNull()
        } else {
            null
        }

    @JvmStatic private external fun nativeFrameCount(inputFrames: Int, fft: Int, hop: Int): Int
    @JvmStatic private external fun nativeStft(
        left: FloatArray,
        right: FloatArray,
        fft: Int,
        hop: Int,
        dimF: Int,
    ): FloatArray?

    @JvmStatic private external fun nativeIstft(
        values: FloatArray,
        dimF: Int,
        frames: Int,
        outputFrames: Int,
        fft: Int,
        hop: Int,
    ): FloatArray?

    private const val TAG = "KaraokeSpectrogram"
}
