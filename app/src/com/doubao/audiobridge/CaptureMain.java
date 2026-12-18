/*
 * Adapted from GlassMic (https://github.com/lm060719/io.mo.glassmic)
 * Original: app/src/main/java/io/mo/glassmic/root/PlaybackCaptureMain.java
 * Copyright (C) GlassMic contributors
 * License: GNU General Public License v3.0 (see LICENSE).
 *
 * Root app_process entry point that captures another app's playback by UID through a
 * dynamic AudioPolicy loopback mix. PCM16 LE stereo 48 kHz is written raw to a FIFO.
 *
 * Arguments: source app UID, render flag (1 = keep playing on device), FIFO path.
 */
package com.doubao.audiobridge;

import android.content.Context;
import android.media.AudioFormat;
import android.media.AudioManager;
import android.media.AudioRecord;
import android.os.Looper;
import android.os.Process;
import android.os.SystemClock;

import java.io.BufferedReader;
import java.io.FileDescriptor;
import java.io.FileOutputStream;
import java.io.InputStreamReader;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.util.concurrent.atomic.AtomicBoolean;

public final class CaptureMain {
    private static final int SAMPLE_RATE = 48000;
    private static final int MONO_BYTES = 1920; // 20 ms PCM16 mono @ 48 kHz

    private static volatile long lastHeartbeat = SystemClock.elapsedRealtime();
    private static volatile Context context;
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

        Object builder = builderClass.getConstructor(Context.class).newInstance(context);
        builderClass.getMethod("addMix", mixClass).invoke(builder, mix);
        Object candidate = builderClass.getMethod("build").invoke(builder);
        int result;
        try {
            Method method = AudioManager.class.getDeclaredMethod("registerAudioPolicyStatic", policyClass);
            method.setAccessible(true);
            result = (Integer) method.invoke(null, candidate);
        } catch (NoSuchMethodException olderAndroid) {
            result = (Integer) AudioManager.class.getMethod("registerAudioPolicy", policyClass)
                    .invoke(context.getSystemService(Context.AUDIO_SERVICE), candidate);
        }
        if (result != 0) throw new IllegalStateException("AudioPolicy registration failed: " + result);
        policy = candidate;
        record = (AudioRecord) policyClass.getMethod("createAudioRecordSink", mixClass).invoke(policy, mix);
        if (record == null || record.getState() != AudioRecord.STATE_INITIALIZED) {
            throw new IllegalStateException("Capture AudioRecord is unavailable");
        }
        if (record.getSampleRate() != SAMPLE_RATE || record.getChannelCount() != 2) {
            throw new IllegalStateException("Unexpected capture format " + record.getSampleRate()
                    + "Hz x" + record.getChannelCount());
        }
        record.startRecording();
        if (record.getRecordingState() != AudioRecord.RECORDSTATE_RECORDING) {
            throw new IllegalStateException("Capture did not start");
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
            try {
                AudioManager.class.getMethod("unregisterAudioPolicy", policyClass)
                        .invoke(context.getSystemService(Context.AUDIO_SERVICE), policy);
            } catch (Throwable error) {
                try {
                    Method method = AudioManager.class.getDeclaredMethod("unregisterAudioPolicyAsyncStatic", policyClass);
                    method.setAccessible(true);
                    method.invoke(null, policy);
                } catch (Throwable ignored) { /* Binder death also removes the registered policy. */ }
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
