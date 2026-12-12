package com.shiftfuel.app

import android.content.Context
import android.os.Build
import android.util.Log
import androidx.health.connect.client.HealthConnectClient
import androidx.health.connect.client.aggregate.AggregateMetric
import androidx.health.connect.client.permission.HealthPermission
import androidx.health.connect.client.records.ActiveCaloriesBurnedRecord
import androidx.health.connect.client.records.BloodGlucoseRecord
import androidx.health.connect.client.records.BloodPressureRecord
import androidx.health.connect.client.records.BodyFatRecord
import androidx.health.connect.client.records.BodyTemperatureRecord
import androidx.health.connect.client.records.DistanceRecord
import androidx.health.connect.client.records.ExerciseSessionRecord
import androidx.health.connect.client.records.FloorsClimbedRecord
import androidx.health.connect.client.records.HeartRateRecord
import androidx.health.connect.client.records.HeightRecord
import androidx.health.connect.client.records.HydrationRecord
import androidx.health.connect.client.records.OxygenSaturationRecord
import androidx.health.connect.client.records.Record
import androidx.health.connect.client.records.RespiratoryRateRecord
import androidx.health.connect.client.records.RestingHeartRateRecord
import androidx.health.connect.client.records.SleepSessionRecord
import androidx.health.connect.client.records.StepsRecord
import androidx.health.connect.client.records.TotalCaloriesBurnedRecord
import androidx.health.connect.client.records.WeightRecord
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
import kotlin.math.roundToInt
import kotlin.reflect.KClass

/**
 * Foreground read of the Health Connect types Samsung Health can share without
 * partner approval. Does not write nutrition or any other record.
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
        if (KINDS.none { HealthPermission.getReadPermission(it.type) in granted }) {
            return unavailable("permission_needed")
        }

        val zone = ZoneId.systemDefault()
        val day = parseDay(date, zone)
        val start = day.atStartOfDay(zone).toInstant()
        val end = day.plusDays(1).atStartOfDay(zone).toInstant()
        val today = TimeRangeFilter.between(start, end)
        val now = Instant.now()

        fun allowed(type: KClass<out Record>): Boolean {
            return HealthPermission.getReadPermission(type) in granted
        }

        val metrics = JSONArray()
        val quiet = JSONArray()
        val recorded = JSONObject()
        var steps: Long? = null

        if (allowed(StepsRecord::class)) {
            val count = aggregate(client, StepsRecord.COUNT_TOTAL, today, "steps")
            if (count != null) recorded.put("steps", count)
            steps = count ?: 0L
            metrics.put(metric("Steps", integer(steps), dayWord(day, zone)))
        }
        if (allowed(DistanceRecord::class)) {
            val distance = aggregate(client, DistanceRecord.DISTANCE_TOTAL, today, "distance")
            if (distance != null) recorded.put("distance_m", distance.inMeters)
            val meters = distance?.inMeters ?: 0.0
            metrics.put(
                metric(
                    "Distance",
                    String.format(Locale.getDefault(), "%.2f mi", distance?.inMiles ?: 0.0),
                    String.format(Locale.getDefault(), "%.2f km", meters / 1000.0)
                )
            )
        }
        if (allowed(FloorsClimbedRecord::class)) {
            val floors = aggregate(client, FloorsClimbedRecord.FLOORS_CLIMBED_TOTAL, today, "floors")
            if (floors != null) recorded.put("floors", floors)
            metrics.put(metric("Floors", floorsLabel(floors ?: 0.0), dayWord(day, zone)))
        }
        if (allowed(ActiveCaloriesBurnedRecord::class)) {
            val energy = aggregate(client, ActiveCaloriesBurnedRecord.ACTIVE_CALORIES_TOTAL, today, "active calories")
            if (energy != null) recorded.put("active_kcal", energy.inKilocalories.roundToInt())
            val kcal = energy?.inKilocalories?.roundToInt() ?: 0
            metrics.put(metric("Active calories", integer(kcal.toLong()) + " kcal", "Activity burn, not the meal budget"))
        }
        if (allowed(TotalCaloriesBurnedRecord::class)) {
            val energy = aggregate(client, TotalCaloriesBurnedRecord.ENERGY_TOTAL, today, "total calories")
            if (energy != null) recorded.put("total_kcal", energy.inKilocalories.roundToInt())
            val kcal = energy?.inKilocalories?.roundToInt() ?: 0
            if (kcal > 0) {
                metrics.put(metric("Total calories burned", integer(kcal.toLong()) + " kcal", "From Health Connect, not the meal budget"))
            }
        }
        if (allowed(HydrationRecord::class)) {
            val volume = aggregate(client, HydrationRecord.VOLUME_TOTAL, today, "hydration")
            if (volume != null) recorded.put("hydration_ml", volume.inMilliliters)
            val ml = volume?.inMilliliters ?: 0.0
            metrics.put(
                metric(
                    "Hydration",
                    String.format(Locale.getDefault(), "%.0f fl oz", volume?.inFluidOuncesUs ?: 0.0),
                    String.format(Locale.getDefault(), "%.0f ml", ml)
                )
            )
        }
        if (allowed(HeartRateRecord::class)) {
            val avg = aggregate(client, HeartRateRecord.BPM_AVG, today, "heart rate")
            val min = aggregate(client, HeartRateRecord.BPM_MIN, today, "heart rate min")
            val max = aggregate(client, HeartRateRecord.BPM_MAX, today, "heart rate max")
            if (avg != null) {
                val note = if (min != null && max != null && min != max) {
                    "$min–$max bpm · ${dayWord(day, zone)}"
                } else {
                    dayWord(day, zone)
                }
                metrics.put(metric("Heart rate", "$avg bpm", note))
            } else {
                quiet.put("Heart rate")
            }
        }
        if (allowed(RestingHeartRateRecord::class)) {
            val resting = latest(client, RestingHeartRateRecord::class, start, end, "resting heart rate")
            if (resting != null) {
                metrics.put(metric("Resting heart rate", "${resting.beatsPerMinute} bpm", whenLabel(resting.time, zone, day)))
            } else {
                quiet.put("Resting heart rate")
            }
        }
        if (allowed(SleepSessionRecord::class)) {
            val sessions = readSleep(client, today)
            if (sessions.isEmpty()) {
                quiet.put("Sleep")
            } else {
                for (session in sessions) {
                    val asleep = asleepMinutes(session)
                    val span = CLOCK.format(session.startTime.atZone(zone)) + " – " + CLOCK.format(session.endTime.atZone(zone))
                    metrics.put(metric("Sleep", hoursMinutes(asleep), span))
                }
            }
        }
        addLatest(metrics, quiet, "Weight", allowed(WeightRecord::class)) {
            val record = latest(client, WeightRecord::class, start, end, "weight")
            record?.let {
                metric(
                    "Weight",
                    String.format(Locale.getDefault(), "%.1f lb", it.weight.inPounds),
                    String.format(Locale.getDefault(), "%.1f kg · %s", it.weight.inKilograms, whenLabel(it.time, zone, day))
                )
            }
        }
        addLatest(metrics, quiet, "Height", allowed(HeightRecord::class)) {
            val record = latest(client, HeightRecord::class, start, end, "height")
            record?.let { heightMetric(it, zone, day) }
        }
        addLatest(metrics, quiet, "Body fat", allowed(BodyFatRecord::class)) {
            val record = latest(client, BodyFatRecord::class, start, end, "body fat")
            record?.let {
                metric("Body fat", String.format(Locale.getDefault(), "%.1f%%", it.percentage.value), whenLabel(it.time, zone, day))
            }
        }
        addLatest(metrics, quiet, "Oxygen", allowed(OxygenSaturationRecord::class)) {
            val record = latest(client, OxygenSaturationRecord::class, start, end, "oxygen")
            record?.let {
                metric("Oxygen", String.format(Locale.getDefault(), "%.0f%%", it.percentage.value), whenLabel(it.time, zone, day))
            }
        }
        addLatest(metrics, quiet, "Blood pressure", allowed(BloodPressureRecord::class)) {
            val record = latest(client, BloodPressureRecord::class, start, end, "blood pressure")
            record?.let {
                metric(
                    "Blood pressure",
                    "${it.systolic.inMillimetersOfMercury.roundToInt()}/${it.diastolic.inMillimetersOfMercury.roundToInt()}",
                    whenLabel(it.time, zone, day)
                )
            }
        }
        addLatest(metrics, quiet, "Blood glucose", allowed(BloodGlucoseRecord::class)) {
            val record = latest(client, BloodGlucoseRecord::class, start, end, "blood glucose")
            record?.let {
                metric(
                    "Blood glucose",
                    "${it.level.inMilligramsPerDeciliter.roundToInt()} mg/dL",
                    whenLabel(it.time, zone, day)
                )
            }
        }
        addLatest(metrics, quiet, "Temperature", allowed(BodyTemperatureRecord::class)) {
            val record = latest(client, BodyTemperatureRecord::class, start, end, "temperature")
            record?.let {
                metric(
                    "Temperature",
                    String.format(Locale.getDefault(), "%.1f°F", it.temperature.inFahrenheit),
                    whenLabel(it.time, zone, day)
                )
            }
        }
        addLatest(metrics, quiet, "Respiratory rate", allowed(RespiratoryRateRecord::class)) {
            val record = latest(client, RespiratoryRateRecord::class, start, end, "respiratory rate")
            record?.let {
                metric(
                    "Respiratory rate",
                    String.format(Locale.getDefault(), "%.0f / min", it.rate),
                    whenLabel(it.time, zone, day)
                )
            }
        }

        val sessions = if (allowed(ExerciseSessionRecord::class)) readExercise(client, today, zone) else JSONArray()
        if (sessions.length() > 0) recorded.put("workouts", sessions)
        if (recorded.length() > 0) recorded.put("read_at", CLOCK.format(now.atZone(zone)))
        val missing = JSONArray()
        for (kind in KINDS) {
            if (HealthPermission.getReadPermission(kind.type) !in granted) {
                missing.put(kind.label)
            }
        }

        val result = JSONObject()
        result.put("available", true)
        result.put("date", day.toString())
        result.put("readAt", CLOCK.format(now.atZone(zone)))
        if (steps != null) result.put("steps", steps)
        result.put("recorded", recorded)
        result.put("metrics", metrics)
        result.put("quiet", quiet)
        result.put("missing", missing)
        result.put("sessions", sessions)
        return result.toString()
    }

    private suspend fun <T : Any> safe(label: String, block: suspend () -> T?): T? {
        return try {
            block()
        } catch (ex: Exception) {
            Log.w(TAG, "Health Connect skipped $label", ex)
            null
        }
    }

    private suspend fun readExercise(
        client: HealthConnectClient,
        today: TimeRangeFilter,
        zone: ZoneId,
    ): JSONArray {
        val records = safe("exercise") {
            client.readRecords(
                ReadRecordsRequest(
                    recordType = ExerciseSessionRecord::class,
                    timeRangeFilter = today,
                    ascendingOrder = true,
                    pageSize = 20,
                )
            ).records.sortedBy { it.startTime }.take(MAX_SESSIONS)
        } ?: emptyList()
        val json = JSONArray()
        for (session in records) {
            val minutes = Duration.between(session.startTime, session.endTime).toMinutes().coerceAtLeast(0)
            val item = JSONObject()
            item.put("type", sessionLabel(session))
            item.put("minutes", minutes)
            item.put("start", CLOCK.format(session.startTime.atZone(zone)))
            item.put("end", CLOCK.format(session.endTime.atZone(zone)))
            json.put(item)
        }
        return json
    }

    private suspend fun readSleep(client: HealthConnectClient, range: TimeRangeFilter): List<SleepSessionRecord> {
        return safe("sleep") {
            client.readRecords(
                ReadRecordsRequest(
                    recordType = SleepSessionRecord::class,
                    timeRangeFilter = range,
                    ascendingOrder = false,
                    pageSize = 8,
                )
            ).records.sortedByDescending { it.endTime }.take(3)
        } ?: emptyList()
    }

    private suspend fun <T : Any> aggregate(
        client: HealthConnectClient,
        metric: AggregateMetric<T>,
        range: TimeRangeFilter,
        label: String,
    ): T? {
        return safe(label) {
            client.aggregate(AggregateRequest(metrics = setOf(metric), timeRangeFilter = range))[metric]
        }
    }

    private suspend fun <T : Record> latest(
        client: HealthConnectClient,
        type: KClass<T>,
        start: Instant,
        end: Instant,
        label: String,
    ): T? {
        return safe(label) {
            client.readRecords(
                ReadRecordsRequest(
                    recordType = type,
                    timeRangeFilter = TimeRangeFilter.between(start, end),
                    ascendingOrder = false,
                    pageSize = 1,
                )
            ).records.firstOrNull()
        }
    }

    private suspend fun addLatest(
        metrics: JSONArray,
        quiet: JSONArray,
        label: String,
        allowed: Boolean,
        read: suspend () -> JSONObject?,
    ) {
        if (!allowed) return
        val row = read()
        if (row == null) quiet.put(label) else metrics.put(row)
    }

    private fun heightMetric(record: HeightRecord, zone: ZoneId, day: LocalDate): JSONObject {
        var inches = record.height.inInches.roundToInt()
        val feet = inches / 12
        inches %= 12
        return metric(
            "Height",
            "$feet ft $inches in",
            String.format(Locale.getDefault(), "%.0f cm · %s", record.height.inMeters * 100.0, whenLabel(record.time, zone, day))
        )
    }

    private fun asleepMinutes(session: SleepSessionRecord): Long {
        if (session.stages.isEmpty()) {
            return Duration.between(session.startTime, session.endTime).toMinutes().coerceAtLeast(0)
        }
        var asleep = 0L
        for (stage in session.stages) {
            if (stage.stage == SleepSessionRecord.STAGE_TYPE_AWAKE ||
                stage.stage == SleepSessionRecord.STAGE_TYPE_AWAKE_IN_BED ||
                stage.stage == SleepSessionRecord.STAGE_TYPE_OUT_OF_BED
            ) {
                continue
            }
            asleep += Duration.between(stage.startTime, stage.endTime).toMinutes().coerceAtLeast(0)
        }
        return asleep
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
        private val DAY: DateTimeFormatter =
            DateTimeFormatter.ofPattern("MMM d", Locale.getDefault())

        private data class Kind(val label: String, val type: KClass<out Record>)

        private val KINDS = listOf(
            Kind("Steps", StepsRecord::class),
            Kind("Distance", DistanceRecord::class),
            Kind("Floors", FloorsClimbedRecord::class),
            Kind("Active calories", ActiveCaloriesBurnedRecord::class),
            Kind("Total calories burned", TotalCaloriesBurnedRecord::class),
            Kind("Exercise", ExerciseSessionRecord::class),
            Kind("Heart rate", HeartRateRecord::class),
            Kind("Resting heart rate", RestingHeartRateRecord::class),
            Kind("Sleep", SleepSessionRecord::class),
            Kind("Weight", WeightRecord::class),
            Kind("Height", HeightRecord::class),
            Kind("Body fat", BodyFatRecord::class),
            Kind("Oxygen", OxygenSaturationRecord::class),
            Kind("Blood pressure", BloodPressureRecord::class),
            Kind("Blood glucose", BloodGlucoseRecord::class),
            Kind("Temperature", BodyTemperatureRecord::class),
            Kind("Hydration", HydrationRecord::class),
            Kind("Respiratory rate", RespiratoryRateRecord::class),
        )

        @JvmStatic
        fun permissions(): Set<String> = KINDS.map { HealthPermission.getReadPermission(it.type) }.toSet()

        private fun parseDay(date: String?, zone: ZoneId): LocalDate {
            val today = LocalDate.now(zone)
            if (date != null && date.length == 10) {
                try {
                    val parsed = LocalDate.parse(date)
                    if (parsed.year in 2000..2100 && !parsed.isAfter(today)) return parsed
                } catch (_: Exception) {
                    // Fall through to today.
                }
            }
            return today
        }

        private fun dayWord(day: LocalDate, zone: ZoneId): String {
            return if (day == LocalDate.now(zone)) "Today" else DAY.format(day)
        }

        private fun unavailable(reason: String): String {
            return JSONObject()
                .put("available", false)
                .put("reason", reason)
                .toString()
        }

        private fun metric(label: String, value: String, note: String): JSONObject {
            val json = JSONObject()
            json.put("label", label)
            json.put("value", value)
            json.put("note", note)
            return json
        }

        private fun integer(value: Long): String {
            return String.format(Locale.getDefault(), "%,d", value)
        }

        private fun floorsLabel(floors: Double): String {
            val rounded = (floors * 10.0).roundToInt() / 10.0
            return if (rounded == rounded.toInt().toDouble()) {
                rounded.toInt().toString()
            } else {
                String.format(Locale.getDefault(), "%.1f", rounded)
            }
        }

        private fun hoursMinutes(minutes: Long): String {
            val hours = minutes / 60
            val rest = minutes % 60
            return if (hours > 0) "${hours}h ${rest}m" else "${rest}m"
        }

        private fun whenLabel(time: Instant, zone: ZoneId, day: LocalDate): String {
            val zoned = time.atZone(zone)
            val clock = CLOCK.format(zoned)
            if (zoned.toLocalDate() == day) return clock
            return DAY.format(zoned) + " · " + clock
        }
    }
}
