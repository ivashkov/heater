package com.example.heater;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;

import java.io.File;
import java.io.FileWriter;
import java.io.IOException;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Owns the BLE connection so that flame temperature and fan speed keep being collected
 * after the activity is closed. Runs as a foreground service, polls the heater every 2 s,
 * reconnects when the link drops, keeps the chart history in memory and appends every
 * run-state sample to a daily CSV file in the app's external files directory
 * (Android/data/com.example.heater/files/heater-YYYY-MM-DD.csv).
 *
 * The activity attaches by setting {@link #uiListener}; all callbacks run on the main thread.
 */
public class HeaterService extends Service implements HeaterBle.Listener {

    public static final String ACTION_START = "com.example.heater.START";
    public static final String ACTION_STOP = "com.example.heater.STOP";
    public static final String EXTRA_PASSWORD = "password";

    /** Chart history; shared with the activity so graphs show what was collected while closed. */
    public static final TimeSeries FLAME = new TimeSeries(2400);
    public static final TimeSeries FAN = new TimeSeries(2400);

    /** Set by the activity while it is open; null otherwise. */
    public static volatile HeaterBle.Listener uiListener;

    private static final long POLL_MS = 2000;
    private static final long RECONNECT_MS = 10000;
    private static final String CHANNEL = "heater_logging";
    private static final int NOTIF_ID = 1;

    private static HeaterService instance;

    private final Handler main = new Handler(Looper.getMainLooper());
    private final ExecutorService io = Executors.newSingleThreadExecutor();
    private HeaterBle ble;
    private long password;
    private boolean wantConnected;
    private boolean connected;
    private String stateText = "Disconnected";
    private Map<String, Object> lastSet;
    private Map<String, Object> lastRun;
    private long lastRunMs;
    private long samples;

    // ------------------------------------------------------------ static access for the UI

    public static boolean isRunning() { return instance != null; }
    public static boolean isConnected() { return instance != null && instance.connected; }
    public static String stateText() { return instance != null ? instance.stateText : "Disconnected"; }
    public static Map<String, Object> lastSet() { return instance != null ? instance.lastSet : null; }
    public static Map<String, Object> lastRun() { return instance != null ? instance.lastRun : null; }
    public static long lastRunMs() { return instance != null ? instance.lastRunMs : 0; }

    /** Sends a frame through the service's connection; false if not connected. */
    public static boolean send(byte[] frame) {
        if (instance == null || !instance.connected) return false;
        instance.ble.send(frame);
        return true;
    }

    /** Folds a UI-initiated change into the cached settings so the next poll echoes it. */
    public static void updateLastSet(Map<String, Object> set) {
        if (instance != null) instance.lastSet = set;
    }

    // ------------------------------------------------------------ lifecycle

    @Override public void onCreate() {
        super.onCreate();
        instance = this;
        ble = new HeaterBle(this, this);
    }

    @Override public IBinder onBind(Intent intent) { return null; }

    @Override public int onStartCommand(Intent intent, int flags, int startId) {
        String action = intent != null ? intent.getAction() : null;
        if (ACTION_STOP.equals(action)) {
            shutdown();
            return START_NOT_STICKY;
        }
        password = intent != null ? intent.getLongExtra(EXTRA_PASSWORD, 0) : 0;
        startInForeground();
        wantConnected = true;
        main.removeCallbacks(reconnect);
        ble.connect();
        return START_NOT_STICKY;
    }

    @Override public void onDestroy() {
        wantConnected = false;
        main.removeCallbacksAndMessages(null);
        ble.disconnect();
        io.shutdown();
        instance = null;
        super.onDestroy();
    }

    private void shutdown() {
        wantConnected = false;
        connected = false;
        main.removeCallbacksAndMessages(null);
        ble.disconnect();
        HeaterBle.Listener ui = uiListener;
        if (ui != null) {
            ui.onState("Disconnected");
            ui.onDisconnected();
        }
        stopForeground(true);
        stopSelf();
    }

    // ------------------------------------------------------------ polling / reconnect

    private final Runnable poll = new Runnable() {
        @Override public void run() {
            if (!connected) return;
            if (lastSet == null) {
                // runType/setTemp/altitude are needed before the run-state poll can be built.
                ble.send(HeaterProtocol.readSetData());
            } else {
                ble.send(HeaterProtocol.poll(runTypeOf(lastSet), intOf(lastSet, "set_temp"),
                        intOf(lastSet, "altitude")));
            }
            main.postDelayed(this, POLL_MS);
        }
    };

    private final Runnable reconnect = new Runnable() {
        @Override public void run() {
            if (wantConnected && !connected) ble.connect();
        }
    };

    private void scheduleReconnect() {
        if (!wantConnected) return;
        main.removeCallbacks(reconnect);
        main.postDelayed(reconnect, RECONNECT_MS);
    }

    private static int intOf(Map<String, Object> m, String key) {
        Object v = m.get(key);
        return v instanceof Number ? ((Number) v).intValue() : 0;
    }

    /** A run type of 0 means 1, as the vendor app does. */
    private static int runTypeOf(Map<String, Object> m) {
        int rt = intOf(m, "run_type");
        return rt == 0 ? 1 : rt;
    }

    // ------------------------------------------------------------ HeaterBle.Listener

    @Override public void onState(String state) {
        stateText = state;
        boolean working = state.startsWith("Scanning") || state.startsWith("Connecting")
                || state.startsWith("Connected");
        if (!working && !connected) scheduleReconnect();   // not found / failed / Bluetooth off
        updateNotification();
        HeaterBle.Listener ui = uiListener;
        if (ui != null) ui.onState(state);
    }

    @Override public void onReady() {
        connected = true;
        lastSet = null;
        lastRun = null;
        main.removeCallbacks(reconnect);
        ble.send(HeaterProtocol.readBoardInfo(password));
        main.removeCallbacks(poll);
        main.postDelayed(poll, 1000);
        updateNotification();
        HeaterBle.Listener ui = uiListener;
        if (ui != null) ui.onReady();
    }

    @Override public void onFrame(Map<String, Object> f, byte[] raw) {
        Object type = f.get("type");
        if ("set_data".equals(type)) {
            lastSet = f;
        } else if ("run_state".equals(type)) {
            lastRun = f;
            lastRunMs = System.currentTimeMillis();
            Object flame = f.get("flame_temp"), fan = f.get("fan_speed");
            if (flame instanceof Number) FLAME.add(lastRunMs, ((Number) flame).floatValue());
            if (fan instanceof Number) FAN.add(lastRunMs, ((Number) fan).floatValue());
            samples++;
            log(lastRunMs, f);
            updateNotification();
        }
        HeaterBle.Listener ui = uiListener;
        if (ui != null) ui.onFrame(f, raw);
    }

    @Override public void onDisconnected() {
        connected = false;
        main.removeCallbacks(poll);
        updateNotification();
        scheduleReconnect();
        HeaterBle.Listener ui = uiListener;
        if (ui != null) ui.onDisconnected();
    }

    // ------------------------------------------------------------ CSV log

    private void log(long nowMs, Map<String, Object> f) {
        final String row = String.format(Locale.US, "%s,%d,%s,%s,%s%n",
                new SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSSZ", Locale.US).format(new Date(nowMs)),
                nowMs, f.get("flame_temp"), f.get("fan_speed"), f.get("run_state"));
        final String day = new SimpleDateFormat("yyyy-MM-dd", Locale.US).format(new Date(nowMs));
        io.execute(() -> {
            File dir = getExternalFilesDir(null);
            if (dir == null) return;
            File file = new File(dir, "heater-" + day + ".csv");
            boolean fresh = !file.exists();
            try (FileWriter w = new FileWriter(file, true)) {
                if (fresh) w.write("time,epoch_ms,flame_temp_c,fan_rpm,run_state\n");
                w.write(row);
            } catch (IOException ignored) {
                // Storage unavailable: keep collecting for the charts.
            }
        });
    }

    // ------------------------------------------------------------ notification

    private void startInForeground() {
        NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
        if (Build.VERSION.SDK_INT >= 26) {
            nm.createNotificationChannel(new NotificationChannel(CHANNEL, "Heater logging",
                    NotificationManager.IMPORTANCE_LOW));
        }
        Notification n = buildNotification();
        if (Build.VERSION.SDK_INT >= 29) {
            startForeground(NOTIF_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE);
        } else {
            startForeground(NOTIF_ID, n);
        }
    }

    private void updateNotification() {
        if (!wantConnected) return;
        ((NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE))
                .notify(NOTIF_ID, buildNotification());
    }

    private Notification buildNotification() {
        String text;
        if (connected && lastRun != null) {
            text = "Flame " + lastRun.get("flame_temp") + " \u00B0C \u00B7 Fan "
                    + lastRun.get("fan_speed") + " rpm \u00B7 " + samples + " samples logged";
        } else {
            text = stateText;
        }
        PendingIntent open = PendingIntent.getActivity(this, 0,
                new Intent(this, MainActivity.class), PendingIntent.FLAG_IMMUTABLE);
        PendingIntent stop = PendingIntent.getService(this, 1,
                new Intent(this, HeaterService.class).setAction(ACTION_STOP),
                PendingIntent.FLAG_IMMUTABLE);
        Notification.Builder b = Build.VERSION.SDK_INT >= 26
                ? new Notification.Builder(this, CHANNEL) : new Notification.Builder(this);
        return b.setSmallIcon(android.R.drawable.stat_sys_data_bluetooth)
                .setContentTitle("Air Heater logging")
                .setContentText(text)
                .setContentIntent(open)
                .setOngoing(true)
                .addAction(0, "Stop", stop)
                .build();
    }
}
