package com.aerolink.vario

import android.annotation.SuppressLint
import android.media.*
import android.os.Build
import android.util.Base64
import androidx.compose.runtime.mutableStateOf
import okhttp3.*
import org.json.JSONObject
import java.util.UUID
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

object PcTelemetryBridge {
    private var webSocket: WebSocket? = null
    private var lastSendMs: Long = 0L
    private var lastConnectAttemptMs: Long = 0L

    var serverUrl = mutableStateOf("ws://192.168.3.130:8080")
    var connectionStatus = mutableStateOf("DESCONECTADO")
    var pttDebugStatus = mutableStateOf("Canal: Rampa Sul • Indicativo: CAT-01")

    private val pilotId = "${Build.MODEL}-${UUID.randomUUID().toString().take(4)}"
    private val pilotName = "${Build.MANUFACTURER} ${Build.MODEL}"

    @Volatile
    private var isPttRecording = false
    private var audioTrackPlayer: AudioTrack? = null

    private val client = OkHttpClient.Builder()
        .pingInterval(10, TimeUnit.SECONDS)
        .connectTimeout(4, TimeUnit.SECONDS)
        .build()

    private fun ensurePlayer(sampleRate: Int = 16000): AudioTrack {
        audioTrackPlayer?.let {
            if (it.state == AudioTrack.STATE_INITIALIZED) {
                if (it.playState != AudioTrack.PLAYSTATE_PLAYING) it.play()
                return it
            }
        }
        val minBuf = AudioTrack.getMinBufferSize(
            sampleRate,
            AudioFormat.CHANNEL_OUT_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        )
        val track = AudioTrack.Builder()
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build()
            )
            .setAudioFormat(
                AudioFormat.Builder()
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setSampleRate(sampleRate)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                    .build()
            )
            .setBufferSizeInBytes(minBuf.coerceAtLeast(4096))
            .setTransferMode(AudioTrack.MODE_STREAM)
            .build()
        track.play()
        audioTrackPlayer = track
        return track
    }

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
                    try {
                        val obj = JSONObject(text)
                        when (obj.optString("type")) {
                            "ping" -> ws.send("""{"type":"pong","pilotId":"$pilotId","pilotName":"$pilotName"}""")
                            "ptt_audio" -> {
                                val b64 = obj.optString("audio")
                                val sr = obj.optInt("sampleRate", 16000)
                                if (b64.isNotEmpty() && !isPttRecording) {
                                    val pcmBytes = Base64.decode(b64, Base64.NO_WRAP)
                                    ensurePlayer(sr).write(pcmBytes, 0, pcmBytes.size)
                                }
                            }
                            "radio_text" -> {
                                val msg = obj.optString("message")
                                if (msg.isNotEmpty()) {
                                    pttDebugStatus.value = "PC: $msg"
                                }
                            }
                        }
                    } catch (_: Exception) {}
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

    @SuppressLint("MissingPermission")
    fun setPttTransmitting(active: Boolean) {
        if (active == isPttRecording) return
        isPttRecording = active
        if (!active) {
            pttDebugStatus.value = "Canal: Rampa Sul • Indicativo: CAT-01"
            return
        }

        thread(start = true, isDaemon = true) {
            val sampleRate = 16000
            val minBuf = AudioRecord.getMinBufferSize(
                sampleRate,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT
            ).coerceAtLeast(3200)

            val recorder = try {
                AudioRecord(
                    MediaRecorder.AudioSource.VOICE_COMMUNICATION,
                    sampleRate,
                    AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT,
                    minBuf
                )
            } catch (e: Exception) {
                pttDebugStatus.value = "ERRO MIC: Permissão negada"
                isPttRecording = false
                return@thread
            }

            if (recorder.state != AudioRecord.STATE_INITIALIZED) {
                recorder.release()
                pttDebugStatus.value = "ERRO MIC: Hardware ocupado/negado"
                isPttRecording = false
                return@thread
            }

            val buffer = ByteArray(3200)
            var packetsSent = 0
            recorder.startRecording()
            try {
                while (isPttRecording) {
                    val read = recorder.read(buffer, 0, buffer.size)
                    if (read > 0) {
                        packetsSent++
                        pttDebugStatus.value = "MIC ATIVO • Pacotes enviados: $packetsSent"
                        val b64 = Base64.encodeToString(buffer, 0, read, Base64.NO_WRAP)
                        val json = JSONObject().apply {
                            put("type", "ptt_audio")
                            put("pilotId", pilotId)
                            put("pilotName", pilotName)
                            put("sampleRate", sampleRate)
                            put("audio", b64)
                        }
                        webSocket?.send(json.toString())
                    }
                }
            } finally {
                try {
                    recorder.stop()
                    recorder.release()
                } catch (_: Exception) {}
            }
        }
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
