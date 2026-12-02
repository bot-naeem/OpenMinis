package com.minis.app.service

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import com.minis.app.MinisApp
import com.minis.app.display.VirtualDisplayManager
import com.minis.app.tools.ScheduleTool
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

/**
 * Minimal foreground keep-alive service + scheduled wakeup runner.
 */
class AgentService : Service() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        ensureChannels()
        val notif = NotificationCompat.Builder(this, CHANNEL_RUN)
            .setSmallIcon(android.R.drawable.ic_dialog_info)
            .setContentTitle("Minis Nano")
            .setContentText("后台智能体运行中")
            .setOngoing(true)
            .build()
        startForeground(101, notif)

        val jobId = intent?.getStringExtra(EXTRA_JOB_ID)
        if (!jobId.isNullOrBlank()) {
            scope.launch {
                runScheduledJob(jobId)
                stopSelf(startId)
            }
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        VirtualDisplayManager.stop()
        super.onDestroy()
    }

    private suspend fun runScheduledJob(jobId: String) {
        val app = application as MinisApp
        val jobs = app.store.loadSchedules()
        val job = jobs.firstOrNull { it.id == jobId } ?: return

        val summary = runCatching {
            app.agentLoop.runHeadless("sched_${job.id}", job.prompt, app.store.loadConfig())
        }.getOrElse { "执行失败: ${it.message}" }

        if (job.dailyTime != null) {
            val next = job.copy(triggerAtMs = ScheduleTool.nextDailyMillis(job.dailyTime!!))
            app.store.saveSchedules(jobs.map { if (it.id == job.id) next else it })
            ScheduleTool.armAlarm(this, next)
        } else {
            app.store.saveSchedules(jobs.filterNot { it.id == job.id })
        }

        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.notify(
            jobId.hashCode(),
            NotificationCompat.Builder(this, CHANNEL_RESULT)
                .setSmallIcon(android.R.drawable.ic_dialog_info)
                .setContentTitle("Minis 定时任务完成")
                .setContentText(summary.take(120))
                .setStyle(NotificationCompat.BigTextStyle().bigText(summary.take(1000)))
                .setAutoCancel(true)
                .build(),
        )
    }

    private fun ensureChannels() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            nm.createNotificationChannel(NotificationChannel(CHANNEL_RUN, "后台运行", NotificationManager.IMPORTANCE_LOW))
            nm.createNotificationChannel(NotificationChannel(CHANNEL_RESULT, "任务通知", NotificationManager.IMPORTANCE_DEFAULT))
        }
    }

    companion object {
        private const val CHANNEL_RUN = "nano_run"
        private const val CHANNEL_RESULT = "nano_result"
        const val EXTRA_JOB_ID = "job_id"
    }
}

class ScheduleReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val jobId = intent.getStringExtra("job_id") ?: return
        val svc = Intent(context, AgentService::class.java).putExtra(AgentService.EXTRA_JOB_ID, jobId)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) context.startForegroundService(svc)
        else context.startService(svc)
    }
}
