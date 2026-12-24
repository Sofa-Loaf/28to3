package me.twoto3.cabincast

import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.projection.MediaProjection
import android.util.DisplayMetrics
import android.view.Surface
import org.json.JSONObject
import kotlin.concurrent.thread
import kotlin.math.roundToInt

class ScreenEncoder(
    private val projection: MediaProjection,
    private val metrics: DisplayMetrics,
    private val sink: (ByteArray) -> Unit,
) {
    private var codec: MediaCodec? = null
    private var display: VirtualDisplay? = null
    private var surface: Surface? = null
    @Volatile private var running = false
    var width: Int = 0
        private set
    var height: Int = 0
        private set

    fun start() {
        val (w, h) = scaledSize(metrics.widthPixels, metrics.heightPixels)
        width = w
        height = h
        val format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, w, h).apply {
            setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
            setInteger(MediaFormat.KEY_BIT_RATE, 4_000_000)
            setInteger(MediaFormat.KEY_FRAME_RATE, 30)
            setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
            setInteger(MediaFormat.KEY_PROFILE, MediaCodecInfo.CodecProfileLevel.AVCProfileBaseline)
        }
        val encoder = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
        encoder.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        val input = encoder.createInputSurface()
        encoder.start()
        codec = encoder
        surface = input
        display = projection.createVirtualDisplay(
            "cabin-cast",
            w,
            h,
            metrics.densityDpi,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
            input,
            null,
            null,
        )
        running = true
        thread(name = "cabin-cast-video", isDaemon = true) { drain(encoder) }
        sink(
            Protocol.encodeJson(
                Protocol.HELLO,
                JSONObject()
                    .put("v", 1)
                    .put("video", JSONObject().put("codec", "avc1.42E028").put("w", w).put("h", h))
                    .put("audio", JSONObject().put("codec", "mp4a.40.2").put("rate", 48000).put("ch", 2)),
            ),
        )
    }

    fun stop() {
        running = false
        try { display?.release() } catch (_: Exception) {}
        try { codec?.stop() } catch (_: Exception) {}
        try { codec?.release() } catch (_: Exception) {}
        try { surface?.release() } catch (_: Exception) {}
        display = null
        codec = null
        surface = null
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
                    val out = encoder.outputFormat
                    val csd0 = out.getByteBuffer("csd-0")
                    val csd1 = out.getByteBuffer("csd-1")
                    val bytes = concat(csd0, csd1)
                    if (bytes.isNotEmpty()) {
                        sink(
                            Protocol.encodeJson(
                                Protocol.VIDEO_CONFIG,
                                JSONObject()
                                    .put("codec", "avc1.42E028")
                                    .put("w", width)
                                    .put("h", height)
                                    .put("description", android.util.Base64.encodeToString(bytes, android.util.Base64.NO_WRAP)),
                            ),
                        )
                        sink(Protocol.encode(Protocol.VIDEO, bytes, 0, flags = 1))
                    }
                }
                index >= 0 -> {
                    val buffer = encoder.getOutputBuffer(index)
                    if (buffer != null && info.size > 0) {
                        val payload = ByteArray(info.size)
                        buffer.position(info.offset)
                        buffer.get(payload)
                        val key = info.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME != 0
                        val codecConfig = info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0
                        if (!codecConfig) {
                            sink(Protocol.encode(Protocol.VIDEO, payload, info.presentationTimeUs, if (key) 1 else 0))
                        }
                    }
                    encoder.releaseOutputBuffer(index, false)
                    if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) break
                }
            }
        }
    }

    private fun concat(a: java.nio.ByteBuffer?, b: java.nio.ByteBuffer?): ByteArray {
        val first = a?.let { buf -> ByteArray(buf.remaining()).also { buf.duplicate().get(it) } } ?: ByteArray(0)
        val second = b?.let { buf -> ByteArray(buf.remaining()).also { buf.duplicate().get(it) } } ?: ByteArray(0)
        return first + second
    }

    private fun scaledSize(srcW: Int, srcH: Int): Pair<Int, Int> {
        val longSide = maxOf(srcW, srcH).coerceAtLeast(1)
        val scale = if (longSide > 1280) 1280f / longSide else 1f
        var w = (srcW * scale).roundToInt()
        var h = (srcH * scale).roundToInt()
        if (w % 2 != 0) w -= 1
        if (h % 2 != 0) h -= 1
        return w.coerceAtLeast(2) to h.coerceAtLeast(2)
    }
}
