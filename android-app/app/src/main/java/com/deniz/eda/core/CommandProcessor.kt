package com.deniz.eda.core

import com.deniz.eda.utils.SystemTools
import android.content.Context
import com.deniz.eda.ai.AiRouter
import com.deniz.eda.data.DiaryStore
import com.deniz.eda.data.LearningStore
import com.deniz.eda.data.MemoryStore
import com.deniz.eda.data.ReminderStore
import com.deniz.eda.health.HealthConnectManager
import com.deniz.eda.utils.BatteryUtils
import com.deniz.eda.utils.PhoneSystemCommands
import com.deniz.eda.utils.CurrencyUtils
import com.deniz.eda.utils.ExtraCommands
import com.deniz.eda.utils.FlashlightUtils
import com.deniz.eda.utils.JalaliCalendar
import com.deniz.eda.utils.LocationUtils
import com.deniz.eda.utils.SmsUtils
import com.deniz.eda.utils.WeatherUtils
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import kotlin.math.asin
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt
import kotlinx.coroutines.runBlocking
import com.deniz.eda.utils.DigitUtils

sealed class KomutSonucu {
    data class Cevap(val metin: String) : KomutSonucu()
    object UykuyaDon : KomutSonucu()
    object KapatOnayIste : KomutSonucu()
    object Kapat : KomutSonucu()
    data class GuvenlikModuDegisti(val aktif: Boolean) : KomutSonucu()
    data class ArabaModuDegisti(val aktif: Boolean) : KomutSonucu()
    data class GeciciUyku(val sureMs: Long, val mesaj: String) : KomutSonucu()
}

object CommandProcessor {

    // ═══ Health Connect Manager (Zepp Life → Google Fit) ═══
    private var healthManager: HealthConnectManager? = null
    
    // Cache — HealthMonitorService به‌روز می‌کنه
    private var cachedHeartRate: Int? = null
    private var cachedSleepHours: Double? = null
    private var cachedSteps: Long? = null
    
    fun updateCache(hr: Int?, sleep: Double?, steps: Long?) {
        cachedHeartRate = hr
        cachedSleepHours = sleep
        cachedSteps = steps
    }

    fun initHealth(context: Context) {
        if (healthManager == null) {
            healthManager = HealthConnectManager(context.applicationContext)
        }
    }

    // Ev koordinatlari (kullanici kendi koordinatlarini buraya yazabilir)
    private const val EV_LAT = 38.052686
    private const val EV_LON = 46.232105

    private fun v(m: String, vararg k: String) = FuzzyMatcher.herhangiBiri(m, *k)

    // Critical intents such as location must not use fuzzy single-word matching:
    // Turkish "konuş" (talk) can be misheard as "konum" (location).
    // Avoid triggering location when speech recognition confuses "konuş" with "konum".
    private fun hasExplicitLocationQuestion(m: String): Boolean {
        val normalized = m.lowercase(Locale.ROOT)
            .replace(Regex("[^a-zçğıöşü\\s]"), " ")
            .replace(Regex("\\s+"), " ")
            .trim()
        val conversational = listOf("konuş", "konus", "benimle konuş", "benimle konus",
            "yorgun", "hissediyorum", "çalıştım", "calistim", "çalışmaktan",
            "calismaktan", "benimle sohbet", "sohbet et")
        if (conversational.any { normalized.contains(it) }) return false
        val explicitQuestions = listOf("neredeyim", "nerdeyim", "konumum nerede",
            "konumum neresi", "şu an neredeyim", "su an neredeyim",
            "bulunduğum yer neresi", "bulundugum yer neresi",
            "konumumu göster", "konumumu goster")
        return explicitQuestions.any { phrase ->
            Regex("(^|\\s)" + Regex.escape(phrase) + "($|\\s)").containsMatchIn(normalized)
        }
    }

    private fun hasExactIntent(m: String, vararg phrases: String): Boolean {
        val normalized = m.lowercase(Locale.ROOT)
            .replace(Regex("[^a-zçğıöşü\\s]"), " ")
            .replace(Regex("\\s+"), " ")
            .trim()
        return phrases.any { phrase ->
            val p = phrase.lowercase(Locale.ROOT).trim()
            Regex("(^|\\s)" + Regex.escape(p) + "($|\\s)").containsMatchIn(normalized)
        }
    }

    // Saat ve dakikayi sozcuklere cevir (TTS "14:30" okuyamadigi icin)
    private fun saatToKelime(saat: Int): String = when (saat) {
        0 -> "gece yarısı on iki"
        1 -> "bir"
        2 -> "iki"
        3 -> "üç"
        4 -> "dört"
        5 -> "beş"
        6 -> "altı"
        7 -> "yedi"
        8 -> "sekiz"
        9 -> "dokuz"
        10 -> "on"
        11 -> "on bir"
        12 -> "on iki"
        13 -> "bir"
        14 -> "iki"
        15 -> "üç"
        16 -> "dört"
        17 -> "beş"
        18 -> "altı"
        19 -> "yedi"
        20 -> "sekiz"
        21 -> "dokuz"
        22 -> "on"
        23 -> "on bir"
        else -> saat.toString()
    }

    private fun dakikaToKelime(dakika: Int): String = when (dakika) {
        0 -> ""
        15 -> "çeyrek geçiyor"
        30 -> "buçuk"
        45 -> "çeyrek var"
        else -> "$dakika geçiyor"
    }


    // ═══ یادگیری خودکار از جملات ═══
    private val kelimeSayaci = mutableMapOf<String, Int>()

    private fun otomatikOgren(context: Context, metin: String) {
        val m = metin.lowercase().trim()
        val yasakli = setOf(
            "ne", "kim", "nerede", "nasıl", "nasil", "neden", "niçin", "nicin",
            "mi", "mı", "mu", "mü", "misin", "misiniz", "mısın", "musun",
            "var", "yok", "değil", "degil"
        )
        val adKaliplari = listOf("benim adım", "benim adim", "adım", "adim", "ismim", "benim ismim")
        for (kalip in adKaliplari) {
            if (m.startsWith("$kalip ")) {
                val ad = m.removePrefix("$kalip ").trim()
                if (ad.isBlank()) return
                if (ad in yasakli) return
                if (ad.length !in 2..30) return
                if (ad.contains(" ")) return
                if (ad.endsWith("mi") || ad.endsWith("mı") || ad.endsWith("mu") || ad.endsWith("mü")) return
                if (ad.contains("misin") || ad.contains("mısın") || ad.contains("musun") ||
                    ad.contains("ne") || ad.contains("kim") || ad.contains("nerede")) return
                Settings.kullaniciAdi = ad
                android.util.Log.d("CommandProcessor", "Ad ogrenildi: $ad")
                return
            }
        }
    }

    private fun tekrarKontrol(context: Context, metin: String) {
        val m = metin.lowercase()
        m.split(Regex("\\s+")).forEach { kelime ->
            val temiz = kelime.trim().replace(Regex("[^a-zçğıöşü]"), "")
            if (temiz.length in 4..20) {
                val sayi = (kelimeSayaci[temiz] ?: 0) + 1
                kelimeSayaci[temiz] = sayi
                if (sayi == 3) {
                    MemoryStore.ekle(context, temiz, "kelime")
                    android.util.Log.d("CommandProcessor", "Kelime ogrenildi: $temiz")
                }
            }
        }
    }

    private fun kokBul(metin: String): String? {
        val m = metin.lowercase().trim()
        val kaliplar = listOf(
            "internet", "ollama", "groq", "pollinations", "pil", "batarya",
            "hava", "saat", "tarih", "sistem", "mod", "ai", "gemma"
        )
        for (k in kaliplar) {
            if (k in m) return k
        }
        return null
    }

    private suspend fun yenidenKontrol(context: Context, hitap: String): KomutSonucu {
        val sonSoru = MemoryStore.sonKategori(context, "son_soru") ?: return KomutSonucu.Cevap("Ne kontrol edeyim $hitap?")
        val eskiCevap = MemoryStore.sonKategori(context, "son_cevap") ?: ""
        val kok = kokBul(sonSoru) ?: return KomutSonucu.Cevap("Ne kontrol edeyim $hitap?")

        val yeniCevap = when (kok) {
            "internet" -> if (SystemTools.checkInternet(context)) "Internet var" else "Internet yok"
            "ollama" -> SystemTools.runTool("CHECK_OLLAMA", context)
            "groq" -> SystemTools.runTool("CHECK_GROQ", context)
            "pollinations" -> SystemTools.runTool("CHECK_POLLINATIONS", context)
            "pil", "batarya" -> SystemTools.runTool("GET_BATTERY", context)
            "mod" -> SystemTools.runTool("GET_MODE", context)
            "ai", "gemma" -> SystemTools.runTool("GET_AI", context)
            else -> SystemTools.runTool("FULL_CHECK", context)
        }

        MemoryStore.ekle(context, yeniCevap, "son_cevap")

        return if (yeniCevap != eskiCevap && eskiCevap.isNotBlank()) {
            KomutSonucu.Cevap("Önceki cevabım yanlıştı $hitap, özür dilerim. Şimdi tekrar kontrol ettim: $yeniCevap")
        } else {
            KomutSonucu.Cevap("Tekrar kontrol ettim $hitap: $yeniCevap")
        }
    }

    suspend fun isle(context: Context, metinHam: String): KomutSonucu {
        // Always initialize Health Connect before matching health-related voice commands.
        // Otherwise the commands can report "not initialized" even when Android permissions are granted.
        initHealth(context)
        val hitap = Settings.kullaniciAdi
        var metin = metinHam.lowercase(Locale.getDefault()).trim()

        // Keep a pending SMS until the user explicitly confirms or cancels.
        if (SmsUtils.pending() != null) {
            val answer = metin.replace(Regex("[^a-zçğıöşü\\s]"), " ").replace(Regex("\\s+"), " ").trim()
            if (answer in setOf("evet", "evet gönder", "evet gonder", "onaylıyorum", "onayliyorum", "gönder", "gonder")) {
                return KomutSonucu.Cevap(SmsUtils.confirmPending(context))
            }
            if (answer in setOf("hayır", "hayir", "iptal", "vazgeç", "vazgec", "gönderme", "gonderme")) {
                SmsUtils.cancelPending()
                return KomutSonucu.Cevap("Tamam, mesajı göndermedim.")
            }
            return KomutSonucu.Cevap("Mesaj gönderilmeyi bekliyor. Göndermek için evet, iptal etmek için hayır de.")
        }

        // If the SMS parser asked for the saved contact name, bind the next utterance to that request.
        val waitingMessage = SmsUtils.takePendingRecipientMessage()
        if (waitingMessage != null) {
            val spokenName = metin.replace(Regex("[^a-zçğıöşü\\s]"), " ").replace(Regex("\\s+"), " ").trim()
            if (spokenName in setOf("iptal", "hayır", "hayir", "vazgeç", "vazgec")) {
                return KomutSonucu.Cevap("Tamam, mesajı iptal ettim; hiçbir SMS gönderilmedi.")
            }
            val callTarget = PhoneSystemCommands.findCallTarget(context, spokenName)
            val contact = callTarget?.let { it.name to it.number } ?: SmsUtils.kisiBul(context, spokenName)
            if (contact == null) {
                SmsUtils.setPendingRecipientMessage(waitingMessage)
                return KomutSonucu.Cevap("Rehberde '$spokenName' için tek bir numara bulamadım. Kayıtlı adı daha net söyle veya mesajı iptal et.")
            }
            SmsUtils.setPending(contact.first, contact.second, waitingMessage)
            return KomutSonucu.Cevap("Rehberde ${contact.first} bulundu. Mesaj: '$waitingMessage'. Göndereyim mi? Evet veya hayır de.")
        }

        // Kibar kapanış: "teşekkür" komutu kısa yanıt verir; servis TTS bitince uykuya geçer.
        val tesekkurMetni = metin
            .replace(Regex("[^a-zçğıöşü\\s]"), " ")
            .replace(Regex("\\s+"), " ")
            .trim()
        if (tesekkurMetni in setOf(
                "teşekkür", "tesekkur", "teşekkürler", "tesekkurler",
                "teşekkür ederim", "tesekkur ederim", "çok teşekkür ederim",
                "cok tesekkur ederim", "sağ ol", "sag ol", "sağol", "sagol"
            )) {
            return KomutSonucu.Cevap("Rica ederim $hitap. İyi dinlen, şimdi uykuya geçiyorum.")
        }

        // Direct phone controls must run before learning/fuzzy matching or cloud AI.
        PhoneSystemCommands.handle(context, metinHam)?.let { return KomutSonucu.Cevap(it) }

        // حافظه فقط برای اطلاعاتی است که کاربر عمداً می‌خواهد نگه داریم.
        // گفت‌وگوی عادی و تکرار کلمات نباید به حافظهٔ ماندگار تبدیل شود.
        otomatikOgren(context, metinHam)

        // ═══ خود-تصحیح: دوباره بررسی کن (قبل از ذخیره son_soru) ═══
        val mt = metin.replace(Regex("[^a-zçğıöşü\\s]"), " ").replace(Regex("\\s+"), " ").trim()
        if ((mt.contains("tekrar") && mt.contains("kontrol")) ||
            (mt.contains("yeniden") && mt.contains("kontrol")) ||
            (mt.contains("tekrar") && mt.contains("bak")) ||
            (mt.contains("yeniden") && mt.contains("bak")) ||
            (mt.contains("daha") && mt.contains("kontrol"))) {
            return yenidenKontrol(context, hitap)
        }

        // ═══ حالا son_soru را ذخیره کن ═══
        MemoryStore.ekle(context, metinHam, "son_soru")

        // ═══ حافظه: یادت باشه X ═══
        for (onEk in listOf("yadet ", "yadında ", "hatırla ", "hatirla ", "unutma ", "not al ")) {
            if (metin.startsWith(onEk)) {
                val icerik = metin.removePrefix(onEk).trim()
                if (icerik.isNotBlank()) {
                    MemoryStore.ekle(context, icerik, "not")
                    return KomutSonucu.Cevap("Tamam $hitap, unutmam.")
                }
            }
        }

        // ═══ حافظه: چه یادت هست؟ ═══
        if (v(metin, "ne hatırlıyorsun", "ne hatirliyorsun", "hafızanda ne var", "hafizanda ne var", "neler biliyorsun", "neler hatırlıyorsun")) {
            return KomutSonucu.Cevap(MemoryStore.goster(context))
        }

        // ═══ حافظه: پاک کن ═══
        if (v(metin, "hafızayı sil", "hafizayi sil", "hafızayı temizle", "hafizayi temizle", "hafızayı sıfırla", "hafizayi sifirla", "hafızayı unut")) {
            MemoryStore.clear(context)
            return KomutSonucu.Cevap("Hafızam temizlendi $hitap.")
        }

        // Conversation history is separate from saved personal memory and has its own explicit clear command.
        if (v(metin, "sohbet geçmişini sil", "sohbet gecmisini sil", "konuşma geçmişini sil", "konusma gecmisini sil")) {
            com.deniz.eda.ai.ConversationHistoryStore.clear(context)
            return KomutSonucu.Cevap("Son sohbet geçmişini bu cihazdan sildim $hitap.")
        }

        // ═══ Bixby-benzeri doğrudan telefon komutları (AI/internet gerekmez) ═══
        val acmaIstegi = v(metin, "aç", "ac", "açsana", "acsana", "başlat", "baslat", "çalıştır", "calistir", "göster", "goster")
        if (acmaIstegi) {
            val uygulama = when {
                v(metin, "youtube", "yutub") -> "youtube"
                v(metin, "chrome", "krom", "tarayıcı", "tarayici", "browser") -> "chrome"
                v(metin, "whatsapp", "واتساپ") -> "whatsapp"
                v(metin, "telegram", "تلگرام") -> "telegram"
                v(metin, "haritalar", "maps", "google maps", "نقشه") -> "maps"
                v(metin, "kamera", "camera", "دوربین") -> "camera"
                v(metin, "telefon", "arama ekranı", "arama ekrani") -> "phone"
                v(metin, "mesajlar", "mesaj uygulaması", "mesaj uygulamasi") -> "messages"
                else -> null
            }
            if (uygulama != null) {
                return KomutSonucu.Cevap(SystemTools.runTool("OPEN_APP", context, uygulama))
            }
        }
        if (v(metin, "wifi ayar", "wi-fi ayar", "wifi panel", "wi-fi panel")) {
            return KomutSonucu.Cevap(SystemTools.runTool("OPEN_WIFI_SETTINGS", context))
        }
        if (v(metin, "ses ayar", "ses düzeyi", "ses duzeyi", "sound settings")) {
            return KomutSonucu.Cevap(SystemTools.runTool("OPEN_SOUND_SETTINGS", context))
        }
        if (v(metin, "ekran ayar", "parlaklık ayar", "parlaklik ayar", "display settings")) {
            return KomutSonucu.Cevap(SystemTools.runTool("OPEN_DISPLAY_SETTINGS", context))
        }

        LearningStore.bul(context, metin)?.let { ogrenilen -> metin = ogrenilen }

        // ═══ Benim adım / ismim — AffectionResponses'tan ONCE ═══
        // "benim adım ne" → soru
        if (v(metin, "benim adım ne", "benim adim ne", "benim ismim ne",
              "adım ne", "adim ne", "ismim ne", "adım nedir", "adim nedir")) {
            return KomutSonucu.Cevap("Senin adın ${Settings.kullaniciAdi}.")
        }
        // "benim adım X" → kaydet
        for (onEk in listOf("benim adım ", "benim adim ", "benim ismim ", "adım ", "adim ")) {
            if (metin.startsWith(onEk)) {
                val ad = metin.removePrefix(onEk).trim()
                if (ad.isNotBlank() && ad.length in 2..30 && !ad.contains(" ") &&
                    !ad.endsWith("ne") && !ad.endsWith("mi") && !ad.endsWith("mı") &&
                    !ad.endsWith("musun") && !ad.endsWith("mısın")) {
                    Settings.kullaniciAdi = ad
                    val cevap = "Memnun oldum $ad! Artık sana böyle hitap edeceğim."
                    if (Settings.conversationHistoryEnabled) {
                        com.deniz.eda.ai.ConversationHistoryStore.addExchange(context, metinHam, cevap)
                    }
                    return KomutSonucu.Cevap(cevap)
                }
            }
        }

        // ═══ Benim adım / ismim — AffectionResponses'tan ONCE ═══
        if (v(metin, "benim adım ne", "benim adim ne", "benim ismim ne",
              "adım ne", "adim ne", "ismim ne", "adım nedir", "adim nedir")) {
            return KomutSonucu.Cevap("Senin adın ${Settings.kullaniciAdi}.")
        }
        for (onEk in listOf("benim adım ", "benim adim ", "benim ismim ", "adım ", "adim ")) {
            if (metin.startsWith(onEk)) {
                val ad = metin.removePrefix(onEk).trim()
                if (ad.isNotBlank() && ad.length in 2..30 && !ad.contains(" ") &&
                    !ad.endsWith("ne") && !ad.endsWith("mi") && !ad.endsWith("mı") &&
                    !ad.endsWith("musun") && !ad.endsWith("mısın")) {
                    Settings.kullaniciAdi = ad
                    val cevap = "Memnun oldum $ad! Artık sana böyle hitap edeceğim."
                    if (Settings.conversationHistoryEnabled) {
                        com.deniz.eda.ai.ConversationHistoryStore.addExchange(context, metinHam, cevap)
                    }
                    return KomutSonucu.Cevap(cevap)
                }
            }
        }

        // Conversation is handled by the configured AI provider. Do not intercept
        // greetings, feelings, or ordinary sentences with canned affection templates.

        // ═══ Öğret Komutu ═══
        if (metin.startsWith("öğret ") || metin.startsWith("ogret ")) {
            val temiz = metin.removePrefix("öğret ").removePrefix("ogret ")
            val ayirici = if (" komutu " in temiz) " komutu " else if (" komut " in temiz) " komut " else ""
            val parcalar = if (ayirici.isEmpty()) listOf("") else temiz.split(ayirici, limit = 2)
            if (parcalar.size == 2) {
                val kelime = parcalar[0].trim()
                val komut = parcalar[1].trim()
                if (kelime.isNotBlank() && komut.isNotBlank()) {
                    LearningStore.ogren(context, kelime, komut, zorla = true)
                    return KomutSonucu.Cevap("Öğrendim $hitap: \"$kelime\" dediğinde \"$komut\" yapacağım.")
                }
            }
        }

        return when {
            v(metin, "fener", "faner") && v(metin, "kapat", "kapa", "kapt") -> {
                val basarili = FlashlightUtils.kapat(context)
                KomutSonucu.Cevap(if (basarili) "Fener kapatıldı $hitap." else "Fener kapatılamadı $hitap.")
            }
            v(metin, "fener", "faner") -> {
                val basarili = FlashlightUtils.ac(context)
                KomutSonucu.Cevap(if (basarili) "Fener açıldı $hitap." else "Fener açılamadı $hitap.")
            }

            v(metin, "bip", "beep") && v(metin, "kapat", "kapa", "kapt") -> {
                Settings.beepAktif = false
                KomutSonucu.Cevap("Bip sesi kapatıldı $hitap.")
            }
            v(metin, "bip", "beep") && v(metin, "ac", "aç", "ach") -> {
                Settings.beepAktif = true
                KomutSonucu.Cevap("Bip sesi açıldı $hitap.")
            }

            v(metin, "güvenlik", "guvenlik", "guvenlık", "guwenlik") && v(metin, "kapat", "kapa") -> {
                Settings.guvenlikModuAktif = false
                KomutSonucu.GuvenlikModuDegisti(false)
            }
            v(metin, "güvenlik", "guvenlik", "guvenlık", "guwenlik") -> {
                Settings.guvenlikModuAktif = true
                KomutSonucu.GuvenlikModuDegisti(true)
            }

            v(metin, "araba", "arabe") && v(metin, "modu", "mod") && v(metin, "kapat") -> {
                Settings.arabaModuAktif = false
                KomutSonucu.ArabaModuDegisti(false)
            }
            v(metin, "araba", "arabe") && v(metin, "modu", "mod") -> {
                Settings.arabaModuAktif = true
                KomutSonucu.ArabaModuDegisti(true)
            }

            // ═══ HEALTH COMMANDS (Health Connect) ═══

            // Health connection diagnostics: distinguishes missing permission from missing sync data.
            v(metin, "sağlık bağlantısı", "saglik baglantisi", "sağlık verilerini kontrol et",
                "saglik verilerini kontrol et", "bileklik bağlantısı", "bileklik baglantisi",
                "bileklik bağlı mı", "bileklik bagli mi", "sağlık bağlantısını kontrol et") -> {
                val hm = healthManager
                if (hm == null) {
                    KomutSonucu.Cevap("Sağlık servisi hazır değil $hitap. EDA'yı yeniden başlat.")
                } else {
                    KomutSonucu.Cevap(hm.getConnectionDiagnostic())
                }
            }

            // Tek komutla bileklikten okunabilen sağlık özeti.
            v(metin, "kontrol beden", "beden kontrolü", "beden kontrolu",
                "vücudumu kontrol et", "vucudumu kontrol et", "vücut durumum", "vucut durumum",
                "sağlığımı kontrol et", "sagligimi kontrol et", "genel sağlık raporu", "genel saglik raporu") -> {
                val hm = healthManager
                if (hm == null) {
                    KomutSonucu.Cevap("Sağlık servisi hazır değil $hitap. EDA'yı yeniden başlat.")
                } else {
                    val heartSample = hm.getLatestHeartRateSample(1440)
                    val hr = heartSample?.first ?: cachedHeartRate
                    val sleep = hm.getLastNightSleepHours() ?: cachedSleepHours
                    val steps = hm.getTodaySteps().takeIf { it > 0L } ?: cachedSteps
                    val calories = hm.getTodayCaloriesKcal()
                    val distance = hm.getTodayDistanceMeters()
                    val sleepStages = hm.getLastSleepStageSummary()
                    val exercise = hm.getTodayExerciseSummary()
                    if (hr != null) cachedHeartRate = hr
                    if (sleep != null) cachedSleepHours = sleep
                    if (steps != null) cachedSteps = steps
                    val lines = mutableListOf<String>()
                    if (hr != null) {
                        val pulseStatus = when {
                            hr < 60 -> "düşük"
                            hr <= 100 -> "genel dinlenme aralığında"
                            else -> "yüksek"
                        }
                        lines.add("Nabız: $hr atım/dakika, $pulseStatus.")
                        val sampleTime = heartSample?.second
                        if (sampleTime != null) {
                            val formattedTime = java.time.format.DateTimeFormatter.ofPattern("dd.MM HH:mm", Locale.getDefault())
                                .withZone(java.time.ZoneId.systemDefault()).format(sampleTime)
                            lines.add("Nabız kaydının zamanı: $formattedTime. Bu canlı ölçüm garantisi değildir.")
                        } else {
                            lines.add("Nabız kayıt zamanı alınamadı; veri canlı ölçüm olarak kabul edilmemeli.")
                        }
                    } else lines.add("Nabız verisi bulunamadı.")
                    if (sleep != null) {
                        val sleepStatus = when {
                            sleep < 5 -> "çok az"
                            sleep < 7 -> "yetersiz"
                            sleep < 9 -> "iyi"
                            else -> "uzun"
                        }
                        lines.add("Dün gece uyku: ${DigitUtils.formatFloat(sleep)} saat, $sleepStatus.")
                    } else lines.add("Uyku verisi bulunamadı.")
                    if (steps != null) lines.add("Bugünkü adım: $steps.")
                    if (calories != null) lines.add("Bugün yakılan enerji: ${calories.toInt()} kilokalori.")
                    if (distance != null) {
                        val km = distance / 1000.0
                        lines.add("Bugünkü mesafe: ${String.format(Locale.ROOT, "%.2f", km)} kilometre.")
                    } else lines.add("Bugünkü mesafe verisi Health Connect üzerinden alınamadı.")
                    if (sleepStages != null) lines.add(sleepStages)
                    else lines.add("Uyku evrelerinin ayrıntısı Health Connect üzerinden alınamadı.")
                    if (exercise != null) lines.add(exercise)
                    else lines.add("Antrenman kayıtları için Health Connect izni yok veya veri okunamadı.")
                    lines.add("Mi Band 5'in ölçebildiği diğer bilgiler arasında stres ve PAI bulunur; ancak bunlar şu anda Health Connect üzerinden EDA'ya aktarılmıyor. Bu yüzden sayı uydurmuyorum.")
                    lines.add("Mi Band 5'te SpO2/kan oksijeni sensörü yoktur. Kalori, mesafe, uyku evreleri ve antrenman kayıtlarının görünmesi Zepp Life senkronizasyonuna ve Health Connect izinlerine bağlıdır.")
                    KomutSonucu.Cevap("Beden kontrolün $hitap. " + lines.joinToString(" "))
                }
            }

            // ─── ضربان قلب ───
            v(metin, "nabız", "nabiz", "kalp", "kalbim", "kalp atışı", "kalp atışım", "kalp atışım nasıl", "nabzım nasıl", "nabzim nasil", "nabzımı söyle", "nabzimi soyle", "sağlık durumum", "saglik durumum", "sağlığım nasıl", "sagligim nasil", "sağlık verilerim", "bileklik nabız", "bileklik nabiz") -> {
                val hm = healthManager
                if (hm == null) {
                    KomutSonucu.Cevap("Sağlık servisi hazır değil $hitap.")
                } else {
                    // Read Health Connect on demand so voice answers do not depend on
                    // HealthMonitorService having refreshed the cache beforehand.
                    // Only use a timestamped Health Connect sample; never present cached/stale data as current.
                    val sample = hm.getLatestHeartRateSample(1440)
                    if (sample != null) {
                        val hr = sample.first
                        val kayitZamani = sample.second
                        val yasDakika = kotlin.math.max(
                            0L,
                            java.time.Duration.between(kayitZamani, java.time.Instant.now()).toMinutes()
                        )
                        val saatMetni = java.time.format.DateTimeFormatter.ofPattern("HH:mm", Locale.getDefault())
                            .withZone(java.time.ZoneId.systemDefault()).format(kayitZamani)
                        val durum = when {
                            hr < 60 -> "biraz düşük"
                            hr in 60..100 -> "genel dinlenme aralığında"
                            else -> "yüksek"
                        }
                        if (yasDakika <= 30) {
                            cachedHeartRate = hr
                            KomutSonucu.Cevap("Nabzın $hr atım/dakika, $durum görünüyor $hitap. Son kayıt: $saatMetni.")
                        } else {
                            KomutSonucu.Cevap("Health Connect'teki son nabız kaydı $hr atım/dakika. Saat $saatMetni, yaklaşık $yasDakika dakika önce kaydedilmiş; bu güncel veya canlı ölçüm değil $hitap. Yeni veri için bilekliğin Zepp Life üzerinden Health Connect ile eşitlendiğini kontrol et.")
                        }
                    } else {
                        KomutSonucu.Cevap("Son 24 saat içinde Health Connect'te nabız kaydı bulamadım $hitap. Güncel nabız söyleyemem; bilekliğin Zepp Life ile Health Connect'e eşitlendiğini kontrol et.")
                    }
                }
            }

            // ═══ Uyku Mode (قبل از Health — چون fuzzy match) ═══
            (v(metin, "uyku") && v(metin, "modu", "mod", "moduna")) ||
            v(metin, "uygu") ||
            v(metin, "uykuya geç", "uyku moduna geç") -> KomutSonucu.UykuyaDon

            // ─── خواب (فقط اطلاعات خواب) ───
            // نکته: کلمه "uyku" تنها، نمی‌تونه اینجا باشه چون تعارض با "uyku modu" داره
            v(metin, "uykum", "uykum nasıl", "uykum nasil", "uyku nasıldı", "uyku nasildi", "uyudum", "uyku süresi", "kaç saat uyudum", "kaç saat uyudum dün gece", "dün gece kaç saat uyudum", "dün gece ne kadar uyudum", "dün gece uyudum", "uyku durumum", "uyku seviyem", "nasıl uyudum", "nasil uyudum", "uyku kalitem", "uyku kalitesi", "bileklik uyku", "uyku raporum") -> {
                val hm = healthManager
                if (hm == null) {
                    KomutSonucu.Cevap("Sağlık servisi hazır değil $hitap.")
                } else {
                    val sleep = hm.getLastNightSleepHours() ?: cachedSleepHours
                    if (sleep != null) {
                        cachedSleepHours = sleep
                        val durum = when {
                            sleep < 5 -> "çok az, dinlenmen lazım"
                            sleep < 7 -> "yeterli değil"
                            sleep < 9 -> "iyi"
                            else -> "çok iyi"
                        }
                        KomutSonucu.Cevap("Dün gece ${DigitUtils.formatFloat(sleep)} saat uyumuşsun, $durum $hitap.")
                    } else {
                        KomutSonucu.Cevap("Uyku verisi bulamadım $hitap. Bileklik takılı mıydı?")
                    }
                }
            }

            // ─── قدم ───
            v(metin, "adım", "adim", "adımlarım", "adimlarim", "kaç adım") -> {
                val hm = healthManager
                if (hm == null) {
                    KomutSonucu.Cevap("Sağlık servisi hazır değil $hitap.")
                } else {
                    val steps = hm.getTodaySteps().takeIf { it > 0L } ?: cachedSteps ?: 0L
                    cachedSteps = steps
                    val durum = when {
                        steps < 2000 -> "biraz az, biraz yürüyüş yap"
                        steps < 5000 -> "iyi gidiyorsun"
                        steps < 10000 -> "harika"
                        else -> "muhteşem"
                    }
                    KomutSonucu.Cevap("Bugün $steps adım atmışsın, $durum $hitap.")
                }
            }

            // Stress request gives the same combined body check as before, but never fabricates a stress value.
            v(metin, "stres", "stresim", "stres seviyem", "stres seviyem nasıl", "stresim nasıl", "stresli", "gergin", "rahat mıyım", "bileklik stresi", "uyku ve stres") -> {
                val hm = healthManager
                if (hm == null) {
                    KomutSonucu.Cevap("Sağlık servisi hazır değil $hitap. EDA'yı yeniden başlat.")
                } else {
                    val sample = hm.getLatestHeartRateSample(1440)
                    val hr = sample?.first ?: cachedHeartRate
                    val sleep = hm.getLastNightSleepHours() ?: cachedSleepHours
                    val lines = mutableListOf<String>()
                    if (hr != null) {
                        lines.add("Nabız: $hr atım/dakika.")
                        val time = sample?.second?.let {
                            java.time.format.DateTimeFormatter.ofPattern("dd.MM HH:mm", Locale.getDefault())
                                .withZone(java.time.ZoneId.systemDefault()).format(it)
                        }
                        lines.add(if (time != null) "Son nabız kaydı: $time; bu canlı ölçüm garantisi değildir." else "Nabız kayıt zamanı doğrulanamadı.")
                    } else lines.add("Nabız verisi bulunamadı.")
                    if (sleep != null) lines.add("Son uyku kaydı: ${DigitUtils.formatFloat(sleep)} saat.")
                    else lines.add("Uyku verisi bulunamadı.")
                    lines.add("Gerçek stres ölçümü Health Connect üzerinden şu anda erişilemiyor. Stres için sayı tahmin etmiyorum; nabız ve uyku stres ölçümü yerine geçmez.")
                    KomutSonucu.Cevap("Sağlık kontrolün $hitap. " + lines.joinToString(" "))
                }
            }

            v(metin, "hatırlatma", "hatirlatma", "hatırlatmaları") && v(metin, "temizle", "sil", "temis") -> {
                ReminderStore.tumunuTemizle(context)
                KomutSonucu.Cevap("Bütün hatırlatmaları temizledim $hitap.")
            }

            // Önce listeleme: "hatırlatma listesi" yanlışlıkla yeni hatırlatma kurmasın.
            v(metin, "hatırlatma", "hatirlatma", "hatırlatmalarım", "hatirlatmalarim") &&
                v(metin, "listele", "list", "neler", "göster", "goster", "oku", "var") ->
                KomutSonucu.Cevap(ReminderStore.listeMetni(context))
            v(metin, "hatırlat", "hatirlat", "hatırla", "hatirla") -> {
                val saatEslesme = Regex("saat\\s*(\\d{1,2})(?:[:.](\\d{2}))?").find(metin)
                if (saatEslesme != null) {
                    val saat = saatEslesme.groupValues[1].toInt().coerceIn(0, 23)
                    var dakika = saatEslesme.groupValues[2].takeIf { it.isNotBlank() }?.toInt() ?: 0
                    if ("buçuk" in metin || "bucuk" in metin) dakika = 30
                    ReminderStore.ekle(context, metin, saat, dakika)
                    KomutSonucu.Cevap("Saat " + DigitUtils.formatInt(saat) + ":" + DigitUtils.formatInt(dakika) + " için hatırlatma kurdum $hitap.")
                } else {
                    KomutSonucu.Cevap("Kaçta hatırlatmamı istersin $hitap? \"saat 8 hatırlat\" gibi söyleyebilirsin.")
                }
            }
            v(metin, "günlüğe", "gunluge", "günlüğüme", "gunlugume", "günlük", "gunluk") && v(metin, "yaz", "ekle") -> {
                val icerik = when {
                    " yaz " in " $metin " -> metin.substringAfter(" yaz ").trim()
                    " ekle " in " $metin " -> metin.substringAfter(" ekle ").trim()
                    else -> ""
                }
                if (icerik.isBlank()) {
                    KomutSonucu.Cevap("Günlüğe ne yazmamı istersin $hitap?")
                } else {
                    DiaryStore.ekle(context, icerik)
                    KomutSonucu.Cevap("Günlüğe yazdım $hitap.")
                }
            }
            v(metin, "günlüğü", "gunlugu", "günlük", "gunluk") && v(metin, "göster", "goster", "oku") ->
                KomutSonucu.Cevap(DiaryStore.goster(context))

            v(metin, "hafızaya", "hafizaya", "hafıza", "hafiza") && v(metin, "ekle", "al", "not") -> {
                val icerik = metin.substringAfter("ekle").substringAfter("al").substringAfter("not").trim()
                MemoryStore.ekle(context, icerik.ifBlank { metin })
                KomutSonucu.Cevap("Hafızama ekledim $hitap.")
            }
            v(metin, "hafızamda", "hafizamda", "hafızayı", "hafizayi") && v(metin, "ne", "göster", "goster", "var") ->
                KomutSonucu.Cevap(MemoryStore.goster(context))

            v(metin, "mesaj", "mesage", "sms") && v(metin, "gönder", "gonder", "at", "yolla") -> {
                val numara = SmsUtils.numarayiAyikla(metin)
                if (numara != null) {
                    val icerik = metin.replace(numara, "").replace(Regex("\\b(mesaj|sms|gönder|gonder|at|yolla|eda)\\b"), "").trim()
                    if (icerik.isBlank()) KomutSonucu.Cevap("Mesajın içeriğini de söyle.")
                    else {
                        SmsUtils.setPending(numara, numara, icerik)
                        KomutSonucu.Cevap("Şu numaraya $numara şu mesajı göndereceğim: $icerik. Göndereyim mi? Evet veya hayır de.")
                    }
                } else {
                    val match = Regex("^(?:eda[, ]+)?(.+?)\\s+(?:mesaj|sms)\\s+(?:gönder|gonder|at|yolla)\\s+(.+)$").find(metin)
                    if (match == null) {
                        KomutSonucu.Cevap("Kişinin rehberde kayıtlı adını ve mesajı söyle. Örnek: 'anneme mesaj gönder, geliyorum'.")
                    } else {
                        val rawName = match.groupValues[1].trim()
                        val recipient = if (rawName in setOf("anneme", "annem", "anneye", "annemi", "mama", "mamaya")) "anne" else rawName
                        val message = match.groupValues[2].trim().trim(',', '.', ' ')
                        if (!SmsUtils.rehberIzniVarMi(context)) {
                            KomutSonucu.Cevap("Rehber izni kapalı. Android ayarlarından Eda'ya Kişiler izni ver.")
                        } else {
                            // Use the same relationship-alias lookup as the working "Annemi ara" call path.
                            val callTarget = PhoneSystemCommands.findCallTarget(context, rawName)
                            val contact = callTarget?.let { it.name to it.number } ?: SmsUtils.kisiBul(context, recipient)
                            when {
                                contact == null -> {
                                    SmsUtils.setPendingRecipientMessage(message)
                                    KomutSonucu.Cevap("Rehberde '$recipient' için tek bir eşleşme bulamadım. Kişinin rehberdeki kayıtlı adını söyle.")
                                }
                                message.isBlank() -> KomutSonucu.Cevap("Mesajın içeriğini de söyle.")
                                else -> {
                                    SmsUtils.setPending(contact.first, contact.second, message)
                                    KomutSonucu.Cevap("Rehberde ${contact.first} bulundu. Mesaj: '$message'. Göndereyim mi? Evet veya hayır de.")
                                }
                            }
                        }
                    }
                }
            }

            // Konum - aktif konum ister
            hasExplicitLocationQuestion(metin) -> {
                val metinCevap = LocationUtils.konumMetni(context, hitap)
                KomutSonucu.Cevap(metinCevap)
            }

            // Eve mesafe
            v(metin, "mesafe", "eve", "evden") -> {
                val konum = LocationUtils.enDogruKonum(context)
                if (konum == null) {
                    KomutSonucu.Cevap("Konum alınamadı $hitap. GPS açık mı?")
                } else {
                    val dLat = Math.toRadians(EV_LAT - konum.latitude)
                    val dLon = Math.toRadians(EV_LON - konum.longitude)
                    val a = sin(dLat / 2) * sin(dLat / 2) +
                            cos(Math.toRadians(konum.latitude)) *
                            cos(Math.toRadians(EV_LAT)) *
                            sin(dLon / 2) * sin(dLon / 2)
                    val c = 2 * asin(sqrt(a))
                    val mesafe = 6371.0 * c
                    if (mesafe < 1) {
                        KomutSonucu.Cevap("Sadece ${(mesafe * 1000).toInt()} metre kaldı $hitap! Çok yakınsın.")
                    } else {
                        KomutSonucu.Cevap("Yaklaşık ${DigitUtils.formatFloat(mesafe)} kilometre kaldı $hitap.")
                    }
                }
            }

            // Kıyafet soruları önce ele alınır; kullanıcı "hava durumu"ndan sonra "ne giyeyim?" diye sorabilir.
            v(metin, "ne giyeyim", "ne giymeliyim", "hangi kıyafet", "hangi kiyafet", "ne giymek uygun", "mont giyeyim mi", "kalın giyeyim mi", "kalin giyeyim mi", "üşür müyüm", "usur muyum", "şemsiye alayım mı", "semsiye alayim mi") -> {
                val konum = LocationUtils.enDogruKonum(context)
                if (konum == null) {
                    KomutSonucu.Cevap("Kıyafet önermek için konumunu almam lazım $hitap. GPS veya konum izni açık mı?")
                } else {
                    KomutSonucu.Cevap(WeatherUtils.kiyafetOnerisi(konum.latitude, konum.longitude, hitap))
                }
            }

            v(metin, "hava durumu", "hava durumunu söyle", "hava durumunu soyle", "hava nasıl", "hava nasil", "bugün hava", "bugun hava", "hava", "hawa") -> {
                val konum = LocationUtils.enDogruKonum(context)
                if (konum == null) {
                    KomutSonucu.Cevap("Hava durumu için konumunu almam lazım $hitap. GPS açık mı?")
                } else {
                    val gun = when {
                        v(metin, "yarın", "yarin", "yarin hava") -> 1
                        v(metin, "öbür gün", "obur gun", "öbürsü gün") -> 2
                        v(metin, "5 gün", "beş gün", "hafta") -> -1  // Özel: özet
                        else -> 0  // Bugün
                    }
                    val cevap = if (gun == -1) {
                        WeatherUtils.havaDurumuOzet(konum.latitude, konum.longitude, hitap)
                    } else {
                        WeatherUtils.havaDurumuMetni(konum.latitude, konum.longitude, hitap, gun)
                    }
                    KomutSonucu.Cevap(cevap)
                }
            }

            v(metin, "dolar", "altın", "altin", "دلار", "طلا", "سکه", "sekke", "euro", "یورو", "تتر", "usdt", "bitcoin", "بیت", "ethereum", "اتریوم", "fiyat", "قیمت") ->
                KomutSonucu.Cevap(CurrencyUtils.fiyatlariGetir(metin, hitap))


            // Wi-Fi komutu, genel "kapat" eşleşmesinden önce işlenir.
            // Android 10+ üçüncü taraf uygulamaların Wi-Fi'yi sessizce kapatmasına izin vermez;
            // sistem Wi-Fi panelini açıp kullanıcıya kontrolü bırakıyoruz.
            (v(metin, "wifi", "wi-fi") && v(metin, "kapat", "kapa", "aç", "ac", "açsana", "acsana")) -> {
                val acildi = try {
                    val hedef = if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.Q) {
                        android.content.Intent(android.provider.Settings.Panel.ACTION_WIFI)
                    } else {
                        android.content.Intent(android.provider.Settings.ACTION_WIFI_SETTINGS)
                    }
                    hedef.addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
                    context.startActivity(hedef)
                    true
                } catch (e: Exception) {
                    try {
                        context.startActivity(android.content.Intent(android.provider.Settings.ACTION_WIFI_SETTINGS)
                            .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK))
                        true
                    } catch (ignored: Exception) { false }
                }
                KomutSonucu.Cevap(
                    if (acildi) "Wi-Fi ayarlarını açtım. Android, uygulamaların Wi-Fi'yi doğrudan kapatmasına izin vermiyor; buradan kapatabilirsin $hitap."
                    else "Wi-Fi ayarlarını açamadım $hitap. Telefon ayarlarından Wi-Fi bölümünü açıp kapatabilirsin."
                )
            }

            v(metin, "kapat", "kapa", "kapt") -> KomutSonucu.KapatOnayIste

            // Saat - onceki 12 saatlik soyleyis biçimi korunur
            v(metin, "saat", "sat", "sad") -> {
                val simdi = Calendar.getInstance()
                val saatInt = simdi.get(Calendar.HOUR_OF_DAY)
                val dakikaInt = simdi.get(Calendar.MINUTE)
                val saatKelime = saatToKelime(saatInt)
                val dakikaKelime = dakikaToKelime(dakikaInt)
                val cevap = if (dakikaKelime.isBlank()) {
                    "Saat $saatKelime $hitap."
                } else {
                    "Saat $saatKelime $dakikaKelime $hitap."
                }
                KomutSonucu.Cevap(cevap)
            }

            (v(metin, "tarih", "tarik", "hangi gün", "hangi gun", "bugün ne", "bugun ne") ||
                metin.trim().equals("bugün", ignoreCase = true) ||
                metin.trim().equals("bugun", ignoreCase = true)) -> {
                val (tarih, gunAdi) = JalaliCalendar.bugununSemsiTarihi()
                KomutSonucu.Cevap("Bugün $tarih, $gunAdi $hitap.")
            }

            v(metin, "pil", "pıl", "batarya", "sarj", "şarj") ->
                KomutSonucu.Cevap(BatteryUtils.pilDurumuMetni(context, hitap))

            v(metin, "yardım", "yardim", "ne yapabilirsin") -> KomutSonucu.Cevap(
                "Saat, tarih, pil, fener, hatırlatma, hafıza, günlük, hava durumu, dolar/altın, " +
                        "konum, eve mesafe, mesaj gönderme, güvenlik modu, araba modu ve serbest sohbeti biliyorum $hitap."
            )

            // ═══ 9 دستور جدید (از eda.py Termux) ═══
            
            // 1. Hesapla — "2+3 kaç eder"
            (metin.contains("hesapla") || metin.contains("kaç eder") || metin.contains("kac eder")) -> {
                val ifade = metin
                    .replace("hesapla", "")
                    .replace("kaç eder", "")
                    .replace("kac eder", "")
                    .trim()
                ExtraCommands.hesapla(ifade, hitap)?.let { return KomutSonucu.Cevap(it) }
                KomutSonucu.Cevap("Hesaplayamadım $hitap, ifadeyi anlayamadım.")
            }
            
            // 2. Günün sözü
            v(metin, "günün sözü", "gunun sozu", "bugünün sözü", "bugunun sozu") ->
                KomutSonucu.Cevap(ExtraCommands.gununSozu(hitap))
            
            // 3. Müzik
            v(metin, "müzik", "muzik") && v(metin, "aç", "ac", "başlat", "baslat", "çal", "cal") ->
                KomutSonucu.Cevap(ExtraCommands.muzikBaslat(context, hitap))
            
            v(metin, "müzik", "muzik") && v(metin, "durdur", "duraklat") ->
                KomutSonucu.Cevap(ExtraCommands.muzikDurdur(context, hitap))
            
            v(metin, "müzik", "muzik", "şarkı", "sarki") && v(metin, "sonraki", "atla") ->
                KomutSonucu.Cevap(ExtraCommands.muzikSonraki(context, hitap))
            
            v(metin, "müzik", "muzik", "şarkı", "sarki") && v(metin, "önceki", "onceki") ->
                KomutSonucu.Cevap(ExtraCommands.muzikOnceki(context, hitap))
            
            // 4. Telefonu kilitle
            v(metin, "telefonu kilitle", "ekranı kilitle", "ekrani kilitle") ->
                KomutSonucu.Cevap(ExtraCommands.telefonuKilitle(context, hitap))
            
            // 5. Telefonu bul
            // ═══ Veda mesajı (خداحافظی) ═══
            v(metin, "kapat kendini", "kapan", "kapat şimdi") -> {
                KomutSonucu.Cevap(ExtraCommands.vedaMesaji())
            }
            
            // ═══ 6. Telefonu bul durdur ═══
            v(metin, "sus", "sessiz ol", "sustur", "kes sesini") -> {
                KomutSonucu.Cevap(ExtraCommands.telefonuBulDurdur(hitap))
            }
            v(metin, "telefonu bul", "telefonumu bul", "telefonu ara", "telefonumu ara") ->
                KomutSonucu.Cevap(ExtraCommands.telefonuBul(context, hitap))
            
            // 6. Fotoğraf çek
            v(metin, "fotoğraf çek", "fotograf cek", "foto çek", "foto cek", "kamera aç", "kamera ac") ->
                KomutSonucu.Cevap(ExtraCommands.fotografCek(context, hitap))
            
            // 7. Konum gönder
            v(metin, "konumumu gönder", "konumumu gonder", "konum gönder", "konum gonder") ->
                KomutSonucu.Cevap(ExtraCommands.konumGonder(context, hitap, Settings.guvenlikNumara))
            
            // 8. Ayarları aç
            v(metin, "ayarları aç", "ayarlari ac", "ayarları açsana", "ayarlari acsana") ->
                KomutSonucu.Cevap(ExtraCommands.ayarlariAc(context, hitap))
            
            // 9. Ses motoru
            v(metin, "ses motoru", "ses motorunu", "sesi değiştir", "sesi degistir") ->
                KomutSonucu.Cevap(ExtraCommands.sesMotoruDegistir(context, hitap))
            
            // ═══ حالت‌های اضافی (از eda.py) ═══
            
            // Mod değiştir — sessiz/sohbet/romantik
            (v(metin, "sessiz mod", "sessiz moda")) -> {
                Settings.sessizMod = true
                KomutSonucu.Cevap("Sessiz moda geçtim $hitap.")
            }
            (v(metin, "aktif mod", "aktif moda")) -> {
                Settings.sessizMod = false
                KomutSonucu.Cevap("Aktif moda geçtim $hitap.")
            }
            (v(metin, "sohbet modu", "sohbet moduna")) -> {
                KomutSonucu.Cevap("Sohbet moduna geçtim $hitap.")
            }
            (v(metin, "romantik mod", "romantik moda")) -> {
                KomutSonucu.Cevap("Romantik moda geçtim $hitap.")
            }
            (v(metin, "dinleme modu", "dinleme moduna")) -> {
                KomutSonucu.Cevap("Dinleme moduna geçtim $hitap.")
            }
            v(metin, "mod değiştir", "mod degistir", "modu değiştir", "modu degistir") ->
                KomutSonucu.Cevap("Hangi moda geçmek istersin $hitap? Sessiz, aktif, sohbet, romantik veya dinleme.")
            
            
            // Bip sesi aç/kapat
            v(metin, "bip", "beep") && v(metin, "aç", "ac") -> {
                Settings.beepAktif = true
                KomutSonucu.Cevap("Bip sesi açık $hitap.")
            }
            v(metin, "bip", "beep") && v(metin, "kapat", "kapa") -> {
                Settings.beepAktif = false
                KomutSonucu.Cevap("Bip sesi kapatıldı $hitap.")
            }
            
            // ═══ Beyin (فقط Gemma 2.2 فعاله) ═══
            // هر ترکیبی از "beyin 2" یا "güçlü beyin" → gemma2:2b
            (v(metin, "beyin 2", "beyin2", "güçlü beyin", "guclu beyin", "büyük beyin", "buyuk beyin", "gemma 2", "gemma2", "beyin")) -> {
                Settings.gemmaModel = "gemma2:2b"
                android.util.Log.d("CommandProcessor", "gemmaModel → gemma2:2b (Beyin)")
                KomutSonucu.Cevap("Beyin 2 aktif $hitap. Güçlü ve derin.")
            }
            // Beyin 1 → صرفاً پیام، settings عوض نمی‌شه
            (v(metin, "beyin 1", "beyin1", "hızlı beyin", "hizli beyin", "küçük beyin", "kucuk beyin", "base beyin", "gemma 3")) -> {
                KomutSonucu.Cevap("Beyin 1 (Gemma 3.1) devre dışı $hitap. Sadece Beyin 2 (Gemma 2.2) kullanılıyor.")
            }
            // ═══ Beyin değiştir (سوال) ═══
            v(metin, "beyin değiştir", "beyin degistir", "hangi beyin", "beyin seç") -> {
                KomutSonucu.Cevap("Şu an Beyin 2 (Gemma 2.2) aktif $hitap.")
            }
            
            // ═══ 10. Sistem test ═══
            v(metin, "sistem test", "sistem testi", "test sistem", "sistemi test et", "her şeyi kontrol et") ->
                KomutSonucu.Cevap(ExtraCommands.sistemTest(context, hitap))
            
            // ═══ Uyku Modu ═══
            v(metin, "uyku modu", "uyku moduna", "uyu", "uyku", "uykuya geç", "uykuya gec") -> {
                KomutSonucu.UykuyaDon
            }

            // ═══ Mikrofon Kapat ═══
            v(metin, "mikrofon", "mikrofonu", "mikrofon kapat", "mikrofonu kapat") &&
                v(metin, "kapat", "kapa", "durdur", "sus") -> {
                KomutSonucu.UykuyaDon
            }

            // ═══ Öğrenme Modu Aç/Kapat ═══
            v(metin, "öğrenme modu", "ogrenme modu", "öğrenme modunu", "ogrenme modunu") &&
                v(metin, "aç", "ac", "aktif", "başlat", "baslat") -> {
                Settings.ogrenmeAktif = true
                KomutSonucu.Cevap("Öğrenme modu aktif edildi $hitap.")
            }
            v(metin, "öğrenme modu", "ogrenme modu", "öğrenme modunu", "ogrenme modunu") &&
                v(metin, "kapat", "kapa", "durdur") -> {
                Settings.ogrenmeAktif = false
                KomutSonucu.Cevap("Öğrenme modu kapatıldı $hitap.")
            }

            // ═══ Ne Öğrendin? ═══
            v(metin, "ne öğrendin", "ne ogrendin", "neler öğrendin", "neler ogrendin", "ne biliyorsun") -> {
                val liste = LearningStore.tumOgrendikleri(context)
                if (liste.isEmpty()) {
                    KomutSonucu.Cevap("Henüz bir şey öğrenmedim $hitap.")
                } else {
                    val ilkOn = liste.take(10).joinToString(", ") { "\"${it.first}\" → \"${it.second}\"" }
                    val ekstra = if (liste.size > 10) " ve ${liste.size - 10} tane daha" else ""
                    KomutSonucu.Cevap("Öğrendiklerim $hitap: $ilkOn$ekstra.")
                }
            }

            // ═══ Kullanıcı Adı Kaydet ═══
            v(metin, "benim adım", "benim adim", "ismim", "benim ismim") -> {
                val ad = metin
                    .replace("benim adım", "")
                    .replace("benim adim", "")
                    .replace("ismim", "")
                    .replace("benim", "")
                    .trim()
                if (ad.isBlank()) {
                    KomutSonucu.Cevap("Adını söyler misin $hitap?")
                } else if (ad.length > 30) {
                    KomutSonucu.Cevap("Bu çok uzun bir isim $hitap, kısaltır mısın?")
                } else {
                    Settings.kullaniciAdi = ad
                    val cevap = "Memnun oldum $ad! Artık sana böyle hitap edeceğim."
                    // This turn is handled locally rather than by AiRouter. Keep it in the
                    // same bounded context window so the next conversational turn can refer to it.
                    if (Settings.conversationHistoryEnabled) {
                        com.deniz.eda.ai.ConversationHistoryStore.addExchange(context, metinHam, cevap)
                    }
                    KomutSonucu.Cevap(cevap)
                }
            }

                                    // ═══ استراحت موقت — هر عددی ═══
            (v(metin, "dakika", "dakka", "dk", "saat") &&
                v(metin, "dinlen", "dinle", "uyu", "bekle", "mola", "istirahat", "geçici", "gecici", "kısa", "kisa", "ara")) -> {
                val sayiEslesme = Regex("(\\d+)").find(metin)
                val dakika = if (sayiEslesme != null) {
                    sayiEslesme.groupValues[1].toLongOrNull() ?: 1L
                } else {
                    when {
                        metin.contains("bir") -> 1L
                        metin.contains("iki") -> 2L
                        metin.contains("üç") || metin.contains("uc") -> 3L
                        metin.contains("dört") || metin.contains("dort") -> 4L
                        metin.contains("beş") || metin.contains("bes") -> 5L
                        metin.contains("altı") || metin.contains("alti") -> 6L
                        metin.contains("yedi") -> 7L
                        metin.contains("sekiz") -> 8L
                        metin.contains("dokuz") -> 9L
                        metin.contains("on") -> 10L
                        metin.contains("yirmi") -> 20L
                        metin.contains("otuz") -> 30L
                        metin.contains("kırk") || metin.contains("kirk") -> 40L
                        metin.contains("elli") -> 50L
                        metin.contains("altmış") || metin.contains("altmis") -> 60L
                        else -> 1L
                    }
                }
                val sureMs = dakika * 60 * 1000
                KomutSonucu.GeciciUyku(sureMs, "$dakika dakika dinleniyorum $hitap.")
            }
            v(metin, "geçici uyku", "gecici uyku", "kısa uyku", "kisa uyku", "biraz uyu", "dinlen") -> {
                KomutSonucu.GeciciUyku(60_000L, "Kısa bir mola veriyorum $hitap.")
            }

                        // ═══ Sistem Araclari — ONCE OLLAMA ═══
            
            // 1. Ollama — once kontrol et (cunku "baglanti" da olabilir)
            (metin.contains("ollama") || metin.contains("kollama") || metin.contains("olama") ||
             metin.contains("gemma") || metin.contains("beyin")) -> {
                KomutSonucu.Cevap(SystemTools.runTool("CHECK_OLLAMA", context))
            }
            
            // 2. Internet
            (metin.contains("internet") || metin.contains("wifi") || metin.contains("online")) -> {
                val varMi = SystemTools.checkInternet(context)
                KomutSonucu.Cevap(if (varMi) "Internet var" else "Internet yok")
            }
            
            // 3. Pil
            (metin.contains("pil") || metin.contains("sarj") || metin.contains("şarj") ||
             metin.contains("batarya")) -> {
                KomutSonucu.Cevap(SystemTools.runTool("GET_BATTERY", context))
            }
            
            // 4. Groq
            (metin.contains("groq") || metin.contains("grok")) -> {
                KomutSonucu.Cevap(SystemTools.runTool("CHECK_GROQ", context))
            }
            
            // 5. AI
            (metin.contains("hangi ai") || metin.contains("hangi model") ||
             metin.contains("ai ne") || metin.contains("model ne")) -> {
                KomutSonucu.Cevap(SystemTools.runTool("GET_AI", context))
            }
            
            // 6. Sistem test
            (metin.contains("sistem test") || metin.contains("sistemi kontrol")) -> {
                KomutSonucu.Cevap(SystemTools.runTool("FULL_CHECK", context))
            }

else -> {
                // Basit sosyal ifadeler ağ sağlayıcısına bağlı kalmasın.
                // Böylece bağlantı kesilince selamlaşma ve destek isteği de çalışır.
                val sosyal = java.text.Normalizer.normalize(metin.lowercase(Locale.ROOT), java.text.Normalizer.Form.NFD)
                    .replace(Regex("\\p{M}+"), "")
                    .replace('ı', 'i')
                    .replace(Regex("[^a-z\\s]"), " ")
                    .replace(Regex("\\s+"), " ")
                    .trim()
                when {
                    sosyal in setOf("merhaba", "selam", "eda merhaba", "hey eda", "gunaydin") ->
                        KomutSonucu.Cevap("Merhaba $hitap, buradayım. Nasılsın?")
                    sosyal in setOf("iyi misin", "nasilsin", "ne haber", "iyi misin eda") ->
                        KomutSonucu.Cevap("İyiyim $hitap, buradayım. Sen nasılsın?")
                    sosyal.contains("geri dondum") ->
                        KomutSonucu.Cevap("Hoş geldin $hitap, seni dinliyorum.")
                    listOf("dizim agri", "dizim cok agri", "agriyor", "agrim var", "basim agri",
                        "belim agri", "ayagim agri", "kolum agri", "sancim var", "aci cekiyorum")
                        .any { sosyal.contains(it) } ->
                        KomutSonucu.Cevap("Geçmiş olsun $hitap. Ağrın şiddetliyse, dizinde belirgin şişlik varsa veya yürümekte zorlanıyorsan tıbbi yardım al. Ne zamandır ağrıyor?")
                    listOf("kafam cok bozulmus", "kafam bozuk", "moralim bozuk", "canim sikkin",
                        "halim cok iyi degil", "halim iyi degil", "iyi degilim",
                        "kendimi kotu hissediyorum", "keyfim yok", "uzgunum", "moralim yok")
                        .any { sosyal.contains(it) } ->
                        KomutSonucu.Cevap("Buradayım $hitap, seni dinliyorum. İstersen anlat; bugün seni en çok ne zorladı?")
                    listOf("yoruldum", "yorgunum", "yorgun", "cok calistim", "bitkinim", "tukendim")
                        .any { sosyal.contains(it) } ->
                        KomutSonucu.Cevap("Bugün epey yorulmuşsun $hitap. Biraz soluklanalım; istersen anlat, seni dinliyorum. En çok ne yordu?")
                    else -> {
                        // 1. Online AI dene (Groq / Pollinations)
                        val aiCevap = AiRouter.sor(metinHam, context = context)
                        if (aiCevap != null) {
                            KomutSonucu.Cevap(aiCevap)
                        } else {
                            // Yerel Ollama ve çevrimiçi sağlayıcılar yanıt veremedi.
                            KomutSonucu.Cevap("Şu an cevap veremiyorum $hitap, ama dinliyorum.")
                        }
                    }
                }
            }
        }
    }
}