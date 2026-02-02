package com.example.nunance

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.os.Build
import android.util.Log
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs

/**
 * Low-latency audio engine using AudioTrack in streaming mode.
 *
 * Key difference from SoundPool approach:
 * - SoundPool.setVolume() goes through Binder IPC -> AudioFlinger mixer (~20-50ms)
 * - AudioTrack: we multiply volume directly into PCM samples BEFORE writing
 *   to the hardware buffer, eliminating mixer overhead (~5-10ms total)
 *
 * Architecture:
 * 1. Decode MP3 -> raw PCM ShortArray (one-time at startup)
 * 2. AudioTrack with PERFORMANCE_MODE_LOW_LATENCY (fast mixer path)
 * 3. Dedicated high-priority thread continuously writes PCM chunks
 * 4. Volume modulation happens in our thread (zero IPC overhead)
 * 5. Smooth volume transitions prevent clicks/pops
 */
class LowLatencyAudioEngine(private val context: Context) {

    companion object {
        private const val TAG = "LowLatencyAudio"

        // ~2.9ms at 44.1kHz — controls volume change granularity
        private const val CHUNK_SIZE = 128

        // Asymmetric smoothing:
        // Attack = very fast (pre-trigger→writing boost must be instant)
        // Release = slow (natural fade-out, no abrupt cut)
        private const val ATTACK_SMOOTHING = 0.6f   // 0→target in ~8ms (3 chunks)
        private const val RELEASE_SMOOTHING = 0.06f  // target→0 in ~120ms (natural fade)
    }

    private var audioTrack: AudioTrack? = null
    private var pcmData: ShortArray = ShortArray(0)
    private var sampleRate: Int = 44100
    private var channelCount: Int = 1
    private var playbackThread: Thread? = null

    @Volatile
    private var isRunning = false

    @Volatile
    var targetVolume: Float = 0f

    private var currentVolume: Float = 0f
    private var position: Int = 0

    /**
     * Decode audio resource and start the engine.
     * Call from onServiceConnected(). Returns false on failure.
     */
    fun initialize(resourceId: Int): Boolean {
        return try {
            Log.d(TAG, "Decoding audio resource...")
            val result = decodeAudioResource(resourceId)
            if (result == null) {
                Log.e(TAG, "Failed to decode audio resource")
                return false
            }

            pcmData = result.first
            sampleRate = result.second
            Log.d(TAG, "Decoded ${pcmData.size} samples at ${sampleRate}Hz " +
                    "(${pcmData.size / sampleRate}s of audio)")

            if (pcmData.isEmpty()) {
                Log.e(TAG, "Decoded PCM data is empty")
                return false
            }

            createAudioTrack()
            startPlaybackThread()

            Log.d(TAG, "Engine initialized — writing silence until first event")
            true
        } catch (e: Exception) {
            Log.e(TAG, "Failed to initialize audio engine", e)
            false
        }
    }

    private fun createAudioTrack() {
        val channelMask = if (channelCount == 2)
            AudioFormat.CHANNEL_OUT_STEREO else AudioFormat.CHANNEL_OUT_MONO

        val minBufferSize = AudioTrack.getMinBufferSize(
            sampleRate, channelMask, AudioFormat.ENCODING_PCM_16BIT
        )

        val builder = AudioTrack.Builder()
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_GAME)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                    .build()
            )
            .setAudioFormat(
                AudioFormat.Builder()
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setSampleRate(sampleRate)
                    .setChannelMask(channelMask)
                    .build()
            )
            .setBufferSizeInBytes(minBufferSize)
            .setTransferMode(AudioTrack.MODE_STREAM)

        // Request fast mixer path on API 26+
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            builder.setPerformanceMode(AudioTrack.PERFORMANCE_MODE_LOW_LATENCY)
        }

        audioTrack = builder.build()
        Log.d(TAG, "AudioTrack created: buffer=${minBufferSize}B, " +
                "sampleRate=$sampleRate, channels=$channelCount, " +
                "state=${audioTrack?.state}")
    }

    private fun startPlaybackThread() {
        isRunning = true
        audioTrack?.play()

        playbackThread = Thread({
            // Highest audio priority to minimize scheduling jitter
            android.os.Process.setThreadPriority(
                android.os.Process.THREAD_PRIORITY_URGENT_AUDIO
            )

            val buffer = ShortArray(CHUNK_SIZE)

            Log.d(TAG, "Audio thread running on ${Thread.currentThread().name}")

            while (isRunning) {
                val target = targetVolume

                // Asymmetric smoothing: fast attack, slow release
                val diff = target - currentVolume
                val smoothing = if (diff > 0) ATTACK_SMOOTHING else RELEASE_SMOOTHING
                currentVolume += if (abs(diff) < 0.001f) {
                    diff // Snap to target when close enough
                } else {
                    diff * smoothing
                }

                // Always advance position to maintain waveform phase.
                // This prevents clicks when transitioning from silence → audio
                // (if we stopped position during silence, resuming might hit
                //  a waveform peak → audible pop)
                for (i in 0 until CHUNK_SIZE) {
                    if (currentVolume < 0.001f) {
                        buffer[i] = 0
                    } else {
                        val sample = pcmData[position].toInt()
                        val scaled = (sample * currentVolume).toInt()
                            .coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt())
                        buffer[i] = scaled.toShort()
                    }
                    position++
                    if (position >= pcmData.size) position = 0
                }

                audioTrack?.write(buffer, 0, CHUNK_SIZE)
            }

            Log.d(TAG, "Audio thread exiting")
        }, "NuanceAudioThread")

        playbackThread?.start()
    }

    /**
     * Set target volume. Called from main thread, read by audio thread.
     * Volume transitions are smoothed automatically to prevent clicks.
     *
     * @param volume 0.0 (silence) to 1.0 (full volume)
     */
    fun setVolume(volume: Float) {
        targetVolume = volume.coerceIn(0f, 1f)
    }

    /**
     * Stop the engine and release resources.
     * Call from onUnbind().
     */
    fun release() {
        Log.d(TAG, "Releasing audio engine...")
        isRunning = false
        try {
            playbackThread?.join(1000)
        } catch (_: InterruptedException) {
            Log.w(TAG, "Playback thread join interrupted")
        }
        try {
            audioTrack?.stop()
            audioTrack?.release()
        } catch (e: Exception) {
            Log.w(TAG, "Error releasing AudioTrack", e)
        }
        audioTrack = null
        playbackThread = null
        Log.d(TAG, "Audio engine released")
    }

    // ── MP3 → PCM Decoder ────────────────────────────────────────────

    private fun decodeAudioResource(resId: Int): Pair<ShortArray, Int>? {
        val fd = context.resources.openRawResourceFd(resId) ?: run {
            Log.e(TAG, "Could not open raw resource fd")
            return null
        }

        val extractor = MediaExtractor()
        try {
            extractor.setDataSource(fd.fileDescriptor, fd.startOffset, fd.length)
        } catch (e: Exception) {
            Log.e(TAG, "Failed to set data source", e)
            fd.close()
            return null
        }

        if (extractor.trackCount == 0) {
            Log.e(TAG, "No audio tracks found")
            extractor.release()
            fd.close()
            return null
        }

        val format = extractor.getTrackFormat(0)
        val mime = format.getString(MediaFormat.KEY_MIME) ?: run {
            Log.e(TAG, "No MIME type in track format")
            extractor.release()
            fd.close()
            return null
        }
        val fileSampleRate = format.getInteger(MediaFormat.KEY_SAMPLE_RATE)
        channelCount = format.getInteger(MediaFormat.KEY_CHANNEL_COUNT)

        Log.d(TAG, "Source: mime=$mime, rate=$fileSampleRate, ch=$channelCount")

        extractor.selectTrack(0)

        val codec = MediaCodec.createDecoderByType(mime)
        codec.configure(format, null, null, 0)
        codec.start()

        // Accumulate decoded PCM bytes
        val outputStream = ByteArrayOutputStream(1024 * 1024) // Pre-allocate 1MB
        val bufferInfo = MediaCodec.BufferInfo()
        var isInputEOS = false
        var isOutputEOS = false

        while (!isOutputEOS) {
            // Feed input buffers
            if (!isInputEOS) {
                val inputIndex = codec.dequeueInputBuffer(10_000)
                if (inputIndex >= 0) {
                    val inputBuffer = codec.getInputBuffer(inputIndex)!!
                    val sampleSize = extractor.readSampleData(inputBuffer, 0)
                    if (sampleSize < 0) {
                        codec.queueInputBuffer(
                            inputIndex, 0, 0, 0,
                            MediaCodec.BUFFER_FLAG_END_OF_STREAM
                        )
                        isInputEOS = true
                    } else {
                        codec.queueInputBuffer(
                            inputIndex, 0, sampleSize,
                            extractor.sampleTime, 0
                        )
                        extractor.advance()
                    }
                }
            }

            // Drain output buffers
            val outputIndex = codec.dequeueOutputBuffer(bufferInfo, 10_000)
            if (outputIndex >= 0) {
                if (bufferInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) {
                    isOutputEOS = true
                }

                val outputBuffer = codec.getOutputBuffer(outputIndex)!!
                val chunk = ByteArray(bufferInfo.size)
                outputBuffer.get(chunk)
                outputStream.write(chunk)

                codec.releaseOutputBuffer(outputIndex, false)
            }
        }

        codec.stop()
        codec.release()
        extractor.release()
        fd.close()

        // Convert raw bytes → PCM 16-bit little-endian ShortArray
        val byteArray = outputStream.toByteArray()
        val shortBuffer = ByteBuffer.wrap(byteArray)
            .order(ByteOrder.LITTLE_ENDIAN)
            .asShortBuffer()
        val shorts = ShortArray(shortBuffer.remaining())
        shortBuffer.get(shorts)

        Log.d(TAG, "Decoded: ${shorts.size} samples (${byteArray.size} bytes)")

        return Pair(shorts, fileSampleRate)
    }
}
