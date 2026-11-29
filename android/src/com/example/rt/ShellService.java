package com.example.rt;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.ApplicationInfo;
import android.os.IBinder;
import android.os.Environment;
import android.content.res.AssetManager;
import android.util.Base64;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.security.SecureRandom;
import java.util.Collections;

public class ShellService extends Service {

    public static final int PORT = 8080;
    private static final String CHANNEL = "remote_shell";
    private static final String PREFS = "server";
    private static final String KEY = "token";

    private static volatile boolean running = false;
    private static ShellServer server;

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        NotificationChannel ch = new NotificationChannel(
                CHANNEL, "Remote shell", NotificationManager.IMPORTANCE_LOW);
        getSystemService(NotificationManager.class).createNotificationChannel(ch);

        Notification n = new Notification.Builder(this, CHANNEL)
                .setContentTitle("Remote shell running")
                .setContentText("Port " + PORT + ". Stop it from the app.")
                .setSmallIcon(android.R.drawable.ic_lock_idle_lock)
                .setOngoing(true)
                .build();
        startForeground(1, n);

        // Always start a fresh server so a rotated token takes effect
        if (server != null) {
            server.stop();
            server = null;
        }
        try {
            // Extract bundled static binaries from APK assets into app files dir so
            // ShellServer can find them (provides curl/wget/tar/unzip without Termux).
            extractStaticBinariesFromAssets(this);

            server = new ShellServer(this, token(this), getFilesDir(), PORT);
            server.start();
            running = true;
            // Write connection info to external storage so the setup script can read it via adb
            writeConnectionInfo(this);
        } catch (Exception e) {
            server = null;
            running = false;
            stopSelf();
        }
        return START_STICKY;
    }

    @Override
    public void onDestroy() {
        if (server != null) {
            server.stop();
            server = null;
        }
        running = false;
        super.onDestroy();
    }

    public static void start(Context c) {
        c.startForegroundService(new Intent(c, ShellService.class));
    }

    public static void stop(Context c) {
        c.stopService(new Intent(c, ShellService.class));
    }

    public static boolean isRunning() {
        return running;
    }

    public static String token(Context c) {
        SharedPreferences p = c.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        String t = p.getString(KEY, null);
        if (t == null) {
            t = newToken();
            p.edit().putString(KEY, t).apply();
        }
        return t;
    }

    /** Stores a new token. If the server is running, press Start again to apply it. */
    public static void rotate(Context c) {
        c.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .edit().putString(KEY, newToken()).apply();
    }

    /** Extract all bundled static binaries from APK assets/bin/ to the app's
     *  native library directory (executable on Android). This avoids the noexec
     *  mount on app private dirs and shared storage. */
    public static void extractStaticBinariesFromAssets(Context c) {
        try {
            AssetManager am = c.getAssets();
            String[] files = am.list("bin");
            if (files == null) return;
            // Use app's native library dir: /data/data/<pkg>/lib/
            ApplicationInfo ai = c.getApplicationInfo();
            File nativeDir = new File(ai.nativeLibraryDir);
            nativeDir.mkdirs();
            for (String name : files) {
                if (name == null || name.isEmpty()) continue;
                try (InputStream in = am.open("bin/" + name)) {
                    File out = new File(nativeDir, name);
                    try (FileOutputStream fout = new FileOutputStream(out)) {
                        byte[] buf = new byte[8192];
                        int n;
                        while ((n = in.read(buf)) != -1) {
                            fout.write(buf, 0, n);
                        }
                    }
                    out.setExecutable(true);
                } catch (Exception ignored) {
                }
            }
        } catch (Exception ignored) {
        }
    }

    /** Writes ip+token+ws URL to external storage so adb can read them for auto-setup. */
    public static void writeConnectionInfo(Context c) {
        try {
            File sd = Environment.getExternalStorageDirectory();
            File f = new File(sd, "RemoteTerminal.connection");
            String ip = localIp();
            String tok = token(c);
            String info =
                    "ip=" + ip + "\n" +
                    "token=" + tok + "\n" +
                    "ws_url=ws://" + ip + ":" + PORT + "/shell\n" +
                    "cmd_url=http://" + ip + ":" + PORT + "/cmd?token=" + tok + "\n";
            Files.writeString(f.toPath(), info, StandardCharsets.UTF_8);
        } catch (Exception ignored) {
        }
    }

    public static String localIp() {
        try {
            for (NetworkInterface ni : Collections.list(NetworkInterface.getNetworkInterfaces())) {
                for (InetAddress a : Collections.list(ni.getInetAddresses())) {
                    if (!a.isLoopbackAddress() && a instanceof Inet4Address) {
                        return a.getHostAddress();
                    }
                }
            }
        } catch (Exception ignored) {
        }
        return "PHONE_IP";
    }

    private static String newToken() {
        byte[] b = new byte[32];
        new SecureRandom().nextBytes(b);
        return Base64.encodeToString(b, Base64.URL_SAFE | Base64.NO_WRAP | Base64.NO_PADDING);
    }
}
