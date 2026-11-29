package com.lushi.app

import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.NoiseSuppressor
import kotlin.math.sqrt

class AudioCapture(private val onChunk: (ByteArray, Float) -> Unit) {

    private var record: AudioRecord? = null
    private var thread: Thread? = null
    private var echoCanceler: AcousticEchoCanceler? = null
    private var noiseSuppressor: NoiseSuppressor? = null

    @Volatile
    private var running = false

    @Synchronized
    fun start() {
        if (running) return

        val minBuffer = AudioRecord.getMinBufferSize(
            SAMPLE_RATE,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        )
        val bufferSize = maxOf(
            if (minBuffer > 0) minBuffer * 2 else 0,
            CHUNK_BYTES * 4
        )
        val rec = createRecord(bufferSize)
        record = rec

        try {
            if (AcousticEchoCanceler.isAvailable()) {
                echoCanceler = AcousticEchoCanceler.create(rec.audioSessionId)?.apply {
                    enabled = true
                }
            }
            if (NoiseSuppressor.isAvailable()) {
                noiseSuppressor = NoiseSuppressor.create(rec.audioSessionId)?.apply {
                    enabled = true
                }
            }

            rec.startRecording()
            if (rec.recordingState != AudioRecord.RECORDSTATE_RECORDING) {
                throw IllegalStateException("Microphone recording did not start")
            }

            running = true
            thread = Thread({
                val buffer = ByteArray(CHUNK_BYTES)
                while (running) {
                    val read = try {
                        rec.read(buffer, 0, buffer.size)
                    } catch (_: Throwable) {
                        -1
                    }
                    if (read > 0) {
                        val chunk = buffer.copyOf(read)
                        try {
                            onChunk(chunk, rms(chunk))
                        } catch (_: Throwable) {
                        }
                    } else if (read < 0) {
                        break
                    }
                }
            }, "lushi-mic").apply {
                isDaemon = true
                start()
            }
        } catch (t: Throwable) {
            running = false
            try { rec.stop() } catch (_: Throwable) {}
            try { echoCanceler?.release() } catch (_: Throwable) {}
            try { noiseSuppressor?.release() } catch (_: Throwable) {}
            try { rec.release() } catch (_: Throwable) {}
            echoCanceler = null
            noiseSuppressor = null
            record = null
            thread = null
            throw t
        }
    }

    @Synchronized
    fun stop() {
        running = false
        try {
            record?.stop()
        } catch (_: Throwable) {
        }
        try {
            thread?.join(600)
        } catch (_: InterruptedException) {
        }
        thread = null
        try {
            echoCanceler?.release()
        } catch (_: Throwable) {
        }
        try {
            noiseSuppressor?.release()
        } catch (_: Throwable) {
        }
        echoCanceler = null
        noiseSuppressor = null
        try {
            record?.release()
        } catch (_: Throwable) {
        }
        record = null
    }

    private fun createRecord(bufferSize: Int): AudioRecord {
        val sources = intArrayOf(
            MediaRecorder.AudioSource.VOICE_COMMUNICATION,
            MediaRecorder.AudioSource.VOICE_RECOGNITION,
            MediaRecorder.AudioSource.MIC
        )
        for (source in sources) {
            val candidate = AudioRecord(
                source,
                SAMPLE_RATE,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
                bufferSize
            )
            if (candidate.state == AudioRecord.STATE_INITIALIZED) return candidate
            candidate.release()
        }
        throw IllegalStateException("Microphone could not start")
    }

    private fun rms(bytes: ByteArray): Float {
        if (bytes.size < 2) return 0f
        var sum = 0.0
        var i = 0
        while (i + 1 < bytes.size) {
            val sample = ((bytes[i + 1].toInt() shl 8) or (bytes[i].toInt() and 0xFF)).toShort().toInt()
            sum += sample.toDouble() * sample
            i += 2
        }
        val count = bytes.size / 2
        return (sqrt(sum / count) / 32768.0).toFloat().coerceIn(0f, 1f)
    }

    companion object {
        private const val SAMPLE_RATE = 16000
        private const val CHUNK_BYTES = SAMPLE_RATE / 10 * 2
    }
}
