package me.twoto3.cabincast

import android.annotation.SuppressLint
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioPlaybackCaptureConfiguration
import android.media.AudioRecord
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.projection.MediaProjection
import android.util.Base64
import org.json.JSONObject
import kotlin.concurrent.thread

class AudioEncoder(
    private val projection: MediaProjection,
    private val sink: (ByteArray) -> Unit,
) {
    @Volatile private var running = false
    private var recorder: AudioRecord? = null
    private var codec: MediaCodec? = null

    @SuppressLint("MissingPermission")
    fun start() {
        val sampleRate = 48000
        val channelMask = AudioFormat.CHANNEL_IN_STEREO
        val capture = AudioPlaybackCaptureConfiguration.Builder(projection)
            .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
            .addMatchingUsage(AudioAttributes.USAGE_GAME)
            .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN)
            .build()
        val format = AudioFormat.Builder()
            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
            .setSampleRate(sampleRate)
            .setChannelMask(channelMask)
            .build()
        val minBuf = AudioRecord.getMinBufferSize(sampleRate, channelMask, AudioFormat.ENCODING_PCM_16BIT)
        val record = AudioRecord.Builder()
            .setAudioFormat(format)
            .setBufferSizeInBytes(minBuf * 2)
            .setAudioPlaybackCaptureConfig(capture)
            .build()
        val encoderFormat = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, sampleRate, 2).apply {
            setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
            setInteger(MediaFormat.KEY_BIT_RATE, 128_000)
            setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, minBuf * 2)
        }
        val encoder = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC)
        encoder.configure(encoderFormat, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        encoder.start()
        record.startRecording()
        recorder = record
        codec = encoder
        running = true
        thread(name = "cabin-cast-audio-in", isDaemon = true) { pump(record, encoder, minBuf) }
        thread(name = "cabin-cast-audio-out", isDaemon = true) { drain(encoder) }
    }

    fun stop() {
        running = false
        try { recorder?.stop() } catch (_: Exception) {}
        try { recorder?.release() } catch (_: Exception) {}
        try { codec?.stop() } catch (_: Exception) {}
        try { codec?.release() } catch (_: Exception) {}
        recorder = null
        codec = null
    }

    private fun pump(record: AudioRecord, encoder: MediaCodec, minBuf: Int) {
        val pcm = ByteArray(minBuf)
        while (running) {
            val read = record.read(pcm, 0, pcm.size)
            if (read <= 0) continue
            val index = try {
                encoder.dequeueInputBuffer(10_000)
            } catch (_: Exception) {
                break
            }
            if (index >= 0) {
                val input = encoder.getInputBuffer(index) ?: continue
                input.clear()
                input.put(pcm, 0, read)
                val pts = System.nanoTime() / 1000
                encoder.queueInputBuffer(index, 0, read, pts, 0)
            }
        }
    }

    private fun drain(encoder: MediaCodec) {
        val info = MediaCodec.BufferInfo()
        while (running) {
            val index = try {
                encoder.dequeueOutputBuffer(info, 10_000)
            } catch (_: Exception) {
                break
            }
            when {
                index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                    val csd = encoder.outputFormat.getByteBuffer("csd-0")
                    val desc = if (csd != null) {
                        val bytes = ByteArray(csd.remaining())
                        csd.duplicate().get(bytes)
                        Base64.encodeToString(bytes, Base64.NO_WRAP)
                    } else {
                        ""
                    }
                    sink(
                        Protocol.encodeJson(
                            Protocol.AUDIO_CONFIG,
                            JSONObject()
                                .put("codec", "mp4a.40.2")
                                .put("rate", 48000)
                                .put("ch", 2)
                                .put("description", desc),
                        ),
                    )
                }
                index >= 0 -> {
                    val buffer = encoder.getOutputBuffer(index)
                    if (buffer != null && info.size > 0 && info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0) {
                        val payload = ByteArray(info.size)
                        buffer.position(info.offset)
                        buffer.get(payload)
                        sink(Protocol.encode(Protocol.AUDIO, payload, info.presentationTimeUs, 1))
                    }
                    encoder.releaseOutputBuffer(index, false)
                }
            }
        }
    }
}
