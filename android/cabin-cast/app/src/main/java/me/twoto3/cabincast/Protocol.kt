package me.twoto3.cabincast

import org.json.JSONObject
import java.nio.ByteBuffer
import java.nio.ByteOrder

object Protocol {
    const val MAGIC = 0xC5
    const val VERSION = 1
    const val HEADER = 16

    const val HELLO = 1
    const val VIDEO_CONFIG = 2
    const val VIDEO = 3
    const val AUDIO_CONFIG = 4
    const val AUDIO = 5
    const val JPEG = 6
    const val PING = 7

    fun encode(type: Int, payload: ByteArray, ptsUs: Long, flags: Int = 0): ByteArray {
        val out = ByteArray(HEADER + payload.size)
        val buf = ByteBuffer.wrap(out).order(ByteOrder.BIG_ENDIAN)
        out[0] = MAGIC.toByte()
        out[1] = VERSION.toByte()
        out[2] = type.toByte()
        out[3] = flags.toByte()
        buf.putInt(4, (ptsUs ushr 32).toInt())
        buf.putInt(8, ptsUs.toInt())
        buf.putInt(12, payload.size)
        System.arraycopy(payload, 0, out, HEADER, payload.size)
        return out
    }

    fun encodeJson(type: Int, json: JSONObject, ptsUs: Long = 0L): ByteArray {
        return encode(type, json.toString().toByteArray(Charsets.UTF_8), ptsUs)
    }
}
