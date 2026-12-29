package jp.nuits.echomuse.service

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.SystemClock
import android.util.Log
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** Persisted diagnostics so the next offline episode can be read back after reboot. */
object DiagLog {
    private const val MAX_BYTES = 128 * 1024
    @Volatile private var file: File? = null

    fun init(context: Context) {
        if (file == null) file = File(context.applicationContext.filesDir, "diagnostics.log")
    }

    @Synchronized
    fun log(event: String) {
        Log.i("EchoMuse", event)
        val f = file ?: return
        try {
            if (f.length() > MAX_BYTES) {
                val tail = f.readText().takeLast(MAX_BYTES / 2)
                f.writeText(tail)
            }
            val ts = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date())
            f.appendText("$ts $event\n")
        } catch (_: Exception) {
        }
    }
}

/**
 * Periodic wake-up that restarts the foreground service if the process was
 * killed (LMK, crash, vendor power management). Uses inexact allow-while-idle
 * alarms: no exact-alarm permission, no user-visible alarm icon, and the
 * 15-minute cadence is negligible on a mains-powered device.
 */
object KeepAlive {
    private const val REQUEST_CODE = 2001
    const val ACTION_TICK = "jp.nuits.echomuse.ACTION_KEEPALIVE_TICK"
    private const val INTERVAL_MS = 15 * 60_000L

    fun schedule(context: Context) {
        val am = context.getSystemService(Context.ALARM_SERVICE) as? AlarmManager ?: return
        val pi = PendingIntent.getBroadcast(
            context, REQUEST_CODE,
            Intent(context, KeepAliveReceiver::class.java).setAction(ACTION_TICK),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        try {
            am.setAndAllowWhileIdle(
                AlarmManager.ELAPSED_REALTIME_WAKEUP,
                SystemClock.elapsedRealtime() + INTERVAL_MS,
                pi,
            )
        } catch (e: Exception) {
            DiagLog.log("keepalive schedule failed: ${e.message}")
        }
    }
}

class KeepAliveReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        DiagLog.init(context)
        DiagLog.log("keepalive tick")
        try {
            EchoMuseService.start(context)
        } catch (e: Exception) {
            DiagLog.log("keepalive service start failed: ${e.message}")
        }
        KeepAlive.schedule(context)
    }
}
