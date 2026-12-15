package com.aerolink.vario

import kotlin.math.*

data class GpsSample(
    val timestampMs: Long,
    val speedMps: Double,
    val bearingDeg: Double
)

data class WindEstimate(
    val speedKmh: Double,
    val directionFromDeg: Double,
    val airspeedKmh: Double,
    val confidence: Double
)

class ThermalWindEstimator(
    private val windowSize: Int = 30
) {
    private val buffer = ArrayDeque<GpsSample>()

    fun addSample(sample: GpsSample): WindEstimate? {
        if (sample.speedMps < 1.5) return null

        buffer.addLast(sample)
        while (buffer.size > windowSize) {
            buffer.removeFirst()
        }

        if (buffer.size < 12) return null
        return computeWindFromOrbit()
    }

    private fun computeWindFromOrbit(): WindEstimate? {
        val bearings = buffer.map { it.bearingDeg }
        if (angularSpan(bearings) < 240.0) return null

        val n = buffer.size
        val vx = DoubleArray(n)
        val vy = DoubleArray(n)

        for (i in 0 until n) {
            val rad = Math.toRadians(buffer[i].bearingDeg)
            vx[i] = buffer[i].speedMps * sin(rad)
            vy[i] = buffer[i].speedMps * cos(rad)
        }

        var sumX = 0.0; var sumY = 0.0
        var sumX2 = 0.0; var sumY2 = 0.0; var sumXY = 0.0
        var sumZ = 0.0; var sumXZ = 0.0; var sumYZ = 0.0

        for (i in 0 until n) {
            val x = vx[i]
            val y = vy[i]
            val z = x * x + y * y
            sumX += x; sumY += y
            sumX2 += x * x; sumY2 += y * y; sumXY += x * y
            sumZ += z; sumXZ += x * z; sumYZ += y * z
        }

        val a = arrayOf(
            doubleArrayOf(sumX2, sumXY, sumX),
            doubleArrayOf(sumXY, sumY2, sumY),
            doubleArrayOf(sumX,  sumY,  n.toDouble())
        )
        val b = doubleArrayOf(sumXZ, sumYZ, sumZ)

        val sol = solveLinear3x3(a, b) ?: return null

        val windEast = sol[0] / 2.0
        val windNorth = sol[1] / 2.0
        val c = sol[2]

        val tasSq = c + windEast * windEast + windNorth * windNorth
        if (tasSq <= 0.0) return null

        val airspeedMps = sqrt(tasSq)
        if (airspeedMps < 5.5 || airspeedMps > 19.0) return null

        val windSpeedMps = hypot(windEast, windNorth)
        val windToDeg = Math.toDegrees(atan2(windEast, windNorth))
        val windFromDeg = (windToDeg + 180.0 + 360.0) % 360.0

        var sqErrorSum = 0.0
        for (i in 0 until n) {
            val r = hypot(vx[i] - windEast, vy[i] - windNorth)
            sqErrorSum += (r - airspeedMps).pow(2)
        }
        val rmsError = sqrt(sqErrorSum / n)
        val confidence = (1.0 - (rmsError / 3.0)).coerceIn(0.0, 1.0)

        return WindEstimate(
            speedKmh = windSpeedMps * 3.6,
            directionFromDeg = windFromDeg,
            airspeedKmh = airspeedMps * 3.6,
            confidence = confidence
        )
    }

    private fun angularSpan(anglesDeg: List<Double>): Double {
        val sorted = anglesDeg.map { (it + 360.0) % 360.0 }.sorted()
        var maxGap = 0.0
        for (i in 0 until sorted.size - 1) {
            maxGap = max(maxGap, sorted[i + 1] - sorted[i])
        }
        maxGap = max(maxGap, (360.0 - sorted.last()) + sorted.first())
        return 360.0 - maxGap
    }

    private fun solveLinear3x3(m: Array<DoubleArray>, b: DoubleArray): DoubleArray? {
        val det = m[0][0] * (m[1][1] * m[2][2] - m[1][2] * m[2][1]) -
                  m[0][1] * (m[1][0] * m[2][2] - m[1][2] * m[2][0]) +
                  m[0][2] * (m[1][0] * m[2][1] - m[1][1] * m[2][0])
        if (abs(det) < 1e-9) return null

        val x0 = (b[0] * (m[1][1] * m[2][2] - m[1][2] * m[2][1]) -
                  m[0][1] * (b[1] * m[2][2] - m[1][2] * b[2]) +
                  m[0][2] * (b[1] * m[2][1] - m[1][1] * b[2])) / det

        val x1 = (m[0][0] * (b[1] * m[2][2] - m[1][2] * b[2]) -
                  b[0] * (m[1][0] * m[2][2] - m[1][2] * m[2][0]) +
                  m[0][2] * (m[1][0] * b[2] - b[1] * m[2][0])) / det

        val x2 = (m[0][0] * (m[1][1] * b[2] - b[1] * m[2][1]) -
                  m[0][1] * (m[1][0] * b[2] - b[1] * m[2][0]) +
                  b[0] * (m[1][0] * m[2][1] - m[1][1] * m[2][0])) / det

        return doubleArrayOf(x0, x1, x2)
    }
}
