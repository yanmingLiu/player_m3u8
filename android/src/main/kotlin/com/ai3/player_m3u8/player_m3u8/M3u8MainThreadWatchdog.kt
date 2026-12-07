package com.ai3.player_m3u8.player_m3u8

import android.os.Handler
import android.os.Looper
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Opt-in debug-only main thread stall watchdog. Disabled by default so it adds
 * zero overhead in release builds unless explicitly enabled by the host app.
 */
internal object M3u8MainThreadWatchdog {
    private val lock = Any()
    private val running = AtomicBoolean(false)
    private var workerThread: Thread? = null

    @Volatile
    private var thresholdMs: Long = 500L

    fun setEnabled(enabled: Boolean, thresholdMs: Long = 500L) {
        this.thresholdMs = thresholdMs.coerceIn(100L, 10_000L)
        synchronized(lock) {
            if (enabled) {
                if (running.compareAndSet(false, true)) {
                    val thread = Thread(::runLoop, "player_m3u8_anr_watchdog").apply {
                        isDaemon = true
                    }
                    workerThread = thread
                    thread.start()
                    M3u8Log.info("mainThreadWatchdog enabled thresholdMs=${this.thresholdMs}")
                }
            } else {
                if (running.compareAndSet(true, false)) {
                    workerThread?.interrupt()
                    workerThread = null
                    M3u8Log.info("mainThreadWatchdog disabled")
                }
            }
        }
    }

    fun isEnabled(): Boolean = running.get()

    private fun runLoop() {
        val mainLooper = runCatching { Looper.getMainLooper() }.getOrNull() ?: return
        val mainHandler = Handler(mainLooper)
        while (running.get()) {
            val currentThreshold = thresholdMs
            val latch = CountDownLatch(1)
            val postedAtNs = System.nanoTime()
            mainHandler.post { latch.countDown() }
            try {
                val responded = latch.await(currentThreshold, TimeUnit.MILLISECONDS)
                if (!responded && running.get()) {
                    val waitedMs = (System.nanoTime() - postedAtNs) / 1_000_000L
                    val stack = mainLooper.thread.stackTrace
                        .take(24)
                        .joinToString(separator = "\n  at ")
                    M3u8Log.warn(
                        "mainThreadStall detected waitedMs=$waitedMs " +
                            "thresholdMs=$currentThreshold\n  at $stack",
                    )
                    // Wait until main thread recovers before next probe to avoid log spam.
                    latch.await(2_000L, TimeUnit.MILLISECONDS)
                }
                Thread.sleep(currentThreshold)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                return
            }
        }
    }
}
