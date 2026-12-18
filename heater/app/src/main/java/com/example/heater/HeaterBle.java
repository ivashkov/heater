package com.example.heater;

import android.annotation.SuppressLint;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothGatt;
import android.bluetooth.BluetoothGattCallback;
import android.bluetooth.BluetoothGattCharacteristic;
import android.bluetooth.BluetoothGattDescriptor;
import android.bluetooth.BluetoothGattService;
import android.bluetooth.BluetoothProfile;
import android.bluetooth.le.BluetoothLeScanner;
import android.bluetooth.le.ScanCallback;
import android.bluetooth.le.ScanFilter;
import android.bluetooth.le.ScanResult;
import android.bluetooth.le.ScanSettings;
import android.content.Context;
import android.os.Handler;
import android.os.Looper;

import java.util.ArrayDeque;
import java.util.Collections;
import java.util.Map;
import java.util.Queue;
import java.util.UUID;

/**
 * BLE client for the heater: scan by name, connect, enable notifications,
 * queue writes in 20-byte chunks and deliver parsed frames. Callbacks run on the main thread.
 *
 * Permissions must already be granted by the caller.
 */
@SuppressLint("MissingPermission")
public class HeaterBle {

    public interface Listener {
        void onState(String state);
        void onReady();
        void onFrame(Map<String, Object> frame, byte[] raw);
        void onDisconnected();
    }

    private static final UUID SVC = UUID.fromString(HeaterProtocol.SERVICE);
    private static final UUID FFF1 = UUID.fromString(HeaterProtocol.FFF1);
    private static final UUID FFF2 = UUID.fromString(HeaterProtocol.FFF2);
    private static final UUID CCCD = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb");
    private static final int CHUNK = 20;
    private static final long CHUNK_DELAY_MS = 100;
    private static final long SCAN_TIMEOUT_MS = 12000;

    private final Context ctx;
    private volatile Listener listener;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final HeaterProtocol.Reassembler reasm = new HeaterProtocol.Reassembler();
    private final Queue<byte[]> writeQueue = new ArrayDeque<>();

    private BluetoothLeScanner scanner;
    private BluetoothGatt gatt;
    private BluetoothGattCharacteristic notifyChar;
    private BluetoothGattCharacteristic writeChar;
    private boolean triedFallback;
    private boolean notifyReady;
    private int layoutAttempt;           // incremented per selectLayout; guards the watchdog
    private static final long NOTIFY_TIMEOUT_MS = 6000;
    private boolean writing;
    private boolean discovering;
    private static final int MTU_REQUEST = 247;
    private boolean scanning;

    public HeaterBle(Context ctx, Listener listener) {
        this.ctx = ctx.getApplicationContext();
        this.listener = listener;
    }

    /** Replaces the callback target (the service stays connected while the UI comes and goes). */
    public void setListener(Listener l) {
        listener = l;
    }

    public boolean isConnected() {
        return gatt != null && writeChar != null;
    }

    // ------------------------------------------------------------ scan / connect

    public void connect() {
        BluetoothAdapter adapter = ((android.bluetooth.BluetoothManager)
                ctx.getSystemService(Context.BLUETOOTH_SERVICE)).getAdapter();
        if (adapter == null || !adapter.isEnabled()) {
            listener.onState("Bluetooth is off");
            return;
        }
        disconnect();
        scanner = adapter.getBluetoothLeScanner();
        scanning = true;
        listener.onState("Scanning for \"" + HeaterProtocol.DEVICE_NAME + "\"...");
        // A name filter is required: Android pauses unfiltered scans while the screen is off,
        // which would stop background reconnects.
        ScanFilter byName = new ScanFilter.Builder().setDeviceName(HeaterProtocol.DEVICE_NAME).build();
        ScanSettings settings = new ScanSettings.Builder()
                .setScanMode(ScanSettings.SCAN_MODE_BALANCED).build();
        scanner.startScan(Collections.singletonList(byName), settings, scanCallback);
        main.postDelayed(() -> {
            if (scanning) {
                stopScan();
                listener.onState("Device not found");
            }
        }, SCAN_TIMEOUT_MS);
    }

    private void stopScan() {
        scanning = false;
        if (scanner != null) {
            try { scanner.stopScan(scanCallback); } catch (Exception ignored) { }
        }
    }

    private final ScanCallback scanCallback = new ScanCallback() {
        @Override public void onScanResult(int type, ScanResult r) {
            String name = r.getScanRecord() != null ? r.getScanRecord().getDeviceName() : null;
            if (name == null) name = r.getDevice().getName();
            if (!HeaterProtocol.DEVICE_NAME.equals(name) || !scanning) return;
            stopScan();
            listener.onState("Connecting to " + r.getDevice().getAddress() + "...");
            triedFallback = false;
            notifyReady = false;
            gatt = r.getDevice().connectGatt(ctx, false, gattCallback,
                    BluetoothDevice.TRANSPORT_LE);
        }

        @Override public void onScanFailed(int errorCode) {
            scanning = false;
            listener.onState("Scan failed: " + errorCode);
        }
    };

    public void disconnect() {
        stopScan();
        main.removeCallbacksAndMessages(null);
        writeQueue.clear();
        writing = false;
        notifyChar = writeChar = null;
        if (gatt != null) {
            gatt.close();
            gatt = null;
        }
    }

    // ------------------------------------------------------------ GATT

    private final BluetoothGattCallback gattCallback = new BluetoothGattCallback() {
        @Override
        public void onConnectionStateChange(BluetoothGatt g, int status, int newState) {
            if (newState == BluetoothProfile.STATE_CONNECTED) {
                // The heater's replies are up to 39 bytes; the default MTU of 23 cannot carry them.
                discovering = false;
                boolean ok = g.requestMtu(MTU_REQUEST);
                if (ok) main.postDelayed(() -> startDiscovery(g), 3000);   // fallback if no callback
                else main.post(() -> startDiscovery(g));
            } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                main.post(() -> {
                    disconnect();
                    listener.onDisconnected();
                });
            }
        }

        @Override
        public void onMtuChanged(BluetoothGatt g, int mtu, int status) {
            main.post(() -> startDiscovery(g));
        }

        @Override
        public void onServicesDiscovered(BluetoothGatt g, int status) {
            BluetoothGattService svc = g.getService(SVC);
            if (svc == null) {
                main.post(() -> listener.onState("Service FFF0 not found"));
                return;
            }
            // Old layout first: notify FFF1, write FFF2. Fall back to the reverse.
            selectLayout(g, svc, false);
        }

        @Override
        public void onDescriptorWrite(BluetoothGatt g, BluetoothGattDescriptor d, int status) {
            if (status == BluetoothGatt.GATT_SUCCESS) {
                notifyReady = true;
                main.post(() -> {
                    listener.onState("Connected");
                    listener.onReady();
                });
            } else if (!triedFallback) {
                triedFallback = true;
                BluetoothGattService svc = g.getService(SVC);
                if (svc != null) selectLayout(g, svc, true);
            } else {
                main.post(() -> listener.onState("Could not enable notifications"));
            }
        }

        @Override
        public void onCharacteristicChanged(BluetoothGatt g, BluetoothGattCharacteristic c) {
            final byte[] chunk = c.getValue();
            if (chunk == null) return;
            final byte[] frame = reasm.feed(chunk);
            if (frame != null) {
                final Map<String, Object> parsed = HeaterProtocol.parse(frame);
                main.post(() -> listener.onFrame(parsed, frame));
            }
        }
    };

    private void startDiscovery(BluetoothGatt g) {
        if (discovering || gatt == null || g != gatt) return;
        discovering = true;
        g.discoverServices();
    }

    private void selectLayout(BluetoothGatt g, BluetoothGattService svc, boolean reversed) {
        final int attempt = ++layoutAttempt;
        notifyChar = svc.getCharacteristic(reversed ? FFF2 : FFF1);
        writeChar = svc.getCharacteristic(reversed ? FFF1 : FFF2);
        if (notifyChar == null || writeChar == null) {
            main.post(() -> listener.onState("FFF1/FFF2 characteristics missing"));
            return;
        }
        // The vendor app sends ATT Write Commands (no response); confirmed in an HCI snoop capture.
        writeChar.setWriteType(BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE);
        g.setCharacteristicNotification(notifyChar, true);
        BluetoothGattDescriptor cccd = notifyChar.getDescriptor(CCCD);
        if (cccd == null) {
            if (!triedFallback) {
                triedFallback = true;
                selectLayout(g, svc, !reversed);
                return;
            }
            main.post(() -> listener.onState("Notify descriptor missing"));
            return;
        }
        cccd.setValue(BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE);
        g.writeDescriptor(cccd);
        // Watchdog: if no onDescriptorWrite arrives, try the other layout once.
        main.postDelayed(() -> {
            if (notifyReady || attempt != layoutAttempt || gatt == null) return;
            if (!triedFallback) {
                triedFallback = true;
                BluetoothGattService sv = gatt.getService(SVC);
                if (sv != null) selectLayout(gatt, sv, !reversed);
            } else {
                listener.onState("Notifications not confirmed");
            }
        }, NOTIFY_TIMEOUT_MS);
    }

    // ------------------------------------------------------------ writing

    /** Queues a frame; it is sent in 20-byte chunks, 100 ms apart. */
    public void send(byte[] frame) {
        if (!isConnected()) return;
        for (int i = 0; i < frame.length; i += CHUNK) {
            int n = Math.min(CHUNK, frame.length - i);
            byte[] part = new byte[n];
            System.arraycopy(frame, i, part, 0, n);
            writeQueue.add(part);
        }
        if (!writing) {
            writing = true;
            pump();
        }
    }

    private void pump() {
        byte[] part = writeQueue.poll();
        if (part == null || writeChar == null || gatt == null) {
            writing = false;
            return;
        }
        writeChar.setValue(part);
        gatt.writeCharacteristic(writeChar);
        main.postDelayed(this::pump, CHUNK_DELAY_MS);
    }
}
