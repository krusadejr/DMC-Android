package org.dmcrecomp.port;

import android.app.ActivityManager;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.graphics.Color;
import android.graphics.RectF;
import android.os.BatteryManager;
import android.os.Build;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.Looper;
import android.os.PowerManager;
import android.os.Process;
import android.os.SystemClock;
import android.text.SpannableStringBuilder;
import android.text.Spanned;
import android.text.style.ForegroundColorSpan;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.widget.FrameLayout;
import android.widget.TextView;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileReader;
import java.io.IOException;
import java.text.SimpleDateFormat;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;

/**
 * In-game performance overlay.
 *
 * Frame rate comes from the engine's present counter and is read on the UI thread twice a
 * second. Phone readings (battery, heat, CPU, GPU, memory) are collected every two seconds on
 * a background-priority thread, and only in the modes that show them. Android blocks some
 * readings on some phones; those are left out instead of being shown as zero.
 */
final class PerformanceOverlay {

    static final int MODE_OFF     = 0;
    static final int MODE_MINIMAL = 1; /* FPS and frame time */
    static final int MODE_COMPACT = 2; /* + battery and heat */
    static final int MODE_FULL    = 3; /* + 1-minute FPS, power, CPU, GPU, memory, time */

    private static final long FPS_INTERVAL_MS      = 500L;
    private static final long SYSTEM_INTERVAL_MS   = 2000L;
    private static final long HEADROOM_INTERVAL_MS = 10000L; /* Android rejects frequent calls */
    private static final int  FPS_HISTORY_SIZE     = 120;    /* one minute of samples */

    private static final int COLOR_OK    = Color.parseColor("#4ADE80");
    private static final int COLOR_WARN  = Color.parseColor("#FACC15");
    private static final int COLOR_BAD   = Color.parseColor("#F87171");
    private static final int COLOR_TEXT  = Color.parseColor("#F1F5F9");
    private static final int COLOR_LABEL = Color.parseColor("#94A3B8");

    private static final float UNKNOWN = Float.NaN;

    /** One set of phone readings. UNKNOWN or a negative number means "not available". */
    private static final class Snapshot {
        int     batteryPercent = -1;
        float   batteryTempC   = UNKNOWN;
        boolean pluggedIn;
        boolean charging;
        float   watts          = UNKNOWN;
        int     minutesLeft    = -1;
        int     thermalStatus  = -1;
        float   thermalLoad    = UNKNOWN; /* 1.0 = severe throttling */
        float   cpuPercent     = UNKNOWN;
        float   cpuGhz         = UNKNOWN;
        float   cpuTempC       = UNKNOWN;
        int     gpuPercent     = -1;
        float   gpuTempC       = UNKNOWN;
        float   gameRamGb      = UNKNOWN;
        float   freeRamGb      = UNKNOWN;
    }

    private final Context  context;
    private final TextView view;
    private final Handler  uiHandler = new Handler(Looper.getMainLooper());

    /* UI thread only */
    private int      mode = MODE_OFF;
    private boolean  running;
    private int      targetFps = 60;
    private double   fps = -1.0;
    private long     lastSampleMs;
    private long     lastPresents;
    private long     sessionStartMs;
    private Snapshot snapshot;
    private float    scale = 1.0f;
    private float    normX = Float.NaN; /* NaN = default place, see applyLayout() */
    private float    normY = Float.NaN;
    private Runnable onBoundsChanged;
    private final ArrayDeque<Double> fpsHistory = new ArrayDeque<>();

    private HandlerThread    workerThread;
    private volatile Handler worker;
    private volatile boolean sampling;

    /* Worker thread only */
    private boolean      sensorsProbed;
    private final List<File> cpuTempFiles = new ArrayList<>();
    private final List<File> gpuTempFiles = new ArrayList<>();
    private final List<File> cpuFreqFiles = new ArrayList<>();
    private File         gpuBusyFile;
    private long         lastCpuMs;
    private long         lastCpuWallMs;
    private long         lastHeadroomMs;
    private float        lastHeadroom = UNKNOWN;
    private float        smoothedAmps = UNKNOWN;

    private final Runnable fpsTick = new Runnable() {
        @Override
        public void run() {
            if (!running) return;
            sampleFps();
            render();
            uiHandler.postDelayed(this, FPS_INTERVAL_MS);
        }
    };

    private final Runnable systemTick = new Runnable() {
        @Override
        public void run() {
            publishSnapshot();
            /* stop() can land while a sample is being taken, so check again before repeating. */
            Handler handler = worker;
            if (handler == null || !sampling) return;
            handler.removeCallbacks(this);
            handler.postDelayed(this, SYSTEM_INTERVAL_MS);
        }
    };

    private final Runnable systemOnce = this::publishSnapshot;

    PerformanceOverlay(TextView view) {
        this.view = view;
        this.context = view.getContext().getApplicationContext();
        /* The panel grows and shrinks with its text, so keep it anchored after every layout. */
        view.addOnLayoutChangeListener((v, l, t, r, b, oldL, oldT, oldR, oldB) -> position());
    }

    static int sanitizeMode(int mode) {
        return (mode >= MODE_OFF && mode <= MODE_FULL) ? mode : MODE_COMPACT;
    }

    /** Frame-rate cap the FPS colours are judged against; 0 means uncapped. */
    void setTargetFps(int cap) {
        targetFps = cap > 0 ? cap : 60;
    }

    /** Changes what is shown. Also works while the game is paused, so the menu previews it. */
    void setMode(int newMode) {
        newMode = sanitizeMode(newMode);
        if (newMode == mode) return;
        mode = newMode;
        updateTextSize();
        scheduleSystemSampling();
        render();
    }

    /* ------------------------------ Place, size and opacity (UI thread) ------------------ */

    /**
     * Applies the place, size and opacity chosen in the on-screen HUD editor.
     *
     * A custom place is stored as a share of the free space around the panel: 0 is the left or
     * top edge, 1 the right or bottom edge. That keeps the panel fully on screen in every mode
     * and on every screen, including both screens of a foldable.
     */
    void applyLayout(HudLayoutConfig config) {
        HudLayoutConfig.ControlOverride custom =
                config == null ? null : config.get(HudLayoutConfig.KEY_PERF_OVERLAY);
        scale = custom == null ? 1.0f : HudLayoutConfig.clampControlScale(custom.scale);
        view.setAlpha(custom == null ? 1.0f : HudLayoutConfig.clampOpacity(custom.opacity));
        boolean placed = custom != null && custom.hasCustomPos();
        normX = placed ? custom.normX : Float.NaN;
        normY = placed ? custom.normY : Float.NaN;
        updateTextSize();

        float density = view.getResources().getDisplayMetrics().density;
        FrameLayout.LayoutParams lp = (FrameLayout.LayoutParams) view.getLayoutParams();
        int gravity = Gravity.TOP | (placed ? Gravity.START : Gravity.END);
        int top = placed ? 0 : Math.round(14.0f * density);
        int end = placed ? 0 : Math.round(154.0f * density);
        if (lp.gravity != gravity || lp.topMargin != top || lp.getMarginEnd() != end) {
            lp.gravity = gravity;
            lp.topMargin = top;
            lp.setMarginEnd(end);
            view.setLayoutParams(lp);
        }
        position();
    }

    private void updateTextSize() {
        view.setTextSize(TypedValue.COMPLEX_UNIT_SP, (mode == MODE_FULL ? 10.0f : 11.0f) * scale);
    }

    private void position() {
        boolean placed = known(normX) && known(normY);
        view.setTranslationX(placed ? normX * freeWidth() : 0.0f);
        view.setTranslationY(placed ? normY * freeHeight() : 0.0f);
        if (onBoundsChanged != null) onBoundsChanged.run();
    }

    private float freeWidth() {
        return Math.max(0, ((View) view.getParent()).getWidth() - view.getWidth());
    }

    private float freeHeight() {
        return Math.max(0, ((View) view.getParent()).getHeight() - view.getHeight());
    }

    void setOnBoundsChanged(Runnable listener) {
        onBoundsChanged = listener;
    }

    boolean isShown() {
        return mode != MODE_OFF && view.getVisibility() == View.VISIBLE;
    }

    void getBounds(RectF out) {
        out.set(view.getX(), view.getY(), view.getX() + view.getWidth(), view.getY() + view.getHeight());
    }

    /** Converts a wanted panel center into the stored horizontal / vertical position. */
    float normXForCenter(float centerX) {
        float free = freeWidth();
        return free > 0.0f ? (centerX - view.getWidth() * 0.5f) / free : 0.5f;
    }

    float normYForCenter(float centerY) {
        float free = freeHeight();
        return free > 0.0f ? (centerY - view.getHeight() * 0.5f) / free : 0.5f;
    }

    void start() {
        if (running) return;
        running = true;
        long now = SystemClock.elapsedRealtime();
        if (sessionStartMs == 0L) sessionStartMs = now;
        lastSampleMs = now;
        lastPresents = NativeEngineBridge.nativeGetPresentCount();
        scheduleSystemSampling();
        render();
        uiHandler.postDelayed(fpsTick, FPS_INTERVAL_MS);
    }

    void stop() {
        running = false;
        sampling = false;
        uiHandler.removeCallbacks(fpsTick);
        if (worker != null) {
            worker.removeCallbacks(systemTick);
            worker.removeCallbacks(systemOnce);
        }
    }

    void release() {
        stop();
        uiHandler.removeCallbacksAndMessages(null);
        if (workerThread != null) {
            workerThread.quitSafely();
            workerThread = null;
            worker = null;
        }
    }

    private void scheduleSystemSampling() {
        sampling = running && mode >= MODE_COMPACT;
        if (worker != null) {
            worker.removeCallbacks(systemTick);
            worker.removeCallbacks(systemOnce);
        }
        if (mode < MODE_COMPACT) return;
        if (worker == null) {
            workerThread = new HandlerThread("DmCOverlay", Process.THREAD_PRIORITY_BACKGROUND);
            workerThread.start();
            worker = new Handler(workerThread.getLooper());
        }
        worker.post(sampling ? systemTick : systemOnce);
    }

    /* ------------------------------ Frame rate (UI thread) ------------------------------ */

    private void sampleFps() {
        long now = SystemClock.elapsedRealtime();
        long presents = NativeEngineBridge.nativeGetPresentCount();
        if (now > lastSampleMs) {
            fps = Math.max(0L, presents - lastPresents) * 1000.0 / (now - lastSampleMs);
            fpsHistory.addLast(fps);
            if (fpsHistory.size() > FPS_HISTORY_SIZE) fpsHistory.removeFirst();
        }
        lastSampleMs = now;
        lastPresents = presents;
    }

    /* ------------------------------ Drawing (UI thread) --------------------------------- */

    private void render() {
        if (mode == MODE_OFF) return;
        SpannableStringBuilder out = new SpannableStringBuilder();

        if (fps < 0.0) {
            append(out, "-- FPS", COLOR_TEXT);
        } else {
            int color = fps >= targetFps * 0.83 ? COLOR_OK
                    : fps >= targetFps * 0.47 ? COLOR_WARN : COLOR_BAD;
            append(out, fps >= 0.5
                    ? format("%d FPS · %.1f ms", Math.round(fps), 1000.0 / fps)
                    : "0 FPS", color);
        }

        if (mode == MODE_FULL && !fpsHistory.isEmpty()) {
            double sum = 0.0;
            double lowest = Double.MAX_VALUE;
            for (double sample : fpsHistory) {
                sum += sample;
                lowest = Math.min(lowest, sample);
            }
            line(out, "1MIN", format("avg %d · lowest %d",
                    Math.round(sum / fpsHistory.size()), Math.round(lowest)), COLOR_TEXT);
        }

        Snapshot s = snapshot;
        if (mode >= MODE_COMPACT && s != null) {
            renderBattery(out, s);
            renderHeat(out, s);
            if (mode == MODE_FULL) renderHardware(out, s);
        }

        if (mode == MODE_FULL) {
            String clock = new SimpleDateFormat("HH:mm", Locale.US).format(new Date());
            if (sessionStartMs > 0L) {
                long minutes = (SystemClock.elapsedRealtime() - sessionStartMs) / 60000L;
                clock += " · session " + duration(minutes);
            }
            line(out, "TIME", clock, COLOR_TEXT);
        }
        view.setText(out);
    }

    private void renderBattery(SpannableStringBuilder out, Snapshot s) {
        if (s.batteryPercent >= 0) {
            int color = s.pluggedIn || s.batteryPercent > 20 ? COLOR_TEXT
                    : s.batteryPercent > 10 ? COLOR_WARN : COLOR_BAD;
            line(out, "BATT", s.batteryPercent + "%", color);
            if (known(s.batteryTempC)) {
                append(out, " · ", COLOR_LABEL);
                append(out, format("%.1f°C", s.batteryTempC), heatColor(s.batteryTempC, 40, 45));
            }
        }
        if (mode != MODE_FULL) return;
        if (s.pluggedIn) {
            line(out, "PWR", s.charging ? "charging" : "plugged in", COLOR_TEXT);
        } else if (known(s.watts)) {
            String text = format("%.1f W", s.watts);
            if (s.minutesLeft > 0) text += " · ~" + duration(s.minutesLeft) + " left";
            line(out, "PWR", text, COLOR_TEXT);
        }
    }

    private void renderHeat(SpannableStringBuilder out, Snapshot s) {
        if (s.thermalStatus < 0) return;
        String text;
        int color;
        switch (s.thermalStatus) {
            case PowerManager.THERMAL_STATUS_NONE:     text = "normal";    color = COLOR_OK;   break;
            case PowerManager.THERMAL_STATUS_LIGHT:    text = "warm";      color = COLOR_WARN; break;
            case PowerManager.THERMAL_STATUS_MODERATE: text = "hot";       color = COLOR_WARN; break;
            case PowerManager.THERMAL_STATUS_SEVERE:   text = "throttled"; color = COLOR_BAD;  break;
            default:                                   text = "critical";  color = COLOR_BAD;  break;
        }
        if (mode == MODE_FULL && known(s.thermalLoad)) {
            text += format(" · %d%% of limit", Math.round(s.thermalLoad * 100.0f));
        }
        line(out, "HEAT", text, color);
    }

    private void renderHardware(SpannableStringBuilder out, Snapshot s) {
        List<String> parts = new ArrayList<>();
        if (known(s.cpuPercent)) parts.add(format("%d%%", Math.round(s.cpuPercent)));
        if (known(s.cpuGhz))     parts.add(format("%.1f GHz", s.cpuGhz));
        if (known(s.cpuTempC))   parts.add(format("%d°C", Math.round(s.cpuTempC)));
        if (!parts.isEmpty()) {
            line(out, "CPU", String.join(" · ", parts), heatColor(s.cpuTempC, 80, 95));
        }

        parts.clear();
        if (s.gpuPercent >= 0) parts.add(s.gpuPercent + "%");
        if (known(s.gpuTempC)) parts.add(format("%d°C", Math.round(s.gpuTempC)));
        if (!parts.isEmpty()) {
            line(out, "GPU", String.join(" · ", parts), heatColor(s.gpuTempC, 80, 95));
        }

        parts.clear();
        if (known(s.gameRamGb)) parts.add(format("game %.1f", s.gameRamGb));
        if (known(s.freeRamGb)) parts.add(format("free %.1f GB", s.freeRamGb));
        if (!parts.isEmpty()) {
            line(out, "RAM", String.join(" · ", parts),
                    known(s.freeRamGb) && s.freeRamGb < 0.7f ? COLOR_WARN : COLOR_TEXT);
        }
    }

    private static int heatColor(float celsius, float warn, float bad) {
        if (!known(celsius) || celsius < warn) return COLOR_TEXT;
        return celsius < bad ? COLOR_WARN : COLOR_BAD;
    }

    private static void line(SpannableStringBuilder out, String label, String value, int color) {
        append(out, format("\n%-5s", label), COLOR_LABEL);
        append(out, value, color);
    }

    private static void append(SpannableStringBuilder out, String text, int color) {
        out.append(text, new ForegroundColorSpan(color), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
    }

    private static String format(String pattern, Object... args) {
        return String.format(Locale.US, pattern, args);
    }

    private static String duration(long minutes) {
        return minutes < 60 ? minutes + "m" : format("%dh %02dm", minutes / 60, minutes % 60);
    }

    private static boolean known(float value) {
        return !Float.isNaN(value);
    }

    /* ------------------------------ Phone readings (worker thread) ---------------------- */

    private void publishSnapshot() {
        Snapshot s = new Snapshot();
        try {
            readBattery(s);
            readThermalState(s);
            readCpuUse(s);
            readSensors(s);
            readMemory(s);
        } catch (RuntimeException ignored) {
            /* A phone-specific service failure must never take the game down. */
        }
        uiHandler.post(() -> {
            snapshot = s;
            render();
        });
    }

    private void readBattery(Snapshot s) {
        Intent battery = context.registerReceiver(null, new IntentFilter(Intent.ACTION_BATTERY_CHANGED));
        if (battery == null) return;
        int level = battery.getIntExtra(BatteryManager.EXTRA_LEVEL, -1);
        int scale = battery.getIntExtra(BatteryManager.EXTRA_SCALE, 100);
        if (level >= 0 && scale > 0) s.batteryPercent = Math.round(level * 100.0f / scale);
        int tenths = battery.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, 0);
        if (tenths != 0) s.batteryTempC = tenths / 10.0f;
        s.pluggedIn = battery.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) != 0;
        s.charging = battery.getIntExtra(BatteryManager.EXTRA_STATUS, -1)
                == BatteryManager.BATTERY_STATUS_CHARGING;
        if (s.pluggedIn) {
            smoothedAmps = UNKNOWN;
            return;
        }

        BatteryManager manager = (BatteryManager) context.getSystemService(Context.BATTERY_SERVICE);
        int millivolts = battery.getIntExtra(BatteryManager.EXTRA_VOLTAGE, 0);
        if (manager == null || millivolts <= 0) return;
        int raw = manager.getIntProperty(BatteryManager.BATTERY_PROPERTY_CURRENT_NOW);
        if (raw == 0 || raw == Integer.MIN_VALUE) return;
        /* Documented as microamps, but some phones report milliamps.
         * No phone runs a game on under 10 mA, so small values must be milliamps. */
        float amps = Math.abs(raw) < 10000 ? Math.abs(raw) / 1000.0f : Math.abs(raw) / 1000000.0f;
        smoothedAmps = known(smoothedAmps) ? smoothedAmps * 0.8f + amps * 0.2f : amps;
        s.watts = smoothedAmps * millivolts / 1000.0f;

        int microampHours = manager.getIntProperty(BatteryManager.BATTERY_PROPERTY_CHARGE_COUNTER);
        if (microampHours > 0) {
            float minutes = microampHours / 1000000.0f / smoothedAmps * 60.0f;
            if (minutes < 24 * 60) s.minutesLeft = Math.round(minutes);
        }
    }

    private void readThermalState(Snapshot s) {
        PowerManager power = (PowerManager) context.getSystemService(Context.POWER_SERVICE);
        if (power == null) return;
        s.thermalStatus = power.getCurrentThermalStatus();
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            long now = SystemClock.elapsedRealtime();
            if (lastHeadroomMs == 0L || now - lastHeadroomMs >= HEADROOM_INTERVAL_MS) {
                lastHeadroomMs = now;
                float headroom = power.getThermalHeadroom(0);
                lastHeadroom = headroom > 0.0f ? headroom : UNKNOWN;
            }
            s.thermalLoad = lastHeadroom;
        }
    }

    /** The game's own CPU use, as a share of all cores. */
    private void readCpuUse(Snapshot s) {
        long cpuMs = Process.getElapsedCpuTime();
        long wallMs = SystemClock.elapsedRealtime();
        long wallDelta = wallMs - lastCpuWallMs;
        if (lastCpuWallMs > 0L && wallDelta >= 500L) {
            int cores = Math.max(1, Runtime.getRuntime().availableProcessors());
            s.cpuPercent = Math.min(100.0f, (cpuMs - lastCpuMs) * 100.0f / wallDelta / cores);
        }
        lastCpuMs = cpuMs;
        lastCpuWallMs = wallMs;
    }

    private void readSensors(Snapshot s) {
        if (!sensorsProbed) {
            sensorsProbed = true;
            probeSensors();
        }
        long khz = highest(cpuFreqFiles);
        if (khz > 0) s.cpuGhz = khz / 1000000.0f;
        s.cpuTempC = celsius(highest(cpuTempFiles));
        s.gpuTempC = celsius(highest(gpuTempFiles));
        if (gpuBusyFile != null) {
            long busy = readNumber(gpuBusyFile);
            if (busy >= 0 && busy <= 100) s.gpuPercent = (int) busy;
        }
    }

    /** Finds which hardware sensor files this phone lets apps read. Runs once. */
    private void probeSensors() {
        int cores = Runtime.getRuntime().availableProcessors();
        for (int i = 0; i < cores; i++) {
            File f = new File("/sys/devices/system/cpu/cpu" + i + "/cpufreq/scaling_cur_freq");
            if (readNumber(f) > 0) cpuFreqFiles.add(f);
        }
        for (int i = 0; i < 120; i++) {
            File zone = new File("/sys/class/thermal/thermal_zone" + i);
            String type = readLine(new File(zone, "type"));
            if (type == null) continue;
            type = type.toLowerCase(Locale.US);
            File temp = new File(zone, "temp");
            if (type.startsWith("cpu-") || type.startsWith("cpuss")) {
                if (known(celsius(readNumber(temp)))) cpuTempFiles.add(temp);
            } else if (type.startsWith("gpu")) {
                if (known(celsius(readNumber(temp)))) gpuTempFiles.add(temp);
            }
        }
        File busy = new File("/sys/class/kgsl/kgsl-3d0/gpu_busy_percentage");
        if (readNumber(busy) >= 0) gpuBusyFile = busy;
    }

    private void readMemory(Snapshot s) {
        ActivityManager manager = (ActivityManager) context.getSystemService(Context.ACTIVITY_SERVICE);
        if (manager != null) {
            ActivityManager.MemoryInfo info = new ActivityManager.MemoryInfo();
            manager.getMemoryInfo(info);
            s.freeRamGb = info.availMem / 1073741824.0f;
        }
        /* VmRSS is a cheap counter; Debug.getPss() would walk the whole 3 GB game arena. */
        try (BufferedReader reader = new BufferedReader(new FileReader("/proc/self/status"))) {
            String row;
            while ((row = reader.readLine()) != null) {
                if (row.startsWith("VmRSS:")) {
                    s.gameRamGb = parseLeadingNumber(row.substring(6)) / 1048576.0f;
                    break;
                }
            }
        } catch (IOException ignored) {
            /* Leave the reading out. */
        }
    }

    private static long highest(List<File> files) {
        long max = -1L;
        for (File f : files) max = Math.max(max, readNumber(f));
        return max;
    }

    /** Sensors report either degrees or thousandths of a degree. */
    private static float celsius(long raw) {
        float value = raw > 1000L ? raw / 1000.0f : raw;
        return value > 5.0f && value < 150.0f ? value : UNKNOWN;
    }

    private static long readNumber(File file) {
        String text = readLine(file);
        return text == null ? -1L : parseLeadingNumber(text);
    }

    private static long parseLeadingNumber(String text) {
        text = text.trim();
        int end = 0;
        while (end < text.length() && end < 18 && text.charAt(end) >= '0' && text.charAt(end) <= '9') end++;
        return end == 0 ? -1L : Long.parseLong(text.substring(0, end));
    }

    private static String readLine(File file) {
        try (BufferedReader reader = new BufferedReader(new FileReader(file))) {
            return reader.readLine();
        } catch (IOException | SecurityException e) {
            return null;
        }
    }
}
