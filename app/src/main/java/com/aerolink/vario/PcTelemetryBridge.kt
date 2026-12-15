package com.aerolink.vario

import okhttp3.*
import org.json.JSONObject
import java.util.concurrent.TimeUnit

object PcTelemetryBridge {
    private var webSocket: WebSocket? = null
    private var lastSendMs: Long = 0L
    private const val DEFAULT_URL = "ws://192.168.3.130:8080"

    private val client = OkHttpClient.Builder()
        .pingInterval(15, TimeUnit.SECONDS)
        .build()

    fun connect(url: String = DEFAULT_URL) {
        if (webSocket != null) return
        val request = Request.Builder().url(url).build()
        webSocket = client.newWebSocket(request, object : WebSocketListener() {
            override fun onMessage(ws: WebSocket, text: String) {
                if (text.contains("\"ping\"")) {
                    ws.send("""{"type":"pong","device":"Android AeroLink 3G"}""")
                }
            }
            override fun onFailure(ws: WebSocket, t: Throwable, response: Response?) {
                webSocket = null
            }
            override fun onClosed(ws: WebSocket, code: Int, reason: String) {
                webSocket = null
            }
        })
    }

    fun sendTelemetry(
        vario: Double,
        altitude: Double,
        windSpeed: Double = 0.0,
        windDir: Double = 0.0,
        thermalStrength: Double = 0.0,
        lat: Double = 0.0,
        lon: Double = 0.0
    ) {
        val now = System.currentTimeMillis()
        if (now - lastSendMs < 250) return
        lastSendMs = now

        if (webSocket == null) connect()

        val json = JSONObject().apply {
            put("vario", vario)
            put("altitude", altitude)
            put("windSpeed", windSpeed)
            put("windDir", windDir)
            put("thermalStrength", thermalStrength)
            put("lat", lat)
            put("lon", lon)
        }
        webSocket?.send(json.toString())
    }
}
