package com.example.heater;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.TimeZone;

/**
 * Frame building and parsing for the Air Heater BLE protocol (see heater-protocol.md).
 * Pure Java: no Android dependencies.
 */
public final class HeaterProtocol {
    private HeaterProtocol() {}

    public static final String DEVICE_NAME = "Air Heater";
    public static final String SERVICE = "0000fff0-0000-1000-8000-00805f9b34fb";
    public static final String FFF1 = "0000fff1-0000-1000-8000-00805f9b34fb";
    public static final String FFF2 = "0000fff2-0000-1000-8000-00805f9b34fb";

    public static final int CMD_ON = 0x5A;
    public static final int CMD_OFF = 0x5C;
    public static final int CMD_RESET_OIL = 0x50;
    /** Change run type / set value (the vendor app's "apply setting" command). */
    public static final int CMD_SET = 0x51;

    /** Run types: 1 = manual (level), 2 = automatic (room temperature). */
    public static final int RUN_MANUAL = 1;
    public static final int RUN_AUTO = 2;

    /** Manual-mode level 1..10 -> set value 8, 11, ... 35 (level 1 = 8 is rejected by the test heater). */
    public static int levelValue(int level) {
        return 8 + 3 * (Math.max(1, Math.min(10, level)) - 1);
    }

    /** Inverse of {@link #levelValue}: set value -> level 1..10. */
    public static int valueLevel(int value) {
        return Math.max(1, Math.min(10, (value - 8) / 3 + 1));
    }

    public static final int T_RUN_STATE = 0x5A;
    public static final int T_CONFIG = 0x5C;
    public static final int T_BOARD_INFO = 0x5D;
    public static final int T_SET_DATA = 0xA5;

    // ------------------------------------------------------------ framing

    /** CRC-16/Modbus (init 0xFFFF, poly 0xA001). */
    public static int crc16(byte[] d, int len) {
        int crc = 0xFFFF;
        for (int i = 0; i < len; i++) {
            crc ^= d[i] & 0xFF;
            for (int b = 0; b < 8; b++) {
                crc = (crc & 1) != 0 ? (crc >>> 1) ^ 0xA001 : crc >>> 1;
            }
        }
        return crc & 0xFFFF;
    }

    /** Appends the CRC, high byte first (the app's byte order). */
    private static byte[] withCrc(byte[] body) {
        byte[] out = new byte[body.length + 2];
        System.arraycopy(body, 0, out, 0, body.length);
        int crc = crc16(body, body.length);
        out[body.length] = (byte) (crc >>> 8);
        out[body.length + 1] = (byte) crc;
        return out;
    }

    /** unix seconds + local UTC offset, as the app sends it. */
    static long timestamp(long nowMillis) {
        long off = TimeZone.getDefault().getOffset(nowMillis);
        return ((nowMillis + off) / 1000L) & 0xFFFFFFFFL;
    }

    private static void putU32(byte[] b, int off, long v) {
        b[off] = (byte) (v >>> 24);
        b[off + 1] = (byte) (v >>> 16);
        b[off + 2] = (byte) (v >>> 8);
        b[off + 3] = (byte) v;
    }

    /** 29 0D 5D 00 [ts:4] [pw:4] 01 [crc:2] */
    public static byte[] readBoardInfo(long password) {
        return readBoardInfo(password, System.currentTimeMillis());
    }

    static byte[] readBoardInfo(long password, long nowMillis) {
        byte[] b = new byte[13];
        b[0] = 0x29; b[1] = 0x0D; b[2] = 0x5D; b[3] = 0;
        putU32(b, 4, timestamp(nowMillis));
        putU32(b, 8, password);
        b[12] = 1;
        return withCrc(b);
    }

    /** 29 0D 5C 00 [ts:4] [pw:4] 01 [crc:2]  (replies with 0x5C config) */
    public static byte[] readConfig(long password) {
        byte[] b = new byte[13];
        b[0] = 0x29; b[1] = 0x0D; b[2] = 0x5C; b[3] = 0;
        putU32(b, 4, timestamp(System.currentTimeMillis()));
        putU32(b, 8, password);
        b[12] = 1;
        return withCrc(b);
    }

    /** 29 0D FF 00 [ts:4] 00 00 00 00 01 [crc:2] */
    public static byte[] readSetData() {
        return readSetData(System.currentTimeMillis());
    }

    static byte[] readSetData(long nowMillis) {
        byte[] b = new byte[13];
        b[0] = 0x29; b[1] = 0x0D; b[2] = (byte) 0xFF; b[3] = 0;
        putU32(b, 4, timestamp(nowMillis));
        b[12] = 1;
        return withCrc(b);
    }

    /** A5 09 01 [cmd] [runType] [setTemp] [alt:2] 01 [crc:2] */
    public static byte[] control(int cmd, int runType, int setTemp, int altitude) {
        byte[] b = new byte[9];
        b[0] = (byte) 0xA5; b[1] = 0x09; b[2] = 0x01;
        b[3] = (byte) cmd;
        b[4] = (byte) runType;
        b[5] = (byte) setTemp;
        b[6] = (byte) (altitude >>> 8);
        b[7] = (byte) altitude;
        b[8] = 1;
        return withCrc(b);
    }

    /**
     * Run-state poll: a control frame with cmd 0. The heater answers with 0x5A;
     * the vendor app sends this every 3 s with the last-read runType/setTemp/altitude.
     */
    public static byte[] poll(int runType, int setTemp, int altitude) {
        return control(0, runType, setTemp, altitude);
    }

    /** 28 0C 01 [tUnit] [altUnit] FF [voice] 00 00 00 00 01 [crc:2] */
    public static byte[] setUnits(int tUnit, int altUnit, int voice) {
        byte[] b = new byte[12];
        b[0] = 0x28; b[1] = 0x0C; b[2] = 0x01;
        b[3] = (byte) tUnit;
        b[4] = (byte) altUnit;
        b[5] = (byte) 0xFF;
        b[6] = (byte) voice;
        b[11] = 1;
        return withCrc(b);
    }

    // ------------------------------------------------------------ parsing

    /**
     * Collects notification fragments into whole frames. A frame is complete when
     * its length byte (byte 1) equals total size minus 2.
     */
    public static final class Reassembler {
        private byte[] buf = new byte[0];

        /** @return a complete frame, or null if more data is needed. */
        public synchronized byte[] feed(byte[] chunk) {
            byte[] merged = new byte[buf.length + chunk.length];
            System.arraycopy(buf, 0, merged, 0, buf.length);
            System.arraycopy(chunk, 0, merged, buf.length, chunk.length);
            buf = merged;
            if (buf.length < 2) return null;
            int expect = buf[1] & 0xFF;
            int have = buf.length - 2;
            if (expect == have) {
                byte[] frame = buf;
                buf = new byte[0];
                return frame;
            }
            if (expect < have) {          // stale/garbled: resync on this chunk
                buf = chunk.clone();
                if (buf.length >= 2 && (buf[1] & 0xFF) == buf.length - 2) {
                    byte[] frame = buf;
                    buf = new byte[0];
                    return frame;
                }
            }
            return null;
        }
    }

    private static int u(byte[] b, int off, int n) {
        int v = 0;
        for (int i = 0; i < n; i++) v = (v << 8) | (b[off + i] & 0xFF);
        return v;
    }

    private static int s16(byte[] b, int off) {
        return (short) u(b, off, 2);
    }

    /** Parses a complete response frame into an ordered field map ("type" first). */
    public static Map<String, Object> parse(byte[] f) {
        Map<String, Object> m = new LinkedHashMap<>();
        int t = f[0] & 0xFF;
        try {
            switch (t) {
                case T_RUN_STATE:
                    m.put("type", "run_state");
                    m.put("run_state", u(f, 3, 1));
                    int warn = u(f, 4, 1);
                    m.put("warn_state", warn > 1 ? warn - 1 : warn);
                    m.put("supply_voltage", u(f, 5, 2));
                    m.put("fan_speed", u(f, 7, 2));
                    m.put("electric_voltage", u(f, 9, 2));
                    m.put("igniter_voltage", u(f, 11, 2));
                    m.put("igniter_current", u(f, 13, 2));
                    m.put("set_temp", u(f, 15, 1));
                    m.put("pump_hz", u(f, 16, 1));
                    m.put("residual_oil", u(f, 17, 1));
                    m.put("flame_temp", s16(f, 18));
                    m.put("hot_water_temp", s16(f, 20));
                    m.put("water_temp", s16(f, 22));
                    m.put("pump_current", u(f, 24, 2));
                    m.put("residual_work_time", u(f, 26, 1));
                    m.put("on_off", u(f, 27, 1));
                    if (f.length >= 36) {
                        m.put("altitude", u(f, 32, 2));
                        m.put("run_type", u(f, 34, 1));
                        m.put("room_temp", (byte) f[35]);
                    }
                    break;
                case T_CONFIG:
                    m.put("type", "config");
                    m.put("device_type", u(f, 2, 1));
                    m.put("oil_type", u(f, 3, 1));
                    m.put("heat_reset_t", u(f, 4, 1));
                    m.put("heat_stop_t", u(f, 5, 1));
                    m.put("min_oil", u(f, 6, 1));
                    m.put("max_oil", u(f, 7, 1));
                    m.put("min_fan", u(f, 8, 2));
                    m.put("max_fan", u(f, 10, 2));
                    m.put("igt_plug_power", u(f, 12, 1));
                    m.put("work_mode", u(f, 13, 1));
                    m.put("auto_start", u(f, 14, 1));
                    m.put("oil_capacity", u(f, 15, 1));
                    m.put("oil_flow", u(f, 16, 1));
                    m.put("password", u(f, 17, 4) & 0xFFFFFFFFL);
                    break;
                case T_BOARD_INFO:
                    m.put("type", "board_info");
                    m.put("serial", hex(f, 3, 8));
                    m.put("run_time", u(f, 11, 4) & 0xFFFFFFFFL);
                    m.put("ignitions", u(f, 15, 2));
                    m.put("temp_unit", u(f, 17, 1));
                    m.put("altitude_unit", u(f, 18, 1));
                    m.put("language", u(f, 19, 1));
                    m.put("voice", u(f, 20, 1));
                    break;
                case T_SET_DATA:
                    m.put("type", "set_data");
                    m.put("run_cmd", u(f, 3, 1));
                    m.put("run_type", u(f, 4, 1));
                    m.put("set_temp", u(f, 5, 1));
                    m.put("altitude", u(f, 6, 2));
                    break;
                default:
                    m.put("type", String.format("unknown_0x%02X", t));
                    m.put("raw", hex(f, 0, f.length));
            }
        } catch (ArrayIndexOutOfBoundsException e) {
            m.put("error", "short frame");
            m.put("raw", hex(f, 0, f.length));
        }
        return m;
    }

    public static String hex(byte[] b, int off, int len) {
        StringBuilder sb = new StringBuilder();
        for (int i = off; i < off + len && i < b.length; i++) {
            sb.append(String.format("%02X", b[i] & 0xFF));
        }
        return sb.toString();
    }
}
