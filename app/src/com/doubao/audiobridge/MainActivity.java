package com.doubao.audiobridge;

import android.Manifest;
import android.app.Activity;
import android.app.AlertDialog;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.database.Cursor;
import android.net.Uri;
import android.provider.OpenableColumns;
import android.provider.Settings;
import android.graphics.Typeface;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.os.Build;
import android.os.Bundle;
import android.os.PowerManager;
import android.text.Editable;
import android.text.TextWatcher;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.widget.AdapterView;
import android.widget.BaseAdapter;
import android.widget.EditText;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.ScrollView;
import android.widget.Switch;
import android.widget.TextView;
import android.widget.Toast;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.text.Collator;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.TimeUnit;

import rikka.shizuku.Shizuku;

public class MainActivity extends Activity {
    private static final int COLOR_BG = 0xFFF3F7F4;
    private static final int COLOR_CARD = 0xFFFFFFFF;
    private static final int COLOR_PRIMARY = 0xFF1E7A5A;
    private static final int COLOR_PRIMARY_SOFT = 0xFFE7F3EC;
    private static final int COLOR_TEXT = 0xFF16231C;
    private static final int COLOR_SECONDARY = 0xFF5E7066;
    private static final int COLOR_MUTED = 0xFF8A9A90;
    private static final int COLOR_STROKE = 0xFFE2ECE5;
    private static final int COLOR_DANGER = 0xFFC4443A;
    private static final int COLOR_WARN = 0xFFD08A1E;

    private SharedPreferences prefs;
    private String sourcePkg = "";
    private String sourceLabel = "";
    private int sourceUid = -1;
    private String targetPkg = "";
    private String targetLabel = "";
    private int targetUid = -1;

    private final List<AppEntry> apps = new ArrayList<AppEntry>();
    private final List<Runnable> pendingAppCallbacks = new ArrayList<Runnable>();
    private volatile boolean appsLoading = false;
    private volatile boolean appsLoaded = false;

    private TextView tvSourceValue;
    private TextView tvSourcePkg;
    private TextView tvTargetValue;
    private TextView tvTargetPkg;
    private TextView tvStatusTitle;
    private TextView tvStatusDetail;
    private TextView tvRoot;
    private View statusDot;
    private TextView btnStart;
    private LinearLayout cardSource;
    private LinearLayout cardTarget;
    private TextView btnChannelRoot;
    private TextView btnChannelShizuku;
    private TextView tvChannelHint;
    private TextView btnSourceApp;
    private TextView btnSourceFile;
    private LinearLayout cardFile;
    private TextView tvFileName;
    private TextView tvFileHint;
    private String sourceMode = "app"; // "app" or "file"
    private String fileUri = "";
    private String fileName = "";
    private static final int REQ_PICK_AUDIO = 1234;
    private static final int REQ_BATTERY = 2345;

    private static final int REQ_SHIZUKU = 4096;
    private String channel = AudioBridgeService.MODE_ROOT;
    private boolean rootChecking = true;
    private boolean rootOk = false;
    private String rootInfo = "";
    private boolean pendingStartAfterGrant = false;
    private boolean pendingStartAfterMicGrant = false;
    private boolean pendingStartAfterBattery = false;
    private boolean shizukuListenersAdded = false;

    private final Shizuku.OnBinderReceivedListener binderReceivedListener = new Shizuku.OnBinderReceivedListener() {
        @Override
        public void onBinderReceived() {
            runOnUiThread(new Runnable() {
                @Override
                public void run() { refreshChannelStatus(); }
            });
        }
    };
    private final Shizuku.OnBinderDeadListener binderDeadListener = new Shizuku.OnBinderDeadListener() {
        @Override
        public void onBinderDead() {
            runOnUiThread(new Runnable() {
                @Override
                public void run() { refreshChannelStatus(); }
            });
        }
    };
    private final Shizuku.OnRequestPermissionResultListener permissionResultListener =
            new Shizuku.OnRequestPermissionResultListener() {
        @Override
        public void onRequestPermissionResult(int requestCode, int grantResult) {
            if (requestCode != REQ_SHIZUKU) return;
            final boolean granted = grantResult == PackageManager.PERMISSION_GRANTED;
            runOnUiThread(new Runnable() {
                @Override
                public void run() {
                    refreshChannelStatus();
                    if (granted && pendingStartAfterGrant && AudioBridgeService.MODE_SHIZUKU.equals(channel)) {
                        pendingStartAfterGrant = false;
                        onStartButton();
                    } else if (!granted) {
                        pendingStartAfterGrant = false;
                        Toast.makeText(MainActivity.this, "未授予 Shizuku 权限，无法使用 ADB 通道", Toast.LENGTH_LONG).show();
                    }
                }
            });
        }
    };

    private String currentState = AudioBridgeService.STATE_IDLE;
    private String currentText = "未启动";
    private boolean receiverRegistered = false;

    private final BroadcastReceiver stateReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            if (intent == null) return;
            String state = intent.getStringExtra(AudioBridgeService.EXTRA_STATE);
            String text = intent.getStringExtra(AudioBridgeService.EXTRA_TEXT);
            if (state != null) {
                currentState = state;
                currentText = text == null ? "" : text;
                applyState();
            }
        }
    };

    private static final class AppEntry {
        final String label;
        final String pkg;
        final int uid;
        Drawable icon;
        final boolean system;

        AppEntry(String label, String pkg, int uid, Drawable icon, boolean system) {
            this.label = label;
            this.pkg = pkg;
            this.uid = uid;
            this.icon = icon;
            this.system = system;
        }
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        getWindow().setStatusBarColor(COLOR_BG);
        getWindow().setNavigationBarColor(COLOR_BG);
        prefs = getSharedPreferences("bridge", MODE_PRIVATE);
        sourcePkg = prefs.getString("source_pkg", "");
        sourceLabel = prefs.getString("source_label", "");
        sourceUid = prefs.getInt("source_uid", -1);
        targetPkg = prefs.getString("target_pkg", "");
        targetLabel = prefs.getString("target_label", "");
        targetUid = prefs.getInt("target_uid", -1);
        channel = prefs.getString("channel", AudioBridgeService.MODE_ROOT);
        if (!AudioBridgeService.MODE_SHIZUKU.equals(channel)) channel = AudioBridgeService.MODE_ROOT;
        sourceMode = prefs.getString("source_mode", "app");
        if (!"file".equals(sourceMode)) sourceMode = "app";
        fileUri = prefs.getString("file_uri", "");
        fileName = prefs.getString("file_name", "");

        setContentView(buildUi());
        refreshSelectionInfo();
        updateSelectionViews();
        refreshChannelViews();
        refreshChannelStatus();
        updateSourceModeViews();
        addShizukuListeners();
        loadApps(null);
        checkRoot();
    }

    @Override
    protected void onDestroy() {
        removeShizukuListeners();
        super.onDestroy();
    }

    private void addShizukuListeners() {
        if (shizukuListenersAdded) return;
        try {
            Shizuku.addBinderReceivedListenerSticky(binderReceivedListener);
            Shizuku.addBinderDeadListener(binderDeadListener);
            Shizuku.addRequestPermissionResultListener(permissionResultListener);
            shizukuListenersAdded = true;
        } catch (Throwable ignored) { }
    }

    private void removeShizukuListeners() {
        if (!shizukuListenersAdded) return;
        try { Shizuku.removeBinderReceivedListener(binderReceivedListener); } catch (Throwable ignored) { }
        try { Shizuku.removeBinderDeadListener(binderDeadListener); } catch (Throwable ignored) { }
        try { Shizuku.removeRequestPermissionResultListener(permissionResultListener); } catch (Throwable ignored) { }
        shizukuListenersAdded = false;
    }

    @Override
    protected void onStart() {
        super.onStart();
        if (!receiverRegistered) {
            IntentFilter f = new IntentFilter(AudioBridgeService.ACTION_STATE);
            if (Build.VERSION.SDK_INT >= 33) {
                registerReceiver(stateReceiver, f, Context.RECEIVER_NOT_EXPORTED);
            } else {
                registerReceiver(stateReceiver, f);
            }
            receiverRegistered = true;
        }
        currentState = AudioBridgeService.lastState;
        currentText = AudioBridgeService.lastText;
        refreshSelectionInfo();
        updateSelectionViews();
        refreshChannelViews();
        refreshChannelStatus();
        updateSourceModeViews();
        applyState();
    }

    @Override
    protected void onStop() {
        super.onStop();
        if (receiverRegistered) {
            try { unregisterReceiver(stateReceiver); } catch (Throwable ignored) { }
            receiverRegistered = false;
        }
    }

    private int dp(float v) {
        return (int) (v * getResources().getDisplayMetrics().density + 0.5f);
    }

    private GradientDrawable rounded(int fill, float radiusDp) {
        GradientDrawable g = new GradientDrawable();
        g.setShape(GradientDrawable.RECTANGLE);
        g.setColor(fill);
        g.setCornerRadius(dp(radiusDp));
        return g;
    }

    private GradientDrawable roundedStroke(int fill, float radiusDp, int strokeColor, float strokeDp) {
        GradientDrawable g = rounded(fill, radiusDp);
        g.setStroke(Math.max(1, dp(strokeDp)), strokeColor);
        return g;
    }

    private TextView makeText(String s, float sp, int color, boolean bold) {
        TextView tv = new TextView(this);
        tv.setText(s);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, sp);
        tv.setTextColor(color);
        if (bold) tv.setTypeface(Typeface.create("sans-serif", Typeface.BOLD));
        tv.setIncludeFontPadding(false);
        return tv;
    }

    private LinearLayout makeCard() {
        LinearLayout c = new LinearLayout(this);
        c.setOrientation(LinearLayout.VERTICAL);
        c.setPadding(dp(18), dp(16), dp(18), dp(16));
        c.setBackground(roundedStroke(COLOR_CARD, 18, COLOR_STROKE, 1));
        c.setElevation(dp(1.5f));
        return c;
    }

    private View buildUi() {
        ScrollView scroll = new ScrollView(this);
        scroll.setBackgroundColor(COLOR_BG);
        scroll.setFillViewport(true);
        scroll.setFitsSystemWindows(true);

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(dp(18), dp(14), dp(18), dp(28));
        scroll.addView(root, new ScrollView.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        // Header
        LinearLayout header = new LinearLayout(this);
        header.setOrientation(LinearLayout.HORIZONTAL);
        header.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout.LayoutParams headerLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        headerLp.bottomMargin = dp(16);

        TextView logo = makeText("声", 22, Color.WHITE, true);
        logo.setGravity(Gravity.CENTER);
        logo.setBackground(rounded(COLOR_PRIMARY, 14));
        header.addView(logo, new LinearLayout.LayoutParams(dp(46), dp(46)));

        LinearLayout titles = new LinearLayout(this);
        titles.setOrientation(LinearLayout.VERTICAL);
        LinearLayout.LayoutParams titlesLp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1);
        titlesLp.leftMargin = dp(12);
        TextView title = makeText("应用声转麦克风", 22, COLOR_TEXT, true);
        titles.addView(title);
        TextView sub = makeText("把 A 应用正在播放的声音，实时送进 B 应用的麦克风", 12, COLOR_SECONDARY, false);
        LinearLayout.LayoutParams subLp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        subLp.topMargin = dp(4);
        titles.addView(sub, subLp);
        header.addView(titles, titlesLp);
        root.addView(header, headerLp);

        // Status card
        LinearLayout statusCard = makeCard();
        LinearLayout statusRow = new LinearLayout(this);
        statusRow.setOrientation(LinearLayout.HORIZONTAL);
        statusRow.setGravity(Gravity.CENTER_VERTICAL);
        statusDot = new View(this);
        statusDot.setBackground(rounded(COLOR_MUTED, 20));
        LinearLayout.LayoutParams dotLp = new LinearLayout.LayoutParams(dp(10), dp(10));
        dotLp.rightMargin = dp(8);
        statusRow.addView(statusDot, dotLp);
        tvStatusTitle = makeText("待机中", 15, COLOR_TEXT, true);
        statusRow.addView(tvStatusTitle, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        tvRoot = makeText("Root：检测中…", 12, COLOR_MUTED, false);
        statusRow.addView(tvRoot);
        statusCard.addView(statusRow);
        tvStatusDetail = makeText("选择好「声音来源」和「接收应用」后，点击下方按钮开始。", 12.5f, COLOR_SECONDARY, false);
        tvStatusDetail.setLineSpacing(0, 1.15f);
        LinearLayout.LayoutParams detailLp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        detailLp.topMargin = dp(9);
        statusCard.addView(tvStatusDetail, detailLp);
        LinearLayout.LayoutParams statusCardLp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        statusCardLp.bottomMargin = dp(12);
        root.addView(statusCard, statusCardLp);

        // Execution channel card
        LinearLayout channelCard = makeCard();
        TextView channelCap = makeText("执行通道", 12, COLOR_SECONDARY, true);
        channelCard.addView(channelCap);
        LinearLayout segRow = new LinearLayout(this);
        segRow.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams segLp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        segLp.topMargin = dp(9);
        LinearLayout.LayoutParams halfLp1 = new LinearLayout.LayoutParams(0, dp(40), 1);
        halfLp1.rightMargin = dp(5);
        btnChannelRoot = makeText("Root", 14, COLOR_PRIMARY, true);
        btnChannelRoot.setGravity(Gravity.CENTER);
        btnChannelRoot.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) { selectChannel(AudioBridgeService.MODE_ROOT); }
        });
        segRow.addView(btnChannelRoot, halfLp1);
        LinearLayout.LayoutParams halfLp2 = new LinearLayout.LayoutParams(0, dp(40), 1);
        halfLp2.leftMargin = dp(5);
        btnChannelShizuku = makeText("Shizuku（ADB）", 14, COLOR_SECONDARY, true);
        btnChannelShizuku.setGravity(Gravity.CENTER);
        btnChannelShizuku.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) { selectChannel(AudioBridgeService.MODE_SHIZUKU); }
        });
        segRow.addView(btnChannelShizuku, halfLp2);
        channelCard.addView(segRow, segLp);
        tvChannelHint = makeText("", 11.5f, COLOR_MUTED, false);
        tvChannelHint.setLineSpacing(0, 1.15f);
        LinearLayout.LayoutParams chHintLp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        chHintLp.topMargin = dp(8);
        channelCard.addView(tvChannelHint, chHintLp);
        LinearLayout.LayoutParams channelCardLp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        channelCardLp.bottomMargin = dp(12);
        root.addView(channelCard, channelCardLp);

        // Source type selector card
        LinearLayout sourceTypeCard = makeCard();
        TextView stCap = makeText("音频来源类型", 12, COLOR_SECONDARY, true);
        sourceTypeCard.addView(stCap);
        LinearLayout stSeg = new LinearLayout(this);
        stSeg.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams stSegLp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        stSegLp.topMargin = dp(9);
        LinearLayout.LayoutParams stLp1 = new LinearLayout.LayoutParams(0, dp(40), 1);
        stLp1.rightMargin = dp(5);
        btnSourceApp = makeText("应用播放声音", 14, COLOR_PRIMARY, true);
        btnSourceApp.setGravity(Gravity.CENTER);
        btnSourceApp.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) { selectSourceMode("app"); }
        });
        stSeg.addView(btnSourceApp, stLp1);
        LinearLayout.LayoutParams stLp2 = new LinearLayout.LayoutParams(0, dp(40), 1);
        stLp2.leftMargin = dp(5);
        btnSourceFile = makeText("本地音频文件", 14, COLOR_SECONDARY, true);
        btnSourceFile.setGravity(Gravity.CENTER);
        btnSourceFile.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) { selectSourceMode("file"); }
        });
        stSeg.addView(btnSourceFile, stLp2);
        sourceTypeCard.addView(stSeg, stSegLp);
        LinearLayout.LayoutParams sourceTypeCardLp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        sourceTypeCardLp.bottomMargin = dp(12);
        root.addView(sourceTypeCard, sourceTypeCardLp);

        // Source app card
        cardSource = makeCard();
        TextView srcCap = makeText("声音来源 App · 正在播放声音", 12, COLOR_SECONDARY, true);
        cardSource.addView(srcCap);
        tvSourceValue = makeText("未选择应用", 17, COLOR_TEXT, true);
        LinearLayout.LayoutParams srcValLp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        srcValLp.topMargin = dp(7);
        cardSource.addView(tvSourceValue, srcValLp);
        tvSourcePkg = makeText("点此选择（例如音乐 App、QQ、抖音等）", 11.5f, COLOR_MUTED, false);
        LinearLayout.LayoutParams pkgLp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        pkgLp.topMargin = dp(4);
        cardSource.addView(tvSourcePkg, pkgLp);
        cardSource.addView(buildCardActions(true));
        cardSource.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                if (isBusy()) {
                    tipBusy();
                    return;
                }
                showAppPicker(true);
            }
        });
        LinearLayout.LayoutParams cardLp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        cardLp.bottomMargin = dp(12);
        root.addView(cardSource, cardLp);

        // Local audio file card
        cardFile = makeCard();
        TextView fileCap = makeText("本地音频文件 · 开始后从头循环送入麦克风", 12, COLOR_SECONDARY, true);
        cardFile.addView(fileCap);
        tvFileName = makeText("未选择音频文件", 17, COLOR_TEXT, true);
        LinearLayout.LayoutParams fnLp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        fnLp.topMargin = dp(7);
        cardFile.addView(tvFileName, fnLp);
        tvFileHint = makeText("点此选择已下载的歌曲（mp3 / m4a / flac / wav / ogg 等）", 11.5f, COLOR_MUTED, false);
        LinearLayout.LayoutParams fhLp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        fhLp.topMargin = dp(4);
        cardFile.addView(tvFileHint, fhLp);
        LinearLayout fileActions = new LinearLayout(this);
        fileActions.setOrientation(LinearLayout.HORIZONTAL);
        fileActions.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout.LayoutParams faLp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        faLp.topMargin = dp(12);
        TextView pickFile = makeText("选择音频文件", 12.5f, COLOR_PRIMARY, true);
        pickFile.setGravity(Gravity.CENTER);
        pickFile.setPadding(dp(14), dp(7), dp(14), dp(7));
        pickFile.setBackground(rounded(COLOR_PRIMARY_SOFT, 18));
        pickFile.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) { pickAudioFile(); }
        });
        fileActions.addView(pickFile);
        TextView clearFile = makeText("清除", 12.5f, COLOR_SECONDARY, true);
        clearFile.setGravity(Gravity.CENTER);
        clearFile.setPadding(dp(14), dp(7), dp(14), dp(7));
        clearFile.setBackground(roundedStroke(Color.TRANSPARENT, 18, COLOR_STROKE, 1));
        LinearLayout.LayoutParams cfLp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        cfLp.leftMargin = dp(8);
        clearFile.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                if (isBusy()) { tipBusy(); return; }
                fileUri = ""; fileName = "";
                prefs.edit().remove("file_uri").remove("file_name").apply();
                updateSelectionViews();
            }
        });
        fileActions.addView(clearFile, cfLp);
        cardFile.addView(fileActions, faLp);
        cardFile.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) { pickAudioFile(); }
        });
        LinearLayout.LayoutParams fileCardLp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        fileCardLp.bottomMargin = dp(12);
        root.addView(cardFile, fileCardLp);

        // Target app card
        cardTarget = makeCard();
        TextView dstCap = makeText("接收应用 · 使用麦克风录音（例如抖音、QQ）", 12, COLOR_SECONDARY, true);
        cardTarget.addView(dstCap);
        tvTargetValue = makeText("未选择应用", 17, COLOR_TEXT, true);
        LinearLayout.LayoutParams dstValLp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        dstValLp.topMargin = dp(7);
        cardTarget.addView(tvTargetValue, dstValLp);
        tvTargetPkg = makeText("点此选择", 11.5f, COLOR_MUTED, false);
        LinearLayout.LayoutParams dstPkgLp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        dstPkgLp.topMargin = dp(4);
        cardTarget.addView(tvTargetPkg, dstPkgLp);
        cardTarget.addView(buildCardActions(false));
        cardTarget.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                if (isBusy()) {
                    tipBusy();
                    return;
                }
                showAppPicker(false);
            }
        });
        LinearLayout.LayoutParams targetCardLp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        targetCardLp.bottomMargin = dp(18);
        root.addView(cardTarget, targetCardLp);

        // Start button
        btnStart = makeText("开始替换", 17, Color.WHITE, true);
        btnStart.setGravity(Gravity.CENTER);
        btnStart.setBackground(rounded(COLOR_PRIMARY, 16));
        btnStart.setElevation(dp(2));
        btnStart.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                onStartButton();
            }
        });
        LinearLayout.LayoutParams startLp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(54));
        startLp.bottomMargin = dp(12);
        root.addView(btnStart, startLp);

        // Usage card
        LinearLayout helpCard = makeCard();
        TextView helpTitle = makeText("使用步骤", 14, COLOR_TEXT, true);
        helpCard.addView(helpTitle);
        helpCard.addView(makeHelpLine("1", "选择来源：用「应用播放声音」时先在来源 App 播放音乐并保持播放；用「本地音频文件」时点选已下载的歌曲，开始后会从头循环送入麦克风。"));
        helpCard.addView(makeHelpLine("2", "点击「开始替换」：Root 通道会弹 Root 授权；Shizuku 通道会申请 Shizuku 权限（需先启动 Shizuku 服务）。"));
        helpCard.addView(makeHelpLine("3", "切到「接收应用」，按住说话录音，录完点停止即可。"));
        TextView helpNote = makeText("说明：采集或文件解码与注入都由系统 AudioPolicy 完成，不需要 LSPosed；Root 通道以 root 身份运行，Shizuku（ADB）通道以 Shell/ADB 身份运行同一套方案。文件替换支持常见音频（mp3 / m4a / flac / wav / ogg 等）；加密格式（如 qmc、mflac）需先转成普通音频。文件模式会监听目标应用是否开始录音，检测到后约 0.1 秒即从歌曲开头送入（文件会提前预解码，减少等待）；每次录音只完整播放一遍，播完后会弹提示并震动提醒可以松开录音，下次录音重新从头播放；若后台被系统清理，请给本应用允许自启动和后台高耗电。", 11.5f, COLOR_SECONDARY, false);
        helpNote.setLineSpacing(0, 1.2f);
        LinearLayout.LayoutParams noteLp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        noteLp.topMargin = dp(10);
        helpCard.addView(helpNote, noteLp);
        TextView keepAliveBtn = makeText("🔋 后台保活设置（点此允许忽略电池优化）", 12.5f, COLOR_PRIMARY, true);
        keepAliveBtn.setPadding(dp(10), dp(9), dp(10), dp(9));
        keepAliveBtn.setBackground(roundedStroke(COLOR_PRIMARY_SOFT, 10, COLOR_STROKE, 1));
        keepAliveBtn.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                requestIgnoreBatteryOptimization(false);
            }
        });
        LinearLayout.LayoutParams kaLp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        kaLp.topMargin = dp(10);
        helpCard.addView(keepAliveBtn, kaLp);
        TextView keepAliveTip = makeText("vivo / iQOO 还需要在 系统设置 → 电池 → 后台耗电管理 里把本应用设为「允许后台高耗电」，并在 设置 → 应用与权限 → 权限管理 → 自启动 里开启本应用；最近任务里可以把本应用卡片下拉锁定。", 11f, COLOR_SECONDARY, false);
        keepAliveTip.setLineSpacing(0, 1.15f);
        LinearLayout.LayoutParams katLp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        katLp.topMargin = dp(6);
        helpCard.addView(keepAliveTip, katLp);
        TextView diagBtn = makeText("📄 查看上次注入诊断日志（排错用）", 12.5f, COLOR_PRIMARY, true);
        diagBtn.setPadding(dp(10), dp(9), dp(10), dp(9));
        diagBtn.setBackground(roundedStroke(COLOR_PRIMARY_SOFT, 10, COLOR_STROKE, 1));
        diagBtn.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                String log = AudioBridgeService.readLastInjectLog();
                if (log == null || log.length() == 0) log = "暂无日志。请先以 Root 模式开始一次文件替换（Shell 模式受系统目录权限限制，不在此落盘）。";
                TextView tv = new TextView(MainActivity.this);
                tv.setText(log);
                tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f);
                tv.setTextColor(COLOR_TEXT);
                tv.setTypeface(Typeface.MONOSPACE);
                tv.setTextIsSelectable(true);
                tv.setPadding(dp(16), dp(12), dp(16), dp(12));
                ScrollView sv = new ScrollView(MainActivity.this);
                sv.addView(tv);
                new AlertDialog.Builder(MainActivity.this)
                        .setTitle("上次注入诊断日志")
                        .setView(sv)
                        .setPositiveButton("关闭", null)
                        .show();
            }
        });
        LinearLayout.LayoutParams dbLp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        dbLp.topMargin = dp(10);
        helpCard.addView(diagBtn, dbLp);
        LinearLayout.LayoutParams helpLp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        helpLp.bottomMargin = dp(12);
        root.addView(helpCard, helpLp);

        // About card
        LinearLayout aboutCard = new LinearLayout(this);
        aboutCard.setOrientation(LinearLayout.VERTICAL);
        aboutCard.setPadding(dp(16), dp(14), dp(16), dp(14));
        aboutCard.setBackground(roundedStroke(0xFFFAFCFA, 14, COLOR_STROKE, 1));
        TextView aboutTitle = makeText("开源说明与提示", 12.5f, COLOR_SECONDARY, true);
        aboutCard.addView(aboutTitle);
        TextView about = makeText("Root 注入架构借鉴开源项目 GlassMic（GPL-3.0，github.com/lm060719/io.mo.glassmic）：由高权限 app_process 进程注册系统 AudioPolicy 完成「应用播放回环采集」和「按 UID 注入录音通道」，本应用在其基础上改为双应用直连的简化实现，并支持 Root 与 Shizuku（ADB）两种执行通道，按 GPL-3.0 发布。\n若部分 App 录音走硬件加密或私有权限，可能无法生效；建议先在不重要的会话里测试。", 11.5f, COLOR_SECONDARY, false);
        about.setLineSpacing(0, 1.2f);
        LinearLayout.LayoutParams aboutLp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        aboutLp.topMargin = dp(6);
        aboutCard.addView(about, aboutLp);
        root.addView(aboutCard, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        return scroll;
    }

    private View makeHelpLine(String number, String text) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams rowLp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        rowLp.topMargin = dp(9);
        row.setLayoutParams(rowLp);

        TextView num = makeText(number, 11.5f, COLOR_PRIMARY, true);
        num.setGravity(Gravity.CENTER);
        num.setBackground(rounded(COLOR_PRIMARY_SOFT, 10));
        row.addView(num, new LinearLayout.LayoutParams(dp(22), dp(22)));

        TextView tv = makeText(text, 12.5f, COLOR_SECONDARY, false);
        tv.setLineSpacing(0, 1.15f);
        LinearLayout.LayoutParams tvLp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1);
        tvLp.leftMargin = dp(10);
        row.addView(tv, tvLp);
        return row;
    }

    private LinearLayout buildCardActions(final boolean isSource) {
        LinearLayout actions = new LinearLayout(this);
        actions.setOrientation(LinearLayout.HORIZONTAL);
        actions.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout.LayoutParams actionsLp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        actionsLp.topMargin = dp(12);

        TextView pick = makeText("更换应用", 12.5f, COLOR_PRIMARY, true);
        pick.setGravity(Gravity.CENTER);
        pick.setPadding(dp(14), dp(7), dp(14), dp(7));
        pick.setBackground(rounded(COLOR_PRIMARY_SOFT, 18));
        pick.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                if (isBusy()) { tipBusy(); return; }
                showAppPicker(isSource);
            }
        });
        actions.addView(pick);

        TextView open = makeText("打开应用", 12.5f, COLOR_SECONDARY, true);
        open.setGravity(Gravity.CENTER);
        open.setPadding(dp(14), dp(7), dp(14), dp(7));
        open.setBackground(roundedStroke(Color.TRANSPARENT, 18, COLOR_STROKE, 1));
        LinearLayout.LayoutParams openLp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        openLp.leftMargin = dp(8);
        open.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                String pkg = isSource ? sourcePkg : targetPkg;
                String label = isSource ? sourceLabel : targetLabel;
                openApp(pkg, label);
            }
        });
        actions.addView(open, openLp);
        return actions;
    }

    private void openApp(String pkg, String label) {
        if (pkg == null || pkg.length() == 0) {
            Toast.makeText(this, "请先选择应用", Toast.LENGTH_SHORT).show();
            return;
        }
        Intent i = getPackageManager().getLaunchIntentForPackage(pkg);
        if (i == null) {
            Toast.makeText(this, "无法打开 " + label + "（没有启动入口）", Toast.LENGTH_SHORT).show();
            return;
        }
        i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        try {
            startActivity(i);
        } catch (Throwable t) {
            Toast.makeText(this, "打开失败：" + t.getMessage(), Toast.LENGTH_SHORT).show();
        }
    }

    private boolean isBusy() {
        return AudioBridgeService.STATE_RUNNING.equals(currentState)
                || AudioBridgeService.STATE_STARTING.equals(currentState);
    }

    private void tipBusy() {
        Toast.makeText(this, "正在运行中，请先停止替换再更换应用", Toast.LENGTH_SHORT).show();
    }

    private void refreshSelectionInfo() {
        PackageManager pm = getPackageManager();
        if (sourcePkg.length() > 0) {
            try {
                ApplicationInfo ai = pm.getApplicationInfo(sourcePkg, 0);
                sourceUid = ai.uid;
                sourceLabel = pm.getApplicationLabel(ai).toString();
            } catch (Throwable t) {
                sourcePkg = ""; sourceLabel = ""; sourceUid = -1;
            }
        }
        if (targetPkg.length() > 0) {
            try {
                ApplicationInfo ai = pm.getApplicationInfo(targetPkg, 0);
                targetUid = ai.uid;
                targetLabel = pm.getApplicationLabel(ai).toString();
            } catch (Throwable t) {
                targetPkg = ""; targetLabel = ""; targetUid = -1;
            }
        }
        if ("file".equals(sourceMode)) {
            AudioBridgeService.setDisplayLabels(fileUri, fileName, targetPkg, targetLabel);
        } else {
            AudioBridgeService.setDisplayLabels(sourcePkg, sourceLabel, targetPkg, targetLabel);
        }
    }

    private void updateSelectionViews() {
        if (tvSourceValue == null) return;
        tvSourceValue.setText(sourcePkg.length() > 0 ? sourceLabel : "未选择应用");
        tvSourceValue.setTextColor(sourcePkg.length() > 0 ? COLOR_TEXT : COLOR_MUTED);
        tvSourcePkg.setText(sourcePkg.length() > 0 ? sourcePkg : "点此选择（例如音乐 App、QQ、抖音等）");

        tvTargetValue.setText(targetPkg.length() > 0 ? targetLabel : "未选择应用");
        tvTargetValue.setTextColor(targetPkg.length() > 0 ? COLOR_TEXT : COLOR_MUTED);
        tvTargetPkg.setText(targetPkg.length() > 0 ? targetPkg : "点此选择");

        if (tvFileName != null) {
            boolean hasFile = fileUri.length() > 0;
            tvFileName.setText(hasFile ? fileName : "未选择音频文件");
            tvFileName.setTextColor(hasFile ? COLOR_TEXT : COLOR_MUTED);
            tvFileHint.setText(hasFile
                    ? "点击可重新选择；开始后会从头循环播放该音频"
                    : "点此选择已下载的歌曲（mp3 / m4a / flac / wav / ogg 等）");
        }
        updateSourceModeViews();
    }

    private void selectSourceMode(String mode) {
        if (isBusy()) { tipBusy(); return; }
        if (!mode.equals(sourceMode)) {
            sourceMode = mode;
            prefs.edit().putString("source_mode", sourceMode).apply();
        }
        updateSourceModeViews();
        refreshSelectionInfo();
    }

    private void updateSourceModeViews() {
        if (btnSourceApp == null) return;
        boolean file = "file".equals(sourceMode);
        btnSourceApp.setBackground(!file ? rounded(COLOR_PRIMARY_SOFT, 22) : roundedStroke(Color.TRANSPARENT, 22, COLOR_STROKE, 1));
        btnSourceApp.setTextColor(!file ? COLOR_PRIMARY : COLOR_SECONDARY);
        btnSourceFile.setBackground(file ? rounded(COLOR_PRIMARY_SOFT, 22) : roundedStroke(Color.TRANSPARENT, 22, COLOR_STROKE, 1));
        btnSourceFile.setTextColor(file ? COLOR_PRIMARY : COLOR_SECONDARY);
        if (cardSource != null) cardSource.setVisibility(file ? View.GONE : View.VISIBLE);
        if (cardFile != null) cardFile.setVisibility(file ? View.VISIBLE : View.GONE);
    }

    private void pickAudioFile() {
        if (isBusy()) { tipBusy(); return; }
        try {
            Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT);
            i.addCategory(Intent.CATEGORY_OPENABLE);
            i.setType("audio/*");
            i.putExtra(Intent.EXTRA_MIME_TYPES, new String[]{
                    "audio/*", "audio/mpeg", "audio/mp4", "audio/flac", "audio/x-flac",
                    "audio/wav", "audio/x-wav", "audio/ogg", "audio/aac", "application/ogg"
            });
            i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION);
            startActivityForResult(i, REQ_PICK_AUDIO);
        } catch (Throwable t) {
            Toast.makeText(this, "无法打开文件选择器：" + t.getMessage(), Toast.LENGTH_LONG).show();
        }
    }

    private String queryDisplayName(Uri uri) {
        Cursor c = null;
        try {
            c = getContentResolver().query(uri, new String[]{OpenableColumns.DISPLAY_NAME}, null, null, null);
            if (c != null && c.moveToFirst()) {
                int idx = c.getColumnIndex(OpenableColumns.DISPLAY_NAME);
                if (idx >= 0) {
                    String n = c.getString(idx);
                    if (n != null && n.trim().length() > 0) return n;
                }
            }
        } catch (Throwable ignored) { } finally {
            if (c != null) try { c.close(); } catch (Throwable ignored) { }
        }
        String last = uri.getLastPathSegment();
        return last == null ? "音频文件" : last;
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode == 98) {
            boolean granted = grantResults != null && grantResults.length > 0
                    && grantResults[0] == PackageManager.PERMISSION_GRANTED;
            boolean again = pendingStartAfterMicGrant;
            pendingStartAfterMicGrant = false;
            if (again) {
                if (granted) {
                    onStartButton();
                } else {
                    Toast.makeText(this, "未授予录音权限：文件模式需要它来检测目标应用何时开始录音", Toast.LENGTH_LONG).show();
                }
            }
        }
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode == REQ_BATTERY) {
            boolean again = pendingStartAfterBattery;
            pendingStartAfterBattery = false;
            if (!isIgnoringBatteryOpt()) {
                Toast.makeText(this, "尚未允许后台运行：请务必在 vivo/iQOO 的 设置→电池→后台耗电管理 中允许本应用后台高耗电，并开启自启动", Toast.LENGTH_LONG).show();
            }
            if (again) onStartButton();
            return;
        }
        if (requestCode == REQ_PICK_AUDIO && resultCode == RESULT_OK && data != null && data.getData() != null) {
            Uri uri = data.getData();
            try {
                getContentResolver().takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION);
            } catch (Throwable ignored) { }
            String name = queryDisplayName(uri);
            fileUri = uri.toString();
            fileName = name;
            prefs.edit().putString("file_uri", fileUri).putString("file_name", fileName).apply();
            refreshSelectionInfo();
            updateSelectionViews();
        }
    }

    private void applyState() {
        if (tvStatusTitle == null) return;
        String title;
        String detail;
        int dotColor;
        switch (currentState) {
            case AudioBridgeService.STATE_RUNNING:
                title = "运行中";
                detail = (currentText.length() > 0 ? currentText : "音频通道已建立")
                        + "\n现在可以切到「" + (targetLabel.length() > 0 ? targetLabel : "接收应用")
                        + "」按住说话录音。";
                dotColor = COLOR_PRIMARY;
                break;
            case AudioBridgeService.STATE_STARTING:
                title = "正在启动…";
                detail = currentText.length() > 0 ? currentText
                        : (AudioBridgeService.MODE_SHIZUKU.equals(channel)
                        ? "正在启动 Shizuku 音频通道，如弹出授权请求请点允许。"
                        : "正在启动 Root 音频通道，如弹出 Root 授权请点允许。");
                dotColor = COLOR_WARN;
                break;
            case AudioBridgeService.STATE_ERROR:
                title = "未能启动";
                detail = currentText.length() > 0 ? currentText
                        : (AudioBridgeService.MODE_SHIZUKU.equals(channel)
                        ? "请检查 Shizuku 是否在运行并已授权本应用，或切回 Root 通道。"
                        : "请检查 Root 授权后再试。");
                dotColor = COLOR_DANGER;
                break;
            case AudioBridgeService.STATE_IDLE:
            default:
                title = "待机中";
                detail = "选择好「声音来源」和「接收应用」后，点击下方按钮开始。";
                dotColor = COLOR_MUTED;
                break;
        }
        tvStatusTitle.setText(title);
        tvStatusDetail.setText(detail);
        tvStatusDetail.setTextColor(AudioBridgeService.STATE_ERROR.equals(currentState) ? COLOR_DANGER : COLOR_SECONDARY);
        statusDot.setBackground(rounded(dotColor, 20));

        boolean busy = isBusy();
        if (AudioBridgeService.STATE_RUNNING.equals(currentState)) {
            btnStart.setText("停止替换");
            btnStart.setBackground(rounded(COLOR_DANGER, 16));
        } else if (AudioBridgeService.STATE_STARTING.equals(currentState)) {
            btnStart.setText("取消启动");
            btnStart.setBackground(rounded(0xFF9A6A1F, 16));
        } else {
            btnStart.setText("开始替换");
            btnStart.setBackground(rounded(COLOR_PRIMARY, 16));
        }
        cardSource.setAlpha(busy ? 0.65f : 1f);
        cardTarget.setAlpha(busy ? 0.65f : 1f);
    }

    private boolean isIgnoringBatteryOpt() {
        try {
            PowerManager pm = (PowerManager) getSystemService(Context.POWER_SERVICE);
            return pm != null && pm.isIgnoringBatteryOptimizations(getPackageName());
        } catch (Throwable t) {
            return true;
        }
    }

    private void requestIgnoreBatteryOptimization(boolean continueStart) {
        pendingStartAfterBattery = continueStart;
        try {
            Intent i = new Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                    Uri.parse("package:" + getPackageName()));
            startActivityForResult(i, REQ_BATTERY);
        } catch (Throwable t) {
            pendingStartAfterBattery = false;
            try {
                startActivityForResult(new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                        Uri.parse("package:" + getPackageName())), REQ_BATTERY);
            } catch (Throwable t2) {
                Toast.makeText(this, "无法打开电池优化设置，请手动在系统设置中允许本应用后台运行", Toast.LENGTH_LONG).show();
            }
        }
    }

    private void onStartButton() {
        String st = AudioBridgeService.lastState;
        if (AudioBridgeService.STATE_RUNNING.equals(st) || AudioBridgeService.STATE_STARTING.equals(st)) {
            Intent stop = new Intent(this, AudioBridgeService.class).setAction(AudioBridgeService.ACTION_STOP);
            try {
                startService(stop);
            } catch (Throwable t) {
                Toast.makeText(this, "停止失败：" + t.getMessage(), Toast.LENGTH_SHORT).show();
            }
            currentState = AudioBridgeService.STATE_IDLE;
            currentText = "已停止";
            applyState();
            return;
        }
        refreshSelectionInfo();
        updateSelectionViews();
        final boolean fileMode = "file".equals(sourceMode);
        if (fileMode) {
            if (fileUri.length() == 0) {
                Toast.makeText(this, "请先选择要替换的音频文件", Toast.LENGTH_SHORT).show();
                return;
            }
        } else {
            if (sourcePkg.length() == 0) {
                Toast.makeText(this, "请先选择「声音来源」应用", Toast.LENGTH_SHORT).show();
                return;
            }
        }
        if (targetPkg.length() == 0) {
            Toast.makeText(this, "请先选择「接收应用」", Toast.LENGTH_SHORT).show();
            return;
        }
        if (fileMode) {
            if (targetUid % 100000 < 10000) {
                Toast.makeText(this, "不支持系统应用，请选择普通已安装应用作为接收应用", Toast.LENGTH_SHORT).show();
                return;
            }
        } else {
            if (sourceUid % 100000 < 10000 || targetUid % 100000 < 10000) {
                Toast.makeText(this, "不支持系统应用，请选择普通已安装应用", Toast.LENGTH_SHORT).show();
                return;
            }
            if (sourcePkg.equals(targetPkg)) {
                Toast.makeText(this, "提示：来源与接收是同一个应用，将边播放边注入它的麦克风", Toast.LENGTH_LONG).show();
            }
        }
        if (AudioBridgeService.MODE_SHIZUKU.equals(channel)) {
            if (!Shizuku.pingBinder()) {
                Toast.makeText(this, "Shizuku 服务未运行，请先启动 Shizuku（无线调试或 ADB）", Toast.LENGTH_LONG).show();
                refreshChannelStatus();
                return;
            }
            int selfPerm;
            try {
                selfPerm = Shizuku.checkSelfPermission();
            } catch (Throwable t) {
                Toast.makeText(this, "读取 Shizuku 授权状态失败：" + t.getMessage(), Toast.LENGTH_LONG).show();
                return;
            }
            if (selfPerm != PackageManager.PERMISSION_GRANTED) {
                pendingStartAfterGrant = true;
                try {
                    Shizuku.requestPermission(REQ_SHIZUKU);
                    Toast.makeText(this, "请在弹窗中允许本应用使用 Shizuku", Toast.LENGTH_SHORT).show();
                } catch (Throwable t) {
                    pendingStartAfterGrant = false;
                    Toast.makeText(this, "请求 Shizuku 授权失败：" + t.getMessage(), Toast.LENGTH_LONG).show();
                }
                return;
            }
            // 不在客户端预检 checkRemotePermission：Stellar 等 Shizuku 兼容层可能未完整实现该接口，
            // 交给辅助进程实际注册 AudioPolicy，失败时会在状态栏给出具体原因。
        }
        if (Build.VERSION.SDK_INT >= 33
                && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            try {
                requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS}, 99);
            } catch (Throwable ignored) { }
        }
        if (fileMode && checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            pendingStartAfterMicGrant = true;
            try {
                Toast.makeText(this, "需要授予录音权限，用于检测目标应用何时开始录音", Toast.LENGTH_LONG).show();
                requestPermissions(new String[]{Manifest.permission.RECORD_AUDIO}, 98);
            } catch (Throwable t) {
                pendingStartAfterMicGrant = false;
            }
            return;
        }
        if (fileMode && !isIgnoringBatteryOpt() && !prefs.getBoolean("battery_prompted", false)) {
            prefs.edit().putBoolean("battery_prompted", true).apply();
            Toast.makeText(this, "请允许本应用在后台运行（忽略电池优化），否则切到抖音后可能被系统冻结导致播到一半没声音", Toast.LENGTH_LONG).show();
            requestIgnoreBatteryOptimization(true);
            return;
        }
        if (fileMode) {
            AudioBridgeService.setDisplayLabels(fileUri, fileName, targetPkg, targetLabel);
        } else {
            AudioBridgeService.setDisplayLabels(sourcePkg, sourceLabel, targetPkg, targetLabel);
        }
        Intent start = new Intent(this, AudioBridgeService.class)
                .setAction(AudioBridgeService.ACTION_START)
                .putExtra(AudioBridgeService.EXTRA_TARGET_PKG, targetPkg)
                .putExtra(AudioBridgeService.EXTRA_TARGET_UID, targetUid)
                .putExtra(AudioBridgeService.EXTRA_MODE, channel);
        if (fileMode) {
            start.putExtra(AudioBridgeService.EXTRA_FILE_URI, fileUri)
                    .putExtra(AudioBridgeService.EXTRA_FILE_NAME, fileName)
                    .putExtra(AudioBridgeService.EXTRA_SOURCE_PKG, fileUri)
                    .putExtra(AudioBridgeService.EXTRA_SOURCE_UID, 0);
        } else {
            start.putExtra(AudioBridgeService.EXTRA_SOURCE_PKG, sourcePkg)
                    .putExtra(AudioBridgeService.EXTRA_SOURCE_UID, sourceUid);
        }
        try {
            startForegroundService(start);
            currentState = AudioBridgeService.STATE_STARTING;
            currentText = fileMode
                    ? "正在准备音频文件注入…"
                    : (AudioBridgeService.MODE_SHIZUKU.equals(channel)
                    ? "正在通过 Shizuku(ADB) 启动音频服务…"
                    : "正在启动 Root 音频服务…");
            applyState();
        } catch (Throwable t) {
            currentState = AudioBridgeService.STATE_ERROR;
            currentText = "启动服务失败：" + t.getMessage();
            applyState();
        }
    }

    private void selectChannel(String newChannel) {
        if (isBusy()) { tipBusy(); return; }
        if (newChannel.equals(channel)) return;
        channel = newChannel;
        pendingStartAfterGrant = false;
        prefs.edit().putString("channel", channel).apply();
        refreshChannelViews();
        refreshChannelStatus();
    }

    private void refreshChannelViews() {
        if (btnChannelRoot == null) return;
        boolean root = !AudioBridgeService.MODE_SHIZUKU.equals(channel);
        btnChannelRoot.setBackground(root ? rounded(COLOR_PRIMARY_SOFT, 22) : roundedStroke(Color.TRANSPARENT, 22, COLOR_STROKE, 1));
        btnChannelRoot.setTextColor(root ? COLOR_PRIMARY : COLOR_SECONDARY);
        btnChannelShizuku.setBackground(!root ? rounded(COLOR_PRIMARY_SOFT, 22) : roundedStroke(Color.TRANSPARENT, 22, COLOR_STROKE, 1));
        btnChannelShizuku.setTextColor(!root ? COLOR_PRIMARY : COLOR_SECONDARY);
        if (tvChannelHint != null) {
            tvChannelHint.setText(root
                    ? "Root 通道：以 root 身份运行，需要系统已 Root 并授权。"
                    : "Shizuku（ADB）通道：不需要 Root，普通无线调试/ADB 启动 Shizuku 并授权本应用即可；若个别系统裁剪了 Shell 的音频路由权限，再切回 Root。");
        }
    }

    private void refreshChannelStatus() {
        if (tvRoot == null) return;
        tvRoot.setOnClickListener(null);
        if (!AudioBridgeService.MODE_SHIZUKU.equals(channel)) {
            if (rootChecking) {
                tvRoot.setText("Root：检测中…");
                tvRoot.setTextColor(COLOR_MUTED);
            } else if (rootOk) {
                tvRoot.setText("Root：已授权");
                tvRoot.setTextColor(COLOR_PRIMARY);
            } else {
                tvRoot.setText("Root：未授权");
                tvRoot.setTextColor(COLOR_DANGER);
                tvRoot.setOnClickListener(new View.OnClickListener() {
                    @Override
                    public void onClick(View v) {
                        Toast.makeText(MainActivity.this,
                                "su 返回：" + (rootInfo.length() > 0 ? rootInfo : "无输出，请检查 Root 管理器授权"),
                                Toast.LENGTH_LONG).show();
                    }
                });
            }
            return;
        }
        try {
            if (!Shizuku.pingBinder()) {
                tvRoot.setText("Shizuku：未运行");
                tvRoot.setTextColor(COLOR_DANGER);
                return;
            }
            if (Shizuku.checkSelfPermission() != PackageManager.PERMISSION_GRANTED) {
                tvRoot.setText("Shizuku：未授权");
                tvRoot.setTextColor(COLOR_WARN);
                return;
            }
            int uid = Shizuku.getUid();
            String role = uid == 0 ? "Root" : (uid == 2000 ? "ADB/Shell" : "uid " + uid);
            tvRoot.setText("Shizuku：已授权（" + role + "）");
            tvRoot.setTextColor(COLOR_PRIMARY);
        } catch (Throwable t) {
            tvRoot.setText("Shizuku：状态异常");
            tvRoot.setTextColor(COLOR_DANGER);
        }
    }

    private void checkRoot() {
        Thread t = new Thread(new Runnable() {
            @Override
            public void run() {
                boolean ok = false;
                String detail = "";
                Process p = null;
                try {
                    p = new ProcessBuilder("su", "-c", "id").redirectErrorStream(true).start();
                    boolean done = p.waitFor(15, TimeUnit.SECONDS);
                    if (!done) {
                        p.destroy();
                        detail = "Root 授权超时";
                    } else {
                        BufferedReader r = new BufferedReader(new InputStreamReader(p.getInputStream()));
                        StringBuilder sb = new StringBuilder();
                        String line;
                        while ((line = r.readLine()) != null) {
                            if (sb.length() > 0) sb.append(' ');
                            sb.append(line);
                            if (sb.length() > 120) break;
                        }
                        detail = sb.toString();
                        ok = detail.contains("uid=0");
                    }
                } catch (Throwable e) {
                    detail = e.getMessage() == null ? "" : e.getMessage();
                } finally {
                    if (p != null && p.isAlive()) {
                        try { p.destroy(); } catch (Throwable ignored) { }
                    }
                }
                final boolean rootOkFinal = ok;
                final String info = detail;
                runOnUiThread(new Runnable() {
                    @Override
                    public void run() {
                        rootChecking = false;
                        rootOk = rootOkFinal;
                        rootInfo = info;
                        refreshChannelStatus();
                    }
                });
            }
        }, "root-check");
        t.setDaemon(true);
        t.start();
    }

    private void loadApps(final Runnable onDone) {
        if (appsLoaded) {
            if (onDone != null) onDone.run();
            return;
        }
        if (onDone != null) pendingAppCallbacks.add(onDone);
        if (appsLoading) return;
        appsLoading = true;
        Thread t = new Thread(new Runnable() {
            @Override
            public void run() {
                PackageManager pm = getPackageManager();
                List<ApplicationInfo> infos;
                try {
                    infos = pm.getInstalledApplications(0);
                } catch (Throwable e) {
                    infos = new ArrayList<ApplicationInfo>();
                }
                final List<AppEntry> tmp = new ArrayList<AppEntry>();
                String self = getPackageName();
                for (ApplicationInfo ai : infos) {
                    if (self.equals(ai.packageName)) continue;
                    boolean system = (ai.flags & ApplicationInfo.FLAG_SYSTEM) != 0
                            && (ai.flags & ApplicationInfo.FLAG_UPDATED_SYSTEM_APP) == 0;
                    boolean hasLauncher = false;
                    try { hasLauncher = pm.getLaunchIntentForPackage(ai.packageName) != null; } catch (Throwable ignored) { }
                    if (system && !hasLauncher) continue;
                    String label;
                    try { label = pm.getApplicationLabel(ai).toString(); } catch (Throwable e) { label = ai.packageName; }
                    if (label == null || label.trim().length() == 0) label = ai.packageName;
                    tmp.add(new AppEntry(label, ai.packageName, ai.uid, null, system));
                }
                final Collator collator = Collator.getInstance(Locale.CHINA);
                Collections.sort(tmp, new Comparator<AppEntry>() {
                    @Override
                    public int compare(AppEntry a, AppEntry b) {
                        if (a.system != b.system) return a.system ? 1 : -1;
                        int c = collator.compare(a.label, b.label);
                        return c != 0 ? c : a.pkg.compareTo(b.pkg);
                    }
                });
                runOnUiThread(new Runnable() {
                    @Override
                    public void run() {
                        apps.clear();
                        apps.addAll(tmp);
                        appsLoaded = true;
                        appsLoading = false;
                        List<Runnable> callbacks = new ArrayList<Runnable>(pendingAppCallbacks);
                        pendingAppCallbacks.clear();
                        for (Runnable r : callbacks) {
                            try { r.run(); } catch (Throwable ignored) { }
                        }
                    }
                });
            }
        }, "load-apps");
        t.setDaemon(true);
        t.start();
    }

    private void showAppPicker(final boolean forSource) {
        if (appsLoaded) {
            showAppPickerReady(forSource);
        } else {
            Toast.makeText(this, "正在加载应用列表…", Toast.LENGTH_SHORT).show();
            loadApps(new Runnable() {
                @Override
                public void run() {
                    showAppPickerReady(forSource);
                }
            });
        }
    }

    private void showAppPickerReady(final boolean forSource) {
        if (isFinishing()) return;
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(20), dp(6), dp(20), dp(4));

        final EditText search = new EditText(this);
        search.setHint("搜索应用名或包名");
        search.setSingleLine(true);
        search.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
        search.setTextColor(COLOR_TEXT);
        search.setHintTextColor(COLOR_MUTED);
        box.addView(search, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        final List<AppEntry> filtered = new ArrayList<AppEntry>();
        final AppAdapter adapter = new AppAdapter(filtered, forSource);
        final ListView listView = new ListView(this);
        listView.setAdapter(adapter);
        listView.setDivider(null);
        listView.setDividerHeight(0);
        LinearLayout.LayoutParams listLp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(420));
        listLp.topMargin = dp(6);
        box.addView(listView, listLp);

        final AlertDialog dialog = new AlertDialog.Builder(this)
                .setTitle(forSource ? "选择声音来源应用" : "选择接收应用")
                .setView(box)
                .setNegativeButton("取消", null)
                .create();

        search.addTextChangedListener(new TextWatcher() {
            @Override
            public void beforeTextChanged(CharSequence s, int start, int count, int after) { }

            @Override
            public void onTextChanged(CharSequence s, int start, int before, int count) {
                filterApps(filtered, adapter, s == null ? "" : s.toString());
            }

            @Override
            public void afterTextChanged(Editable s) { }
        });

        listView.setOnItemClickListener(new AdapterView.OnItemClickListener() {
            @Override
            public void onItemClick(AdapterView<?> parent, View view, int position, long id) {
                if (position < 0 || position >= filtered.size()) return;
                AppEntry e = filtered.get(position);
                applySelection(forSource, e);
                dialog.dismiss();
            }
        });
        filterApps(filtered, adapter, "");
        dialog.show();
        Window w = dialog.getWindow();
        if (w != null) {
            int width = (int) (getResources().getDisplayMetrics().widthPixels * 0.92f);
            w.setLayout(width, ViewGroup.LayoutParams.WRAP_CONTENT);
        }
    }

    private void filterApps(List<AppEntry> filtered, AppAdapter adapter, String query) {
        String q = query == null ? "" : query.trim().toLowerCase(Locale.ROOT);
        filtered.clear();
        if (q.length() == 0) {
            filtered.addAll(apps);
        } else {
            for (AppEntry e : apps) {
                if (e.label.toLowerCase(Locale.ROOT).contains(q)
                        || e.pkg.toLowerCase(Locale.ROOT).contains(q)) {
                    filtered.add(e);
                }
            }
        }
        adapter.notifyDataSetChanged();
    }

    private void applySelection(boolean forSource, AppEntry e) {
        if (forSource) {
            sourcePkg = e.pkg;
            sourceLabel = e.label;
            sourceUid = e.uid;
            prefs.edit().putString("source_pkg", sourcePkg)
                    .putString("source_label", sourceLabel)
                    .putInt("source_uid", sourceUid).apply();
        } else {
            targetPkg = e.pkg;
            targetLabel = e.label;
            targetUid = e.uid;
            prefs.edit().putString("target_pkg", targetPkg)
                    .putString("target_label", targetLabel)
                    .putInt("target_uid", targetUid).apply();
        }
        AudioBridgeService.setDisplayLabels(sourcePkg, sourceLabel, targetPkg, targetLabel);
        updateSelectionViews();
        Toast.makeText(this, (forSource ? "来源：" : "接收：") + e.label, Toast.LENGTH_SHORT).show();
    }

    private final class AppAdapter extends BaseAdapter {
        private final List<AppEntry> data;
        private final boolean forSource;

        AppAdapter(List<AppEntry> data, boolean forSource) {
            this.data = data;
            this.forSource = forSource;
        }

        @Override
        public int getCount() { return data.size(); }

        @Override
        public Object getItem(int position) { return data.get(position); }

        @Override
        public long getItemId(int position) { return position; }

        @Override
        public View getView(int position, View convertView, ViewGroup parent) {
            Holder h;
            if (convertView == null) {
                LinearLayout row = new LinearLayout(MainActivity.this);
                row.setOrientation(LinearLayout.HORIZONTAL);
                row.setGravity(Gravity.CENTER_VERTICAL);
                row.setPadding(dp(4), dp(8), dp(4), dp(8));
                row.setMinimumHeight(dp(56));

                ImageView icon = new ImageView(MainActivity.this);
                icon.setScaleType(ImageView.ScaleType.FIT_CENTER);
                row.addView(icon, new LinearLayout.LayoutParams(dp(38), dp(38)));

                LinearLayout texts = new LinearLayout(MainActivity.this);
                texts.setOrientation(LinearLayout.VERTICAL);
                LinearLayout.LayoutParams textsLp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1);
                textsLp.leftMargin = dp(13);
                TextView label = makeText("", 15, COLOR_TEXT, false);
                label.setSingleLine(true);
                label.setEllipsize(android.text.TextUtils.TruncateAt.END);
                texts.addView(label);
                TextView pkg = makeText("", 11, COLOR_MUTED, false);
                pkg.setSingleLine(true);
                pkg.setEllipsize(android.text.TextUtils.TruncateAt.MIDDLE);
                LinearLayout.LayoutParams pkgLp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
                pkgLp.topMargin = dp(3);
                texts.addView(pkg, pkgLp);
                row.addView(texts, textsLp);

                TextView check = makeText("", 18, COLOR_PRIMARY, true);
                check.setGravity(Gravity.CENTER);
                row.addView(check, new LinearLayout.LayoutParams(dp(28), dp(28)));

                h = new Holder(icon, label, pkg, check);
                row.setTag(h);
                convertView = row;
            } else {
                h = (Holder) convertView.getTag();
            }
            AppEntry e = data.get(position);
            if (e.icon == null) {
                try { e.icon = getPackageManager().getApplicationIcon(e.pkg); } catch (Throwable ignored) { }
            }
            h.icon.setImageDrawable(e.icon);
            h.label.setText(e.label);
            h.pkg.setText(e.pkg);
            String selected = forSource ? sourcePkg : targetPkg;
            h.check.setText(selected.equals(e.pkg) ? "✓" : "");
            return convertView;
        }
    }

    private static final class Holder {
        final ImageView icon;
        final TextView label;
        final TextView pkg;
        final TextView check;

        Holder(ImageView icon, TextView label, TextView pkg, TextView check) {
            this.icon = icon;
            this.label = label;
            this.pkg = pkg;
            this.check = check;
        }
    }
}