package com.minis.app.tools

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import com.minis.app.service.ScheduleReceiver
import com.minis.core.SafeJson
import com.minis.core.ScheduledJob
import com.minis.core.SessionStore
import com.minis.core.ToolResult
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.JsonObject
import java.util.Calendar
import java.util.UUID

/**
 * AlarmManager-backed autonomous wakeup scheduler.
 */
class ScheduleTool(
    private val context: Context,
    private val store: SessionStore,
) {
    fun execute(args: JsonObject): ToolResult {
        return when (SafeJson.string(args, "action").lowercase()) {
            "list" -> ToolResult(SafeJson.codec.encodeToString(store.loadSchedules()))
            "add" -> addJob(args)
            "remove" -> removeJob(SafeJson.string(args, "id"))
            else -> ToolResult("Unknown schedule action; use list, add, or remove", success = false)
        }
    }

    private fun addJob(args: JsonObject): ToolResult {
        val prompt = SafeJson.string(args, "prompt").trim()
        if (prompt.isEmpty()) return ToolResult("prompt is required", success = false)

        val daily = SafeJson.string(args, "daily_time").trim().takeIf { it.matches(Regex("\\d{1,2}:\\d{2}")) }
        val delayMin = SafeJson.int(args, "delay_minutes")
        val triggerMs = when {
            daily != null -> nextDailyMillis(daily)
            delayMin != null && delayMin > 0 -> System.currentTimeMillis() + delayMin * 60_000L
            else -> return ToolResult("Specify delay_minutes (>0) or daily_time (HH:mm)", success = false)
        }

        val job = ScheduledJob(
            id = UUID.randomUUID().toString().take(8),
            prompt = prompt,
            triggerAtMs = triggerMs,
            dailyTime = daily,
        )
        store.saveSchedules(store.loadSchedules() + job)
        armAlarm(context, job)
        return ToolResult(SafeJson.codec.encodeToString(job))
    }

    fun removeJob(id: String): ToolResult {
        if (id.isBlank()) return ToolResult("id is required", success = false)
        val before = store.loadSchedules()
        val after = before.filterNot { it.id == id }
        store.saveSchedules(after)
        cancelAlarm(context, id)
        return ToolResult("""{"ok":true,"removed":${before.size != after.size}}""")
    }

    companion object {
        fun armAlarm(context: Context, job: ScheduledJob) {
            val am = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager
            val pi = pendingIntent(context, job.id)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && !am.canScheduleExactAlarms()) {
                am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, job.triggerAtMs, pi)
            } else {
                am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, job.triggerAtMs, pi)
            }
        }

        fun cancelAlarm(context: Context, jobId: String) {
            val am = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager
            am.cancel(pendingIntent(context, jobId))
        }

        fun nextDailyMillis(hhmm: String): Long {
            val (h, m) = hhmm.split(":").map { it.toInt() }
            val cal = Calendar.getInstance().apply {
                set(Calendar.HOUR_OF_DAY, h.coerceIn(0, 23))
                set(Calendar.MINUTE, m.coerceIn(0, 59))
                set(Calendar.SECOND, 0)
                set(Calendar.MILLISECOND, 0)
                if (timeInMillis <= System.currentTimeMillis()) add(Calendar.DAY_OF_YEAR, 1)
            }
            return cal.timeInMillis
        }

        private fun pendingIntent(context: Context, jobId: String): PendingIntent {
            val intent = Intent(context, ScheduleReceiver::class.java).putExtra("job_id", jobId)
            return PendingIntent.getBroadcast(
                context,
                jobId.hashCode(),
                intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
        }
    }
}
