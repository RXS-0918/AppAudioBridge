/*
 * Adapted from GlassMic (https://github.com/lm060719/io.mo.glassmic)
 * Original: app/src/main/java/io/mo/glassmic/root/PlaybackCaptureMain.java
 * Copyright (C) GlassMic contributors
 * License: GNU General Public License v3.0 (see LICENSE).
 *
 * Shell(uid 2000) compatibility and AudioRecord native_setup fallback adapted from
 * MicMask (https://github.com/Taocrypt/MicMask), GPL-3.0.
 *
 * Root/Shell app_process entry point that captures another app's playback by UID through a
 * dynamic AudioPolicy loopback mix. PCM16 LE stereo 48 kHz is written raw to a FIFO.
 *
 * Arguments: source app UID, render flag (1 = keep playing on device), FIFO path.
 */
package com.doubao.audiobridge;

import android.content.AttributionSource;
import android.content.Context;
import android.content.ContextWrapper;
import android.media.AudioAttributes;
import android.media.AudioFormat;
import android.media.AudioManager;
import android.media.AudioRecord;
import android.os.Build;
import android.os.Looper;
import android.os.Parcel;
import android.os.Process;
import android.os.SystemClock;

import java.io.BufferedReader;
import java.io.FileDescriptor;
import java.io.FileOutputStream;
import java.io.InputStreamReader;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.ref.WeakReference;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.concurrent.atomic.AtomicBoolean;

public final class CaptureMain {
    private static final int SAMPLE_RATE = 48000;
    private static final int MONO_BYTES = 1920; // 20 ms PCM16 mono @ 48 kHz

    private static volatile long lastHeartbeat = SystemClock.elapsedRealtime();
    private static volatile Context context;
    private static volatile Context policyContext;
    private static volatile Class<?> policyClass;
    private static volatile Object policy;
    private static volatile AudioRecord record;
    private static final AtomicBoolean exiting = new AtomicBoolean();

    public static void main(String[] args) {
        boolean stdio = args.length == 3 && "--stdio".equals(args[2]);
        if (args.length != 3 || (!stdio && Process.myUid() != 0)) {
            System.err.println("ERROR Root access, source UID, render flag and FIFO are required");
            System.err.flush();
            System.exit(1);
        }
        if (stdio) {
            if (Process.myUid() != 0 && Process.myUid() != 2000) {
                System.err.println("ERROR Unsupported uid for stdio mode: " + Process.myUid());
                System.err.flush();
                System.exit(1);
            }
        } else {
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
            }, "bridge-capture-owner").start();
            new Thread(new Runnable() {
                @Override
                public void run() {
                    while (true) {
                        SystemClock.sleep(1000);
                        if (SystemClock.elapsedRealtime() - lastHeartbeat > 6000) exit(2);
                    }
                }
            }, "bridge-capture-lease").start();
        }
        Runtime.getRuntime().addShutdownHook(new Thread(new Runnable() {
            @Override
            public void run() { cleanup(); }
        }));
        try {
            int uid = Integer.parseInt(args[0].trim());
            if (uid % 100000 < 10000) throw new IllegalArgumentException("System UIDs are not supported");
            boolean render = "1".equals(args[1]);
            Looper.prepareMainLooper();
            Class<?> vm = Class.forName("dalvik.system.VMRuntime");
            Object runtime = vm.getDeclaredMethod("getRuntime").invoke(null);
            vm.getDeclaredMethod("setHiddenApiExemptions", String[].class)
                    .invoke(runtime, (Object) new String[]{"L"});
            Class<?> activityThread = Class.forName("android.app.ActivityThread");
            Object thread = activityThread.getMethod("systemMain").invoke(null);
            context = (Context) activityThread.getMethod("getSystemContext").invoke(thread);
            initPolicyContext();
            register(uid, render);
            if (stdio) {
                System.err.println("READY");
                System.err.flush();
            }
            new Thread(new Runnable() {
                @Override
                public void run() {
                    try {
                        if ("--stdio".equals(args[2])) {
                            pumpStdio();
                        } else {
                            pumpFifo(args[2]);
                        }
                        exit(0);
                    } catch (Throwable error) {
                        if (!exiting.get()) fail(error);
                    }
                }
            }, "bridge-capture-pcm").start();
            Looper.loop();
        } catch (Throwable error) {
            fail(error);
        }
    }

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
            try {
                return (Integer) AudioManager.class.getMethod("registerAudioPolicy", policyClass)
                        .invoke(am, candidate);
            } catch (NoSuchMethodException olderAndroid) { }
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

    private static AudioRecord createCaptureRecord(Object candidate, Object mix) throws Exception {
        StringBuilder errors = new StringBuilder();
        try {
            AudioRecord r = (AudioRecord) policyClass.getMethod("createAudioRecordSink",
                    Class.forName("android.media.audiopolicy.AudioMix")).invoke(candidate, mix);
            if (validRecord(r)) return r;
            if (errors.length() > 0) errors.append("；");
            errors.append("sink: ").append(r == null ? "null" : ("state=" + r.getState()));
            if (r != null) { try { r.release(); } catch (Throwable ignored) { } }
        } catch (Throwable e) {
            Throwable cause = e;
            while (cause instanceof InvocationTargetException && cause.getCause() != null) cause = cause.getCause();
            errors.append("sink: ").append(cause);
        }
        if (Build.VERSION.SDK_INT >= 31) {
            try {
                AudioRecord r = manualCaptureRecord(mix);
                if (validRecord(r)) return r;
                if (r != null) { try { r.release(); } catch (Throwable ignored) { } }
            } catch (Throwable e) {
                Throwable cause = e;
                while (cause instanceof InvocationTargetException && cause.getCause() != null) cause = cause.getCause();
                errors.append("；manual: ").append(cause);
            }
        }
        try {
            AudioRecord r = nativeCaptureRecord(mix);
            if (validRecord(r)) return r;
            if (r != null) { try { r.release(); } catch (Throwable ignored) { } }
        } catch (Throwable e) {
            Throwable cause = e;
            while (cause instanceof InvocationTargetException && cause.getCause() != null) cause = cause.getCause();
            errors.append("；native: ").append(cause);
        }
        throw new IllegalStateException("Capture AudioRecord is unavailable（" + errors + "）");
    }

    private static boolean validRecord(AudioRecord r) {
        return r != null && r.getState() == AudioRecord.STATE_INITIALIZED
                && r.getSampleRate() == SAMPLE_RATE && r.getChannelCount() == 2;
    }

    private static String mixRegistration(Object mix) throws Exception {
        Class<?> mixClass = Class.forName("android.media.audiopolicy.AudioMix");
        String reg = (String) mixClass.getMethod("getRegistration").invoke(mix);
        if (reg == null || reg.isEmpty()) throw new IllegalStateException("拿不到 mix registration");
        return reg;
    }

    private static AudioAttributes loopbackAttributes(String reg, boolean fixedVolume) throws Exception {
        AudioAttributes.Builder ab = new AudioAttributes.Builder();
        int source;
        try {
            source = constant(Class.forName("android.media.MediaRecorder$AudioSource"), "REMOTE_SUBMIX");
        } catch (Throwable ignored) {
            source = 8; // MediaRecorder.AudioSource.REMOTE_SUBMIX
        }
        Method setPreset = AudioAttributes.Builder.class.getDeclaredMethod(
                "setInternalCapturePreset", int.class);
        setPreset.setAccessible(true);
        setPreset.invoke(ab, source);
        Method addTag = AudioAttributes.Builder.class.getDeclaredMethod("addTag", String.class);
        addTag.setAccessible(true);
        addTag.invoke(ab, reg.startsWith("addr=") ? reg : "addr=" + reg);
        if (fixedVolume) addTag.invoke(ab, "fixedVolume");
        return ab.build();
    }

    /**
     * 手动用 Builder 创建回环采集 AudioRecord：把 Context 换成 ShellContext，
     * 绕过 ROM 对 app_process(shell) 直接 new AudioRecord(...) 的限制。
     */
    private static AudioRecord manualCaptureRecord(Object mix) throws Exception {
        String reg = mixRegistration(mix);
        AudioAttributes attrs = loopbackAttributes(reg, true);
        AudioFormat fmt = new AudioFormat.Builder()
                .setSampleRate(SAMPLE_RATE)
                .setChannelMask(AudioFormat.CHANNEL_IN_STEREO)
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                .build();
        int minBuf = AudioRecord.getMinBufferSize(SAMPLE_RATE,
                AudioFormat.CHANNEL_IN_STEREO, AudioFormat.ENCODING_PCM_16BIT);
        if (minBuf <= 0) minBuf = 3840 * 4;
        AudioRecord.Builder b = new AudioRecord.Builder();
        b.setAudioFormat(fmt);
        b.setBufferSizeInBytes(minBuf);
        try {
            Method setAttrs = AudioRecord.Builder.class.getMethod("setAudioAttributes", AudioAttributes.class);
            setAttrs.invoke(b, attrs);
        } catch (NoSuchMethodException e) {
            throw new IllegalStateException("AudioRecord.Builder.setAudioAttributes 不可用");
        }
        try {
            Method setPriv = AudioRecord.Builder.class.getMethod("setPrivacySensitive", boolean.class);
            setPriv.invoke(b, false);
        } catch (Throwable ignored) { }
        try {
            Method setCtx = AudioRecord.Builder.class.getMethod("setContext", Context.class);
            setCtx.invoke(b, policyContext);
        } catch (NoSuchMethodException ignored) { }
        AudioRecord r = b.build();
        if (!validRecord(r)) {
            if (r != null) { try { r.release(); } catch (Throwable ignored) { } }
            throw new IllegalStateException("AudioRecord 未初始化 state=" + (r == null ? "null" : r.getState()));
        }
        return r;
    }

    /**
     * vivo/OriginOS 等 ROM 会改写 AudioRecord 的 Java 构造/Builder。此处照 MicMask（GPL-3.0）
     * 的 ShellAudioRecord 兜底思路：用私有构造 new AudioRecord(long) 造空对象，反射填字段后
     * 直接调 JNI native_setup，跳过 ROM 的 Java 层校验。
     */
    @SuppressWarnings({"unchecked", "rawtypes"})
    private static AudioRecord nativeCaptureRecord(Object mix) throws Exception {
        String reg = mixRegistration(mix);
        AudioAttributes attrs = loopbackAttributes(reg, false);
        int source;
        try {
            source = constant(Class.forName("android.media.MediaRecorder$AudioSource"), "REMOTE_SUBMIX");
        } catch (Throwable ignored) {
            source = 8;
        }
        int encoding = AudioFormat.ENCODING_PCM_16BIT;
        int chMask = AudioFormat.CHANNEL_IN_STEREO;
        int minBuf = AudioRecord.getMinBufferSize(SAMPLE_RATE, chMask, encoding);
        if (minBuf <= 0) minBuf = 3840 * 4;
        java.lang.reflect.Constructor<AudioRecord> ctor =
                AudioRecord.class.getDeclaredConstructor(long.class);
        ctor.setAccessible(true);
        AudioRecord rec = ctor.newInstance(0L);
        setIntField(rec, "mRecordingState", AudioRecord.RECORDSTATE_STOPPED);
        setObjectField(rec, "mInitializationLooper",
                Looper.myLooper() != null ? Looper.myLooper() : Looper.getMainLooper());
        setObjectField(rec, "mAudioAttributes", attrs);
        setBooleanField(rec, "mIsSubmixFullVolume", true);
        Method audioParamCheck = AudioRecord.class.getDeclaredMethod("audioParamCheck",
                int.class, int.class, int.class);
        audioParamCheck.setAccessible(true);
        audioParamCheck.invoke(rec, source, SAMPLE_RATE, encoding);
        setIntField(rec, "mChannelCount", 2);
        setIntField(rec, "mChannelMask", chMask);
        Method buffCheck = AudioRecord.class.getDeclaredMethod("audioBuffSizeCheck", int.class);
        buffCheck.setAccessible(true);
        buffCheck.invoke(rec, minBuf);
        setObjectField(rec, "mAudioAttributes", attrs);
        int audioFormat = getIntField(rec, "mAudioFormat");

        Method setup = null;
        for (Method m : AudioRecord.class.getDeclaredMethods()) {
            if ("native_setup".equals(m.getName())
                    && (setup == null || m.getParameterTypes().length > setup.getParameterTypes().length)) {
                setup = m;
            }
        }
        if (setup == null) throw new NoSuchMethodException("AudioRecord.native_setup");
        setup.setAccessible(true);
        Class<?>[] pt = setup.getParameterTypes();
        int[] srArr = new int[]{SAMPLE_RATE};
        int[] session = new int[]{AudioManager.AUDIO_SESSION_ID_GENERATE};
        Deque<Integer> preInts = new ArrayDeque<Integer>();
        preInts.add(chMask);
        preInts.add(0);
        preInts.add(audioFormat);
        preInts.add(minBuf);
        int intArrays = 0;
        Object scoped = null;
        try {
            Object[] args = new Object[pt.length];
            for (int i = 0; i < pt.length; i++) {
                Class<?> t = pt[i];
                if (i == 0) {
                    args[i] = new WeakReference<AudioRecord>(rec);
                } else if (i == 1) {
                    args[i] = attrs;
                } else if (t == int[].class) {
                    args[i] = (intArrays++ == 0) ? srArr : session;
                } else if (t == int.class) {
                    args[i] = (intArrays < 2) ? preInts.pollFirst() : Integer.valueOf(0);
                } else if (t == long.class) {
                    args[i] = Long.valueOf(0L);
                } else if (t == String.class) {
                    args[i] = "com.android.shell";
                } else if (t == Parcel.class) {
                    AttributionSource src = new AttributionSource.Builder(Process.myUid())
                            .setPackageName("com.android.shell").build();
                    Method asState = AttributionSource.class.getDeclaredMethod("asScopedParcelState");
                    asState.setAccessible(true);
                    Object state = asState.invoke(src);
                    scoped = state;
                    Method getParcel = state.getClass().getDeclaredMethod("getParcel");
                    getParcel.setAccessible(true);
                    args[i] = getParcel.invoke(state);
                } else if (t == boolean.class) {
                    args[i] = Boolean.FALSE;
                } else {
                    throw new IllegalStateException("native_setup 未知参数类型 " + t.getName());
                }
            }
            if (!preInts.isEmpty()) throw new IllegalStateException("native_setup 参数表对不上");
            int r = (Integer) setup.invoke(rec, args);
            if (r != AudioRecord.SUCCESS) throw new IllegalStateException("native_setup 返回 " + r);
        } finally {
            if (scoped instanceof AutoCloseable) {
                try { ((AutoCloseable) scoped).close(); } catch (Throwable ignored) { }
            }
        }
        setIntField(rec, "mSampleRate", srArr[0]);
        setIntField(rec, "mSessionId", session[0]);
        setIntField(rec, "mState", AudioRecord.STATE_INITIALIZED);
        if (!validRecord(rec)) {
            try { rec.release(); } catch (Throwable ignored) { }
            throw new IllegalStateException("native_setup 后状态异常 state=" + rec.getState());
        }
        return rec;
    }

    private static void setIntField(Object obj, String name, int value) throws Exception {
        java.lang.reflect.Field f = AudioRecord.class.getDeclaredField(name);
        f.setAccessible(true);
        f.setInt(obj, value);
    }

    private static int getIntField(Object obj, String name) throws Exception {
        java.lang.reflect.Field f = AudioRecord.class.getDeclaredField(name);
        f.setAccessible(true);
        return f.getInt(obj);
    }

    private static void setObjectField(Object obj, String name, Object value) throws Exception {
        java.lang.reflect.Field f = AudioRecord.class.getDeclaredField(name);
        f.setAccessible(true);
        f.set(obj, value);
    }

    private static void setBooleanField(Object obj, String name, boolean value) throws Exception {
        java.lang.reflect.Field f = AudioRecord.class.getDeclaredField(name);
        f.setAccessible(true);
        f.setBoolean(obj, value);
    }

    private static void register(int uid, boolean render) throws Exception {
        Class<?> ruleClass = Class.forName("android.media.audiopolicy.AudioMixingRule");
        Class<?> ruleBuilderClass = Class.forName("android.media.audiopolicy.AudioMixingRule$Builder");
        Class<?> mixClass = Class.forName("android.media.audiopolicy.AudioMix");
        Class<?> mixBuilderClass = Class.forName("android.media.audiopolicy.AudioMix$Builder");
        policyClass = Class.forName("android.media.audiopolicy.AudioPolicy");
        Class<?> builderClass = Class.forName("android.media.audiopolicy.AudioPolicy$Builder");

        Object ruleBuilder = ruleBuilderClass.getConstructor().newInstance();
        try {
            ruleBuilderClass.getMethod("setTargetMixRole", int.class).invoke(ruleBuilder,
                    constant(ruleClass, "MIX_ROLE_PLAYERS"));
        } catch (NoSuchMethodException | NoSuchFieldException olderAndroid) {
            ruleBuilderClass.getMethod("setTargetMixType", int.class).invoke(ruleBuilder,
                    constant(mixClass, "MIX_TYPE_PLAYERS"));
        }
        ruleBuilderClass.getMethod("addMixRule", int.class, Object.class).invoke(ruleBuilder,
                constant(ruleClass, "RULE_MATCH_UID"), uid);
        Object rule = ruleBuilderClass.getMethod("build").invoke(ruleBuilder);

        // The mix format uses an OUTPUT channel mask; the record sink converts it to the input mask.
        AudioFormat format = new AudioFormat.Builder().setSampleRate(SAMPLE_RATE)
                .setChannelMask(AudioFormat.CHANNEL_OUT_STEREO)
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT).build();
        Object mixBuilder = mixBuilderClass.getConstructor(ruleClass).newInstance(rule);
        mixBuilderClass.getMethod("setFormat", AudioFormat.class).invoke(mixBuilder, format);
        int flags = constant(mixClass, "ROUTE_FLAG_LOOP_BACK");
        if (render) flags |= constant(mixClass, "ROUTE_FLAG_RENDER");
        mixBuilderClass.getMethod("setRouteFlags", int.class).invoke(mixBuilder, flags);
        Object mix = mixBuilderClass.getMethod("build").invoke(mixBuilder);

        Object builder = builderClass.getConstructor(Context.class).newInstance(policyContext);
        builderClass.getMethod("addMix", mixClass).invoke(builder, mix);
        Object candidate = builderClass.getMethod("build").invoke(builder);
        AudioManager am = getAudioManager();
        int result = registerPolicy(am, candidate);
        if (result != 0) throw new IllegalStateException("AudioPolicy registration failed: " + result);
        policy = candidate;
        try {
            record = createCaptureRecord(candidate, mix);
            record.startRecording();
            if (record.getRecordingState() != AudioRecord.RECORDSTATE_RECORDING) {
                throw new IllegalStateException("Capture did not start");
            }
        } catch (Throwable error) {
            AudioRecord badRecord = record;
            record = null;
            if (badRecord != null) {
                try { badRecord.release(); } catch (Throwable ignored) { }
            }
            policy = null;
            try {
                AudioManager.class.getMethod("unregisterAudioPolicy", policyClass).invoke(am, candidate);
            } catch (Throwable ignored) { }
            throw error;
        }
    }

    private static void pumpFifo(String fifo) throws Exception {
        Process.setThreadPriority(Process.THREAD_PRIORITY_AUDIO);
        byte[] pcm = new byte[MONO_BYTES * 2]; // 20 ms PCM16 stereo @ 48 kHz
        // The parent opens the read end before launching us, so this open does not block.
        try (FileOutputStream out = new FileOutputStream(fifo)) {
            System.out.println("READY");
            System.out.flush();
            while (!exiting.get()) {
                int n = record.read(pcm, 0, pcm.length);
                if (n < 0) throw new IllegalStateException("AudioRecord.read: " + n);
                if (n > 0) out.write(pcm, 0, n); // EPIPE once the parent closes its end.
            }
        }
    }

    private static void pumpStdio() throws Exception {
        Process.setThreadPriority(Process.THREAD_PRIORITY_AUDIO);
        byte[] pcm = new byte[MONO_BYTES * 2]; // 20 ms PCM16 stereo @ 48 kHz
        FileOutputStream out = new FileOutputStream(FileDescriptor.out);
        while (!exiting.get()) {
            int n = record.read(pcm, 0, pcm.length);
            if (n < 0) throw new IllegalStateException("AudioRecord.read: " + n);
            if (n > 0) out.write(pcm, 0, n); // EPIPE once the parent closes its end.
        }
    }

    private static int constant(Class<?> type, String name) throws Exception {
        java.lang.reflect.Field field = type.getDeclaredField(name);
        field.setAccessible(true);
        return field.getInt(null);
    }

    private static void cleanup() {
        if (record != null) {
            try { record.stop(); } catch (Throwable ignored) { }
            try { record.release(); } catch (Throwable ignored) { }
        }
        if (policy != null) {
            AudioManager am = getAudioManager();
            try {
                AudioManager.class.getMethod("unregisterAudioPolicy", policyClass).invoke(am, policy);
            } catch (Throwable error) {
                try {
                    Method method = AudioManager.class.getDeclaredMethod("unregisterAudioPolicyStatic", policyClass);
                    method.setAccessible(true);
                    method.invoke(null, policy);
                } catch (Throwable ignored) {
                    try {
                        Method method = AudioManager.class.getDeclaredMethod("unregisterAudioPolicyAsyncStatic", policyClass);
                        method.setAccessible(true);
                        method.invoke(null, policy);
                    } catch (Throwable ignored2) { /* Binder death also removes the registered policy. */ }
                }
            }
        }
    }

    private static void fail(Throwable error) {
        while (error instanceof InvocationTargetException && error.getCause() != null) error = error.getCause();
        System.err.println("ERROR " + error);
        System.err.flush();
        exit(1);
    }

    private static void exit(int code) {
        if (!exiting.compareAndSet(false, true)) return;
        // A vendor AudioRecord release / Binder unregister must not strand a root process.
        new Thread(new Runnable() {
            @Override
            public void run() {
                SystemClock.sleep(1500);
                Process.killProcess(Process.myPid());
            }
        }, "bridge-capture-exit-deadline").start();
        System.exit(code);
    }
}