package com.music.bitchord.playback.karaoke

/**
 * Splits one window of stereo PCM into its instrumental part.
 *
 * Implementations are called on a background thread, once per window, and are
 * free to allocate. They must never throw: a separator that cannot answer
 * returns null, and the processor then plays that window untouched rather than
 * dropping audio.
 *
 * [windowFrames] is the window size the implementation can answer for, which
 * for an ONNX model is fixed by the exported graph's time dimension. The
 * processor reads it before filling a window so the two never disagree.
 */
interface KaraokeSeparator {

    /** Frames per channel this separator accepts per call. */
    val windowFrames: Int

    /** Frames the processor should blend between consecutive windows. */
    val overlapFrames: Int

    /**
     * Returns the instrumental for [interleaved] (frames * 2 samples), or null
     * when the separation could not be produced.
     */
    fun separate(interleaved: FloatArray, frames: Int): FloatArray?

    fun close()
}
