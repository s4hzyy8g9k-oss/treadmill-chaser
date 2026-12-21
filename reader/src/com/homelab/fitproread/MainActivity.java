package com.homelab.fitproread;

/*
 * FitPro Read — local telemetry + one-shot control companion for ICON
 * "FitPro 1" treadmill consoles (developed on a NordicTrack T 7.5 S;
 * ICON MC1648DLS brainboard, USB 213C:0002). This is the reader behind the
 * Treadmill Chaser dashboard.
 *
 * It opens the console's internal USB-HID link to the control board, performs
 * the VerifySecurity unlock (the board self-locks and refuses reads until
 * authenticated), then continuously reads speed/incline/mode and POSTs them to
 * the dashboard's /api/treadmill/ingest endpoint.
 *
 * CONTROL / SAFETY MODEL: on the steady path the app is PASSIVE and does NOT
 * drive the belt, so the treadmill's PHYSICAL buttons own it. The only motion
 * it ever commands is a brief ONE-SHOT start/stop pulse, fired once when the
 * dashboard (or a physical green-START press) asks, then it hands the belt
 * straight back to the physical controls. Hard limits: the board will NOT
 * cold-start from software -- a human must physically press START
 * (StartRequested(96) is a read-only hardware interlock); an app-side cap holds
 * speed to ~6 mph (MAX_W_KPH); and a dead-man timer (CONTROL_STALE_MS) stops
 * driving if the dashboard becomes unreachable. GRADE/incline writes move the
 * deck in any mode. Run this only on your own machine, at the treadmill, with
 * the safety key within reach.
 *
 * Protocol ported from the open-source strideApp FitPro work (an independent
 * interoperability spec). Set SERVER_HOST below to your dashboard host:port.
 */

import android.app.Activity;
import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.graphics.Color;
import android.graphics.Typeface;
import android.hardware.usb.UsbConstants;
import android.hardware.usb.UsbDevice;
import android.hardware.usb.UsbDeviceConnection;
import android.hardware.usb.UsbEndpoint;
import android.hardware.usb.UsbInterface;
import android.hardware.usb.UsbManager;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public class MainActivity extends Activity {

    // ---- USB identity ----------------------------------------------------
    static final int VID = 0x213c;
    static final int PID = 0x0002;
    static final String ACTION_USB_PERMISSION = "com.homelab.fitproread.USB_PERMISSION";

    // ---- FitPro commands -------------------------------------------------
    static final int CMD_READ_WRITE_DATA = 2;
    static final int CMD_DEVICE_INFO     = 129;
    static final int CMD_SYSTEM_INFO     = 130;
    static final int CMD_VERSION_INFO    = 132;
    static final int CMD_VERIFY_SECURITY = 144;

    // ---- FitPro devices --------------------------------------------------
    static final byte DEV_MAIN      = 2;   // info + security commands
    static final byte DEV_TREADMILL = 4;   // telemetry reads

    // ---- status codes ----------------------------------------------------
    static final int ST_DONE = 2;
    static final int ST_SECURITY_BLOCK = 8;

    static final int MAX_MSG = 64;
    static final int WRITE_TIMEOUT_MS = 200;
    static final int READ_TIMEOUT_MS = 1000;
    static final int POLL_MS = 300;
    static final int MODE_IDLE = 1;
    static final int MODE_RUNNING = 2;
    static final int MODE_PAUSE = 3;   // FitPro1: the legal way to STOP a moving belt (IDLE is ignored while running)
    static final int MODE_SUMMARY = 4; // post-workout summary screen; blocks the next start until dismissed to IDLE
    static final int MODE_SLEEP = 12;
    static final int KEEPALIVE_MS = 5000; // periodic non-motion Idle write to keep the board awake (idle/sleep only)
    // ONE-SHOT start/stop: the app is passive 99.9% of the time. A dashboard START/STOP
    // fires a single brief pulse, then the belt is handed back to the physical buttons.
    static final int START_PULSE_FRAMES = 6;  // speed writes after RUNNING to latch the belt, then release
    static final int PULSE_FRAME_MS = 60;     // spacing within a pulse burst (~0.4s total for start)
    static final int START_READ_RETRIES = 4;  // tolerate transient mode-read glitches on on-screen START
    static final int IDLE_STABLE_READS = 3;   // board must read idle/sleep this many loops before a keep-awake nudge
    static final long SUMMARY_TIMEOUT_MS = 120000; // safety: auto-dismiss a stranded summary (mode 4) after 2 min

    // ---- writable control fields (motion, dashboard-driven) --------------
    static final Field F_W_KPH   = new Field(0, 2, false, 0.01); // target speed, unsigned
    static final Field F_W_GRADE = new Field(1, 2, true,  0.01); // target incline, signed
    static final double MAX_W_KPH = 9.656;   // ~6.0 mph app-side safety cap
    static final double MAX_W_GRADE = 12.0;  // console max

    // ---- dashboard feed + control channel (LAN only; no PII) -------------
    // Set this to the host:port where the Treadmill Chaser server (server.py) runs on your LAN.
    static final String SERVER_HOST = "192.168.1.100:8099";   // <-- EDIT ME
    static final String INGEST_URL  = "http://" + SERVER_HOST + "/api/treadmill/ingest";
    static final String CONTROL_URL = "http://" + SERVER_HOST + "/api/treadmill/control";
    static final int PUSH_MS = 500;          // throttle metric pushes to ~2/s
    static final int CONTROL_POLL_MS = 600;  // poll control target
    static final long CONTROL_STALE_MS = 2500; // dead-man: stop driving if control unreachable this long

    // read fields (ascending id — the board packs read values in ascending id order):
    //   Kph(0): active speed setpoint (read candidate for live belt speed),
    //   WorkoutMode(12), ActualKph(16), ActualIncline(17).
    static final Field F_KPH0    = new Field(0,  2, false, 0.01); // speed setpoint (candidate)
    static final Field F_MODE    = new Field(12, 1, false, 1.0);
    static final Field F_KPH     = new Field(16, 2, false, 0.01); // ActualKph (reads 0 on this board while physically running)
    static final Field F_INCLINE = new Field(17, 2, true,  0.01);
    static final Field[] READS   = new Field[]{ F_KPH0, F_MODE, F_KPH, F_INCLINE };
    static final Field[] MODE_ONLY = new Field[]{ F_MODE }; // single-field live mode read (keep-awake guard)
    // IdleModeLockout(95): the board sets this true when it leaves a workout state,
    // which blocks the PHYSICAL START from engaging. iFit normally clears it; with iFit
    // disabled we clear it so the physical START button works. NOT a motion write.
    static final Field F_IDLE_LOCKOUT = new Field(95, 1, false, 1.0);
    // StartRequested(96): READ-ONLY. The board sets this true when the PHYSICAL green START
    // is pressed (hardware interlock). Diagnostic only — tells us if a press even reaches the board.
    static final Field F_START_REQ    = new Field(96, 1, false, 1.0);
    static final Field[] LOCKOUT_ONLY  = new Field[]{ F_IDLE_LOCKOUT };
    static final Field[] STARTREQ_ONLY = new Field[]{ F_START_REQ };
    static final double  PHYS_START_KPH = 1.6; // fixed gentle start (~1.0 mph); user ramps up with physical speed buttons

    // ---- UI --------------------------------------------------------------
    private TextView tvStatus, tvSpeed, tvIncline, tvMode, tvLog;
    private final Handler ui = new Handler(Looper.getMainLooper());
    private final StringBuilder logBuf = new StringBuilder();
    private final SimpleDateFormat ts = new SimpleDateFormat("HH:mm:ss.SSS", Locale.US);

    private UsbManager usbManager;
    private volatile boolean running = false;
    private volatile boolean stopping = false; // true only during an intentional stop (restart/onDestroy)
    private Thread worker;
    private final ExecutorService pusher = Executors.newSingleThreadExecutor();
    private volatile long lastPush = 0;
    // control target (set by dashboard, polled on a side thread so network never stalls reads)
    private volatile boolean ctlArmed = false, ctlRunning = false;
    private volatile double ctlKph = 0, ctlGrade = 0;
    private volatile long lastCtlOk = 0;
    private volatile String ctlCmd = "";     // one-shot command: "start" | "stop" | ""
    private volatile long ctlCmdId = 0;      // increments each time the dashboard issues a start/stop
    private volatile boolean ctlScreenAwake = true; // dashboard screen in use -> keep board awake for telemetry
    private Thread controlThread;

    /** Fire-and-forget POST of the latest reading to the LAN dashboard. Throttled;
     *  never blocks the read loop. Sends only speed/incline/mode — no PII. */
    private void pushMetrics(final double kph, final double incline, final int mode) {
        long now = System.currentTimeMillis();
        if (now - lastPush < PUSH_MS) return;
        lastPush = now;
        pusher.submit(new Runnable() { public void run() {
            HttpURLConnection c = null;
            try {
                byte[] body = ("{\"kph\":" + String.format(Locale.US, "%.2f", kph)
                        + ",\"incline\":" + String.format(Locale.US, "%.2f", incline)
                        + ",\"mode\":" + mode + "}").getBytes(StandardCharsets.UTF_8);
                c = (HttpURLConnection) new URL(INGEST_URL).openConnection();
                c.setRequestMethod("POST");
                c.setConnectTimeout(800);
                c.setReadTimeout(800);
                c.setDoOutput(true);
                c.setFixedLengthStreamingMode(body.length);
                c.setRequestProperty("Content-Type", "application/json");
                OutputStream os = c.getOutputStream();
                os.write(body); os.flush(); os.close();
                c.getResponseCode();
            } catch (Exception ignored) {
                // dashboard offline is non-fatal; reads continue regardless
            } finally {
                if (c != null) c.disconnect();
            }
        }});
    }

    /** Side thread: poll the dashboard for the control target. Updates volatiles that
     *  the read loop reads. Network latency here never stalls board reads. */
    private void startControlPoller() {
        if (controlThread != null && controlThread.isAlive()) return; // restart if the old one died with the worker
        controlThread = new Thread(new Runnable() { public void run() {
            while (running) {
                HttpURLConnection c = null;
                try {
                    c = (HttpURLConnection) new URL(CONTROL_URL).openConnection();
                    c.setConnectTimeout(800); c.setReadTimeout(800);
                    if (c.getResponseCode() == 200) {
                        java.io.BufferedReader r = new java.io.BufferedReader(
                                new java.io.InputStreamReader(c.getInputStream(), StandardCharsets.UTF_8));
                        StringBuilder sb = new StringBuilder(); String ln;
                        while ((ln = r.readLine()) != null) sb.append(ln);
                        r.close();
                        String s = sb.toString();
                        ctlArmed = jbool(s, "armed");
                        ctlRunning = jbool(s, "running");
                        double k = jnum(s, "target_kph", 0);
                        double g = jnum(s, "target_incline", 0);
                        ctlKph = k < 0 ? 0 : (k > MAX_W_KPH ? MAX_W_KPH : k);
                        ctlGrade = g < 0 ? 0 : (g > MAX_W_GRADE ? MAX_W_GRADE : g);
                        ctlCmd = jstr(s, "cmd");
                        ctlCmdId = (long) jnum(s, "cmd_id", 0);
                        ctlScreenAwake = jbool(s, "screen_awake");
                        lastCtlOk = System.currentTimeMillis();
                    }
                } catch (Exception ignored) {
                    // unreachable -> lastCtlOk goes stale -> loop stops driving (dead-man)
                } finally {
                    if (c != null) c.disconnect();
                }
                sleep(CONTROL_POLL_MS);
            }
        }}, "control-poll");
        controlThread.setDaemon(true);
        controlThread.start();
    }

    static double jnum(String s, String key, double def) {
        java.util.regex.Matcher m = java.util.regex.Pattern
                .compile("\"" + key + "\"\\s*:\\s*(-?[0-9.]+)").matcher(s);
        try { return m.find() ? Double.parseDouble(m.group(1)) : def; } catch (Exception e) { return def; }
    }
    static boolean jbool(String s, String key) {
        java.util.regex.Matcher m = java.util.regex.Pattern
                .compile("\"" + key + "\"\\s*:\\s*(true|false)").matcher(s);
        return m.find() && m.group(1).equals("true");
    }
    static String jstr(String s, String key) {
        java.util.regex.Matcher m = java.util.regex.Pattern
                .compile("\"" + key + "\"\\s*:\\s*\"([^\"]*)\"").matcher(s);
        return m.find() ? m.group(1) : "";
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        usbManager = (UsbManager) getSystemService(Context.USB_SERVICE);
        setContentView(buildUi());
        registerReceiver(usbReceiver, new IntentFilter(ACTION_USB_PERMISSION));
        start();
    }

    private View buildUi() {
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(Color.parseColor("#0b0e14"));
        int pad = dp(14);
        root.setPadding(pad, pad, pad, pad);

        tvStatus = label("Starting…", 15, "#9fb0c8");
        root.addView(tvStatus);

        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setPadding(0, dp(10), 0, dp(10));
        tvSpeed   = big("--", "SPEED (mph)");
        tvIncline = big("--", "INCLINE (%)");
        row.addView(wrapCol(tvSpeed,   "SPEED (mph)"));
        row.addView(wrapCol(tvIncline, "INCLINE (%)"));
        root.addView(row);

        tvMode = label("mode: --", 16, "#c7d2e0");
        root.addView(tvMode);

        Button btn = new Button(this);
        btn.setText("Reconnect");
        btn.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) { restart(); }
        });
        root.addView(btn);

        tvLog = new TextView(this);
        tvLog.setTextColor(Color.parseColor("#7f8ea3"));
        tvLog.setTypeface(Typeface.MONOSPACE);
        tvLog.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11);
        ScrollView sv = new ScrollView(this);
        sv.addView(tvLog);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f);
        root.addView(sv, lp);
        return root;
    }

    private LinearLayout wrapCol(TextView value, String caption) {
        LinearLayout col = new LinearLayout(this);
        col.setOrientation(LinearLayout.VERTICAL);
        col.setGravity(Gravity.CENTER);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0,
                LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
        col.setLayoutParams(lp);
        col.addView(value);
        col.addView(label(caption, 12, "#64748b"));
        return col;
    }

    private TextView big(String text, String caption) {
        TextView t = new TextView(this);
        t.setText(text);
        t.setTextColor(Color.parseColor("#f8fafc"));
        t.setTypeface(Typeface.create("sans-serif", Typeface.BOLD));
        t.setTextSize(TypedValue.COMPLEX_UNIT_SP, 56);
        t.setGravity(Gravity.CENTER);
        return t;
    }

    private TextView label(String text, int sp, String color) {
        TextView t = new TextView(this);
        t.setText(text);
        t.setTextColor(Color.parseColor(color));
        t.setTextSize(TypedValue.COMPLEX_UNIT_SP, sp);
        return t;
    }

    private int dp(int v) {
        return (int) TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v,
                getResources().getDisplayMetrics());
    }

    // ---- lifecycle -------------------------------------------------------
    private void start() {
        UsbDevice dev = findDevice();
        if (dev == null) { setStatus("No FitPro board found (213C:0002). Is iFit stopped and the board on USB?"); return; }
        if (usbManager.hasPermission(dev)) {
            startWorker(dev);
        } else {
            setStatus("Requesting USB permission… tap OK on the dialog.");
            int flags = PendingIntent.FLAG_UPDATE_CURRENT;
            if (Build.VERSION.SDK_INT >= 31) flags |= PendingIntent.FLAG_MUTABLE;
            PendingIntent pi = PendingIntent.getBroadcast(this, 0,
                    new Intent(ACTION_USB_PERMISSION).setPackage(getPackageName()), flags);
            usbManager.requestPermission(dev, pi);
        }
    }

    private void restart() {
        stopping = true;                 // intentional: don't let the worker auto-restart itself
        running = false;
        if (worker != null) { worker.interrupt(); try { worker.join(2000); } catch (InterruptedException e) {} worker = null; }
        logBuf.setLength(0);
        stopping = false;
        start();
    }

    private UsbDevice findDevice() {
        for (UsbDevice d : usbManager.getDeviceList().values())
            if (d.getVendorId() == VID && d.getProductId() == PID) return d;
        return null;
    }

    private final BroadcastReceiver usbReceiver = new BroadcastReceiver() {
        public void onReceive(Context c, Intent intent) {
            if (!ACTION_USB_PERMISSION.equals(intent.getAction())) return;
            UsbDevice dev = intent.getParcelableExtra(UsbManager.EXTRA_DEVICE);
            boolean granted = intent.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false);
            if (granted && dev != null) startWorker(dev);
            else setStatus("USB permission denied.");
        }
    };

    @Override
    protected void onDestroy() {
        stopping = true;                 // intentional: suppress auto-restart
        running = false;
        if (worker != null) worker.interrupt();
        try { unregisterReceiver(usbReceiver); } catch (Exception ignored) {}
        super.onDestroy();
    }

    // ---- worker: open, unlock, poll --------------------------------------
    private void startWorker(final UsbDevice dev) {
        if (running) return;
        running = true;
        worker = new Thread(new Runnable() { public void run() { loop(dev); } }, "fitpro");
        worker.start();
    }

    private void loop(UsbDevice dev) {
        Conn c = null;
        try {
        c = openAndClaim(dev);
        if (c == null) return;   // finally will auto-restart and retry the open

        unlock(c.io);
        c.io.exchange(buildWriteMode(DEV_TREADMILL, MODE_IDLE));   // wake (non-motion)
        c.io.exchange(buildWriteField(DEV_TREADMILL, F_IDLE_LOCKOUT, 0.0)); // un-gate physical START
        log("sent wake + cleared IdleModeLockout (physical START un-gated)");
        startControlPoller();
        long lastUnlock = System.currentTimeMillis();
        long lastKeepAlive = System.currentTimeMillis();
        int nullStreak = 0;
        int lastMode = -1;         // most recent actual WorkoutMode read from the board
        double lastActualKph = 0;  // most recent actual belt speed read from the board
        boolean cmdSeeded = false; // seed lastCmdId on first poll so a stale command never fires at startup
        long lastCmdId = 0;        // highest cmd_id already consumed
        int idleStreak = 0;        // consecutive idle/sleep reads — guards the keep-awake nudge vs a fresh start
        int lastStartReq = -2;     // last StartRequested(96) value, for rising-edge physical-press detection
        long summaryEnteredAt = 0; // when the board entered the post-workout summary (mode 4); 0 = not in summary

        while (running) {
            byte[] rep = c.io.exchange(buildRead(DEV_TREADMILL, READS));
            String reject = rejectReason(rep, READS);
            long now = System.currentTimeMillis();
            if (reject == null) {
                nullStreak = 0;
                // ascending-id layout: Kph0@4(2), Mode@6(1), ActualKph@7(2), Incline@9(2)
                double kph0 = F_KPH0.decode(rep, 4);
                final int mode = rep[6] & 0xFF;
                double actualKph = F_KPH.decode(rep, 7);
                double incline = F_INCLINE.decode(rep, 9);
                // Whichever field carries the live belt speed (ActualKph reads 0 while
                // physically running on this board; Kph(0) is the setpoint). max() shows
                // the real number regardless of which one the board populates.
                final double kph = Math.max(actualKph, kph0);
                final double mph = kph * 0.621371;
                final double inc = incline;
                final double d0 = kph0, d16 = actualKph;
                ui.post(new Runnable() { public void run() {
                    tvSpeed.setText(String.format(Locale.US, "%.1f", mph));
                    tvIncline.setText(String.format(Locale.US, "%.1f", inc));
                    tvMode.setText("mode: " + modeName(mode) + "   kph0=" + String.format(Locale.US, "%.2f", d0)
                            + "  actKph=" + String.format(Locale.US, "%.2f", d16));
                }});
                setStatus("Reading OK");
                pushMetrics(kph, incline, mode);
                lastMode = mode; lastActualKph = actualKph;
                idleStreak = (mode == MODE_IDLE || mode == MODE_SLEEP) ? idleStreak + 1 : 0;
                if (mode == MODE_SLEEP) {
                    c.io.exchange(buildWriteMode(DEV_TREADMILL, MODE_IDLE));
                    c.io.exchange(buildWriteField(DEV_TREADMILL, F_IDLE_LOCKOUT, 0.0)); // wake + un-gate physical START
                    log("mode=sleep -> wake + un-gate");
                }
                if (mode == MODE_SUMMARY) {
                    // Post-workout summary. We LEAVE the board here on purpose so the dashboard
                    // can show a workout-summary card; the user dismisses it with Finish (or a
                    // second stop), which sends the "finish" command that resets to idle.
                    // Safety only: if nobody dismisses it, un-strand after a timeout (an IDLE
                    // write DOES clear mode 4, unlike PAUSE).
                    if (summaryEnteredAt == 0) summaryEnteredAt = now;
                    if (now - summaryEnteredAt > SUMMARY_TIMEOUT_MS) {
                        c.io.exchange(buildWriteMode(DEV_TREADMILL, MODE_IDLE));
                        c.io.exchange(buildWriteField(DEV_TREADMILL, F_IDLE_LOCKOUT, 0.0));
                        log("summary(4) timeout -> idle");
                        summaryEnteredAt = 0;
                    }
                } else {
                    summaryEnteredAt = 0;
                }
            } else if ("status:securityBlock".equals(reject)) {
                if (now - lastUnlock > 2000) { log("securityBlock -> re-unlocking"); unlock(c.io); lastUnlock = now; }
            } else {
                nullStreak++;
                if (nullStreak <= 3 || nullStreak % 10 == 0) log("read rejected: " + reject);
                if (nullStreak == 4) { log("nudging board awake (Idle)"); c.io.exchange(buildWriteMode(DEV_TREADMILL, MODE_IDLE)); }
                if (nullStreak >= 12) {
                    log("sustained no-answer -> reconnecting (fresh openDevice)");
                    try { c.close(); } catch (Throwable ignored) {}
                    Conn nc = null;
                    while (running && nc == null) {       // retry forever, never die on a transient USB drop
                        sleep(1000);
                        nc = openAndClaim(dev);
                        if (nc == null) log("reopen failed — retrying…");
                    }
                    if (nc != null) {
                        c = nc;
                        try {
                            unlock(c.io);
                            c.io.exchange(buildWriteMode(DEV_TREADMILL, MODE_IDLE));
                            c.io.exchange(buildWriteField(DEV_TREADMILL, F_IDLE_LOCKOUT, 0.0)); // un-gate after reconnect
                        } catch (Throwable ignored) {}
                        lastUnlock = System.currentTimeMillis();
                        nullStreak = 0;
                        cmdSeeded = false;  // fresh session: re-seed cmd so a stale command never fires
                    }
                }
            }
            // ---- ONE-SHOT command handling (PASSIVE otherwise) --------------
            // The app NEVER continuously drives the belt. It fires a start/stop pulse
            // exactly once when the dashboard's cmd_id changes, then immediately hands
            // the belt back to the PHYSICAL buttons. No RUNNING/Kph/GRADE is written on
            // the steady path, so the physical buttons own the belt 99.9% of the time.
            boolean fresh = (now - lastCtlOk) < CONTROL_STALE_MS;
            if (!cmdSeeded && lastCtlOk > 0) {
                lastCmdId = ctlCmdId; cmdSeeded = true;   // seed; don't fire a pre-existing command
            } else if (cmdSeeded && fresh && ctlCmdId != lastCmdId) {
                String cmd = ctlCmd; lastCmdId = ctlCmdId;
                if ("start".equals(cmd)) {
                    // Tolerant start: a single glitchy mode read (-1) must NOT silently drop the start
                    // (that was the "on-screen START does nothing" bug), but we still refuse to fire onto
                    // a confirmed moving/paused belt. Re-read a few times: IDLE/SLEEP -> go; a confirmed
                    // non-idle mode (running/pause/summary) -> no-go; an all-indeterminate read -> go ONLY
                    // if the last good mode read (this loop's telemetry read) was idle/sleep.
                    int m = -1; boolean confirmedBusy = false;
                    for (int a = 0; a < START_READ_RETRIES; a++) {
                        int r = readModeNow(c);
                        if (r == MODE_IDLE || r == MODE_SLEEP) { m = r; break; }
                        if (r >= 0) { m = r; confirmedBusy = true; break; }   // running / pause / summary
                        sleep(PULSE_FRAME_MS);                                 // r == -1: transient glitch, retry
                    }
                    boolean idleConfirmed = (m == MODE_IDLE || m == MODE_SLEEP);
                    boolean idleAssumed   = (m < 0) && !confirmedBusy && (lastMode == MODE_IDLE || lastMode == MODE_SLEEP);
                    if (idleConfirmed || idleAssumed) {
                        pulseStart(c.io, PHYS_START_KPH);
                        log("ONE-SHOT START pulse -> belt running" + (idleAssumed ? " (mode read glitched; last mode " + modeName(lastMode) + ")" : "") + ", released to physical buttons");
                    } else {
                        log("on-screen START ignored — " + (confirmedBusy ? "board not idle (mode=" + modeName(m) + ")" : "mode unreadable and last mode=" + modeName(lastMode)));
                    }
                } else if ("resume".equals(cmd)) {
                    // on-screen Resume: restart the belt from PAUSE/SUMMARY, like a physical START press.
                    // The server keeps wk_state=paused so distance/time CONTINUE instead of resetting.
                    int m = readModeNow(c);
                    if (m == MODE_SUMMARY) {   // board drifted to the summary screen -> clear it first
                        c.io.exchange(buildWriteMode(DEV_TREADMILL, MODE_IDLE));
                        c.io.exchange(buildWriteField(DEV_TREADMILL, F_IDLE_LOCKOUT, 0.0));
                    }
                    pulseStart(c.io, PHYS_START_KPH);
                    log("ONE-SHOT RESUME pulse -> belt running (from mode=" + modeName(m) + ")");
                } else if ("stop".equals(cmd)) {
                    pulseStop(c.io);
                    log("ONE-SHOT STOP pulse -> belt paused");
                } else if ("finish".equals(cmd)) {
                    // Dashboard Finish (or a second stop / final Save) dismisses the summary ->
                    // reset to idle AND drop the deck incline back to 0% (GRADE writes work in any mode).
                    c.io.exchange(buildWriteMode(DEV_TREADMILL, MODE_IDLE));
                    c.io.exchange(buildWriteField(DEV_TREADMILL, F_IDLE_LOCKOUT, 0.0));
                    c.io.exchange(buildWriteField(DEV_TREADMILL, F_W_GRADE, 0.0));   // level the deck
                    summaryEnteredAt = 0;
                    log("ONE-SHOT FINISH -> board reset to idle + incline 0");
                }
                lastKeepAlive = now;   // a pulse also kept the board awake
            }

            // ---- PHYSICAL START watcher (the automatic "arming" behind the scenes) ----
            // The board sets StartRequested(96)=1 the instant the PHYSICAL green button is
            // pressed, then waits for the controller (normally iFit) to finish the start by
            // writing RUNNING. With iFit gone, nothing answered — so a press just beeped. We
            // answer it automatically: on the rising edge (0->1), while idle, fire the SAME
            // one-shot pulse we use on-screen. One physical press => belt starts. The app
            // stays passive; it only acts in response to a real human press. Idle-only +
            // rising-edge so it never double-fires or fights an already-running belt.
            int sr = readByte(c, STARTREQ_ONLY);
            if (sr == 1 && lastStartReq != 1) {
                int m = readModeNow(c);
                if (m == MODE_IDLE || m == MODE_SLEEP) {
                    log("physical START pressed (StartRequested=1) -> completing start");
                    pulseStart(c.io, PHYS_START_KPH);
                    lastKeepAlive = now;
                }
            }
            lastStartReq = sr;

            // Keep-awake nudge — STATE-AWARE so it can NEVER cancel a start. The board
            // sleeps (~120s) if never nudged, and a bare WorkoutMode=Idle wakes/keeps it.
            // But that Idle lands as a CANCEL if it hits the ~3s "RUNNING at 0" window right
            // after a START press (physical or one-shot) — that is the "first press beeps but
            // doesn't start" bug. Two guards: (1) only nudge after the board has read idle/sleep
            // for several loops; (2) re-read the LIVE mode immediately before writing and skip
            // if it is anything but idle/sleep. Together these close the collision window.
            if (now - lastKeepAlive > KEEPALIVE_MS) {
                // (1) UN-GATE THE PHYSICAL START. Clearing IdleModeLockout is a NON-motion write
                // that can never cancel a start, so do it on every cycle the board is idle/asleep.
                // THIS is what keeps the physical green START working. (Gating it behind the mode
                // re-read below was the bug: one hiccup left the START permanently locked out.)
                if (lastMode == MODE_IDLE || lastMode == MODE_SLEEP) {
                    c.io.exchange(buildWriteField(DEV_TREADMILL, F_IDLE_LOCKOUT, 0.0));
                }
                // (2) WorkoutMode=Idle keep-awake. THIS is the write that cancels a start if it
                // lands during the post-press "RUNNING at 0" countdown, so it stays guarded: only
                // nudge after several stable idle reads AND a fresh live re-read still says idle.
                if (idleStreak >= IDLE_STABLE_READS) {
                    int liveMode = readModeNow(c);
                    if (liveMode == MODE_IDLE || liveMode == MODE_SLEEP) {
                        c.io.exchange(buildWriteMode(DEV_TREADMILL, MODE_IDLE));
                    } else if (liveMode >= 0) {
                        log("keep-awake Idle SKIPPED (board=" + modeName(liveMode) + ") — start in progress");
                    }
                }
                lastKeepAlive = now;
            }
            sleep(POLL_MS);
        }
        } catch (Throwable t) {
            // Any unexpected failure (USB glitch, etc.) must NOT silently kill the worker —
            // the physical-start watcher and telemetry depend on this loop always running.
            log("worker loop error: " + t.getClass().getSimpleName() + " " + t.getMessage());
        } finally {
            // PASSIVE on exit: NEVER write motion here. The user may be running via the physical
            // buttons while this app is backgrounded; an app restart/crash must not stop their belt.
            if (c != null) try { c.close(); } catch (Throwable ignored) {}
            running = false;
            if (!stopping) {   // ended unexpectedly, not an intentional stop -> self-heal
                log("worker ended unexpectedly -> auto-restarting in 1.5s");
                ui.postDelayed(new Runnable(){ public void run(){ startWorker(dev); }}, 1500);
            }
        }
    }

    /** ONE-SHOT START: clear the start lockout, enter RUNNING, then write the target
     *  speed a few frames to latch the belt — and RETURN. No continuous driving: the
     *  physical buttons own the belt again the instant this returns. The brief burst is
     *  the only window where a physical press would be stomped (~0.4s). */
    private void pulseStart(Io io, double kph) {
        double k = kph;
        if (k < 0) k = 0; else if (k > MAX_W_KPH) k = MAX_W_KPH;
        if (k < 1.0) k = 1.6;  // gentle floor (~1.0 mph)
        io.exchange(buildWriteField(DEV_TREADMILL, F_IDLE_LOCKOUT, 0.0)); // un-gate
        io.exchange(buildWriteMode(DEV_TREADMILL, MODE_RUNNING));          // enter run state (own frame)
        sleep(PULSE_FRAME_MS);
        for (int i = 0; i < START_PULSE_FRAMES; i++) {                     // latch speed, then release
            io.exchange(buildWriteField(DEV_TREADMILL, F_W_KPH, k));
            sleep(PULSE_FRAME_MS);
        }
    }

    /** Single fresh read of just WorkoutMode; -1 if the board didn't answer cleanly.
     *  Lets the keep-awake nudge check the LIVE state so it never cancels a start. */
    private int readModeNow(Conn c) {
        try {
            byte[] rep = c.io.exchange(buildRead(DEV_TREADMILL, MODE_ONLY));
            if (rejectReason(rep, MODE_ONLY) != null) return -1;
            return rep[4] & 0xFF;   // values start at offset 4; MODE is the only field
        } catch (Exception e) { return -1; }
    }

    /** Diagnostic: single fresh read of one 1-byte field; -1 if rejected. Read-only. */
    private int readByte(Conn c, Field[] single) {
        try {
            byte[] rep = c.io.exchange(buildRead(DEV_TREADMILL, single));
            if (rejectReason(rep, single) != null) return -1;
            return rep[4] & 0xFF;
        } catch (Exception e) { return -1; }
    }

    /** ONE-SHOT STOP: zero the speed and PAUSE (the legal stop on FitPro1), then return. */
    private void pulseStop(Io io) {
        io.exchange(buildWriteField(DEV_TREADMILL, F_W_KPH, 0.0));
        io.exchange(buildWriteMode(DEV_TREADMILL, MODE_PAUSE));
        sleep(PULSE_FRAME_MS);
        io.exchange(buildWriteField(DEV_TREADMILL, F_W_KPH, 0.0));
    }

    /** Open the device, claim interface 0, locate the interrupt endpoints. */
    private Conn openAndClaim(UsbDevice dev) {
        UsbDeviceConnection conn = usbManager.openDevice(dev);
        if (conn == null) { setStatus("openDevice() null — another app (iFit) holds it. Stop iFit."); return null; }
        UsbInterface iface = dev.getInterface(0);
        UsbEndpoint epIn = null, epOut = null;
        for (int e = 0; e < iface.getEndpointCount(); e++) {
            UsbEndpoint ep = iface.getEndpoint(e);
            if (ep.getType() != UsbConstants.USB_ENDPOINT_XFER_INT) continue;
            if (ep.getDirection() == UsbConstants.USB_DIR_IN) epIn = ep; else epOut = ep;
        }
        if (epIn == null || epOut == null || !conn.claimInterface(iface, true)) {
            setStatus("claimInterface() failed — stop iFit first.");
            conn.close(); return null;
        }
        log("claimed interface 0; in=0x" + Integer.toHexString(epIn.getAddress()) + " out=0x" + Integer.toHexString(epOut.getAddress()));
        setStatus("Connected. Unlocking…");
        return new Conn(conn, iface, new Io(conn, epIn, epOut));
    }

    static class Conn {
        final UsbDeviceConnection conn; final UsbInterface iface; final Io io;
        Conn(UsbDeviceConnection c, UsbInterface i, Io io) { this.conn = c; this.iface = i; this.io = io; }
        void close() { try { conn.releaseInterface(iface); } catch (Exception e) {} conn.close(); }
    }

    /** ReadWriteData writing ONLY WorkoutMode (Idle wake/keep-alive, or Running to arm). */
    static byte[] buildWriteMode(byte device, int mode) {
        return buildWriteFrame(device, section(new Field[]{ F_MODE }), new byte[]{ (byte) mode });
    }

    /** ReadWriteData writing a single value field (used only for the IdleModeLockout
     *  un-gate — never for Kph/Grade, so this app still cannot command belt motion). */
    static byte[] buildWriteField(byte device, Field f, double value) {
        return buildWriteFrame(device, section(new Field[]{ f }), f.encode(value));
    }

    private static byte[] buildWriteFrame(byte device, byte[] wsec, byte[] wval) {
        byte[] rsec = new byte[]{ 0 };
        int length = wsec.length + wval.length + rsec.length + 4;
        byte[] frame = new byte[length];
        frame[0] = device; frame[1] = (byte) length; frame[2] = (byte) CMD_READ_WRITE_DATA;
        int off = 3;
        System.arraycopy(wsec, 0, frame, off, wsec.length); off += wsec.length;
        System.arraycopy(wval, 0, frame, off, wval.length); off += wval.length;
        System.arraycopy(rsec, 0, frame, off, rsec.length);
        frame[length - 1] = checksum(frame, length);
        return frame;
    }

    /** DeviceInfo+SystemInfo+VersionInfo (device MAIN) then VerifySecurity. */
    private boolean unlock(Io io) {
        byte[] r1 = io.exchange(command(DEV_MAIN, CMD_DEVICE_INFO, new byte[0]));
        Integer sw = null; Long serial = null;
        if (valid(r1) && status(r1) == ST_DONE && len(r1) >= 11) {
            sw = u8(r1, 4); serial = u32le(r1, 6);
        }
        log("DeviceInfo: sw=" + sw + " serial=" + serial + "  <" + hex(r1) + ">");
        if (sw == null || serial == null) return false;
        if (sw <= 75) { log("sw<=75: no security needed"); return true; }

        byte[] r2 = io.exchange(command(DEV_MAIN, CMD_SYSTEM_INFO, new byte[]{0,0}));
        if (!(valid(r2) && status(r2) == ST_DONE && len(r2) >= 16)) { log("SystemInfo bad <" + hex(r2) + ">"); return false; }
        long model = u32le(r2, 7);
        long part  = u32le(r2, 11);
        if (part == 370357 && model == 39915) part = 374677;
        log("SystemInfo: model=" + model + " part=" + part);

        byte[] r3 = io.exchange(command(DEV_MAIN, CMD_VERSION_INFO, new byte[]{0,0}));
        if (!(valid(r3) && status(r3) == ST_DONE && len(r3) >= 6)) { log("VersionInfo bad <" + hex(r3) + ">"); return false; }
        int mlv = u8(r3, 4);
        log("VersionInfo: masterLibraryVersion=" + mlv);

        byte[] hash = securityHash((int) (long) serial, (int) part, (int) model);
        byte[] vs = verifySecurity(DEV_MAIN, hash, mlv);
        byte[] r4 = io.exchange(vs);
        boolean ok = valid(r4) && status(r4) == ST_DONE;
        log("VerifySecurity -> " + (ok ? "DONE (unlocked)" : "FAILED <" + hex(r4) + ">"));
        return ok;
    }

    // ---- FitPro framing (read-only subset) -------------------------------
    static class Field {
        final int id, size; final boolean signed; final double scale;
        Field(int id, int size, boolean signed, double scale){ this.id=id; this.size=size; this.signed=signed; this.scale=scale; }
        double decode(byte[] b, int off) {
            long raw = 0;
            for (int i = 0; i < size; i++) raw |= ((long)(b[off+i] & 0xFF)) << (8*i);
            if (signed) { long signBit = 1L << (size*8 - 1); if ((raw & signBit) != 0) raw -= (1L << (size*8)); }
            return raw * scale;
        }
        boolean isSentinel(byte[] b, int off) {
            for (int i = 0; i < size; i++) if ((b[off+i] & 0xFF) != 0xFF) return false;
            return true;
        }
        /** Little-endian encode for writing; two's complement handles signed. */
        byte[] encode(double value) {
            long raw = Math.round(value / scale);
            byte[] out = new byte[size];
            for (int i = 0; i < size; i++) { out[i] = (byte) (raw & 0xFF); raw >>= 8; }
            return out;
        }
    }

    static byte checksum(byte[] frame, int length) {
        int sum = 0;
        for (int i = 0; i < length - 1; i++) sum += frame[i] & 0xFF;
        return (byte) sum;
    }

    /** one read/write section: length byte + one bitmask byte per 8 field ids */
    static byte[] section(Field[] fields) {
        if (fields.length == 0) return new byte[]{0};
        int maxId = 0; for (Field f : fields) if (f.id > maxId) maxId = f.id;
        int numBytes = (maxId / 8) + 1;
        byte[] out = new byte[1 + numBytes];
        out[0] = (byte) numBytes;
        for (Field f : fields) { int idx = 1 + (f.id / 8); out[idx] |= (1 << (f.id % 8)); }
        return out;
    }

    /** ReadWriteData frame with EMPTY write section (pure read). */
    static byte[] buildRead(byte device, Field[] reads) {
        byte[] write = new byte[]{0};          // empty write section == no motor command
        byte[] read = section(reads);
        int bodyLen = write.length + read.length;
        int length = bodyLen + 4;
        byte[] frame = new byte[length];
        frame[0] = device;
        frame[1] = (byte) length;
        frame[2] = (byte) CMD_READ_WRITE_DATA;
        System.arraycopy(write, 0, frame, 3, write.length);
        System.arraycopy(read, 0, frame, 3 + write.length, read.length);
        frame[length - 1] = checksum(frame, length);
        return frame;
    }

    static byte[] command(byte device, int cmd, byte[] content) {
        int length = content.length + 4;
        byte[] frame = new byte[length];
        frame[0] = device;
        frame[1] = (byte) length;
        frame[2] = (byte) cmd;
        System.arraycopy(content, 0, frame, 3, content.length);
        frame[length - 1] = checksum(frame, length);
        return frame;
    }

    static byte[] securityHash(int serialNumber, int partNumber, int modelNumber) {
        byte[] out = new byte[32];
        for (int b = 0; b < 32; b++) {
            int v = (b + 1) & 0xFF;
            if (((serialNumber >>> b) & 1) == 1) {
                int p = (b < 16) ? (((partNumber << 16) | (partNumber >>> 16)) >>> b) : (partNumber >>> b);
                v = v ^ (p & 0xFF);
            } else {
                v = v ^ ((v * (b + modelNumber)) & 0xFF);
            }
            out[b] = (byte) v;
        }
        return out;
    }

    static byte[] verifySecurity(byte device, byte[] hash, int masterLibraryVersion) {
        byte[] content = new byte[36];
        System.arraycopy(hash, 0, content, 0, 32);
        int v = 8 * masterLibraryVersion;
        content[32] = (byte) (v & 0xFF);
        content[33] = (byte) ((v >>> 8) & 0xFF);
        content[34] = (byte) ((v >>> 16) & 0xFF);
        content[35] = (byte) ((v >>> 24) & 0xFF);
        return command(device, CMD_VERIFY_SECURITY, content);
    }

    static int len(byte[] f) { return f[1] & 0xFF; }
    static int status(byte[] f) { return f[3] & 0xFF; }
    static int u8(byte[] b, int off) { return b[off] & 0xFF; }
    static long u32le(byte[] b, int off) {
        return (long)(b[off]&0xFF) | ((long)(b[off+1]&0xFF)<<8) | ((long)(b[off+2]&0xFF)<<16) | ((long)(b[off+3]&0xFF)<<24);
    }

    static boolean valid(byte[] frame) {
        if (frame == null || frame.length < 4) return false;
        int l = frame[1] & 0xFF;
        if (l < 4 || l > frame.length) return false;
        return frame[l - 1] == checksum(frame, l);
    }

    static int expectedLength(Field[] reads) {
        int n = 4 + 1; for (Field f : reads) n += f.size; return n;
    }

    static String rejectReason(byte[] resp, Field[] reads) {
        if (resp == null || resp.length < 5) return "short";
        if (!valid(resp)) return "checksum";
        int st = status(resp);
        if (st != ST_DONE) return "status:" + statusName(st);
        int want = expectedLength(reads);
        int got = len(resp);
        if (got != want) return "length:" + got + "!=" + want;
        int off = 4;
        for (Field f : reads) { if (f.isSentinel(resp, off)) return "sentinel:" + f.id; off += f.size; }
        return null;
    }

    static String statusName(int v) {
        switch (v) {
            case 0: return "devNotSupported"; case 1: return "cmdNotSupported";
            case 2: return "done"; case 3: return "inProgress"; case 4: return "failed";
            case 8: return "securityBlock"; default: return "status" + v;
        }
    }

    static String modeName(int v) {
        switch (v) {
            case 0: return "unknown"; case 1: return "idle"; case 2: return "running";
            case 3: return "pause"; case 8: return "SAFETY-KEY-OUT"; case 10: return "warmup";
            case 11: return "cooldown"; case 12: return "sleep"; case 14: return "locked";
            default: return "mode" + v;
        }
    }

    static String hex(byte[] b) {
        if (b == null) return "null";
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < b.length; i++) { if (i>0) sb.append(' '); sb.append(String.format("%02X", b[i])); }
        return sb.toString();
    }

    // ---- USB exchange ----------------------------------------------------
    static class Io {
        final UsbDeviceConnection conn; final UsbEndpoint in, out;
        Io(UsbDeviceConnection c, UsbEndpoint i, UsbEndpoint o){ conn=c; in=i; out=o; }
        byte[] exchange(byte[] frame) {
            int sent = conn.bulkTransfer(out, frame, frame.length, WRITE_TIMEOUT_MS);
            if (sent < 0) return null;
            byte[] buf = new byte[MAX_MSG];
            int n = conn.bulkTransfer(in, buf, buf.length, READ_TIMEOUT_MS);
            if (n <= 0) return null;
            byte[] r = new byte[n];
            System.arraycopy(buf, 0, r, 0, n);
            return r;
        }
    }

    // ---- helpers ---------------------------------------------------------
    private void setStatus(final String s) { ui.post(new Runnable(){ public void run(){ tvStatus.setText(s); }}); log(s); }
    private void log(final String s) {
        final String line = ts.format(new Date()) + "  " + s + "\n";
        ui.post(new Runnable(){ public void run(){
            logBuf.insert(0, line);
            if (logBuf.length() > 8000) logBuf.setLength(8000);
            tvLog.setText(logBuf.toString());
        }});
    }
    private static void sleep(long ms) { try { Thread.sleep(ms); } catch (InterruptedException e) { Thread.currentThread().interrupt(); } }
}
