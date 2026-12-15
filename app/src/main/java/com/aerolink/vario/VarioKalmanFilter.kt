package com.aerolink.vario

import kotlin.math.pow

/**
 * Filtro de Kalman de 3 estados para Variômetro de Parapente.
 * Funde altitude barométrica com aceleração vertical no referencial terrestre.
 */
class VarioKalmanFilter(
    initialAltitude: Double = 0.0,
    private val qAltitude: Double = 0.05,
    private val qVelocity: Double = 0.25,
    private val qAccelBias: Double = 0.001,
    private val rBaro: Double = 0.85
) {
    var altitude: Double = initialAltitude
        private set
    var verticalSpeed: Double = 0.0
        private set
    private var accelBias: Double = 0.0

    private val p = Array(3) { DoubleArray(3) }

    init {
        p[0][0] = 10.0
        p[1][1] = 5.0
        p[2][2] = 1.0
    }

    fun predict(verticalAccelMps2: Double, dt: Double) {
        if (dt <= 0.0 || dt > 1.0) return

        val dt2 = dt * dt
        val dt3 = dt2 * dt
        val dt4 = dt3 * dt

        val a = verticalAccelMps2 - accelBias

        altitude += verticalSpeed * dt + 0.5 * a * dt2
        verticalSpeed += a * dt

        val p00 = p[0][0]; val p01 = p[0][1]; val p02 = p[0][2]
        val p10 = p[1][0]; val p11 = p[1][1]; val p12 = p[1][2]
        val p20 = p[2][0]; val p21 = p[2][1]; val p22 = p[2][2]

        val f02 = -0.5 * dt2
        val f12 = -dt

        val fp00 = p00 + dt * p10 + f02 * p20
        val fp01 = p01 + dt * p11 + f02 * p21
        val fp02 = p02 + dt * p12 + f02 * p22

        val fp10 = p10 + f12 * p20
        val fp11 = p11 + f12 * p21
        val fp12 = p12 + f12 * p22

        val fp20 = p20
        val fp21 = p21
        val fp22 = p22

        p[0][0] = fp00 + fp01 * dt + fp02 * f02 + (0.25 * dt4 * qVelocity) + qAltitude * dt
        p[0][1] = fp01 + fp02 * f12 + (0.5 * dt3 * qVelocity)
        p[0][2] = fp02

        p[1][0] = fp10 + fp11 * dt + fp12 * f02 + (0.5 * dt3 * qVelocity)
        p[1][1] = fp11 + fp12 * f12 + (dt2 * qVelocity)
        p[1][2] = fp12

        p[2][0] = fp20 + fp21 * dt + fp22 * f02
        p[2][1] = fp21 + fp22 * f12
        p[2][2] = fp22 + qAccelBias * dt
    }

    fun updateBarometer(baroAltitudeMeters: Double) {
        val innovation = baroAltitudeMeters - altitude
        val s = p[0][0] + rBaro
        if (s <= 1e-9) return

        val k0 = p[0][0] / s
        val k1 = p[1][0] / s
        val k2 = p[2][0] / s

        altitude += k0 * innovation
        verticalSpeed += k1 * innovation
        accelBias += k2 * innovation

        val p00 = p[0][0]; val p01 = p[0][1]; val p02 = p[0][2]
        val p10 = p[1][0]; val p11 = p[1][1]; val p12 = p[1][2]
        val p20 = p[2][0]; val p21 = p[2][1]; val p22 = p[2][2]

        p[0][0] = p00 - k0 * p00
        p[0][1] = p01 - k0 * p01
        p[0][2] = p02 - k0 * p02

        p[1][0] = p10 - k1 * p00
        p[1][1] = p11 - k1 * p01
        p[1][2] = p12 - k1 * p02

        p[2][0] = p20 - k2 * p00
        p[2][1] = p21 - k2 * p01
        p[2][2] = p22 - k2 * p02
    }

    companion object {
        fun pressureToAltitude(pressureHpa: Double, qnhHpa: Double = 1013.25): Double {
            return 44330.0 * (1.0 - (pressureHpa / qnhHpa).pow(0.19029495))
        }
    }
}
