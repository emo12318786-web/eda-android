package com.deniz.eda.core

import android.content.Context
import android.content.SharedPreferences

/**
 * Ayarlarin merkezi yonetimi. Orijinal Python surumundeki DEFAULT_SETTINGS +
 * ayar_getir()/ayar_degistir() ikilisinin Kotlin karsiligidir.
 *
 * SharedPreferences kullanilir: senkron okuma/yazma, servis dongusu icinde
 * (coroutine gerektirmeden) rahatca cagrilabilir - orijinal json_yükle/json_kaydet
 * ile ayni sadelikte.
 */
object Settings {
    /** Aktif AI sağlayıcısı; tüm ekranlar ve servisler aynı kalıcı ayarı kullanır. */
    var aiProvider: String
        get() = getString("ai_provider", "ollama")
        set(value) = setString("ai_provider", value.lowercase())


    private const val PREFS_NAME = "eda_settings"
    private lateinit var prefs: SharedPreferences

    // --- Varsayilan degerler (DEFAULT_SETTINGS karsiligidir) ---
    const val KULLANICI_ADI_VARSAYILAN = "deniz"
    val WAKE_WORDS_VARSAYILAN = listOf("eda", "e da", "hey eda", "uyan eda")

    fun init(context: Context) {
        if (::prefs.isInitialized) return
        prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    }

    fun getString(key: String, varsayilan: String): String = prefs.getString(key, varsayilan) ?: varsayilan
    fun getBool(key: String, varsayilan: Boolean): Boolean = prefs.getBoolean(key, varsayilan)
    fun getInt(key: String, varsayilan: Int): Int = prefs.getInt(key, varsayilan)
    fun getFloat(key: String, varsayilan: Float): Float = prefs.getFloat(key, varsayilan)
    fun getStringSet(key: String, varsayilan: Set<String>): Set<String> =
        prefs.getStringSet(key, varsayilan) ?: varsayilan

    fun setString(key: String, deger: String) = prefs.edit().putString(key, deger).apply()
    fun setBool(key: String, deger: Boolean) = prefs.edit().putBoolean(key, deger).apply()
    fun setInt(key: String, deger: Int) = prefs.edit().putInt(key, deger).apply()
    fun setFloat(key: String, deger: Float) = prefs.edit().putFloat(key, deger).apply()

    // --- Kisayollar (siklikla kullanilan ayarlar) ---
    var kullaniciAdi: String
        get() = getString("kullanici_adi", KULLANICI_ADI_VARSAYILAN)
        set(v) = setString("kullanici_adi", v)

    var aiSaglayici: String
        get() = aiProvider
        set(v) { aiProvider = v }

    var groqApiKey: String
        get() = getString("groq_api_key", "")
        set(v) = setString("groq_api_key", v)



    var ogrenmeAktif: Boolean
        get() = getBool("ogrenme_aktif", true)
        set(v) = setBool("ogrenme_aktif", v)

    // Uyku modu pil tasarrufu ayarlari (ayni mantik: Termux surumundeki
    // UYKU_BEKLEME_ARALIGI ile ayni amac)
    var uykuBeklemeAraligiMs: Long
        get() = getInt("uyku_bekleme_araligi_ms", 1500).toLong()
        set(v) = setInt("uyku_bekleme_araligi_ms", v.toInt())

    var pilBildirimAraligiDk: Int
        get() = getInt("pil_bildirim_araligi_dk", 15)
        set(v) = setInt("pil_bildirim_araligi_dk", v)

    // Dolar/altin fiyati icin (orn. navasan.tech) - kullanici kendi anahtarini girer.
    var navasanApiKey: String
        get() = getString("navasan_api_key", "")
        set(v) = setString("navasan_api_key", v)

    // Guvenlik numarasi — konum gonderme icin kullanilir
    var guvenlikNumara: String
        get() = getString("guvenlik_numara", "")
        set(v) = setString("guvenlik_numara", v)

    var guvenlikModuAktif: Boolean
        get() = getBool("guvenlik_modu_aktif", false)
        set(v) = setBool("guvenlik_modu_aktif", v)

    var arabaModuAktif: Boolean
        get() = getBool("araba_modu_aktif", false)
        set(v) = setBool("araba_modu_aktif", v)

    // Orijinal script'teki "beep_aktif" ayarinin karsiligi - dinlemeye
    // baslarken kullaniciya duyulur bir sinyal verilip verilmeyecegini tutar.
    // Mod sistemi — eda.py'deki EDA_MODU karsiligi
    var sessizMod: Boolean
        get() = getBool("sessiz_mod", false)
        set(v) = setBool("sessiz_mod", v)

    // حالت خواب — مثل eda.py یا APK فعلی
    // true = خواب عمیق (میکروفون خاموش، فقط pil bildirimi، مصرف ~1%)
    // false = خواب بیدار (میکروفون روشن، با "Eda" بیدار، مصرف ~2-3%)
    var derinUyku: Boolean
        get() = getBool("derin_uyku", false)  // پیش‌فرض: خواب بیدار (مثل APK فعلی)
        set(v) = setBool("derin_uyku", v)

    // Wake engines have independent switches; Vosk remains the optional fallback.
    var sherpaWakeEnabled: Boolean
        get() = getBool("sherpa_wake_enabled", true)
        set(v) = setBool("sherpa_wake_enabled", v)

    var voskWakeEnabled: Boolean
        get() = getBool("vosk_wake_enabled", true)
        set(v) = setBool("vosk_wake_enabled", v)

    // English single-word or short phrase wake trigger (for example "eda" or "hey eda").
    var wakeWord: String
        get() = getString("wake_word", "eda").trim().lowercase(java.util.Locale.ROOT).ifBlank { "eda" }
        set(v) = setString("wake_word", v.trim().lowercase(java.util.Locale.ROOT).ifBlank { "eda" })

    // ═══ Battery Notifier (سرویس جدا) ═══
    var batteryNotifierAktif: Boolean
        get() = getBool("battery_notifier_aktif", true)
        set(v) = setBool("battery_notifier_aktif", v)

    var pilDusukEsik: Int
        get() = getInt("pil_dusuk_esik", 30)
        set(v) = setInt("pil_dusuk_esik", v)

    var pilKritikEsik: Int
        get() = getInt("pil_kritik_esik", 15)
        set(v) = setInt("pil_kritik_esik", v)

    var pilDusukUyariAktif: Boolean
        get() = getBool("pil_dusuk_uyari_aktif", true)
        set(v) = setBool("pil_dusuk_uyari_aktif", v)

    var pilKritikUyariAktif: Boolean
        get() = getBool("pil_kritik_uyari_aktif", true)
        set(v) = setBool("pil_kritik_uyari_aktif", v)

    // ═══ Son mod (PanelServer için kalıcı) ═══
    var sonMod: String
        get() = getString("son_mod", "KAPALI")
        set(v) = setString("son_mod", v)

    var gemmaModel: String
        get() = getString("gemma_model", "gemma3:1b")
        set(v) = setString("gemma_model", v)

    var pilBildirimAktif: Boolean
        get() = getBool("pil_bildirim_aktif", true)
        set(v) = setBool("pil_bildirim_aktif", v)

    var beepAktif: Boolean
        get() = getBool("beep_aktif", false)
        set(v) = setBool("beep_aktif", v)

    var smsAnnouncementEnabled: Boolean
        get() = getBool("sms_announcement_enabled", true)
        set(v) = setBool("sms_announcement_enabled", v)

    var smsTranslationEnabled: Boolean
        get() = getBool("sms_translation_enabled", true)
        set(v) = setBool("sms_translation_enabled", v)

    var incomingCallAnnouncementEnabled: Boolean
        get() = getBool("incoming_call_announcement_enabled", true)
        set(v) = setBool("incoming_call_announcement_enabled", v)

    // Sesli saat duyurusu: her yarım saatte bir.
    var halfHourlyClockEnabled: Boolean
        get() = getBool("half_hourly_clock_enabled", true)
        set(v) = setBool("half_hourly_clock_enabled", v)

    // Her akşam 22:00'de ertesi günün hava tahmini ve kıyafet önerisi.
    var tomorrowWeatherEnabled: Boolean
        get() = getBool("tomorrow_weather_enabled", true)
        set(v) = setBool("tomorrow_weather_enabled", v)

    // Weather announcement for today at 08:00 and 14:00.
    var todayWeatherEnabled: Boolean
        get() = getBool("today_weather_enabled", true)
        set(v) = setBool("today_weather_enabled", v)

    var conversationHistoryEnabled: Boolean
        get() = getBool("conversation_history_enabled", true)
        set(v) = setBool("conversation_history_enabled", v)

    /** Stable preference key: device type + product name; Android device IDs can change after reconnect. */
    var preferredMicKey: String
        get() = getString("preferred_mic_key", "auto")
        set(v) = setString("preferred_mic_key", v)

    var currentMicStatus: String
        get() = getString("current_mic_status", "Henüz ölçülmedi")
        set(v) = setString("current_mic_status", v)
}
