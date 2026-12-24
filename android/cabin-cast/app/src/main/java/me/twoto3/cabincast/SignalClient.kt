package me.twoto3.cabincast

import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONObject
import java.util.concurrent.TimeUnit

class SignalClient(
    private val url: String,
    private val listener: Listener,
) {
    interface Listener {
        fun onSignal(msg: JSONObject)
        fun onSignalClosed()
    }

    private val http = OkHttpClient.Builder()
        .pingInterval(20, TimeUnit.SECONDS)
        .readTimeout(0, TimeUnit.MILLISECONDS)
        .build()
    private var socket: WebSocket? = null

    fun connect(code: String) {
        if (url.isBlank()) return
        val request = Request.Builder().url(url).build()
        socket = http.newWebSocket(request, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                webSocket.send(
                    JSONObject()
                        .put("t", "hello")
                        .put("role", "caster")
                        .put("code", code)
                        .toString(),
                )
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                try {
                    listener.onSignal(JSONObject(text))
                } catch (_: Exception) {
                }
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                listener.onSignalClosed()
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                listener.onSignalClosed()
            }
        })
    }

    fun send(msg: JSONObject) {
        socket?.send(msg.toString())
    }

    fun close() {
        try { socket?.close(1000, "stop") } catch (_: Exception) {}
        socket = null
    }
}
