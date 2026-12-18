package com.example.blackboxai

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.media.Ringtone
import android.media.RingtoneManager
import android.os.Build
import android.os.Bundle
import android.os.CountDownTimer
import android.os.Handler
import android.os.Looper
import android.os.VibrationEffect
import android.os.Vibrator
import android.telephony.SmsManager
import android.view.WindowManager
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.sqrt

class MainActivity : AppCompatActivity(), SensorEventListener {

    private enum class State { IDLE, WATCH, VERIFY, ALERT }

    private lateinit var sensorManager: SensorManager
    private lateinit var etNumber: EditText
    private lateinit var tvG: TextView
    private lateinit var tvState: TextView
    private lateinit var tvGps: TextView
    private lateinit var tvLog: TextView
    private lateinit var btnStart: Button

    private var state = State.IDLE

    // true  = SMS is sent immediately when the AI detects a crash (no confirmation)
    // false = 15-second countdown with an "I'm OK" cancel button first
    private val autoSend = true

    // Impact trigger in g. Demo mode uses 2.5 for easy testing, driving uses 4.0.
    // Phone sensors saturate near 8 g, so 8 g means a severe impact.
    private fun threshold() = if (cbDemo.isChecked) 2.5f else 4.0f

    private var trigTime = 0L
    private var peak = 0f
    private val postMotion = ArrayList<Float>()
    private var fStill = 0f
    private var fScore = 0
    private var maxJerk = 0f
    private var prevG = 1f
    private var speedBefore = 0f
    private var simulated = false
    private var fSpeed = 0f
    private lateinit var cbDemo: CheckBox

    private var dialog: AlertDialog? = null
    private var timer: CountDownTimer? = null
    private var ringtone: Ringtone? = null
    private var lastLoc: Location? = null
    private var locationStarted = false

    private val prefs by lazy { getSharedPreferences("blackbox", Context.MODE_PRIVATE) }

    private val locListener = object : LocationListener {
        override fun onLocationChanged(l: Location) {
            lastLoc = l
            tvGps.text = String.format(
                Locale.US, "Location: %.5f, %.5f | %d km/h",
                l.latitude, l.longitude, (l.speed * 3.6f).toInt()
            )
        }
        override fun onProviderEnabled(provider: String) {}
        override fun onProviderDisabled(provider: String) {}
        @Deprecated("Deprecated in Java")
        override fun onStatusChanged(provider: String?, status: Int, extras: Bundle?) {}
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        sensorManager = getSystemService(Context.SENSOR_SERVICE) as SensorManager
        etNumber = findViewById(R.id.etNumber)
        tvG = findViewById(R.id.tvG)
        tvState = findViewById(R.id.tvState)
        tvGps = findViewById(R.id.tvGps)
        tvLog = findViewById(R.id.tvLog)
        btnStart = findViewById(R.id.btnStart)
        cbDemo = findViewById(R.id.cbDemo)
        val btnSim: Button = findViewById(R.id.btnSim)
        val btnClear: Button = findViewById(R.id.btnClear)

        etNumber.setText(prefs.getString("number", ""))
        showLog()

        btnStart.setOnClickListener {
            if (state == State.IDLE) startMonitoring() else stopMonitoring()
        }
        btnSim.setOnClickListener { simulateCrash() }
        btnClear.setOnClickListener {
            prefs.edit().remove("log").apply()
            showLog()
        }
    }

    // ---------- Start / stop ----------

    private fun startMonitoring() {
        ActivityCompat.requestPermissions(
            this,
            arrayOf(
                Manifest.permission.SEND_SMS,
                Manifest.permission.ACCESS_FINE_LOCATION,
                Manifest.permission.ACCESS_COARSE_LOCATION
            ),
            1
        )
        prefs.edit().putString("number", etNumber.text.toString().trim()).apply()

        val accel = sensorManager.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)
        if (accel == null) {
            tvState.text = "No accelerometer on this device. Use Simulate crash."
            return
        }
        sensorManager.registerListener(this, accel, SensorManager.SENSOR_DELAY_GAME)
        state = State.WATCH
        tvState.text = "Monitoring. Drive safe."
        btnStart.text = "Stop monitoring"
        startLocation()
    }

    private fun stopMonitoring() {
        sensorManager.unregisterListener(this)
        state = State.IDLE
        tvState.text = "Not monitoring"
        btnStart.text = "Start monitoring"
    }

    override fun onRequestPermissionsResult(
        requestCode: Int, permissions: Array<out String>, grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        startLocation()
    }

    @SuppressLint("MissingPermission")
    private fun startLocation() {
        if (locationStarted) return
        if (!hasPermission(Manifest.permission.ACCESS_FINE_LOCATION)) return
        val lm = getSystemService(Context.LOCATION_SERVICE) as LocationManager
        try {
            lm.requestLocationUpdates(LocationManager.GPS_PROVIDER, 2000L, 0f, locListener)
            locationStarted = true
            lastLoc = lastKnownLocation()
        } catch (e: Exception) {
            tvGps.text = "Location error: ${e.message}"
        }
    }

    private fun hasPermission(p: String) =
        ContextCompat.checkSelfPermission(this, p) == PackageManager.PERMISSION_GRANTED

    @SuppressLint("MissingPermission")
    private fun lastKnownLocation(): Location? {
        if (!hasPermission(Manifest.permission.ACCESS_FINE_LOCATION)) return null
        val lm = getSystemService(Context.LOCATION_SERVICE) as LocationManager
        var best: Location? = null
        for (p in lm.getProviders(true)) {
            val l = lm.getLastKnownLocation(p) ?: continue
            if (best == null || l.accuracy < best.accuracy) best = l
        }
        return best
    }

    // ---------- Sensor ----------

    override fun onSensorChanged(event: SensorEvent) {
        val x = event.values[0]
        val y = event.values[1]
        val z = event.values[2]
        feed(sqrt(x * x + y * y + z * z) / 9.81f)
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {}

    // ---------- Detection ----------

    private fun feed(g: Float) {
        tvG.text = String.format(Locale.US, "%.2f g", g)
        val now = System.currentTimeMillis()
        val jump = abs(g - prevG)
        prevG = g
        when (state) {
            State.WATCH -> if (g >= threshold()) {
                state = State.VERIFY
                trigTime = now
                peak = g
                maxJerk = jump
                speedBefore = currentSpeedKmh()
                postMotion.clear()
                tvState.text = "Impact detected. Checking for stillness..."
            }
            State.VERIFY -> {
                peak = max(peak, g)
                maxJerk = max(maxJerk, jump)
                if (now - trigTime > 1000) postMotion.add(abs(g - 1f))
                if (now - trigTime > 4000) analyse()
            }
            else -> {}
        }
    }

    private fun currentSpeedKmh(): Float {
        val l = lastLoc ?: return 0f
        return if (l.hasSpeed()) l.speed * 3.6f else 0f
    }

    private fun analyse() {
        state = State.ALERT // lock: one incident = one analysis = one record
        fStill = if (postMotion.isEmpty()) 0f else postMotion.sum() / postMotion.size

        // Demo mode pretends the car was doing 50 km/h and stopped (useful for bed-drop tests)
        val before = if (simulated || cbDemo.isChecked) 50f else speedBefore
        val after = if (simulated || cbDemo.isChecked) 0f else currentSpeedKmh()
        simulated = false
        fSpeed = before

        // AI: neural network predicts crash probability from 5 features
        val features = floatArrayOf(minOf(peak, 8f), minOf(maxJerk, 8f), fStill, before, before - after)
        val prob = CrashModel.predict(features)
        fScore = (prob * 100).toInt()

        if (prob >= 0.5f) {
            if (autoSend) sendAlert() else showAlarm()
        } else {
            record("AI: not a crash (false alarm ignored)", "")
            backToWatch()
        }
    }

    private fun backToWatch() {
        state = if (btnStart.text == "Stop monitoring") State.WATCH else State.IDLE
        tvState.text = if (state == State.WATCH) "Monitoring. Drive safe." else "Not monitoring"
    }

    private fun simulateCrash() {
        if (state == State.ALERT) return
        startLocation()
        state = State.VERIFY
        simulated = true
        maxJerk = 3.8f
        trigTime = System.currentTimeMillis()
        peak = 4.8f
        postMotion.clear()
        tvState.text = "Simulated impact. Checking for stillness..."
        val h = Handler(Looper.getMainLooper())
        for (i in 1..60) h.postDelayed({ feed(1.02f) }, i * 80L)
    }

    // ---------- Alarm, countdown, SMS ----------

    private fun showAlarm() {
        tvState.text = "Crash detected!"
        startAlarmSound()
        dialog = AlertDialog.Builder(this)
            .setTitle("Crash detected!")
            .setMessage("Sending alert in 15 seconds")
            .setCancelable(false)
            .setPositiveButton("I'm OK, cancel") { _, _ -> cancelAlert() }
            .create()
        dialog?.show()
        timer = object : CountDownTimer(15000, 1000) {
            override fun onTick(ms: Long) {
                dialog?.setMessage("Sending alert in ${ms / 1000 + 1} seconds")
            }
            override fun onFinish() {
                dialog?.dismiss()
                sendAlert()
            }
        }.start()
    }

    private fun cancelAlert() {
        timer?.cancel()
        stopAlarmSound()
        record("Cancelled by user (I am OK)", "")
        backToWatch()
    }

    private fun sendAlert() {
        stopAlarmSound()
        val loc = lastLoc ?: lastKnownLocation()
        val link = if (loc != null) "https://maps.google.com/?q=${loc.latitude},${loc.longitude}" else ""
        val time = SimpleDateFormat("dd MMM yyyy, HH:mm:ss", Locale.getDefault()).format(Date())
        val severity = when {
            peak >= 7.5f -> "SEVERE"
            peak >= 5f -> "MAJOR"
            else -> "MODERATE"
        }
        val msg = "EMERGENCY: Possible road accident detected at $time. " +
                "Impact ${String.format(Locale.US, "%.1f", peak)} g ($severity), " +
                "AI confidence $fScore%, speed before impact ${fSpeed.toInt()} km/h. " +
                (if (link.isNotEmpty()) "Location: $link. " else "Location unavailable. ") +
                "Please call me or send help."
        val number = etNumber.text.toString().trim()

        val result = when {
            number.isEmpty() -> "Alert NOT sent (no contact number set)"
            !hasPermission(Manifest.permission.SEND_SMS) -> "Alert NOT sent (SMS permission denied)"
            else -> try {
                val sms = smsManager()
                sms.sendMultipartTextMessage(number, null, sms.divideMessage(msg), null, null)
                "ALERT SMS SENT to $number"
            } catch (e: Exception) {
                "SMS failed: ${e.message}"
            }
        }
        record(result, link)
        android.widget.Toast.makeText(this, result, android.widget.Toast.LENGTH_LONG).show()
        backToWatch()
    }

    @Suppress("DEPRECATION")
    private fun smsManager(): SmsManager =
        if (Build.VERSION.SDK_INT >= 31) getSystemService(SmsManager::class.java)
        else SmsManager.getDefault()

    private fun startAlarmSound() {
        ringtone = RingtoneManager.getRingtone(
            this, RingtoneManager.getDefaultUri(RingtoneManager.TYPE_ALARM)
        )
        if (Build.VERSION.SDK_INT >= 28) ringtone?.isLooping = true
        ringtone?.play()
        vibrate()
    }

    private fun stopAlarmSound() {
        ringtone?.stop()
    }

    @Suppress("DEPRECATION")
    private fun vibrate() {
        val v = getSystemService(Context.VIBRATOR_SERVICE) as Vibrator
        val pattern = longArrayOf(0, 500, 300, 500, 300, 500)
        if (Build.VERSION.SDK_INT >= 26) v.vibrate(VibrationEffect.createWaveform(pattern, -1))
        else v.vibrate(pattern, -1)
    }

    // ---------- Incident log (black box record) ----------

    private fun record(result: String, link: String) {
        val time = SimpleDateFormat("dd MMM yyyy, HH:mm:ss", Locale.getDefault()).format(Date())
        val entry = String.format(
            Locale.US, "%s\n%s\nPeak %.1f g | Stillness %.2f g | AI crash probability %d%%%s",
            time, result, peak, fStill, fScore,
            if (link.isNotEmpty()) "\n$link" else ""
        )
        val old = prefs.getString("log", "") ?: ""
        prefs.edit().putString("log", if (old.isEmpty()) entry else "$entry\n\n$old").apply()
        showLog()
    }

    private fun showLog() {
        val log = prefs.getString("log", "") ?: ""
        tvLog.text = if (log.isEmpty()) "No incidents yet" else log
    }

    override fun onDestroy() {
        super.onDestroy()
        sensorManager.unregisterListener(this)
        timer?.cancel()
        stopAlarmSound()
        try {
            (getSystemService(Context.LOCATION_SERVICE) as LocationManager).removeUpdates(locListener)
        } catch (e: Exception) { }
    }
}
