package com.openminis.pico;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.Service;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.os.IBinder;
import android.os.PowerManager;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Minimal ForegroundService for background keep-alive + AlarmManager BroadcastReceiver.
 */
public final class AgentService extends Service {

    private static final String CHANNEL_ID = "minis_pico_fg";
    private static final int NOTIF_ID = 101;
    private static final ExecutorService BG_EXEC = Executors.newSingleThreadExecutor();

    private PowerManager.WakeLock wakeLock;

    public static void startKeepAlive(Context ctx, String text) {
        Intent i = new Intent(ctx, AgentService.class).putExtra("status", text);
        ctx.startForegroundService(i);
    }

    public static void stopKeepAlive(Context ctx) {
        ctx.stopService(new Intent(ctx, AgentService.class));
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        String status = intent != null ? intent.getStringExtra("status") : null;
        String scheduledPrompt = intent != null ? intent.getStringExtra("scheduled_prompt") : null;
        int taskId = intent != null ? intent.getIntExtra("task_id", -1) : -1;

        ensureChannel();
        startForeground(NOTIF_ID, buildNotif(status != null ? status : "Minis Pico 运行中…"));
        acquireWakeLock();

        if (scheduledPrompt != null && !scheduledPrompt.isEmpty()) {
            if (taskId > 0) {
                getSharedPreferences("minis_alarms", MODE_PRIVATE).edit()
                        .remove(String.valueOf(taskId)).apply();
            }
            BG_EXEC.execute(() -> {
                Agent.Session s = Agent.newSession();
                s.title = "⏰ " + (scheduledPrompt.length() > 14 ? scheduledPrompt.substring(0, 14) : scheduledPrompt);
                Agent.run(this, s, scheduledPrompt, new AtomicBoolean(false), new Agent.Callback() {
                    @Override public void onStreamReasoning(String r) {}
                    @Override public void onStreamContent(String c) {}
                    @Override public void onToolStatus(String st) { updateNotif(st); }
                    @Override public void onMessageAdded(Agent.Msg m) {}
                    @Override public void onError(String err) { updateNotif("定时任务失败: " + err); }
                    @Override public void onDone() { stopSelf(); }
                });
            });
        }
        return START_NOT_STICKY;
    }

    @Override
    public void onDestroy() {
        releaseWakeLock();
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    private void ensureChannel() {
        NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        if (nm.getNotificationChannel(CHANNEL_ID) == null) {
            nm.createNotificationChannel(new NotificationChannel(
                    CHANNEL_ID, "Minis Pico", NotificationManager.IMPORTANCE_LOW));
        }
    }

    private Notification buildNotif(String text) {
        return new Notification.Builder(this, CHANNEL_ID)
                .setContentTitle("Minis Pico")
                .setContentText(text)
                .setSmallIcon(android.R.drawable.ic_menu_compass)
                .setOngoing(true)
                .build();
    }

    private void updateNotif(String text) {
        NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        nm.notify(NOTIF_ID, buildNotif(text));
    }

    private void acquireWakeLock() {
        if (wakeLock == null) {
            PowerManager pm = (PowerManager) getSystemService(POWER_SERVICE);
            wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "minis:pico");
        }
        if (!wakeLock.isHeld()) wakeLock.acquire(15 * 60 * 1000L);
    }

    private void releaseWakeLock() {
        if (wakeLock != null && wakeLock.isHeld()) wakeLock.release();
    }

    public static final class AlarmReceiver extends BroadcastReceiver {
        @Override
        public void onReceive(Context ctx, Intent intent) {
            String prompt = intent.getStringExtra("prompt");
            int id = intent.getIntExtra("task_id", -1);
            if (prompt == null || prompt.isEmpty()) return;
            Intent svc = new Intent(ctx, AgentService.class)
                    .putExtra("status", "执行定时任务 #" + id)
                    .putExtra("task_id", id)
                    .putExtra("scheduled_prompt", prompt);
            ctx.startForegroundService(svc);
        }
    }
}
