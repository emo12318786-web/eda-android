package com.deniz.eda.service

import android.app.Service
import android.content.Intent
import android.os.Bundle
import android.os.IBinder
import android.os.PowerManager
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.ParcelFileDescriptor
import android.telephony.TelephonyManager
import android.telephony.PhoneStateListener
import android.content.pm.PackageManager
import android.net.Uri
import android.content.Context
import androidx.core.content.ContextCompat
import com.deniz.eda.utils.PhoneSystemCommands
import androidx.core.app.ServiceCompat
import android.content.pm.ServiceInfo
import com.deniz.eda.core.CommandProcessor
import com.deniz.eda.panel.PanelServer
import com.deniz.eda.core.KomutSonucu
import com.deniz.eda.core.ReminderChecker
import com.deniz.eda.core.SecurityMode
import com.deniz.eda.core.Settings
import com.deniz.eda.phone.PhoneTaskRouter
import com.deniz.eda.core.WakeWordDetector
import com.deniz.eda.data.db.EdaDatabase
import com.deniz.eda.data.db.LogEntity
import com.deniz.eda.utils.BatteryUtils
import kotlinx.coroutines.*
import java.util.Locale
import java.io.FileOutputStream

/**
 * Orijinal Python surumundeki başlat() (uyku dongusu) + komut_dongusu() (aktif mod)
 * ikilisinin tek bir Android Foreground Service icindeki karsiligidir.
 *
 * Mimari notu: Termux surumunde "dusuk pil tuketimi" icin manuel wake-lock
 * acip/kapatma, RMS tabanli sessizlik filtresi ve Google/Whisper zincirini
 * uyku modunda devre disi birakma gibi hileler gerekiyordu. Burada bunlarin
 * cogu gerek kalmiyor cunku:
 *  - Foreground Service + bildirim, Android'in kendi Doze/App-Standby
 *    kurallarindan servisi zaten koruyor (manuel wake-lock hilesine gerek yok).
 *  - Android SpeechRecognizer, sesi sisteme gondermeden once kendi VAD'i ile
 *    sessizligi zaten eliyor (bizim yazdigimiz RMS filtresinin native karsiligi
 *    isletim sistemi tarafindan hazir geliyor).
 *  - EXTRA_PREFER_OFFLINE ile uyku modunda (sadece uyanma kelimesi icin) agir
 *    online tanima yerine cihaz uzerindeki hafif modeli tercih ediyoruz.
 */
class EdaForegroundService : Service(), TextToSpeech.OnInitListener {

    companion object {
        @Volatile
        var sonMod: String = "KAPALI"
    }

    enum class Mod { UYKU, AKTIF }

    private lateinit var tts: TextToSpeech
    private var panelServer: PanelServer? = null
    private var speechRecognizer: SpeechRecognizer? = null
    private var offlineWake: OfflineWakeWordListener? = null
    private var sherpaWake: SherpaWakeWordListener? = null
    private var sttFallbackAktif = false
    private var ardisikHataSayisi = 0
    private var mod = Mod.UYKU
    private var kapatOnayBekleniyor = false
    private var pendingCallTarget: PhoneSystemCommands.CallTarget? = null
    @Volatile private var waitingForCallToEnd = false
    private var callWasOffhook = false
    private var phoneStateListener: PhoneStateListener? = null

    private val serviceScope = CoroutineScope(Dispatchers.Main.immediate + SupervisorJob())
    private var pilJob: Job? = null
    private var hatirlatmaJob: Job? = null
    private var dinlemeAktif = false
    private var ttsHazir = false
    @Volatile private var pendingAnnouncementText: String? = null
    private val announcementQueue = mutableListOf<String>()
    private var announcementSpeaking = false
    private var retryJob: Job? = null
    private var retryAttempt = 0
    @Volatile private var wakeLock: PowerManager.WakeLock? = null
    private var wakeWatchdogJob: Job? = null

    // FAZ 2: guvenlik modu - hareket algilanirsa TTS ile yuksek uyari verir.
    private val securityMode by lazy {
        SecurityMode(this) {
            konus("Dikkat! Hareket algılandı, güvenlik modu tetiklendi!")
        }
    }

    override fun onCreate() {
        super.onCreate()
        Settings.init(this)
        registerPhoneStateListener()
        WakeDiagnostics.install(this)
        WakeDiagnostics.breadcrumb(this, "EdaForegroundService onCreate")

        // ═══ Panel Server (kontrol paneli web sunucusu) ═══
        try {
            panelServer = PanelServer(this)
            panelServer?.start(10000, false)
            android.util.Log.i("EDA-Panel", "✅ PanelServer 8080 portunda başlatıldı")
        } catch (e: Exception) {
            android.util.Log.e("EDA-Panel", "PanelServer başlatma hatası: ${e.message}")
        }

        // ═══ Health Connect init ═══
        CommandProcessor.initHealth(this)
        android.util.Log.i("EDA-Health", "Health Connect init edildi")

        // ═══ تنظیم sonMod که MainActivity هم ببینه ═══
        if (Settings.sonMod == "KAPALI") {
            Settings.sonMod = "AKTIF"
        }
        NotificationHelper.channelOlustur(this)
        tts = TextToSpeech(this, this)

        WakeEngineStatus.sherpaState = "STOPPED"
        WakeEngineStatus.sherpaDetail = "Sherpa model will load when enabled and requested"
        // Create Vosk lazily. Preparing it here downloaded its ~127 MB model
        // even when the user had disabled Vosk and selected Sherpa only.
        offlineWake = OfflineWakeWordListener(
            context = this,
            wakeWord = { Settings.wakeWord },
            onWake = { onOfflineWakeWord() },
            onStatus = { status ->
                android.util.Log.i("EdaOfflineWake", status)
                if (Settings.voskWakeEnabled && Settings.derinUyku) bildirimGuncelle(status)
            }
        )

        sherpaWake = SherpaWakeWordListener(
            context = this,
            wakeWord = { Settings.wakeWord },
            onWake = { heard ->
                android.util.Log.i("EdaWake", "WAKE_ENGINE=SHERPA HEARD=\"$heard\"")
                onOfflineWakeWord()
            },
            onStatus = { status ->
                android.util.Log.i("EdaSherpaWake", status)
                if (Settings.sherpaWakeEnabled && Settings.derinUyku) bildirimGuncelle(status)
            },
            onError = { error ->
                android.util.Log.e("EdaSherpaWake", "Sherpa failed; using Vosk: $error")
                startVoskFallback("Sherpa error: $error")
            }
        )

        // GUVENLIK ONLEMI: eski bir surumde STREAM_MUSIC gecici olarak
        // susturuluyordu; bu susturma cihaz genelinde kalici olabildigi
        // icin (uygulama yeniden baslasa bile), burada bir kez zorla
        // geri aciyoruz ki TTS sessiz kalmasin.
        try {
            audioManager.adjustStreamVolume(
                android.media.AudioManager.STREAM_MUSIC,
                android.media.AudioManager.ADJUST_UNMUTE,
                0
            )
        } catch (e: Exception) {
        }

        val bildirim = NotificationHelper.bildirimOlustur(this, getString(com.deniz.eda.R.string.notif_sleeping))
        ServiceCompat.startForeground(
            this, NotificationHelper.NOTIF_ID, bildirim,
            ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
        )

        val konusmaTanimaVarMi = SpeechRecognizer.isRecognitionAvailable(this)
        android.util.Log.e("EdaService", "SpeechRecognizer bu cihazda mevcut mu: $konusmaTanimaVarMi")
        if (!konusmaTanimaVarMi) {
            // Cihazda hicbir konusma tanima servisi yok (orn. Google uygulamasi
            // olmayan bir ROM) - sonsuz hata donguyu onlemek icin hic denemeyip
            // bildirimi guncelliyoruz.
            bildirimGuncelle("⚠️ Bu cihazda konuşma tanıma servisi bulunamadı.")
        } else {
            speechRecognizer = createBestRecognizer()?.apply {
                setRecognitionListener(recognitionListener)
            }
        }

        pilBildirimBaslat()
        hatirlatmaKontrolBaslat()
        baslatWakeWatchdog()

        // Servis yeniden baslatildiysa (orn. telefon acilinca) daha once
        // acik birakilmis guvenlik modunu geri yukle.
        if (Settings.guvenlikModuAktif) securityMode.baslat()
    }


    private fun startVoskFallback(reason: String) {
        if (!Settings.voskWakeEnabled || mod != Mod.UYKU || !Settings.derinUyku) return
        android.util.Log.w("EdaWake", "WAKE_ENGINE=VOSK FALLBACK_REASON=\"$reason\"")
        WakeEngineStatus.activeEngine = "VOSK"
        val detector = offlineWake ?: return
        detector.prepare(
            onReady = {
                if (Settings.voskWakeEnabled && mod == Mod.UYKU && Settings.derinUyku) {
                    val started = detector.start()
                    bildirimGuncelle(if (started) "Vosk yedek motor dinliyor — “${Settings.wakeWord}”" else "Vosk yedek motor başlatılamadı")
                }
            },
            onError = { error ->
                WakeEngineStatus.voskState = "ERROR"
                WakeEngineStatus.voskDetail = error
                android.util.Log.e("EdaWake", "Vosk fallback failed: $error")
                bildirimGuncelle("Sherpa ve Vosk uyandırma motorları başlatılamadı")
            }
        )
    }

    // Wait for Android SpeechRecognizer to fully release the microphone before
    // opening AudioRecord for Sherpa/Vosk. Starting both at once can kill the
    // recognition service (and, on some devices, the whole process).
    private fun startWakeEngineAfterMicRelease(reason: String) {
        WakeDiagnostics.breadcrumb(this, "sleep entered / microphone handoff requested: $reason")
        try {
            speechRecognizer?.stopListening()
            speechRecognizer?.cancel()
            speechRecognizer?.destroy()
        } catch (e: Exception) {
            android.util.Log.w("EdaWake", "Recognizer cleanup before sleep: ${e.message}")
        }
        speechRecognizer = null
        WakeDiagnostics.breadcrumb(this, "SpeechRecognizer released")
        dinlemeAktif = false
        releaseMicrophoneAudioFocus(reason)
        serviceScope.launch {
            delay(900L)
            if (mod == Mod.UYKU && Settings.derinUyku &&
                (Settings.sherpaWakeEnabled || Settings.voskWakeEnabled)) {
                android.util.Log.i("EdaWake", "Starting wake engine after microphone handoff: $reason")
                WakeDiagnostics.breadcrumb(this@EdaForegroundService, "wake engine start after mic release: $reason")
                startWakeEngine()
            }
        }
    }

    private fun startWakeEngine() {
        if (mod != Mod.UYKU || !Settings.derinUyku) return
        acquireWakeLock("wake engine start")

        val useSherpa = Settings.sherpaWakeEnabled
        val useVosk = Settings.voskWakeEnabled
        if (!useSherpa && !useVosk) {
            sherpaWake?.stop()
            offlineWake?.stop()
            releaseWakeLock("all wake engines disabled")
            bildirimGuncelle("Uyandırma motorları kapalı")
            android.util.Log.i("EdaWake", "No wake engine enabled; microphone remains closed")
            return
        }

        // Respect the user's independent switches: Sherpa is attempted first
        // when enabled. Vosk is only used when explicitly enabled as fallback.
        if (useSherpa) {
            sherpaWake?.stop()
            android.util.Log.i("EdaWake", "WAKE_ENGINE=SHERPA selected; VoskEnabled=$useVosk")
            sherpaWake?.prepare(
                onReady = {
                    if (Settings.sherpaWakeEnabled && mod == Mod.UYKU && Settings.derinUyku) {
                        val started = sherpaWake?.start() == true
                        if (!started && Settings.voskWakeEnabled) {
                            startVoskFallback("Sherpa start returned false")
                        } else if (!started) {
                            bildirimGuncelle("Sherpa başlatılamadı; Vosk yedek motoru kapalı")
                        }
                    }
                }
            )
            return
        }

        if (useVosk) {
            startVoskFallback("Vosk selected in settings")
        }
    }

    /** Keep CPU awake only while the offline wake-word engine should listen. */
    private fun acquireWakeLock(reason: String) {
        try {
            val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
            val activeLock = wakeLock ?: pm.newWakeLock(
                PowerManager.PARTIAL_WAKE_LOCK,
                "EDA:WakeWord"
            ).also {
                it.setReferenceCounted(false)
                wakeLock = it
            }
            if (!activeLock.isHeld) activeLock.acquire(10 * 60 * 60 * 1000L)
            android.util.Log.i("EdaWake", "WAKE_LOCK=HELD reason=$reason")
            WakeDiagnostics.breadcrumb(this, "WakeLock acquired: $reason")
        } catch (e: Exception) {
            android.util.Log.e("EdaWake", "WakeLock acquire failed: ${e.message}", e)
        }
    }

    private fun releaseWakeLock(reason: String) {
        try {
            wakeLock?.let { if (it.isHeld) it.release() }
            android.util.Log.i("EdaWake", "WAKE_LOCK=RELEASED reason=$reason")
            WakeDiagnostics.breadcrumb(this, "WakeLock released: $reason")
        } catch (e: Exception) {
            android.util.Log.w("EdaWake", "WakeLock release failed: ${e.message}")
        }
    }

    /** Restart the offline listener if its worker exits silently in deep sleep. */
    private fun baslatWakeWatchdog() {
        wakeWatchdogJob?.cancel()
        wakeWatchdogJob = serviceScope.launch {
            while (isActive) {
                delay(30_000L)
                if (mod != Mod.UYKU || !Settings.derinUyku) {
                    releaseWakeLock("not in deep sleep")
                    continue
                }
                if (!Settings.sherpaWakeEnabled && !Settings.voskWakeEnabled) {
                    releaseWakeLock("wake engines disabled")
                    continue
                }
                val sherpaState = WakeEngineStatus.sherpaState
                val voskState = WakeEngineStatus.voskState
                val listening = (Settings.sherpaWakeEnabled && sherpaState == "LISTENING") ||
                    (Settings.voskWakeEnabled && voskState == "LISTENING")
                if (listening) {
                    acquireWakeLock("watchdog listening check")
                } else if (sherpaState != "PREPARING" && voskState != "DOWNLOADING") {
                    android.util.Log.w("EdaWake", "WATCHDOG restarting wake engine; Sherpa=$sherpaState Vosk=$voskState")
                    WakeDiagnostics.breadcrumb(this@EdaForegroundService, "Watchdog restart; Sherpa=$sherpaState Vosk=$voskState")
                    startWakeEngine()
                }
            }
        }
    }
    private fun onOfflineWakeWord() {
        sherpaWake?.stop()
        offlineWake?.stop()
        releaseWakeLock("wake word detected")
        Settings.derinUyku = false
        mod = Mod.AKTIF
        sonMod = "AKTIF"; Settings.sonMod = "AKTIF"
        dinlemeAktif = false
        if (speechRecognizer == null && SpeechRecognizer.isRecognitionAvailable(this)) {
            speechRecognizer = createBestRecognizer()?.apply { setRecognitionListener(recognitionListener) }
        }
        bildirimGuncelle("🎙️ Eda uyandı — dinliyorum")
        baslatDinleme()
    }

    private fun createBestRecognizer(): SpeechRecognizer? {
        // 1. Varsayilan sistem motoru
        try {
            val r = SpeechRecognizer.createSpeechRecognizer(this)
            if (r != null) {
                android.util.Log.i("EdaService", "Default recognizer OK")
                return r
            }
        } catch (e: Exception) {
            android.util.Log.w("EdaService", "Default fail: " + e.message)
        }
        // 2. Google
        try {
            val cn = android.content.ComponentName(
                "com.google.android.googlequicksearchbox",
                "com.google.android.voicesearch.serviceapi.GoogleRecognitionService"
            )
            val r = SpeechRecognizer.createSpeechRecognizer(this, cn)
            if (r != null) {
                android.util.Log.i("EdaService", "Google recognizer OK")
                return r
            }
        } catch (e: Exception) {
            android.util.Log.w("EdaService", "Google fail: " + e.message)
        }
        // 3. Herhangi bir servis
        try {
            val pm = packageManager
            val it = android.content.Intent(android.speech.RecognitionService.SERVICE_INTERFACE)
            val services = pm.queryIntentServices(it, 0)
            for (info in services) {
                try {
                    val cn = android.content.ComponentName(info.serviceInfo.packageName, info.serviceInfo.name)
                    val r = SpeechRecognizer.createSpeechRecognizer(this, cn)
                    if (r != null) {
                        android.util.Log.i("EdaService", "Found: " + info.serviceInfo.packageName)
                        return r
                    }
                } catch (ee: Exception) { }
            }
        } catch (e: Exception) {
            android.util.Log.e("EdaService", "None found: " + e.message)
        }
        return null
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // ═══ هندل کردن action های Widget ═══
        when (intent?.action) {
            "ACTION_SHERPA_WAKE_ON" -> {
                Settings.sherpaWakeEnabled = true
                if (mod == Mod.UYKU && Settings.derinUyku) startWakeEngine()
                return START_STICKY
            }
            "ACTION_SHERPA_WAKE_OFF" -> {
                Settings.sherpaWakeEnabled = false
                sherpaWake?.stop()
                if (Settings.voskWakeEnabled && mod == Mod.UYKU && Settings.derinUyku) startVoskFallback("Sherpa disabled by user")
                else if (!Settings.voskWakeEnabled) bildirimGuncelle("Uyandırma motorları kapalı")
                return START_STICKY
            }
            "ACTION_VOSK_WAKE_ON" -> {
                Settings.voskWakeEnabled = true
                if (mod == Mod.UYKU && Settings.derinUyku) startWakeEngine()
                return START_STICKY
            }
            "ACTION_VOSK_WAKE_OFF" -> {
                Settings.voskWakeEnabled = false
                offlineWake?.stop()
                if (Settings.sherpaWakeEnabled && mod == Mod.UYKU && Settings.derinUyku) startWakeEngine()
                else if (Settings.derinUyku) bildirimGuncelle("Vosk kapalı; Sherpa durumu: ${WakeEngineStatus.sherpaState}")
                return START_STICKY
            }
            "ACTION_WAKE_WORD_CHANGED" -> {
                sherpaWake?.stop()
                offlineWake?.stop()
                if ((Settings.sherpaWakeEnabled || Settings.voskWakeEnabled) && mod == Mod.UYKU && Settings.derinUyku) startWakeEngine()
                return START_STICKY
            }
            "com.deniz.eda.STT_RESULT" -> {
                val sttText = intent.getStringExtra("stt_text") ?: ""
                android.util.Log.i("EdaService", "STT fallback sonuc: " + sttText)
                dinlemeAktif = false
                if (sttText.isNotBlank()) {
                    metniIsle(sttText)
                } else {
                    yenidenDenemeyiPlanla()
                }
                return START_STICKY
            }
            "ACTION_BASLAT" -> {
                // 🟢 Başlat — mod'u AKTIF yap و dinlemeye başla
                mod = Mod.AKTIF
                sonMod = "AKTIF"; Settings.sonMod = "AKTIF"
                Settings.derinUyku = false
                bildirimGuncelle(getString(com.deniz.eda.R.string.notif_active))
                baslatDinleme()
                healthMonitorBaslat()
            }
            
            "ACTION_AKTIF" -> {
                // 🟢 Aktif moda geç
                mod = Mod.AKTIF
                sonMod = "AKTIF"; Settings.sonMod = "AKTIF"
                Settings.derinUyku = false
                if (speechRecognizer == null && SpeechRecognizer.isRecognitionAvailable(this)) {
                    speechRecognizer = createBestRecognizer()?.apply {
                        setRecognitionListener(recognitionListener)
                    }
                }
                bildirimGuncelle(getString(com.deniz.eda.R.string.notif_active))
                android.util.Log.d("EdaService", "AKTIF moda geçildi")
                healthMonitorBaslat()
                konus("Aktif modda çalışıyorum, ${Settings.kullaniciAdi}.") { baslatDinleme() }
            }
            
            "ACTION_UYKU" -> {
                // 💤 Uyku (کنترل پنل)
                releaseMicrophoneAudioFocus("ACTION_UYKU")
                mod = Mod.UYKU
                sonMod = "UYKU"; Settings.sonMod = "UYKU"
                Settings.derinUyku = true
                dinlemeAktif = false
                try {
                    speechRecognizer?.stopListening()
                    speechRecognizer?.cancel()
                    speechRecognizer?.destroy()
                } catch (e: Exception) {}
                speechRecognizer = null
                retryJob?.cancel()
                retryJob = null
                bildirimGuncelle("💤 Uyku — “${Settings.wakeWord}” kelimesi bekleniyor")
                android.util.Log.d("EdaService", "UYKU moda geçildi")
                konus("Uyku moduna geçiyorum, ${Settings.kullaniciAdi}.") {
                    if (Settings.sherpaWakeEnabled || Settings.voskWakeEnabled) {
                        startWakeEngineAfterMicRelease("ACTION_UYKU TTS finished")
                    }
                    bildirimGuncelle("💤 Uyku — Eda kelimesi bekleniyor")
                }
            }
            
            "ACTION_STOP_SPEAK" -> {
                if (::tts.isInitialized) tts.stop()
            }

            "ACTION_SPEAK" -> {
                // Announcements (clock/weather/battery) must not be silently
                // discarded while the voice recognizer is listening.
                val text = intent.getStringExtra("text") ?: ""
                if (text.isNotBlank()) {
                    android.util.Log.i("EDA-Announcements", "Speak request: $text")
                    speakAnnouncement(text)
                }
            }

            "ACTION_STOP" -> {
                // ❌ کامل ببند
                releaseMicrophoneAudioFocus("ACTION_STOP")
                android.util.Log.d("EdaService", "Durduruldu")
                healthMonitorDurdur()
                stopSelf()
            }
            
            "ACTION_DERIN_UYKU" -> {
                // 💤 Uyku — mod'u UYKU yap، میکروفون خاموش
                releaseMicrophoneAudioFocus("ACTION_DERIN_UYKU")
                mod = Mod.UYKU
                sonMod = "UYKU"; Settings.sonMod = "UYKU"
                Settings.derinUyku = true
                dinlemeAktif = false
                retryJob?.cancel()
                retryJob = null
                try { speechRecognizer?.stopListening(); speechRecognizer?.cancel(); speechRecognizer?.destroy() } catch (_: Exception) {}
                speechRecognizer = null
                dinlemeAktif = false
                if (Settings.sherpaWakeEnabled || Settings.voskWakeEnabled) {
                    startWakeEngineAfterMicRelease("ACTION_DERIN_UYKU")
                }
                bildirimGuncelle("💤 Uyku — Eda kelimesi bekleniyor")
                android.util.Log.d("EdaService", "Derin uyku: Vosk Eda kelimesini bekliyor")
            }
            
            else -> {
                // معمولی — اگه اولین باره، uyku modunda başla
                if (!Settings.derinUyku && speechRecognizer != null) {
                    baslatDinleme()
                }
            }
        }
        
        return START_STICKY
    }

    // ═══ Health Monitor helper metotları ═══
    private fun healthMonitorBaslat() {
        try {
            val intent = Intent(this, HealthMonitorService::class.java)
            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O) {
                startForegroundService(intent)
            } else {
                startService(intent)
            }
            android.util.Log.i("EDA-Health", "HealthMonitorService başlatıldı")
        } catch (e: Exception) {
            android.util.Log.e("EDA-Health", "HealthMonitorService başlatma hatası: ${e.message}")
        }
    }

    private fun healthMonitorDurdur() {
        try {
            val intent = Intent(this, HealthMonitorService::class.java)
            stopService(intent)
            android.util.Log.i("EDA-Health", "HealthMonitorService durduruldu")
        } catch (e: Exception) {
            android.util.Log.e("EDA-Health", "HealthMonitorService durdurma hatası: ${e.message}")
        }
    }

    override fun onInit(status: Int) {
        if (status == TextToSpeech.SUCCESS) {
            tts.language = Locale("tr", "TR")
        }
        ttsHazir = true
        // Alarm may start the service before Android's TTS engine is ready.
        // Keep the announcement and speak it as soon as initialization finishes.
        val pending = pendingAnnouncementText
        if (!pending.isNullOrBlank()) {
            pendingAnnouncementText = null
            serviceScope.launch { speakAnnouncement(pending) }
        } else if (speechRecognizer != null) {
            // TTS hazir olur olmaz dinlemeye basla (konusma tanima mevcutsa).
            baslatDinleme()
        }
    }

    // --- PIL BILDIRIMI (هر N دقیقه، فقط اگه mod == AKTIF یا UYKU) ---
    private var sonPilUyariSeviyesi: Int = -1

    private fun pilBildirimBaslat() {
        pilJob?.cancel()
        pilJob = serviceScope.launch {
            while (isActive) {
                delay(Settings.pilBildirimAraligiDk.toLong() * 60_000L)

                // ═══ اگه KAPALI بود → هیچی نگه ═══
                if (Settings.sonMod == "KAPALI") {
                    android.util.Log.d("EdaService", "Pil bildirimi skip — KAPALI")
                    continue
                }

                val bilgi = BatteryUtils.pilBilgisiAl(this@EdaForegroundService)
                if (bilgi != null) {
                    val yuzde = bilgi.yuzde

                    // ═══ هشدار بحرانی (< 15%) ═══
                    if (Settings.pilKritikUyariAktif && yuzde < Settings.pilKritikEsik) {
                        val seviye = (yuzde / 5) * 5
                        if (seviye != sonPilUyariSeviyesi) {
                            sonPilUyariSeviyesi = seviye
                            speakAnnouncement("Acil! Pil yüzde $yuzde. Hemen şarja tak!")
                            continue
                        }
                    }
                    // ═══ هشدار کم (۱۵-۳۰٪) هر ۵٪ ═══
                    else if (Settings.pilDusukUyariAktif && yuzde < Settings.pilDusukEsik && yuzde >= Settings.pilKritikEsik) {
                        val seviye = (yuzde / 5) * 5
                        if (seviye != sonPilUyariSeviyesi) {
                            sonPilUyariSeviyesi = seviye
                            speakAnnouncement("Dikkat! Pil yüzde $yuzde. Şarj etmen iyi olur")
                            continue
                        }
                    }

                    // ═══ عادی (بالای ۳۰٪) ═══
                    speakAnnouncement("Pil yüzde $yuzde ${Settings.kullaniciAdi}.")
                }
            }
        }
    }

    // --- HATIRLATMA KONTROLU (her 30 saniyede bir, mod ne olursa olsun) ---
    private fun hatirlatmaKontrolBaslat() {
        hatirlatmaJob?.cancel()
        hatirlatmaJob = serviceScope.launch {
            while (isActive) {
                delay(30_000L)
                val tetiklenenler = ReminderChecker.kontrolEt(this@EdaForegroundService)
                tetiklenenler.forEach { mesaj -> konus("Hatırlatma: $mesaj") { if (mod == Mod.AKTIF && !Settings.derinUyku) baslatDinleme() } }
            }
        }
    }

    // --- DINLEME DONGUSU ---
    private val audioManager by lazy { getSystemService(AUDIO_SERVICE) as AudioManager }

    // Mikrofon dinlerken medya uygulamalarından geçici ve özel ses odağı ister.
    // Odak bırakılınca Android, odak kaybında duran müzik uygulamalarının devam etmesine izin verir.
    private var microphoneAudioFocusHeld = false
    @Volatile private var selectedMicCommunicationDevice: android.media.AudioDeviceInfo? = null
    @Volatile private var selectedMicRecorder: AudioRecord? = null
    @Volatile private var selectedMicPipeRead: ParcelFileDescriptor? = null
    @Volatile private var selectedMicPipeWrite: ParcelFileDescriptor? = null
    @Volatile private var selectedMicPumpJob: Job? = null


    /**
     * Request Android's communication route for the selected Bluetooth headset.
     * SpeechRecognizer implementations may ignore EXTRA_AUDIO_SOURCE, so do not
     * open a competing AudioRecord while the system recognizer is active.
     */
    private fun stopSelectedMicCapture(reason: String) {
        selectedMicPumpJob?.cancel()
        selectedMicPumpJob = null
        try { selectedMicRecorder?.stop() } catch (_: Exception) {}
        try { selectedMicRecorder?.release() } catch (_: Exception) {}
        selectedMicRecorder = null
        try { selectedMicPipeWrite?.close() } catch (_: Exception) {}
        try { selectedMicPipeRead?.close() } catch (_: Exception) {}
        selectedMicPipeWrite = null
        selectedMicPipeRead = null
        try {
            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.S) audioManager.clearCommunicationDevice()
            else { @Suppress("DEPRECATION") audioManager.isBluetoothScoOn = false; @Suppress("DEPRECATION") audioManager.stopBluetoothSco() }
            audioManager.mode = AudioManager.MODE_NORMAL
        } catch (e: Exception) { android.util.Log.w("EDA-MIC", "Route release issue: " + e.message) }
        android.util.Log.i("EDA-MIC", "Selected microphone route released: " + reason)
        selectedMicCommunicationDevice = null
    }

    private suspend fun startSelectedMicCapture(intent: Intent): Boolean {
        // IMPORTANT: Do not open AudioRecord while Android SpeechRecognizer is
        // listening. Doing both at once can reserve the microphone and prevent
        // the recognizer from opening its input, which matches the active-mode bug.
        val key = Settings.preferredMicKey
        if (key == "auto") {
            // Do not leave a previously selected Bluetooth route active when the
            // user switches back to the phone/default microphone.
            try {
                if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.S) {
                    audioManager.clearCommunicationDevice()
                } else {
                    @Suppress("DEPRECATION")
                    audioManager.isBluetoothScoOn = false
                    @Suppress("DEPRECATION")
                    audioManager.stopBluetoothSco()
                }
                audioManager.mode = AudioManager.MODE_NORMAL
            } catch (e: Exception) {
                android.util.Log.w("EDA-MIC", "Default microphone route reset failed: ${e.message}")
            }
            selectedMicCommunicationDevice = null
            Settings.currentMicStatus = "Otomatik giriş: Android varsayılan mikrofonu"
            android.util.Log.i("EDA-MIC", "Default/phone microphone selected; Bluetooth communication route cleared")
            return true
        }
        val parts = key.split("|", limit = 2)
        val wantedType = parts.firstOrNull()?.toIntOrNull()
        val wantedName = parts.getOrNull(1).orEmpty()
        val input = audioManager.getDevices(AudioManager.GET_DEVICES_INPUTS).firstOrNull {
            it.type == wantedType && it.productName.toString().equals(wantedName, ignoreCase = true)
        } ?: run {
            Settings.currentMicStatus = "HATA: $wantedName bağlı değil; telefon mikrofonuna geçilmedi"
            return false
        }

        val isBluetooth = input.type == android.media.AudioDeviceInfo.TYPE_BLUETOOTH_SCO ||
            (android.os.Build.VERSION.SDK_INT >= 33 && input.type == android.media.AudioDeviceInfo.TYPE_BLE_HEADSET)

        // The built-in phone microphone must remain a valid selection too.
        // The previous implementation rejected every non-Bluetooth input here,
        // which made ACTIVE mode refuse to start listening with the phone mic.
        if (!isBluetooth) {
            try {
                if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.S) {
                    audioManager.clearCommunicationDevice()
                } else {
                    @Suppress("DEPRECATION")
                    audioManager.isBluetoothScoOn = false
                    @Suppress("DEPRECATION")
                    audioManager.stopBluetoothSco()
                }
                audioManager.mode = AudioManager.MODE_NORMAL
                selectedMicCommunicationDevice = null
                Settings.currentMicStatus = "Telefon mikrofonu seçildi: $wantedName"
                android.util.Log.i("EDA-MIC", "Using selected non-Bluetooth input $wantedName (type=${input.type}, id=${input.id}); Bluetooth route cleared")
                return true
            } catch (e: Exception) {
                Settings.currentMicStatus = "HATA: Telefon mikrofonu başlatılamadı — ${e.message ?: "bilinmeyen hata"}"
                android.util.Log.e("EDA-MIC", Settings.currentMicStatus, e)
                return false
            }
        }

        return try {
            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.S) {
                audioManager.mode = AudioManager.MODE_IN_COMMUNICATION
                val comm = audioManager.availableCommunicationDevices.firstOrNull {
                    it.type == android.media.AudioDeviceInfo.TYPE_BLUETOOTH_SCO &&
                        it.productName.toString().equals(wantedName, ignoreCase = true)
                } ?: throw IllegalStateException("Bluetooth iletişim çıkışı bulunamadı; cihazı yeniden bağla")
                if (!audioManager.setCommunicationDevice(comm)) {
                    throw IllegalStateException("Android Bluetooth iletişim yolunu kabul etmedi")
                }
                selectedMicCommunicationDevice = comm
            } else {
                @Suppress("DEPRECATION")
                audioManager.startBluetoothSco()
                @Suppress("DEPRECATION")
                audioManager.isBluetoothScoOn = true
                audioManager.mode = AudioManager.MODE_IN_COMMUNICATION
            }

            // Keep the communication route active across SpeechRecognizer callbacks.
            // Clearing it after every result/error makes Android fall back to the phone
            // mic before the next listening cycle starts.
            Settings.currentMicStatus =
                "Bluetooth iletişim yolu etkinleştirildi: $wantedName. Android konuşma tanıyıcısının gerçek girişi sistem tarafından yönetilir."
            android.util.Log.i("EDA-MIC", "Bluetooth communication route requested for $wantedName and will remain active between recognition cycles")
            true
        } catch (e: Exception) {
            stopSelectedMicCapture("Bluetooth route request failed")
            Settings.currentMicStatus = "HATA: $wantedName yönlendirilemedi — ${e.message ?: "bilinmeyen hata"}"
            android.util.Log.e("EDA-MIC", Settings.currentMicStatus, e)
            false
        }
    }

    private var microphoneAudioFocusRequest: AudioFocusRequest? = null

    private fun acquireMicrophoneAudioFocus() {
        if (microphoneAudioFocusHeld) return
        try {
            val request = microphoneAudioFocusRequest ?: AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK)
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_ASSISTANCE_ACCESSIBILITY)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                        .build()
                )
                .setAcceptsDelayedFocusGain(false)
                .setWillPauseWhenDucked(false)
                .setOnAudioFocusChangeListener { change ->
                    android.util.Log.d("EDA-AudioFocus", "Mikrofon ses odağı değişti: $change")
                }
                .build()
                .also { microphoneAudioFocusRequest = it }
            val result = audioManager.requestAudioFocus(request)
            microphoneAudioFocusHeld = result == AudioManager.AUDIOFOCUS_REQUEST_GRANTED
            android.util.Log.i("EDA-AudioFocus", "Mikrofon ses odağı: $result")
        } catch (e: Exception) {
            microphoneAudioFocusHeld = false
            android.util.Log.w("EDA-AudioFocus", "Ses odağı alınamadı; mikrofon çalışmaya devam edecek: ${e.message}")
        }
    }

    private fun releaseMicrophoneAudioFocus(reason: String) {
        if (!microphoneAudioFocusHeld) return
        try {
            microphoneAudioFocusRequest?.let { audioManager.abandonAudioFocusRequest(it) }
            android.util.Log.i("EDA-AudioFocus", "Mikrofon ses odağı bırakıldı: $reason")
        } catch (e: Exception) {
            android.util.Log.w("EDA-AudioFocus", "Ses odağı bırakılamadı: ${e.message}")
        } finally {
            microphoneAudioFocusHeld = false
        }
    }

    // Cihazda offline Turkce konusma tanima paketi yoksa (ERROR_LANGUAGE_UNAVAILABLE/
    // ERROR_LANGUAGE_NOT_SUPPORTED), bunu bir kez tespit edip bir daha offline
    // denemeyi birakiyoruz - yoksa her seferinde ayni hatayla bip dongusune giriyor.
    private var offlineDestekYok = false

    private fun baslatDinleme() {
        if (Settings.derinUyku || dinlemeAktif) {
            if (Settings.derinUyku) android.util.Log.d("EdaService", "Derin uyku: mikrofon başlatılmadı")
            return
        }

        if (sttFallbackAktif) {
            acquireMicrophoneAudioFocus()
            dinlemeAktif = true
            try {
                val i = Intent(this, SttActivity::class.java).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                startActivity(i)
                android.util.Log.i("EdaService", "SttActivity baslatildi (fallback)")
                serviceScope.launch {
                    delay(20000L)
                    if (dinlemeAktif) {
                        android.util.Log.w("EdaService", "SttActivity timeout; dinleme kilidini ac")
                        dinlemeAktif = false
                        yenidenDenemeyiPlanla()
                    }
                }
            } catch (e: Exception) {
                dinlemeAktif = false
                yenidenDenemeyiPlanla()
            }
            return
        }
        if (speechRecognizer == null) return // cihazda konusma tanima yok
        
        // ═══ خواب عمیق: تو حالت خواب عمیق، میکروفون روشن نمی‌شه ═══
        if (mod == Mod.UYKU && Settings.derinUyku) {
            android.util.Log.d("EdaService", "خواب عمیق — dinleme başlatılmadı")
            bildirimGuncelle("💤 Derin uyku — Widget ile uyandır")
            return
        }
        
        acquireMicrophoneAudioFocus()
        dinlemeAktif = true
        if (mod == Mod.AKTIF) {
            // Bildirim durumunu gerçek dinleme döngüsüyle eşleştir; eski
            // "mikrofon kapalı" metni aktif dinlemeye geçince kalmasın.
            bildirimGuncelle("🎙️ Aktif — Mikrofon dinliyor")
        }
        val uykuModu = mod == Mod.UYKU
        val offlineDenensin = uykuModu && !offlineDestekYok
        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE, "tr-TR")
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_PREFERENCE, "tr-TR")
            putExtra(RecognizerIntent.EXTRA_ONLY_RETURN_LANGUAGE_PREFERENCE, "tr-TR")
            putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 5)
            putExtra(RecognizerIntent.EXTRA_CALLING_PACKAGE, packageName)
            // Uyku modunda (sadece uyanma kelimesi icin) cihaz-ustu/hafif tanimayi
            // tercih et - ama sadece cihazda gercekten offline paket varsa.
            putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, offlineDenensin)
            // Cok erken "ERROR_SPEECH_TIMEOUT"/"ERROR_NO_MATCH" verip hemen yeniden
            // baslamasini (ve bip sesinin ust uste binmesini) onlemek icin sessizlik
            // toleransini uzatiyoruz.
            putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, 2500L)
            putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_POSSIBLY_COMPLETE_SILENCE_LENGTH_MILLIS, 2500L)
            putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_MINIMUM_LENGTH_MILLIS, 1500L)
        }
        try {
            // Her seferinde temiz bir recognizer kullan - Android'in
            // SpeechRecognizer'i birkac hatadan sonra kilitlenebiliyor.
            try { speechRecognizer?.cancel() } catch (_: Exception) {}
            try { speechRecognizer?.destroy() } catch (_: Exception) {}
            speechRecognizer = null
            speechRecognizer = createBestRecognizer()?.apply {
                setRecognitionListener(recognitionListener)
            }
            if (speechRecognizer == null) {
                android.util.Log.e("EdaService", "createBestRecognizer null dondurdu, dinleme kilidi aciliyor")
                dinlemeAktif = false
                yenidenDenemeyiPlanla()
                return
            }
            serviceScope.launch {
                try {
                    val ready = startSelectedMicCapture(intent)
                    if (!ready) {
                        dinlemeAktif = false
                        releaseMicrophoneAudioFocus("selected microphone unavailable")
                        bildirimGuncelle("⚠️ Mikrofon seçimi başarısız — telefon mikrofonuna geçilmedi")
                        return@launch
                    }
                    if (dinlemeAktif) speechRecognizer?.startListening(intent)
                } catch (e: Exception) {
                    android.util.Log.e("EdaService", "STT input start failed: " + e.message, e)
                    stopSelectedMicCapture("STT start failed")
                    dinlemeAktif = false
                    releaseMicrophoneAudioFocus("STT input start failed")
                    yenidenDenemeyiPlanla()
                }
            }
        } catch (e: Exception) {
            android.util.Log.e("EdaService", "startListening hata: ${e.message}")
            dinlemeAktif = false
            yenidenDenemeyiPlanla()
        }
    }

    private fun yenidenDenemeyiPlanla() {
        // Tek bir yeniden-deneme işi tut: yinelenen callbacks hızlı bir retry
        // döngüsü ve ERROR_RECOGNIZER_BUSY oluşturmasın.
        if (retryJob?.isActive == true) return
        val bekleme = if (mod == Mod.UYKU) {
            Settings.uykuBeklemeAraligiMs.coerceAtLeast(1500L)
        } else {
            (700L * (1L shl retryAttempt.coerceIn(0, 3))).coerceAtMost(6000L)
        }
        retryAttempt = (retryAttempt + 1).coerceAtMost(4)
        retryJob = serviceScope.launch {
            delay(bekleme)
            retryJob = null
            if (Settings.derinUyku) return@launch
            if (mod == Mod.AKTIF && speechRecognizer == null &&
                SpeechRecognizer.isRecognitionAvailable(this@EdaForegroundService)) {
                speechRecognizer = createBestRecognizer()?.apply {
                    setRecognitionListener(recognitionListener)
                }
            }
            baslatDinleme()
        }
    }

    private fun hataAdi(kod: Int): String = when (kod) {
        SpeechRecognizer.ERROR_NETWORK_TIMEOUT -> "ERROR_NETWORK_TIMEOUT"
        SpeechRecognizer.ERROR_NETWORK -> "ERROR_NETWORK"
        SpeechRecognizer.ERROR_AUDIO -> "ERROR_AUDIO"
        SpeechRecognizer.ERROR_SERVER -> "ERROR_SERVER"
        SpeechRecognizer.ERROR_CLIENT -> "ERROR_CLIENT"
        SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> "ERROR_SPEECH_TIMEOUT"
        SpeechRecognizer.ERROR_NO_MATCH -> "ERROR_NO_MATCH"
        SpeechRecognizer.ERROR_RECOGNIZER_BUSY -> "ERROR_RECOGNIZER_BUSY"
        SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> "ERROR_INSUFFICIENT_PERMISSIONS"
        SpeechRecognizer.ERROR_TOO_MANY_REQUESTS -> "ERROR_TOO_MANY_REQUESTS"
        SpeechRecognizer.ERROR_SERVER_DISCONNECTED -> "ERROR_SERVER_DISCONNECTED"
        SpeechRecognizer.ERROR_LANGUAGE_NOT_SUPPORTED -> "ERROR_LANGUAGE_NOT_SUPPORTED"
        SpeechRecognizer.ERROR_LANGUAGE_UNAVAILABLE -> "ERROR_LANGUAGE_UNAVAILABLE"
        SpeechRecognizer.ERROR_CANNOT_CHECK_SUPPORT -> "ERROR_CANNOT_CHECK_SUPPORT"
        else -> "BILINMEYEN($kod)"
    }

    private val recognitionListener = object : RecognitionListener {
        override fun onResults(results: Bundle?) {
            dinlemeAktif = false
            ardisikHataSayisi = 0
            retryAttempt = 0
            val list = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
            
            if (list.isNullOrEmpty()) {
                android.util.Log.d("EdaService", "STT: boş sonuç")
                releaseMicrophoneAudioFocus("boş tanıma sonucu")
                yenidenDenemeyiPlanla()
                return
            }
            
            android.util.Log.i("EdaService", "STT sonuçları (${list.size}):")
            list.forEachIndexed { i, t -> android.util.Log.i("EdaService", "  [$i] $t") }
            
            // همه‌ی نتایج رو امتحان کن — اگه یکی match کرد، همون رو بفرست
            // (best effort: از اولین نتیجه‌ای که CommandProcessor جواب معنی‌دار بده)
            for ((index, aday) in list.withIndex()) {
                android.util.Log.d("EdaService", "Deneniyor [$index]: $aday")
                // فعلاً اولین نتیجه رو می‌فرستیم — بهبود بعدی: چک match
                if (index == 0) {
                    metniIsle(aday)
                }
                break
            }
        }

        override fun onError(error: Int) {
            dinlemeAktif = false
            releaseMicrophoneAudioFocus("SpeechRecognizer hata: ${hataAdi(error)}")
            ardisikHataSayisi++
            android.util.Log.e("EdaService", "SpeechRecognizer hata kodu: $error (${hataAdi(error)}) ardisik=$ardisikHataSayisi")
            if (Settings.preferredMicKey == "auto" && ardisikHataSayisi >= 5 && !sttFallbackAktif &&
                (error == SpeechRecognizer.ERROR_CLIENT ||
                 error == SpeechRecognizer.ERROR_TOO_MANY_REQUESTS ||
                 error == SpeechRecognizer.ERROR_RECOGNIZER_BUSY)) {
                sttFallbackAktif = true
                android.util.Log.w("EdaService", "Repeated recognizer failures; fallback activated")
            }
            if (error == SpeechRecognizer.ERROR_RECOGNIZER_BUSY ||
                error == SpeechRecognizer.ERROR_SERVER_DISCONNECTED) {
                try { speechRecognizer?.cancel(); speechRecognizer?.destroy() } catch (_: Exception) {}
                speechRecognizer = null
            }
            if (error == SpeechRecognizer.ERROR_LANGUAGE_UNAVAILABLE ||
                error == SpeechRecognizer.ERROR_LANGUAGE_NOT_SUPPORTED
            ) {
                if (!offlineDestekYok) {
                    offlineDestekYok = true
                    android.util.Log.e("EdaService", "Offline Turkce paketi yok, online tanimaya geciliyor.")
                }
            }
            // ERROR_NO_MATCH / ERROR_SPEECH_TIMEOUT gibi hatalar uyku modunda normaldir
            // (ortam sessiz) - sadece dongude devam ediyoruz, pil dostu bekleme ile.
            yenidenDenemeyiPlanla()
        }

        override fun onReadyForSpeech(params: Bundle?) {
            if (Settings.preferredMicKey != "auto") {
                Settings.currentMicStatus = "Android iletişim yolu istendi; SpeechRecognizer gerçek mikrofonunu bildirmiyor. İstek: " + Settings.preferredMicKey.substringAfter("|")
            }
            android.util.Log.i("EDA-MIC", "SpeechRecognizer ready; " + Settings.currentMicStatus)
        }
        override fun onBeginningOfSpeech() {}
        override fun onRmsChanged(rmsdB: Float) {}
        override fun onBufferReceived(buffer: ByteArray?) {}
        override fun onEndOfSpeech() {}
        override fun onPartialResults(partialResults: Bundle?) {}
        override fun onEvent(eventType: Int, params: Bundle?) {}
    }

    private fun tesekkurKomutu(metin: String?): Boolean {
        val normalized = metin.orEmpty().lowercase(Locale.ROOT)
            .replace(Regex("[^a-zçğıöşü\\s]"), " ")
            .replace(Regex("\\s+"), " ")
            .trim()
        return normalized in setOf(
            "teşekkür", "tesekkur", "teşekkürler", "tesekkurler",
            "teşekkür ederim", "tesekkur ederim", "çok teşekkür ederim",
            "cok tesekkur ederim", "sağ ol", "sag ol", "sağol", "sagol"
        )
    }

    private fun registerPhoneStateListener() {
        try {
            val tm = getSystemService(Context.TELEPHONY_SERVICE) as TelephonyManager
            phoneStateListener = object : PhoneStateListener() {
                override fun onCallStateChanged(state: Int, phoneNumber: String?) {
                    if (state == TelephonyManager.CALL_STATE_OFFHOOK) {
                        callWasOffhook = true
                        pauseEdaForPhoneCall("Telefon görüşmesi başladı")
                    } else if (state == TelephonyManager.CALL_STATE_IDLE && waitingForCallToEnd && callWasOffhook) {
                        waitingForCallToEnd = false
                        callWasOffhook = false
                        WakeDiagnostics.breadcrumb(this@EdaForegroundService, "phone call ended; restoring EDA listening")
                        serviceScope.launch {
                            delay(900)
                            if (Settings.derinUyku || mod == Mod.UYKU) {
                                if (Settings.sherpaWakeEnabled || Settings.voskWakeEnabled) startWakeEngineAfterMicRelease("Telefon görüşmesi bitti")
                            } else {
                                if (speechRecognizer == null && SpeechRecognizer.isRecognitionAvailable(this@EdaForegroundService)) {
                                    speechRecognizer = createBestRecognizer()?.apply { setRecognitionListener(recognitionListener) }
                                }
                                baslatDinleme()
                            }
                            bildirimGuncelle("Telefon görüşmesi bitti — EDA dinlemeye hazır")
                        }
                    }
                }
            }
            tm.listen(phoneStateListener, PhoneStateListener.LISTEN_CALL_STATE)
        } catch (e: Exception) {
            android.util.Log.e("EdaService", "Telefon durumu dinleyicisi başlatılamadı: ${e.message}")
        }
    }

    private fun pauseEdaForPhoneCall(reason: String) {
        WakeDiagnostics.breadcrumb(this, "phone call active; releasing EDA microphone and wake engines")
        retryJob?.cancel()
        retryJob = null
        dinlemeAktif = false
        try { speechRecognizer?.stopListening(); speechRecognizer?.cancel(); speechRecognizer?.destroy() } catch (_: Exception) {}
        speechRecognizer = null
        try { sherpaWake?.stop() } catch (_: Exception) {}
        try { offlineWake?.stop() } catch (_: Exception) {}
        releaseMicrophoneAudioFocus(reason)
        bildirimGuncelle("Telefon görüşmesi — EDA mikrofonu kapalı")
    }

    private fun startConfirmedCall(target: PhoneSystemCommands.CallTarget) {
        if (ContextCompat.checkSelfPermission(this, android.Manifest.permission.CALL_PHONE) != PackageManager.PERMISSION_GRANTED) {
            pendingCallTarget = null
            konus("Doğrudan arama izni henüz verilmemiş. EDA ayarlarından Telefon iznini açıp tekrar dene.") { baslatDinleme() }
            return
        }
        try {
            waitingForCallToEnd = true
            callWasOffhook = false
            pauseEdaForPhoneCall("Arama başlatılıyor")
            val intent = Intent(Intent.ACTION_CALL, Uri.fromParts("tel", target.number, null))
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            startActivity(intent)
            WakeDiagnostics.breadcrumb(this, "ACTION_CALL launched for confirmed contact")
        } catch (e: SecurityException) {
            waitingForCallToEnd = false
            konus("Arama izni reddedildi. Telefon iznini açıp tekrar dene.") { baslatDinleme() }
        } catch (e: Exception) {
            waitingForCallToEnd = false
            konus("Arama başlatılamadı. Telefon uygulamasını ve arama iznini kontrol et.") { baslatDinleme() }
        }
    }

    private fun metniIsle(metin: String?) {
        if (mod == Mod.UYKU) {
            if (WakeWordDetector.uyandiMi(metin)) {
                mod = Mod.AKTIF
                sonMod = "AKTIF"; Settings.sonMod = "AKTIF"
                bildirimGuncelle(getString(com.deniz.eda.R.string.notif_active))
                konus("Buradayım ${Settings.kullaniciAdi}! Dinliyorum.") { baslatDinleme() }
            } else {
                baslatDinleme()
            }
            return
        }

        // Voice-confirmed contact calling is handled locally, never sent to an AI provider.
        if (pendingCallTarget != null) {
            val normalized = metin.orEmpty().lowercase(Locale.ROOT)
                .replace('ı','i').replace('ş','s').replace('ğ','g').replace('ü','u').replace('ö','o').replace('ç','c')
            val target = pendingCallTarget
            pendingCallTarget = null
            if (listOf("evet", "onayliyorum", "tamam", "ara").any { normalized == it || normalized.startsWith("$it ") }) {
                if (target != null) {
                    konus("${target.name} aranıyor.") { startConfirmedCall(target) }
                } else {
                    konus("Arama iptal edildi.") { baslatDinleme() }
                }
            } else {
                konus("Tamam, aramayı iptal ettim.") { baslatDinleme() }
            }
            return
        }

        if (PhoneSystemCommands.isCallContactRequest(metin.orEmpty())) {
            try {
                val target = PhoneSystemCommands.findCallTarget(this, metin.orEmpty())
                if (target == null) {
                    konus("Bu kişiyi rehberde bulamadım ya da Kişiler izni yok. Rehberdeki kayıtlı adını kontrol et.") { baslatDinleme() }
                } else if (ContextCompat.checkSelfPermission(this, android.Manifest.permission.CALL_PHONE) != PackageManager.PERMISSION_GRANTED) {
                    konus("${target.name} kişisini buldum. Arama izni gerekli; EDA ayarlarından Telefon iznini verip tekrar söyle.") { baslatDinleme() }
                } else {
                    pendingCallTarget = target
                    konus("${target.name} aranacak. Onaylıyor musun? Evet ya da hayır de.") { baslatDinleme() }
                }
            } catch (e: SecurityException) {
                konus("Kişiler izni gerekli. EDA için Kişiler iznini açıp tekrar dene.") { baslatDinleme() }
            } catch (e: Exception) {
                konus("Kişi araması hazırlanamadı. Rehber ve izinleri kontrol et.") { baslatDinleme() }
            }
            return
        }

        // --- AKTIF MOD ---
        if (kapatOnayBekleniyor) {
            kapatOnayBekleniyor = false
            val onaylandi = metin != null && listOf("evet", "eminim", "tamam", "kapat")
                .any { it in metin.lowercase(Locale.getDefault()) }
            if (onaylandi) {
                konus("Görüşmek üzere ${Settings.kullaniciAdi}.") { stopSelf() }
            } else {
                konus("Tamam, kapatmıyorum ${Settings.kullaniciAdi}.") { baslatDinleme() }
            }
            return
        }

        if (metin.isNullOrBlank()) {
            baslatDinleme()
            return
        }

        // CommandProcessor.isle askida kalabilir (AI/hava durumu/konum agdan
        // cekiyor) - bu yuzden coroutine icinde cagiriyoruz, dinleme donguyu
        // bloklamiyor.
        val baslangicZaman = System.currentTimeMillis()
        android.util.Log.i("EdaService", "metniIsle başladı; karakter sayısı=" + (metin?.length ?: 0))
        serviceScope.launch {
            android.util.Log.i("EdaService", "CommandProcessor çağrılıyor")
            val sonuc = try {
                // Ses döngüsünü tek bir takılan AI/komut isteğinin sonsuza dek
                // kilitlemesini önle. Uyku ve dinleme zamanlamasına dokunmaz.
                withContext(Dispatchers.IO) {
                    withTimeout(60_000L) {
                        // Phone actions use the same EDA wake-word/voice loop and run
                        // locally through Accessibility; ordinary requests keep their old route.
                        val phoneResult = PhoneTaskRouter.tryHandle(this@EdaForegroundService, metin)
                        if (phoneResult != null) KomutSonucu.Cevap(phoneResult)
                        else CommandProcessor.isle(this@EdaForegroundService, metin)
                    }
                }.also {
                    android.util.Log.i("EdaService", "CommandProcessor tamamlandı: " + (System.currentTimeMillis() - baslangicZaman) + "ms")
                }
            } catch (e: TimeoutCancellationException) {
                android.util.Log.e("EdaService", "Command processing timed out after 25s; voice loop will continue", e)
                KomutSonucu.Cevap("Yanıt biraz gecikti ${Settings.kullaniciAdi}. Tekrar deneyelim.")
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                android.util.Log.e("EdaService", "Command processing failed; keep voice loop alive", e)
                KomutSonucu.Cevap("Bir an sorun yaşadım ${Settings.kullaniciAdi}. Tekrar söyler misin?")
            }

            // ═══ ثبت لاگ در فایل (بدون Room DB) ═══
            try {
                val cevapMetni = (sonuc as? KomutSonucu.Cevap)?.metin ?: ""
                val kaynakAdi = if (com.deniz.eda.ai.AiRouter.lastProvider.isNotBlank())
                    com.deniz.eda.ai.AiRouter.lastProvider
                else "komut"
                com.deniz.eda.utils.EdaLog.ekle(
                    context = this@EdaForegroundService,
                    kullanici = metin,
                    eda = cevapMetni,
                    kaynak = kaynakAdi,
                    sleep = false
                )
                android.util.Log.d("EdaSvc", "log kaydedildi: $metin")
            } catch (e: Exception) {
                android.util.Log.e("EdaSvc", "log kaydetme hatasi: ${e.message}")
            }

            // ═══ پردازش نتیجه ═══
            android.util.Log.i("EdaService", "Sonuç işleniyor; yanıt süresi=" + (System.currentTimeMillis() - baslangicZaman) + "ms")
            when (sonuc) {
                is KomutSonucu.Cevap -> konus(sonuc.metin) {
                    if (tesekkurKomutu(metin)) {
                        // Teşekkür komutu: konuşma bittikten sonra tam uykuya geç; mikrofonu kapat.
                        mod = Mod.UYKU
                        sonMod = "UYKU"; Settings.sonMod = "UYKU"
                        Settings.derinUyku = true
                        dinlemeAktif = false
                        retryJob?.cancel()
                        retryJob = null
                        try {
                            speechRecognizer?.stopListening()
                            speechRecognizer?.cancel()
                            speechRecognizer?.destroy()
                        } catch (_: Exception) {}
                        speechRecognizer = null
                        releaseMicrophoneAudioFocus("teşekkür komutu — Vosk bekleme")
                        if (Settings.sherpaWakeEnabled || Settings.voskWakeEnabled) startWakeEngine()
                        bildirimGuncelle("💤 Uyku — Eda kelimesi bekleniyor")
                        android.util.Log.i("EdaService", "Teşekkür komutu: Google STT kapandı, Vosk beklemede")
                    } else {
                        baslatDinleme()
                    }
                }
                KomutSonucu.UykuyaDon -> {
                    mod = Mod.UYKU
                    sonMod = "UYKU"; Settings.sonMod = "UYKU"
                    Settings.derinUyku = true
                    dinlemeAktif = false
                    retryJob?.cancel()
                    retryJob = null
                    try { speechRecognizer?.cancel(); speechRecognizer?.destroy() } catch (_: Exception) {}
                    speechRecognizer = null
                    bildirimGuncelle("💤 Uyku — Eda kelimesi bekleniyor")
                    konus("Uyku moduna geçiyorum, ${Settings.kullaniciAdi}.") {
                        if (Settings.sherpaWakeEnabled || Settings.voskWakeEnabled) startWakeEngine()
                        bildirimGuncelle("💤 Uyku — Eda kelimesi bekleniyor")
                    }
                }
                KomutSonucu.KapatOnayIste -> {
                    kapatOnayBekleniyor = true
                    konus("Kapatmak istediğine emin misin ${Settings.kullaniciAdi}?") { baslatDinleme() }
                }
                KomutSonucu.Kapat -> konus("Görüşmek üzere ${Settings.kullaniciAdi}.") { stopSelf() }
                is KomutSonucu.GuvenlikModuDegisti -> {
                    if (sonuc.aktif) securityMode.baslat() else securityMode.durdur()
                    konus(
                        if (sonuc.aktif) "Güvenlik modu açıldı ${Settings.kullaniciAdi}."
                        else "Güvenlik modu kapatıldı ${Settings.kullaniciAdi}."
                    ) { baslatDinleme() }
                }
                is KomutSonucu.GeciciUyku -> {
                    val sureMs = sonuc.sureMs
                    val sureDakika = sureMs / 60000.0
                    android.util.Log.i("EdaService", "⏱ Geçici uyku: ${sureMs}ms")
                    mod = Mod.UYKU
                    sonMod = "UYKU"; Settings.sonMod = "UYKU"
                    dinlemeAktif = false
                    try {
                        speechRecognizer?.stopListening()
                        speechRecognizer?.cancel()
                    } catch (e: Exception) {}
                    bildirimGuncelle("💤 Geçici uyku — ${"%.1f".format(sureDakika)} dk")
                    konus(sonuc.mesaj) {
                        // بعد از مدت مشخص، خودکار بیدار شو
                        serviceScope.launch {
                            kotlinx.coroutines.delay(sureMs)
                            android.util.Log.i("EdaService", "⏰ Geçici uyku bitti, geri dönüyorum")
                            mod = Mod.AKTIF
                            sonMod = "AKTIF"; Settings.sonMod = "AKTIF"
                            bildirimGuncelle(getString(com.deniz.eda.R.string.notif_active))
                            konus("Geri döndüm, ${Settings.kullaniciAdi}, dinliyorum.") {
                                baslatDinleme()
                            }
                        }
                    }
                }
                is KomutSonucu.ArabaModuDegisti -> {
                    konus(
                        if (sonuc.aktif) "Araba modu açıldı ${Settings.kullaniciAdi}."
                        else "Araba modu kapatıldı ${Settings.kullaniciAdi}."
                    ) { baslatDinleme() }
                }
            }
        }
    }

    private fun bildirimGuncelle(metin: String) {
        val nm = getSystemService(NOTIFICATION_SERVICE) as android.app.NotificationManager
        nm.notify(NotificationHelper.NOTIF_ID, NotificationHelper.bildirimOlustur(this, metin))
    }

    // --- TTS ---
    // TTS için metni temizle — ğ harfini TTS yanlış okuyor
    private fun ttsTemizle(metin: String): String {
        // Google TTS ترکی خودش ğ را درست می‌خواند
        // پس تغییر نده
        return metin
    }

    // تست: متن را در لاگ چاپ کن
    private fun ttsTest(metin: String) {
        android.util.Log.i("EDA-TTS", "TTS metin: $metin")
    }

    /**
     * Serializes spoken announcements. Battery notices take priority over clock
     * announcements, so if both are due together the battery is spoken first.
     * Listening is resumed after the complete queue, not between announcements.
     */
    private fun speakAnnouncement(text: String) {
        if (text.isBlank()) return
        if (!ttsHazir) {
            // Keep the first pending announcement and let later requests queue
            // once TextToSpeech has initialized.
            if (pendingAnnouncementText.isNullOrBlank()) pendingAnnouncementText = text
            else enqueueAnnouncement(text)
            return
        }
        enqueueAnnouncement(text)
        playNextAnnouncement()
    }

    private fun enqueueAnnouncement(text: String) {
        if (text.isBlank()) return
        // Put battery messages before clock announcements when they collide.
        val isBattery = text.startsWith("Pil yüzde") ||
            text.startsWith("Dikkat! Pil") || text.startsWith("Acil! Pil")
        val index = if (isBattery) {
            announcementQueue.indexOfFirst { it.startsWith("Saat ") }.let {
                if (it >= 0) it else announcementQueue.size
            }
        } else {
            announcementQueue.size
        }
        announcementQueue.add(index, text)
        android.util.Log.i("EDA-Announcements", "Queued: $text; queueSize=${announcementQueue.size}")
    }

    private fun playNextAnnouncement() {
        if (!ttsHazir || announcementSpeaking) return
        if (announcementQueue.isEmpty()) return
        val text = announcementQueue.removeAt(0)
        announcementSpeaking = true
        val shouldResumeListening = mod == Mod.AKTIF && !Settings.derinUyku
        if (dinlemeAktif) {
            try {
                speechRecognizer?.cancel()
            } catch (e: Exception) {
                android.util.Log.w("EDA-Announcements", "Could not pause recognizer: ${e.message}")
            }
            dinlemeAktif = false
        }
        konus(text) {
            announcementSpeaking = false
            if (announcementQueue.isNotEmpty()) {
                playNextAnnouncement()
            } else if (shouldResumeListening && mod == Mod.AKTIF && !Settings.derinUyku) {
                serviceScope.launch {
                    delay(350L)
                    if (!dinlemeAktif) baslatDinleme()
                }
            }
        }
    }

    private fun konus(metin: String, tamamlaninca: (() -> Unit)? = null) {
        // Aktif modda mikrofon komut beklerken EDA sesli cikis yapmaz.
        // Pil/hatirlatma anonslari da dahil tum TTS burada sessizce atlanir.
        if (mod == Mod.AKTIF && dinlemeAktif) {
            android.util.Log.i("EDA-TTS", "TTS atlandi: aktif mikrofon komut bekliyor; metin=$metin")
            return
        }
        val id = "eda_${System.currentTimeMillis()}"
        val temizMetin = ttsTemizle(metin)
        // TTS callbacks and the watchdog can race; an atomic guard ensures the
        // listener is restarted exactly once even when callbacks arrive late.
        val completionUsed = java.util.concurrent.atomic.AtomicBoolean(false)
        fun finishOnce(source: String) {
            if (!completionUsed.compareAndSet(false, true)) return
            android.util.Log.i("EDA-TTS", "utterance completion source=$source id=$id")
            tamamlaninca?.invoke()
        }
        tts.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
            override fun onStart(utteranceId: String?) {}
            override fun onDone(utteranceId: String?) {
                if (utteranceId == id) serviceScope.launch(Dispatchers.Main) { finishOnce("onDone") }
            }
            @Deprecated("Deprecated in Java")
            override fun onError(utteranceId: String?) {
                if (utteranceId == id) serviceScope.launch(Dispatchers.Main) { finishOnce("onError") }
            }
            override fun onStop(utteranceId: String?, interrupted: Boolean) {
                if (utteranceId == id) serviceScope.launch(Dispatchers.Main) { finishOnce("onStop") }
            }
        })
        val params = Bundle()
        android.util.Log.i("EDA-TTS", "TTS metin: $temizMetin")
        val speakResult = tts.speak(temizMetin, TextToSpeech.QUEUE_FLUSH, params, id)
        if (speakResult == TextToSpeech.ERROR) {
            android.util.Log.e("EDA-TTS", "TTS speak() failed; restarting listener")
            serviceScope.launch(Dispatchers.Main) { finishOnce("speak-error") }
        } else if (tamamlaninca != null) {
            // Some TTS engines never send onDone/onError. Recover the voice loop
            // if this utterance is still outstanding; do not alter sleep timing.
            serviceScope.launch {
                delay(30_000L)
                if (!completionUsed.get()) {
                    android.util.Log.e("EDA-TTS", "TTS callback timeout; recovering listener")
                    finishOnce("watchdog")
                }
            }
        }
    }

    override fun onDestroy() {
        try {
            val tm = getSystemService(Context.TELEPHONY_SERVICE) as TelephonyManager
            phoneStateListener?.let { tm.listen(it, PhoneStateListener.LISTEN_NONE) }
        } catch (_: Exception) {}
        stopSelectedMicCapture("servis kapandı")
        releaseMicrophoneAudioFocus("servis kapandı")
        wakeWatchdogJob?.cancel()
        releaseWakeLock("service destroyed")
        try {
            panelServer?.stop()
            android.util.Log.i("EDA-Panel", "PanelServer durduruldu")
        } catch (e: Exception) {}
        sonMod = "KAPALI"; Settings.sonMod = "KAPALI"
        pilJob?.cancel()
        hatirlatmaJob?.cancel()
        securityMode.durdur()
        retryJob?.cancel()
        serviceScope.cancel()
        speechRecognizer?.destroy()
        sherpaWake?.release()
        sherpaWake = null
        offlineWake?.release()
        offlineWake = null
        if (ttsHazir) tts.shutdown()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null
}
