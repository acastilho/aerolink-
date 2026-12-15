package com.aerolink.vario

import android.os.Build
import androidx.compose.runtime.mutableStateOf
import okhttp3.*
import org.json.JSONObject
import java.util.UUID
import java.util.concurrent.TimeUnit

object PcTelemetryBridge {
    private var webSocket: WebSocket? = null
    private var lastSendMs: Long = 0L
    private var lastConnectAttemptMs: Long = 0L

    var serverUrl = mutableStateOf("ws://192.168.3.130:8080")
    var connectionStatus = mutableStateOf("DESCONECTADO")

    private val pilotId = "${Build.MODEL}-${UUID.randomUUID().toString().take(4)}"
    private val pilotName = "${Build.MANUFACTURER} ${Build.MODEL}"

    private val client = OkHttpClient.Builder()
        .pingInterval(10, TimeUnit.SECONDS)
        .connectTimeout(4, TimeUnit.SECONDS)
        .build()

    fun connect(url: String = serverUrl.value) {
        serverUrl.value = url
        val now = System.currentTimeMillis()
        if (webSocket != null || now - lastConnectAttemptMs < 3000) return
        lastConnectAttemptMs = now
        connectionStatus.value = "CONECTANDO..."

        try {
            val request = Request.Builder().url(url).build()
            webSocket = client.newWebSocket(request, object : WebSocketListener() {
                override fun onOpen(ws: WebSocket, response: Response) {
                    connectionStatus.value = "CONECTADO AO PC"
                    ws.send(JSONObject().apply {
                        put("pilotId", pilotId)
                        put("pilotName", pilotName)
                        put("vario", 0.0)
                        put("altitude", 0.0)
                    }.toString())
                }

                override fun onMessage(ws: WebSocket, text: String) {
                    if (text.contains("\"ping\"")) {
                        ws.send("""{"type":"pong","pilotId":"$pilotId","pilotName":"$pilotName"}""")
                    }
                }

                override fun onFailure(ws: WebSocket, t: Throwable, response: Response?) {
                    webSocket = null
                    connectionStatus.value = "ERRO: ${t.message?.take(28) ?: "Sem rede"}"
                }

                override fun onClosed(ws: WebSocket, code: Int, reason: String) {
                    webSocket = null
                    connectionStatus.value = "DESCONECTADO"
                }
            })
        } catch (e: Exception) {
            webSocket = null
            connectionStatus.value = "URL INVÁLIDA"
        }
    }

    fun reconnect(newUrl: String) {
        webSocket?.close(1000, "Reconnect")
        webSocket = null
        lastConnectAttemptMs = 0L
        connect(newUrl)
    }

    fun sendTelemetry(
        vario: Double,
        altitude: Double,
        windSpeed: Double,
        windDir: Double,
        thermalStrength: Double,
        lat: Double,
        lon: Double
    ) {
        val now = System.currentTimeMillis()
        if (now - lastSendMs < 300) return
        lastSendMs = now

        if (webSocket == null) {
            connect()
            return
        }

        val json = JSONObject().apply {
            put("pilotId", pilotId)
            put("pilotName", pilotName)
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
