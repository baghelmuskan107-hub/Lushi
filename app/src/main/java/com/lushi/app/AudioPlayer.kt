package com.lushi.app

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.TimeUnit

class AudioPlayer {

    private val queue = ArrayBlockingQueue<ByteArray>(MAX_QUEUED_CHUNKS)
    private val writeLock = Any()
    private var track: AudioTrack? = null
    private var thread: Thread? = null

    @Volatile
    private var running = false

    @Synchronized
    fun start() {
        if (running) return
        val minBuffer = AudioTrack.getMinBufferSize(
            SAMPLE_RATE,
            AudioFormat.CHANNEL_OUT_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        )
        if (minBuffer <= 0) {
            throw IllegalStateException("Audio output buffer is unavailable")
        }
        val bufferSize = maxOf(minBuffer, SAMPLE_RATE)
        val audioTrack = AudioTrack.Builder()
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build()
            )
            .setAudioFormat(
                AudioFormat.Builder()
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setSampleRate(SAMPLE_RATE)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                    .build()
            )
            .setBufferSizeInBytes(bufferSize)
            .setTransferMode(AudioTrack.MODE_STREAM)
            .build()
        if (audioTrack.state != AudioTrack.STATE_INITIALIZED) {
            audioTrack.release()
            throw IllegalStateException("Audio output could not initialize")
        }

        track = audioTrack
        try {
            audioTrack.play()
            running = true
            thread = Thread({
            while (running) {
                val chunk = try {
                    queue.poll(100, TimeUnit.MILLISECONDS)
                } catch (_: InterruptedException) {
                    null
                } ?: continue
                var offset = 0
                synchronized(writeLock) {
                    while (offset < chunk.size && running) {
                        val written = try {
                            audioTrack.write(chunk, offset, chunk.size - offset)
                        } catch (_: Throwable) {
                            -1
                        }
                        if (written <= 0) break
                        offset += written
                    }
                }
            }
            }, "lushi-audio-out").apply {
                isDaemon = true
                start()
            }
        } catch (t: Throwable) {
            running = false
            track = null
            try { audioTrack.pause() } catch (_: Throwable) {}
            try { audioTrack.flush() } catch (_: Throwable) {}
            try { audioTrack.release() } catch (_: Throwable) {}
            throw t
        }
    }

    @Synchronized
    fun enqueue(pcm16: ByteArray) {
        if (!running || pcm16.isEmpty()) return
        if (!queue.offer(pcm16.copyOf())) {
            queue.poll()
            queue.offer(pcm16.copyOf())
        }
    }

    @Synchronized
    fun interrupt() {
        queue.clear()
        val audioTrack = track ?: return
        synchronized(writeLock) {
            try {
                audioTrack.pause()
                audioTrack.flush()
                audioTrack.play()
            } catch (_: Throwable) {
            }
        }
    }

    @Synchronized
    fun stop() {
        running = false
        queue.clear()

        val audioTrack = track
        try {
            audioTrack?.pause()
        } catch (_: Throwable) {
        }

        thread?.interrupt()
        try {
            thread?.join(1000)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        }

        synchronized(writeLock) {
            thread = null
            track = null
            if (audioTrack != null) {
                try { audioTrack.flush() } catch (_: Throwable) {}
                try { audioTrack.release() } catch (_: Throwable) {}
            }
        }
    }

    companion object {
        private const val SAMPLE_RATE = 24000
        private const val MAX_QUEUED_CHUNKS = 25
    }
}
