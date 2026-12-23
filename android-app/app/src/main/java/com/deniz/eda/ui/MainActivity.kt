package com.deniz.eda.ui

import android.Manifest
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import com.deniz.eda.R
import com.deniz.eda.core.CommandProcessor
import com.deniz.eda.core.Settings
import com.deniz.eda.health.HealthConnectManager
import androidx.health.connect.client.PermissionController
import com.deniz.eda.ui.dashboard.DashboardActivity
import com.deniz.eda.service.EdaForegroundService
import com.deniz.eda.service.HealthMonitorService
import kotlinx.coroutines.launch

class MainActivity : AppCompatActivity() {

    private lateinit var durumText: TextView
    private lateinit var durumDeger: TextView
    private lateinit var durumIndicator: android.view.View

    private val izinIstegi = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { sonuclar ->
        val mikrofonVar = sonuclar[Manifest.permission.RECORD_AUDIO] == true
        if (mikrofonVar) {
            servisiBaslat()
        } else {
            durumText.text = "⚠️ Mikrofon izni olmadan Eda çalışamaz."
        }
    }

    // ═══ Health Connect ═══
    private lateinit var healthManager: HealthConnectManager

    private val healthPermissionLauncher = registerForActivityResult(
        PermissionController.createRequestPermissionResultContract()
    ) { granted ->
        lifecycleScope.launch {
            val currentPermissions = healthManager.getGrantedPermissions()
            val allRequiredGranted = currentPermissions.containsAll(healthManager.requiredPermissions)
            if (allRequiredGranted) {
                refreshHealthCache()
                startHealthMonitor()
                android.util.Log.i("EDA-Health", "Health Connect permissions granted; monitoring started")
            } else {
                android.util.Log.w("EDA-Health", "Health Connect permissions incomplete: $granted")
            }
        }
    }



    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        Settings.init(this)
        com.deniz.eda.receiver.AnnouncementScheduler.refresh(this)
        // Health Connect: use existing grants first; request only when needed.
        healthManager = HealthConnectManager(this)
        CommandProcessor.initHealth(this)
        lifecycleScope.launch {
            if (!healthManager.isAvailable()) {
                android.util.Log.w("EDA-Health", "Health Connect is not available on this device")
                return@launch
            }
            val granted = healthManager.getGrantedPermissions()
            if (granted.containsAll(healthManager.requiredPermissions)) {
                refreshHealthCache()
                startHealthMonitor()
            } else {
                try {
                    healthPermissionLauncher.launch(healthManager.requiredPermissions)
                } catch (e: Exception) {
                    android.util.Log.e("EDA-Health", "Could not request Health Connect permissions: ${e.message}", e)
                }
            }
        }


        // ═══ همه مجوزهای ضروری — توی onCreate درخواست بشن ═══
        val gerekliIzinler = mutableListOf<String>()

        if (androidx.core.content.ContextCompat.checkSelfPermission(
                this, Manifest.permission.RECORD_AUDIO
            ) != android.content.pm.PackageManager.PERMISSION_GRANTED
        ) {
            gerekliIzinler.add(Manifest.permission.RECORD_AUDIO)
        }
        if (androidx.core.content.ContextCompat.checkSelfPermission(
                this, Manifest.permission.ACCESS_FINE_LOCATION
            ) != android.content.pm.PackageManager.PERMISSION_GRANTED
        ) {
            gerekliIzinler.add(Manifest.permission.ACCESS_FINE_LOCATION)
        }
        if (androidx.core.content.ContextCompat.checkSelfPermission(
                this, Manifest.permission.ACCESS_COARSE_LOCATION
            ) != android.content.pm.PackageManager.PERMISSION_GRANTED
        ) {
            gerekliIzinler.add(Manifest.permission.ACCESS_COARSE_LOCATION)
        }
        if (androidx.core.content.ContextCompat.checkSelfPermission(
                this, Manifest.permission.SEND_SMS
            ) != android.content.pm.PackageManager.PERMISSION_GRANTED
        ) {
            gerekliIzinler.add(Manifest.permission.SEND_SMS)
        }
        if (androidx.core.content.ContextCompat.checkSelfPermission(
                this, Manifest.permission.RECEIVE_SMS
            ) != android.content.pm.PackageManager.PERMISSION_GRANTED
        ) {
            gerekliIzinler.add(Manifest.permission.RECEIVE_SMS)
        }
        if (androidx.core.content.ContextCompat.checkSelfPermission(
                this, Manifest.permission.READ_SMS
            ) != android.content.pm.PackageManager.PERMISSION_GRANTED
        ) {
            gerekliIzinler.add(Manifest.permission.READ_SMS)
        }
        if (androidx.core.content.ContextCompat.checkSelfPermission(
                this, Manifest.permission.READ_CONTACTS
            ) != android.content.pm.PackageManager.PERMISSION_GRANTED
        ) {
            gerekliIzinler.add(Manifest.permission.READ_CONTACTS)
        }
        if (androidx.core.content.ContextCompat.checkSelfPermission(
                this, Manifest.permission.CALL_PHONE
            ) != android.content.pm.PackageManager.PERMISSION_GRANTED
        ) {
            gerekliIzinler.add(Manifest.permission.CALL_PHONE)
        }
        if (androidx.core.content.ContextCompat.checkSelfPermission(
                this, Manifest.permission.READ_PHONE_STATE
            ) != android.content.pm.PackageManager.PERMISSION_GRANTED
        ) {
            gerekliIzinler.add(Manifest.permission.READ_PHONE_STATE)
        }
        if (androidx.core.content.ContextCompat.checkSelfPermission(
                this, Manifest.permission.READ_CALL_LOG
            ) != android.content.pm.PackageManager.PERMISSION_GRANTED
        ) {
            gerekliIzinler.add(Manifest.permission.READ_CALL_LOG)
        }
        if (androidx.core.content.ContextCompat.checkSelfPermission(
                this, Manifest.permission.CAMERA
            ) != android.content.pm.PackageManager.PERMISSION_GRANTED
        ) {
            gerekliIzinler.add(Manifest.permission.CAMERA)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            if (androidx.core.content.ContextCompat.checkSelfPermission(
                    this, Manifest.permission.POST_NOTIFICATIONS
                ) != android.content.pm.PackageManager.PERMISSION_GRANTED
            ) {
                gerekliIzinler.add(Manifest.permission.POST_NOTIFICATIONS)
            }
        }

        if (gerekliIzinler.isNotEmpty()) {
            android.util.Log.i("MainActivity", "İlk açılış izin isteği: ${gerekliIzinler.joinToString()}")
            androidx.core.app.ActivityCompat.requestPermissions(
                this, gerekliIzinler.toTypedArray(), 2001
            )
        }

        durumText = findViewById(R.id.durumText)
        durumDeger = findViewById(R.id.durumDeger)
        durumIndicator = findViewById(R.id.durumIndicator)

        // ═══ چک کن از دکمه Asistan باز شده؟ ═══
        val isAssist = intent?.action == Intent.ACTION_ASSIST ||
                       intent?.action == "android.intent.action.VOICE_COMMAND"
        if (isAssist) {
            android.util.Log.d("MainActivity", "🎤 از دکمه Asistan باز شد")
            Toast.makeText(this, "🎤 Eda aktif oluyor...", Toast.LENGTH_SHORT).show()
            android.os.Handler(android.os.Looper.getMainLooper()).postDelayed({
                servisiBaslat()
            }, 500)
        }

        // ═══ کلیک‌ها ═══
        findViewById<android.view.View>(R.id.ayarlarButon).setOnClickListener {
            startActivity(Intent(this, SettingsActivity::class.java))
        }

        findViewById<android.widget.Button>(R.id.baslatButon).setOnClickListener {
            // اگه permission داده شده، مستقیم start کن
            val mikrofonVar = androidx.core.content.ContextCompat.checkSelfPermission(
                this, Manifest.permission.RECORD_AUDIO
            ) == android.content.pm.PackageManager.PERMISSION_GRANTED

            if (mikrofonVar) {
                servisiBaslat()
            } else {
                izinleriKontrolEt()
            }
        }

        findViewById<android.widget.Button>(R.id.durdurButon).setOnClickListener {
            servisiDurdur()
        }

        findViewById<android.widget.Button>(R.id.panelButon).setOnClickListener {
            startActivity(Intent(this, DashboardActivity::class.java))
        }
    }

    override fun onResume() {
        super.onResume()
        durumGuncelle()
    }

    private fun durumGuncelle() {
        when (Settings.sonMod) {
            "AKTIF" -> {
                durumText.text = "✅ Eda çalışıyor - 'Eda' de ve dinlemeye başlasın"
                durumDeger.text = "Aktif"
                durumDeger.setTextColor(0xFF10B981.toInt())
                durumIndicator.setBackgroundColor(0xFF10B981.toInt())
            }
            "UYKU" -> {
                durumText.text = "💤 Eda uyku modunda"
                durumDeger.text = "Uyku"
                durumDeger.setTextColor(0xFF60A5FA.toInt())
                durumIndicator.setBackgroundColor(0xFF60A5FA.toInt())
            }
            else -> {
                durumText.text = "💤 Servis çalışmıyor"
                durumDeger.text = "Kapalı"
                durumDeger.setTextColor(0xFFEF4444.toInt())
                durumIndicator.setBackgroundColor(0xFFEF4444.toInt())
            }
        }
    }

    private fun izinleriKontrolEt() {
        val gerekliIzinler = mutableListOf(
            Manifest.permission.RECORD_AUDIO,
            Manifest.permission.ACCESS_FINE_LOCATION,
            Manifest.permission.ACCESS_COARSE_LOCATION,
            Manifest.permission.SEND_SMS,
            Manifest.permission.RECEIVE_SMS,
            Manifest.permission.READ_SMS,
            Manifest.permission.READ_PHONE_STATE,
            Manifest.permission.READ_CONTACTS,
            Manifest.permission.CALL_PHONE,
            Manifest.permission.CAMERA
        )
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            gerekliIzinler.add(Manifest.permission.POST_NOTIFICATIONS)
        }
        izinIstegi.launch(gerekliIzinler.toTypedArray())
    }

    private suspend fun refreshHealthCache() {
        try {
            val hr = healthManager.getLatestHeartRate(1440)
            val sleep = healthManager.getLastNightSleepHours()
            val steps = healthManager.getTodaySteps()
            CommandProcessor.updateCache(hr, sleep, steps)
            android.util.Log.i("EDA-Health", "Health cache refreshed: HR=$hr, Sleep=$sleep, Steps=$steps")
        } catch (e: Exception) {
            android.util.Log.e("EDA-Health", "Health cache refresh failed: ${e.message}", e)
        }
    }

    private fun startHealthMonitor() {
        try {
            val intent = Intent(this, HealthMonitorService::class.java)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                startForegroundService(intent)
            } else {
                startService(intent)
            }
        } catch (e: Exception) {
            android.util.Log.e("EDA-Health", "Could not start health monitor: ${e.message}", e)
        }
    }

    private fun servisiBaslat() {
        // اول سرویس قبلی رو متوقف کن
        try {
            stopService(Intent(this, EdaForegroundService::class.java))
        } catch (e: Exception) {}

        // بعد سرویس جدید
        val intent = Intent(this, EdaForegroundService::class.java).apply {
            action = "ACTION_BASLAT"
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            startForegroundService(intent)
        } else {
            startService(intent)
        }

        Settings.sonMod = "AKTIF"
        Toast.makeText(this, "✅ Eda başlatıldı", Toast.LENGTH_SHORT).show()

        android.os.Handler(android.os.Looper.getMainLooper()).postDelayed({
            durumGuncelle()
        }, 500)
    }

    private fun servisiDurdur() {
        stopService(Intent(this, EdaForegroundService::class.java))
        Settings.sonMod = "KAPALI"
        Toast.makeText(this, "⏹ Eda durduruldu", Toast.LENGTH_SHORT).show()

        android.os.Handler(android.os.Looper.getMainLooper()).postDelayed({
            durumGuncelle()
        }, 500)
    }
}
