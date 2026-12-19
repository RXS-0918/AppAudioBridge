/*
 * Adapted from GlassMic (https://github.com/lm060719/io.mo.glassmic)
 * Original: app/src/main/java/io/mo/glassmic/root/AudioPolicyMain.java
 * Copyright (C) GlassMic contributors
 * License: GNU General Public License v3.0 (see LICENSE).
 *
 * Shell(uid 2000) compatibility (com.android.shell Context + AudioTrack.Builder fallback)
 * adapted from MicMask (https://github.com/Taocrypt/MicMask), GPL-3.0.
 *
 * Root/Shell app_process entry point that injects PCM into every recorder of the target UID
 * through an AudioPolicy injector mix. PCM FIFO protocol: big-endian int64 discontinuity
 * epoch, int32 length, PCM16 LE stereo 48 kHz.
 *
 * Arguments: target app UID, FIFO path.
 */
package com.doubao.audiobridge;

import android.content.AttributionSource;
import android.content.Context;
import android.content.ContextWrapper;
import android.media.AudioAttributes;
import android.media.AudioFormat;
import android.media.AudioManager;
import android.media.AudioRecordingConfiguration;
import android.media.AudioTrack;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.Process;
import android.os.VibrationEffect;
import android.os.Vibrator;
import android.os.SystemClock;

import java.io.BufferedReader;
import java.io.DataInputStream;
import java.io.File;
import java.io.FileDescriptor;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import android.widget.Toast;

public final class InjectMain {
    private static volatile long lastHeartbeat = SystemClock.elapsedRealtime();
    private static volatile Context context;
    private static volatile Context policyContext;
    private static volatile String lastTrackError = "";
    private static volatile Class<?> policyClass;
    private static volatile Object policy;
    private static volatile AudioTrack track;
    private static final AtomicBoolean exiting = new AtomicBoolean();
    private static volatile boolean stdioMode = false;
    private static volatile int watchedUid = -1;
    private static volatile boolean helperAnyActive = false;
    private static volatile boolean helperAudible = false;
    private static volatile int appPid = -1;
    static final String DIAG_PATH = "/data/data/com.doubao.audiobridge/files/bridge/inject_last.log";
    private static final Object DIAG_LOCK = new Object();
    private static volatile boolean diagInited = false;
    private static long diagStartAt = 0;

    public static void main(String[] args) {
        // PCM 自主播放参数兼容两种写法：
        //   <uid> <fifo> --pcm <pcmPath> [displayName]
        //   <uid> <fifo> <pcmPath(.pcm)> [displayName]   （不依赖 -- 前缀，避免被 su/shell 包装器吞掉）
        int pcmIdx = -1;
        if (args.length >= 4 && "--pcm".equals(args[2])) {
            pcmIdx = 3;
        } else if (args.length >= 3 && args[2].startsWith("/") && args[2].endsWith(".pcm")) {
            pcmIdx = 2;
        }
        final boolean pcmMode = pcmIdx >= 0;
        if (pcmMode && args.length > pcmIdx + 2) {
            try { appPid = Integer.parseInt(args[pcmIdx + 2].trim()); } catch (Throwable ignored) { appPid = -1; }
        }
        boolean stdioFlag = args.length >= 2 && "--stdio".equals(args[1]);
        boolean stdio = stdioFlag; // 包括经典 --stdio 以及 Shizuku 通道的 --stdio + 自主 PCM 播放
        stdioMode = stdio;
        initDiag();
        StringBuilder argDump = new StringBuilder();
        for (int i = 0; i < args.length; i++) argDump.append(" [").append(i).append("]=").append(args[i]);
        diag("ARGS pcmMode=" + pcmMode + " pcmIdx=" + pcmIdx + " stdio=" + stdio + " appPid=" + appPid
                + " argc=" + args.length + argDump);
        if ((!pcmMode && args.length != 2) || (pcmMode && pcmIdx + 1 >= args.length)
                || (!stdio && !pcmMode && Process.myUid() != 0)
                || (pcmMode && Process.myUid() != 0 && Process.myUid() != 2000)) {
            diag("ARG_CHECK_FAILED uid=" + Process.myUid());
            System.err.println("ERROR Root/Shell access and target UID are required");
            System.err.flush();
            System.exit(1);
        }
        moveOutOfAppCgroup();
        if (pcmMode && appPid > 0 && appPid != Process.myPid()) {
            // 把主应用进程也移出后台冻结 cgroup，避免切到目标应用后主应用被冻结导致通知栏状态不更新
            movePidOutOfAppCgroup(appPid, "APP_CGROUP");
        }
        if (stdio) {
            if (!pcmMode && Process.myUid() != 0 && Process.myUid() != 2000) {
                System.err.println("ERROR Unsupported uid for stdio mode: " + Process.myUid());
                System.err.flush();
                System.exit(1);
            }
            Runtime.getRuntime().addShutdownHook(new Thread(new Runnable() {
                @Override
                public void run() { cleanup(); }
            }));
        } else {
            // Start BEFORE registration: a parent disappearing during startup must also be handled.
            new Thread(new Runnable() {
                @Override
                public void run() {
                    try (BufferedReader input = new BufferedReader(new InputStreamReader(System.in))) {
                        String line;
                        while ((line = input.readLine()) != null) {
                            if ("STOP".equals(line)) break;
                            if ("PING".equals(line)) lastHeartbeat = SystemClock.elapsedRealtime();
                        }
                    } catch (Exception ignored) { }
                    exit(0);
                }
            }, "bridge-inject-owner").start();
            new Thread(new Runnable() {
                @Override
                public void run() {
                    while (true) {
                        SystemClock.sleep(1000);
                        // pcm 自主播放模式不因主应用被后台冻结而退出，仅靠 stdin EOF/STOP 结束
                        if (!pcmMode && SystemClock.elapsedRealtime() - lastHeartbeat > 6000) exit(2);
                    }
                }
            }, "bridge-inject-lease").start();
            Runtime.getRuntime().addShutdownHook(new Thread(new Runnable() {
                @Override
                public void run() { cleanup(); }
            }));
        }
        try {
            final int uid = parseUid(args[0]);
            watchedUid = uid;
            Looper.prepareMainLooper();
            // Hidden framework APIs are used only in this explicitly launched helper process.
            Class<?> vm = Class.forName("dalvik.system.VMRuntime");
            Object runtime = vm.getDeclaredMethod("getRuntime").invoke(null);
            vm.getDeclaredMethod("setHiddenApiExemptions", String[].class)
                    .invoke(runtime, (Object) new String[]{"L"});
            Class<?> activityThread = Class.forName("android.app.ActivityThread");
            Object thread = activityThread.getMethod("systemMain").invoke(null);
            context = (Context) activityThread.getMethod("getSystemContext").invoke(thread);
            initPolicyContext();
            register(uid);
            if (stdio) {
                System.err.println("READY");
                System.err.flush();
            } else {
                System.out.println("READY");
                System.out.flush();
            }
            diag("READY uid=" + uid + " track=" + (track != null));
            startRecordingWatcher();
            if (pcmMode) {
                final String pcmPath = args[pcmIdx];
                final String displayName = args.length > pcmIdx + 1 ? args[pcmIdx + 1] : "音频文件";
                diag("FILE_THREAD_START pcm=" + pcmPath + " exists=" + new File(pcmPath).exists()
                        + " len=" + new File(pcmPath).length() + " name=" + displayName);
                Thread ft = new Thread(new Runnable() {
                    @Override
                    public void run() {
                        try {
                            diag("FILE_THREAD_ENTER");
                            filePumpLoop(pcmPath, displayName);
                            diag("FILE_THREAD_EXIT");
                        } catch (Throwable error) {
                            diag("FILE_THREAD_ERR " + error);
                            if (!exiting.get()) fail(error);
                        }
                    }
                }, "bridge-inject-file");
                ft.setDaemon(true);
                ft.start();
            } else {
                new Thread(new Runnable() {
                    @Override
                    public void run() {
                        try {
                            if ("--stdio".equals(args[1])) {
                                pump(new FileInputStream(FileDescriptor.in));
                            } else {
                                pump(new FileInputStream(args[1]));
                            }
                            exit(0);
                        } catch (Throwable error) {
                            // STOP may release the audio endpoint during a pending read/write.
                            if (!exiting.get()) fail(error);
                        }
                    }
                }, "bridge-inject-pcm").start();
            }
            Looper.loop();
        } catch (Throwable error) {
            fail(error);
        }
    }

    private static int parseUid(String arg) {
        int uid = Integer.parseInt(arg.trim());
        if (uid % 100000 < 10000) throw new IllegalArgumentException("System UIDs are not supported");
        return uid;
    }

    /**
     * Shell(uid 2000) 运行时，系统音频服务会按 Context 的包名/attribution 校验调用身份。
     * 直接使用 getSystemContext() 得到的是 "android" 包上下文，在 vivo/OriginOS 等 ROM 上
     * 会导致 AudioPolicy / AudioTrack 创建失败。这里和 MicMask 一样，把包名伪装成
     * com.android.shell，让 uid 2000 与 com.android.shell 的归属一致；Root 通道保持原样。
     */
    private static void initPolicyContext() {
        Context base = context;
        if (Process.myUid() == 2000) {
            try {
                Context pkg = base.createPackageContext("com.doubao.audiobridge", Context.CONTEXT_IGNORE_SECURITY);
                if (pkg != null) {
                    base = pkg;
                    context = pkg;
                }
            } catch (Throwable ignored) { }
            policyContext = new ShellContext(base);
            diag("SHELL_CONTEXT pkg=" + policyContext.getPackageName() + " opPkg=" + policyContext.getOpPackageName());
        } else {
            policyContext = base;
        }
    }

    private static final class ShellContext extends ContextWrapper {
        ShellContext(Context base) { super(base); }
        @Override public String getPackageName() { return "com.android.shell"; }
        @Override public String getOpPackageName() { return "com.android.shell"; }
        @Override public Context getApplicationContext() { return this; }
        @Override public AttributionSource getAttributionSource() {
            if (Build.VERSION.SDK_INT >= 31) {
                try {
                    return new AttributionSource.Builder(Process.myUid())
                            .setPackageName("com.android.shell").build();
                } catch (Throwable ignored) { }
            }
            return super.getAttributionSource();
        }
    }

    private static AudioManager getAudioManager() {
        if (Process.myUid() == 2000) {
            // 用伪装成 com.android.shell 的 Context 直接构造 AudioManager，
            // 避免 getSystemService 返回的 AudioManager 仍带着 App 包名去和 uid 2000 对不上。
            try {
                java.lang.reflect.Constructor<AudioManager> ctor =
                        AudioManager.class.getDeclaredConstructor(Context.class);
                ctor.setAccessible(true);
                return ctor.newInstance(policyContext);
            } catch (Throwable ignored) { }
        }
        return (AudioManager) policyContext.getSystemService(Context.AUDIO_SERVICE);
    }

    private static int registerPolicy(AudioManager am, Object candidate) throws Exception {
        if (Process.myUid() == 2000) {
            // shell 身份用实例方法注册，和 MicMask 的做法一致
            try {
                return (Integer) AudioManager.class.getMethod("registerAudioPolicy", policyClass)
                        .invoke(am, candidate);
            } catch (NoSuchMethodException olderAndroid) {
                // fall through to static method
            }
        }
        try {
            Method method = AudioManager.class.getDeclaredMethod("registerAudioPolicyStatic", policyClass);
            method.setAccessible(true);
            return (Integer) method.invoke(null, candidate);
        } catch (NoSuchMethodException olderAndroid) {
            return (Integer) AudioManager.class.getMethod("registerAudioPolicy", policyClass)
                    .invoke(am, candidate);
        }
    }

    private static void unregisterPolicy(AudioManager am, Object candidate) {
        if (candidate == null) return;
        try {
            AudioManager.class.getMethod("unregisterAudioPolicy", policyClass).invoke(am, candidate);
            return;
        } catch (Throwable ignored) { }
        try {
            Method method = AudioManager.class.getDeclaredMethod("unregisterAudioPolicyStatic", policyClass);
            method.setAccessible(true);
            method.invoke(null, candidate);
            return;
        } catch (Throwable ignored) { }
        try {
            Method method = AudioManager.class.getDeclaredMethod("unregisterAudioPolicyAsyncStatic", policyClass);
            method.setAccessible(true);
            method.invoke(null, candidate);
        } catch (Throwable ignored) { }
    }

    private static String routingPermissionText() {
        try {
            boolean granted = context.checkPermission(
                    "android.permission.MODIFY_AUDIO_ROUTING",
                    android.os.Process.myPid(), android.os.Process.myUid())
                    == android.content.pm.PackageManager.PERMISSION_GRANTED;
            return granted ? "已授予" : "未授予";
        } catch (Throwable ignored) {
            return "未知";
        }
    }

    private static void register(int uid) throws Exception {
        Class<?> ruleClass = Class.forName("android.media.audiopolicy.AudioMixingRule");
        Class<?> ruleBuilderClass = Class.forName("android.media.audiopolicy.AudioMixingRule$Builder");
        Class<?> mixClass = Class.forName("android.media.audiopolicy.AudioMix");
        Class<?> mixBuilderClass = Class.forName("android.media.audiopolicy.AudioMix$Builder");
        policyClass = Class.forName("android.media.audiopolicy.AudioPolicy");
        Class<?> builderClass = Class.forName("android.media.audiopolicy.AudioPolicy$Builder");
        Object ruleBuilder = ruleBuilderClass.getConstructor().newInstance();
        try {
            ruleBuilderClass.getMethod("setTargetMixRole", int.class).invoke(ruleBuilder,
                    constant(ruleClass, "MIX_ROLE_INJECTOR"));
        } catch (NoSuchMethodException | NoSuchFieldException olderAndroid) {
            ruleBuilderClass.getMethod("setTargetMixType", int.class).invoke(ruleBuilder,
                    constant(mixClass, "MIX_TYPE_RECORDERS"));
        }
        ruleBuilderClass.getMethod("addMixRule", int.class, Object.class).invoke(ruleBuilder,
                constant(ruleClass, "RULE_MATCH_UID"), uid);
        Object rule = ruleBuilderClass.getMethod("build").invoke(ruleBuilder);
        Object mixBuilder = mixBuilderClass.getConstructor(ruleClass).newInstance(rule);
        AudioFormat format = new AudioFormat.Builder().setSampleRate(48000)
                .setChannelMask(AudioFormat.CHANNEL_OUT_STEREO)
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT).build();
        mixBuilderClass.getMethod("setFormat", AudioFormat.class).invoke(mixBuilder, format);
        mixBuilderClass.getMethod("setRouteFlags", int.class).invoke(mixBuilder,
                constant(mixClass, "ROUTE_FLAG_LOOP_BACK"));
        Object mix = mixBuilderClass.getMethod("build").invoke(mixBuilder);
        Object builder = builderClass.getConstructor(Context.class).newInstance(policyContext);
        builderClass.getMethod("addMix", mixClass).invoke(builder, mix);
        Object candidate = builderClass.getMethod("build").invoke(builder);
        AudioManager am = getAudioManager();
        int result = registerPolicy(am, candidate);
        if (result != 0) throw new IllegalStateException("AudioPolicy registration failed: " + result);
        policy = candidate;
        try {
            track = createInjectTrack(candidate, mix);
            if (track.getChannelCount() != 2 || track.getSampleRate() != 48000) {
                throw new IllegalStateException("Unexpected injection format " + track.getSampleRate()
                        + "Hz x" + track.getChannelCount());
            }
            try {
                int cap = track.getBufferCapacityInFrames();
                int want = 9600; // ~200 ms：短暂卡顿后仍有余量继续发声
                if (cap > 0 && cap < want) want = cap;
                int got = track.setBufferSizeInFrames(want);
                diag("TRACK bufFrames=" + got + " cap=" + cap);
            } catch (Throwable ignored) { }
            diag("TRACK_READY rate=" + track.getSampleRate() + " ch=" + track.getChannelCount());
            track.play();
        } catch (Throwable error) {
            AudioTrack badTrack = track;
            track = null;
            if (badTrack != null) {
                try { badTrack.release(); } catch (Throwable ignored) { }
            }
            policy = null;
            unregisterPolicy(am, candidate);
            Throwable cause = error;
            while (cause instanceof InvocationTargetException && cause.getCause() != null) cause = cause.getCause();
            String detail = lastTrackError.length() > 0 ? lastTrackError : String.valueOf(cause);
            throw new IllegalStateException("注入失败：当前身份(uid=" + Process.myUid()
                    + ") 无法创建注入 AudioTrack（" + detail + "；MODIFY_AUDIO_ROUTING "
                    + routingPermissionText() + "）", cause);
        }
    }

    private static AudioTrack createInjectTrack(Object candidate, Object mix) throws Exception {
        lastTrackError = "";
        ArrayList<String> ways = new ArrayList<String>();
        boolean manualOk = Build.VERSION.SDK_INT >= 34;
        if (Build.VERSION.SDK_INT >= 37) {
            if (manualOk) { ways.add("manual-LL"); ways.add("manual-NO"); }
            ways.add("src");
        } else {
            ways.add("src");
            if (manualOk) { ways.add("manual-LL"); ways.add("manual-NO"); }
        }
        StringBuilder errors = new StringBuilder();
        for (int i = 0; i < ways.size(); i++) {
            String way = ways.get(i);
            AudioTrack t = null;
            try {
                if ("src".equals(way)) {
                    Class<?> mixClass = Class.forName("android.media.audiopolicy.AudioMix");
                    t = (AudioTrack) policyClass.getMethod("createAudioTrackSource", mixClass)
                            .invoke(candidate, mix);
                } else {
                    t = manualTrack(mix, "manual-LL".equals(way));
                }
                if (t != null && t.getState() == AudioTrack.STATE_INITIALIZED) {
                    diag("TRACK_WAY " + way);
                    lastTrackError = "";
                    return t;
                }
                if (errors.length() > 0) errors.append("；");
                errors.append(way).append(": ").append(t == null ? "null" : ("state=" + t.getState()));
                if (t != null) {
                    try { t.release(); } catch (Throwable ignored) { }
                }
            } catch (Throwable e) {
                Throwable cause = e;
                while (cause instanceof InvocationTargetException && cause.getCause() != null) cause = cause.getCause();
                if (errors.length() > 0) errors.append("；");
                errors.append(way).append(": ").append(cause);
                if (t != null) {
                    try { t.release(); } catch (Throwable ignored) { }
                }
            }
        }
        lastTrackError = errors.toString();
        throw new IllegalStateException("注入轨道均不可用：" + lastTrackError);
    }

    /**
     * 手动创建注入 AudioTrack（思路来自 MicMask Android 14+ 兜底路径）：
     * 系统 createAudioTrackSource() 内部 new AudioTrack(...) 不带 Context，部分 ROM（如 vivo/OriginOS）
     * 在 app_process(shell) 里会失败；这里改为 AudioAttributes.USAGE_VIRTUAL_SOURCE + addr=<registration>
     * 并通过 AudioTrack.Builder.setContext(ShellContext) 创建。
     */
    private static AudioTrack manualTrack(Object mix, boolean lowLatency) throws Exception {
        Context pc = policyContext;
        Class<?> mixClass = Class.forName("android.media.audiopolicy.AudioMix");
        String reg = (String) mixClass.getMethod("getRegistration").invoke(mix);
        if (reg == null || reg.isEmpty()) throw new IllegalStateException("拿不到 mix registration");
        AudioFormat mf = (AudioFormat) mixClass.getMethod("getFormat").invoke(mix);
        int ch = mf.getChannelCount() == 1 ? AudioFormat.CHANNEL_OUT_MONO : AudioFormat.CHANNEL_OUT_STEREO;
        AudioFormat tf = new AudioFormat.Builder()
                .setSampleRate(mf.getSampleRate())
                .setChannelMask(ch)
                .setEncoding(mf.getEncoding())
                .build();
        int usage;
        try {
            usage = constant(AudioAttributes.class, "USAGE_VIRTUAL_SOURCE");
        } catch (Throwable ignored) {
            usage = 15;
        }
        AudioAttributes.Builder ab = new AudioAttributes.Builder().setUsage(usage);
        Method addTag = AudioAttributes.Builder.class.getDeclaredMethod("addTag", String.class);
        addTag.setAccessible(true);
        addTag.invoke(ab, reg.startsWith("addr=") ? reg : "addr=" + reg);
        int minBuf = AudioTrack.getMinBufferSize(tf.getSampleRate(), ch, tf.getEncoding());
        int bps = tf.getEncoding() == AudioFormat.ENCODING_PCM_FLOAT ? 4 : 2;
        int buf = Math.max(minBuf, tf.getSampleRate() / 100
                * (ch == AudioFormat.CHANNEL_OUT_MONO ? 1 : 2) * bps * 2);
        AudioTrack.Builder b = new AudioTrack.Builder()
                .setAudioAttributes(ab.build())
                .setAudioFormat(tf)
                .setBufferSizeInBytes(buf)
                .setTransferMode(AudioTrack.MODE_STREAM)
                .setPerformanceMode(lowLatency
                        ? AudioTrack.PERFORMANCE_MODE_LOW_LATENCY
                        : AudioTrack.PERFORMANCE_MODE_NONE);
        try {
            Method setCtx = AudioTrack.Builder.class.getMethod("setContext", Context.class);
            setCtx.invoke(b, pc);
        } catch (NoSuchMethodException ignored) { }
        AudioTrack t = b.build();
        if (t == null || t.getState() != AudioTrack.STATE_INITIALIZED) {
            if (t != null) {
                try { t.release(); } catch (Throwable ignored) { }
            }
            throw new IllegalStateException("AudioTrack 未初始化 state=" + (t == null ? "null" : t.getState()));
        }
        return t;
    }

    private static void pump(InputStream raw) throws Exception {
        Process.setThreadPriority(Process.THREAD_PRIORITY_AUDIO);
        long epoch = Long.MIN_VALUE;
        byte[] pcm = new byte[16384];
        boolean stallWarned = false;
        try (DataInputStream input = new DataInputStream(raw)) {
            while (!exiting.get()) {
                long nextEpoch = input.readLong();
                int size = input.readInt();
                if (size <= 0 || size > pcm.length || (size & 3) != 0) {
                    throw new IllegalArgumentException("Invalid PCM frame size: " + size);
                }
                input.readFully(pcm, 0, size);
                if (nextEpoch != epoch) {
                    track.pause();
                    track.flush();
                    track.play();
                    epoch = nextEpoch;
                }
                int offset = 0;
                boolean frameDropped = false;
                if (!stallWarned) {
                    long deadline = SystemClock.elapsedRealtime() + 60;
                    while (!exiting.get() && offset < size) {
                        int written = track.write(pcm, offset, size - offset, AudioTrack.WRITE_NON_BLOCKING);
                        if (written < 0) throw new IllegalStateException("AudioTrack.write: " + written);
                        offset += written;
                        if (offset == size) break;
                        if (SystemClock.elapsedRealtime() >= deadline) {
                            frameDropped = true;
                            break;
                        }
                        SystemClock.sleep(2);
                    }
                } else {
                    // 已处于无接收状态：每帧只尝试一次非阻塞写入并立即丢弃残余，避免管道积压拖慢节奏
                    int written = track.write(pcm, 0, size, AudioTrack.WRITE_NON_BLOCKING);
                    if (written < 0) throw new IllegalStateException("AudioTrack.write: " + written);
                    if (written < size) frameDropped = true;
                }
                if (frameDropped) {
                    // No recording client / stalled route: clear stale audio and do not build backlog.
                    track.pause();
                    track.flush();
                    track.play();
                    if (!stallWarned) { stallWarned = true; logLine("STALL"); }
                } else if (stallWarned) {
                    stallWarned = false;
                    logLine("RESUME");
                }
            }
        }
    }

    /** 以 Root/Shell 身份监测系统活动录音，并通过 stdout/stderr 的 "REC any audible" 行上报。 */
    private static void startRecordingWatcher() {
        Thread t = new Thread(new Runnable() {
            @Override
            public void run() {
                AudioManager am = null;
                try { am = getAudioManager(); } catch (Throwable ignored) { }
                if (am == null) {
                    try { am = (AudioManager) context.getSystemService(Context.AUDIO_SERVICE); } catch (Throwable ignored) { }
                }
                boolean lastAny = false, lastAudible = false;
                java.lang.reflect.Method uidMethod = null;
                try {
                    uidMethod = AudioRecordingConfiguration.class.getDeclaredMethod("getClientUid");
                    uidMethod.setAccessible(true);
                } catch (Throwable ignored) { }
                while (!exiting.get()) {
                    boolean any = false, audible = false;
                    try {
                        if (am != null) {
                            List<AudioRecordingConfiguration> list = am.getActiveRecordingConfigurations();
                            if (list != null) {
                                for (int i = 0; i < list.size(); i++) {
                                    AudioRecordingConfiguration c = list.get(i);
                                    if (c == null) continue;
                                    int cUid = -1;
                                    if (uidMethod != null) {
                                        try { cUid = (Integer) uidMethod.invoke(c); } catch (Throwable ignored) { }
                                    }
                                    // 只匹配目标应用 UID；拿不到 UID 时退化为任意录音
                                    if (cUid >= 0 && watchedUid >= 0 && cUid != watchedUid) continue;
                                    any = true;
                                    if (!c.isClientSilenced()) { audible = true; break; }
                                }
                            }
                        }
                    } catch (Throwable ignored) { }
                    helperAnyActive = any;
                    helperAudible = audible;
                    if (any != lastAny || audible != lastAudible) {
                        lastAny = any;
                        lastAudible = audible;
                        diag("REC " + (any ? 1 : 0) + " " + (audible ? 1 : 0));
                        logLine("REC " + (any ? 1 : 0) + " " + (audible ? 1 : 0));
                    }
                    SystemClock.sleep(20);
                }
            }
        }, "bridge-inject-rec-watch");
        t.setDaemon(true);
        t.start();
    }

    /** Root 自主文件播放：检测目标 App 录音 → 约 0.12 秒后从头播一遍 PCM 文件 → 震动+Toast → 等松开。 */
    private static void filePumpLoop(String pcmPath, String displayName) throws Exception {
        Process.setThreadPriority(Process.THREAD_PRIORITY_AUDIO);
        diag("LOOP_STARTED");
        boolean prev = false;
        long activeSince = 0;
        long lastBeat = SystemClock.elapsedRealtime();
        while (!exiting.get()) {
            long beatNow = SystemClock.elapsedRealtime();
            if (beatNow - lastBeat > 1000) {
                lastBeat = beatNow;
                diag("LOOP alive audible=" + helperAudible + " any=" + helperAnyActive + " prev=" + prev);
            }
            boolean active = helperAudible;
            if (!active) {
                prev = false;
                SystemClock.sleep(15);
                continue;
            }
            long now = SystemClock.elapsedRealtime();
            if (!prev) {
                prev = true;
                activeSince = now;
                SystemClock.sleep(15);
                continue;
            }
            long passed = now - activeSince;
            if (passed < 70) {
                SystemClock.sleep(Math.min(10, 70 - passed));
                continue;
            }
            if (!helperAudible) {
                prev = false;
                continue;
            }
            diag("DETECTED passed=" + passed + "ms");
            if (appPid > 0 && appPid != Process.myPid()) movePidOutOfAppCgroup(appPid, "APP_CGROUP2");
            logLine("PLAYING");
            long result;
            try {
                // 始终从第 0 帧开始，绝不延续上一次停止位置
                result = playPcmOnce(pcmPath, displayName, 0);
            } catch (Throwable playErr) {
                diag("PLAY_ERR " + playErr);
                if (!helperAudible && !helperAnyActive) prev = false;
                SystemClock.sleep(200);
                continue;
            }
            if (exiting.get()) break;
            if (result >= 0) {
                diag("STOPPED_EARLY stoppedFrame=" + result + " (下次仍从 0 开始) audible=" + helperAudible
                        + " any=" + helperAnyActive);
                logLine("STOPPED");
                SystemClock.sleep(200);
                prev = false;
                continue;
            }
            diag("WAIT_RELEASE audible=" + helperAudible + " any=" + helperAnyActive);
            logLine("WAIT");
            long releaseStart = SystemClock.elapsedRealtime();
            while (!exiting.get() && (helperAudible || helperAnyActive)
                    && SystemClock.elapsedRealtime() - releaseStart < 20000) {
                SystemClock.sleep(30);
            }
            diag("RELEASED after=" + (SystemClock.elapsedRealtime() - releaseStart) + "ms");
            SystemClock.sleep(150);
            prev = false;
        }
    }

    private static long playPcmOnce(String pcmPath, String displayName, long startFrame) throws Exception {
        final int frameBytes = 3840; // 20ms PCM16 stereo 48k
        byte[] pcm = new byte[frameBytes];
        FileInputStream in = new FileInputStream(pcmPath);
        boolean stallWarned = false;
        long nextFrameAt = SystemClock.elapsedRealtime();
        long lastLoopAt = nextFrameAt;
        long silentSince = 0;
        boolean releasedEarly = false;
        long totalFrames = 0;
        try { totalFrames = new File(pcmPath).length() / frameBytes; } catch (Throwable ignored) { }
        if (startFrame < 0 || startFrame >= totalFrames) startFrame = 0;
        long frameIdx = startFrame;
        if (startFrame > 0) {
            long skipBytes = startFrame * frameBytes;
            while (skipBytes > 0) {
                long skipped = in.skip(skipBytes);
                if (skipped <= 0) break;
                skipBytes -= skipped;
            }
        }
        diag("PLAY_START totalFrames=" + totalFrames + " startFrame=" + startFrame + " audible=" + helperAudible);
        try {
            if (track == null) rebuildTrack("null_at_start");
            if (track != null) restartTrack();
            while (!exiting.get()) {
                int got = 0;
                while (got < frameBytes) {
                    int r = in.read(pcm, got, frameBytes - got);
                    if (r < 0) break;
                    got += r;
                }
                if (got < frameBytes) break;
                long now = SystemClock.elapsedRealtime();
                long gap = now - lastLoopAt;
                if (gap > 300) diag("GAP " + gap + "ms at frame=" + frameIdx);
                lastLoopAt = now;
                long wait = nextFrameAt - now;
                if (wait > 0) {
                    SystemClock.sleep(wait);
                    if (exiting.get()) break;
                }
                nextFrameAt += 20;
                if (nextFrameAt < SystemClock.elapsedRealtime() - 150) nextFrameAt = SystemClock.elapsedRealtime();
                if (track == null) {
                    rebuildTrack("null_in_loop");
                    if (track == null) { SystemClock.sleep(20); frameIdx++; continue; }
                    restartTrack();
                }
                int offset = 0;
                boolean dropped = false;
                boolean dead = false;
                if (!stallWarned) {
                    long deadline = SystemClock.elapsedRealtime() + 60;
                    while (!exiting.get() && offset < frameBytes) {
                        int w = track.write(pcm, offset, frameBytes - offset, AudioTrack.WRITE_NON_BLOCKING);
                        if (w < 0) {
                            dead = true;
                            diag("WRITE_ERR " + w + " frame=" + frameIdx + " t=" + (SystemClock.elapsedRealtime() - diagStartAt));
                            rebuildTrack("write_" + w);
                            dropped = true;
                            break;
                        }
                        offset += w;
                        if (offset >= frameBytes) break;
                        if (SystemClock.elapsedRealtime() >= deadline) {
                            dropped = true;
                            break;
                        }
                        SystemClock.sleep(2);
                    }
                } else {
                    int w = track.write(pcm, 0, frameBytes, AudioTrack.WRITE_NON_BLOCKING);
                    if (w < 0) {
                        dead = true;
                        diag("WRITE_ERR " + w + " frame=" + frameIdx + " t=" + (SystemClock.elapsedRealtime() - diagStartAt) + " (stalled)");
                        rebuildTrack("write_" + w);
                        dropped = true;
                    } else if (w < frameBytes) dropped = true;
                }
                if (dropped && track != null) {
                    restartTrack();
                    if (!stallWarned && !dead) {
                        stallWarned = true;
                        diag("STALL frame=" + frameIdx);
                        logLine("STALL");
                    }
                } else if (!dropped && stallWarned) {
                    stallWarned = false;
                    diag("RESUME frame=" + frameIdx);
                    logLine("RESUME");
                }
                if (frameIdx % 25 == 0) {
                    diag("POS frame=" + frameIdx + "/" + totalFrames + " t=" + (SystemClock.elapsedRealtime() - diagStartAt)
                            + " audible=" + helperAudible + " stalled=" + stallWarned);
                }
                // 用户松开录音后及时停止送入，不再把整首歌空写完
                boolean alive = helperAudible || helperAnyActive;
                long checkAt = SystemClock.elapsedRealtime();
                if (!alive) {
                    if (silentSince == 0) silentSince = checkAt;
                    else if (checkAt - silentSince >= 300) {
                        releasedEarly = true;
                        break;
                    }
                } else {
                    silentSince = 0;
                }
                frameIdx++;
            }
        } finally {
            try { in.close(); } catch (Throwable ignored) { }
        }
        if (releasedEarly) {
            // 立即清掉 AudioTrack 里还没播完的约 200ms 缓冲，避免残余音频漏到下一次开头
            clearTrackNow();
            return frameIdx;
        }
        if (!exiting.get()) {
            SystemClock.sleep(100);
            diag("PLAY_END frame=" + frameIdx + " t=" + (SystemClock.elapsedRealtime() - diagStartAt));
            logLine("DONE");
            notifyDoneByHelper(displayName);
            return -1;
        }
        return -1;
    }

    private static void clearTrackNow() {
        try {
            if (track != null) {
                track.pause();
                track.flush();
            }
        } catch (Throwable t) {
            diag("CLEAR_TRACK_ERR " + t);
        }
    }

    private static void restartTrack() {
        if (track == null) return;
        try {
            track.pause();
            track.flush();
            track.play();
        } catch (Throwable t) {
            diag("RESTART_TRACK_ERR " + t);
        }
    }

    /** AudioTrack 被系统/厂商策略作废（write 返回负值）时注销旧策略并重新注册注入轨。 */
    private static void rebuildTrack(String reason) {
        diag("REBUILD reason=" + reason);
        try {
            AudioTrack oldTrack = track;
            track = null;
            if (oldTrack != null) {
                try { oldTrack.pause(); } catch (Throwable ignored) { }
                try { oldTrack.stop(); } catch (Throwable ignored) { }
                try { oldTrack.release(); } catch (Throwable ignored) { }
            }
            Object oldPolicy = policy;
            policy = null;
            if (oldPolicy != null) {
                unregisterPolicy(getAudioManager(), oldPolicy);
            }
            register(watchedUid);
            restartTrack();
            diag("REBUILD_OK");
        } catch (Throwable t) {
            Throwable cause = t;
            while (cause instanceof InvocationTargetException && cause.getCause() != null) cause = cause.getCause();
            diag("REBUILD_FAIL " + cause);
        }
    }

    /** 把自身 pid 从应用 uid cgroup 移到 root/system cgroup，避开 OriginOS 按 cgroup 冻结后台应用。 */
    private static void moveOutOfAppCgroup() {
        movePidOutOfAppCgroup(Process.myPid(), "CGROUP");
    }

    private static void movePidOutOfAppCgroup(int pid, String tag) {
        try {
            String before = readCgroup(pid);
            diag(tag + "_BEFORE " + before);
            String pidStr = String.valueOf(pid);
            String[] targets = new String[]{
                    "/sys/fs/cgroup/uid_0/cgroup.procs",
                    "/sys/fs/cgroup/system/cgroup.procs",
                    "/sys/fs/cgroup/cgroup.procs"
            };
            for (String path : targets) {
                File f = new File(path);
                if (!f.exists()) continue;
                try {
                    FileOutputStream fos = new FileOutputStream(f, true);
                    try {
                        fos.write((pidStr + "\n").getBytes("UTF-8"));
                        fos.flush();
                    } finally {
                        try { fos.close(); } catch (Throwable ignored) { }
                    }
                    String after = readCgroup(pid);
                    diag(tag + "_TRY " + path + " -> " + after);
                    if (!after.equals(before)) {
                        diag(tag + "_MOVED " + after);
                        return;
                    }
                } catch (Throwable t) {
                    diag(tag + "_ERR " + path + " " + t);
                }
            }
            diag(tag + "_UNCHANGED " + readCgroup(pid));
        } catch (Throwable t) {
            diag(tag + "_FATAL " + t);
        }
    }

    private static String readCgroup(int pid) {
        try {
            FileInputStream fis = new FileInputStream("/proc/" + pid + "/cgroup");
            try {
                byte[] buf = new byte[1024];
                int n = fis.read(buf);
                if (n <= 0) return "?";
                StringBuilder sb = new StringBuilder();
                for (int i = 0; i < n; i++) {
                    char c = (char) (buf[i] & 0xff);
                    if (c == '\n') sb.append(" | "); else if (c >= 32) sb.append(c);
                }
                return sb.toString().trim();
            } finally {
                try { fis.close(); } catch (Throwable ignored) { }
            }
        } catch (Throwable t) {
            return "err:" + t;
        }
    }

    private static void initDiag() {
        try {
            diagStartAt = SystemClock.elapsedRealtime();
            File f = new File(DIAG_PATH);
            File dir = f.getParentFile();
            if (dir != null && !dir.exists()) dir.mkdirs();
            FileOutputStream fos = new FileOutputStream(f, false);
            String header = "=== InjectMain diag start pid=" + Process.myPid() + " uid=" + Process.myUid() + " ===\n";
            fos.write(header.getBytes("UTF-8"));
            fos.flush();
            fos.close();
            diagInited = true;
        } catch (Throwable ignored) { }
    }

    private static void diag(String msg) {
        try {
            if (!diagInited) return;
            String line = (SystemClock.elapsedRealtime() - diagStartAt) + "ms " + msg + "\n";
            synchronized (DIAG_LOCK) {
                FileOutputStream fos = new FileOutputStream(DIAG_PATH, true);
                try {
                    fos.write(line.getBytes("UTF-8"));
                    fos.flush();
                } finally {
                    try { fos.close(); } catch (Throwable ignored) { }
                }
            }
        } catch (Throwable ignored) { }
    }

    private static void notifyDoneByHelper(final String displayName) {
        try {
            Context appCtx = context;
            try {
                appCtx = context.createPackageContext("com.doubao.audiobridge", 0);
            } catch (Throwable ignored) { }
            final Context fctx = appCtx;
            final String msg = "《" + displayName + "》播放完毕，可以松开录音了";
            try {
                new Handler(Looper.getMainLooper()).post(new Runnable() {
                    @Override
                    public void run() {
                        try {
                            Toast.makeText(fctx, msg, Toast.LENGTH_LONG).show();
                        } catch (Throwable ignored) { }
                    }
                });
            } catch (Throwable ignored) { }
            try {
                Vibrator v = (Vibrator) fctx.getSystemService(Context.VIBRATOR_SERVICE);
                if (v != null && v.hasVibrator()) {
                    v.vibrate(VibrationEffect.createWaveform(new long[]{0, 140, 70, 140}, -1));
                }
            } catch (Throwable ignored) { }
        } catch (Throwable ignored) { }
    }

    private static void logLine(String line) {
        try {
            if (stdioMode) System.err.println(line); else System.out.println(line);
            if (stdioMode) System.err.flush(); else System.out.flush();
        } catch (Throwable ignored) { }
    }

    private static int constant(Class<?> type, String name) throws Exception {
        java.lang.reflect.Field field = type.getDeclaredField(name);
        field.setAccessible(true);
        return field.getInt(null);
    }

    private static void cleanup() {
        if (track != null) {
            try { track.stop(); } catch (Throwable ignored) { }
            try { track.release(); } catch (Throwable ignored) { }
        }
        if (policy != null) {
            try {
                unregisterPolicy(getAudioManager(), policy);
            } catch (Throwable ignored) { /* Binder death also removes the registered policy. */ }
        }
    }

    private static void fail(Throwable error) {
        while (error instanceof InvocationTargetException && error.getCause() != null) error = error.getCause();
        diag("FAIL " + error);
        System.err.println("ERROR " + error);
        System.err.flush();
        exit(1);
    }

    private static void exit(int code) {
        if (!exiting.compareAndSet(false, true)) return;
        // A vendor AudioTrack release / Binder unregister must not strand a root process.
        new Thread(new Runnable() {
            @Override
            public void run() {
                SystemClock.sleep(1500);
                Process.killProcess(Process.myPid());
            }
        }, "bridge-inject-exit-deadline").start();
        System.exit(code);
    }
}