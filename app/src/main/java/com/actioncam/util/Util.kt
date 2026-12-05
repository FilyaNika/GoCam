package com.actioncam.util

import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Bitmap
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.BatteryManager
import android.os.Environment
import android.os.PowerManager
import android.os.StatFs
import kotlin.math.abs
import kotlin.math.atan2

data class DeviceInfo(
    val battery: Int = 100,
    val charging: Boolean = false,
    val tempC: Float = 25f,
    val freeBytes: Long = Long.MAX_VALUE,
    val thermal: Int = 0
) {
    val hot get() = thermal >= PowerManager.THERMAL_STATUS_SEVERE || tempC >= 46.5f
    val lowSpace get() = freeBytes < 300L * 1024 * 1024
    val freeGb get() = freeBytes / 1_073_741_824.0
}

object DeviceStatus {
    @Suppress("DEPRECATION")
    fun read(c: Context): DeviceInfo {
        val i = c.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        val level = i?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
        val scale = i?.getIntExtra(BatteryManager.EXTRA_SCALE, 100) ?: 100
        val temp = (i?.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, 250) ?: 250) / 10f
        val status = i?.getIntExtra(BatteryManager.EXTRA_STATUS, -1) ?: -1
        val free = runCatching { StatFs(Environment.getExternalStorageDirectory().path).availableBytes }
            .getOrDefault(Long.MAX_VALUE)
        val thermal = runCatching {
            (c.getSystemService(Context.POWER_SERVICE) as PowerManager).currentThermalStatus
        }.getOrDefault(0)
        return DeviceInfo(
            battery = if (level >= 0) level * 100 / scale else 100,
            charging = status == BatteryManager.BATTERY_STATUS_CHARGING || status == BatteryManager.BATTERY_STATUS_FULL,
            tempC = temp, freeBytes = free, thermal = thermal
        )
    }
}

/** Electronic horizon: roll angle in degrees (0 = level) for landscape orientation. */
class LevelSensor(ctx: Context, private val onRoll: (Float) -> Unit) : SensorEventListener {
    private val sm = ctx.getSystemService(Context.SENSOR_SERVICE) as SensorManager
    private var smooth = 0f

    fun start() {
        sm.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)?.let {
            sm.registerListener(this, it, SensorManager.SENSOR_DELAY_UI)
        }
    }

    fun stop() = sm.unregisterListener(this)

    override fun onSensorChanged(e: SensorEvent) {
        val ax = e.values[0]
        val ay = e.values[1]
        val deg = Math.toDegrees(
            (if (ax >= 0) atan2(ay, ax) else atan2(-ay, -ax)).toDouble()
        ).toFloat()
        smooth += (deg - smooth) * 0.15f
        onRoll(smooth)
    }

    override fun onAccuracyChanged(s: Sensor?, a: Int) {}
}

/** Computes histogram, zebra and focus-peaking masks from a small preview bitmap. */
object Analyzer {
    const val W = 192
    const val H = 108

    class Result(val hist: IntArray, val zebra: Bitmap?, val peaking: Bitmap?)

    fun analyze(src: Bitmap, zebra: Boolean, peaking: Boolean): Result {
        val px = IntArray(W * H)
        src.getPixels(px, 0, W, 0, 0, W, H)
        val luma = IntArray(W * H)
        val hist = IntArray(64)
        for (i in px.indices) {
            val p = px[i]
            val l = (77 * ((p shr 16) and 255) + 150 * ((p shr 8) and 255) + 29 * (p and 255)) shr 8
            luma[i] = l
            hist[l shr 2]++
        }
        var zb: Bitmap? = null
        if (zebra) {
            val out = IntArray(W * H)
            for (y in 0 until H) for (x in 0 until W) {
                if (luma[y * W + x] >= 238 && ((x + y) / 3) % 2 == 0) out[y * W + x] = 0xCCFF3B30.toInt()
            }
            zb = Bitmap.createBitmap(out, W, H, Bitmap.Config.ARGB_8888)
        }
        var pk: Bitmap? = null
        if (peaking) {
            val out = IntArray(W * H)
            for (y in 1 until H - 1) for (x in 1 until W - 1) {
                val gx = luma[y * W + x + 1] - luma[y * W + x - 1]
                val gy = luma[(y + 1) * W + x] - luma[(y - 1) * W + x]
                if (abs(gx) + abs(gy) > 70) out[y * W + x] = 0xFF30FF70.toInt()
            }
            pk = Bitmap.createBitmap(out, W, H, Bitmap.Config.ARGB_8888)
        }
        return Result(hist, zb, pk)
    }
}
