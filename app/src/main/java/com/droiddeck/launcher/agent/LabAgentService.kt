package com.droiddeck.launcher.agent

import android.app.KeyguardManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.BatteryManager
import android.os.IBinder
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import com.droiddeck.launcher.BuildConfig
import com.droiddeck.launcher.R
import java.util.concurrent.Executors

/** Setup > Diagnostics > Lab agent (default off). See [LabAgent] for what it does. */
object LabAgentControl {
    private const val PREFS = "lab_agent"
    private fun prefs(context: Context) = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun enabled(context: Context): Boolean = prefs(context).getBoolean("enabled", false)

    fun setEnabled(context: Context, on: Boolean) {
        prefs(context).edit().putBoolean("enabled", on).apply()
        if (on) start(context) else context.stopService(Intent(context, LabAgentService::class.java))
    }

    fun start(context: Context) {
        if (!enabled(context)) return
        runCatching {
            val intent = Intent(context, LabAgentService::class.java)
            if (android.os.Build.VERSION.SDK_INT >= 26) context.startForegroundService(intent) else context.startService(intent)
        }.onFailure { Log.w("LabAgent", "lab agent not started: ${it.message}") }
    }

    /** "HH:mm status" of the latest turn that did something (or the current wait reason). */
    fun last(context: Context): String? = prefs(context).getString("last", null)

    internal fun setLast(context: Context, line: String) {
        val time = java.text.SimpleDateFormat("HH:mm", java.util.Locale.US).format(java.util.Date())
        prefs(context).edit().putString("last", "$time $line").apply()
    }
}

class LabAgentService : Service(), SensorEventListener {
    @Volatile private var running = false
    private var worker: Thread? = null
    private val beats = Executors.newSingleThreadExecutor()

    @Volatile private var screenOn = true
    @Volatile private var screenOffSince: Long? = null
    @Volatile private var lastMotion = 0L
    @Volatile private var charging = false
    @Volatile private var battery = -1
    @Volatile private var tempC = 0.0
    @Volatile private var interrupt: String? = null
    private var lastSample: FloatArray? = null
    private var wake: PowerManager.WakeLock? = null

    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            val now = SystemClock.elapsedRealtime()
            when (intent.action) {
                Intent.ACTION_SCREEN_ON -> { screenOn = true; screenOffSince = null; interrupt = interrupt ?: "screen on" }
                Intent.ACTION_USER_PRESENT -> { screenOn = true; screenOffSince = null; interrupt = interrupt ?: "unlock" }
                Intent.ACTION_SCREEN_OFF -> { screenOn = false; screenOffSince = now }
                Intent.ACTION_POWER_DISCONNECTED -> { charging = false; interrupt = interrupt ?: "unplugged" }
                Intent.ACTION_POWER_CONNECTED -> charging = true
                Intent.ACTION_BATTERY_CHANGED -> readBattery(intent)
            }
            holdWake()
        }
    }

    private fun readBattery(intent: Intent) {
        val level = intent.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
        val scale = intent.getIntExtra(BatteryManager.EXTRA_SCALE, 100).coerceAtLeast(1)
        if (level >= 0) battery = level * 100 / scale
        tempC = intent.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, 0) / 10.0
        charging = intent.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) != 0
    }

    override fun onSensorChanged(event: SensorEvent) {
        val cur = event.values.copyOf()
        if (LabDown.moved(lastSample, cur)) {
            lastMotion = SystemClock.elapsedRealtime()
            interrupt = interrupt ?: "moved"
        }
        lastSample = cur
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit

    /** A partial wake lock while the screen is off on the charger, so motion and jobs are seen while the CPU would sleep. */
    private fun holdWake() {
        val want = running && !screenOn && charging
        val lock = wake ?: return
        if (want && !lock.isHeld) lock.acquire(12 * 60 * 60_000L)
        if (!want && lock.isHeld) lock.release()
    }

    private val probe = object : LabAgent.Probe {
        override fun notDown(): String? {
            val pm = getSystemService(PowerManager::class.java)
            val on = pm?.isInteractive ?: screenOn
            if (on) { screenOn = true; screenOffSince = null }
            val locked = !on || (getSystemService(KeyguardManager::class.java)?.isKeyguardLocked ?: false)
            return LabDown.notDownReason(LabDown.Signals(SystemClock.elapsedRealtime(), on, locked, charging, screenOffSince, lastMotion))
        }
        override fun battery() = battery
        override fun tempC() = tempC
        override fun thermalStatus(): Int =
            if (android.os.Build.VERSION.SDK_INT >= 29) getSystemService(PowerManager::class.java)?.currentThermalStatus ?: -1 else -1
        override fun nowMs() = SystemClock.elapsedRealtime()
        override fun interrupted() = interrupt
        override fun stopPressed() = RemoteWindDown.stopPressed
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val manager = getSystemService(NotificationManager::class.java)
        manager?.createNotificationChannel(NotificationChannel(CHANNEL, getString(R.string.lab_agent), NotificationManager.IMPORTANCE_MIN))
        startForeground(NOTIFICATION, note(null))
        if (!LabAgentControl.enabled(this)) { stopSelf(); return START_NOT_STICKY }
        if (!running) {
            running = true
            wake = getSystemService(PowerManager::class.java)?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "lanner:lab-agent")
                ?.apply { setReferenceCounted(false) }
            val pm = getSystemService(PowerManager::class.java)
            screenOn = pm?.isInteractive ?: true
            // Started with the screen off: count the idle time from now, the safe side.
            screenOffSince = if (screenOn) null else SystemClock.elapsedRealtime()
            lastMotion = SystemClock.elapsedRealtime()
            val filter = IntentFilter().apply {
                addAction(Intent.ACTION_SCREEN_ON); addAction(Intent.ACTION_SCREEN_OFF); addAction(Intent.ACTION_USER_PRESENT)
                addAction(Intent.ACTION_POWER_CONNECTED); addAction(Intent.ACTION_POWER_DISCONNECTED); addAction(Intent.ACTION_BATTERY_CHANGED)
            }
            registerReceiver(receiver, filter)?.let { readBattery(it) }
            getSystemService(SensorManager::class.java)?.let { sm ->
                sm.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)?.let { sm.registerListener(this, it, SensorManager.SENSOR_DELAY_NORMAL) }
            }
            holdWake()
        }
        if (worker?.isAlive != true) worker = Thread({ loop() }, "lab-agent").apply { start() }
        return START_STICKY
    }

    private fun note(text: String?): Notification {
        val open = PendingIntent.getActivity(this, 0,
            Intent(this, com.droiddeck.launcher.FrontEndActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            PendingIntent.FLAG_IMMUTABLE)
        return Notification.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_stat_session)
            .setContentTitle(getString(R.string.lab_agent_notification))
            .apply { if (text != null) setContentText(text) }
            .setContentIntent(open).setOngoing(true).build()
    }

    private fun loop() {
        val manager = getSystemService(NotificationManager::class.java)
        var shown: String? = null
        val build = BuildConfig.SOURCE_COMMIT.take(7)
        while (running) {
            val token: String? = RemotePairing.bearer(applicationContext)
            val (line, handled) = if (token == null) {
                getString(R.string.lab_agent_unpaired) to false
            } else {
                interrupt = null
                runCatching {
                    LabAgent.turn(LabAgent.Http(token), probe, BuildConfig.VERSION_CODE, build,
                        { ms -> Thread.sleep(ms) }, background = { task -> beats.execute { runCatching(task) } })
                }.getOrElse { (if (it is InterruptedException) "stopped" else "error: ${it.javaClass.simpleName}") to false }
            }
            if (!running) break
            if (line != shown) {
                shown = line
                LabAgentControl.setLast(applicationContext, line)
                runCatching { manager?.notify(NOTIFICATION, note(line)) }
            }
            // After a long poll that came back empty, ask again at once; otherwise check the phone every 15 s.
            val pause = if (handled || line == "down, no job") 1_000L else 15_000L
            try { Thread.sleep(pause) } catch (_: InterruptedException) { break }
        }
    }

    override fun onDestroy() {
        running = false
        worker?.interrupt()
        runCatching { unregisterReceiver(receiver) }
        runCatching { getSystemService(SensorManager::class.java)?.unregisterListener(this) }
        runCatching { if (wake?.isHeld == true) wake?.release() }
        beats.shutdown()
        super.onDestroy()
    }

    companion object {
        private const val CHANNEL = "lab-agent"
        private const val NOTIFICATION = 0x1ab0
    }
}
