package com.deniz.edahealthbridge

import androidx.health.connect.client.HealthConnectClient
import androidx.health.connect.client.records.*
import androidx.health.connect.client.request.ReadRecordsRequest
import androidx.health.connect.client.time.TimeRangeFilter
import org.json.JSONObject
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.temporal.ChronoUnit

class HealthSnapshotReader(private val client: HealthConnectClient) {
    suspend fun read(): JSONObject {
        val now = Instant.now()
        val zone = ZoneId.systemDefault()
        val dayStart = LocalDate.now(zone).atStartOfDay(zone).toInstant()
        val recentStart = now.minus(24, ChronoUnit.HOURS)
        val metrics = JSONObject()

        val hr = client.readRecords(ReadRecordsRequest(
            recordType = HeartRateRecord::class,
            timeRangeFilter = TimeRangeFilter.between(recentStart, now),
            pageSize = 1000
        )).records.flatMap { it.samples }.maxByOrNull { it.time }
        if (hr != null) {
            metrics.put("heart_rate_bpm", hr.beatsPerMinute)
            metrics.put("heart_rate_context", "unknown")
        }

        val resting = client.readRecords(ReadRecordsRequest(
            recordType = RestingHeartRateRecord::class,
            timeRangeFilter = TimeRangeFilter.between(recentStart, now),
            pageSize = 100
        )).records.maxByOrNull { it.time }
        if (resting != null) metrics.put("resting_hr_bpm", resting.beatsPerMinute)

        val oxygen = client.readRecords(ReadRecordsRequest(
            recordType = OxygenSaturationRecord::class,
            timeRangeFilter = TimeRangeFilter.between(recentStart, now),
            pageSize = 100
        )).records.maxByOrNull { it.time }
        if (oxygen != null) metrics.put("spo2_percent", oxygen.percentage.value)

        val stepRecords = client.readRecords(ReadRecordsRequest(
            recordType = StepsRecord::class,
            timeRangeFilter = TimeRangeFilter.between(dayStart, now),
            pageSize = 1000
        )).records
        if (stepRecords.isNotEmpty()) metrics.put("steps_today", stepRecords.sumOf { it.count })

        val sleepRecords = client.readRecords(ReadRecordsRequest(
            recordType = SleepSessionRecord::class,
            timeRangeFilter = TimeRangeFilter.between(now.minus(36, ChronoUnit.HOURS), now),
            pageSize = 100
        )).records
        val sleepStart = LocalDate.now(zone).minusDays(1).atTime(18, 0).atZone(zone).toInstant()
        val sleepEnd = LocalDate.now(zone).atTime(12, 0).atZone(zone).toInstant()
        val sleepSeconds = sleepRecords.filter {
            it.startTime.isBefore(sleepEnd) && it.endTime.isAfter(sleepStart)
        }.sumOf {
            val start = if (it.startTime.isBefore(sleepStart)) sleepStart else it.startTime
            val end = if (it.endTime.isAfter(sleepEnd)) sleepEnd else it.endTime
            ChronoUnit.SECONDS.between(start, end).coerceAtLeast(0)
        }
        if (sleepSeconds > 0) metrics.put("sleep_hours_last_night", sleepSeconds / 3600.0)

        return JSONObject()
            .put("source", "Health Connect")
            .put("sample_time", now.toString())
            .put("generated_at", now.toString())
            .put("metrics", metrics)
    }
}
