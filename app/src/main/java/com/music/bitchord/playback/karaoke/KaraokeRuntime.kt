package com.music.bitchord.playback.karaoke

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * What the separation stage is doing, as opposed to what is on disk.
 *
 * A model being present says nothing about whether a session opened on this
 * device, and the two failures look identical from the outside: the switch is
 * on, the row says the model is ready, and the vocal is still there. This is
 * the missing half of that answer, published by the playback service and shown
 * under the switch.
 */
object KaraokeRuntime {

    sealed interface Status {
        /** Karaoke is off, or the service is not running. */
        data object Off : Status

        /** The model is being opened; a session load reads tens of megabytes. */
        data object Starting : Status

        /** A session is open and separating. */
        data class Running(val provider: String) : Status

        /** No session would open on this device; [reason] is for the settings row. */
        data class Failed(val reason: String) : Status
    }

    private val _status = MutableStateFlow<Status>(Status.Off)
    val status: StateFlow<Status> = _status.asStateFlow()

    internal fun set(status: Status) {
        _status.value = status
    }
}
