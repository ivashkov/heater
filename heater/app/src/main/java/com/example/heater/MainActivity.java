package com.example.heater;

import android.Manifest;
import android.app.Activity;
import android.content.Intent;
import android.content.pm.ActivityInfo;
import android.content.pm.PackageManager;
import android.content.res.Configuration;
import android.graphics.Color;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.TextUtils;
import android.view.View;
import android.widget.Button;
import android.widget.EditText;
import android.widget.RadioGroup;
import android.widget.SeekBar;
import android.widget.TextView;
import android.widget.Toast;

import java.util.HashMap;
import java.util.Locale;
import java.util.Map;

public class MainActivity extends Activity implements HeaterBle.Listener {

    private static final int REQ_PERMS = 1;

    private final Handler main = new Handler(Looper.getMainLooper());

    private TextView stateView;
    private EditText password;
    private TextView valueText;
    /** Status widgets, one per heater parameter. */
    private TextView stState, stMode, lblLevel, stLevel, stFan, stFlame, stRoom, stSupply,
            stAltitude, stWarning, stUpdated;
    private int defaultTextColor;
    private RadioGroup modeGroup;
    private Button connectBtn, onBtn, offBtn;
    private View passwordView, rowOnOff, tabMain, tabGraphs;
    private RadioGroup tabBar;
    private ChartView chartFlame, chartFan;
    /** Run-state history for the graphs (kept here so it survives re-inflation). */
    /** One hour of samples (a poll every ~2 s) with some headroom. */
    private final TimeSeries flameSeries = HeaterService.FLAME;
    private final TimeSeries fanSeries = HeaterService.FAN;
    /** Time window shared by both charts (minutes). */
    private int chartWindowMin = 15;
    private boolean showGraphs;
    private SeekBar valueSeek;

    /** Mode selected in the controls (kept outside the widget so it survives re-inflation). */
    private boolean manualSelected = true;
    /** Selected manual level (1..10) and automatic target temperature (8..35 C). */
    private int manualLevel = 5;
    private int autoTemp = 22;
    /** Set while the seek bar is reconfigured in code, so the listener ignores it. */
    private boolean updatingSeek;
    /** Mode/value change waiting for set-data (needs the altitude) to arrive. */
    private boolean pendingApply;

    /** Last heater status text and when it arrived (0 = none since connect). */
    private long lastStatusMs;
    private boolean connected;
    /** Remembered so the UI can be rebuilt after rotation. */
    private String connText = "Disconnected";
    private Map<String, Object> lastRun;
    /** Newest mode/value shown in the status rows (from set-data or run-state), -1 = none. */
    private int shownRt = -1, shownVal;
    /** Configuration the current layout was inflated for. */
    private Configuration appliedConfig;
    /** Controls (mode switch, slider) follow the heater once after each connect. */
    private boolean controlsSynced;
    /** Scanning or connecting (the Connect button is greyed meanwhile). */
    private boolean busy;
    /** Heater run state from the latest 0x5A frame, or -1 when unknown. */
    private int runState = -1;
    private long connectedAtMs;

    private final Runnable ticker = new Runnable() {
        @Override public void run() {
            renderStatus();
            main.postDelayed(this, 1000);
        }
    };

    /** Latest set-data (0xA5) values, needed to build control frames. */
    private Map<String, Object> lastSet;
    /** Control command waiting for set-data to arrive, or 0. */
    private int pendingCmd;

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        setContentView(R.layout.activity_main);
        bindViews();
        appliedConfig = new Configuration(getResources().getConfiguration());
        restoreUi();
        // The connection lives in HeaterService and keeps running after this activity closes.
        HeaterService.uiListener = this;
        if (HeaterService.isConnected()) {
            setConnection("Connected");
            onReady();                       // picks up the service's cached state
        } else if (HeaterService.isRunning()) {
            onState(HeaterService.stateText());
        }
    }

    /** Changes that pick different layout resources or sizes; keyboard/uiMode changes do not. */
    private static final int RELAYOUT_CHANGES = ActivityInfo.CONFIG_ORIENTATION
            | ActivityInfo.CONFIG_SCREEN_SIZE | ActivityInfo.CONFIG_SMALLEST_SCREEN_SIZE
            | ActivityInfo.CONFIG_SCREEN_LAYOUT | ActivityInfo.CONFIG_DENSITY
            | ActivityInfo.CONFIG_FONT_SCALE | ActivityInfo.CONFIG_LOCALE
            | ActivityInfo.CONFIG_LAYOUT_DIRECTION;

    /** Rotation is handled here so the activity (and the BLE connection) is not recreated. */
    @Override
    public void onConfigurationChanged(Configuration cfg) {
        super.onConfigurationChanged(cfg);
        int diff = appliedConfig.diff(cfg);
        appliedConfig = new Configuration(cfg);
        if ((diff & RELAYOUT_CHANGES) == 0) return;   // e.g. keyboard: keep focus and IME
        String pw = password.getText().toString();
        setContentView(R.layout.activity_main);       // loads layout/ or layout-land/
        bindViews();
        password.setText(pw);
        restoreUi();
    }

    /** Finds the widgets of the current layout and attaches the listeners. */
    private void bindViews() {
        stateView = findViewById(R.id.state);
        password = findViewById(R.id.password);
        stState = findViewById(R.id.stState);
        stMode = findViewById(R.id.stMode);
        lblLevel = findViewById(R.id.lblLevel);
        stLevel = findViewById(R.id.stLevel);
        stFan = findViewById(R.id.stFan);
        stFlame = findViewById(R.id.stFlame);
        stRoom = findViewById(R.id.stRoom);
        stSupply = findViewById(R.id.stSupply);
        stAltitude = findViewById(R.id.stAltitude);
        stWarning = findViewById(R.id.stWarning);
        stUpdated = findViewById(R.id.stUpdated);
        defaultTextColor = stState.getCurrentTextColor();
        connectBtn = findViewById(R.id.connect);
        onBtn = findViewById(R.id.on);
        offBtn = findViewById(R.id.off);
        passwordView = password;
        tabBar = findViewById(R.id.tabs);
        tabMain = findViewById(R.id.tabMain);
        tabGraphs = findViewById(R.id.tabGraphs);
        chartFlame = findViewById(R.id.chartFlame);
        chartFan = findViewById(R.id.chartFan);
        chartFlame.configure("Flame temperature", "\u00B0C", Color.parseColor("#D84315"), 20f, flameSeries);
        chartFan.configure("Fan speed", "rpm", Color.parseColor("#1565C0"), 500f, fanSeries);
        ChartView.WindowListener sharedWindow = m -> {
            chartWindowMin = m;
            chartFlame.setWindowMinutes(m);
            chartFan.setWindowMinutes(m);
        };
        chartFlame.setWindowListener(sharedWindow);
        chartFan.setWindowListener(sharedWindow);
        chartFlame.setWindowMinutes(chartWindowMin);
        chartFan.setWindowMinutes(chartWindowMin);
        tabBar.check(showGraphs ? R.id.tabBtnGraphs : R.id.tabBtnControl);
        tabBar.setOnCheckedChangeListener((g, id) -> {
            showGraphs = id == R.id.tabBtnGraphs;
            updateVisibility();
        });
        rowOnOff = findViewById(R.id.rowOnOff);
        valueText = findViewById(R.id.valueText);
        modeGroup = findViewById(R.id.mode);
        valueSeek = findViewById(R.id.valueSeek);
        connectBtn.setOnClickListener(v -> {
            if (connected) {
                startService(new Intent(this, HeaterService.class)
                        .setAction(HeaterService.ACTION_STOP));
                resetConnectionUi();
                setConnection("Disconnected");
            } else if (hasPermissions()) {
                startCollecting();
            } else {
                requestPermissions();
            }
        });
        onBtn.setOnClickListener(v -> control(HeaterProtocol.CMD_ON));
        offBtn.setOnClickListener(v -> control(HeaterProtocol.CMD_OFF));

        modeGroup.check(manualSelected ? R.id.modeManual : R.id.modeAuto);
        modeGroup.setOnCheckedChangeListener((g, id) -> {
            manualSelected = id == R.id.modeManual;
            configureSeek();
        });
        valueSeek.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override public void onProgressChanged(SeekBar bar, int progress, boolean fromUser) {
                if (updatingSeek) return;
                if (isManual()) manualLevel = progress + 1; else autoTemp = progress + 8;
                updateValueText();
            }
            @Override public void onStartTrackingTouch(SeekBar bar) { }
            @Override public void onStopTrackingTouch(SeekBar bar) { }
        });
        ((Button) findViewById(R.id.apply)).setOnClickListener(v -> applyModeValue());
        ((Button) findViewById(R.id.minus)).setOnClickListener(v ->
                valueSeek.setProgress(Math.max(0, valueSeek.getProgress() - 1)));
        ((Button) findViewById(R.id.plus)).setOnClickListener(v ->
                valueSeek.setProgress(Math.min(valueSeek.getMax(), valueSeek.getProgress() + 1)));
    }

    /** Re-applies the remembered state to freshly inflated widgets. */
    private void restoreUi() {
        setConnection(connText);
        clearStatus();
        configureSeek();
        if (!connected) {
            updateVisibility();
            return;
        }
        int rt = shownRt, val = shownVal;          // newest mode, may be newer than lastRun
        if (lastRun != null) applyStatus(lastRun);
        if (rt >= 0) showMode(rt, val);
        renderStatus();                            // also "waiting for data..." and visibility
    }

    @Override
    protected void onDestroy() {
        // Leave the service (and the BLE connection) running; it keeps logging.
        if (HeaterService.uiListener == this) HeaterService.uiListener = null;
        main.removeCallbacks(ticker);
        super.onDestroy();
    }

    private void startCollecting() {
        Intent i = new Intent(this, HeaterService.class)
                .setAction(HeaterService.ACTION_START)
                .putExtra(HeaterService.EXTRA_PASSWORD, parsePassword());
        if (Build.VERSION.SDK_INT >= 26) startForegroundService(i); else startService(i);
    }

    // ------------------------------------------------------------ actions

    private long parsePassword() {
        String s = password.getText().toString().trim();
        if (TextUtils.isEmpty(s)) return 0;
        try { return Long.parseLong(s) & 0xFFFFFFFFL; } catch (NumberFormatException e) { return 0; }
    }

    /**
     * Turns the heater on/off while preserving runType/setTemp/altitude. If we have no
     * set-data yet, request it and send the command when it arrives.
     */
    private void control(int cmd) {
        if (!HeaterService.isConnected()) {
            toast("Not connected");
            return;
        }
        if (lastSet == null) {
            pendingCmd = cmd;
            HeaterService.send(HeaterProtocol.readSetData());
            toast("Reading current settings first...");
            return;
        }
        sendControl(cmd);
    }

    /** Like {@link #intOfRaw}, but a run type of 0 means 1 (as the vendor app does). */
    private static int intOf(Map<String, Object> m, String key, int dflt) {
        int n = intOfRaw(m, key, dflt);
        return n == 0 && "run_type".equals(key) ? 1 : n;
    }

    private boolean isManual() {
        return manualSelected;
    }

    /** Re-ranges the slider for the selected mode: levels 1..10 (manual) or 8..35 C (auto). */
    private void configureSeek() {
        updatingSeek = true;
        if (isManual()) {
            valueSeek.setMax(9);
            valueSeek.setProgress(manualLevel - 1);
        } else {
            valueSeek.setMax(27);
            valueSeek.setProgress(autoTemp - 8);
        }
        updatingSeek = false;
        updateValueText();
    }

    private void updateValueText() {
        if (isManual()) {
            valueText.setText("Level " + manualLevel + " (value "
                    + HeaterProtocol.levelValue(manualLevel) + ")");
        } else {
            valueText.setText("Target " + autoTemp + " \u00B0C");
        }
    }

    /** Sends the selected run type and value (command 0x51). Needs the altitude from set-data. */
    private void applyModeValue() {
        if (!HeaterService.isConnected()) {
            toast("Not connected");
            return;
        }
        if (lastSet == null) {
            pendingApply = true;
            HeaterService.send(HeaterProtocol.readSetData());
            toast("Reading current settings first...");
            return;
        }
        sendModeValue();
    }

    private void sendModeValue() {
        int runType = isManual() ? HeaterProtocol.RUN_MANUAL : HeaterProtocol.RUN_AUTO;
        int value = isManual() ? HeaterProtocol.levelValue(manualLevel) : autoTemp;
        int alt = intOf(lastSet, "altitude", 0);
        HeaterService.send(HeaterProtocol.control(HeaterProtocol.CMD_SET, runType, value, alt));
        // Keep the poll frames consistent with what we just set.
        lastSet = new HashMap<>(lastSet);
        lastSet.put("run_type", runType);
        lastSet.put("set_temp", value);
        HeaterService.updateLastSet(lastSet);
        String what = "Sent: " + (isManual() ? "manual level " + manualLevel + " (value " + value + ")"
                : "automatic, target " + value + " \u00B0C");
        toast(what);
    }

    /** Fills every status widget from a 0x5A run-state frame (what the heater reports). */
    private void updateStatus(Map<String, Object> f) {
        lastRun = f;
        // The service already added this sample to the shared series (and the CSV log).
        chartFlame.invalidate();
        chartFan.invalidate();
        applyStatus(f);
        runState = intOfRaw(f, "run_state", -1);
        lastStatusMs = System.currentTimeMillis();
        renderStatus();                            // includes updateVisibility()
    }

    /** Puts the values of a run-state frame into the widgets (no state side effects). */
    private void applyStatus(Map<String, Object> f) {
        int state = intOfRaw(f, "run_state", -1);
        int warn = intOfRaw(f, "warn_state", 0);
        stState.setText(runStateName(state) + " (" + state + ")");
        showMode(intOfRaw(f, "run_type", -1), intOfRaw(f, "set_temp", 0));
        stFan.setText(withUnit(f.get("fan_speed"), " rpm"));
        stFlame.setText(withUnit(f.get("flame_temp"), " \u00B0C"));
        stRoom.setText(withUnit(f.get("room_temp"), " \u00B0C"));
        Object supply = f.get("supply_voltage");
        stSupply.setText(supply instanceof Number
                ? String.format(Locale.US, "%.1f V", ((Number) supply).intValue() / 10.0) : "-");
        Object alt = f.get("altitude");
        if (alt == null && lastSet != null) alt = lastSet.get("altitude");  // short frames
        stAltitude.setText(withUnit(alt, " m"));
        stWarning.setText(warn == 0 ? "none" : "code " + warn);
        stWarning.setTextColor(warn == 0 ? defaultTextColor : Color.parseColor("#C62828"));
    }

    /** Mode and level/target rows; moves the controls to match the heater once per connect. */
    private void showMode(int rt, int val) {
        if (rt == HeaterProtocol.RUN_MANUAL || rt == HeaterProtocol.RUN_AUTO) {
            shownRt = rt;
            shownVal = val;
        }
        if (rt == HeaterProtocol.RUN_MANUAL) {
            stMode.setText("Manual");
            lblLevel.setText("Level");
            stLevel.setText(HeaterProtocol.valueLevel(val) + " of 10 (value " + val + ")");
        } else if (rt == HeaterProtocol.RUN_AUTO) {
            stMode.setText("Automatic");
            lblLevel.setText("Target temperature");
            stLevel.setText(val + " \u00B0C");
        } else {
            return;
        }
        if (!controlsSynced) {
            controlsSynced = true;
            if (rt == HeaterProtocol.RUN_MANUAL) manualLevel = HeaterProtocol.valueLevel(val);
            else autoTemp = Math.max(8, Math.min(35, val));
            int wanted = rt == HeaterProtocol.RUN_MANUAL ? R.id.modeManual : R.id.modeAuto;
            if (modeGroup.getCheckedRadioButtonId() != wanted) {
                modeGroup.check(wanted);               // listener re-configures the slider
            } else {
                configureSeek();
            }
        }
    }

    private void clearStatus() {
        for (TextView t : new TextView[]{stState, stMode, stLevel, stFan, stFlame, stRoom,
                stSupply, stAltitude, stWarning, stUpdated}) {
            t.setText("-");
        }
        lblLevel.setText("Level");
        stWarning.setTextColor(defaultTextColor);
        stUpdated.setTextColor(defaultTextColor);
    }

    private static String withUnit(Object v, String unit) {
        return v == null ? "-" : v + unit;
    }

    private static int intOfRaw(Map<String, Object> m, String key, int dflt) {
        Object v = m.get(key);
        return v instanceof Number ? ((Number) v).intValue() : dflt;
    }

    private void sendControl(int cmd) {
        int runType = intOf(lastSet, "run_type", 1);
        int temp = intOf(lastSet, "set_temp", 0);
        int alt = intOf(lastSet, "altitude", 0);
        HeaterService.send(HeaterProtocol.control(cmd, runType, temp, alt));
        String what = cmd == HeaterProtocol.CMD_ON ? "Sent: turn on" : "Sent: turn off";
        toast(what);
    }

    // ------------------------------------------------------------ BLE callbacks

    @Override public void onState(String state) {
        busy = state.startsWith("Scanning") || state.startsWith("Connecting");
        setConnection(state);
        updateVisibility();
    }

    /**
     * Shows only what makes sense for the current connection and heater state:
     * connect/password while disconnected; status, mode controls and the on/off button
     * that fits the heater's run state once connected.
     */
    private void updateVisibility() {
        boolean showOn = false, showOff = false, onEnabled = true;
        String onText = "Turn on";
        if (connected) {
            if (runState == 0) {
                showOn = true;
            } else if (runState == 7 || runState == 8) {      // shutting down / cooling
                showOn = true;
                onEnabled = false;
                onText = "Cooling down...";
            } else if (runState > 0) {                         // starting or running
                showOff = true;
            } else if (System.currentTimeMillis() - connectedAtMs > 6000) {
                showOn = true;                                  // no run state: allow both
                showOff = true;
            }
        }
        onBtn.setText(onText);
        onBtn.setEnabled(onEnabled);
        onBtn.setVisibility(showOn ? View.VISIBLE : View.GONE);
        offBtn.setVisibility(showOff ? View.VISIBLE : View.GONE);
        rowOnOff.setVisibility(showOn || showOff ? View.VISIBLE : View.GONE);
        tabBar.setVisibility(connected ? View.VISIBLE : View.GONE);
        tabMain.setVisibility(connected && !showGraphs ? View.VISIBLE : View.GONE);
        tabGraphs.setVisibility(connected && showGraphs ? View.VISIBLE : View.GONE);
        passwordView.setVisibility(connected ? View.GONE : View.VISIBLE);
        connectBtn.setText(connected ? "Disconnect" : busy ? "Connecting..." : "Connect");
        connectBtn.setEnabled(connected || !busy);
    }

    /** Back to the not-connected screen (also used for a user-requested disconnect). */
    private void resetConnectionUi() {
        main.removeCallbacks(ticker);
        connected = false;
        busy = false;
        runState = -1;
        lastRun = null;
        shownRt = -1;
        lastSet = null;
        lastStatusMs = 0;
        clearStatus();
        updateVisibility();
    }

    /** Connection line: green when connected, amber while working on it, red otherwise. */
    private void setConnection(String text) {
        connText = text;
        int color;
        if (text.startsWith("Connected")) color = Color.parseColor("#2E7D32");
        else if (text.startsWith("Scanning") || text.startsWith("Connecting")
                || text.startsWith("Notifications not confirmed")) color = Color.parseColor("#EF6C00");
        else color = Color.parseColor("#C62828");
        stateView.setTextColor(color);
        stateView.setText("\u25CF " + text);
    }

    private static String runStateName(int s) {
        switch (s) {
            case 0: return "Off";
            case 1: return "Starting (fan)";
            case 2: return "Igniter heating";
            case 4: return "Ignition";
            case 5: return "Burning";
            case 7: return "Shutting down";
            case 8: return "Cooling down";
            default: return "State";
        }
    }

    /** Keeps the "Last update" row current; flags a stalled link. */
    private void renderStatus() {
        if (!connected) return;
        updateVisibility();                       // time-based: both buttons after 6 s without data
        if (lastStatusMs == 0) {
            stUpdated.setText("waiting for data...");
            return;
        }
        long age = (System.currentTimeMillis() - lastStatusMs) / 1000;
        boolean stale = age > 8;
        stUpdated.setText(stale ? "NO DATA for " + age + " s" : age + " s ago");
        stUpdated.setTextColor(stale ? Color.parseColor("#C62828") : defaultTextColor);
    }

    @Override public void onReady() {
        lastSet = HeaterService.lastSet();
        pendingApply = false;
        connected = true;
        busy = false;
        runState = -1;
        connectedAtMs = System.currentTimeMillis();
        controlsSynced = false;
        lastRun = null;
        shownRt = -1;
        clearStatus();
        lastStatusMs = 0;
        // Attaching to a service that has been collecting: show what it already has.
        Map<String, Object> run = HeaterService.lastRun();
        if (run != null) {
            lastRun = run;
            applyStatus(run);
            runState = intOfRaw(run, "run_state", -1);
            lastStatusMs = HeaterService.lastRunMs();
        }
        if (lastSet != null) showMode(intOfRaw(lastSet, "run_type", -1), intOfRaw(lastSet, "set_temp", 0));
        updateVisibility();
        main.removeCallbacks(ticker);
        main.post(ticker);
    }

    @Override public void onFrame(Map<String, Object> f, byte[] raw) {
        if ("set_data".equals(f.get("type"))) {
            lastSet = f;
            showMode(intOfRaw(f, "run_type", -1), intOfRaw(f, "set_temp", 0));
            if (pendingCmd != 0) {
                int cmd = pendingCmd;
                pendingCmd = 0;
                sendControl(cmd);
            }
            if (pendingApply) {
                pendingApply = false;
                sendModeValue();
            }
        } else if ("run_state".equals(f.get("type"))) {
            updateStatus(f);
        }
    }

    @Override public void onDisconnected() {
        resetConnectionUi();
        setConnection("Disconnected");
    }

    private void toast(String s) {
        Toast.makeText(this, s, Toast.LENGTH_SHORT).show();
    }

    // ------------------------------------------------------------ permissions

    private String[] neededPermissions() {
        if (Build.VERSION.SDK_INT >= 33) {
            // Notifications are optional (the service still runs without), but ask once.
            return new String[]{Manifest.permission.BLUETOOTH_SCAN,
                    Manifest.permission.BLUETOOTH_CONNECT,
                    Manifest.permission.POST_NOTIFICATIONS};
        }
        return blePermissions();
    }

    private String[] blePermissions() {
        if (Build.VERSION.SDK_INT >= 31) {
            return new String[]{Manifest.permission.BLUETOOTH_SCAN,
                    Manifest.permission.BLUETOOTH_CONNECT};
        }
        return new String[]{Manifest.permission.ACCESS_FINE_LOCATION};
    }

    private boolean hasPermissions() {
        for (String p : blePermissions()) {
            if (checkSelfPermission(p) != PackageManager.PERMISSION_GRANTED) return false;
        }
        return true;
    }

    private void requestPermissions() {
        requestPermissions(neededPermissions(), REQ_PERMS);
    }

    @Override
    public void onRequestPermissionsResult(int code, String[] perms, int[] results) {
        super.onRequestPermissionsResult(code, perms, results);
        if (code == REQ_PERMS && hasPermissions()) startCollecting();
        else setConnection("Bluetooth permission denied");
    }
}
