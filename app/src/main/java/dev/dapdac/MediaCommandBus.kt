package dev.dapdac

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue

/**
 * Shared state for remote media commands received from the Receiver.
 * Pass 1: only logs what was received.
 * Pass 2: MediaControlListener will read [lastCommand] and dispatch it to a media app.
 */
object MediaCommandBus {
    /** The last command received from the Receiver, or 0 if none. */
    var lastCommand by mutableStateOf(0)
    /** Human-readable name of the last command. */
    var lastCommandName by mutableStateOf("")
    /** Timestamp of when the last command was received (System.currentTimeMillis). */
    var lastCommandAt by mutableStateOf(0L)
    /** How many commands have been received since the service started. */
    var receivedCount by mutableStateOf(0)

    fun record(cmd: Int) {
        val stepDecoded = decodeSeekStepCmd(cmd)
        val name = when {
            cmd == CMD_PLAY -> "play"
            cmd == CMD_PAUSE -> "pause"
            cmd == CMD_NEXT -> "next"
            cmd == CMD_PREV -> "prev"
            cmd == CMD_SEEK_FWD -> "seek fwd"
            cmd == CMD_SEEK_BACK -> "seek back"
            cmd == CMD_SEEK_END -> "seek end"
            stepDecoded != null -> if (stepDecoded.first) "seek +${stepDecoded.second}s" else "seek -${stepDecoded.second}s"
            else -> "unknown($cmd)"
        }
        lastCommand = cmd
        lastCommandName = name
        lastCommandAt = System.currentTimeMillis()
        receivedCount++
    }

    fun reset() {
        lastCommand = 0
        lastCommandName = ""
        lastCommandAt = 0L
        receivedCount = 0
    }
}
