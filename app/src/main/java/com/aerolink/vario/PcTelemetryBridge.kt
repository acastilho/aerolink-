package com.aerolink.vario

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.speech.tts.TextToSpeech
import android.util.Base64
import androidx.compose.runtime.mutableStateOf
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONObject
import java.util.Locale
import java.util.UUID
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

object PcTelemetryBridge {
    private var webSocket: WebSocket? = null
    private var lastSendMs: Long = 0L
    private var lastConnectAttemptMs: Long = 0L
    private val mainHandler = Handler(Looper.getMainLooper())
    private var tts: TextToSpeech? = null

    var serverUrl = mutableStateOf("ws://192.168.3.130:8080")
    var connectionStatus = mutableStateOf("DESCONECTADO")
    var lastRadioMessage = mutableStateOf("Nenhuma mensagem recebida ainda.")
    var pttStatus = mutableStateOf("Toque no botão PTT para falar")

    private val pilotId = "${Build.MODEL}-${UUID.randomUUID().toString().take(4)}"
    private val pilotName = "${Build.MANUFACTURER} ${Build.MODEL}"

    var isPttRecording = mutableStateOf(false)
    private var audioTrackPlayer: AudioTrack? = null

    private val client = OkHttpClient.Builder()
        .pingInterval(10, TimeUnit.SECONDS)
        .connectTimeout(4, TimeUnit.SECONDS)
        .build()

    fun initTts(context: Context) {
        if (tts != null) return
        tts = TextToSpeech(context.applicationContext) { status ->
            if (status == TextToSpeech.SUCCESS) {
                tts?.language = Locale("pt", "BR")
            }
        }
    }

    private fun uiUpdate(block: () -> Unit) {
        mainHandler.post(block)
    }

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
        uiUpdate { serverUrl.value = url }
        val now = System.currentTimeMillis()
        if (webSocket != null || now - lastConnectAttemptMs < 3000) return
        lastConnectAttemptMs = now
        uiUpdate { connectionStatus.value = "CONECTANDO..." }

        try {
            val request = Request.Builder().url(url).build()
            webSocket = client.newWebSocket(request, object : WebSocketListener() {
                override fun onOpen(ws: WebSocket, response: Response) {
                    uiUpdate { connectionStatus.value = "CONECTADO AO PC" }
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
                            "ping" -> {
                                val pong = JSONObject().apply {
                                    put("type", "pong")
                                    put("pilotId", pilotId)
                                    put("pilotName", pilotName)
                                }
                                ws.send(pong.toString())
                            }
                            "radio_text" -> {
                                val sender = obj.optString("pilotName", "PC")
                                val msg = obj.optString("message", "")
                                if (msg.isNotEmpty()) {
                                    uiUpdate { lastRadioMessage.value = "$sender: $msg" }
                                    tts?.speak(msg, TextToSpeech.QUEUE_FLUSH, null, "radio_msg")
                                }
                            }
                            "ptt_audio" -> {
                                val b64 = obj.optString("audio")
                                val sr = obj.optInt("sampleRate", 16000)
                                if (b64.isNotEmpty() && !isPttRecording.value) {
                                    val pcmBytes = Base64.decode(b64, Base64.NO_WRAP)
                                    ensurePlayer(sr).write(pcmBytes, 0, pcmBytes.size)
                                }
                            }
                        }
                    } catch (_: Exception) {}
                }

                override fun onFailure(ws: WebSocket, t: Throwable, response: Response?) {
                    webSocket = null
                    uiUpdate { connectionStatus.value = "ERRO: ${t.message?.take(25) ?: "Sem rede"}" }
                }

                override fun onClosed(ws: WebSocket, code: Int, reason: String) {
                    webSocket = null
                    uiUpdate { connectionStatus.value = "DESCONECTADO" }
                }
            })
        } catch (e: Exception) {
            webSocket = null
            uiUpdate { connectionStatus.value = "URL INVÁLIDA" }
        }
    }

    fun reconnect(newUrl: String) {
        webSocket?.close(1000, "Reconnect")
        webSocket = null
        lastConnectAttemptMs = 0L
        connect(newUrl)
    }

    fun sendTextMessage(message: String) {
        val clean = message.trim()
        if (clean.isEmpty()) return
        if (webSocket == null) connect()
        val json = JSONObject().apply {
            put("type", "radio_text")
            put("pilotId", pilotId)
            put("pilotName", pilotName)
            put("message", clean)
        }
        val sent = webSocket?.send(json.toString()) ?: false
        uiUpdate {
            lastRadioMessage.value = if (sent) "Você: $clean" else "Falha ao enviar (sem conexão)"
        }
    }

    @SuppressLint("MissingPermission")
    fun togglePtt() {
        val nextState = !isPttRecording.value
        isPttRecording.value = nextState
        if (!nextState) {
            uiUpdate { pttStatus.value = "Transmissão encerrada." }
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
                    MediaRecorder.AudioSource.MIC,
                    sampleRate,
                    AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT,
                    minBuf
                )
            } catch (e: Exception) {
                uiUpdate {
                    isPttRecording.value = false
                    pttStatus.value = "ERRO: Permissão de Microfone negada!"
                }
                return@thread
            }

            if (recorder.state != AudioRecord.STATE_INITIALIZED) {
                recorder.release()
                uiUpdate {
                    isPttRecording.value = false
                    pttStatus.value = "ERRO: Ative o Microfone nas definições da App"
                }
                return@thread
            }

            val buffer = ByteArray(3200)
            var packets = 0
            recorder.startRecording()
            try {
                while (isPttRecording.value) {
                    val read = recorder.read(buffer, 0, buffer.size)
                    if (read > 0) {
                        packets++
                        if (packets % 5 == 1) {
                            val count = packets
                            uiUpdate { pttStatus.value = "MIC AO VIVO • Pacotes: $count" }
                        }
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
        if (now - lastSendMs < 350) return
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
