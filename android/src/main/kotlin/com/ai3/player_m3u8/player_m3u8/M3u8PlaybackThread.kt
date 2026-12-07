package com.ai3.player_m3u8.player_m3u8

import android.os.Handler
import android.os.HandlerThread
import android.os.Looper

/**
 * Shared serial playback thread for ExoPlayer lifecycle operations so that
 * `create`, `prepare`, and `release` never block the Android main thread and
 * old codec/player releases finish strictly before new player creation begins.
 */
internal object M3u8PlaybackThread {
    private val thread: HandlerThread by lazy {
        HandlerThread("player_m3u8_playback").apply {
            isDaemon = true
            start()
        }
    }

    val looper: Looper by lazy { thread.looper }

    val handler: Handler by lazy { Handler(looper) }

    fun post(block: () -> Unit) {
        if (Looper.myLooper() == looper) {
            block()
        } else {
            handler.post(block)
        }
    }
}
