package com.shiftfuel.app

import android.content.ContentProvider
import android.content.ContentValues
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import org.json.JSONObject

/**
 * Lets ShiftIron read today's stored meal totals when the meal broadcast
 * does not arrive. Only [com.shiftiron.app] may query it.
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
        if (callingPackage != SHIFTIRON_PACKAGE) return null
        val app = context?.applicationContext ?: return null
        return try {
            val today = MealLogDb.today()
            val log = JSONObject(MealLogDb(app).getLog(today))
            if (!log.optBoolean("ok")) return null
            val totals = log.optJSONObject("totals") ?: return null
            val entries = log.optJSONArray("entries")
            val health = log.optJSONObject("health")
            val steps = if (health != null && health.has("steps") && !health.isNull("steps")) {
                health.optInt("steps", 0).coerceAtLeast(0)
            } else {
                0
            }
            val shift = JSONObject(ShiftIronSyncBroadcaster.describeShift(app, today)).optString("shift_type")
            MatrixCursor(COLUMNS).apply {
                addRow(
                    arrayOf(
                        today,
                        totals.optInt("kcal", 0),
                        CALORIE_CEILING,
                        totals.optInt("protein", 0),
                        totals.optInt("carbs", 0),
                        totals.optInt("fat", 0),
                        FAT_HARD_CAP_G,
                        steps,
                        shift,
                        System.currentTimeMillis(),
                        entries?.length() ?: 0,
                    ),
                )
            }
        } catch (ex: Exception) {
            null
        }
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
        const val AUTHORITY = "com.shiftfuel.app.share"
        private const val SHIFTIRON_PACKAGE = "com.shiftiron.app"
        private const val CALORIE_CEILING = 2000
        private const val FAT_HARD_CAP_G = 85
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
