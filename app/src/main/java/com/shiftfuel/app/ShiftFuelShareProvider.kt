package com.shiftfuel.app

import android.content.ContentProvider
import android.content.ContentValues
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.util.Log
import org.json.JSONObject

/**
 * Lets ShiftIron pull today's stored meal totals (or a specific YYYY-MM-DD date)
 * if a broadcast was missed. Only [com.shiftiron.app] may query it.
 */
class ShiftFuelShareProvider : ContentProvider() {
    override fun onCreate(): Boolean = true

    override fun query(
        uri: Uri,
        projection: Array<out String>?,
        selection: String?,
        selectionArgs: Array<out String>?,
        sortOrder: String?,
    ): Cursor? {
        if (callingPackage != ShiftIronSyncBroadcaster.TARGET_PACKAGE) return null
        val app = context?.applicationContext ?: return null
        val targetDate = resolveUriDate(uri) ?: return null

        val db = MealLogDb(app)
        return try {
            val log = JSONObject(db.getLog(targetDate))
            if (!log.optBoolean("ok")) return null
            val totals = log.optJSONObject("totals") ?: return null
            val entries = log.optJSONArray("entries")
            val steps = ShiftIronSyncBroadcaster.knownStepsFor(app, targetDate) ?: 0
            val shift = ShiftIronSyncBroadcaster.resolveShiftFor(app, targetDate)
            val updatedAt = ShiftIronSyncBroadcaster.lastUpdatedEpochFor(app, targetDate)
            MatrixCursor(COLUMNS).apply {
                addRow(
                    arrayOf<Any>(
                        targetDate,
                        Math.round(totals.optDouble("kcal", 0.0)).toInt(),
                        ShiftIronSyncBroadcaster.CALORIE_CEILING,
                        Math.round(totals.optDouble("protein", 0.0)).toInt(),
                        Math.round(totals.optDouble("carbs", 0.0)).toInt(),
                        Math.round(totals.optDouble("fat", 0.0)).toInt(),
                        ShiftIronSyncBroadcaster.FAT_HARD_CAP_G.toInt(),
                        steps,
                        shift,
                        updatedAt,
                        entries?.length() ?: 0,
                    ),
                )
            }
        } catch (ex: Exception) {
            Log.w(TAG, "ShiftFuelShareProvider query failed", ex)
            null
        } finally {
            db.close()
        }
    }

    private fun resolveUriDate(uri: Uri): String? {
        val segments = uri.pathSegments
        if (segments.isNullOrEmpty() || (segments.size == 1 && segments[0] == "today")) {
            return MealLogDb.today()
        }
        if (segments.size == 2 && segments[0] == "date") {
            val candidate = segments[1]
            return if (ShiftIronSyncBroadcaster.isValidDate(candidate)) candidate else null
        }
        return null
    }

    override fun getType(uri: Uri): String = "vnd.android.cursor.item/vnd.$AUTHORITY.today"

    override fun insert(uri: Uri, values: ContentValues?): Uri? = null

    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = 0

    override fun update(
        uri: Uri,
        values: ContentValues?,
        selection: String?,
        selectionArgs: Array<out String>?,
    ): Int = 0

    companion object {
        private const val TAG = "ShiftFuel"
        const val AUTHORITY = "com.shiftfuel.app.share"
        private val COLUMNS = arrayOf(
            "date",
            "calories_consumed",
            "calorie_ceiling",
            "protein_g",
            "carbs_g",
            "fat_g",
            "fat_hard_cap_g",
            "steps_today",
            "shift_type",
            "updated_at_epoch",
            "entry_count",
        )
    }
}
