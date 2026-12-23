package com.shiftfuel.app

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Log
import org.json.JSONObject
import java.util.Calendar
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.math.roundToInt

/**
 * Sends stored meal totals, persisted Health Connect step counts, and the day's
 * shift type to ShiftIron (`com.shiftiron.app`). Unknown steps are omitted from
 * broadcasts so cold-start updates do not overwrite ShiftIron's step counter.
 */
object ShiftIronSyncBroadcaster {

    private const val TAG = "ShiftFuel"
    const val ACTION = "com.vesperasoftworks.ACTION_SHIFT_FUEL_UPDATE"
    const val ACK_ACTION = "com.vesperasoftworks.ACTION_SHIFT_FUEL_ACK"
    const val TARGET_PACKAGE = "com.shiftiron.app"
    private const val TARGET_RECEIVER = "com.shiftiron.app.fuel.ShiftFuelUpdateReceiver"
    private const val SHARE_PREFS = "shiftfuel-share"
    private const val KEY_SENT_DATE = "sent_date"
    private const val KEY_SENT_EPOCH = "sent_epoch"
    private const val KEY_ACK_EPOCH = "ack_epoch"
    private const val KEY_STEPS_DATE = "steps_date"
    private const val KEY_STEPS_VALUE = "steps_value"
    private const val KEY_UPDATED_DATE = "updated_date"
    private const val KEY_UPDATED_EPOCH = "updated_epoch"
    const val CALORIE_CEILING = 2000
    const val FAT_HARD_CAP_G = 85f
    private const val FOOD_COALESCE_MS = 200L
    private const val SHIFT_PREFS = "shiftfuel-shift"
    private const val DAY_OFF = "DAY_OFF"
    private const val CONTROL_CENTER = "CONTROL_CENTER"
    private const val INTERIOR_TOUR = "INTERIOR_TOUR"
    private const val VEHICLE_PATROL = "VEHICLE_PATROL"

    private val SHIFT_TYPES = setOf(DAY_OFF, CONTROL_CENTER, INTERIOR_TOUR, VEHICLE_PATROL)
    private val DATE_PATTERN = Regex("""\d{4}-\d{2}-\d{2}""")
    private val shiftLock = Any()
    private val shiftOverrides = HashMap<String, String>()
    private var shiftsLoaded = false

    private val main = Handler(Looper.getMainLooper())
    @Volatile
    private var shareListener: Runnable? = null
    private val pendingFoodByDate = HashMap<String, Runnable>()
    private val pendingLogByDate = HashMap<String, String>()
    private val stepsLock = Any()
    private var stepsLoaded = false
    private var stepsDate: String? = null
    private var knownSteps: Int? = null

    /** Extracts the calendar date from a `MealLogDb` add/remove JSON result. */
    @JvmStatic
    fun extractFoodDate(resultJson: String): String? = foodDate(resultJson)

    @JvmStatic
    fun isValidDate(date: String): Boolean = dayOfWeek(date) != null

    @JvmStatic
    fun afterFoodChange(context: Context, date: String, logJson: String) {
        if (dayOfWeek(date) == null) return
        val app = context.applicationContext
        main.post {
            pendingLogByDate[date] = logJson
            pendingFoodByDate[date]?.let { main.removeCallbacks(it) }
            val send = Runnable {
                pendingFoodByDate.remove(date)
                val log = pendingLogByDate.remove(date) ?: return@Runnable
                deliver(app, date, log, true)
            }
            pendingFoodByDate[date] = send
            main.postDelayed(send, FOOD_COALESCE_MS)
        }
    }

    @JvmStatic
    fun noteActivity(context: Context, activityJson: String, today: String, todayLogJson: String) {
        val steps = todaySteps(activityJson, today) ?: return
        val app = context.applicationContext
        main.post {
            val prev = knownStepsFor(app, today)
            if (prev != null && prev == steps) return@post
            persistSteps(app, today, steps)
            deliver(app, today, todayLogJson, false)
        }
    }

    @JvmStatic
    fun resendDate(context: Context, date: String, logJson: String) {
        if (dayOfWeek(date) == null) return
        val app = context.applicationContext
        main.post {
            pendingFoodByDate.remove(date)?.let { main.removeCallbacks(it) }
            pendingLogByDate.remove(date)
            deliver(app, date, logJson, true)
        }
    }

    @JvmStatic
    fun resendToday(context: Context, today: String, todayLogJson: String) {
        resendDate(context, today, todayLogJson)
    }

    /**
     * Sends today's log now and returns the share status. The send stays
     * unreceived until ShiftIron acks that same date.
     */
    @JvmStatic
    fun checkShare(context: Context, today: String, todayLogJson: String): String {
        val app = context.applicationContext
        val send = Runnable {
            pendingFoodByDate.remove(today)?.let { main.removeCallbacks(it) }
            pendingLogByDate.remove(today)
            deliver(app, today, todayLogJson, true)
        }
        if (Looper.myLooper() == Looper.getMainLooper()) {
            send.run()
        } else {
            val done = CountDownLatch(1)
            main.post {
                try {
                    send.run()
                } finally {
                    done.countDown()
                }
            }
            try {
                done.await(2, TimeUnit.SECONDS)
            } catch (ex: InterruptedException) {
                Thread.currentThread().interrupt()
            }
        }
        return describeShare(app)
    }

    /** Page-facing status. {@code received} is true only after a matching ack. */
    @JvmStatic
    fun describeShare(context: Context): String {
        return try {
            val app = context.applicationContext
            val installed = isShiftIronInstalled(app)
            val prefs = app.getSharedPreferences(SHARE_PREFS, Context.MODE_PRIVATE)
            val sentDate = prefs.getString(KEY_SENT_DATE, "") ?: ""
            val sentEpoch = prefs.getLong(KEY_SENT_EPOCH, 0L)
            val ackEpoch = prefs.getLong(KEY_ACK_EPOCH, 0L)
            val sent = sentDate.isNotEmpty() && sentEpoch > 0L
            val received = sent && ackEpoch > 0L
            JSONObject()
                .put("ok", true)
                .put("installed", installed)
                .put("sent", sent)
                .put("sent_date", if (sent) sentDate else "")
                .put("sent_epoch", if (sent) sentEpoch else 0L)
                .put("received", received)
                .put("received_epoch", if (received) ackEpoch else 0L)
                .toString()
        } catch (ex: Exception) {
            "{\"ok\":false,\"installed\":false,\"sent\":false,\"received\":false}"
        }
    }

    /** Stores ShiftIron's ack when it names the date of the latest meal send. */
    @JvmStatic
    fun noteAck(context: Context, date: String, receivedAtEpoch: Long) {
        if (dayOfWeek(date) == null || receivedAtEpoch <= 0L) return
        val prefs = context.applicationContext.getSharedPreferences(SHARE_PREFS, Context.MODE_PRIVATE)
        val sentDate = prefs.getString(KEY_SENT_DATE, "") ?: ""
        val sentEpoch = prefs.getLong(KEY_SENT_EPOCH, 0L)
        if (sentDate.isEmpty() || date != sentDate || sentEpoch <= 0L) return
        if (receivedAtEpoch < sentEpoch) return
        prefs.edit().putLong(KEY_ACK_EPOCH, receivedAtEpoch).commit()
        notifyShare()
    }

    @JvmStatic
    fun setShareListener(listener: Runnable?) {
        shareListener = listener
    }

    @JvmStatic
    fun knownStepsFor(context: Context, date: String): Int? {
        synchronized(stepsLock) {
            if (!stepsLoaded) {
                val prefs = context.applicationContext.getSharedPreferences(SHARE_PREFS, Context.MODE_PRIVATE)
                val storedDate = prefs.getString(KEY_STEPS_DATE, null)
                if (!storedDate.isNullOrEmpty() && prefs.contains(KEY_STEPS_VALUE)) {
                    stepsDate = storedDate
                    knownSteps = prefs.getInt(KEY_STEPS_VALUE, 0).coerceAtLeast(0)
                }
                stepsLoaded = true
            }
            return if (stepsDate == date) knownSteps else null
        }
    }

    @JvmStatic
    fun lastUpdatedEpochFor(context: Context, date: String): Long {
        val prefs = context.applicationContext.getSharedPreferences(SHARE_PREFS, Context.MODE_PRIVATE)
        val storedDate = prefs.getString(KEY_UPDATED_DATE, "")
        val storedEpoch = prefs.getLong(KEY_UPDATED_EPOCH, 0L)
        return if (storedDate == date && storedEpoch > 0L) storedEpoch else System.currentTimeMillis()
    }

    @JvmStatic
    fun resolveShiftFor(context: Context, date: String): String = resolveShift(context, date)

    private fun persistSteps(context: Context, date: String, steps: Int) {
        val clean = steps.coerceAtLeast(0)
        synchronized(stepsLock) {
            stepsDate = date
            knownSteps = clean
            stepsLoaded = true
        }
        context.applicationContext
            .getSharedPreferences(SHARE_PREFS, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_STEPS_DATE, date)
            .putInt(KEY_STEPS_VALUE, clean)
            .commit()
    }

    private fun recordUpdated(context: Context, date: String, epoch: Long) {
        context.applicationContext
            .getSharedPreferences(SHARE_PREFS, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_UPDATED_DATE, date)
            .putLong(KEY_UPDATED_EPOCH, epoch)
            .apply()
    }

    private fun isShiftIronInstalled(context: Context): Boolean {
        val pm = context.packageManager ?: return false
        return try {
            if (Build.VERSION.SDK_INT >= 33) {
                pm.getPackageInfo(TARGET_PACKAGE, PackageManager.PackageInfoFlags.of(0))
            } else {
                @Suppress("DEPRECATION")
                pm.getPackageInfo(TARGET_PACKAGE, 0)
            }
            true
        } catch (ex: PackageManager.NameNotFoundException) {
            false
        } catch (ex: RuntimeException) {
            false
        }
    }

    private fun deliver(app: Context, date: String, logJson: String, trackShare: Boolean) {
        val totals = readTotals(logJson) ?: return
        val now = System.currentTimeMillis()
        recordUpdated(app, date, now)
        if (!isShiftIronInstalled(app)) {
            Log.w(TAG, "ShiftIron ($TARGET_PACKAGE) is not installed; skipping broadcast")
            notifyShare()
            return
        }
        val intent = Intent(ACTION)
        intent.setPackage(TARGET_PACKAGE)
        intent.setClassName(TARGET_PACKAGE, TARGET_RECEIVER)
        intent.addFlags(Intent.FLAG_INCLUDE_STOPPED_PACKAGES)
        intent.putExtra("date", date)
        intent.putExtra("calories_consumed", totals.calories)
        intent.putExtra("calorie_ceiling", CALORIE_CEILING)
        intent.putExtra("protein_g", totals.protein)
        intent.putExtra("carbs_g", totals.carbs)
        intent.putExtra("fat_g", totals.fat)
        intent.putExtra("fat_hard_cap_g", FAT_HARD_CAP_G)
        val steps = knownStepsFor(app, date)
        if (steps != null) {
            intent.putExtra("steps_today", steps)
        }
        intent.putExtra("shift_type", resolveShift(app, date))
        intent.putExtra("updated_at_epoch", now)

        // Record the send BEFORE dispatching the broadcast so an immediate ACK
        // from ShiftIron is never wiped out or rejected for timestamp ordering.
        if (trackShare) {
            markSent(app, date, now)
        }
        try {
            app.sendBroadcast(intent)
        } catch (ex: RuntimeException) {
            Log.w(TAG, "ShiftIron update was not sent", ex)
        }
    }

    /** A new meal send clears any previous ack. Sending alone is not receipt. */
    private fun markSent(context: Context, date: String, sentEpoch: Long) {
        context.applicationContext
            .getSharedPreferences(SHARE_PREFS, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_SENT_DATE, date)
            .putLong(KEY_SENT_EPOCH, sentEpoch)
            .remove(KEY_ACK_EPOCH)
            .commit()
        notifyShare()
    }

    private fun notifyShare() {
        val listener = shareListener ?: return
        if (Looper.myLooper() == Looper.getMainLooper()) {
            listener.run()
        } else {
            main.post(listener)
        }
    }

    /**
     * Stores a manual shift for one calendar day. Later broadcasts for that
     * date keep this choice. Other dates keep their own choice or the weekday default.
     */
    @JvmStatic
    fun rememberShift(context: Context, date: String, shiftType: String) {
        if (dayOfWeek(date) == null || shiftType !in SHIFT_TYPES) return
        loadShifts(context)
        synchronized(shiftLock) {
            shiftOverrides[date] = shiftType
        }
        context.applicationContext
            .getSharedPreferences(SHIFT_PREFS, Context.MODE_PRIVATE)
            .edit()
            .putString(date, shiftType)
            .commit()
    }

    /** JSON for the page: `{ok, shift_type, override}`. */
    @JvmStatic
    fun describeShift(context: Context, date: String): String {
        val dow = dayOfWeek(date) ?: return "{\"ok\":false}"
        loadShifts(context)
        val stored = synchronized(shiftLock) { shiftOverrides[date] }
        val type = stored ?: defaultShift(dow)
        return JSONObject()
            .put("ok", true)
            .put("shift_type", type)
            .put("override", stored != null)
            .toString()
    }

    private fun resolveShift(context: Context, date: String): String {
        val dow = dayOfWeek(date) ?: return DAY_OFF
        loadShifts(context)
        val stored = synchronized(shiftLock) { shiftOverrides[date] }
        return stored ?: defaultShift(dow)
    }

    /**
     * Fri/Sat control center, Sun multi-building patrol, Mon/Tue interior tour,
     * Wed/Thu day off.
     */
    private fun defaultShift(dayOfWeek: Int): String {
        return when (dayOfWeek) {
            Calendar.FRIDAY, Calendar.SATURDAY -> CONTROL_CENTER
            Calendar.SUNDAY -> VEHICLE_PATROL
            Calendar.MONDAY, Calendar.TUESDAY -> INTERIOR_TOUR
            else -> DAY_OFF
        }
    }

    private fun loadShifts(context: Context) {
        synchronized(shiftLock) {
            if (shiftsLoaded) return
            val prefs = context.applicationContext.getSharedPreferences(SHIFT_PREFS, Context.MODE_PRIVATE)
            for ((key, value) in prefs.all) {
                if (value is String && dayOfWeek(key) != null && value in SHIFT_TYPES) {
                    shiftOverrides[key] = value
                }
            }
            shiftsLoaded = true
        }
    }

    private fun dayOfWeek(date: String): Int? {
        if (!DATE_PATTERN.matches(date)) return null
        val year = date.substring(0, 4).toIntOrNull() ?: return null
        val month = date.substring(5, 7).toIntOrNull() ?: return null
        val day = date.substring(8, 10).toIntOrNull() ?: return null
        if (year !in 2000..2100 || month !in 1..12 || day !in 1..31) return null
        val calendar = Calendar.getInstance(TimeZone.getDefault(), Locale.US)
        calendar.isLenient = false
        calendar.clear()
        calendar.set(Calendar.YEAR, year)
        calendar.set(Calendar.MONTH, month - 1)
        calendar.set(Calendar.DAY_OF_MONTH, day)
        return try {
            calendar.get(Calendar.DAY_OF_WEEK)
        } catch (ex: IllegalArgumentException) {
            null
        }
    }

    private fun foodDate(resultJson: String): String? {
        return try {
            val result = JSONObject(resultJson)
            if (!result.optBoolean("ok")) return null
            if (result.has("entry") && !result.isNull("entry")) {
                val date = result.getJSONObject("entry").optString("date", "")
                if (date.isNotEmpty()) return date
            }
            val date = result.optString("date", "")
            if (date.isEmpty()) null else date
        } catch (ex: Exception) {
            Log.w(TAG, "ShiftIron skipped a meal result", ex)
            null
        }
    }

    private fun todaySteps(activityJson: String, today: String): Int? {
        return try {
            val activity = JSONObject(activityJson)
            if (!activity.optBoolean("available")) return null
            if (activity.optString("date", "") != today) return null
            if (!activity.has("steps") || activity.isNull("steps")) return null
            val steps = activity.getLong("steps")
            when {
                steps <= 0L -> 0
                steps >= Int.MAX_VALUE.toLong() -> Int.MAX_VALUE
                else -> steps.toInt()
            }
        } catch (ex: Exception) {
            Log.w(TAG, "ShiftIron skipped a step reading", ex)
            null
        }
    }

    private fun readTotals(logJson: String): Totals? {
        return try {
            val log = JSONObject(logJson)
            if (!log.optBoolean("ok") || !log.has("totals") || log.isNull("totals")) return null
            val totals = log.getJSONObject("totals")
            if (!totals.has("kcal") || !totals.has("protein") || !totals.has("carbs") || !totals.has("fat")) {
                return null
            }
            Totals(
                totals.getDouble("kcal").roundToInt(),
                totals.getDouble("protein").roundToInt().toFloat(),
                totals.getDouble("carbs").roundToInt().toFloat(),
                totals.getDouble("fat").roundToInt().toFloat(),
            )
        } catch (ex: Exception) {
            Log.w(TAG, "ShiftIron could not read meal log totals", ex)
            null
        }
    }

    private data class Totals(
        val calories: Int,
        val protein: Float,
        val carbs: Float,
        val fat: Float,
    )
}
