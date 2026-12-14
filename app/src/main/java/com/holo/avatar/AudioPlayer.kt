package com.holo.avatar

import android.media.AudioAttributes
import android.media.AudioFormat
import android.os.SystemClock
import android.media.AudioTrack
import android.util.Log
import java.util.ArrayDeque

/** 24 kHz mono PCM16. Advance the mouth against the output playhead. */
class AudioPlayer(private val onLevel: (Float) -> Unit) {
    private class Block(val pcm: ByteArray, var offset: Int = 0)
    private class Window(val end: Long, val level: Float)
    private val queue = ArrayDeque<Block>()
    private val windows = ArrayDeque<Window>()
    private var track: AudioTrack? = null
    private var writerThread: Thread? = null
    private var written = 0L
    private var drained: (() -> Unit)? = null
    private var playing = false
    private var lastLevel = 0f
    private var lastTick = 0L

    @Synchronized fun start() {
        if (track != null) return

        val minBuf = AudioTrack.getMinBufferSize(
            RATE, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT
        )
        val bufSize = maxOf(minBuf * 2, RATE / 10 * 2 * 2)   // ≈200ms

        val t = try {
            AudioTrack.Builder()
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                        .build()
                )
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setSampleRate(RATE)
                        .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                        .build()
                )
                .setBufferSizeInBytes(bufSize)
                .setTransferMode(AudioTrack.MODE_STREAM)
                .build()
        } catch (e: Exception) {
            Log.e(TAG, "AudioTrack build failed", e)
            return
        }

        if (t.state != AudioTrack.STATE_INITIALIZED) {
            Log.e(TAG, "AudioTrack not initialized")
            t.release()
            return
        }

        track = t
        writerThread = Thread({
            try {
                while (pump(t)) {
                    val idle = synchronized(this@AudioPlayer) { windows.isEmpty() && queue.isEmpty() }
                    Thread.sleep(if (idle) 20L else 6L)
                }
            } catch (_: InterruptedException) {
                // stopped
            } catch (e: Exception) {
                Log.e(TAG, "audio output failed", e)
                synchronized(this@AudioPlayer) {
                    if (track === t) this@AudioPlayer.stop()
                }
            }
        }, "holo-spk").apply { start() }
    }

    // Never hold the lock across a blocking write. A flush resets both frame counters.
    @Synchronized private fun pump(t: AudioTrack): Boolean {
        if (track !== t) return false
        if (!playing && queue.isNotEmpty()) {
            t.play()
            playing = true
        }
        if (playing) {
            while (queue.isNotEmpty()) {
                val b = queue.first
                val size = minOf(RATE / 50 * 2, b.pcm.size - b.offset)
                val n = t.write(b.pcm, b.offset, size, AudioTrack.WRITE_NON_BLOCKING)
                check(n >= 0) { "AudioTrack error $n" }
                if (n == 0) break
                written += n / 2
                windows.addLast(Window(written, rms(b.pcm, b.offset, n)))
                b.offset += n
                if (b.offset == b.pcm.size) queue.removeFirst()
            }
            val head = t.playbackHeadPosition.toLong() and 0xffffffffL
            while (windows.isNotEmpty() && windows.first.end <= head) windows.removeFirst()
            val now = SystemClock.elapsedRealtime()
            if (now - lastTick >= 18) {
                // One 20 ms lookahead compensates for the WebView render frame.
                val v = windows.firstOrNull { it.end > head + RATE / 50 }?.level
                    ?: windows.peekFirst()?.level ?: 0f
                if (v > 0f || lastLevel > 0f) onLevel(v)
                lastLevel = v
                lastTick = now
            }
        }
        if (queue.isEmpty() && windows.isEmpty() && drained != null) {
            val done = drained
            drained = null
            lastLevel = 0f
            onLevel(0f)
            done?.invoke()
        }
        return true
    }

    private fun rms(pcm: ByteArray, start: Int, size: Int): Float {
        var sum = 0.0
        var i = start
        while (i + 1 < start + size) {
            val v = (pcm[i+1].toInt() shl 8) or (pcm[i].toInt() and 255)
            sum += v.toDouble() * v
            i += 2
        }
        return (Math.sqrt(sum / (size / 2)) / 8192.0).toFloat().coerceIn(0f, 1f)
    }

    @Synchronized fun enqueue(pcm: ByteArray) {
        if (track != null && pcm.isNotEmpty() && pcm.size % 2 == 0) queue.addLast(Block(pcm))
    }

    @Synchronized fun busy(): Boolean = queue.isNotEmpty() || windows.isNotEmpty()

    @Synchronized fun afterPlayback(done: () -> Unit) {
        if (track == null) done() else drained = done
    }

    @Synchronized fun flush() {
        queue.clear()
        windows.clear()
        written = 0L
        drained = null
        lastLevel = 0f
        onLevel(0f)
        if (playing) {
            playing = false
            track?.pause()
            track?.flush()
        }
    }

    @Synchronized fun stop() {
        val pending = drained
        flush()
        writerThread?.interrupt()
        writerThread = null
        track?.release()
        track = null
        pending?.invoke()
    }

    companion object {
        private const val TAG = "HoloSpk"
        private const val RATE = 24000
    }
}
