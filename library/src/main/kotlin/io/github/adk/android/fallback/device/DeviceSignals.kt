package io.github.adk.android.fallback.device

import android.app.ActivityManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.BatteryManager
import android.os.Build
import android.os.PowerManager
import android.util.Log
import io.github.adk.android.fallback.observability.FallbackLogger

data class DeviceSignalsSnapshot(
    val networkAvailable: Boolean,
    val lowMemory: Boolean,
    val batteryLow: Boolean,
    val thermalThrottled: Boolean,
)

interface DeviceSignalProvider {
    fun snapshot(): DeviceSignalsSnapshot
}

/** 纯 JVM / 单测默认值：一切正常 */
object HealthyDeviceSignals : DeviceSignalProvider {
    override fun snapshot() = DeviceSignalsSnapshot(
        networkAvailable = true,
        lowMemory = false,
        batteryLow = false,
        thermalThrottled = false,
    )
}

/** 低内存 / 低电量时给大模型加分（降权），离线下把云端排到最后 */
class AndroidDeviceSignalProvider(private val context: Context) : DeviceSignalProvider {

    /** 需要 ACCESS_NETWORK_STATE 权限；缺失时按「无网络」处理 */
    override fun snapshot(): DeviceSignalsSnapshot {
        val am = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
        val mem = ActivityManager.MemoryInfo().also { am?.getMemoryInfo(it) }
        val lowMemory = mem.lowMemory || mem.availMem < LOW_MEMORY_BYTES

        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
        val networkAvailable = try {
            val caps = cm?.activeNetwork?.let { cm.getNetworkCapabilities(it) }
            caps?.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) == true
        } catch (e: SecurityException) {
            false
        }

        val battery = context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        val level = battery?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
        val scale = battery?.getIntExtra(BatteryManager.EXTRA_SCALE, 100) ?: 100
        val batteryLow = level >= 0 && scale > 0 && level * 100f / scale < 15f

        val thermalThrottled = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val pm = context.getSystemService(Context.POWER_SERVICE) as? PowerManager
            (pm?.currentThermalStatus ?: PowerManager.THERMAL_STATUS_NONE) >= PowerManager.THERMAL_STATUS_MODERATE
        } else {
            false
        }

        return DeviceSignalsSnapshot(networkAvailable, lowMemory, batteryLow, thermalThrottled)
    }

    private companion object {
        const val LOW_MEMORY_BYTES = 512L * 1024 * 1024
    }
}

/** 把事件日志接到 Logcat */
class AndroidLogFallbackLogger : FallbackLogger {
    override fun log(priority: Int, tag: String, message: String) {
        Log.println(priority, tag, message)
    }
}
