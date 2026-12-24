package me.twoto3.cabincast

import android.content.res.AssetManager
import android.util.Base64
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.net.ServerSocket
import java.net.Socket
import java.security.MessageDigest
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread

class LocalCastServer(
    private val assets: AssetManager,
    private val port: Int,
    private val onClientCount: (Int) -> Unit,
) {
    private val running = AtomicBoolean(false)
    private val clients = CopyOnWriteArrayList<WsClient>()
    private val pool = Executors.newCachedThreadPool()
    private var server: ServerSocket? = null

    fun start() {
        if (!running.compareAndSet(false, true)) return
        thread(name = "cabin-cast-http", isDaemon = true) {
            try {
                ServerSocket(port).use { ss ->
                    server = ss
                    while (running.get()) {
                        val socket = try {
                            ss.accept()
                        } catch (_: Exception) {
                            break
                        }
                        pool.execute { handle(socket) }
                    }
                }
            } catch (_: Exception) {
                running.set(false)
            }
        }
    }

    fun stop() {
        running.set(false)
        try { server?.close() } catch (_: Exception) {}
        clients.forEach { it.close() }
        clients.clear()
        onClientCount(0)
        pool.shutdownNow()
    }

    fun broadcast(frame: ByteArray) {
        val dead = mutableListOf<WsClient>()
        for (client in clients) {
            if (!client.sendBinary(frame)) dead += client
        }
        if (dead.isNotEmpty()) {
            clients.removeAll(dead.toSet())
            onClientCount(clients.size)
        }
    }

    fun clientCount(): Int = clients.size

    private fun handle(socket: Socket) {
        socket.soTimeout = 15000
        try {
            val input = BufferedInputStream(socket.getInputStream())
            val output = BufferedOutputStream(socket.getOutputStream())
            val request = readHeaders(input) ?: return socket.closeQuietly()
            val path = request.path.substringBefore("?")
            if (request.upgrade.equals("websocket", true) && path == "/stream") {
                handshake(output, request.webSocketKey ?: return socket.closeQuietly())
                socket.soTimeout = 0
                val client = WsClient(socket, input, output)
                clients += client
                onClientCount(clients.size)
                client.readUntilClose()
                clients.remove(client)
                onClientCount(clients.size)
                return
            }
            serveHttp(output, path)
        } catch (_: Exception) {
        } finally {
            if (!socket.isClosed && clients.none { it.socket === socket }) {
                socket.closeQuietly()
            }
        }
    }

    private fun serveHttp(output: BufferedOutputStream, rawPath: String) {
        val path = when (rawPath) {
            "/", "/index.html", "/cast", "/cast/" -> "index.html"
            else -> rawPath.trimStart('/')
        }
        val allowed = setOf(
            "index.html", "cast.css", "cast.js", "protocol.js", "config.js",
            "styles.css", "favicon.svg",
        )
        if (path !in allowed) {
            writeResponse(output, 404, "text/plain", "Not found".toByteArray())
            return
        }
        val bytes = assets.open("viewer/$path").use { it.readBytes() }
        val type = when {
            path.endsWith(".html") -> "text/html; charset=utf-8"
            path.endsWith(".css") -> "text/css; charset=utf-8"
            path.endsWith(".js") -> "application/javascript; charset=utf-8"
            path.endsWith(".svg") -> "image/svg+xml"
            else -> "application/octet-stream"
        }
        writeResponse(output, 200, type, bytes)
    }

    private fun writeResponse(output: BufferedOutputStream, code: Int, type: String, body: ByteArray) {
        val reason = if (code == 200) "OK" else "Not Found"
        val header = "HTTP/1.1 $code $reason\r\nContent-Type: $type\r\nContent-Length: ${body.size}\r\nConnection: close\r\nCache-Control: no-store\r\n\r\n"
        output.write(header.toByteArray())
        output.write(body)
        output.flush()
    }

    private fun handshake(output: BufferedOutputStream, key: String) {
        val accept = Base64.encodeToString(
            MessageDigest.getInstance("SHA-1").digest((key + "258EAFA5-E914-47DA-95CA-C5AB0DC85B11").toByteArray()),
            Base64.NO_WRAP,
        )
        val response = "HTTP/1.1 101 Switching Protocols\r\nUpgrade: websocket\r\nConnection: Upgrade\r\nSec-WebSocket-Accept: $accept\r\n\r\n"
        output.write(response.toByteArray())
        output.flush()
    }

    private data class HttpRequest(
        val path: String,
        val upgrade: String?,
        val webSocketKey: String?,
    )

    private fun readHeaders(input: BufferedInputStream): HttpRequest? {
        val lines = mutableListOf<String>()
        val buf = StringBuilder()
        while (true) {
            val b = input.read()
            if (b < 0) return null
            if (b == '\n'.code) {
                val line = buf.toString().trimEnd('\r')
                buf.setLength(0)
                if (line.isEmpty()) break
                lines += line
                if (lines.size > 80) return null
            } else {
                buf.append(b.toChar())
                if (buf.length > 4096) return null
            }
        }
        if (lines.isEmpty()) return null
        val parts = lines[0].split(" ")
        if (parts.size < 2) return null
        var upgrade: String? = null
        var key: String? = null
        for (line in lines.drop(1)) {
            val idx = line.indexOf(':')
            if (idx <= 0) continue
            val name = line.substring(0, idx).trim().lowercase()
            val value = line.substring(idx + 1).trim()
            if (name == "upgrade") upgrade = value
            if (name == "sec-websocket-key") key = value
        }
        return HttpRequest(parts[1], upgrade, key)
    }

    private class WsClient(
        val socket: Socket,
        private val input: BufferedInputStream,
        private val output: BufferedOutputStream,
    ) {
        @Synchronized
        fun sendBinary(payload: ByteArray): Boolean {
            return try {
                writeFrame(0x2, payload)
                true
            } catch (_: Exception) {
                close()
                false
            }
        }

        fun readUntilClose() {
            try {
                while (!socket.isClosed) {
                    val frame = readFrame() ?: break
                    if (frame.opcode == 0x8) break
                    if (frame.opcode == 0x9) writeFrame(0xA, frame.payload)
                }
            } catch (_: Exception) {
            } finally {
                close()
            }
        }

        fun close() {
            socket.closeQuietly()
        }

        private data class Frame(val opcode: Int, val payload: ByteArray)

        private fun readFrame(): Frame? {
            val b0 = input.read()
            val b1 = input.read()
            if (b0 < 0 || b1 < 0) return null
            val opcode = b0 and 0x0F
            val masked = b1 and 0x80 != 0
            var len = (b1 and 0x7F).toLong()
            if (len == 126L) {
                len = ((input.read() shl 8) or input.read()).toLong()
            } else if (len == 127L) {
                var value = 0L
                repeat(8) { value = (value shl 8) or input.read().toLong() }
                len = value
            }
            if (len > 1_000_000) return null
            val mask = ByteArray(4)
            if (masked) {
                if (input.read(mask) != 4) return null
            }
            val payload = ByteArray(len.toInt())
            var off = 0
            while (off < payload.size) {
                val n = input.read(payload, off, payload.size - off)
                if (n < 0) return null
                off += n
            }
            if (masked) {
                for (i in payload.indices) payload[i] = (payload[i].toInt() xor mask[i % 4].toInt()).toByte()
            }
            return Frame(opcode, payload)
        }

        @Synchronized
        private fun writeFrame(opcode: Int, payload: ByteArray) {
            val header = ArrayList<Byte>()
            header += (0x80 or opcode).toByte()
            when {
                payload.size < 126 -> header += payload.size.toByte()
                payload.size < 65536 -> {
                    header += 126
                    header += (payload.size shr 8).toByte()
                    header += payload.size.toByte()
                }
                else -> {
                    header += 127
                    val len = payload.size.toLong()
                    for (shift in 56 downTo 0 step 8) header += ((len shr shift) and 0xFF).toByte()
                }
            }
            output.write(header.toByteArray())
            output.write(payload)
            output.flush()
        }
    }
}

private fun Socket.closeQuietly() {
    try { close() } catch (_: Exception) {}
}
