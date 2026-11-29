package com.example.rt;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;

import java.io.File;
import java.io.IOException;

/**
 * Foreground service that keeps the rootfs download alive while the app is
 * in the background. Shows a progress notification.
 */
public class DownloadService extends Service {

    private static final int NOTIFICATION_ID = 2;
    private static final String CHANNEL = "download";

    private DownloadTask task;
    private Thread taskThread;
    private volatile boolean stopped;
    private final Handler mainHandler = new Handler(Looper.getMainLooper());

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent == null) {
            return START_NOT_STICKY;
        }

        String action = intent.getStringExtra("action");
        if ("start".equals(action)) {
            String url = intent.getStringExtra("url");
            String sha256 = intent.getStringExtra("sha256");
            Context c = this;
            SetupManager sm = new SetupManager(c);

            task = new DownloadTask(c, url, sha256,
                    sm.getTarballFile(), sm.getTarballTmpFile(),
                    new DownloadTask.Listener() {
                        @Override
                        public void onProgress(long downloaded, long total, int percent) {
                            setPercent(percent);
                            updateNotification(percent, "Downloading...");
                        }
                        @Override
                        public void onStage(String stage) {
                            updateNotification(percent(), stage);
                        }
                        @Override
                        public void onSuccess(File tarball) {
                            stopForeground(true);
                            stopSelf();
                        }
                        @Override
                        public void onFailure(String message) {
                            updateNotification(percent(), "Failed: " + message);
                            stopForeground(true);
                            stopSelf();
                        }
                    });
            taskThread = new Thread(() -> {
                try {
                    task.run();
                } catch (IOException e) {
                    mainHandler.post(() -> {
                        updateNotification(percent(), "Failed: " + e.getMessage());
                        stopForeground(true);
                        stopSelf();
                    });
                }
            });
            taskThread.start();

            startForeground(NOTIFICATION_ID, buildNotification(0, "Starting download..."));
            return START_STICKY;
        } else if ("stop".equals(action)) {
            stopped = true;
            if (task != null) {
                task.cancel();
            }
            stopForeground(true);
            stopSelf();
            return START_NOT_STICKY;
        }
        return START_STICKY;
    }

    @Override
    public void onDestroy() {
        stopped = true;
        if (task != null) {
            task.cancel();
        }
        super.onDestroy();
    }

    private void updateNotification(int percent, String text) {
        startForeground(NOTIFICATION_ID, buildNotification(percent, text));
    }

    private int lastPercent = 0;

    private void setPercent(int p) {
        lastPercent = p;
    }

    private int percent() {
        return lastPercent;
    }

    private Notification buildNotification(int percent, String text) {
        NotificationChannel ch = new NotificationChannel(
                CHANNEL, "Download", android.app.NotificationManager.IMPORTANCE_LOW);
        getSystemService(NotificationManager.class).createNotificationChannel(ch);

        Intent stopIntent = new Intent(this, DownloadService.class);
        stopIntent.setAction("stop");
        PendingIntent stopPending = PendingIntent.getService(
                this, 0, stopIntent, PendingIntent.FLAG_IMMUTABLE);

        Notification.Builder b = new Notification.Builder(this, CHANNEL)
                .setContentTitle("RemoteTerminal — Downloading rootfs")
                .setContentText(text)
                .setSmallIcon(android.R.drawable.stat_sys_download)
                .setOngoing(true)
                .addAction(android.R.drawable.ic_menu_close_clear_cancel, "Cancel", stopPending);

        if (percent > 0) {
            b.setProgress(100, percent, false);
        }
        return b.build();
    }
}
