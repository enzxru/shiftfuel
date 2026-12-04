package com.shiftfuel.app

import android.content.Context
import android.os.Build
import android.util.Log
import androidx.health.connect.client.HealthConnectClient
import androidx.health.connect.client.permission.HealthPermission
import androidx.health.connect.client.records.ExerciseSessionRecord
import androidx.health.connect.client.records.StepsRecord
import androidx.health.connect.client.request.AggregateRequest
import androidx.health.connect.client.request.ReadRecordsRequest
import androidx.health.connect.client.time.TimeRangeFilter
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

/**
 * Foreground read of today's steps and exercise sessions.
 * Does not write nutrition or any other record back to Health Connect.
 */
class ActivityReader(private val context: Context) {

    fun read(date: String?): String {
        return try {
            runBlocking { readDay(date) }
        } catch (ex: SecurityException) {
            Log.w(TAG, "Health Connect permission missing", ex)
            unavailable("permission_needed")
        } catch (ex: Exception) {
            Log.e(TAG, "Health Connect read failed", ex)
            unavailable("not_connected")
        }
    }

    private suspend fun readDay(date: String?): String {
        if (Build.VERSION.SDK_INT < 28) {
            return unavailable("not_connected")
        }
        val status = HealthConnectClient.getSdkStatus(context)
        if (status == HealthConnectClient.SDK_UNAVAILABLE_PROVIDER_UPDATE_REQUIRED) {
            return unavailable("update_required")
        }
        if (status != HealthConnectClient.SDK_AVAILABLE) {
            return unavailable("not_connected")
        }

        val client = HealthConnectClient.getOrCreate(context)
        val granted = client.permissionController.getGrantedPermissions()
        if (!granted.containsAll(permissions())) {
            return unavailable("permission_needed")
        }

        val zone = ZoneId.systemDefault()
        val day = parseDay(date, zone)
        val start = day.atStartOfDay(zone).toInstant()
        val end = day.plusDays(1).atStartOfDay(zone).toInstant()
        val range = TimeRangeFilter.between(start, end)

        val steps = client.aggregate(
            AggregateRequest(
                metrics = setOf(StepsRecord.COUNT_TOTAL),
                timeRangeFilter = range
            )
        )[StepsRecord.COUNT_TOTAL] ?: 0L

        val sessions = client.readRecords(
            ReadRecordsRequest(
                recordType = ExerciseSessionRecord::class,
                timeRangeFilter = range
            )
        ).records
            .sortedBy { it.startTime }
            .take(MAX_SESSIONS)

        val result = JSONObject()
        result.put("available", true)
        result.put("date", day.toString())
        result.put("steps", steps)
        result.put("readAt", CLOCK.format(Instant.now().atZone(zone)))
        val sessionJson = JSONArray()
        for (session in sessions) {
            sessionJson.put(sessionJson(session, zone))
        }
        result.put("sessions", sessionJson)
        return result.toString()
    }

    private fun sessionJson(session: ExerciseSessionRecord, zone: ZoneId): JSONObject {
        val minutes = Duration.between(session.startTime, session.endTime).toMinutes().coerceAtLeast(0)
        val json = JSONObject()
        json.put("type", sessionLabel(session))
        json.put("minutes", minutes)
        json.put("start", CLOCK.format(session.startTime.atZone(zone)))
        json.put("end", CLOCK.format(session.endTime.atZone(zone)))
        return json
    }

    private fun sessionLabel(session: ExerciseSessionRecord): String {
        val title = session.title?.trim().orEmpty()
        if (title.isNotEmpty()) return title
        return when (session.exerciseType) {
            ExerciseSessionRecord.EXERCISE_TYPE_WALKING -> "Walking"
            ExerciseSessionRecord.EXERCISE_TYPE_RUNNING -> "Running"
            ExerciseSessionRecord.EXERCISE_TYPE_RUNNING_TREADMILL -> "Treadmill"
            ExerciseSessionRecord.EXERCISE_TYPE_BIKING -> "Biking"
            ExerciseSessionRecord.EXERCISE_TYPE_BIKING_STATIONARY -> "Stationary bike"
            ExerciseSessionRecord.EXERCISE_TYPE_HIKING -> "Hiking"
            ExerciseSessionRecord.EXERCISE_TYPE_STAIR_CLIMBING -> "Stair climbing"
            ExerciseSessionRecord.EXERCISE_TYPE_ELLIPTICAL -> "Elliptical"
            ExerciseSessionRecord.EXERCISE_TYPE_STRENGTH_TRAINING -> "Strength"
            ExerciseSessionRecord.EXERCISE_TYPE_WEIGHTLIFTING -> "Weightlifting"
            ExerciseSessionRecord.EXERCISE_TYPE_YOGA -> "Yoga"
            ExerciseSessionRecord.EXERCISE_TYPE_HIGH_INTENSITY_INTERVAL_TRAINING -> "Intervals"
            ExerciseSessionRecord.EXERCISE_TYPE_SWIMMING_POOL,
            ExerciseSessionRecord.EXERCISE_TYPE_SWIMMING_OPEN_WATER -> "Swimming"
            else -> "Workout"
        }
    }

    companion object {
        private const val TAG = "ShiftFuel"
        private const val MAX_SESSIONS = 12
        private val CLOCK: DateTimeFormatter =
            DateTimeFormatter.ofPattern("h:mm a", Locale.getDefault())

        @JvmStatic
        fun permissions(): Set<String> = setOf(
            HealthPermission.getReadPermission(StepsRecord::class),
            HealthPermission.getReadPermission(ExerciseSessionRecord::class)
        )

        private fun parseDay(date: String?, zone: ZoneId): LocalDate {
            if (date != null && date.length == 10) {
                try {
                    return LocalDate.parse(date)
                } catch (_: Exception) {
                    // Fall through to today.
                }
            }
            return LocalDate.now(zone)
        }

        private fun unavailable(reason: String): String {
            return JSONObject()
                .put("available", false)
                .put("reason", reason)
                .toString()
        }
    }
}
