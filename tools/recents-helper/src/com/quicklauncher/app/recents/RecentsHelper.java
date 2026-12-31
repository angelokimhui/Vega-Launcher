package com.quicklauncher.app.recents;

import android.app.ActivityManager;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.graphics.Bitmap;
import android.hardware.input.InputManager;
import android.os.Bundle;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.SystemClock;
import android.system.Os;
import android.util.DisplayMetrics;
import android.util.Log;
import android.view.InputChannel;
import android.view.InputEvent;
import android.view.InputEventReceiver;
import android.view.InputMonitor;
import android.view.MotionEvent;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.lang.reflect.Method;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Root-side companion for Vega's HyperOS-style recents gesture.
 *
 * Runs as uid 0 through app_process:
 *   CLASSPATH=vega_recents_helper.dex app_process /system/bin \
 *       com.quicklauncher.app.recents.RecentsHelper --port 47653
 *
 * What it does (mirrors what com.miui.home's TouchInteractionService does via WMShell):
 *  - watches the touchscreen with a gesture InputMonitor;
 *  - when the Xiaomi launcher's "[Gesture Monitor] swipe-up" spy owns the bottom edge,
 *    briefly pauses com.miui.home (with a watchdog that always resumes it) so Vega can
 *    claim the gesture with pilferPointers();
 *  - streams gesture progress to Vega's overlay, and services task-list / launch /
 *    remove / home commands using root privileges;
 *  - captures fresh frames and copies task snapshots to /data/local/tmp/vega_recents.
 */
public final class RecentsHelper {
    static final String TAG = "VegaRecentsHelper";
    static final int DEFAULT_PORT = 47653;
    static final String SHARE_DIR = "/data/local/tmp/vega_recents";
    static final String SNAPSHOT_ROOT = "/data/system_ce/0/snapshots";

    static final int SIGSTOP = 19;
    static final int SIGCONT = 18;
    static final long FREEZE_SAFETY_MS = 3500L;
    static final String HOME_PKG = "com.quicklauncher.app";

    static RecentsHelper instance;

    final int port;
    Context ctx;
    int w, h;
    float density;
    int zonePx;
    long rawMaxY;
    InputMonitor monitor;
    InputEventReceiver inputReceiver;
    Handler mainHandler;

    // ---- socket plumbing ----
    volatile Socket client;
    final BlockingQueue<String> outQueue = new LinkedBlockingQueue<>();
    final Object clientLock = new Object();
    final Object responseLock = new Object();
    final List<String> replay = new ArrayList<>();
    volatile boolean overlayVisible;
    long lastWakeAt;

    final ExecutorService io = Executors.newCachedThreadPool();

    // ---- task / snapshot plumbing ----
    final Object snapLock = new Object();
    List<File> snapshotDirs = new ArrayList<>();
    long snapshotDirsAt;

    // ---- gesture state (main thread) ----
    boolean candidate;
    boolean dragging;
    boolean held;
    boolean pilfered;
    boolean aborted;
    float downX, downY;
    long downTime;
    float lastY;
    long lastT;
    float lastP;
    float velocity;
    final ArrayDeque<long[]> samples = new ArrayDeque<>();
    Runnable holdRunnable;
    Runnable gestureWatchdog;
    final AtomicInteger captureSeq = new AtomicInteger(1);
    volatile boolean gestureActive;
    int gestureSeq;
    boolean gestureFromHome;
    String homePkg = "com.miui.home";

    // ---- root helpers ----
    Object windowManager;
    Method captureDisplayMethod;

    // ---- MiuiHome freeze ----
    final Object freezeLock = new Object();
    final List<Integer> cachedMiuiPids = new ArrayList<>();
    final Set<Integer> frozenPids = new HashSet<>();
    volatile boolean stopped;
    volatile boolean rawHotDown;
    final AtomicInteger touchSeq = new AtomicInteger(0);

    RecentsHelper(int port) {
        this.port = port;
    }

    public static void main(String[] args) {
        int port = DEFAULT_PORT;
        for (int i = 0; i < args.length; i++) {
            if ("--port".equals(args[i]) && i + 1 < args.length) {
                try { port = Integer.parseInt(args[i + 1]); } catch (Throwable ignored) {}
            }
        }
        Log.i(TAG, "starting port=" + port + " uid=" + android.os.Process.myUid());
        System.out.println("VEGA_HELPER_START port=" + port + " uid=" + android.os.Process.myUid());
        Looper.prepareMainLooper();
        RecentsHelper h = new RecentsHelper(port);
        instance = h;
        try {
            h.setup();
        } catch (Throwable t) {
            Log.e(TAG, "setup failed", t);
            t.printStackTrace();
            System.exit(1);
            return;
        }
        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            try { h.resumeMiui("shutdown"); } catch (Throwable ignored) {}
            try { if (h.monitor != null) h.monitor.dispose(); } catch (Throwable ignored) {}
        }, "vega-helper-shutdown"));
        System.out.println("VEGA_HELPER_READY");
        System.out.flush();
        Looper.loop();
    }

    void setup() throws Exception {
        mainHandler = new Handler(Looper.getMainLooper());
        Class<?> atc = Class.forName("android.app.ActivityThread");
        Object at = atc.getMethod("systemMain").invoke(null);
        ctx = (Context) atc.getMethod("getSystemContext").invoke(at);
        homePkg = resolveHomePackage();

        DisplayMetrics dm = ctx.getResources().getDisplayMetrics();
        w = dm.widthPixels;
        h = dm.heightPixels;
        density = dm.density;
        zonePx = Math.max(48, Math.round(34f * density));
        rawMaxY = (long) h * 100L;
        Log.i(TAG, "display " + w + "x" + h + " density=" + density + " zone=" + zonePx);

        prepareShareDir();
        setupScreenCapture();
        scanMiuiPids(true);
        resumeMiui("startup");

        startServer();
        startWriter();
        startPidScanner();
        startInputMonitor();
        startRawTouchWatcher();
        startCommandCleanup();
    }

    void prepareShareDir() {
        try {
            File dir = new File(SHARE_DIR);
            if (!dir.exists()) dir.mkdirs();
            chmodPath(SHARE_DIR, 0755);
            File[] old = dir.listFiles();
            if (old != null) {
                for (File f : old) {
                    if (f.getName().startsWith("current_")) f.delete();
                }
            }
        } catch (Throwable t) {
            Log.w(TAG, "prepareShareDir", t);
        }
    }

    static void chmodPath(String path, int mode) {
        try {
            Os.chmod(path, mode);
        } catch (Throwable t) {
            try {
                File f = new File(path);
                f.setReadable(true, false);
                if ((mode & 0111) != 0) f.setExecutable(true, false);
                if ((mode & 0222) != 0) f.setWritable(true, false);
            } catch (Throwable ignored) {}
        }
    }

    void setupScreenCapture() {
        try {
            IBinder binder = (IBinder) Class.forName("android.os.ServiceManager")
                    .getMethod("getService", String.class).invoke(null, "window");
            if (binder == null) return;
            windowManager = Class.forName("android.view.IWindowManager$Stub")
                    .getMethod("asInterface", IBinder.class).invoke(null, binder);
            for (Method m : windowManager.getClass().getMethods()) {
                if ("captureDisplay".equals(m.getName())) captureDisplayMethod = m;
            }
            Log.i(TAG, "screen capture method=" + captureDisplayMethod);
        } catch (Throwable t) {
            Log.w(TAG, "setupScreenCapture failed", t);
        }
    }

    Bitmap captureScreenBitmap() {
        if (captureDisplayMethod == null || windowManager == null) return null;
        try {
            Class<?> builderClass = Class.forName("android.window.ScreenCaptureInternal$CaptureArgs$Builder");
            Object builder = builderClass.getDeclaredConstructor().newInstance();
            Object args = builderClass.getMethod("build").invoke(builder);
            Class<?> sci = Class.forName("android.window.ScreenCaptureInternal");
            Object listener = sci.getMethod("createSyncCaptureListener").invoke(null);
            captureDisplayMethod.invoke(windowManager, 0, args, listener);
            Object buffer = listener.getClass().getMethod("getBuffer").invoke(listener);
            if (buffer == null) return null;
            Object bmp = buffer.getClass().getMethod("asBitmap").invoke(buffer);
            return bmp instanceof Bitmap ? (Bitmap) bmp : null;
        } catch (Throwable t) {
            Log.w(TAG, "capture failed: " + t);
            return null;
        }
    }

    // ------------------------------------------------------------------
    // Socket server / client
    // ------------------------------------------------------------------

    void startServer() throws Exception {
        final ServerSocket server = new ServerSocket();
        server.setReuseAddress(true);
        server.bind(new InetSocketAddress(InetAddress.getByName("127.0.0.1"), port), 4);
        Thread t = new Thread(() -> {
            while (true) {
                try {
                    Socket s = server.accept();
                    s.setTcpNoDelay(true);
                    Socket old;
                    synchronized (clientLock) {
                        old = client;
                        client = s;
                        outQueue.offer("HELLO 1");
                        for (String line : replay) outQueue.offer(line);
                        replay.clear();
                    }
                    if (old != null) try { old.close(); } catch (Throwable ignored) {}
                    startClientReader(s);
                } catch (Throwable e) {
                    Log.w(TAG, "accept failed", e);
                    try { Thread.sleep(300); } catch (Throwable ignored) {}
                }
            }
        }, "vega-server");
        t.setDaemon(true);
        t.start();
    }

    void startWriter() {
        Thread t = new Thread(() -> {
            while (true) {
                try {
                    String line = outQueue.take();
                    Socket s = client;
                    if (s == null) continue;
                    synchronized (clientLock) {
                        if (client != s) continue;
                        try {
                            OutputStream os = s.getOutputStream();
                            os.write((line + "\n").getBytes(StandardCharsets.UTF_8));
                            os.flush();
                        } catch (Throwable e) {
                            if (client == s) client = null;
                            try { s.close(); } catch (Throwable ignored) {}
                        }
                    }
                } catch (Throwable e) {
                    Log.w(TAG, "writer", e);
                }
            }
        }, "vega-writer");
        t.setDaemon(true);
        t.start();
    }

    void startClientReader(Socket s) {
        Thread t = new Thread(() -> {
            try (BufferedReader r = new BufferedReader(new InputStreamReader(s.getInputStream(), StandardCharsets.UTF_8))) {
                String line;
                while ((line = r.readLine()) != null) {
                    try { handleCommand(line); } catch (Throwable e) { Log.w(TAG, "cmd " + line, e); }
                }
            } catch (Throwable ignored) {
            } finally {
                synchronized (clientLock) {
                    if (client == s) {
                        client = null;
                        overlayVisible = false;
                        replay.clear();
                    }
                }
                try { s.close(); } catch (Throwable ignored) {}
                scheduleResumeIfIdle("client-gone", 250);
            }
        }, "vega-reader");
        t.setDaemon(true);
        t.start();
    }

    void handleCommand(String line) {
        if (line.startsWith("STATE ")) {
            overlayVisible = "1".equals(line.substring(6).trim());
            if (!overlayVisible) scheduleResumeIfIdle("state-0", 60);
            return;
        }
        if ("PING".equals(line)) {
            outQueue.offer("PONG");
            return;
        }
        if ("LIST".equals(line)) {
            io.execute(this::sendTaskList);
            return;
        }
        if (line.startsWith("LAUNCH ")) {
            final int id = parseInt(line.substring(7).trim());
            if (id >= 0) io.execute(() -> launchTask(id));
            return;
        }
        if (line.startsWith("REMOVE ")) {
            final int id = parseInt(line.substring(7).trim());
            if (id >= 0) io.execute(() -> removeTask(id));
            return;
        }
        if ("HOME".equals(line)) {
            io.execute(this::goHome);
            return;
        }
        if ("CLEARALL".equals(line) || "CLEAR_ALL".equals(line)) {
            io.execute(this::clearAll);
        }
    }

    static int parseInt(String s) {
        try { return Integer.parseInt(s.trim()); } catch (Throwable t) { return -1; }
    }

    void sendResponse(String line) {
        if (client != null) outQueue.offer(line);
    }

    void sendResponseBatch(List<String> lines) {
        synchronized (responseLock) {
            if (client != null) outQueue.addAll(lines);
        }
    }

    /** Event line to the overlay. If Vega is not connected yet, buffer and wake its service. */
    void sendEvent(String line) {
        boolean needWake = false;
        synchronized (clientLock) {
            if (client == null) {
                if (replay.size() < 700) replay.add(line);
                needWake = true;
            } else {
                outQueue.offer(line);
            }
        }
        if (needWake) wakeOverlay();
    }

    void wakeOverlay() {
        long now = SystemClock.uptimeMillis();
        if (now - lastWakeAt < 1200) return;
        lastWakeAt = now;
        try {
            Runtime.getRuntime().exec(new String[]{
                    "/system/bin/sh", "-c",
                    "am start-foreground-service --user 0 -n " + HOME_PKG + "/.recents.RecentsOverlayService >/dev/null 2>&1"
            });
        } catch (Throwable t) {
            Log.w(TAG, "wakeOverlay", t);
        }
    }

    // ------------------------------------------------------------------
    // Input monitor + gesture state machine
    // ------------------------------------------------------------------

    void startInputMonitor() throws Exception {
        InputManager im = ctx.getSystemService(InputManager.class);
        Method method = InputManager.class.getMethod("monitorGestureInput", String.class, int.class);
        monitor = (InputMonitor) method.invoke(im, "vega-recents", 0);
        holdRunnable = () -> {
            if (candidate && dragging && !held && !aborted && lastP >= 0.18f) {
                held = true;
                sendEvent("HOLD " + fmt(lastP));
                // After HOLD the finger may stay down while the user looks at the cards;
                // keep a generous stall guard so a lost UP cannot leave the gesture stuck.
                scheduleGestureWatchdog(8000);
            }
        };
        gestureWatchdog = () -> {
            if (candidate) {
                Log.w(TAG, "gesture watchdog fired");
                cancelGesture("watchdog");
            }
        };
        inputReceiver = new InputEventReceiver(monitor.getInputChannel(), Looper.myLooper()) {
            @Override
            public void onInputEvent(InputEvent ev) {
                boolean handled = false;
                try {
                    if (ev instanceof MotionEvent) {
                        handled = onMotion((MotionEvent) ev);
                    }
                } catch (Throwable t) {
                    Log.w(TAG, "onInputEvent", t);
                }
                finishInputEvent(ev, handled);
            }
        };
        Log.i(TAG, "input monitor ready");
    }

    boolean onMotion(MotionEvent me) {
        int action = me.getActionMasked();
        long now = SystemClock.uptimeMillis();
        if (action == MotionEvent.ACTION_DOWN) {
            if (!overlayVisible && me.getPointerCount() == 1) {
                float y = me.getY();
                if (y >= h - zonePx) {
                    candidate = true;
                    dragging = false;
                    held = false;
                    pilfered = false;
                    aborted = false;
                    downX = me.getX();
                    downY = y;
                    lastY = y;
                    lastT = now;
                    downTime = now;
                    lastP = 0f;
                    velocity = 0f;
                    samples.clear();
                    samples.add(new long[]{now, (long) y});
                    gestureActive = true;
                    // The raw touch watcher normally stops com.miui.home first, but do it here
                    // too in case this receiver won the race. Do NOT pilfer yet: a plain tap in
                    // the edge area should still reach the app; pilfer once it is clearly a swipe.
                    ensureFrozen("monitor-down");
                    gestureSeq = captureSeq.getAndIncrement();
                    final int seq = gestureSeq;
                    io.execute(() -> captureScreen(seq));
                    mainHandler.removeCallbacks(gestureWatchdog);
                    mainHandler.postDelayed(gestureWatchdog, 5000);
                    Log.i(TAG, "DOWN " + downX + "," + downY + " seq=" + seq + " stopped=" + stopped);
                    return false;
                }
            }
            return false;
        }

        if (!candidate) return false;

        if (action == MotionEvent.ACTION_MOVE) {
            if (me.getPointerCount() > 1) {
                cancelGesture("multi-touch");
                return true;
            }
            float x = me.getX();
            float y = me.getY();
            float dy = downY - y;
            float dx = x - downX;
            long dt = now - lastT;
            float inst = dt > 0 ? (lastY - y) * 1000f / dt : 0f;
            if (inst > 9000f) inst = 9000f;
            if (inst < -9000f) inst = -9000f;
            velocity = velocity * 0.55f + inst * 0.45f;
            lastY = y;
            lastT = now;
            samples.add(new long[]{now, (long) y});
            while (samples.size() > 10) samples.removeFirst();

            if (!dragging && !aborted) {
                float slop = Math.max(18f, 8f * density);
                if (dy > slop && dy > Math.abs(dx) * 1.15f) {
                    dragging = true;
                    lastP = computeP(y);
                    ensureFrozen("slop");
                    try {
                        monitor.pilferPointers();
                        pilfered = true;
                    } catch (Throwable t) {
                        Log.w(TAG, "pilfer failed", t);
                    }
                    gestureFromHome = topIsHome();
                    sendEvent("SHOW " + gestureSeq + " " + fmt(lastP) + " " + (gestureFromHome ? "1" : "0"));
                    sendEvent("MOVE " + fmt(lastP) + " " + fmt(x) + " " + fmt(y) + " " + fmt(velocity));
                    scheduleHold();
                    scheduleGestureWatchdog();
                } else if (dy < -slop || Math.abs(dx) > slop * 2f) {
                    aborted = true;
                }
            } else if (dragging && !held) {
                lastP = computeP(y);
                sendEvent("MOVE " + fmt(lastP) + " " + fmt(x) + " " + fmt(y) + " " + fmt(velocity));
                scheduleHold();
                scheduleGestureWatchdog();
            } else if (dragging) {
                lastP = computeP(y);
            }
            return pilfered;
        }

        if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
            if (action == MotionEvent.ACTION_UP && !dragging && !held && !aborted) {
                // tap / tiny move in the edge area: swallow like the stock edge gesture would
            }
            if (dragging) {
                float p = computeP(me.getY());
                if (p < 0f) p = 0f;
                if (p > 1f) p = 1f;
                long dur = Math.max(1, now - downTime);
                float vy = releaseVelocity();
                if (action == MotionEvent.ACTION_CANCEL) {
                    sendEvent("CANCEL");
                } else if (held) {
                    sendEvent("UP 1 " + fmt(p) + " " + fmt(vy) + " " + dur + " " + (gestureFromHome ? "1" : "0"));
                } else {
                    sendEvent("UP 0 " + fmt(p) + " " + fmt(vy) + " " + dur + " " + (gestureFromHome ? "1" : "0"));
                }
            }
            boolean wasDragging = dragging;
            resetGesture();
            scheduleResumeIfIdle("gesture-up", wasDragging ? 55 : 30);
            return pilfered;
        }
        return false;
    }

    float computeP(float y) {
        float dist = downY - y;
        float p = dist / (h * 0.22f);
        if (p < 0f) p = 0f;
        if (p > 1f) p = 1f;
        return p;
    }

    float releaseVelocity() {
        long now = SystemClock.uptimeMillis();
        long[] first = null;
        long[] last = null;
        for (long[] s : samples) {
            if (now - s[0] <= 140) {
                if (first == null) first = s;
                last = s;
            }
        }
        if (first == null || last == null || last[0] <= first[0]) return velocity;
        float v = (first[1] - last[1]) * 1000f / (last[0] - first[0]);
        if (v > 9000f) v = 9000f;
        if (v < -9000f) v = -9000f;
        return v;
    }

    void scheduleHold() {
        mainHandler.removeCallbacks(holdRunnable);
        mainHandler.postDelayed(holdRunnable, 115);
    }

    void scheduleGestureWatchdog() {
        scheduleGestureWatchdog(2500);
    }

    void scheduleGestureWatchdog(long delayMs) {
        mainHandler.removeCallbacks(gestureWatchdog);
        mainHandler.postDelayed(gestureWatchdog, delayMs);
    }

    void cancelGesture(String why) {
        if (dragging) sendEvent("CANCEL");
        resetGesture();
        scheduleResumeIfIdle(why, 55);
    }

    void resetGesture() {
        mainHandler.removeCallbacks(holdRunnable);
        mainHandler.removeCallbacks(gestureWatchdog);
        candidate = false;
        dragging = false;
        held = false;
        pilfered = false;
        aborted = false;
        gestureActive = false;
    }

    static String fmt(float v) {
        return String.format(java.util.Locale.US, "%.4f", v);
    }

    // ------------------------------------------------------------------
    // Raw touchscreen watcher + MiuiHome pause
    // ------------------------------------------------------------------

    void startRawTouchWatcher() {
        Thread t = new Thread(() -> {
            try (FileInputStream in = new FileInputStream("/dev/input/event7")) {
                byte[] rec = new byte[24];
                float lastRawY = -1f;
                boolean down = false;
                while (true) {
                    int off = 0;
                    while (off < 24) {
                        int n = in.read(rec, off, 24 - off);
                        if (n < 0) return;
                        off += n;
                    }
                    ByteBuffer bb = ByteBuffer.wrap(rec).order(ByteOrder.LITTLE_ENDIAN);
                    int type = bb.getShort(16) & 0xffff;
                    int code = bb.getShort(18) & 0xffff;
                    int value = bb.getInt(20);
                    if (type == 3 && code == 54) {
                        lastRawY = value / 100f;
                    } else if (type == 1 && code == 330) {
                        if (value == 1 && !down) {
                            down = true;
                            float y = lastRawY;
                            if (y >= 0 && y >= h - zonePx && !overlayVisible) {
                                rawHotDown = true;
                                touchSeq.incrementAndGet();
                                ensureFrozen("raw-down");
                            }
                        } else if (value == 0 && down) {
                            down = false;
                            if (rawHotDown) {
                                rawHotDown = false;
                                int seq = touchSeq.incrementAndGet();
                                mainHandler.postDelayed(() -> {
                                    if (touchSeq.get() == seq) {
                                        scheduleResumeIfIdle("raw-up", 0);
                                    }
                                }, 60);
                            }
                        }
                    } else if (type == 3 && code == 57 && value < 0 && down) {
                        // tracking id lifted
                    }
                }
            } catch (Throwable e) {
                Log.w(TAG, "raw touch watcher stopped: " + e);
            }
        }, "vega-raw-touch");
        t.setDaemon(true);
        t.start();
    }

    void startPidScanner() {
        Thread t = new Thread(() -> {
            while (true) {
                try {
                    scanMiuiPids(false);
                    Thread.sleep(400);
                } catch (Throwable ignored) {
                    try { Thread.sleep(1000); } catch (Throwable ignored2) {}
                }
            }
        }, "vega-pid-scan");
        t.setDaemon(true);
        t.start();
    }

    void scanMiuiPids(boolean initial) {
        List<Integer> found = new ArrayList<>();
        File[] files = new File("/proc").listFiles();
        if (files != null) {
            for (File f : files) {
                String n = f.getName();
                if (n.isEmpty() || !Character.isDigit(n.charAt(0))) continue;
                try {
                    byte[] b = Files.readAllBytes(new File(f, "cmdline").toPath());
                    int len = 0;
                    while (len < b.length && b[len] != 0) len++;
                    String cmd = new String(b, 0, len, StandardCharsets.UTF_8);
                    if (cmd.equals("com.miui.home")) found.add(Integer.parseInt(n));
                } catch (Throwable ignored) {}
            }
        }
        if (found.isEmpty()) return;
        List<Integer> newlySeen = new ArrayList<>();
        synchronized (freezeLock) {
            if (!found.equals(new ArrayList<>(cachedMiuiPids))) {
                cachedMiuiPids.clear();
                cachedMiuiPids.addAll(found);
            }
            if (stopped) {
                for (int pid : found) {
                    if (!frozenPids.contains(pid)) newlySeen.add(pid);
                }
            } else if (initial) {
                // heal a possible leftover stop from a previously killed helper
            }
        }
        if (initial) {
            // never leave a stale stopped launcher around after a helper restart
            for (int pid : found) {
                try { Os.kill(pid, SIGCONT); } catch (Throwable ignored) {}
            }
        }
        if (!newlySeen.isEmpty()) {
            for (int pid : newlySeen) stopPid(pid);
        }
    }

    void ensureFrozen(String why) {
        synchronized (freezeLock) {
            if (stopped) return;
        }
        List<Integer> pids;
        synchronized (freezeLock) {
            if (stopped) return;
            pids = new ArrayList<>(cachedMiuiPids);
        }
        if (pids.isEmpty()) {
            scanMiuiPids(false);
            synchronized (freezeLock) { pids = new ArrayList<>(cachedMiuiPids); }
        }
        if (pids.isEmpty()) return;
        List<Integer> stoppedNow = new ArrayList<>();
        synchronized (freezeLock) {
            if (stopped) return;
            for (int pid : pids) {
                if (stopPid(pid)) {
                    frozenPids.add(pid);
                    stoppedNow.add(pid);
                }
            }
            if (stoppedNow.isEmpty()) return;
            stopped = true;
        }
        StringBuilder sb = new StringBuilder();
        for (int pid : stoppedNow) sb.append(pid).append(' ');
        final String list = sb.toString().trim();
        Log.i(TAG, "paused com.miui.home [" + list + "] (" + why + ")");
        // External watchdog: even if this process dies, the stock launcher resumes.
        try {
            Runtime.getRuntime().exec(new String[]{
                    "/system/bin/sh", "-c", "sleep 4; kill -CONT " + list + " 2>/dev/null"
            });
        } catch (Throwable ignored) {}
        Thread safety = new Thread(() -> {
            try { Thread.sleep(FREEZE_SAFETY_MS); } catch (Throwable ignored) {}
            if (stopped) resumeMiui("safety");
        }, "vega-freeze-safety");
        safety.setDaemon(true);
        safety.start();
    }

    boolean stopPid(int pid) {
        if (pid <= 1 || pid == android.os.Process.myPid()) return false;
        try {
            Os.kill(pid, SIGSTOP);
            return true;
        } catch (Throwable t) {
            return false;
        }
    }

    void resumeMiui(String why) {
        List<Integer> pids;
        synchronized (freezeLock) {
            if (!stopped) return;
            stopped = false;
            pids = new ArrayList<>(frozenPids);
            frozenPids.clear();
        }
        StringBuilder sb = new StringBuilder();
        for (int pid : pids) {
            try { Os.kill(pid, SIGCONT); sb.append(pid).append(' '); } catch (Throwable ignored) {}
        }
        Log.i(TAG, "resumed com.miui.home [" + sb.toString().trim() + "] (" + why + ")");
    }

    void scheduleResumeIfIdle(String why, long delayMs) {
        mainHandler.postDelayed(() -> {
            synchronized (freezeLock) {
                if (!stopped) return;
            }
            if (gestureActive || rawHotDown) return;
            resumeMiui(why);
        }, delayMs);
    }

    // ------------------------------------------------------------------
    // Screen capture sharing
    // ------------------------------------------------------------------

    void captureScreen(int seq) {
        Bitmap bmp = null;
        Bitmap bg = null;
        try {
            long t0 = SystemClock.uptimeMillis();
            bmp = captureScreenBitmap();
            if (bmp == null) {
                sendEvent("CURRENT " + seq + "  ");
                return;
            }
            String out = writeJpeg(bmp, "current_" + seq + ".jpg", 86);
            if (out.isEmpty()) {
                sendEvent("CURRENT " + seq + "  ");
                return;
            }
            int bgW = 96;
            int bgH = Math.max(1, Math.round(bgW * (float) bmp.getHeight() / Math.max(1, bmp.getWidth())));
            bg = Bitmap.createScaledBitmap(bmp, bgW, bgH, true);
            String bgOut = writeJpeg(bg, "current_" + seq + "_bg.jpg", 62);
            cleanupOldCurrent(seq);
            Log.i(TAG, "captured seq=" + seq + " in " + (SystemClock.uptimeMillis() - t0) + "ms " + bmp.getWidth() + "x" + bmp.getHeight());
            sendEvent("CURRENT " + seq + " " + out + " " + bgOut);
        } catch (Throwable t) {
            Log.w(TAG, "captureScreen", t);
            sendEvent("CURRENT " + seq + "  ");
        } finally {
            if (bg != null) {
                try { bg.recycle(); } catch (Throwable ignored) {}
            }
            if (bmp != null) {
                try { bmp.recycle(); } catch (Throwable ignored) {}
            }
        }
    }

    String writeJpeg(Bitmap bmp, String name, int quality) {
        String tmp = SHARE_DIR + "/" + name + ".tmp";
        String out = SHARE_DIR + "/" + name;
        try {
            try (FileOutputStream fo = new FileOutputStream(tmp)) {
                bmp.compress(Bitmap.CompressFormat.JPEG, quality, fo);
                fo.flush();
            }
            chmodPath(tmp, 0644);
            File t = new File(tmp), o = new File(out);
            if (o.exists()) o.delete();
            if (!t.renameTo(o)) {
                t.delete();
                return "";
            }
            chmodPath(out, 0644);
            return out;
        } catch (Throwable t) {
            Log.w(TAG, "writeJpeg " + name, t);
            return "";
        }
    }

    void cleanupOldCurrent(int keepSeq) {
        try {
            File[] files = new File(SHARE_DIR).listFiles();
            if (files == null) return;
            for (File f : files) {
                String n = f.getName();
                if (!n.startsWith("current_") || !n.endsWith(".jpg")) continue;
                try {
                    String mid = n.substring("current_".length(), n.length() - (n.endsWith("_bg.jpg") ? 7 : 4));
                    int seq = Integer.parseInt(mid);
                    if (seq < keepSeq - 2) f.delete();
                } catch (Throwable ignored) {}
            }
        } catch (Throwable ignored) {}
    }

    // ------------------------------------------------------------------
    // Task list, snapshots, launch/remove/home
    // ------------------------------------------------------------------

    String resolveHomePackage() {
        try {
            PackageManager pm = ctx.getPackageManager();
            Intent home = new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME);
            ResolveInfo ri = pm.resolveActivity(home, PackageManager.MATCH_DEFAULT_ONLY);
            if (ri != null && ri.activityInfo != null) return ri.activityInfo.packageName;
        } catch (Throwable ignored) {}
        return "com.miui.home";
    }

    String topPackage() {
        try {
            ActivityManager am = (ActivityManager) ctx.getSystemService(Context.ACTIVITY_SERVICE);
            List<ActivityManager.RunningTaskInfo> top = am.getRunningTasks(1);
            if (top != null && !top.isEmpty()) {
                ActivityManager.RunningTaskInfo t = top.get(0);
                if (t.baseActivity != null) return t.baseActivity.getPackageName();
                if (t.topActivity != null) return t.topActivity.getPackageName();
            }
        } catch (Throwable ignored) {}
        return "";
    }

    boolean topIsHome() {
        String topPkg = topPackage();
        return topPkg.isEmpty() || topPkg.equals(homePkg) || topPkg.equals(HOME_PKG);
    }

    void sendTaskList() {
        List<String> lines = new ArrayList<>();
        try {
            homePkg = resolveHomePackage();
            String topPkg = topPackage();
            boolean topIsHome = topPkg.isEmpty() || topPkg.equals(homePkg) || topPkg.equals(HOME_PKG);
            ActivityManager am = (ActivityManager) ctx.getSystemService(Context.ACTIVITY_SERVICE);
            PackageManager pm = ctx.getPackageManager();
            List<ActivityManager.RunningTaskInfo> tasks = am.getRunningTasks(40);
            File dir = new File(SHARE_DIR);
            if (!dir.exists()) dir.mkdirs();
            chmodPath(SHARE_DIR, 0755);
            lines.add("TASKS_BEGIN");
            lines.add("TOP|" + sanitize(topPkg) + "|" + (topIsHome ? "1" : "0"));
            Set<Integer> seen = new HashSet<>();
            int count = 0;
            if (tasks != null) {
                for (ActivityManager.RunningTaskInfo t : tasks) {
                    if (count >= 12) break;
                    if (t == null || t.baseActivity == null) continue;
                    String pkg = t.baseActivity.getPackageName();
                    if (pkg.equals(homePkg) || pkg.equals(HOME_PKG) || pkg.equals("com.android.systemui")) continue;
                    if (!seen.add(t.taskId)) continue;
                    String label = pkg;
                    try {
                        ApplicationInfo ai = pm.getApplicationInfo(pkg, 0);
                        CharSequence cs = pm.getApplicationLabel(ai);
                        if (cs != null) label = cs.toString();
                    } catch (Throwable ignored) {}
                    label = sanitize(label);
                    String snap = prepareSnapshot(t.taskId, dir);
                    String topClass = t.topActivity != null ? t.topActivity.getClassName() : "";
                    lines.add("TASK|" + t.taskId + "|" + sanitize(pkg) + "|" + label + "|" + snap + "|" + sanitize(topClass));
                    count++;
                }
            }
            lines.add("TASKS_END");
        } catch (Throwable t) {
            Log.w(TAG, "sendTaskList", t);
            lines.clear();
            lines.add("TASKS_BEGIN");
            lines.add("TASKS_END");
        }
        sendResponseBatch(lines);
    }

    List<Integer> collectTaskIds() {
        List<Integer> ids = new ArrayList<>();
        try {
            ActivityManager am = (ActivityManager) ctx.getSystemService(Context.ACTIVITY_SERVICE);
            List<ActivityManager.RunningTaskInfo> tasks = am.getRunningTasks(40);
            if (tasks == null) return ids;
            for (ActivityManager.RunningTaskInfo t : tasks) {
                if (t == null || t.baseActivity == null) continue;
                String pkg = t.baseActivity.getPackageName();
                if (pkg.equals(homePkg) || pkg.equals(HOME_PKG) || pkg.equals("com.android.systemui")) continue;
                if (!ids.contains(t.taskId)) ids.add(t.taskId);
            }
        } catch (Throwable ignored) {}
        return ids;
    }

    static String sanitize(String s) {
        if (s == null) return "";
        return s.replace('|', ' ').replace('\n', ' ').replace('\r', ' ');
    }

    List<File> snapshotDirs() {
        synchronized (snapLock) {
            long now = SystemClock.uptimeMillis();
            if (!snapshotDirs.isEmpty() && now - snapshotDirsAt < 5000) return new ArrayList<>(snapshotDirs);
            List<File> dirs = new ArrayList<>();
            File root = new File(SNAPSHOT_ROOT);
            File[] subs = root.listFiles();
            if (subs != null) {
                for (File f : subs) {
                    if (f.isDirectory()) dirs.add(f);
                    if (f.isFile() && f.getName().endsWith(".jpg")) dirs.add(root);
                }
            }
            if (dirs.isEmpty() && root.isDirectory()) dirs.add(root);
            snapshotDirs = dirs;
            snapshotDirsAt = now;
            return new ArrayList<>(dirs);
        }
    }

    String prepareSnapshot(int taskId, File shareDir) {
        File src = null;
        for (File dir : snapshotDirs()) {
            File a = new File(dir, taskId + ".jpg");
            if (a.isFile() && a.length() > 0) { src = a; break; }
            File b = new File(dir, taskId + "_reduced.jpg");
            if (b.isFile() && b.length() > 0) { src = b; break; }
        }
        if (src == null) return "";
        File dst = new File(shareDir, "task_" + taskId + ".jpg");
        try {
            if (!dst.exists() || dst.length() != src.length() || dst.lastModified() < src.lastModified()) {
                File tmp = new File(shareDir, "task_" + taskId + ".jpg.tmp");
                try (FileInputStream in = new FileInputStream(src);
                     FileOutputStream out = new FileOutputStream(tmp)) {
                    byte[] buf = new byte[32768];
                    int n;
                    while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
                }
                chmodPath(tmp.getAbsolutePath(), 0644);
                if (dst.exists()) dst.delete();
                if (!tmp.renameTo(dst)) {
                    tmp.delete();
                    return "";
                }
                dst.setLastModified(src.lastModified());
                chmodPath(dst.getAbsolutePath(), 0644);
            }
            return dst.getAbsolutePath();
        } catch (Throwable t) {
            Log.w(TAG, "snapshot " + taskId, t);
            return "";
        }
    }

    Object atm() throws Exception {
        Class<?> cls = Class.forName("android.app.ActivityTaskManager");
        return cls.getMethod("getService").invoke(null);
    }

    void launchTask(int taskId) {
        try {
            Object svc = atm();
            Method m = svc.getClass().getMethod("startActivityFromRecents", int.class, Bundle.class);
            Object res = m.invoke(svc, taskId, null);
            Log.i(TAG, "startActivityFromRecents(" + taskId + ") -> " + res);
            if (res instanceof Integer && ((Integer) res) < 0) {
                Method m2 = svc.getClass().getMethod("moveTaskToFront",
                        Class.forName("android.app.IApplicationThread"), String.class, int.class, int.class, Bundle.class);
                m2.invoke(svc, null, null, taskId, 0, null);
            }
        } catch (Throwable t) {
            Log.w(TAG, "launchTask " + taskId, t);
        }
    }

    void removeTask(int taskId) {
        try {
            Object svc = atm();
            Method m = svc.getClass().getMethod("removeTask", int.class);
            Object res = m.invoke(svc, taskId);
            Log.i(TAG, "removeTask(" + taskId + ") -> " + res);
        } catch (Throwable t) {
            Log.w(TAG, "removeTask " + taskId, t);
        }
    }

    void goHome() {
        try {
            // Ask the system for the HOME intent via the shell command; robust across OEMs.
            Runtime.getRuntime().exec(new String[]{
                    "/system/bin/sh", "-c",
                    "am start -a android.intent.action.MAIN -c android.intent.category.HOME >/dev/null 2>&1"
            }).waitFor();
        } catch (Throwable t) {
            Log.w(TAG, "goHome", t);
        }
    }

    void clearAll() {
        List<Integer> ids = collectTaskIds();
        for (int id : ids) {
            try { removeTask(id); } catch (Throwable t) { Log.w(TAG, "clearAll remove " + id, t); }
        }
        goHome();
        Log.i(TAG, "clearAll removed " + ids);
    }

    void startCommandCleanup() {
        // No-op placeholder: keeps service startup symmetrical and gives us a place for
        // periodic snapshot-cache trimming if ever needed.
    }
}
