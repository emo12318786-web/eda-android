package com.deniz.eda.receiver

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import com.deniz.eda.core.Settings
import java.util.Calendar

/** Keeps the two user-controlled announcements scheduled across device restarts. */
object AnnouncementScheduler {
    const val ACTION_TIME = "com.deniz.eda.ACTION_ANNOUNCE_TIME"
    const val ACTION_WEATHER = "com.deniz.eda.ACTION_ANNOUNCE_TOMORROW_WEATHER"
    const val ACTION_TODAY_WEATHER = "com.deniz.eda.ACTION_ANNOUNCE_TODAY_WEATHER"
    private const val TIME_REQUEST = 5201
    private const val WEATHER_REQUEST = 5202
    private const val TODAY_WEATHER_REQUEST = 5203

    fun refresh(context: Context) {
        Settings.init(context)
        schedule(context, ACTION_TIME, TIME_REQUEST, Settings.halfHourlyClockEnabled)
        schedule(context, ACTION_WEATHER, WEATHER_REQUEST, Settings.tomorrowWeatherEnabled)
        schedule(context, ACTION_TODAY_WEATHER, TODAY_WEATHER_REQUEST, Settings.todayWeatherEnabled)
    }

    fun scheduleNextTime(context: Context) {
        schedule(context, ACTION_TIME, TIME_REQUEST, Settings.halfHourlyClockEnabled)
    }

    fun scheduleNextWeather(context: Context) {
        schedule(context, ACTION_WEATHER, WEATHER_REQUEST, Settings.tomorrowWeatherEnabled)
    }

    fun scheduleNextTodayWeather(context: Context) {
        schedule(context, ACTION_TODAY_WEATHER, TODAY_WEATHER_REQUEST, Settings.todayWeatherEnabled)
    }

    private fun schedule(context: Context, action: String, requestCode: Int, enabled: Boolean) {
        val manager = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager
        val pending = pendingIntent(context, action, requestCode)
        if (!enabled) {
            manager.cancel(pending)
            pending.cancel()
            return
        }

        val now = Calendar.getInstance()
        val next = now.clone() as Calendar
        if (action == ACTION_TIME) {
            next.set(Calendar.SECOND, 0)
            next.set(Calendar.MILLISECOND, 0)
            val minute = now.get(Calendar.MINUTE)
            next.set(Calendar.MINUTE, if (minute < 30) 30 else 0)
            if (minute >= 30) next.add(Calendar.HOUR_OF_DAY, 1)
        } else if (action == ACTION_WEATHER) {
            next.set(Calendar.HOUR_OF_DAY, 22)
            next.set(Calendar.MINUTE, 0)
            next.set(Calendar.SECOND, 0)
            next.set(Calendar.MILLISECOND, 0)
            if (!next.after(now)) next.add(Calendar.DAY_OF_YEAR, 1)
        } else {
            val candidates = listOf(8, 14).map { hour ->
                (now.clone() as Calendar).apply {
                    set(Calendar.HOUR_OF_DAY, hour)
                    set(Calendar.MINUTE, 0)
                    set(Calendar.SECOND, 0)
                    set(Calendar.MILLISECOND, 0)
                }
            }
            val upcoming = candidates.firstOrNull { it.after(now) }
            if (upcoming != null) next.timeInMillis = upcoming.timeInMillis
            else {
                next.add(Calendar.DAY_OF_YEAR, 1)
                next.set(Calendar.HOUR_OF_DAY, 8)
                next.set(Calendar.MINUTE, 0)
                next.set(Calendar.SECOND, 0)
                next.set(Calendar.MILLISECOND, 0)
            }
        }

        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                manager.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, next.timeInMillis, pending)
            } else {
                manager.setExact(AlarmManager.RTC_WAKEUP, next.timeInMillis, pending)
            }
        } catch (_: SecurityException) {
            // Android 12+ may withhold exact-alarm access; keep a best-effort alarm instead.
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                manager.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, next.timeInMillis, pending)
            } else {
                manager.set(AlarmManager.RTC_WAKEUP, next.timeInMillis, pending)
            }
        }
    }

    private fun pendingIntent(context: Context, action: String, requestCode: Int): PendingIntent {
        val intent = Intent(context, AnnouncementReceiver::class.java).setAction(action)
        return PendingIntent.getBroadcast(
            context, requestCode, intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }
}
