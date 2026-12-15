package com.aerolink.vario

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.os.Bundle
import android.os.Looper
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.LocalTextStyle
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableDoubleStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import com.google.android.gms.location.FusedLocationProviderClient
import com.google.android.gms.location.LocationCallback
import com.google.android.gms.location.LocationRequest
import com.google.android.gms.location.LocationResult
import com.google.android.gms.location.LocationServices
import com.google.android.gms.location.Priority
import kotlin.concurrent.thread
import kotlin.math.PI
import kotlin.math.max
import kotlin.math.sin

class MainActivity : ComponentActivity(), SensorEventListener {

    private lateinit var sensorManager: SensorManager
    private lateinit var fusedLocationClient: FusedLocationProviderClient

    private val kalmanFilter = VarioKalmanFilter(initialAltitude = 0.0)
    private val windEstimator = ThermalWindEstimator(windowSize = 30)

    private var lastAccelTimestampNs: Long = 0L
    private val rotationMatrix = FloatArray(9)
    private val linearAccelDevice = FloatArray(3)
    private var hasRotation = false
    private var isBaroInitialized = false

    private val altitudeState = mutableDoubleStateOf(0.0)
    private val varioState = mutableDoubleStateOf(0.0)
    private val groundSpeedState = mutableDoubleStateOf(0.0)
    private val latState = mutableDoubleStateOf(0.0)
    private val lonState = mutableDoubleStateOf(0.0)
    private val windEstimateState = mutableStateOf<WindEstimate?>(null)
    private val audioMutedState = mutableStateOf(false)
    private val hasBarometerState = mutableStateOf(true)

    @Volatile
    private var isRunningAudio = true

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        sensorManager = getSystemService(Context.SENSOR_SERVICE) as SensorManager
        fusedLocationClient = LocationServices.getFusedLocationProviderClient(this)
        hasBarometerState.value = sensorManager.getDefaultSensor(Sensor.TYPE_PRESSURE) != null

        PcTelemetryBridge.initTts(this)
        PcTelemetryBridge.connect()
        startVarioAudioSynthesizer()

        setContent {
            val permissionLauncher = rememberLauncherForActivityResult(
                ActivityResultContracts.RequestMultiplePermissions()
            ) { perms ->
                if (perms[Manifest.permission.ACCESS_FINE_LOCATION] == true) {
                    startGpsUpdates()
                }
            }

            val micPermissionLauncher = rememberLauncherForActivityResult(
                ActivityResultContracts.RequestPermission()
            ) { granted ->
                if (granted) {
                    PcTelemetryBridge.togglePtt()
                } else {
                    PcTelemetryBridge.pttStatus.value = "Permissão de microfone recusada"
                }
            }

            LaunchedEffect(Unit) {
                val needed = arrayOf(
                    Manifest.permission.ACCESS_FINE_LOCATION,
                    Manifest.permission.RECORD_AUDIO
                )
                if (ContextCompat.checkSelfPermission(this@MainActivity, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED) {
                    startGpsUpdates()
                }
                if (!needed.all { ContextCompat.checkSelfPermission(this@MainActivity, it) == PackageManager.PERMISSION_GRANTED }) {
                    permissionLauncher.launch(needed)
                }
            }

            CockpitHudScreen(
                altitude = altitudeState.doubleValue,
                vario = varioState.doubleValue,
                groundSpeedKmh = groundSpeedState.doubleValue,
                hasBarometer = hasBarometerState.value,
                isMuted = audioMutedState.value,
                onToggleMute = { audioMutedState.value = !audioMutedState.value },
                pcUrl = PcTelemetryBridge.serverUrl.value,
                pcStatus = PcTelemetryBridge.connectionStatus.value,
                lastMessage = PcTelemetryBridge.lastRadioMessage.value,
                pttActive = PcTelemetryBridge.isPttRecording.value,
                pttStatusText = PcTelemetryBridge.pttStatus.value,
                onReconnectPc = { newUrl -> PcTelemetryBridge.reconnect(newUrl) },
                onSendText = { msg -> PcTelemetryBridge.sendTextMessage(msg) },
                onTogglePtt = {
                    if (ContextCompat.checkSelfPermission(this@MainActivity, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
                        PcTelemetryBridge.togglePtt()
                    } else {
                        micPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
                    }
                }
            )
        }
    }

    override fun onResume() {
        super.onResume()
        PcTelemetryBridge.connect()
        sensorManager.getDefaultSensor(Sensor.TYPE_PRESSURE)?.let {
            sensorManager.registerListener(this, it, SensorManager.SENSOR_DELAY_FASTEST)
        }
        sensorManager.getDefaultSensor(Sensor.TYPE_LINEAR_ACCELERATION)?.let {
            sensorManager.registerListener(this, it, SensorManager.SENSOR_DELAY_GAME)
        }
        sensorManager.getDefaultSensor(Sensor.TYPE_ROTATION_VECTOR)?.let {
            sensorManager.registerListener(this, it, SensorManager.SENSOR_DELAY_GAME)
        }
    }

    override fun onPause() {
        super.onPause()
        sensorManager.unregisterListener(this)
    }

    override fun onDestroy() {
        isRunningAudio = false
        super.onDestroy()
    }

    private fun pushTelemetryToPc() {
        val w = windEstimateState.value
        PcTelemetryBridge.sendTelemetry(
            vario = varioState.doubleValue,
            altitude = altitudeState.doubleValue,
            windSpeed = w?.speedKmh ?: 0.0,
            windDir = w?.directionFromDeg ?: 0.0,
            thermalStrength = max(0.0, varioState.doubleValue),
            lat = latState.doubleValue,
            lon = lonState.doubleValue
        )
    }

    override fun onSensorChanged(event: SensorEvent) {
        when (event.sensor.type) {
            Sensor.TYPE_ROTATION_VECTOR -> {
                SensorManager.getRotationMatrixFromVector(rotationMatrix, event.values)
                hasRotation = true
            }
            Sensor.TYPE_LINEAR_ACCELERATION -> {
                if (!hasRotation) return
                linearAccelDevice[0] = event.values[0]
                linearAccelDevice[1] = event.values[1]
                linearAccelDevice[2] = event.values[2]

                val earthAccelZ = (rotationMatrix[6] * linearAccelDevice[0] +
                        rotationMatrix[7] * linearAccelDevice[1] +
                        rotationMatrix[8] * linearAccelDevice[2]).toDouble()

                if (lastAccelTimestampNs != 0L) {
                    val dt = (event.timestamp - lastAccelTimestampNs) / 1_000_000_000.0
                    kalmanFilter.predict(earthAccelZ, dt)
                    altitudeState.doubleValue = kalmanFilter.altitude
                    varioState.doubleValue = kalmanFilter.verticalSpeed
                    pushTelemetryToPc()
                }
                lastAccelTimestampNs = event.timestamp
            }
            Sensor.TYPE_PRESSURE -> {
                val pressureHpa = event.values[0].toDouble()
                val baroAlt = VarioKalmanFilter.pressureToAltitude(pressureHpa)
                if (!isBaroInitialized) {
                    repeat(20) { kalmanFilter.updateBarometer(baroAlt) }
                    isBaroInitialized = true
                } else {
                    kalmanFilter.updateBarometer(baroAlt)
                }
                altitudeState.doubleValue = kalmanFilter.altitude
                varioState.doubleValue = kalmanFilter.verticalSpeed
                pushTelemetryToPc()
            }
        }
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {}

    @SuppressLint("MissingPermission")
    private fun startGpsUpdates() {
        val request = LocationRequest.Builder(Priority.PRIORITY_HIGH_ACCURACY, 1000L)
            .setMinUpdateIntervalMillis(500L)
            .build()

        fusedLocationClient.requestLocationUpdates(request, object : LocationCallback() {
            override fun onLocationResult(result: LocationResult) {
                val loc = result.lastLocation ?: return
                latState.doubleValue = loc.latitude
                lonState.doubleValue = loc.longitude
                groundSpeedState.doubleValue = loc.speed * 3.6
                if (!hasBarometerState.value && loc.hasAltitude()) {
                    altitudeState.doubleValue = loc.altitude
                }
                if (loc.hasBearing() && loc.hasSpeed()) {
                    val sample = GpsSample(
                        timestampMs = loc.time,
                        speedMps = loc.speed.toDouble(),
                        bearingDeg = loc.bearing.toDouble()
                    )
                    windEstimator.addSample(sample)?.let {
                        windEstimateState.value = it
                    }
                }
                pushTelemetryToPc()
            }
        }, Looper.getMainLooper())
    }

    private fun startVarioAudioSynthesizer() {
        thread(start = true, isDaemon = true) {
            val sampleRate = 22050
            val minBuffer = AudioTrack.getMinBufferSize(
                sampleRate,
                AudioFormat.CHANNEL_OUT_MONO,
                AudioFormat.ENCODING_PCM_16BIT
            )
            val audioTrack = AudioTrack.Builder()
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_ASSISTANCE_SONIFICATION)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                        .build()
                )
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setSampleRate(sampleRate)
                        .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                        .build()
                )
                .setBufferSizeInBytes(minBuffer)
                .setTransferMode(AudioTrack.MODE_STREAM)
                .build()

            audioTrack.play()
            val buffer = ShortArray(1024)
            var phase = 0.0
            var cycleTimerSec = 0.0

            while (isRunningAudio) {
                val v = varioState.doubleValue
                val muted = audioMutedState.value || PcTelemetryBridge.isPttRecording.value

                val isClimbing = v >= 0.2
                val isSinking = v <= -2.2

                val freqHz = when {
                    isClimbing -> (650.0 + v.coerceIn(0.0, 8.0) * 110.0)
                    isSinking -> 280.0
                    else -> 0.0
                }
                val beepPeriodSec = if (isClimbing) (0.55 - v.coerceIn(0.0, 6.0) * 0.065).coerceAtLeast(0.14) else 0.8

                for (i in buffer.indices) {
                    cycleTimerSec += 1.0 / sampleRate
                    if (cycleTimerSec >= beepPeriodSec) cycleTimerSec = 0.0

                    val toneOn = !muted && ((isClimbing && cycleTimerSec < beepPeriodSec * 0.5) || isSinking)
                    if (toneOn && freqHz > 0.0) {
                        buffer[i] = (sin(phase) * 14000.0).toInt().toShort()
                        phase += 2.0 * PI * freqHz / sampleRate
                        if (phase > 2.0 * PI) phase -= 2.0 * PI
                    } else {
                        buffer[i] = 0
                    }
                }
                audioTrack.write(buffer, 0, buffer.size)
            }
            audioTrack.stop()
            audioTrack.release()
        }
    }
}

@Composable
fun CockpitHudScreen(
    altitude: Double,
    vario: Double,
    groundSpeedKmh: Double,
    hasBarometer: Boolean,
    isMuted: Boolean,
    onToggleMute: () -> Unit,
    pcUrl: String,
    pcStatus: String,
    lastMessage: String,
    pttActive: Boolean,
    pttStatusText: String,
    onReconnectPc: (String) -> Unit,
    onSendText: (String) -> Unit,
    onTogglePtt: () -> Unit
) {
    var editableUrl by remember(pcUrl) { mutableStateOf(pcUrl) }
    var chatInput by remember { mutableStateOf("") }

    val varioColor = when {
        vario >= 0.2 -> Color(0xFF00E676)
        vario <= -2.0 -> Color(0xFFFF5252)
        else -> Color(0xFF90CAF9)
    }
    val statusColor = if (pcStatus.contains("CONECTADO AO PC")) Color(0xFF00E676) else Color(0xFFFFB74D)

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(Color(0xFF0D1117))
            .verticalScroll(rememberScrollState())
            .padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = if (hasBarometer) "BARO+IMU ATIVO" else "MODO GPS (SEM BARO)",
                color = if (hasBarometer) Color(0xFF00E676) else Color(0xFFFFB74D),
                fontSize = 12.sp,
                fontWeight = FontWeight.Bold
            )
            Button(
                onClick = onToggleMute,
                colors = ButtonDefaults.buttonColors(
                    containerColor = if (isMuted) Color(0xFF424242) else Color(0xFF1E88E5)
                )
            ) {
                Text(if (isMuted) "VARIO: MUDO" else "VARIO: SOM", fontSize = 12.sp)
            }
        }

        Card(
            modifier = Modifier.fillMaxWidth(),
            colors = CardDefaults.cardColors(containerColor = Color(0xFF161B22)),
            shape = RoundedCornerShape(14.dp)
        ) {
            Column(modifier = Modifier.padding(12.dp)) {
                Text("LINK PC: $pcStatus", color = statusColor, fontSize = 12.sp, fontWeight = FontWeight.Bold)
                Spacer(modifier = Modifier.height(4.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    OutlinedTextField(
                        value = editableUrl,
                        onValueChange = { editableUrl = it },
                        singleLine = true,
                        modifier = Modifier.weight(1f),
                        textStyle = LocalTextStyle.current.copy(color = Color.White, fontSize = 13.sp)
                    )
                    Button(onClick = { onReconnectPc(editableUrl) }) {
                        Text("Ligar", fontSize = 12.sp)
                    }
                }
            }
        }

        Card(
            modifier = Modifier.fillMaxWidth(),
            colors = CardDefaults.cardColors(containerColor = Color(0xFF161B22)),
            shape = RoundedCornerShape(16.dp)
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(14.dp),
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                Text("VARIO (m/s)", color = Color.Gray, fontSize = 12.sp)
                Text(
                    text = String.format("%+.1f", vario),
                    color = varioColor,
                    fontSize = 54.sp,
                    fontWeight = FontWeight.Black
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceAround
                ) {
                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        Text("ALTITUDE", color = Color.Gray, fontSize = 11.sp)
                        Text("${altitude.toInt()} m", color = Color.White, fontSize = 22.sp, fontWeight = FontWeight.Bold)
                    }
                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        Text("VEL. SOLO", color = Color.Gray, fontSize = 11.sp)
                        Text("${groundSpeedKmh.toInt()} km/h", color = Color.White, fontSize = 22.sp, fontWeight = FontWeight.Bold)
                    }
                }
            }
        }

        Card(
            modifier = Modifier.fillMaxWidth(),
            colors = CardDefaults.cardColors(containerColor = Color(0xFF161B22)),
            shape = RoundedCornerShape(14.dp)
        ) {
            Column(modifier = Modifier.padding(12.dp)) {
                Text("RÁDIO TEXTO (PC ↔ CELULAR)", color = Color(0xFF64B5F6), fontSize = 12.sp, fontWeight = FontWeight.Bold)
                Spacer(modifier = Modifier.height(6.dp))
                Text(
                    text = lastMessage,
                    color = Color(0xFF00E676),
                    fontSize = 15.sp,
                    fontWeight = FontWeight.SemiBold
                )
                Spacer(modifier = Modifier.height(8.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    OutlinedTextField(
                        value = chatInput,
                        onValueChange = { chatInput = it },
                        placeholder = { Text("Mensagem p/ PC...", color = Color.Gray, fontSize = 13.sp) },
                        singleLine = true,
                        modifier = Modifier.weight(1f),
                        textStyle = LocalTextStyle.current.copy(color = Color.White, fontSize = 14.sp)
                    )
                    Button(
                        onClick = {
                            if (chatInput.isNotBlank()) {
                                onSendText(chatInput)
                                chatInput = ""
                            }
                        }
                    ) {
                        Text("Enviar", fontSize = 12.sp)
                    }
                }
            }
        }

        Button(
            onClick = onTogglePtt,
            modifier = Modifier
                .fillMaxWidth()
                .height(84.dp),
            shape = RoundedCornerShape(18.dp),
            colors = ButtonDefaults.buttonColors(
                containerColor = if (pttActive) Color(0xFFD32F2F) else Color(0xFF2E7D32)
            )
        ) {
            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                Text(
                    text = if (pttActive) "GRAVANDO VOZ (TOQUE P/ PARAR)" else "TOQUE PARA FALAR (PTT VOZ)",
                    color = Color.White,
                    fontSize = 16.sp,
                    fontWeight = FontWeight.Bold
                )
                Text(
                    text = pttStatusText,
                    color = Color.White.copy(alpha = 0.9f),
                    fontSize = 12.sp
                )
            }
        }
    }
}
