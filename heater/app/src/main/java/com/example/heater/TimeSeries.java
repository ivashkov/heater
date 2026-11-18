package com.example.heater;

/** Fixed-size ring buffer of (time, value) samples, oldest first. UI thread only. */
public final class TimeSeries {
    private final long[] times;
    private final float[] values;
    private int start;
    private int size;

    public TimeSeries(int capacity) {
        times = new long[capacity];
        values = new float[capacity];
    }

    public void add(long timeMs, float value) {
        int idx = (start + size) % times.length;
        if (size == times.length) {
            start = (start + 1) % times.length;       // drop the oldest
        } else {
            size++;
        }
        times[idx] = timeMs;
        values[idx] = value;
    }

    public int size() { return size; }
    public long timeAt(int i) { return times[(start + i) % times.length]; }
    public float valueAt(int i) { return values[(start + i) % values.length]; }
}
