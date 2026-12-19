package com.doubao.audiobridge;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.media.AudioFormat;
import android.media.AudioManager;
import android.media.AudioRecordingConfiguration;
import android.media.MediaCodec;
import android.media.MediaExtractor;
import android.media.MediaFormat;
import android.net.Uri;
import android.content.pm.PackageManager;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.VibrationEffect;
import android.os.Vibrator;
import android.os.IBinder;
import android.os.ParcelFileDescriptor;
import android.os.PowerManager;
import android.os.RemoteException;
import android.os.SystemClock;
import android.system.ErrnoException;
import android.system.Os;
import android.system.OsConstants;
import android.widget.Toast;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.Closeable;
import java.io.DataInputStream;
import java.io.EOFException;
import java.io.File;
import java.io.FileDescriptor;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.nio.ByteOrder;


import moe.shizuku.server.IRemoteProcess;
import moe.shizuku.server.IShizukuService;
import rikka.shizuku.Shizuku;

/**
 * Foreground service that owns the two root app_process helpers (adapted from GlassMic):
 * CaptureMain captures a source app's playback via an AudioPolicy loopback mix; InjectMain
 * feeds that PCM into a target app's recorders via an AudioPolicy injector mix.
 * A tiny in-app FIFO bridge forwards PCM16LE stereo 48 kHz frames between them.
 */
public class AudioBridgeService extends Service {
    public static final String ACTION_START = "com.doubao.audiobridge.action.START";
    public static final String ACTION_STOP = "com.doubao.audiobridge.action.STOP";
    public static final String ACTION_STATE = "com.doubao.audiobridge.action.STATE";

    public static final String EXTRA_SOURCE_PKG = "source_pkg";
    public static final String EXTRA_SOURCE_UID = "source_uid";
    public static final String EXTRA_TARGET_PKG = "target_pkg";
    public static final String EXTRA_TARGET_UID = "target_uid";
    public static final String EXTRA_MODE = "mode";
    public static final String EXTRA_FILE_URI = "file_uri";
    public static final String EXTRA_FILE_NAME = "file_name";

    public static final String MODE_ROOT = "root";
    public static final String MODE_SHIZUKU = "shizuku";
    public static final String EXTRA_STATE = "state";
    public static final String EXTRA_TEXT = "text";

    public static final String STATE_IDLE = "IDLE";
    public static final String STATE_STARTING = "STARTING";
    public static final String STATE_RUNNING = "RUNNING";
    public static final String STATE_ERROR = "ERROR";

    public static volatile String lastState = STATE_IDLE;
    public static volatile String lastText = "未启动";
    public static volatile String lastSourceLabel = "";
    public static volatile String lastTargetLabel = "";

    private static final String CHANNEL_ID = "bridge_running";
    private static final int NOTIF_ID = 101;

    private final Object lock = new Object();
    private Session session;
    private PowerManager.WakeLock wakeLock;


    private static final class Session {
        final String sourcePkg;
        final int sourceUid;
        final String targetPkg;
        final int targetUid;
        final String mode;
        final boolean stdio;
        final String fileUri;
        final boolean fileMode;
        final String fileName;
        final long createdAt = SystemClock.elapsedRealtime();

        File dir;
        File capFifo;
        File injFifo;
        Process injProc;
        Process capProc;
        OutputStream injStdin;
        OutputStream capStdin;
        DataInputStream capData;
        FileOutputStream injOut;
        InputStream capRawIn;
        OutputStream injRawOut;

        volatile boolean stopped;
        volatile boolean recordActive;   // app-side non-silenced active recording
        volatile boolean anyRecording;   // app-side any active recording config
        volatile boolean helperRecordActive; // helper-process (root/shell) non-silenced recording
        volatile boolean helperAnyRecording; // helper-process any recording
        volatile String detectError = null;
        volatile boolean watcherStop;
        volatile boolean injectStalled;
        volatile int stallCount;
        volatile String lastFileStatus = "";
        volatile String pcmPath = "";
        volatile long pcmFrames = 0;
        volatile boolean injReady;
        volatile boolean capReady;
        volatile boolean readyPublished;
        volatile String lastCaptureLine = "";
        volatile String lastInjectLine = "";
        boolean cleaned;

        Session(String sourcePkg, int sourceUid, String targetPkg, int targetUid, String mode,
                String fileUri, String fileName) {
            this.sourcePkg = sourcePkg;
            this.sourceUid = sourceUid;
            this.targetPkg = targetPkg;
            this.targetUid = targetUid;
            this.mode = mode == null ? MODE_ROOT : mode;
            this.stdio = MODE_SHIZUKU.equals(this.mode);
            this.fileUri = fileUri == null ? "" : fileUri;
            this.fileMode = this.fileUri.length() > 0;
            this.fileName = (fileName == null || fileName.length() == 0)
                    ? (this.fileMode ? "音频文件" : "") : fileName;
            this.capReady = this.fileMode; // 文件模式没有采集端
        }
    }

    @Override
    public void onCreate() {
        super.onCreate();
        ensureChannel();
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent == null) {
            stopSelf();
            return START_NOT_STICKY;
        }
        final String action = intent.getAction();
        if (ACTION_STOP.equals(action)) {
            final Session old = detachSession(true);
            if (old != null) cleanupSession(old);
            publish(STATE_IDLE, "已停止");
            releaseWakeLock();
            stopForegroundCompat();
            stopSelf();
            return START_NOT_STICKY;
        }
        if (ACTION_START.equals(action)) {
            final String spkg = intent.getStringExtra(EXTRA_SOURCE_PKG);
            final String tpkg = intent.getStringExtra(EXTRA_TARGET_PKG);
            final int suid = intent.getIntExtra(EXTRA_SOURCE_UID, -1);
            final int tuid = intent.getIntExtra(EXTRA_TARGET_UID, -1);
            final String mode = intent.getStringExtra(EXTRA_MODE);
            final String fileUri = intent.getStringExtra(EXTRA_FILE_URI);
            final String fileName = intent.getStringExtra(EXTRA_FILE_NAME);
            final boolean fileMode = fileUri != null && fileUri.trim().length() > 0;

            ensureChannel();
            acquireWakeLock();
            try {
                startForeground(NOTIF_ID, buildNotification("正在启动…", "准备 Root 音频通道"));
            } catch (Throwable t) {
                publish(STATE_ERROR, "无法启动前台服务：" + (t.getMessage() == null ? t.getClass().getSimpleName() : t.getMessage()));
                stopSelf();
                return START_NOT_STICKY;
            }

            final Session old = detachSession(true);
            if (old != null) cleanupSession(old);

            if (fileMode) {
                if (tpkg == null || tuid < 0) {
                    publish(STATE_ERROR, "参数不完整，请重新选择接收应用");
                    stopForegroundCompat();
                    stopSelf();
                    return START_NOT_STICKY;
                }
                if (tuid % 100000 < 10000) {
                    publish(STATE_ERROR, "不支持系统应用，请选择普通已安装应用作为接收应用");
                    stopForegroundCompat();
                    stopSelf();
                    return START_NOT_STICKY;
                }
            } else {
                if (spkg == null || tpkg == null || suid < 0 || tuid < 0) {
                    publish(STATE_ERROR, "参数不完整，请重新选择应用");
                    stopForegroundCompat();
                    stopSelf();
                    return START_NOT_STICKY;
                }
                if (suid % 100000 < 10000 || tuid % 100000 < 10000) {
                    publish(STATE_ERROR, "不支持系统应用，请选择普通已安装应用");
                    stopForegroundCompat();
                    stopSelf();
                    return START_NOT_STICKY;
                }
            }

            final Session s = fileMode
                    ? new Session(fileUri, 0, tpkg, tuid, mode, fileUri, fileName)
                    : new Session(spkg, suid, tpkg, tuid, mode, "", "");
            try { new File(new File(getFilesDir(), "bridge"), "resume_on_record").delete(); } catch (Throwable ignored) { }
            synchronized (lock) { session = s; }
            String startingText;
            if (fileMode) startingText = "正在准备音频文件注入…";
            else startingText = MODE_SHIZUKU.equals(s.mode)
                    ? "正在通过 Shizuku(ADB) 启动音频服务…"
                    : "正在启动 Root 音频服务…";
            publish(STATE_STARTING, startingText);

            Thread starter = new Thread(new Runnable() {
                @Override
                public void run() {
                    setupSession(s);
                }
            }, "bridge-setup");
            starter.setDaemon(true);
            starter.start();
            return START_NOT_STICKY;
        }
        return START_NOT_STICKY;
    }

    private Session detachSession(boolean markStopped) {
        Session s;
        synchronized (lock) {
            s = session;
            session = null;
            if (s != null && markStopped) s.stopped = true;
        }
        return s;
    }

    private void setupSession(final Session s) {
        if (s.stdio) {
            setupShizukuSession(s);
        } else {
            setupRootSession(s);
        }
    }

    /** 启动新会话前清掉可能残留的旧助手（例如覆盖安装后上个版本遗留的 InjectMain 仍在监听录音）。 */
    private void killStaleHelpersRoot() {
        try {
            Process p = new ProcessBuilder("su", "-c",
                    "pkill -f '[c]om.doubao.audiobridge.InjectMain'; "
                            + "pkill -f '[c]om.doubao.audiobridge.CaptureMain'").start();
            try { p.waitFor(1000, TimeUnit.MILLISECONDS); } catch (Throwable ignored) { }
            SystemClock.sleep(150);
        } catch (Throwable ignored) { }
    }

    private void killStaleHelpersShizuku(IShizukuService service) {
        try {
            IRemoteProcess kp = service.newProcess(new String[]{"/system/bin/sh", "-c",
                    "pkill -f '[c]om.doubao.audiobridge.InjectMain'; "
                            + "pkill -f '[c]om.doubao.audiobridge.CaptureMain'"}, null, "/");
            if (kp != null) {
                try { kp.waitFor(); } catch (Throwable ignored) { }
                try { kp.destroy(); } catch (Throwable ignored) { }
            }
            SystemClock.sleep(150);
        } catch (Throwable ignored) { }
    }

    private void setupRootSession(final Session s) {
        try {
            killStaleHelpersRoot();
            File dir = createRunDir(getFilesDir());
            s.dir = dir;
            s.injFifo = new File(dir, "inject.fifo");
            Os.mkfifo(s.injFifo.getAbsolutePath(), 0600);
            if (!s.fileMode) {
                s.capFifo = new File(dir, "capture.fifo");
                Os.mkfifo(s.capFifo.getAbsolutePath(), 0600);
            }

            final String apk = getApplicationInfo().sourceDir;
            String pcmArgs = "";
            if (s.fileMode) {
                // 预先把文件解码成 48k/双声道 PCM16 缓存，交给 Root 助手自主按节奏播放
                File pcmFile = prepareOrReusePcmCache(s);
                if (s.stopped) return;
                s.pcmPath = pcmFile.getAbsolutePath();
                // 直接跟 .pcm 路径（避免 --pcm 参数被某些 su/shell 包装器当作自身选项吞掉）
                pcmArgs = " " + shq(s.pcmPath) + " " + shq(s.fileName);
            }
            if (s.fileMode && pcmArgs.length() > 0) pcmArgs += " " + android.os.Process.myPid();
            String injCmd = "CLASSPATH=" + shq(apk)
                    + " exec /system/bin/app_process /system/bin com.doubao.audiobridge.InjectMain "
                    + s.targetUid + " " + shq(s.injFifo.getAbsolutePath()) + pcmArgs;
            String capCmd = null;
            if (!s.fileMode) {
                capCmd = "CLASSPATH=" + shq(apk)
                        + " exec /system/bin/app_process /system/bin com.doubao.audiobridge.CaptureMain "
                        + s.sourceUid + " 1 " + shq(s.capFifo.getAbsolutePath());
            }

            if (s.stopped) return;
            s.injProc = startRootProcess(injCmd);
            if (s.stopped) { s.injProc.destroy(); return; }
            if (!s.fileMode) {
                s.capProc = startRootProcess(capCmd);
            }
            synchronized (lock) {
                if (session != s || s.stopped) {
                    sendStop(s.injProc.getOutputStream());
                    if (s.capProc != null) sendStop(s.capProc.getOutputStream());
                    s.injProc.destroy();
                    if (s.capProc != null) s.capProc.destroy();
                    return;
                }
            }
            s.injStdin = s.injProc.getOutputStream();
            if (!s.fileMode) s.capStdin = s.capProc.getOutputStream();

            monitorProcess(s, s.injProc, false);
            if (!s.fileMode) monitorProcess(s, s.capProc, true);
            heartbeat(s, s.injProc, s.injStdin);
            if (!s.fileMode) heartbeat(s, s.capProc, s.capStdin);

            if (!s.fileMode) {
                // 文件模式由 Root 助手进程自主完成检测/播放/提示，不再依赖主应用进程的写入线程
                Thread bridge = new Thread(new Runnable() {
                    @Override
                    public void run() {
                        pumpBridge(s);
                    }
                }, "bridge-pcm");
                bridge.setDaemon(true);
                bridge.start();
            }

            startWatchdog(s);
        } catch (Throwable t) {
            if (!s.stopped) {
                failSession(s, "初始化失败：" + shortMessage(t));
            }
        }
    }

    private void startWatchdog(final Session s) {
        Thread watchdog = new Thread(new Runnable() {
            @Override
            public void run() {
                long deadline = SystemClock.elapsedRealtime() + 15000;
                while (!s.stopped && !s.readyPublished && SystemClock.elapsedRealtime() < deadline) {
                    SystemClock.sleep(200);
                }
                if (!s.stopped && !s.readyPublished) {
                    String extra = "";
                    if (s.lastInjectLine.length() > 0) extra = "（" + s.lastInjectLine + "）";
                    else if (s.lastCaptureLine.length() > 0) extra = "（" + s.lastCaptureLine + "）";
                    failSession(s, (s.stdio ? "Shizuku 启动超时，请确认 Shizuku 正在运行并已授权" : "启动超时，请确认已允许本应用的 Root 权限") + extra);
                }
            }
        }, "bridge-watchdog");
        watchdog.setDaemon(true);
        watchdog.start();
    }

    private void setupShizukuSession(final Session s) {
        try {
            if (!Shizuku.pingBinder()) {
                throw new IllegalStateException("Shizuku 服务未运行，请先启动 Shizuku（无线调试或 ADB）");
            }
            int perm = Shizuku.checkSelfPermission();
            if (perm != PackageManager.PERMISSION_GRANTED) {
                throw new IllegalStateException("尚未授权本应用使用 Shizuku，请点开始后在弹窗中允许");
            }
            // 注意：Stellar 等 Shizuku 兼容层可能没有完整实现 checkRemotePermission，
            // 因此这里不预先拦截，直接尝试注册；若 Shell 缺少 MODIFY_AUDIO_ROUTING，
            // 辅助进程会返回真实的 SecurityException 错误信息。
            android.os.IBinder binder = Shizuku.getBinder();
            if (binder == null) throw new IllegalStateException("Shizuku 尚未连接");
            final IShizukuService service = IShizukuService.Stub.asInterface(binder);

            killStaleHelpersShizuku(service);

            final String apk = getApplicationInfo().sourceDir;
            if (s.fileMode) {
                // 文件模式在 Shizuku 通道下由应用进程解码，并通过 stdin 以带 epoch 的 PCM 帧喂给助手。
                // 不能把应用私有目录里的 .pcm 路径直接交给 uid 2000 的助手读取：/data/user/0/<包名>
                // 属于应用私有目录，shell uid 会被 DAC/SELinux 拒绝（EACCES），导致文件模式失败。
                File dir = createRunDir(getFilesDir());
                s.dir = dir;
            }
            String injCmd = "CLASSPATH=" + shq(apk)
                    + " exec /system/bin/app_process /system/bin com.doubao.audiobridge.InjectMain "
                    + s.targetUid + " --stdio";
            String capCmd = null;
            if (!s.fileMode) {
                capCmd = "CLASSPATH=" + shq(apk)
                        + " exec /system/bin/app_process /system/bin com.doubao.audiobridge.CaptureMain "
                        + s.sourceUid + " 1 --stdio";
            }

            if (s.stopped) return;
            IRemoteProcess injRemote = service.newProcess(
                    new String[]{"/system/bin/sh", "-c", injCmd}, null, "/");
            if (injRemote == null) throw new IllegalStateException("Shizuku 创建注入进程失败");
            s.injProc = new ShizukuProcess(injRemote);
            if (s.stopped) { s.injProc.destroy(); return; }
            if (!s.fileMode) {
                IRemoteProcess capRemote = service.newProcess(
                        new String[]{"/system/bin/sh", "-c", capCmd}, null, "/");
                if (capRemote == null) throw new IllegalStateException("Shizuku 创建采集进程失败");
                s.capProc = new ShizukuProcess(capRemote);
            }
            synchronized (lock) {
                if (session != s || s.stopped) {
                    s.injProc.destroy();
                    if (s.capProc != null) s.capProc.destroy();
                    return;
                }
            }

            monitorProcess(s, s.injProc, false);
            if (!s.fileMode) monitorProcess(s, s.capProc, true);

            if (s.fileMode) {
                // 文件模式：应用进程负责解码本地音频并监视目标录音状态，通过 stdin 把带 epoch 的 PCM 帧
                // 送给以 uid 2000 运行的 InjectMain（其 stdio pump 直接写注入轨道）。这样助手不需要
                // 访问应用私有缓存文件，纯 Shizuku/无线调试 ADB 也能正常播放音频文件。
                Thread bridge = new Thread(new Runnable() {
                    @Override
                    public void run() {
                        try {
                            if (s.stopped) return;
                            OutputStream out = s.injProc.getOutputStream();
                            s.injRawOut = out;
                            pumpFileToStream(s, out);
                        } catch (Throwable t) {
                            if (!s.stopped) failSession(s, "音频文件播放失败：" + shortMessage(t));
                        }
                    }
                }, "bridge-file-stdio");
                bridge.setDaemon(true);
                bridge.start();
            } else {
                Thread bridge = new Thread(new Runnable() {
                    @Override
                    public void run() {
                        pumpStdioBridge(s);
                    }
                }, "bridge-pcm-stdio");
                bridge.setDaemon(true);
                bridge.start();
            }

            startWatchdog(s);
        } catch (Throwable t) {
            if (!s.stopped) {
                failSession(s, "Shizuku 启动失败：" + shortMessage(t));
            }
        }
    }

    private static final class ShizukuProcess extends Process {
        private final IRemoteProcess remote;
        private InputStream in;
        private InputStream err;
        private OutputStream out;

        ShizukuProcess(IRemoteProcess remote) {
            this.remote = remote;
        }

        @Override
        public synchronized OutputStream getOutputStream() {
            if (out == null) {
                try {
                    out = new ParcelFileDescriptor.AutoCloseOutputStream(remote.getOutputStream());
                } catch (RemoteException e) {
                    throw new RuntimeException("Shizuku getOutputStream: " + e.getMessage());
                }
            }
            return out;
        }

        @Override
        public synchronized InputStream getInputStream() {
            if (in == null) {
                try {
                    in = new ParcelFileDescriptor.AutoCloseInputStream(remote.getInputStream());
                } catch (RemoteException e) {
                    throw new RuntimeException("Shizuku getInputStream: " + e.getMessage());
                }
            }
            return in;
        }

        @Override
        public synchronized InputStream getErrorStream() {
            if (err == null) {
                try {
                    err = new ParcelFileDescriptor.AutoCloseInputStream(remote.getErrorStream());
                } catch (RemoteException e) {
                    throw new RuntimeException("Shizuku getErrorStream: " + e.getMessage());
                }
            }
            return err;
        }

        @Override
        public int waitFor() throws InterruptedException {
            try {
                return remote.waitFor();
            } catch (RemoteException e) {
                return -1;
            } catch (RuntimeException e) {
                return -1;
            }
        }

        @Override
        public int exitValue() {
            try {
                return remote.exitValue();
            } catch (Throwable e) {
                throw new IllegalThreadStateException();
            }
        }

        @Override
        public void destroy() {
            try { remote.destroy(); } catch (Throwable ignored) { }
        }

        @Override
        public boolean isAlive() {
            try { return remote.alive(); } catch (Throwable e) { return false; }
        }
    }

    private Process startRootProcess(String command) throws IOException {
        try {
            return new ProcessBuilder("su", "-c", command)
                    .redirectErrorStream(true)
                    .start();
        } catch (IOException first) {
            try {
                return new ProcessBuilder("/system/bin/su", "-c", command)
                        .redirectErrorStream(true)
                        .start();
            } catch (IOException second) {
                throw first;
            }
        }
    }

    private void monitorProcess(final Session s, final Process proc, final boolean capture) {
        Thread t = new Thread(new Runnable() {
            @Override
            public void run() {
                String last = "";
                try (BufferedReader reader = new BufferedReader(new InputStreamReader(
                        s.stdio ? proc.getErrorStream() : proc.getInputStream()))) {
                    String line;
                    while ((line = reader.readLine()) != null) {
                        if (s.stopped) return;
                        line = line.trim();
                        if (line.length() == 0) continue;
                        last = line;
                        if (capture) s.lastCaptureLine = line; else s.lastInjectLine = line;
                        if ("READY".equals(line)) {
                            onReady(s, capture);
                        } else if (!capture && line.startsWith("REC ")) {
                            String[] parts = line.split(" ");
                            if (parts.length >= 3) {
                                boolean wasAny = s.helperAnyRecording;
                                s.helperAnyRecording = "1".equals(parts[1]);
                                s.helperRecordActive = "1".equals(parts[2]);
                                if (!s.helperRecordActive && !s.helperAnyRecording
                                        && s.lastFileStatus != null && s.lastFileStatus.contains("正在送入音频")) {
                                    publishFileStatus(s, "录音已结束，等待下一次录音（" + s.fileName + " → " + labelOf(s.targetPkg) + "）");
                                }
                            }
                        } else if (!capture && "PLAYING".equals(line)) {
                            publishFileStatus(s, "已检测到录音，正在送入音频（" + s.fileName + " → " + labelOf(s.targetPkg) + "）");
                        } else if (!capture && "STOPPED".equals(line)) {
                            publishFileStatus(s, "录音已结束，已停止送入音频（" + s.fileName + " → " + labelOf(s.targetPkg) + "）");
                        } else if (!capture && "DONE".equals(line)) {
                            String st = "音频文件已播放完毕，可以松开录音了（" + s.fileName + "）";
                            if (s.stallCount > 0) st += " [诊断：注入端有 " + s.stallCount + " 次未被接收]";
                            publishFileStatus(s, st);
                        } else if (!capture && "WAIT".equals(line)) {
                            publishFileStatus(s, "录音已结束，等待下一次录音（" + s.fileName + " → " + labelOf(s.targetPkg) + "）");
                        } else if (!capture && "STALL".equals(line)) {
                            s.stallCount++;
                            s.injectStalled = true;
                            publishFileStatus(s, "注入端当前无目标应用接收（可能录音通道变化），仍会继续播放完…");
                        } else if (!capture && "RESUME".equals(line)) {
                            s.injectStalled = false;
                            publishFileStatus(s, "注入已恢复，继续送入音频（" + s.fileName + "）");
                        } else if (line.startsWith("ERROR ")) {
                            failSession(s, (capture ? "采集端：" : "注入端：") + line.substring(6));
                            return;
                        }
                    }
                    if (s.stopped) return;
                    int code = -1;
                    try { code = proc.waitFor(); } catch (InterruptedException ignored) { }
                    String suffix = code >= 0 ? "（退出码 " + code + "）" : "";
                    String detail = last.length() > 0 ? "：" + last : "，请确认已授予 Root 权限";
                    failSession(s, (capture ? "采集端" : "注入端") + "已退出" + suffix + detail);
                } catch (Throwable t) {
                    if (!s.stopped) {
                        failSession(s, (capture ? "采集端" : "注入端") + "异常：" + shortMessage(t));
                    }
                }
            }
        }, capture ? "bridge-cap-monitor" : "bridge-inj-monitor");
        t.setDaemon(true);
        t.start();
    }

    private void heartbeat(final Session s, final Process proc, final OutputStream stdin) {
        Thread t = new Thread(new Runnable() {
            @Override
            public void run() {
                byte[] ping = "PING\n".getBytes(StandardCharsets.UTF_8);
                while (!s.stopped && proc.isAlive()) {
                    try {
                        stdin.write(ping);
                        stdin.flush();
                    } catch (IOException e) {
                        break;
                    }
                    try {
                        Thread.sleep(1000);
                    } catch (InterruptedException e) {
                        break;
                    }
                }
            }
        }, "bridge-heartbeat");
        t.setDaemon(true);
        t.start();
    }

    private void onReady(Session s, boolean capture) {
        synchronized (lock) {
            if (session != s || s.stopped) return;
            if (capture) s.capReady = true; else s.injReady = true;
            if (s.capReady && s.injReady && !s.readyPublished) {
                s.readyPublished = true;
            } else {
                return;
            }
        }
        String srcLabel = s.fileMode ? s.fileName : labelOf(s.sourcePkg);
        if (s.fileMode) {
            String st = "等待目标应用开始录音（" + srcLabel + " → " + labelOf(s.targetPkg) + "）";
            synchronized (lock) { s.lastFileStatus = st; }
            publish(STATE_RUNNING, "运行中：" + st);
        } else {
            publish(STATE_RUNNING, "运行中：" + srcLabel + " → " + labelOf(s.targetPkg));
        }
    }

    // ---------------------------------------------------------------------
    // Target-app recording detection (file mode): only feed frames 200 ms after
    // the target starts recording, restart the file for every new recording.
    // ---------------------------------------------------------------------

    private static final long RECORD_START_DELAY_MS = 70L;
    private static final long RECORD_POLL_MS = 20L;

    /** Returns {anyActive, anyNonSilenced}. */
    private boolean[] queryRecordingState(final Session s, AudioManager am) {
        boolean any = false, audible = false;
        if (am != null) {
            try {
                List<AudioRecordingConfiguration> list = am.getActiveRecordingConfigurations();
                if (list != null) {
                    for (int i = 0; i < list.size(); i++) {
                        AudioRecordingConfiguration c = list.get(i);
                        if (c == null) continue;
                        any = true;
                        if (!c.isClientSilenced()) { audible = true; break; }
                    }
                }
                s.detectError = null;
            } catch (Throwable t) {
                s.detectError = shortMessage(t);
            }
        } else {
            s.detectError = "AudioManager 不可用";
        }
        return new boolean[]{any, audible};
    }

    private boolean isRecordingActive(final Session s) {
        return s.recordActive || s.helperRecordActive;
    }

    private boolean isAnyRecording(final Session s) {
        return s.anyRecording || s.helperAnyRecording;
    }

    private void publishFileStatus(final Session s, final String st) {
        synchronized (lock) {
            if (session != s || s.stopped) return;
            if (st.equals(s.lastFileStatus)) return;
            s.lastFileStatus = st;
        }
        publish(STATE_RUNNING, "运行中：" + st);
    }

    private void pumpBridge(final Session s) {
        FileDescriptor capFd = null;
        FileDescriptor injFd = null;
        try {
            // Read end opens immediately even before the root writer appears.
            capFd = Os.open(s.capFifo.getAbsolutePath(),
                    OsConstants.O_RDONLY | OsConstants.O_NONBLOCK, 0);
            Os.fcntlInt(capFd, OsConstants.F_SETFL, 0); // blocking reads
            s.capData = new DataInputStream(new BufferedInputStream(new FileInputStream(capFd), 8192));
            if (s.stopped) return;

            // Wait for InjectMain to open its FIFO read end.
            long deadline = SystemClock.elapsedRealtime() + 12000;
            while (!s.stopped && SystemClock.elapsedRealtime() < deadline) {
                try {
                    injFd = Os.open(s.injFifo.getAbsolutePath(),
                            OsConstants.O_WRONLY | OsConstants.O_NONBLOCK, 0);
                    break;
                } catch (ErrnoException e) {
                    if (e.errno != OsConstants.ENXIO) throw e;
                    SystemClock.sleep(25);
                }
            }
            if (s.stopped) return;
            if (injFd == null) throw new IOException("注入端管道打开超时");
            Os.fcntlInt(injFd, OsConstants.F_SETFL, 0); // blocking writes
            s.injOut = new FileOutputStream(injFd);

            final int pcmLen = 3840; // 20 ms PCM16 stereo @ 48 kHz
            byte[] pcm = new byte[pcmLen];
            byte[] frame = new byte[12 + pcmLen];
            ByteBuffer header = ByteBuffer.wrap(frame);
            long epoch = 1L;
            long lastTime = 0;

            while (!s.stopped) {
                try {
                    s.capData.readFully(pcm);
                } catch (EOFException eof) {
                    if (!s.stopped) failSession(s, "采集端已断开，请确认来源应用仍在播放");
                    return;
                }
                long now = SystemClock.elapsedRealtime();
                if (lastTime != 0 && now - lastTime > 800) epoch++; // discontinuity: reset injector buffer
                lastTime = now;
                header.clear();
                header.putLong(epoch);
                header.putInt(pcmLen);
                header.put(pcm);
                s.injOut.write(frame, 0, frame.length);
                s.injOut.flush();
            }
        } catch (Throwable t) {
            if (!s.stopped) failSession(s, "音频桥接异常：" + shortMessage(t));
        }
    }

    private void pumpStdioBridge(final Session s) {
        try {
            InputStream rawIn = s.capProc.getInputStream();
            OutputStream rawOut = s.injProc.getOutputStream();
            s.capRawIn = rawIn;
            s.injRawOut = rawOut;
            if (s.stopped) return;
            DataInputStream input = new DataInputStream(rawIn);
            final int pcmLen = 3840; // 20 ms PCM16 stereo @ 48 kHz
            byte[] pcm = new byte[pcmLen];
            byte[] frame = new byte[12 + pcmLen];
            ByteBuffer header = ByteBuffer.wrap(frame);
            long epoch = 1L;
            long lastTime = 0;
            while (!s.stopped) {
                try {
                    input.readFully(pcm);
                } catch (EOFException eof) {
                    if (!s.stopped) failSession(s, "采集端已断开，请确认来源应用仍在播放");
                    return;
                }
                long now = SystemClock.elapsedRealtime();
                if (lastTime != 0 && now - lastTime > 800) epoch++;
                lastTime = now;
                header.clear();
                header.putLong(epoch);
                header.putInt(pcmLen);
                header.put(pcm);
                rawOut.write(frame, 0, frame.length);
                rawOut.flush();
            }
        } catch (Throwable t) {
            if (!s.stopped) failSession(s, "音频桥接异常：" + shortMessage(t));
        }
    }

    // ---------------------------------------------------------------------
    // File source mode: decode a local audio file and inject it as 48 kHz stereo PCM16
    // ---------------------------------------------------------------------

    /** 在应用私有目录下创建本次运行的临时目录；多路径/重试容错，失败时给出具体原因。 */
    private File createRunDir(File filesDir) throws IOException {
        StringBuilder detail = new StringBuilder();
        File[] parents = new File[]{filesDir, getCacheDir(), getExternalFilesDir(null)};
        for (int p = 0; p < parents.length; p++) {
            File parent = parents[p];
            if (parent == null) continue;
            File base = new File(parent, "bridge");
            try {
                if (!base.isDirectory()) base.mkdirs();
                boolean ok = base.isDirectory();
                detail.append(" [").append(base.getAbsolutePath()).append(" dir=").append(ok).append("]");
                if (!ok) continue;
                for (int i = 0; i < 5; i++) {
                    File dir = new File(base, "run-" + System.currentTimeMillis() + "-" + i);
                    boolean made = dir.mkdirs() || dir.isDirectory();
                    if (made) return dir;
                    SystemClock.sleep(15);
                }
            } catch (Throwable t) {
                detail.append(" [err:").append(shortMessage(t)).append("]");
            }
        }
        throw new IOException("无法创建运行目录" + detail);
    }

    /** 同一音频文件跨会话/切换接收应用复用已解码 PCM 缓存，避免每次点开始都重新解码。 */
    private File prepareOrReusePcmCache(final Session s) throws Exception {
        File cacheDir = new File(getCacheDir(), "audio_cache");
        if (!cacheDir.isDirectory()) cacheDir.mkdirs();
        File pcm = new File(cacheDir, "current.pcm");
        File meta = new File(cacheDir, "current.meta");
        String fp = sourceFingerprint(s);
        try {
            if (pcm.isFile() && meta.isFile()) {
                String old = readSmallFile(meta);
                long len = pcm.length();
                if (fp.equals(old) && len > 0 && len % PcmConverter.FRAME_BYTES == 0) {
                    s.pcmFrames = len / PcmConverter.FRAME_BYTES;
                    return pcm;
                }
            }
        } catch (Throwable ignored) { }
        File tmp = new File(cacheDir, "current.tmp");
        try {
            long frames = preparePcmCache(s, tmp);
            if (!tmp.renameTo(pcm)) {
                try { pcm.delete(); } catch (Throwable ignored) { }
                if (!tmp.renameTo(pcm)) throw new IOException("保存音频缓存失败");
            }
            writeSmallFile(meta, fp);
            s.pcmFrames = frames;
            return pcm;
        } catch (Throwable t) {
            try { tmp.delete(); } catch (Throwable ignored) { }
            throw t;
        }
    }

    private String sourceFingerprint(Session s) {
        StringBuilder sb = new StringBuilder();
        sb.append(s.fileUri).append('|').append(s.fileName);
        try (android.database.Cursor c = getContentResolver().query(
                Uri.parse(s.fileUri), new String[]{"_size"}, null, null, null)) {
            if (c != null && c.moveToFirst() && !c.isNull(0)) {
                sb.append('|').append(c.getLong(0));
            }
        } catch (Throwable ignored) { }
        return sb.toString();
    }

    private static String readSmallFile(File f) {
        try (FileInputStream fis = new FileInputStream(f)) {
            byte[] buf = new byte[4096];
            int n = fis.read(buf);
            if (n <= 0) return "";
            return new String(buf, 0, n, StandardCharsets.UTF_8);
        } catch (Throwable t) {
            return "";
        }
    }

    private static void writeSmallFile(File f, String text) {
        try {
            FileOutputStream fos = new FileOutputStream(f, false);
            try {
                fos.write(text.getBytes(StandardCharsets.UTF_8));
                fos.flush();
            } finally {
                try { fos.close(); } catch (Throwable ignored) { }
            }
        } catch (Throwable ignored) { }
    }

    /** 预解码整个文件为 48k 双声道 PCM16 帧缓存（无文件头，每帧 3840 字节），供助手进程直接播放。 */
    private long preparePcmCache(final Session s, final File outFile) throws Exception {
        PcmConverter converter = null;
        BufferedOutputStream bos = null;
        Throwable decErr = null;
        try {
            bos = new BufferedOutputStream(new FileOutputStream(outFile), 131072);
            converter = new PcmConverter(bos, new PcmConverter.StopCheck() {
                @Override
                public boolean isStopped() { return s.stopped; }
            });
            decodeFileOnce(s, Uri.parse(s.fileUri), converter);
        } catch (Throwable t) {
            decErr = t;
        } finally {
            if (bos != null) {
                try { bos.flush(); } catch (Throwable ignored) { }
                try { bos.close(); } catch (Throwable ignored) { }
            }
        }
        if (s.stopped) throw new IOException("已取消");
        if (decErr != null) throw new RuntimeException(shortMessage(decErr));
        if (converter != null && converter.getSinkError() != null) {
            throw new RuntimeException("写入音频缓存失败：" + shortMessage(converter.getSinkError()));
        }
        long count = converter == null ? 0 : converter.getFramesEmitted();
        if (count <= 0) throw new IllegalArgumentException("音频文件没有可播放的声音数据");
        return count;
    }

    private void pumpFileRoot(final Session s) {
        FileDescriptor injFd = null;
        try {
            long deadline = SystemClock.elapsedRealtime() + 12000;
            while (!s.stopped && SystemClock.elapsedRealtime() < deadline) {
                try {
                    injFd = Os.open(s.injFifo.getAbsolutePath(),
                            OsConstants.O_WRONLY | OsConstants.O_NONBLOCK, 0);
                    break;
                } catch (ErrnoException e) {
                    if (e.errno != OsConstants.ENXIO) throw e;
                    SystemClock.sleep(25);
                }
            }
            if (s.stopped) return;
            if (injFd == null) throw new IOException("注入端管道打开超时");
            Os.fcntlInt(injFd, OsConstants.F_SETFL, 0); // blocking writes
            s.injOut = new FileOutputStream(injFd);
            pumpFileToStream(s, s.injOut);
        } catch (Throwable t) {
            if (!s.stopped) failSession(s, "音频文件播放失败：" + shortMessage(t));
        }
    }

    private void pumpFileToStream(final Session s, final OutputStream out) {
        s.recordActive = false;
        s.anyRecording = false;
        s.helperRecordActive = false;
        s.helperAnyRecording = false;
        s.watcherStop = false;
        final AudioManager am = (AudioManager) getSystemService(Context.AUDIO_SERVICE);
        Thread watcher = new Thread(new Runnable() {
            @Override
            public void run() {
                int missAudible = 0, missAny = 0;
                while (!s.stopped && !s.watcherStop) {
                    boolean[] st = queryRecordingState(s, am);
                    if (st[0]) { missAny = 0; s.anyRecording = true; }
                    else if (++missAny >= 5) { s.anyRecording = false; } // ~100ms 防抖
                    if (st[1]) { missAudible = 0; s.recordActive = true; }
                    else if (++missAudible >= 5) { s.recordActive = false; }
                    SystemClock.sleep(RECORD_POLL_MS);
                }
                s.recordActive = false;
                s.anyRecording = false;
            }
        }, "bridge-rec-watch");
        watcher.setDaemon(true);
        watcher.start();
        try {
            // Wait until InjectMain has registered its audio policy and is ready to receive frames.
            long waitDeadline = SystemClock.elapsedRealtime() + 12000;
            while (!s.stopped && !s.injReady && SystemClock.elapsedRealtime() < waitDeadline) {
                SystemClock.sleep(20);
            }
            if (s.stopped) return;
            if (!s.injReady) throw new IOException("注入端未就绪");

            boolean prevActive = false;
            long activeSince = 0;
            long epoch = 1L;
            String srcLabel = s.fileName + " → " + labelOf(s.targetPkg);
            PreparedPlayback prepared = null;

            long lastWaitNotify = 0;
            while (!s.stopped) {
                // 空闲等待录音时就预先解码开头并填满队列，触发后可立刻写入首帧
                if (prepared == null) {
                    prepared = new PreparedPlayback(s);
                    prepared.awaitPrepared();
                    if (s.stopped) { prepared.close(); prepared = null; break; }
                    if (prepared.decodeError != null) {
                        Throwable err = prepared.decodeError;
                        prepared.close();
                        prepared = null;
                        failSession(s, "音频文件播放失败：" + shortMessage(err));
                        break;
                    }
                    if (prepared.decodeDone && prepared.queue.isEmpty()) {
                        prepared.close();
                        prepared = null;
                        failSession(s, "音频文件没有可播放的声音数据");
                        break;
                    }
                }
                if (!isRecordingActive(s)) {
                    prevActive = false;
                    long nowWait = SystemClock.elapsedRealtime();
                    if (nowWait - lastWaitNotify > 2000) {
                        lastWaitNotify = nowWait;
                        String st = "等待目标应用开始录音（" + srcLabel + "）[检测: 应用" + (s.recordActive ? 1 : 0)
                                + "/助手" + (s.helperRecordActive ? 1 : 0) + (s.detectError != null ? " 异常:" + s.detectError : "") + "]";
                        publishFileStatus(s, st);
                    }
                    SystemClock.sleep(15);
                    continue;
                }
                long now = SystemClock.elapsedRealtime();
                if (!prevActive) {
                    prevActive = true;
                    activeSince = now;
                    SystemClock.sleep(15);
                    continue;
                }
                long passed = now - activeSince;
                if (passed < RECORD_START_DELAY_MS) {
                    SystemClock.sleep(Math.min(15, RECORD_START_DELAY_MS - passed));
                    continue;
                }
                if (!isRecordingActive(s)) {
                    prevActive = false;
                    continue;
                }
                PreparedPlayback current = prepared;
                prepared = null;
                publishFileStatus(s, "已检测到录音，正在送入音频（" + srcLabel + "）");
                current.play(out, epoch++);
                current.close();
                if (s.stopped) break;
                prevActive = false;
                publishFileStatus(s, "录音已结束，等待下一次录音（" + srcLabel + "）");
                SystemClock.sleep(30);
            }
            if (prepared != null) prepared.close();
        } catch (Throwable t) {
            if (!s.stopped) failSession(s, "音频文件播放失败：" + shortMessage(t));
        } finally {
            s.watcherStop = true;
            s.recordActive = false;
            s.anyRecording = false;
        }
    }

    /**
     * 预先启动解码线程把文件开头（最多 ~160 ms）解好放进有界队列；真正开播时直接取帧，
     * 不再等待 MediaExtractor/MediaCodec 初始化和首块解码。每次录音重新创建，保证从头播放。
     */
    private final class PreparedPlayback {
        final Session s;
        final Uri uri;
        final ArrayBlockingQueue<byte[]> queue = new ArrayBlockingQueue<byte[]>(8); // ~160 ms
        final boolean[] abort = new boolean[]{false};
        final PcmConverter converter = new PcmConverter(queue, new PcmConverter.StopCheck() {
            @Override
            public boolean isStopped() { return s.stopped || abort[0]; }
        });
        volatile boolean decodeDone;
        volatile Throwable decodeError;
        final Thread decoder;

        PreparedPlayback(final Session s) {
            this.s = s;
            this.uri = Uri.parse(s.fileUri);
            decoder = new Thread(new Runnable() {
                @Override
                public void run() {
                    try {
                        decodeFileOnce(s, uri, converter);
                    } catch (Throwable t) {
                        if (!s.stopped && !abort[0] && !converter.isStopped()) decodeError = t;
                    } finally {
                        decodeDone = true;
                    }
                }
            }, "bridge-file-decoder");
            decoder.setDaemon(true);
            decoder.start();
        }

        void awaitPrepared() {
            long deadline = SystemClock.elapsedRealtime() + 4000;
            while (!s.stopped && !abort[0] && !decodeDone && queue.isEmpty()
                    && SystemClock.elapsedRealtime() < deadline) {
                SystemClock.sleep(5);
            }
        }

        void close() {
            abort[0] = true;
            try {
                decoder.join(600);
            } catch (InterruptedException ignored) { }
        }

        /** @return true if the file played to its natural end while recording continued. */
        boolean play(final OutputStream out, final long epoch) {
            if (s.stopped || abort[0]) return false;
            if (decodeError != null) {
                failSession(s, "音频文件播放失败：" + shortMessage(decodeError));
                return false;
            }
            if (decodeDone && queue.isEmpty()) {
                failSession(s, "音频文件没有可播放的声音数据");
                return false;
            }
            final byte[] frame = new byte[12 + PcmConverter.FRAME_BYTES];
            final ByteBuffer header = ByteBuffer.wrap(frame);
            final boolean[] writerDone = new boolean[]{false};
            final boolean[] writerError = new boolean[]{false};
            final AtomicInteger framesSent = new AtomicInteger(0);
            final AtomicLong lastProgressAt = new AtomicLong(SystemClock.elapsedRealtime());

            Thread writer = new Thread(new Runnable() {
                @Override
                public void run() {
                    try {
                        long nextFrameAt = 0;
                        while (!s.stopped && !abort[0]) {
                            boolean finishing = decodeDone;
                            byte[] pcm;
                            try {
                                pcm = queue.poll(finishing ? 8 : 25, TimeUnit.MILLISECONDS);
                            } catch (InterruptedException e) {
                                break;
                            }
                            if (pcm == null) {
                                if (decodeDone && queue.isEmpty()) break; // 文件播完
                                nextFrameAt = 0;
                                continue;
                            }
                            if (s.stopped || abort[0]) break;
                            long now = SystemClock.elapsedRealtime();
                            if (nextFrameAt == 0 || nextFrameAt < now - 150) nextFrameAt = now;
                            long wait = nextFrameAt - now;
                            if (wait > 0) {
                                SystemClock.sleep(wait);
                                if (s.stopped || abort[0]) break;
                            }
                            nextFrameAt += 20;
                            header.clear();
                            header.putLong(epoch); // new epoch flushes stale audio in InjectMain
                            header.putInt(PcmConverter.FRAME_BYTES);
                            header.put(pcm);
                            out.write(frame, 0, frame.length);
                            out.flush();
                            framesSent.incrementAndGet();
                            lastProgressAt.set(SystemClock.elapsedRealtime());
                        }
                    } catch (Throwable t) {
                        writerError[0] = true;
                        if (!s.stopped && !abort[0]) failSession(s, "音频文件写入失败：" + shortMessage(t));
                    } finally {
                        writerDone[0] = true;
                    }
                }
            }, "bridge-file-writer");
            writer.setDaemon(true);
            writer.start();

            boolean completed = false;
            boolean stallNotified = false;
            long stallNotifyAt = 0;
            int lastNotifiedFrames = -1;
            long recordingGoneSince = 0;
            while (!s.stopped) {
                if (decodeError != null) {
                    abort[0] = true;
                    break;
                }
                if (writerDone[0]) {
                    completed = !writerError[0] && decodeError == null && !abort[0];
                    break;
                }
                // 目标应用停止录音后及时中断本次送入，不能把整首歌继续写下去：
                // 否则用户松开后马上再次录音时，新录音会从上一首的中途接着播。
                // 约 250ms 防抖可避免录音状态列表短暂抖动导致误停。
                long tnow = SystemClock.elapsedRealtime();
                if (!isRecordingActive(s)) {
                    if (recordingGoneSince == 0) recordingGoneSince = tnow;
                    else if (tnow - recordingGoneSince >= 250) {
                        abort[0] = true;
                        break;
                    }
                } else {
                    recordingGoneSince = 0;
                }
                int sent = framesSent.get();
                long idleMs = tnow - lastProgressAt.get();
                if (idleMs > 1500 && tnow - stallNotifyAt > 1500) {
                    stallNotifyAt = tnow;
                    stallNotified = true;
                    lastNotifiedFrames = sent;
                    publishFileStatus(s, "写入停滞：已送 " + sent + " 帧（约 " + (sent * 20 / 1000) + " 秒），已阻塞 " + (idleMs / 1000) + " 秒，等待注入端读取…");
                } else if (stallNotified && sent != lastNotifiedFrames) {
                    stallNotified = false;
                    publishFileStatus(s, "写入恢复：已送 " + sent + " 帧，继续送入音频（" + s.fileName + "）");
                }
                SystemClock.sleep(15);
            }
            try {
                writer.join(500);
            } catch (InterruptedException ignored) { }

            if (decodeError != null && !s.stopped) {
                failSession(s, "音频文件播放失败：" + shortMessage(decodeError));
                return false;
            }
            if (completed && !s.stopped) {
                SystemClock.sleep(100); // 留给注入端缓冲收尾
                if (!s.stopped) {
                    notifyFileFinished(s);
                    String st = "音频文件已播放完毕，可以松开录音了（" + s.fileName + "）";
                    if (s.stallCount > 0) st += " [诊断：注入端有 " + s.stallCount + " 次未被接收，共写入 " + framesSent.get() + " 帧]";
                    publishFileStatus(s, st);
                    // 等用户松开录音后再给下一次录音做准备
                    long releaseDeadline = SystemClock.elapsedRealtime() + 15000;
                    while (!s.stopped && (isRecordingActive(s) || isAnyRecording(s))
                            && SystemClock.elapsedRealtime() < releaseDeadline) {
                        SystemClock.sleep(30);
                    }
                }
            }
            return completed;
        }
    }

    private void notifyFileFinished(final Session s) {
        final String msg = "《" + s.fileName + "》播放完毕，可以松开录音了";
        try {
            new Handler(Looper.getMainLooper()).post(new Runnable() {
                @Override
                public void run() {
                    try {
                        Toast.makeText(getApplicationContext(), msg, Toast.LENGTH_LONG).show();
                    } catch (Throwable ignored) { }
                }
            });
        } catch (Throwable ignored) { }
        try {
            Vibrator v = (Vibrator) getSystemService(Context.VIBRATOR_SERVICE);
            if (v != null && v.hasVibrator()) {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    v.vibrate(VibrationEffect.createWaveform(new long[]{0, 140, 70, 140}, -1));
                } else {
                    v.vibrate(new long[]{0, 140, 70, 140}, -1);
                }
            }
        } catch (Throwable ignored) { }
    }

    private void decodeFileOnce(final Session s, Uri uri, final PcmConverter converter) throws Exception {
        MediaExtractor extractor = new MediaExtractor();
        MediaCodec codec = null;
        try {
            String scheme = uri.getScheme();
            if ("content".equals(scheme) || "android.resource".equals(scheme)) {
                extractor.setDataSource(this, uri, null);
            } else if ("file".equals(scheme)) {
                extractor.setDataSource(uri.getPath());
            } else {
                String path = uri.getPath();
                extractor.setDataSource(path != null ? path : uri.toString());
            }

            int track = -1;
            MediaFormat trackFormat = null;
            for (int i = 0; i < extractor.getTrackCount(); i++) {
                MediaFormat f = extractor.getTrackFormat(i);
                String m = f.getString(MediaFormat.KEY_MIME);
                if (m != null && m.startsWith("audio/")) {
                    track = i;
                    trackFormat = f;
                    break;
                }
            }
            if (track < 0 || trackFormat == null) {
                throw new IllegalArgumentException("所选文件中没有音频轨道");
            }
            extractor.selectTrack(track);
            String mime = trackFormat.getString(MediaFormat.KEY_MIME);

            int sampleRate = trackFormat.containsKey(MediaFormat.KEY_SAMPLE_RATE)
                    ? trackFormat.getInteger(MediaFormat.KEY_SAMPLE_RATE) : 44100;
            int channels = trackFormat.containsKey(MediaFormat.KEY_CHANNEL_COUNT)
                    ? trackFormat.getInteger(MediaFormat.KEY_CHANNEL_COUNT) : 2;
            int pcmEncoding = trackFormat.containsKey(MediaFormat.KEY_PCM_ENCODING)
                    ? trackFormat.getInteger(MediaFormat.KEY_PCM_ENCODING)
                    : AudioFormat.ENCODING_PCM_16BIT;

            // 未压缩 PCM WAV 等轨道直接读取原始采样
            if ("audio/raw".equals(mime)) {
                converter.configure(sampleRate, channels, pcmEncoding);
                byte[] tmp = new byte[32768];
                while (!converter.isStopped()) {
                    int size = extractor.readSampleData(ByteBuffer.wrap(tmp), 0);
                    if (size < 0) break;
                    if (size > 0) {
                        ByteBuffer b = ByteBuffer.wrap(tmp, 0, size);
                        converter.feed(b, size);
                    }
                    extractor.advance();
                }
                return;
            }

            codec = MediaCodec.createDecoderByType(mime);
            MediaFormat cfg = new MediaFormat(trackFormat);
            try {
                cfg.setInteger(MediaFormat.KEY_PCM_ENCODING, AudioFormat.ENCODING_PCM_16BIT);
            } catch (Throwable ignored) { }
            codec.configure(cfg, null, null, 0);
            codec.start();
            converter.configure(sampleRate, channels, AudioFormat.ENCODING_PCM_16BIT);

            boolean inputDone = false;
            boolean outputDone = false;
            MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
            while (!converter.isStopped() && !outputDone) {
                if (!inputDone) {
                    int inIdx = codec.dequeueInputBuffer(10000);
                    if (inIdx >= 0) {
                        ByteBuffer ib = codec.getInputBuffer(inIdx);
                        if (ib == null) {
                            codec.queueInputBuffer(inIdx, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM);
                            inputDone = true;
                        } else {
                            ib.clear();
                            int size = extractor.readSampleData(ib, 0);
                            if (size < 0) {
                                codec.queueInputBuffer(inIdx, 0, 0, 0,
                                        MediaCodec.BUFFER_FLAG_END_OF_STREAM);
                                inputDone = true;
                            } else {
                                codec.queueInputBuffer(inIdx, 0, size, extractor.getSampleTime(), 0);
                                extractor.advance();
                            }
                        }
                    }
                }

                int outIdx = codec.dequeueOutputBuffer(info, 10000);
                if (outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    MediaFormat outFormat = codec.getOutputFormat();
                    int sr = outFormat.containsKey(MediaFormat.KEY_SAMPLE_RATE)
                            ? outFormat.getInteger(MediaFormat.KEY_SAMPLE_RATE) : sampleRate;
                    int ch = outFormat.containsKey(MediaFormat.KEY_CHANNEL_COUNT)
                            ? outFormat.getInteger(MediaFormat.KEY_CHANNEL_COUNT) : channels;
                    int enc = outFormat.containsKey(MediaFormat.KEY_PCM_ENCODING)
                            ? outFormat.getInteger(MediaFormat.KEY_PCM_ENCODING)
                            : AudioFormat.ENCODING_PCM_16BIT;
                    converter.configure(sr, ch, enc);
                } else if (outIdx >= 0) {
                    if ((info.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                        outputDone = true;
                        codec.releaseOutputBuffer(outIdx, false);
                        break;
                    }
                    if (info.size > 0) {
                        ByteBuffer ob = codec.getOutputBuffer(outIdx);
                        if (ob != null) {
                            ByteBuffer data = ob.duplicate();
                            data.position(info.offset);
                            data.limit(info.offset + info.size);
                            data.order(ByteOrder.LITTLE_ENDIAN);
                            converter.feed(data, info.size);
                        }
                    }
                    codec.releaseOutputBuffer(outIdx, false);
                }
            }
        } finally {
            if (codec != null) {
                try { codec.stop(); } catch (Throwable ignored) { }
                try { codec.release(); } catch (Throwable ignored) { }
            }
            try { extractor.release(); } catch (Throwable ignored) { }
        }
    }

    private void failSession(Session s, String message) {
        synchronized (lock) {
            if (session != s || s.stopped) return;
            s.stopped = true;
            session = null;
        }
        publish(STATE_ERROR, message);
        cleanupSession(s);
        releaseWakeLock();
        stopForegroundCompat();
        stopSelf();
    }

    private void publish(String state, String text) {
        lastState = state;
        lastText = text;
        Intent i = new Intent(ACTION_STATE);
        i.setPackage(getPackageName());
        i.putExtra(EXTRA_STATE, state);
        i.putExtra(EXTRA_TEXT, text);
        sendBroadcast(i);
        if (STATE_STARTING.equals(state) || STATE_RUNNING.equals(state)) {
            try {
                NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
                if (nm != null) {
                    String title = STATE_RUNNING.equals(state) ? "应用声转麦克风运行中" : "应用声转麦克风启动中…";
                    nm.notify(NOTIF_ID, buildNotification(title, text));
                }
            } catch (Throwable ignored) { }
        }
    }

    /** 读取 Root 注入助手最近一次运行的诊断日志（排错用）。 */
    public static String readLastInjectLog() {
        File f = new File("/data/data/com.doubao.audiobridge/files/bridge/inject_last.log");
        if (!f.exists()) {
            // 某些机型数据目录路径不同，退回 Context 同路径
            try {
                File base = new File("/data/user/0/com.doubao.audiobridge/files/bridge/inject_last.log");
                if (base.exists()) f = base; else return "";
            } catch (Throwable ignored) { return ""; }
        }
        StringBuilder sb = new StringBuilder();
        try (BufferedReader r = new BufferedReader(new InputStreamReader(new FileInputStream(f), StandardCharsets.UTF_8))) {
            java.util.ArrayList<String> lines = new java.util.ArrayList<String>();
            String line;
            while ((line = r.readLine()) != null) lines.add(line);
            int start = Math.max(0, lines.size() - 80);
            for (int i = start; i < lines.size(); i++) {
                sb.append(lines.get(i)).append('\n');
            }
        } catch (Throwable t) {
            return "读取日志失败：" + shortMessage(t);
        }
        return sb.toString().trim();
    }

    private void cleanupSession(final Session s) {
        synchronized (s) {
            if (s.cleaned) return;
            s.cleaned = true;
        }
        s.stopped = true;
        sendStop(s.injStdin);
        sendStop(s.capStdin);
        closeQuietly(s.capData);
        closeQuietly(s.injOut);
        closeQuietly(s.capRawIn);
        closeQuietly(s.injRawOut);
        closeQuietly(s.injStdin);
        closeQuietly(s.capStdin);
        if (s.injProc != null) s.injProc.destroy();
        if (s.capProc != null) s.capProc.destroy();

        if (s.stdio) {
            // Shizuku mode: destroy() already kills the remote helper processes; no su/pkill involved.
            if (s.dir != null) {
                final File d = s.dir;
                Thread cleaner = new Thread(new Runnable() {
                    @Override
                    public void run() {
                        SystemClock.sleep(300);
                        deleteRecursively(d);
                    }
                }, "bridge-cleaner-stdio");
                cleaner.setDaemon(true);
                cleaner.start();
            }
            return;
        }
        final File dir = s.dir;
        final Process inj = s.injProc;
        final Process cap = s.capProc;
        Thread cleaner = new Thread(new Runnable() {
            @Override
            public void run() {
                try { if (inj != null) inj.waitFor(700, TimeUnit.MILLISECONDS); } catch (InterruptedException ignored) { }
                if (inj != null && inj.isAlive()) inj.destroyForcibly();
                try { if (cap != null) cap.waitFor(700, TimeUnit.MILLISECONDS); } catch (InterruptedException ignored) { }
                if (cap != null && cap.isAlive()) cap.destroyForcibly();
                // Bracket trick avoids pkill matching this shell's own command line.
                try {
                    Process p = new ProcessBuilder("su", "-c",
                            "pkill -f '[c]om.doubao.audiobridge.CaptureMain'; "
                                    + "pkill -f '[c]om.doubao.audiobridge.InjectMain'").start();
                    p.waitFor(1200, TimeUnit.MILLISECONDS);
                } catch (Throwable ignored) { }
                deleteRecursively(dir);
            }
        }, "bridge-cleaner");
        cleaner.setDaemon(true);
        cleaner.start();
    }

    private static void sendStop(OutputStream os) {
        if (os == null) return;
        try {
            os.write("STOP\n".getBytes(StandardCharsets.UTF_8));
            os.flush();
        } catch (Throwable ignored) { }
        try { os.close(); } catch (Throwable ignored) { }
    }

    private static void closeQuietly(Closeable c) {
        if (c == null) return;
        try { c.close(); } catch (Throwable ignored) { }
    }

    private static void deleteRecursively(File f) {
        if (f == null || !f.exists()) return;
        if (f.isDirectory()) {
            File[] children = f.listFiles();
            if (children != null) for (File c : children) deleteRecursively(c);
        }
        try { f.delete(); } catch (Throwable ignored) { }
    }

    private String labelOf(String pkg) {
        String cached = pkg.equals(lastSourcePkg) ? lastSourceLabel
                : (pkg.equals(lastTargetPkg) ? lastTargetLabel : "");
        if (cached != null && cached.length() > 0) return cached;
        try {
            return getPackageManager().getApplicationLabel(
                    getPackageManager().getApplicationInfo(pkg, 0)).toString();
        } catch (Throwable t) {
            return pkg;
        }
    }

    private static String lastSourcePkg = "";
    private static String lastTargetPkg = "";

    public static void setDisplayLabels(String sourcePkg, String sourceLabel, String targetPkg, String targetLabel) {
        lastSourcePkg = sourcePkg == null ? "" : sourcePkg;
        lastSourceLabel = sourceLabel == null ? "" : sourceLabel;
        lastTargetPkg = targetPkg == null ? "" : targetPkg;
        lastTargetLabel = targetLabel == null ? "" : targetLabel;
    }

    private static String shq(String s) {
        return "'" + s.replace("'", "'\\''") + "'";
    }

    private static String shortMessage(Throwable t) {
        String m = t.getMessage();
        if (m == null || m.trim().length() == 0) m = t.getClass().getSimpleName();
        return m.length() > 240 ? m.substring(0, 240) : m;
    }

    private void acquireWakeLock() {
        try {
            if (wakeLock == null) {
                PowerManager pm = (PowerManager) getSystemService(Context.POWER_SERVICE);
                if (pm != null) {
                    wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "audiobridge:run");
                    wakeLock.setReferenceCounted(false);
                }
            }
            if (wakeLock != null && !wakeLock.isHeld()) wakeLock.acquire(30 * 60 * 1000L);
        } catch (Throwable ignored) { }
    }

    private void releaseWakeLock() {
        try {
            if (wakeLock != null && wakeLock.isHeld()) wakeLock.release();
        } catch (Throwable ignored) { }
    }

    private void ensureChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm == null) return;
            NotificationChannel ch = new NotificationChannel(CHANNEL_ID, "音频替换通道", NotificationManager.IMPORTANCE_LOW);
            ch.setDescription("应用声转麦克风运行状态");
            ch.setShowBadge(false);
            nm.createNotificationChannel(ch);
        }
    }

    private Notification buildNotification(String title, String text) {
        Intent stopIntent = new Intent(this, AudioBridgeService.class).setAction(ACTION_STOP);
        PendingIntent stopPi = PendingIntent.getService(this, 2, stopIntent,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        Intent openIntent = new Intent(this, MainActivity.class)
                .setFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        PendingIntent openPi = PendingIntent.getActivity(this, 1, openIntent,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        Notification.Builder b = new Notification.Builder(this, CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_stat_mic)
                .setContentTitle(title)
                .setContentText(text)
                .setStyle(new Notification.BigTextStyle().bigText(text))
                .setContentIntent(openPi)
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .addAction(android.R.drawable.ic_menu_close_clear_cancel, "停止", stopPi);
        return b.build();
    }

    private void stopForegroundCompat() {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                stopForeground(STOP_FOREGROUND_REMOVE);
            } else {
                stopForeground(true);
            }
        } catch (Throwable ignored) { }
    }

    @Override
    public void onDestroy() {
        final Session s = detachSession(true);
        if (s != null) cleanupSession(s);
        if (!STATE_ERROR.equals(lastState)) {
            lastState = STATE_IDLE;
            lastText = "已停止";
        }
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }
}