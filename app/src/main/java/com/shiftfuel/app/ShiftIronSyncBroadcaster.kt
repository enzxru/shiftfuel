package com.shiftfuel.app

import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.Looper
import android.util.Log
import org.json.JSONObject

/**
 * Sends today's stored meal totals and the latest on-screen step count to ShiftIron.
 * Totals come from the meal log JSON. Unknown steps go out as 0.
 */
object ShiftIronSyncBroadcaster {

    private const val TAG = "ShiftFuel"
    private const val ACTION = "com.vesperasoftworks.ACTION_SHIFT_FUEL_UPDATE"
    private const val TARGET_PACKAGE = "com.vesperasoftworks.shiftiron"
    private const val CALORIE_CEILING = 2000
    private const val FAT_HARD_CAP_G = 85f
    private const val FOOD_COALESCE_MS = 200L

    private val main = Handler(Looper.getMainLooper())
    private var pendingFood: Runnable? = null
    private var pendingLog: String? = null
    private var pendingToday: String? = null
    private var stepsDate: String? = null
    private var knownSteps: Int? = null

    @JvmStatic
    fun afterFoodResult(context: Context, resultJson: String, today: String, todayLogJson: String) {
        val day = foodDate(resultJson) ?: return
        if (day != today) return
        val app = context.applicationContext
        main.post {
            pendingToday = today
            pendingLog = todayLogJson
            pendingFood?.let { main.removeCallbacks(it) }
            val send = Runnable {
                pendingFood = null
                val log = pendingLog ?: return@Runnable
                val date = pendingToday ?: return@Runnable
                deliver(app, date, log)
            }
            pendingFood = send
            main.postDelayed(send, FOOD_COALESCE_MS)
        }
    }

    @JvmStatic
    fun noteActivity(context: Context, activityJson: String, today: String, todayLogJson: String) {
        val steps = todaySteps(activityJson, today) ?: return
        val app = context.applicationContext
        main.post {
            if (stepsDate == today && knownSteps == steps) return@post
            stepsDate = today
            knownSteps = steps
            deliver(app, today, todayLogJson)
        }
    }

    @JvmStatic
    fun resendToday(context: Context, today: String, todayLogJson: String) {
        val app = context.applicationContext
        main.post {
            pendingFood?.let { main.removeCallbacks(it) }
            pendingFood = null
            deliver(app, today, todayLogJson)
        }
    }

    private fun deliver(app: Context, today: String, todayLogJson: String) {
        val totals = readTotals(todayLogJson) ?: return
        val steps = if (stepsDate == today && knownSteps != null) knownSteps ?: 0 else 0
        val intent = Intent(ACTION)
        intent.setPackage(TARGET_PACKAGE)
        intent.addFlags(Intent.FLAG_INCLUDE_STOPPED_PACKAGES)
        intent.putExtra("date", today)
        intent.putExtra("calories_consumed", totals.calories)
        intent.putExtra("calorie_ceiling", CALORIE_CEILING)
        intent.putExtra("protein_g", totals.protein)
        intent.putExtra("carbs_g", totals.carbs)
        intent.putExtra("fat_g", totals.fat)
        intent.putExtra("fat_hard_cap_g", FAT_HARD_CAP_G)
        intent.putExtra("steps_today", steps)
        intent.putExtra("updated_at_epoch", System.currentTimeMillis())
        try {
            app.sendBroadcast(intent)
        } catch (ex: RuntimeException) {
            Log.w(TAG, "ShiftIron update was not sent", ex)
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

    private fun readTotals(todayLogJson: String): Totals? {
        return try {
            val log = JSONObject(todayLogJson)
            if (!log.optBoolean("ok") || !log.has("totals") || log.isNull("totals")) return null
            val totals = log.getJSONObject("totals")
            if (!totals.has("kcal") || !totals.has("protein") || !totals.has("carbs") || !totals.has("fat")) {
                return null
            }
            Totals(
                totals.getInt("kcal"),
                totals.getInt("protein").toFloat(),
                totals.getInt("carbs").toFloat(),
                totals.getInt("fat").toFloat()
            )
        } catch (ex: Exception) {
            Log.w(TAG, "ShiftIron could not read today's log", ex)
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
