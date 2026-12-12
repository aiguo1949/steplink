package com.steplink.collector;

import android.app.Activity;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.app.Dialog;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.text.InputType;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.HorizontalScrollView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.InputStream;

import java.util.ArrayList;
import java.util.List;

/**
 * StepLink 手机端
 *
 * 首页：最上面「控制电脑 / 聊天」两个按钮
 *   控制电脑 → 在线电脑横排（可左右滑）→ 点设备 → 该设备的任务列表 → 点任务 → 任务详情对话
 *   聊天 → 与电脑的公共聊天（只读）
 * 右上角「设置」：地址、房间号、加密码、权限、采集、局域网服务
 */
public class MainActivity extends Activity {

    /* 页面容器 */
    private int curPage = 0;
    private LinearLayout rootHome, rootTask, rootSettings, rootChat;
    private FrameLayout svHome;
    private ScrollView svSettings, svTaskChat, svChatMsgs;
    private LinearLayout chatRow, chatMsgBox, chatAttachBar, chatEmojiBar;
    private EditText etChatInput;
    private TextView tvChatTitle, tvChatSub;
    private final List<String> chatAttach = new ArrayList<String>();
    private String attachTarget = "task";
    private String chatPeer = "public";
    private int chatLastCount = -1;
    private boolean chatRefreshing = false;
    private long chatSentAt = 0;
    private boolean chatDirty = false;
    private String chatPeerName = "公共聊天";

    /* 首页 */
    private LinearLayout devRow, taskBox, chatBox;
    // 排队中的消息：显示在输入框上面，可随时撤销
    private LinearLayout queueBar;
    private Button tabCtrl, tabChat;
    private TextView tvConn, tvNet, tvDevEmpty, tvTaskTitle, tvChat;
    private String lastNetText = "";
    private long lastNetCheck = 0;

    /* 任务详情 */
    private TextView tvTaskTitle2, tvTaskSub;
    // 输入框里有内容时才出现的发送按钮
    private Button taskSendBtn;
    // 拍照输出到的临时 Uri
    private Uri camUri;
    private LinearLayout taskChat;
    /** 全局授权浮层：退出会话后也要能看到并处理 */
    private FrameLayout hostShell;
    private LinearLayout authOverlay;
    /** 当前已经发了通知的那条授权请求 id */
    private String authNotifiedId;
    /** App 是否在前台：在前台就用会话里的卡，不在前台才用悬浮卡 */
    private boolean appVisible;
    private boolean askedOverlayPerm;
    /** 授权卡片：助手在等用户确认时显示在输入框上方 */
    private LinearLayout authBar;
    /** 附件名 → 中转站直链，发消息时带上，云端才看得到图 */
    private final java.util.HashMap<String, String> attachUrls = new java.util.HashMap<String, String>();
    // 当前会话这一轮是否还在跑（渲染时算出，用来决定新消息是排队还是直发）
    private volatile boolean amooRunning = false;
    private LinearLayout attachBar;
    private EditText etTaskInput;
    private Button voiceBtn;
    // 语音识别结果填到哪个输入框：0=任务/Amoo，1=聊天
    private int voiceTarget = 0;

    /* 连续对话：说一句 → Amoo 回 → 念出来 → 接着听 */
    private boolean voiceLoop = false;
    private int voiceState = 0;          // 0 空闲 1 收音 2 等回复 3 朗读
    private android.speech.tts.TextToSpeech tts;
    private boolean ttsReady = false;
    private boolean ttsWarned = false;
    private long lastSpokenTs = 0;
    private Button voiceLoopBtn;
    private Runnable voiceWaitTimeout;
    // 开循环时正好在要麦克风权限，授权回来再接着开
    private boolean pendingVoiceLoop = false;
    // 识别连续失败几次就收手，别一直占着麦克风耗电
    private int voiceErrStreak = 0;
    private int ttsRetry = 0;
    private android.speech.SpeechRecognizer sr;
    private boolean srOn = false;
    private static final int REQ_MIC = 2004;
    private final List<String> attach = new ArrayList<String>();
    private JSONObject curTaskObj = null;
    private String curTaskId = "";
    // 按会话记：一个会话在加载不该把别的会话也挡住
    private final java.util.HashSet<String> loadingKeys = new java.util.HashSet<String>();
    // 刚发出去、还没落进会话历史的消息：先在界面上占个位，别等几秒才冒出来
    private final java.util.HashMap<String, java.util.ArrayList<String>> optimistic =
            new java.util.HashMap<String, java.util.ArrayList<String>>();

    private final Runnable amooTick = new Runnable() {
        public void run() { loadAmooThread(); }
    };
    private static final int REQ_FILE = 2001;
    private static final int REQ_IMG = 2002;
    private static final int REQ_ANY = 2003;
    private static final int REQ_CAM = 2005;

    /* 设置 */
    private EditText etServer, etPort, etRoom, etToken, etDevice;
    private EditText etGwAddr, etGwToken;
    private CheckBox cbReport;
    private TextView tvCacheInfo;
    private TextView tvPerm, tvPermData, tvA11y, tvBus, tvLanInfo, tvConnState, tvErr;
    private CheckBox cbEnabled;
    private CheckBox cbReadOnly;
    // 上次拉到的会话列表：返回列表页先渲染它，界面不空白
    private org.json.JSONArray lastAmooSessions;
    // 服务端给的会话状态（running/waiting/done/aborted/failed），界面只认它
    private final java.util.HashMap<String, String> amooStatus = new java.util.HashMap<String, String>();
    // 会话很长时先只画最近 40 条，点「查看更早」再全量画
    private boolean amooShowAll;

    private final Handler ui = new Handler(Looper.getMainLooper());
    private volatile long lastBusNudgeAt = 0;

    private static final int REQ_CAST = 9007;   // 系统投屏授权回调
    // 电脑端点「控制」时要能把授权弹窗拉起来，这里留一个当前界面的引用
    private static java.lang.ref.WeakReference<MainActivity> curAct = null;
    private static volatile boolean wantCast = false;
    private Button btnCast;

    private static final int BG = 0xFF0F1115;
    private static final int CARD = 0xFF171B22;
    private static final int LINE = 0xFF262D38;
    private static final int TEXT = 0xFFE6EBF3;
    private static final int MUTED = 0xFF8B93A3;
    private static final int BLUE = 0xFF3D7BFF;
    private static final int GREEN = 0xFF34D399;
    private static final int AMBER = 0xFFE0A72A;

    private final List<JSONObject> devices = new ArrayList<JSONObject>();
    private final List<JSONObject> tasks = new ArrayList<JSONObject>();
    private String activeDevice = "";
    private String activeDeviceName = "";
    private int tab = 2; // 0 控制电脑 1 聊天 2 Amoo对话（默认打开就是 Amoo 对话）
    private Button tabAmoo;
    private LinearLayout amooBox, amooList;
    private ListScroll taskScrollRef, amooScrollRef;
    private TextView amooTitle;
    private EditText etAmooSearch;
    private String amooQuery = "";
    // 内容命中的会话：key -> 命中片段（并发写，用 Concurrent 的）
    private final java.util.concurrent.ConcurrentHashMap<String, String> amooHitSnippet =
            new java.util.concurrent.ConcurrentHashMap<String, String>();
    private volatile int amooSearchGen = 0;
    private volatile boolean amooSearching = false;
    // 内容搜索失败时的提示（通道没连上就只搜得到标题）
    private volatile String amooSearchHint = "";
    private final Handler amooSearchDelay = new Handler(Looper.getMainLooper());
    private boolean amooSessionsLoading = false;
    // Amoo 任务：可切到同一 Wi-Fi 下另一台手机读它自己的会话
    private LinearLayout amooDevRow;
    private String amooDevId = "";     // "" = 本机
    private String amooDevHost = "";   // "192.168.1.27:8687"
    private final java.util.List<String[]> amooDevPeers = new ArrayList<String[]>(); // {id,name,host}
    private long amooDevAt = 0;

    /** 全屏：状态栏、底部导航（小白条）都收起来，边缘上滑才临时出现 */
    private void goFullscreen() {
        try {
            getWindow().setFlags(android.view.WindowManager.LayoutParams.FLAG_FULLSCREEN,
                    android.view.WindowManager.LayoutParams.FLAG_FULLSCREEN);
            // 关键：让内容自己铺到系统栏底下，不做 inset 留白
            if (android.os.Build.VERSION.SDK_INT >= 30) {
                getWindow().setDecorFitsSystemWindows(false);
            }
            getWindow().getDecorView().setSystemUiVisibility(
                    View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                            | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                            | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
                            | View.SYSTEM_UI_FLAG_FULLSCREEN
                            | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                            | View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY);
            if (android.os.Build.VERSION.SDK_INT >= 28) {
                android.view.WindowManager.LayoutParams lp = getWindow().getAttributes();
                lp.layoutInDisplayCutoutMode =
                        android.view.WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES;
                getWindow().setAttributes(lp);
            }
            if (android.os.Build.VERSION.SDK_INT >= 30) {
                android.view.WindowInsetsController c = getWindow().getInsetsController();
                if (c != null) {
                    c.hide(android.view.WindowInsets.Type.statusBars()
                            | android.view.WindowInsets.Type.navigationBars());
                    c.setSystemBarsBehavior(
                            android.view.WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE);
                }
            } else {
                getWindow().getDecorView().setSystemUiVisibility(
                        View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                                | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                                | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
                                | View.SYSTEM_UI_FLAG_FULLSCREEN
                                | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                                | View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY);
            }
        } catch (Throwable ignored) {
        }
    }

    @Override
    public void onWindowFocusChanged(boolean has) {
        super.onWindowFocusChanged(has);
        if (has) goFullscreen();
    }

    /** 列表区高度：先给个初值，布局完再按实际位置一直铺到屏幕底部 */
    private int listHeightPx() {
        android.util.DisplayMetrics dm = getResources().getDisplayMetrics();
        return (int) (dm.heightPixels * 0.6f);
    }

    /** 让这个容器从当前位置一直铺到屏幕最底部 */
    private void fillToBottom(final View v) {
        if (v == null) return;
        v.post(new Runnable() {
            public void run() {
                int[] loc = new int[2];
                v.getLocationInWindow(loc);
                int h = getResources().getDisplayMetrics().heightPixels - loc[1] - dp(2);
                if (h < dp(160)) h = dp(160);
                ViewGroup.LayoutParams lp = v.getLayoutParams();
                if (lp != null && lp.height != h) {
                    lp.height = h;
                    v.setLayoutParams(lp);
                }
            }
        });
    }

    /** 自带滚动的列表容器：手指落在列表上时，外层不再抢滚动 */
    private static class ListScroll extends android.widget.ScrollView {
        ListScroll(android.content.Context c) {
            super(c);
            setNestedScrollingEnabled(true);
            setOverScrollMode(OVER_SCROLL_IF_CONTENT_SCROLLS);
        }

        @Override
        public boolean onInterceptTouchEvent(android.view.MotionEvent e) {
            if (getParent() != null) getParent().requestDisallowInterceptTouchEvent(true);
            return super.onInterceptTouchEvent(e);
        }

        @Override
        public boolean onTouchEvent(android.view.MotionEvent e) {
            if (getParent() != null) getParent().requestDisallowInterceptTouchEvent(true);
            return super.onTouchEvent(e);
        }
    }

    private int dp(int v) {
        return (int) TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v, getResources().getDisplayMetrics());
    }

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        goFullscreen();
        initUiConfig(this);   // 界面规则（图标、大小格式、缩略图尺寸）统一从 assets 读
        loadAmooSeq();

        final FrameLayout host = new FrameLayout(this);
        host.setBackgroundColor(BG);

        // 首页：内容多时可滚动
        rootHome = new LinearLayout(this);
        rootHome.setOrientation(LinearLayout.VERTICAL);
        svHome = new FrameLayout(this);
        svHome.setBackgroundColor(BG);
        svHome.addView(rootHome, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        // 任务详情 / 聊天详情：铺满整屏
        rootTask = new LinearLayout(this);
        rootTask.setOrientation(LinearLayout.VERTICAL);
        rootChat = new LinearLayout(this);
        rootChat.setOrientation(LinearLayout.VERTICAL);

        // 设置：可滚动
        rootSettings = new LinearLayout(this);
        rootSettings.setOrientation(LinearLayout.VERTICAL);
        svSettings = new ScrollView(this);
        svSettings.setBackgroundColor(BG);
        svSettings.addView(rootSettings);

        host.addView(svHome, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        host.addView(rootTask, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        host.addView(rootChat, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        host.addView(svSettings, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        buildHome();
        rootHome.setPadding(0, dp(6), 0, 0);
        buildTaskPage();
        buildChatPage();
        buildSettings();
        showPage(0);
        pollChat();

        // 电脑端改了置顶/名字/隐藏：手机这边也立刻重画
        App.setMetaChanged(new Runnable() {
            public void run() {
                ui.post(new Runnable() {
                    public void run() {
                        if (amooList != null) loadAmooSessions();
                    }
                });
            }
        });

        // 中转那边来新消息就直接推过来，界面立刻刷新，不用等轮询
        RelayClient.setTasksListener(new RelayClient.TasksListener() {
            public void onTasksChanged(final String device) {
                ui.post(new Runnable() {
                    public void run() {
                        // 任务在别处变了：正在看这台设备的任务就直接刷新
                        if (svHome.getVisibility() == View.VISIBLE
                                && activeDevice.length() > 0
                                && (device.length() == 0 || device.equals(activeDevice)
                                    || device.equals(Prefs.deviceId(MainActivity.this)))) {
                            loadTasks();
                        }
                    }
                });
            }
        });

        RelayClient.setMsgListener(new RelayClient.MsgListener() {
            public void onRelayMessage(final org.json.JSONObject m) {
                ui.post(new Runnable() {
                    public void run() { onPushedMessage(m); }
                });
            }
        });
        hostShell = host;
        buildAuthOverlay();
        setContentView(host);
        // 发短信要运行时权限：进来问一次，不给就只是发不了短信，其它照用
        try {
            if (checkSelfPermission(android.Manifest.permission.SEND_SMS)
                    != android.content.pm.PackageManager.PERMISSION_GRANTED) {
                requestPermissions(new String[]{android.Manifest.permission.SEND_SMS}, 4211);
            }
        } catch (Throwable ignored) {}
        try {
            if (android.os.Build.VERSION.SDK_INT >= 33
                    && checkSelfPermission("android.permission.POST_NOTIFICATIONS")
                    != android.content.pm.PackageManager.PERMISSION_GRANTED) {
                requestPermissions(new String[]{"android.permission.POST_NOTIFICATIONS"}, 4212);
            }
        } catch (Throwable ignored) {}
        startQueueTicker();
        // 有新消息就直接刷，不再靠定时轮询
        WsServer.setLocalListener(new Runnable() {
            public void run() {
                ui.post(new Runnable() {
                    public void run() {
                        if (curTaskId != null && curTaskId.startsWith("amoo:")) loadAmooThread();
                    }
                });
            }
        });
        try {
            getWindow().setSoftInputMode(android.view.WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE
                    | android.view.WindowManager.LayoutParams.SOFT_INPUT_STATE_UNSPECIFIED);
            host.setOnApplyWindowInsetsListener(new View.OnApplyWindowInsetsListener() {
                public android.view.WindowInsets onApplyWindowInsets(View v, android.view.WindowInsets insets) {
                    int bottom = 0;
                    try {
                        if (android.os.Build.VERSION.SDK_INT >= 30) {
                            bottom = insets.getInsets(android.view.WindowInsets.Type.ime()).bottom;
                            int nav = insets.getInsets(android.view.WindowInsets.Type.navigationBars()).bottom;
                            if (bottom < nav) bottom = 0;
                        }
                    } catch (Throwable ignored) {
                    }
                    v.setPadding(0, 0, 0, bottom);
                    return insets;
                }
            });
        } catch (Throwable ignored) {
        }
        getWindow().getDecorView().post(new Runnable() {
            public void run() { goFullscreen(); }
        });
        getWindow().getDecorView().postDelayed(new Runnable() {
            public void run() { goFullscreen(); }
        }, 400);
    }

    /* ================= 首页 ================= */

    private void buildHome() {
        rootHome.setPadding(dp(10), dp(6), dp(10), 0);
        rootHome.setLayoutParams(new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        LinearLayout bar = new LinearLayout(this);
        bar.setOrientation(LinearLayout.HORIZONTAL);
        bar.setGravity(Gravity.CENTER_VERTICAL);

        LinearLayout tb = new LinearLayout(this);
        tb.setOrientation(LinearLayout.VERTICAL);
        TextView t = new TextView(this);
        t.setText("StepLink");
        t.setTextColor(TEXT);
        t.setTextSize(21);
        t.setTypeface(null, Typeface.BOLD);
        tb.addView(t);
        // 顶栏只留内网/外网状态，不再显示"连不上电脑"这类报错
        tvConn = new TextView(this);
        tvConn.setVisibility(View.GONE);

        tvNet = new TextView(this);
        tvNet.setTextColor(MUTED);
        tvNet.setTextSize(11);
        tvNet.setPadding(0, dp(2), 0, 0);
        tvNet.setText("● 内网：检测中　● 外网：检测中");
        tb.addView(tvNet);
        bar.addView(tb, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        Button set = smallButton("设置");
        set.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) { showPage(3); }
        });
        bar.addView(set);
        rootHome.addView(bar);

        // 两个切换按钮
        LinearLayout tabs = new LinearLayout(this);
        tabs.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams tp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        tp.topMargin = dp(14);
        rootHome.addView(tabs, tp);

        if (getIntent() != null && getIntent().getBooleanExtra("auto_cast", false) && !Cast.isRunning()) {
            wantCast = true;
        }
        tabAmoo = tabButton("Amoo任务", true);
        tabChat = tabButton("聊天", false);
        LinearLayout.LayoutParams t1 = new LinearLayout.LayoutParams(0, dp(40), 1f);
        t1.rightMargin = dp(6);
        tabs.addView(tabAmoo, t1);
        LinearLayout.LayoutParams half2 = new LinearLayout.LayoutParams(0, dp(40), 1f);
        tabs.addView(tabChat, half2);

        tabAmoo.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) { switchTab(2); }
        });
        tabChat.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) { switchTab(1); }
        });

        // 控制电脑：在线电脑横排
        LinearLayout c1 = card(rootHome, "在线电脑");
        tvDevEmpty = hint(c1, "正在找…");
        HorizontalScrollView hs = new HorizontalScrollView(this);
        hs.setHorizontalScrollBarEnabled(false);
        hs.setPadding(0, dp(8), 0, 0);
        devRow = new LinearLayout(this);
        devRow.setOrientation(LinearLayout.HORIZONTAL);
        hs.addView(devRow, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        c1.addView(hs);

        // 控制电脑：任务列表
        LinearLayout c2 = card(rootHome, "任务", new View.OnClickListener() {
            public void onClick(View v) { newTaskDialog(); }
        });
        tvTaskTitle = hint(c2, "先在上面点一台电脑");
        taskBox = new LinearLayout(this);
        taskBox.setOrientation(LinearLayout.VERTICAL);
        taskBox.setPadding(0, dp(6), 0, 0);
        // 任务列表自己是一个滚动容器：滑它只滚它，带着整页一起滚
        ListScroll taskScroll = new ListScroll(this);
        taskScrollRef = taskScroll;
        c2.setPadding(dp(14), dp(12), dp(14), 0);
        // 卡片吃满剩余高度，里面的列表跟着到底
        LinearLayout.LayoutParams c2lp = (LinearLayout.LayoutParams) c2.getLayoutParams();
        c2lp.height = 0;
        c2lp.weight = 1f;
        c2.setLayoutParams(c2lp);
        taskScroll.setVerticalScrollBarEnabled(false);
        taskScroll.addView(taskBox);
        c2.addView(taskScroll, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        // 聊天：公共聊天 + 在线设备，横排
        chatBox = new LinearLayout(this);
        chatBox.setOrientation(LinearLayout.VERTICAL);
        chatBox.setVisibility(View.GONE);
        rootHome.addView(chatBox, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));
        LinearLayout c3 = card(chatBox, "聊天");
        tvChat = hint(c3, "正在读取…");
        HorizontalScrollView chs = new HorizontalScrollView(this);
        chs.setHorizontalScrollBarEnabled(false);
        chs.setPadding(0, dp(8), 0, 0);
        chatRow = new LinearLayout(this);
        chatRow.setOrientation(LinearLayout.HORIZONTAL);
        chs.addView(chatRow, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        c3.addView(chs);

        // Amoo 对话：直接读手机上的 Amoo 会话，不进电脑也能看任务详情
        amooBox = new LinearLayout(this);
        amooBox.setOrientation(LinearLayout.VERTICAL);
        amooBox.setVisibility(View.GONE);
        rootHome.addView(amooBox, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));
        amooDevRow = new LinearLayout(this);
        amooDevRow.setOrientation(LinearLayout.HORIZONTAL);
        amooDevRow.setPadding(0, 0, 0, dp(6));
        amooDevRow.setOnLongClickListener(new View.OnLongClickListener() {
            public boolean onLongClick(View v) {
                refreshAmooDevBar();
                Toast.makeText(MainActivity.this, "正在找其它手机…", Toast.LENGTH_SHORT).show();
                return true;
            }
        });
        amooBox.addView(amooDevRow, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        // 投屏给电脑：点一次授权，之后电脑端能实时看画面并操作
        btnCast = new Button(this);
        btnCast.setAllCaps(false);
        btnCast.setTextSize(12.5f);
        LinearLayout.LayoutParams castLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(36));
        castLp.bottomMargin = dp(8);
        amooBox.addView(btnCast, castLp);
        btnCast.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) {
                if (Cast.isRunning()) {
                    Cast.stop();
                    try { stopService(new Intent(MainActivity.this, CastService.class)); } catch (Throwable ignored) {}
                    paintCastBtn();
                    Toast.makeText(MainActivity.this, "投屏已关闭", Toast.LENGTH_SHORT).show();
                    return;
                }
                askCastPermission();
            }
        });
        paintCastBtn();

        LinearLayout c4 = card(amooBox, "Amoo 任务", new View.OnClickListener() {
            public void onClick(View v) { newAmooTask(); }
        });
        amooTitle = hint(c4, "正在读取…");

        // 搜索：标题当场过滤，对话内容交给后台逐条比对
        LinearLayout srow = new LinearLayout(this);
        srow.setOrientation(LinearLayout.HORIZONTAL);
        srow.setGravity(Gravity.CENTER_VERTICAL);
        srow.setPadding(0, dp(4), 0, dp(2));
        etAmooSearch = new EditText(this);
        etAmooSearch.setHint("搜标题或对话内容");
        etAmooSearch.setSingleLine(true);
        etAmooSearch.setTextSize(12.5f);
        etAmooSearch.setTextColor(TEXT);
        etAmooSearch.setHintTextColor(0xFF5F6878);
        etAmooSearch.setPadding(dp(10), dp(7), dp(10), dp(7));
        GradientDrawable sbg = new GradientDrawable();
        sbg.setColor(0xFF161A21);
        sbg.setCornerRadius(dp(8));
        sbg.setStroke(1, LINE);
        etAmooSearch.setBackground(sbg);
        etAmooSearch.addTextChangedListener(new android.text.TextWatcher() {
            public void beforeTextChanged(CharSequence s2, int a2, int b2, int c2) {}
            public void onTextChanged(CharSequence s2, int a2, int b2, int c2) {}
            public void afterTextChanged(android.text.Editable e2) {
                final String q = e2 == null ? "" : e2.toString().trim();
                amooSearchDelay.removeCallbacksAndMessages(null);
                amooSearchDelay.postDelayed(new Runnable() {
                    public void run() { onAmooQuery(q); }
                }, 350);
            }
        });
        srow.addView(etAmooSearch, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        TextView sClear = new TextView(this);
        sClear.setText("✕");
        sClear.setTextColor(MUTED);
        sClear.setTextSize(14);
        sClear.setGravity(Gravity.CENTER);
        sClear.setPadding(dp(10), dp(4), dp(4), dp(4));
        sClear.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) { if (etAmooSearch != null) etAmooSearch.setText(""); }
        });
        srow.addView(sClear);
        c4.addView(srow);
        amooList = new LinearLayout(this);
        amooList.setOrientation(LinearLayout.VERTICAL);
        amooList.setPadding(0, dp(6), 0, 0);
        ListScroll amooScroll = new ListScroll(this);
        amooScrollRef = amooScroll;
        c4.setPadding(dp(14), dp(12), dp(14), 0);
        LinearLayout.LayoutParams c4lp = (LinearLayout.LayoutParams) c4.getLayoutParams();
        c4lp.height = 0;
        c4lp.weight = 1f;
        c4.setLayoutParams(c4lp);
        amooScroll.setVerticalScrollBarEnabled(false);
        amooScroll.addView(amooList);
        c4.addView(amooScroll, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        // 默认就停在 Amoo 任务：控制电脑的两张卡先收起来
        setCtrlVisible(false);
        refreshAmooDevBar();
        chatBox.setVisibility(View.GONE);
        amooBox.setVisibility(View.VISIBLE);
    }

    /** 投屏按钮的状态样式：开着是绿色，关着是普通 */
    private void paintCastBtn() {
        if (btnCast == null) return;
        boolean on = Cast.isRunning();
        btnCast.setText(on ? "投屏给电脑：已开启（点一下关闭）" : "投屏给电脑：未开启（点一下开启）");
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(on ? 0xFF14351F : 0xFF1C2027);
        bg.setCornerRadius(dp(10));
        bg.setStroke(1, on ? 0xFF2F7D4F : LINE);
        btnCast.setBackground(bg);
        btnCast.setTextColor(on ? 0xFF7CE0A3 : 0xFFC3CCDA);
    }

    private void switchTab(int which) {
        tab = which;
        paintTab(tabAmoo, which == 2);
        paintTab(tabChat, which == 1);
        // 控制电脑已下线，两张卡永久收起
        setCtrlVisible(false);
        chatBox.setVisibility(which == 1 ? View.VISIBLE : View.GONE);
        if (amooBox != null) amooBox.setVisibility(which == 2 ? View.VISIBLE : View.GONE);
        if (which == 0) {
            loadDevices();
        } else if (which == 1) {
            loadChat();
        } else {
            if (System.currentTimeMillis() - amooDevAt > 30000) {
                amooDevAt = System.currentTimeMillis();
                refreshAmooDevBar();
            }
            loadAmooSessions();
        }
    }

    private void setCtrlVisible(boolean on) {
        // 索引：0 顶栏 1 tabs 2 在线电脑卡 3 任务卡 4 chatBox
        for (int i = 2; i <= 3 && i < rootHome.getChildCount(); i++) {
            rootHome.getChildAt(i).setVisibility(on ? View.VISIBLE : View.GONE);
        }
    }

    private Button tabButton(String text, boolean on) {
        Button b = new Button(this);
        b.setText(text);
        b.setAllCaps(false);
        b.setTextSize(14);
        b.setTag(on ? "on" : "off");
        paintTab(b, on);
        return b;
    }

    private void paintTab(Button b, boolean on) {
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(on ? 0xFF253048 : CARD);
        bg.setCornerRadius(dp(10));
        bg.setStroke(1, on ? 0xFF3D5C8F : LINE);
        b.setBackground(bg);
        b.setTextColor(on ? Color.WHITE : 0xFFC3CCDA);
    }

    /* ================= 数据 ================= */

    /** 没选设备时先挑一台：有已加载的就用，没有就现拉一次 */
    private void pickDefaultDevice() {
        if (activeDevice.length() > 0) return;
        if (!devices.isEmpty()) {
            JSONObject first = devices.get(0);
            activeDevice = first.optString("id", "");
            activeDeviceName = first.optString("name", "电脑");
            renderDevices();
            return;
        }
        loadDevices();
    }

    private void loadDevices() {
        new Thread(new Runnable() {
            public void run() {
                try {
                    final JSONObject j = new JSONObject(ApiClient.get2(MainActivity.this, "/api/devices",
                            "self=" + android.net.Uri.encode(Prefs.device(MainActivity.this))));
                    ui.post(new Runnable() {
                        public void run() { applyDevices(j); }
                    });
                } catch (final Exception e) {
                    ui.post(new Runnable() {
                        public void run() {
                            if (devRow.getChildCount() == 0) tvDevEmpty.setText("没有连上电脑，先去设置里填地址");
                        }
                    });
                }
            }
        }).start();
    }

    private void applyDevices(JSONObject j) {
        devices.clear();
        JSONArray arr = j.optJSONArray("devices");
        java.util.Set<String> seen = new java.util.HashSet<String>();
        if (arr != null) {
            for (int i = 0; i < arr.length(); i++) {
                JSONObject d = arr.optJSONObject(i);
                if (d == null) continue;
                String role = d.optString("role", "");
                if ("phone".equals(role)) continue; // 电脑列表里不要手机
                if (!d.optBoolean("online", true)) continue;
                // 同一台电脑可能内网外网各一条，按名字去重
                String nm = d.optString("name", d.optString("id", "")).toLowerCase();
                if (!seen.add(nm)) continue;
                devices.add(d);
            }
        }
        tvConn.setText("已连上电脑 · " + devices.size() + " 台可控设备");
        tvConn.setTextColor(GREEN);
        renderDevices();
        if (activeDevice.length() == 0 && devices.size() > 0) {
            JSONObject first = devices.get(0);
            activeDevice = first.optString("id", "");
            activeDeviceName = first.optString("name", "电脑");
            renderDevices();
            loadTasks();
        } else if (devices.size() == 0) {
            tvDevEmpty.setText("暂时没有在线的电脑");
            taskBox.removeAllViews();
            tvTaskTitle.setText("先在上面点一台电脑");
        }
    }

    private void renderDevices() {
        devRow.removeAllViews();
        if (devices.isEmpty()) {
            tvDevEmpty.setVisibility(View.VISIBLE);
            tvDevEmpty.setText("暂时没有在线的电脑");
            return;
        }
        tvDevEmpty.setVisibility(View.GONE);
        for (int i = 0; i < devices.size(); i++) {
            final JSONObject d = devices.get(i);
            final String id = d.optString("id", "");
            final String name = d.optString("name", "电脑");

            LinearLayout box = new LinearLayout(this);
            box.setOrientation(LinearLayout.HORIZONTAL);
            box.setGravity(Gravity.CENTER_VERTICAL);
            box.setPadding(dp(10), dp(8), dp(14), dp(8));

            GradientDrawable bg = new GradientDrawable();
            bg.setColor(id.equals(activeDevice) ? 0xFF1C2740 : 0xFF1C2027);
            bg.setCornerRadius(dp(10));
            bg.setStroke(1, id.equals(activeDevice) ? 0xFF3D5C8F : LINE);
            box.setBackground(bg);

            TextView icon = new TextView(this);
            icon.setText("PC");
            icon.setTextColor(0xFF0B0D11);
            icon.setTextSize(9);
            icon.setTypeface(null, Typeface.BOLD);
            icon.setGravity(Gravity.CENTER);
            GradientDrawable ib = new GradientDrawable();
            ib.setColor(0xFF7FB2FF);
            ib.setCornerRadius(dp(7));
            icon.setBackground(ib);
            icon.setWidth(dp(26));
            icon.setHeight(dp(26));
            box.addView(icon);

            LinearLayout col = new LinearLayout(this);
            col.setOrientation(LinearLayout.VERTICAL);
            col.setPadding(dp(8), 0, 0, 0);
            TextView nm = new TextView(this);
            nm.setText(name);
            nm.setTextColor(TEXT);
            nm.setTextSize(12);
            col.addView(nm);
            TextView sub = new TextView(this);
            String via = d.optString("via", "");
            String viaTxt = "both".equals(via) ? "内外网" : "lan".equals(via) ? "内网" : "wan".equals(via) ? "外网" : "";
            sub.setText(viaTxt.length() > 0 ? "在线 · " + viaTxt : "在线");
            sub.setTextColor("wan".equals(via) ? AMBER : GREEN);
            sub.setTextSize(10);
            sub.setPadding(0, dp(2), 0, 0);
            col.addView(sub);
            box.addView(col);

            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            lp.rightMargin = dp(8);
            devRow.addView(box, lp);

            box.setOnClickListener(new View.OnClickListener() {
                public void onClick(View v) {
                    activeDevice = id;
                    activeDeviceName = name;
                    renderDevices();
                    loadTasks();
                }
            });
        }
    }

    /** 「+」新建一条任务 */
    private String lastQueueSig = "";
    // 每个会话各自记「刚中止过」的时间：A 会话中止了不影响 B，切回来也还认得
    private final java.util.HashMap<String, Long> abortedAt = new java.util.HashMap<String, Long>();


    private void startQueueTicker() {
        ui.postDelayed(new Runnable() {
            public void run() {
                try {
                    renderQueueBar();
                } catch (Throwable ignored) {
                }
                ui.postDelayed(this, 1500);
            }
        }, 1500);
    }
    /** 排队条：把还没发出去的消息以小字列在输入框上边，可点后面 ✕ 撤销 */
    private void renderQueueBar() {
        if (queueBar == null) return;
        if (curTaskId == null || !curTaskId.startsWith("amoo:")) {
            if (lastQueueSig.length() > 0) {
                lastQueueSig = "";
                queueBar.removeAllViews();
            }
            queueBar.setVisibility(View.GONE);
            return;
        }
        final String key = curTaskId.substring(5);
        org.json.JSONArray items = AmooQueue.list(key);
        StringBuilder sigb = new StringBuilder();
        for (int i = 0; i < items.length(); i++) {
            JSONObject o = items.optJSONObject(i);
            if (o != null) sigb.append(o.optString("id", "")).append('|').append(o.optString("err", "")).append('\u0001');
        }
        String sig = sigb.toString();
        if (sig.equals(lastQueueSig)) return;   // 没变化就不重画，免得一直闪
        lastQueueSig = sig;
        queueBar.removeAllViews();
        if (items.length() == 0) {
            queueBar.setVisibility(View.GONE);
            return;
        }
        queueBar.setVisibility(View.VISIBLE);
        for (int i = 0; i < items.length(); i++) {
            JSONObject o = items.optJSONObject(i);
            if (o == null) continue;
            final String qid = o.optString("id", "");
            String tx = o.optString("text", "");
            if (tx.length() > 30) tx = tx.substring(0, 30) + "…";

            LinearLayout row = new LinearLayout(this);
            row.setOrientation(LinearLayout.HORIZONTAL);
            row.setGravity(Gravity.CENTER_VERTICAL);
            row.setPadding(dp(10), dp(3), dp(6), dp(3));

            String qerr = o.optString("err", "");
            TextView tv = new TextView(this);
            if (qerr.length() > 0) {
                if (qerr.length() > 24) qerr = qerr.substring(0, 24) + "…";
                tv.setText("发送没成功，重试中 · " + tx + "（" + qerr + "）");
            } else {
                tv.setText("排队中 · " + tx);
            }
            tv.setTextColor(0xFF8A93A5);
            tv.setTextSize(11);
            tv.setSingleLine(true);
            tv.setEllipsize(android.text.TextUtils.TruncateAt.END);
            row.addView(tv, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

            TextView x = new TextView(this);
            x.setText("✕");
            x.setTextColor(0xFF9AA4B6);
            x.setTextSize(13);
            x.setPadding(dp(8), dp(2), dp(8), dp(2));
            x.setOnClickListener(new View.OnClickListener() {
                public void onClick(View v) {
                    AmooQueue.cancel(key, qid);
                    Toast.makeText(MainActivity.this, "已撤销这条", Toast.LENGTH_SHORT).show();
                    renderQueueBar();
                }
            });
            row.addView(x);
            queueBar.addView(row);
        }
    }

    /** 右上角「+」：直接在 Amoo 里开一个新任务（新会话），不是在列表上刷新 */
    private void newAmooTask() {
        final EditText et = new EditText(this);
        et.setHint("要 Amoo 做什么");
        et.setTextSize(14);
        et.setTextColor(Color.WHITE);
        et.setHintTextColor(0xFF5F6878);
        et.setSingleLine(true);
        et.setPadding(dp(14), dp(10), dp(14), dp(10));

        new android.app.AlertDialog.Builder(this)
                .setTitle("新建任务")
                .setView(et)
                .setNegativeButton("取消", null)
                .setPositiveButton("开始", new android.content.DialogInterface.OnClickListener() {
                    public void onClick(android.content.DialogInterface d, int w) {
                        String t = et.getText().toString().trim();
                        if (t.length() == 0) {
                            Toast.makeText(MainActivity.this, "内容不能为空", Toast.LENGTH_SHORT).show();
                            return;
                        }
                        startAmooTask(t);
                    }
                }).show();
    }

    /** 用新会话跑一条新任务，建完刷新列表并打开它 */
    private void startAmooTask(final String text) {
        final String key = "agent:main:" + java.util.UUID.randomUUID().toString();
        Toast.makeText(this, "已新建任务", Toast.LENGTH_SHORT).show();
        AmooQueue.fastSend(this, key, text, "phone");
        ui.postDelayed(new Runnable() {
            public void run() {
                loadAmooSessions();
                ui.postDelayed(new Runnable() {
                    public void run() {
                        JSONObject o = new JSONObject();
                        try {
                            o.put("id", "amoo:" + key);
                            o.put("title", text.length() > 20 ? text.substring(0, 20) : text);
                            o.put("status", "doing");
                            o.put("source", "amoo");
                            openTask(o);
                        } catch (Exception ignored) {
                        }
                    }
                }, 1200);
            }
        }, 800);
    }

    private void newTaskDialog() {
        if (activeDevice.length() == 0) {
            // 没手动点设备就先自动挑一台在线设备，别让「+」看着像没反应
            pickDefaultDevice();
        }
        if (activeDevice.length() == 0) {
            Toast.makeText(this, "先在上面点一台电脑", Toast.LENGTH_SHORT).show();
            return;
        }
        final EditText et = new EditText(this);
        et.setHint("要电脑做什么");
        et.setTextSize(14);
        et.setTextColor(Color.WHITE);
        et.setHintTextColor(0xFF5F6878);
        et.setSingleLine(true);
        et.setPadding(dp(14), dp(10), dp(14), dp(10));

        new android.app.AlertDialog.Builder(this)
                .setTitle("新建任务 · " + activeDeviceName)
                .setView(et)
                .setNegativeButton("取消", null)
                .setPositiveButton("创建", new android.content.DialogInterface.OnClickListener() {
                    public void onClick(android.content.DialogInterface d, int w) {
                        String t = et.getText().toString().trim();
                        if (t.length() == 0) {
                            Toast.makeText(MainActivity.this, "任务内容不能为空", Toast.LENGTH_SHORT).show();
                            return;
                        }
                        createTask(t);
                    }
                }).show();
    }

    /** 把新任务派给当前电脑，成功后刷新列表 */
    private void createTask(final String title) {
        Toast.makeText(this, "已发给 " + activeDeviceName, Toast.LENGTH_SHORT).show();
        new Thread(new Runnable() {
            public void run() {
                try {
                    JSONObject b = new JSONObject();
                    b.put("device", activeDevice);
                    b.put("title", title);
                    b.put("detail", title);
                    b.put("source", "phone");
                    final JSONObject j = ApiClient.post(MainActivity.this, "/api/tasks", b);
                    ui.post(new Runnable() {
                        public void run() {
                            if (!j.optBoolean("ok", true)) {
                                Toast.makeText(MainActivity.this,
                                        j.optString("error", "没建成"), Toast.LENGTH_SHORT).show();
                                return;
                            }
                            loadTasks();
                        }
                    });
                } catch (final Exception e) {
                    ui.post(new Runnable() {
                        public void run() {
                            Toast.makeText(MainActivity.this, "创建失败：" + shortErr(e), Toast.LENGTH_LONG).show();
                        }
                    });
                }
            }
        }).start();
    }

    /** 两个列表（Amoo 对话 / 控制电脑的任务）读的是同一份会话，改哪儿都同步 */
    private void refreshSessionLists() {
        loadAmooSessions();
        loadTasks();
    }

    /** 控制电脑的任务列表：读的是选中的那台电脑上的任务，不是手机自己的 Amoo 会话 */
    private void loadTasks() {
        if (taskBox == null) return;
        if (activeDevice.length() == 0) {
            taskBox.removeAllViews();
            if (tvTaskTitle != null) tvTaskTitle.setText("先在上面点一台电脑");
            return;
        }
        new Thread(new Runnable() {
            public void run() {
                try {
                    final JSONObject j = ApiClient.getQ(MainActivity.this, "/api/tasks", "device", activeDevice);
                    ui.post(new Runnable() {
                        public void run() { applyTasks(j); }
                    });
                } catch (final Exception e) {
                    ui.post(new Runnable() {
                        public void run() {
                            if (tvTaskTitle != null) tvTaskTitle.setText("读取失败：" + shortErr(e));
                            taskBox.removeAllViews();
                        }
                    });
                }
            }
        }).start();
    }

    private void applyTasks(JSONObject j) {
        tasks.clear();
        JSONArray arr = j.optJSONArray("tasks");
        if (arr != null) {
            for (int i = 0; i < arr.length(); i++) {
                JSONObject o = arr.optJSONObject(i);
                if (o != null) tasks.add(o);
            }
        }
        tvTaskTitle.setText(activeDeviceName + " · " + tasks.size() + " 条任务");

        taskBox.removeAllViews();
        if (tasks.isEmpty()) {
            TextView empty = new TextView(this);
            empty.setText("这台电脑还没有任务");
            empty.setTextColor(MUTED);
            empty.setTextSize(12);
            empty.setPadding(0, dp(8), 0, dp(4));
            taskBox.addView(empty);
            return;
        }
        for (int i = 0; i < tasks.size(); i++) {
            final JSONObject o = tasks.get(i);
            String title = o.optString("title", "未命名任务");
            boolean pinned = o.optBoolean("pinned", false);

            LinearLayout row = new LinearLayout(this);
            row.setOrientation(LinearLayout.HORIZONTAL);
            row.setGravity(Gravity.CENTER_VERTICAL);
            row.setPadding(dp(12), dp(11), dp(8), dp(11));

            GradientDrawable bg = new GradientDrawable();
            bg.setColor(0xFF1C2027);
            bg.setCornerRadius(dp(9));
            bg.setStroke(1, LINE);
            row.setBackground(bg);

            LinearLayout body = new LinearLayout(this);
            body.setOrientation(LinearLayout.VERTICAL);
            row.addView(body, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

            TextView ttl = new TextView(this);
            ttl.setText(title);
            ttl.setTextColor(TEXT);
            ttl.setTextSize(13);
            body.addView(ttl);

            if (pinned) {
                TextView tag = new TextView(this);
                tag.setText("置顶");
                tag.setTextColor(0xFF8BA0C0);
                tag.setTextSize(10);
                tag.setPadding(0, dp(2), 0, 0);
                body.addView(tag);
            }

            // 执行中的任务：标出正在由谁执行
            String runTxt = executorsText(o, o.optString("status", "pending"));
            if (runTxt.indexOf("执行中") >= 0) {
                TextView et = new TextView(this);
                et.setText(runTxt.replace(" · ", ""));
                et.setTextColor(0xFF7FD0A0);
                et.setTextSize(10);
                et.setPadding(0, dp(2), 0, 0);
                body.addView(et);
            }

            // 右侧三个点：置顶 / 改名 / 删除
            TextView more = new TextView(this);
            more.setText("⋯");
            more.setTextColor(MUTED);
            more.setTextSize(18);
            more.setGravity(Gravity.CENTER);
            more.setPadding(dp(10), dp(2), dp(10), dp(2));
            more.setOnClickListener(new View.OnClickListener() {
                public void onClick(View v) { taskItemMenu(o); }
            });
            row.addView(more);

            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            lp.topMargin = dp(7);
            taskBox.addView(row, lp);

            row.setOnClickListener(new View.OnClickListener() {
                public void onClick(View v) { openTask(o); }
            });
        }
    }

    /** 任务右侧三点菜单 */
    private void taskItemMenu(final JSONObject o) {
        final String id = o.optString("id", "");
        final String title = o.optString("title", "");
        final boolean pinned = o.optBoolean("pinned", false);
        final String[] items = new String[]{pinned ? "取消置顶" : "置顶", "改名", "删除"};

        new android.app.AlertDialog.Builder(this)
                .setTitle(title.length() == 0 ? "任务" : title)
                .setItems(items, new android.content.DialogInterface.OnClickListener() {
                    public void onClick(android.content.DialogInterface d, int which) {
                        if (which == 0) {
                            taskEdit(id, null, !pinned);
                        } else if (which == 1) {
                            renameTaskDialog(id, title);
                        } else {
                            new android.app.AlertDialog.Builder(MainActivity.this)
                                    .setMessage("删除「" + title + "」？")
                                    .setNegativeButton("取消", null)
                                    .setPositiveButton("删除", new android.content.DialogInterface.OnClickListener() {
                                        public void onClick(android.content.DialogInterface d2, int w2) {
                                            deleteTask(id);
                                        }
                                    }).show();
                        }
                    }
                }).show();
    }

    private void renameTaskDialog(final String id, final String old) {
        final EditText et = new EditText(this);
        et.setText(old);
        et.setSingleLine(true);
        et.setTextSize(14);
        et.setTextColor(Color.WHITE);
        et.setSelection(et.getText().length());
        et.setPadding(dp(14), dp(10), dp(14), dp(10));
        new android.app.AlertDialog.Builder(this)
                .setTitle("改名")
                .setView(et)
                .setNegativeButton("取消", null)
                .setPositiveButton("保存", new android.content.DialogInterface.OnClickListener() {
                    public void onClick(android.content.DialogInterface d, int w) {
                        String nv = et.getText().toString().trim();
                        if (nv.length() == 0 || nv.equals(old)) return;
                        taskEdit(id, nv, null);
                    }
                }).show();
    }

    /** 改名 / 置顶，传 null 表示不动那一项 */
    private void taskEdit(final String id, final String newTitle, final Boolean pinned) {
        final String dev = activeDevice;
        new Thread(new Runnable() {
            public void run() {
                try {
                    JSONObject b = new JSONObject();
                    b.put("device", dev);
                    b.put("id", id);
                    if (newTitle != null) b.put("title", newTitle);
                    if (pinned != null) b.put("pinned", pinned.booleanValue());
                    final JSONObject j = ApiClient.post(MainActivity.this, "/api/tasks/update", b);
                    ui.post(new Runnable() {
                        public void run() {
                            if (!j.optBoolean("ok", true)) {
                                Toast.makeText(MainActivity.this,
                                        j.optString("error", "操作失败"), Toast.LENGTH_SHORT).show();
                                return;
                            }
                            loadTasks();
                        }
                    });
                } catch (final Exception e) {
                    ui.post(new Runnable() {
                        public void run() {
                            Toast.makeText(MainActivity.this, "操作失败：" + shortErr(e), Toast.LENGTH_LONG).show();
                        }
                    });
                }
            }
        }).start();
    }

    private void deleteTask(final String id) {
        // Amoo 会话：任务列表和 Amoo 对话是同一批数据的两张脸，删任务要连会话一起处理
        if (id != null && id.startsWith("amoo:")) {
            deleteAmooTask(id.substring(5));
            return;
        }
        final String dev = activeDevice;
        new Thread(new Runnable() {
            public void run() {
                try {
                    JSONObject b = new JSONObject();
                    b.put("device", dev);
                    b.put("id", id);
                    final JSONObject j = ApiClient.post(MainActivity.this, "/api/tasks/delete", b);
                    ui.post(new Runnable() {
                        public void run() {
                            if (!j.optBoolean("ok", true)) {
                                Toast.makeText(MainActivity.this,
                                        j.optString("error", "删除失败"), Toast.LENGTH_SHORT).show();
                                return;
                            }
                            Toast.makeText(MainActivity.this, "已删除", Toast.LENGTH_SHORT).show();
                            loadTasks();
                        }
                    });
                } catch (final Exception e) {
                    ui.post(new Runnable() {
                        public void run() {
                            Toast.makeText(MainActivity.this, "删除失败：" + shortErr(e), Toast.LENGTH_LONG).show();
                        }
                    });
                }
            }
        }).start();
    }

    /** 删除来自 Amoo 的任务：先删 Amoo 那边的会话，再本机隐藏，保证列表里立刻消失 */
    private void deleteAmooTask(final String key) {
        if (key == null || key.length() == 0) return;
        new Thread(new Runnable() {
            public void run() {
                final org.json.JSONObject r = LocalServer.amooDelete(MainActivity.this, key);
                final boolean busOk = r.optBoolean("ok", false);
                // 会话删不掉也要在本机隐藏，否则用户点完删除界面上还挂着
                AmooMeta.put(MainActivity.this, key, "hidden", true);
                ui.post(new Runnable() {
                    public void run() {
                        amooCache.remove("amoo:" + key);
                        amooCache.remove(key);
                        if (curTaskId != null && curTaskId.equals("amoo:" + key)) {
                            curTaskId = null;
                            ui.removeCallbacks(amooTick);
                            if (rootTask != null) rootTask.setVisibility(View.GONE);
                        }
                        refreshSessionLists();
                        if (busOk) {
                            Toast.makeText(MainActivity.this, "已删除", Toast.LENGTH_SHORT).show();
                        } else {
                            Toast.makeText(MainActivity.this,
                                    "已从列表移除，Amoo 那边没删掉：" + r.optString("error", ""),
                                    Toast.LENGTH_LONG).show();
                        }
                    }
                });
            }
        }).start();
    }

    /** 聊天页正在读设备的标记，防止连续点几下叠出重复卡片 */
    private boolean chatLoading = false;

    private void loadChat() {
        if (chatLoading) return;
        chatLoading = true;
        tvChat.setText("正在读取…");
        chatRow.removeAllViews();
        // 先放一个「公共聊天」卡片
        chatRow.addView(chatCard("公共聊天", "所有设备都在这里", "public", "公共聊天", true));
        new Thread(new Runnable() {
            public void run() {
                try {
                    final JSONObject j = new JSONObject(ApiClient.get2(MainActivity.this, "/api/devices",
                            "self=" + android.net.Uri.encode(Prefs.device(MainActivity.this))));
                    ui.post(new Runnable() {
                        public void run() {
                            JSONArray arr = j.optJSONArray("devices");
                            int n = 0;
                            java.util.Set<String> seen = new java.util.HashSet<String>();
                            String selfName = Prefs.device(MainActivity.this);
                            if (arr != null) {
                                for (int i = 0; i < arr.length(); i++) {
                                    JSONObject d = arr.optJSONObject(i);
                                    if (d == null) continue;
                                    if (!d.optBoolean("online", true)) continue;
                                    String role = d.optString("role", "");
                                    String name = d.optString("name", "设备");
                                    // 自己不出现在聊天列表里
                                    if (name.equalsIgnoreCase(selfName)) continue;
                                    // 同一台设备可能内网外网各来一条，按名字和 id 都去重
                                    String key = name.trim().toLowerCase();
                                    if (!seen.add(key)) continue;
                                    if (!seen.add("#" + d.optString("id", ""))) continue;
                                    String kind = "phone".equals(role) ? "手机" : "电脑";
                                    chatRow.addView(chatCard(name, kind + " · 在线",
                                            d.optString("id", ""), name, false));
                                    n++;
                                }
                            }
                            tvChat.setText(n == 0 ? "还没有别的设备在线" : "点一个开始聊天");
                            chatLoading = false;
                        }
                    });
                } catch (final Exception e) {
                    ui.post(new Runnable() {
                        public void run() {
                            chatLoading = false;
                            tvChat.setText("读取失败：" + shortErr(e));
                        }
                    });
                }
            }
        }).start();
    }

    private LinearLayout chatCard(String name, String sub, final String peer, final String peerName, boolean isPublic) {
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.HORIZONTAL);
        box.setGravity(Gravity.CENTER_VERTICAL);
        box.setPadding(dp(10), dp(8), dp(14), dp(8));

        GradientDrawable bg = new GradientDrawable();
        bg.setColor(0xFF1C2027);
        bg.setCornerRadius(dp(10));
        bg.setStroke(1, LINE);
        box.setBackground(bg);

        TextView icon = new TextView(this);
        icon.setText(isPublic ? "群" : "·");
        icon.setTextColor(0xFF0B0D11);
        icon.setTextSize(9);
        icon.setTypeface(null, Typeface.BOLD);
        icon.setGravity(Gravity.CENTER);
        GradientDrawable ib = new GradientDrawable();
        ib.setColor(isPublic ? 0xFFC9B4FF : 0xFF7EE2B8);
        ib.setCornerRadius(dp(7));
        icon.setBackground(ib);
        icon.setWidth(dp(26));
        icon.setHeight(dp(26));
        box.addView(icon);

        LinearLayout col = new LinearLayout(this);
        col.setOrientation(LinearLayout.VERTICAL);
        col.setPadding(dp(8), 0, 0, 0);
        TextView nm = new TextView(this);
        nm.setText(name);
        nm.setTextColor(TEXT);
        nm.setTextSize(12);
        nm.setSingleLine(true);
        nm.setEllipsize(android.text.TextUtils.TruncateAt.END);
        nm.setMaxWidth(dp(150));
        col.addView(nm);
        TextView sb = new TextView(this);
        sb.setText(sub);
        sb.setTextColor(MUTED);
        sb.setTextSize(10);
        sb.setPadding(0, dp(2), 0, 0);
        col.addView(sb);
        box.addView(col);

        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.rightMargin = dp(8);

        box.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) {
                chatPeer = peer;
                chatPeerName = peerName;
                openChat();
            }
        });
        box.setLayoutParams(lp);
        return box;
    }

    /* ================= 任务详情对话 ================= */

    private void buildTaskPage() {
        rootTask.setPadding(0, dp(8), 0, 0);

        LinearLayout bar = new LinearLayout(this);
        bar.setOrientation(LinearLayout.HORIZONTAL);
        bar.setGravity(Gravity.CENTER_VERTICAL);

        Button back = smallButton("返回");
        back.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) { showPage(0); }
        });
        bar.addView(back);

        TextView cap = new TextView(this);
        cap.setText("任务详情");
        cap.setTextColor(TEXT);
        cap.setTextSize(15);
        cap.setTypeface(null, Typeface.BOLD);
        cap.setPadding(dp(12), 0, 0, 0);
        bar.addView(cap, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        rootTask.addView(bar);

        // 撑满剩余高度：卡片 weight=1，内部对话区自己滚动
        LinearLayout c = new LinearLayout(this);
        c.setOrientation(LinearLayout.VERTICAL);
        c.setBackgroundColor(BG);
        c.setPadding(dp(10), 0, dp(10), 0);
        LinearLayout.LayoutParams clp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f);
        clp.topMargin = dp(4);
        rootTask.addView(c, clp);

        LinearLayout chatTitleRow = new LinearLayout(this);
        chatTitleRow.setOrientation(LinearLayout.HORIZONTAL);
        chatTitleRow.setGravity(Gravity.CENTER_VERTICAL);
        TextView ct = new TextView(this);
        ct.setText("对话");
        ct.setTextColor(TEXT);
        ct.setTextSize(14);
        ct.setTypeface(null, Typeface.BOLD);
        chatTitleRow.addView(ct, new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        voiceLoopBtn = smallButton("连续对话");
        voiceLoopBtn.setTextSize(11.5f);
        voiceLoopBtn.setPadding(dp(10), dp(5), dp(10), dp(5));
        voiceLoopBtn.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) { toggleVoiceLoop(); }
        });
        chatTitleRow.addView(voiceLoopBtn);
        c.addView(chatTitleRow);

        tvTaskTitle2 = hint(c, "");
        tvTaskSub = hint(c, "");
        taskChat = new LinearLayout(this);
        taskChat.setOrientation(LinearLayout.VERTICAL);
        taskChat.setPadding(0, dp(8), 0, dp(8));
        svTaskChat = new ScrollView(this);
        svTaskChat.setVerticalScrollBarEnabled(false);
        svTaskChat.addView(taskChat);
        svTaskChat.setOnScrollChangeListener(new View.OnScrollChangeListener() {
            public void onScrollChange(View v, int sx, int sy, int ox, int oy) {
                // 用户自己往上翻就停住，翻回底部再恢复跟随
                if (taskChat == null) return;
                int limit = taskChat.getHeight() - svTaskChat.getHeight();
                chatAutoScroll = limit <= 0 || sy >= limit - dp(80);
            }
        });
        c.addView(svTaskChat, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        // 输入框：附件 / 图片 / 输入 / 发送（跟电脑端一样）
        attachBar = new LinearLayout(this);
        attachBar.setOrientation(LinearLayout.VERTICAL);
        attachBar.setPadding(0, dp(10), 0, 0);
        attachBar.setVisibility(View.GONE);
        c.addView(attachBar);

        queueBar = new LinearLayout(this);
        queueBar.setOrientation(LinearLayout.VERTICAL);
        queueBar.setPadding(0, dp(2), 0, dp(2));
        queueBar.setVisibility(View.GONE);
        c.addView(queueBar);

        authBar = new LinearLayout(this);
        authBar.setOrientation(LinearLayout.VERTICAL);
        authBar.setPadding(0, dp(6), 0, dp(2));
        authBar.setVisibility(View.GONE);
        c.addView(authBar);

        LinearLayout tools = new LinearLayout(this);
        tools.setOrientation(LinearLayout.HORIZONTAL);
        tools.setGravity(Gravity.CENTER_VERTICAL);
        tools.setBackgroundColor(0xFF14171E);
        tools.setPadding(dp(6), dp(8), dp(6), dp(8));
        buildEmojiBar(c);   // 表情面板在输入行上面，点表情按钮展开
        LinearLayout.LayoutParams tpl = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        tpl.topMargin = dp(6);
        c.addView(tools, tpl);

        etTaskInput = new EditText(this);
        etTaskInput.setHint("接着这条任务说");
        etTaskInput.setTextSize(13);
        etTaskInput.setTextColor(Color.WHITE);
        etTaskInput.setHintTextColor(0xFF5F6878);
        etTaskInput.setSingleLine(false);
        etTaskInput.setMaxLines(5);
        etTaskInput.setHorizontallyScrolling(false);
        etTaskInput.setMinHeight(dp(38));
        etTaskInput.setMaxHeight(dp(150));
        etTaskInput.setPadding(dp(10), dp(8), dp(10), dp(8));
        GradientDrawable ibg = new GradientDrawable();
        ibg.setColor(0xFF1C2027);
        ibg.setCornerRadius(dp(9));
        ibg.setStroke(1, LINE);
        etTaskInput.setBackground(ibg);
        tools.addView(etTaskInput, new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        // 输入框右侧：上传附件（一个加号）
        tools.addView(attachPlus(), plusLp());
        tools.addView(micButton(), plusLp());

        // 一有内容右边就冒出「发送」
        taskSendBtn = new Button(this);
        taskSendBtn.setText("发送");
        taskSendBtn.setAllCaps(false);
        taskSendBtn.setTextSize(13);
        taskSendBtn.setTextColor(Color.WHITE);
        GradientDrawable tsb = new GradientDrawable();
        tsb.setColor(BLUE);
        tsb.setCornerRadius(dp(8));
        taskSendBtn.setBackground(tsb);
        taskSendBtn.setPadding(dp(10), 0, dp(10), 0);
        taskSendBtn.setVisibility(View.GONE);
        taskSendBtn.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) { sendTaskMsg(); }
        });
        LinearLayout.LayoutParams tslp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, dp(32));
        tslp.leftMargin = dp(6);
        tools.addView(taskSendBtn, tslp);

        etTaskInput.addTextChangedListener(new android.text.TextWatcher() {
            public void beforeTextChanged(CharSequence cs, int a, int b, int c) {}
            public void onTextChanged(CharSequence cs, int a, int b, int c) {}
            public void afterTextChanged(android.text.Editable e) {
                if (taskSendBtn == null) return;
                boolean has = e != null && e.toString().trim().length() > 0;
                taskSendBtn.setVisibility(has ? View.VISIBLE : View.GONE);
            }
        });

        // 键盘回车直接发
        etTaskInput.setImeOptions(android.view.inputmethod.EditorInfo.IME_ACTION_SEND);
        etTaskInput.setInputType(android.text.InputType.TYPE_CLASS_TEXT
                | android.text.InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
                | android.text.InputType.TYPE_TEXT_FLAG_MULTI_LINE);
        etTaskInput.setOnEditorActionListener(new TextView.OnEditorActionListener() {
            public boolean onEditorAction(TextView v, int actionId, android.view.KeyEvent e) {
                if (actionId == android.view.inputmethod.EditorInfo.IME_ACTION_SEND
                        || (e != null && e.getKeyCode() == android.view.KeyEvent.KEYCODE_ENTER)) {
                    sendTaskMsg();
                    return true;
                }
                return false;
            }
        });
    }

    /* ---- 任务详情里的附件与发送 ---- */

    /** 统一入口：不区分图片/文件，选完按 MIME 自动判断 */
    private void pickAny() {
        attachTarget = (rootChat != null && rootChat.getVisibility() == View.VISIBLE) ? "chat" : "task";
        Intent it = new Intent(Intent.ACTION_GET_CONTENT);
        it.addCategory(Intent.CATEGORY_OPENABLE);
        it.setType("*/*");
        try {
            startActivityForResult(Intent.createChooser(it, "选图片或文件"), REQ_ANY);
        } catch (Exception e) {
            Toast.makeText(this, "没有可用的文件管理器", Toast.LENGTH_SHORT).show();
        }
    }

    private void pickFile(final boolean isImg) {
        attachTarget = (rootChat != null && rootChat.getVisibility() == View.VISIBLE) ? "chat" : "task";
        Intent it = new Intent(Intent.ACTION_GET_CONTENT);
        it.addCategory(Intent.CATEGORY_OPENABLE);
        it.setType(isImg ? "image/*" : "*/*");
        try {
            startActivityForResult(Intent.createChooser(it, isImg ? "选一张图片" : "选一个文件"), isImg ? REQ_IMG : REQ_FILE);
        } catch (Exception e) {
            Toast.makeText(this, "没有可用的选择器", Toast.LENGTH_SHORT).show();
        }
    }

    /** 电脑端点「控制」时调这里：界面在前台就直接弹授权，在后台就先发个通知 */
    static void requestCastPermission() {
        MainActivity a = curAct == null ? null : curAct.get();
        if (Cast.isRunning()) return;
        if (a != null && !a.isFinishing()) {
            final MainActivity fa = a;
            a.ui.post(new Runnable() {
                public void run() { fa.askCastPermission(); }
            });
            return;
        }
        // 界面不在：发通知，点一下进来就会弹授权
        wantCast = true;
        try {
            MainActivity.notifyNeedCast(App.get());
        } catch (Throwable ignored) {
        }
    }

    static void notifyNeedCast(android.content.Context c) {
        try {
            android.app.NotificationManager nm =
                    (android.app.NotificationManager) c.getSystemService(android.content.Context.NOTIFICATION_SERVICE);
            if (nm == null) return;
            String ch = "steplink_cast_req";
            if (android.os.Build.VERSION.SDK_INT >= 26) {
                android.app.NotificationChannel cc = new android.app.NotificationChannel(
                        ch, "投屏请求", android.app.NotificationManager.IMPORTANCE_HIGH);
                nm.createNotificationChannel(cc);
            }
            android.content.Intent it = new android.content.Intent(c, MainActivity.class);
            it.setFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK | android.content.Intent.FLAG_ACTIVITY_SINGLE_TOP);
            it.putExtra("auto_cast", true);
            android.app.PendingIntent pi = android.app.PendingIntent.getActivity(
                    c, 91, it, android.app.PendingIntent.FLAG_UPDATE_CURRENT
                            | (android.os.Build.VERSION.SDK_INT >= 23 ? android.app.PendingIntent.FLAG_IMMUTABLE : 0));
            android.app.Notification n;
            if (android.os.Build.VERSION.SDK_INT >= 26) {
                n = new android.app.Notification.Builder(c, ch)
                        .setContentTitle("电脑想看手机画面")
                        .setContentText("点这里允许一次，之后电脑端随时能看")
                        .setSmallIcon(android.R.drawable.stat_sys_upload_done)
                        .setContentIntent(pi)
                        .setAutoCancel(true)
                        .build();
            } else {
                n = new android.app.Notification.Builder(c)
                        .setContentTitle("电脑想看手机画面")
                        .setContentText("点这里允许一次")
                        .setSmallIcon(android.R.drawable.stat_sys_upload_done)
                        .setContentIntent(pi)
                        .setAutoCancel(true)
                        .build();
            }
            nm.notify(4331, n);
        } catch (Throwable ignored) {
        }
    }

    /** 真正拉起系统投屏授权弹窗 */
    private void askCastPermission() {
        if (Cast.isRunning()) { paintCastBtn(); return; }
        Intent it = Cast.requestIntent(this);
        if (it == null) {
            Toast.makeText(this, "这台设备不支持投屏", Toast.LENGTH_SHORT).show();
            return;
        }
        try {
            startActivityForResult(it, REQ_CAST);
        } catch (Throwable e) {
            Toast.makeText(this, "拉起授权失败：" + e.getClass().getSimpleName(), Toast.LENGTH_LONG).show();
        }
    }

    @Override
    protected void onActivityResult(int req, int res, Intent data) {
        super.onActivityResult(req, res, data);
        if (req == REQ_CAST) {
            if (res == RESULT_OK && data != null) {
                // Android 14：必须交给 mediaProjection 类型的前台服务去开，直接开会抛异常
                Intent svc = new Intent(this, CastService.class);
                svc.putExtra(CastService.EXTRA_CODE, res);
                svc.putExtra(CastService.EXTRA_DATA, data);
                try {
                    if (android.os.Build.VERSION.SDK_INT >= 26) {
                        startForegroundService(svc);
                    } else {
                        startService(svc);
                    }
                } catch (Throwable e) {
                    Toast.makeText(this, "投屏服务启动失败：" + e.getClass().getSimpleName(),
                            Toast.LENGTH_LONG).show();
                }
                ui.postDelayed(new Runnable() {
                    public void run() { paintCastBtn(); }
                }, 1200);
            } else {
                Toast.makeText(this, "没有授权投屏", Toast.LENGTH_SHORT).show();
            }
            paintCastBtn();
            return;
        }
        if (req == REQ_CAM) {
            if (res == RESULT_OK && camUri != null) uploadPicked(camUri, true);
            camUri = null;
            return;
        }
        if (res != RESULT_OK || data == null || data.getData() == null) return;
        final Uri uri = data.getData();
        boolean isImg = req == REQ_IMG;
        if (req == REQ_ANY) {
            String mime = null;
            try {
                mime = getContentResolver().getType(uri);
            } catch (Exception ignored) {}
            isImg = mime != null && mime.toLowerCase().startsWith("image/");
        }
        uploadPicked(uri, isImg);
    }

    /** 选完/拍完统一走这里：传到手机端再作为附件 */
    private void uploadPicked(final Uri uri, final boolean isImg) {
        Toast.makeText(this, "正在上传…", Toast.LENGTH_SHORT).show();
        new Thread(new Runnable() {
            public void run() {
                try {
                    String name = pickName(uri, isImg);
                    byte[] bytes = readUri(uri);
                    final JSONObject j = ApiClient.upload(MainActivity.this, isImg ? "图片" : "下载", name, bytes);
                    ui.post(new Runnable() {
                        public void run() {
                            if (!j.optBoolean("ok", false)) {
                                Toast.makeText(MainActivity.this, "上传失败", Toast.LENGTH_SHORT).show();
                                return;
                            }
                            String stored = j.optString("path", name);
                            if ("chat".equals(attachTarget)) {
                                chatAttach.add(stored);
                                renderChatAttach();
                            } else {
                                attach.add(stored);
                                renderAttach();
                            }
                            if (isImg) {
                                // 顺手传一份到中转站，拿个直链，发消息时带出去
                                final String[] box = new String[]{""};
                                final byte[] raw = bytes;
                                Thread ft = new Thread(new Runnable() {
                                    public void run() {
                                        try {
                                            byte[] small = FtpUpload.shrink(raw, 1600, 85);
                                            String url = FtpUpload.put(
                                                    "img-" + System.currentTimeMillis() + ".jpg", small);
                                            if (url.length() > 0) attachUrls.put(name, url);
                                        } catch (Throwable ignored) {
                                        }
                                    }
                                });
                                ft.start();
                                try { ft.join(15000); } catch (Throwable ignored) {}
                                String u = attachUrls.get(name);
                                if (u != null) attachUrls.put(stored, u);
                            }
                            Toast.makeText(MainActivity.this, "已添加", Toast.LENGTH_SHORT).show();
                        }
                    });
                } catch (final Exception e) {
                    ui.post(new Runnable() {
                        public void run() {
                            Toast.makeText(MainActivity.this, "上传失败：" + shortErr(e), Toast.LENGTH_LONG).show();
                        }
                    });
                }
            }
        }).start();
    }

    private String pickName(Uri uri, boolean isImg) {
        String name = null;
        try {
            android.database.Cursor c = getContentResolver().query(uri, null, null, null, null);
            if (c != null) {
                int i = c.getColumnIndex(android.provider.OpenableColumns.DISPLAY_NAME);
                if (c.moveToFirst() && i >= 0) name = c.getString(i);
                c.close();
            }
        } catch (Exception ignored) {}
        if (name == null || name.length() == 0) {
            name = (isImg ? "图片-" : "附件-") + System.currentTimeMillis() + (isImg ? ".jpg" : ".bin");
        }
        return name;
    }

    private byte[] readUri(Uri uri) throws Exception {
        InputStream is = getContentResolver().openInputStream(uri);
        java.io.ByteArrayOutputStream bos = new java.io.ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        int n;
        while ((n = is.read(buf)) > 0) bos.write(buf, 0, n);
        is.close();
        return bos.toByteArray();
    }

    private void renderAttach() {
        if (attachBar == null) return;
        attachBar.removeAllViews();
        if (attach.isEmpty()) {
            attachBar.setVisibility(View.GONE);
            return;
        }
        attachBar.setVisibility(View.VISIBLE);
        LinearLayout line = new LinearLayout(this);
        line.setOrientation(LinearLayout.HORIZONTAL);
        line.setGravity(Gravity.CENTER_VERTICAL);
        for (int i = 0; i < attach.size(); i++) {
            final int idx = i;
            String p = attach.get(i);
            String base = p;
            int cut = Math.max(base.lastIndexOf('/'), base.lastIndexOf('\\'));
            if (cut >= 0) base = base.substring(cut + 1);

            LinearLayout chip = new LinearLayout(this);
            chip.setOrientation(LinearLayout.HORIZONTAL);
            chip.setGravity(Gravity.CENTER_VERTICAL);
            chip.setPadding(dp(10), dp(5), dp(8), dp(5));
            GradientDrawable cb = new GradientDrawable();
            cb.setColor(0xFF1C2027);
            cb.setCornerRadius(dp(999));
            cb.setStroke(1, LINE);
            chip.setBackground(cb);

            TextView tv = new TextView(this);
            tv.setText("📎 " + base);
            tv.setTextColor(0xFFC3CCDA);
            tv.setTextSize(11);
            chip.addView(tv);

            TextView x = new TextView(this);
            x.setText("  ×");
            x.setTextColor(MUTED);
            x.setTextSize(12);
            chip.addView(x);
            chip.setOnClickListener(new View.OnClickListener() {
                public void onClick(View v) {
                    attach.remove(idx);
                    renderAttach();
                }
            });
            LinearLayout.LayoutParams clp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            clp.rightMargin = dp(6);
            line.addView(chip, clp);
        }
        attachBar.addView(line);
    }

    /* ===== 任务详情里的语音发送：说出来，识别成文字，直接发 ===== */

    /* ===== 连续对话：跟真人说话一样，说完自动发、回完自动念、念完接着听 ===== */

    private void toggleVoiceLoop() {
        if (voiceLoop) {
            stopVoiceLoop();
            return;
        }
        if (curTaskId == null || !curTaskId.startsWith("amoo:")) {
            Toast.makeText(this, "连续对话只对 Amoo 对话有用，这条任务的回复读不回来", Toast.LENGTH_LONG).show();
            return;
        }
        if (!offlineVoiceReady() && !android.speech.SpeechRecognizer.isRecognitionAvailable(this)) {
            String tip = SherpaVoice.ttsFilesReady(this)
                    ? "还差识别模型（25MB）：设置 → 权限 → 第 5 项「离线语音包」，点一下补齐"
                    : "语音包还没下：设置 → 权限 → 第 5 项「离线语音包」，下完再点";
            Toast.makeText(this, tip, Toast.LENGTH_LONG).show();
            return;
        }
        if (android.os.Build.VERSION.SDK_INT >= 23
                && checkSelfPermission(android.Manifest.permission.RECORD_AUDIO)
                != android.content.pm.PackageManager.PERMISSION_GRANTED) {
            pendingVoiceLoop = true;
            requestPermissions(new String[]{android.Manifest.permission.RECORD_AUDIO}, REQ_MIC);
            return;
        }
        initTts();
        voiceLoop = true;
        lastSpokenTs = 0;
        paintVoiceLoopBtn();
        Toast.makeText(this, "连续对话已开：直接说话，Amoo 回完会自动接着听", Toast.LENGTH_LONG).show();
        beginListening();
    }

    private void stopVoiceLoop() {
        voiceLoop = false;
        voiceState = 0;
        cancelVoiceWait();
        paintVoiceLoopBtn();
        try { if (sr != null) sr.cancel(); } catch (Throwable ignored) {}
        try { if (tts != null) tts.stop(); } catch (Throwable ignored) {}
        SherpaVoice.stopAsr();
        SherpaVoice.stopPlay();
        Toast.makeText(this, "连续对话已关", Toast.LENGTH_SHORT).show();
    }

    private void paintVoiceLoopBtn() {
        if (voiceLoopBtn == null) return;
        voiceLoopBtn.setText(voiceLoop ? "连续对话 · 开" : "连续对话");
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(voiceLoop ? 0xFF2E6BE6 : 0xFF232A36);
        bg.setCornerRadius(dp(8));
        bg.setStroke(1, LINE);
        voiceLoopBtn.setBackground(bg);
        voiceLoopBtn.setTextColor(voiceLoop ? Color.WHITE : 0xFFD5DCE8);
    }

    private void beginListening() {
        if (!voiceLoop || voiceState == 3) return;
        voiceState = 1;
        voiceTarget = 0;
        startVoice();
    }

    private void initTts() {
        if (tts != null) return;
        try {
            tts = new android.speech.tts.TextToSpeech(this,
                    new android.speech.tts.TextToSpeech.OnInitListener() {
                public void onInit(int status) {
                    if (status == android.speech.tts.TextToSpeech.SUCCESS) {
                        ttsReady = true;
                        try {
                            tts.setLanguage(java.util.Locale.CHINA);
                            tts.setSpeechRate(1.0f);
                        } catch (Throwable ignored) {}
                        try {
                            tts.setOnUtteranceProgressListener(
                                    new android.speech.tts.UtteranceProgressListener() {
                                public void onStart(String id) {}
                                public void onDone(String id) {
                                    ui.post(new Runnable() {
                                        public void run() { afterSpeak(); }
                                    });
                                }
                                public void onError(String id) {
                                    ui.post(new Runnable() {
                                        public void run() { afterSpeak(); }
                                    });
                                }
                            });
                        } catch (Throwable ignored) {}
                    } else {
                        ttsReady = false;
                    }
                }
            });
        } catch (Throwable e) {
            ttsReady = false;
        }
    }

    /** 念完（或念失败）就接着听，别把麦克风一直晾着 */
    private void afterSpeak() {
        if (!voiceLoop || voiceState != 3) return;
        voiceState = 0;
        ui.postDelayed(new Runnable() {
            public void run() {
                if (!voiceLoop) return;
                // Amoo 有时分几段回，念完一段先看看还有没有没念的
                org.json.JSONArray cache = amooCache.get(curTaskId);
                if (hasUnspoken(cache)) {
                    voiceState = 2;
                    maybeSpeakLatest(cache);
                    return;
                }
                beginListening();
            }
        }, 350);
    }

    /** 最新一条 Amoo 消息是不是还没念过 */
    private boolean hasUnspoken(org.json.JSONArray msgs) {
        if (msgs == null) return false;
        for (int i = msgs.length() - 1; i >= 0; i--) {
            JSONObject m = msgs.optJSONObject(i);
            if (m == null) continue;
            boolean mine = "me".equals(m.optString("who", ""))
                    || "user".equals(m.optString("role", ""));
            if (mine) continue;
            if (m.optString("text", "").trim().length() == 0) continue;
            return m.optLong("timestamp", 0) != lastSpokenTs;
        }
        return false;
    }

    private void speakReply(final String text) {
        if (!ttsReady && tts != null && ttsRetry < 2) {
            // 语音引擎初始化是异步的，刚开循环就来回复时先等它一下
            ttsRetry++;
            ui.postDelayed(new Runnable() {
                public void run() { speakReply(text); }
            }, 1200);
            return;
        }
        String say = speechable(text);
        if (!ttsReady || say.length() == 0) {
            if (!ttsReady && !ttsWarned) {
                ttsWarned = true;
                Toast.makeText(this, "这台手机没有可用的语音播报，只能看文字", Toast.LENGTH_LONG).show();
            }
            afterSpeak();
            return;
        }
        voiceState = 3;
        // 优先用离线引擎（这台机没有系统 TTS 引擎），系统 TTS 只作兜底
        try {
            if (SherpaVoice.ready(MainActivity.this)) {
                SherpaVoice.speak(MainActivity.this, say, new Runnable() {
                    public void run() {
                        ui.post(new Runnable() {
                            public void run() { afterSpeak(); }
                        });
                    }
                });
                return;
            }
        } catch (Throwable ignored) {}
        if (!ttsReady) { afterSpeak(); return; }
        try {
            tts.speak(say, android.speech.tts.TextToSpeech.QUEUE_FLUSH, null,
                    "amoo-" + System.currentTimeMillis());
        } catch (Throwable e) {
            afterSpeak();
        }
    }

    /** 念之前把 markdown、代码块、链接清掉，念代码没意义 */
    private static String speechable(String s) {
        if (s == null) return "";
        String t = s;
        t = t.replaceAll("(?s)```.*?```", "（一段代码）");
        t = t.replace("```", "");
        t = t.replace("**", "").replace("`", "");
        t = t.replaceAll("(?m)^#{1,6}\\s*", "");
        t = t.replaceAll("\\[([^\\]]*)\\]\\([^)]*\\)", "$1");
        t = t.replaceAll("https?://\\S+", "一个链接");
        t = t.replaceAll("\\s+", " ").trim();
        if (t.length() > 400) t = t.substring(0, 400) + "，后面的内容我放在屏幕上了";
        return t;
    }

    /** 等回复期间来新消息就念，用时间戳去重 */
    private void maybeSpeakLatest(org.json.JSONArray msgs) {
        if (!voiceLoop || voiceState != 2 || msgs == null) return;
        for (int i = msgs.length() - 1; i >= 0; i--) {
            JSONObject m = msgs.optJSONObject(i);
            if (m == null) continue;
            String who = m.optString("who", "");
            boolean mine = "me".equals(who) || "user".equals(m.optString("role", ""));
            if (mine) continue;
            String txt = m.optString("text", "");
            if (txt.trim().length() == 0) continue;
            long ts = m.optLong("timestamp", 0);
            if (ts != lastSpokenTs) {
                lastSpokenTs = ts;
                cancelVoiceWait();
                speakReply(stripAuthLine(txt));
            }
            return;
        }
    }

    private void armVoiceWaitTimeout() {
        cancelVoiceWait();
        voiceWaitTimeout = new Runnable() {
            public void run() {
                if (!voiceLoop || voiceState != 2) return;
                voiceState = 0;
                Toast.makeText(MainActivity.this, "没等到回复，继续听", Toast.LENGTH_SHORT).show();
                beginListening();
            }
        };
        ui.postDelayed(voiceWaitTimeout, 45000);
    }

    private void cancelVoiceWait() {
        if (voiceWaitTimeout != null) {
            ui.removeCallbacks(voiceWaitTimeout);
            voiceWaitTimeout = null;
        }
    }

    /** 输入栏里的麦克风：点一下开始说，识别结果填进输入框等确认，不直接发出去 */
    private Button micButton() {
        final Button b = new Button(this);
        b.setText("🎤");
        b.setAllCaps(false);
        b.setTextSize(14);
        b.setTextColor(0xFFD5DCE8);
        b.setPadding(0, 0, 0, 0);
        b.setMinWidth(0);
        b.setMinimumWidth(0);
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(0xFF232A36);
        bg.setCornerRadius(dp(8));
        bg.setStroke(1, LINE);
        b.setBackground(bg);
        b.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) {
                voiceBtn = b;
                // 正在念就掐掉，直接进入收音（真人对话里就是打断它）
                if (voiceState == 3) {
                    try { if (tts != null) tts.stop(); } catch (Throwable ignored) {}
                    SherpaVoice.stopPlay();
                    voiceState = 0;
                }
                // 哪个输入框当前在屏幕上就填哪个，不靠页面开关判断
                voiceTarget = (etTaskInput != null && etTaskInput.isShown()) ? 0 : 1;
                toggleVoice();
            }
        });
        return b;
    }

    /** 正在收音就把麦克风点亮，结束还原 */
    private void paintMic(boolean active) {
        if (voiceBtn == null) return;
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(active ? 0xFF2E6BE6 : 0xFF232A36);
        bg.setCornerRadius(dp(8));
        bg.setStroke(1, LINE);
        voiceBtn.setBackground(bg);
        voiceBtn.setTextColor(active ? Color.WHITE : 0xFFD5DCE8);
    }

    private EditText voiceInputTarget() {
        if (voiceTarget == 1 && etChatInput != null) return etChatInput;
        if (etTaskInput != null) return etTaskInput;
        return etChatInput;
    }

    private void toggleVoice() {
        if (srOn) {
            stopVoice();
            return;
        }
        if (android.os.Build.VERSION.SDK_INT >= 23
                && checkSelfPermission(android.Manifest.permission.RECORD_AUDIO)
                != android.content.pm.PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{android.Manifest.permission.RECORD_AUDIO}, REQ_MIC);
            return;
        }
        startVoice();
    }

    /** 识别出一句话之后怎么处理：连续对话就直接发，单次就填进输入框等确认 */
    private void handleVoiceText(String text) {
        if (text == null) return;
        final String t = text.trim();
        if (t.length() == 0) {
            Toast.makeText(this, "没听清，再说一次", Toast.LENGTH_SHORT).show();
            return;
        }
        if (voiceLoop) {
            EditText tgt = voiceInputTarget();
            if (tgt != null) {
                tgt.setText(t);
                tgt.setSelection(tgt.getText().length());
            }
            voiceState = 2;
            sendTaskMsg();
            armVoiceWaitTimeout();
            return;
        }
        EditText target = voiceInputTarget();
        if (target != null) {
            String old2 = target.getText().toString();
            String merged = old2.length() == 0 ? t
                    : (old2.endsWith(" ") || old2.endsWith("\n") ? old2 : old2 + " ") + t;
            target.setText(merged);
            target.setSelection(merged.length());
            target.requestFocus();
        }
        Toast.makeText(this, "已转成文字，确认后点发送", Toast.LENGTH_SHORT).show();
    }

    /** 离线语音包（含识别模型）齐了就不碰系统识别——这台机根本没有识别服务 */
    private boolean offlineVoiceReady() {
        try {
            return SherpaVoice.ready(this);
        } catch (Throwable e) {
            return false;
        }
    }

    /** 离线识别：边录边出字，说完自动断句 */
    private void startOfflineVoice() {
        srOn = true;
        paintMic(true);
        boolean ok = SherpaVoice.startAsr(this, new SherpaVoice.AsrCb() {
            public void onPartial(final String text) {
                ui.post(new Runnable() {
                    public void run() {
                        if (voiceLoop) return;      // 连续对话时不往输入框里回填半句
                        EditText tgt = voiceInputTarget();
                        if (tgt != null) {
                            tgt.setText(text);
                            tgt.setSelection(tgt.getText().length());
                        }
                    }
                });
            }

            public void onFinal(final String text) {
                ui.post(new Runnable() {
                    public void run() {
                        srOn = false;
                        paintMic(false);
                        voiceErrStreak = 0;
                        if (!voiceLoop) SherpaVoice.stopAsr();   // 单次说话，识别完就关麦
                        handleVoiceText(text);
                    }
                });
            }

            public void onError(final String msg) {
                ui.post(new Runnable() {
                    public void run() {
                        srOn = false;
                        paintMic(false);
                        Toast.makeText(MainActivity.this, msg, Toast.LENGTH_LONG).show();
                        if (voiceLoop) stopVoiceLoop();
                    }
                });
            }
        });
        if (!ok) {
            srOn = false;
            paintMic(false);
        }
    }

    private void startVoice() {
        if (offlineVoiceReady()) {
            startOfflineVoice();
            return;
        }
        try {
            if (sr == null) {
                sr = android.speech.SpeechRecognizer.createSpeechRecognizer(this);
                sr.setRecognitionListener(new android.speech.RecognitionListener() {
                    public void onReadyForSpeech(android.os.Bundle b) {
                        paintMic(true);
                    }
                    public void onBeginningOfSpeech() {}
                    public void onRmsChanged(float v) {}
                    public void onBufferReceived(byte[] b) {}
                    public void onEndOfSpeech() {
                        paintMic(true);
                    }
                    public void onError(final int code) {
                        srOn = false;
                        paintMic(false);
                        if (voiceLoop) {
                            boolean quiet = code == android.speech.SpeechRecognizer.ERROR_NO_MATCH
                                    || code == android.speech.SpeechRecognizer.ERROR_SPEECH_TIMEOUT;
                            boolean retriable = quiet
                                    || code == android.speech.SpeechRecognizer.ERROR_RECOGNIZER_BUSY
                                    || code == android.speech.SpeechRecognizer.ERROR_CLIENT
                                    || code == android.speech.SpeechRecognizer.ERROR_NETWORK;
                            if (retriable && (quiet || voiceErrStreak < 3)) {
                                if (!quiet) voiceErrStreak++;
                                voiceState = 1;
                                ui.postDelayed(new Runnable() {
                                    public void run() { beginListening(); }
                                }, quiet ? 700 : 1500);
                                return;
                            }
                            stopVoiceLoop();
                            Toast.makeText(MainActivity.this,
                                    "连续对话停了：识别出错（" + code + "）", Toast.LENGTH_LONG).show();
                            return;
                        }
                        Toast.makeText(MainActivity.this, "没听清，再说一次", Toast.LENGTH_SHORT).show();
                    }
                    public void onResults(android.os.Bundle b) {
                        srOn = false;
                        paintMic(false);
                        voiceErrStreak = 0;
                        String text = "";
                        java.util.ArrayList<String> list = b == null ? null
                                : b.getStringArrayList(android.speech.SpeechRecognizer.RESULTS_RECOGNITION);
                        if (list != null && !list.isEmpty()) text = list.get(0);
                        if (text == null || text.trim().length() == 0) {
                            Toast.makeText(MainActivity.this, "没听清，再说一次", Toast.LENGTH_SHORT).show();
                            return;
                        }
                        handleVoiceText(text);
                    }
                    public void onPartialResults(android.os.Bundle b) {}
                    public void onEvent(int t, android.os.Bundle b) {}
                });
            }
            if (!android.speech.SpeechRecognizer.isRecognitionAvailable(this)) {
                Toast.makeText(this, "这台手机没有可用的语音识别服务", Toast.LENGTH_LONG).show();
                return;
            }
            android.content.Intent it = new android.content.Intent(android.speech.RecognizerIntent.ACTION_RECOGNIZE_SPEECH);
            it.putExtra(android.speech.RecognizerIntent.EXTRA_LANGUAGE_MODEL,
                    android.speech.RecognizerIntent.LANGUAGE_MODEL_FREE_FORM);
            it.putExtra(android.speech.RecognizerIntent.EXTRA_LANGUAGE, "zh-CN");
            it.putExtra(android.speech.RecognizerIntent.EXTRA_PARTIAL_RESULTS, false);
            sr.startListening(it);
            srOn = true;
            paintMic(true);
        } catch (Exception e) {
            srOn = false;
            paintMic(false);
            Toast.makeText(this, "语音启动失败：" + shortErr(e), Toast.LENGTH_SHORT).show();
        } catch (Throwable t2) {
            srOn = false;
            paintMic(false);
        }
    }

    private void stopVoice() {
        try {
            if (sr != null) sr.stopListening();
        } catch (Throwable ignored) {
        }
        srOn = false;
        paintMic(false);
    }

    private void sendTaskMsg() {
        if (etTaskInput == null) return;
        String text = etTaskInput.getText().toString().trim();
        final List<String> files = new ArrayList<String>(attach);
        if (text.length() == 0 && files.isEmpty()) return;
        etTaskInput.setText("");
        if (taskSendBtn != null) taskSendBtn.setVisibility(View.GONE);
        attach.clear();
        renderAttach();

        String body = text;
        if (!files.isEmpty()) body += (body.length() > 0 ? "\n" : "") + "附件：" + join(files, "、");
        // 图片直链：云端拿这个才能看到图，不再是只给个手机本地路径
        StringBuilder links = new StringBuilder();
        for (String f : files) {
            String u = attachUrls.get(f);
            if (u == null || u.length() == 0) continue;
            if (links.length() > 0) links.append("\n");
            links.append(u);
        }
        if (links.length() > 0) body += "\n图片直链：" + links;

        // 这一轮还在跑：这条要先排队，就只在输入框上方显示，别在对话里也来一条
        // 队列自己认的「在跑」比界面上算的标志更准，两个都看
        final boolean willQueue = curTaskObj != null && curTaskId != null && curTaskId.startsWith("amoo:")
                && (amooRunning || AmooQueue.isRunning(curTaskId.substring(5)));
        if (!willQueue) {
            // 先在本机对话里显示
            optAdd(curTaskId, body);
            taskChat.addView(bubble(body, true));
            if (curTaskObj != null) {
                curTaskObj = withDetail(curTaskObj, body);
            }
        }

        if (curTaskObj != null && curTaskId != null && curTaskId.startsWith("amoo:")) {
            final String akey = curTaskId.substring(5);
            final String abody = body;
            final String aText = text;
            final List<String> aFiles = new ArrayList<String>(files);
            final String atitle = curTaskObj.optString("title", "");
            new Thread(new Runnable() {
                public void run() {
                    JSONObject params = new JSONObject();
                    String err = "";
                    try {
                        // 附件按内容 hash 登记成标准结构：两端都用它定位原图，不再靠正文里的路径
                        try {
                            LinkSession.recordOutgoing(akey, aText, aFiles);
                        } catch (Throwable ignored) {
                        }
                        // 上一轮还没跑完就排队，等它落完结果再自动发
                        // 发了新消息，这个会话的中止标记就该清掉，重新显示思考中
                        abortedAt.remove("amoo:" + akey);
                        abortedAt.remove(akey);
                        // 这一轮还在跑：先排进本地队列，界面显示在输入框上方，等它落完再发
                        // 空闲才直发，避免多一次往返判断
                        if (willQueue) {
                            AmooQueue.enqueue(MainActivity.this, akey, abody, "phone");
                        } else {
                            AmooQueue.fastSend(MainActivity.this, akey, abody, "phone");
                        }
                        WsServer.notifyChanged(akey);
                        ui.post(new Runnable() {
                            public void run() {
                                renderQueueBar();
                            }
                        });
                    } catch (Exception e) {
                        err = shortErr(e);
                    }
                    final String fe = err;
                    ui.post(new Runnable() {
                        public void run() {
                            if (fe.length() > 0) {
                                Toast.makeText(MainActivity.this, "发送失败：" + fe, Toast.LENGTH_LONG).show();
                            }
                            amooLoadedCount = -1;
                            loadAmooThread();
                        }
                    });
                }
            }).start();
            return;
        }

        if (curTaskObj == null || activeDevice.length() == 0) {
            Toast.makeText(this, "还没选中任务", Toast.LENGTH_SHORT).show();
            return;
        }
        final String payload = body;
        new Thread(new Runnable() {
            public void run() {
                try {
                    JSONObject b = new JSONObject();
                    b.put("device", activeDevice);
                    // 带上任务 id：电脑端会把这句话接在这条任务后面执行，不会新开一条
                    String tid = curTaskObj.optString("id", "");
                    if (tid.length() > 0) b.put("id", tid);
                    b.put("title", curTaskObj.optString("title", "任务"));
                    b.put("detail", payload);
                    b.put("source", "phone");
                    final JSONObject j = ApiClient.post(MainActivity.this, "/api/tasks", b);
                    ui.post(new Runnable() {
                        public void run() {
                            if (!j.optBoolean("ok", true)) {
                                Toast.makeText(MainActivity.this, j.optString("error", "没发出去"), Toast.LENGTH_SHORT).show();
                                return;
                            }
                            // 电脑端当场执行完就把结果带回来，直接显示
                            String result = "";
                            JSONArray arr = j.optJSONArray("tasks");
                            if (arr != null && arr.length() > 0) {
                                JSONObject t0 = arr.optJSONObject(0);
                                if (t0 != null) {
                                    result = t0.optString("detail", "");
                                    curTaskObj = t0;
                                }
                            }
                            if (curTaskId != null && curTaskId.startsWith("amoo:")) {
                                // Amoo 会话：不摆回执，直接回读真实对话，Amoo 的回复几秒后自己出来
                                amooLoadedCount = -1;
                                loadAmooThread();
                            } else {
                                taskChat.addView(bubble(result.length() == 0 ? "已交给电脑处理" : result, false));
                            }
                        }
                    });
                } catch (final Exception e) {
                    ui.post(new Runnable() {
                        public void run() {
                            Toast.makeText(MainActivity.this, "发送失败：" + shortErr(e), Toast.LENGTH_LONG).show();
                        }
                    });
                }
            }
        }).start();
    }

    /** 按设备 id 找设备名，找不到返回空串 */
    private String devName(String id) {
        if (id == null || id.length() == 0) return "";
        for (int i = 0; i < devices.size(); i++) {
            JSONObject d = devices.get(i);
            if (d == null) continue;
            if (id.equals(d.optString("id", ""))) return d.optString("name", "");
        }
        return "";
    }

    /** 归属设备：本机就是「手机任务」，别的设备尽量显示名字 */
    private String ownerDeviceLabel(String devId) {
        if (devId == null || devId.length() == 0) return "";
        if (devId.equals(Prefs.deviceId(this))) return "手机任务";
        if (devId.startsWith("p-") || "phone".equals(devId)) return "手机任务";
        String nm = devName(devId);
        return (nm == null || nm.length() == 0 ? "其他设备" : nm) + "的任务";
    }

    /** 执行方文案：完成后是「 · 已完成（openclaw）」，执行中是「 · openclaw 执行中」 */
    private String executorsText(JSONObject o, String status) {
        JSONArray ex = o.optJSONArray("executors");
        if (ex == null || ex.length() == 0) return "";
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < ex.length(); i++) {
            String one = ex.optString(i, "");
            if (one.length() == 0) continue;
            if (sb.length() > 0) sb.append("、");
            sb.append(one);
        }
        if (sb.length() == 0) return "";
        return "done".equals(status) ? " · 已完成（" + sb + "）" : " · " + sb + " 执行中";
    }

    private JSONObject withDetail(JSONObject o, String add) {
        try {
            String old = o.optString("detail", "");
            o.put("detail", old.length() == 0 ? add : old + "\n" + add);
        } catch (Exception ignored) {}
        return o;
    }

    private String join(List<String> list, String sep) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < list.size(); i++) {
            if (i > 0) sb.append(sep);
            sb.append(list.get(i));
        }
        return sb.toString();
    }

    private void openTask(JSONObject o) {
        if (voiceLoop) stopVoiceLoop();
        curTaskObj = o;
        attach.clear();
        renderAttach();
        tvTaskTitle2.setText(o.optString("title", "未命名任务"));
        String status = o.optString("status", "pending");
        String st = "done".equals(status) ? "已完成" : "doing".equals(status) ? "进行中" : "待办";
        String src = o.optString("source", "");
        String srcText = "phone".equals(src) ? "手机" : "amoo".equals(src) ? "Amoo" : "remote".equals(src) ? "远程" : "电脑";
        // 归属设备 + 执行方：和电脑端保持同一套说法
        String devLabel = ownerDeviceLabel(o.optString("ownerDevice", ""));
        String execTxt = executorsText(o, status);
        tvTaskSub.setText((devLabel.length() == 0 ? "" : devLabel + " · ") + st + " · 来自 " + srcText + execTxt);

        taskChat.removeAllViews();
        chatAutoScroll = true;
        curTaskId = o.optString("id", "");
        amooShowAll = false;
        ui.removeCallbacks(amooTick);
        if (curTaskId.startsWith("amoo:")) {
            // Amoo 会话：有缓存就先把上次的内容画出来，网络那头再补最新的，点进去不空等
            org.json.JSONArray cached = amooCache.get(curTaskId);
            if (cached != null && cached.length() > 0) {
                amooLoadedCount = -1;
                amooRenderedVer = -1;
                renderAmooMsgs(cached);
            } else {
                taskChat.addView(bubble("正在读取对话…", false));
                amooLoadedCount = -1;
            }
            ui.removeCallbacks(amooTick);
            ui.postDelayed(amooTick, 40);
            showPage(1);
            return;
        }
        // 整条任务的对话都摆出来：同一个任务可以一直接着聊
        JSONArray log = o.optJSONArray("log");
        if (log != null && log.length() > 0) {
            for (int i = 0; i < log.length(); i++) {
                JSONObject t = log.optJSONObject(i);
                if (t == null) continue;
                String txt = t.optString("text", "");
                if (txt.length() == 0) continue;
                taskChat.addView(bubble(txt, "me".equals(t.optString("who"))));
            }
        } else {
            if (o.optString("title", "").length() > 0) {
                taskChat.addView(bubble(o.optString("title"), true));
            }
            String detail = o.optString("detail", "");
            taskChat.addView(bubble(detail.length() == 0 ? "（还没有执行记录）" : detail, false));
        }
        showPage(1);
    }

    /* ===== Amoo 对话：会话列表 ===== */

    /* ===== Amoo 任务：切到另一台手机读会话（同一 Wi-Fi 局域网直连） ===== */

    private static String httpGet(String url) throws Exception {
        java.net.HttpURLConnection c = (java.net.HttpURLConnection) new java.net.URL(url).openConnection();
        c.setConnectTimeout(5000);
        c.setReadTimeout(15000);
        c.setRequestMethod("GET");
        java.io.InputStream in = c.getInputStream();
        java.io.ByteArrayOutputStream bo = new java.io.ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        int r;
        while ((r = in.read(buf)) > 0) bo.write(buf, 0, r);
        in.close();
        return new String(bo.toByteArray(), "UTF-8");
    }

    private static String httpPost(String url, String payload) throws Exception {
        java.net.HttpURLConnection c = (java.net.HttpURLConnection) new java.net.URL(url).openConnection();
        c.setConnectTimeout(6000);
        c.setReadTimeout(25000);
        c.setRequestMethod("POST");
        c.setDoOutput(true);
        c.setRequestProperty("Content-Type", "application/json; charset=utf-8");
        byte[] b = payload.getBytes("UTF-8");
        c.setFixedLengthStreamingMode(b.length);
        java.io.OutputStream os = c.getOutputStream();
        os.write(b);
        os.close();
        java.io.InputStream in = c.getInputStream();
        java.io.ByteArrayOutputStream bo = new java.io.ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        int r;
        while ((r = in.read(buf)) > 0) bo.write(buf, 0, r);
        in.close();
        return new String(bo.toByteArray(), "UTF-8");
    }

    /** 从中转设备表里挑出「同一 Wi-Fi 下的其它手机」，填出切换条 */
    private void refreshAmooDevBar() {
        final String me = Prefs.deviceId(this);
        new Thread(new Runnable() {
            public void run() {
                final java.util.List<String[]> rows = new ArrayList<String[]>();
                try {
                    JSONObject j = new JSONObject(httpGet("http://" + Preset.SERVER + "/api/status"));
                    JSONArray rooms = j.optJSONArray("rooms");
                    java.util.Set<String> seen = new java.util.HashSet<String>();
                    for (int i = 0; rooms != null && i < rooms.length(); i++) {
                        JSONObject rm = rooms.optJSONObject(i);
                        if (rm == null) continue;
                        JSONArray ds = rm.optJSONArray("devices");
                        for (int k = 0; ds != null && k < ds.length(); k++) {
                            JSONObject d = ds.optJSONObject(k);
                            if (d == null) continue;
                            if (!"mobile".equals(d.optString("role", ""))) continue;
                            String id = d.optString("id", "");
                            String lan = d.optString("lan", "");
                            if (id.length() == 0 || id.equals(me) || lan.length() == 0) continue;
                            if (!seen.add(id)) continue;
                            rows.add(new String[]{id, d.optString("name", id), lan});
                        }
                    }
                } catch (Exception ignored) {
                }
                ui.post(new Runnable() {
                    public void run() {
                        amooDevPeers.clear();
                        amooDevPeers.addAll(rows);
                        renderAmooDevBar();
                    }
                });
            }
        }).start();
    }

    private void renderAmooDevBar() {
        if (amooDevRow == null) return;
        amooDevRow.removeAllViews();
        amooDevRow.addView(devChip(Prefs.device(MainActivity.this), amooDevId.length() == 0, ""));
        for (int i = 0; i < amooDevPeers.size(); i++) {
            String[] p = amooDevPeers.get(i);
            amooDevRow.addView(devChip(p[1], amooDevId.equals(p[0]), p[0]));
        }
    }

    private Button devChip(String text, boolean on, final String id) {
        Button b = new Button(this);
        b.setText(text);
        b.setAllCaps(false);
        b.setTextSize(12);
        b.setPadding(dp(12), 0, dp(12), 0);
        b.setMinWidth(0);
        b.setMinimumWidth(0);
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(on ? 0xFF253048 : 0xFF1C2027);
        bg.setCornerRadius(dp(15));
        bg.setStroke(1, on ? 0xFF3D5C8F : LINE);
        b.setBackground(bg);
        b.setTextColor(on ? Color.WHITE : 0xFFC3CCDA);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, dp(30));
        lp.rightMargin = dp(8);
        b.setLayoutParams(lp);
        b.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) {
                amooDevId = id;
                amooDevHost = "";
                for (int i = 0; i < amooDevPeers.size(); i++) {
                    if (amooDevPeers.get(i)[0].equals(id)) amooDevHost = amooDevPeers.get(i)[2];
                }
                renderAmooDevBar();
                loadAmooSessions();
            }
        });
        return b;
    }

    /** 读另一台手机的会话列表：走它自己的内网接口 */
    private void loadRemoteSessions() {
        if (amooSessionsLoading || amooList == null) return;
        if (amooDevHost.length() == 0) {
            renderAmooSessions(null, "这台手机不在同一 Wi-Fi，读不到它的会话");
            return;
        }
        amooSessionsLoading = true;
        if (amooTitle != null) amooTitle.setText("正在读取…");
        final String host = amooDevHost;
        new Thread(new Runnable() {
            public void run() {
                org.json.JSONArray rows = null;
                String err = "";
                try {
                    JSONObject r = new JSONObject(httpGet("http://" + host + "/gw-tasks?limit=500"));
                    if (r.optBoolean("ok", false)) {
                        rows = r.optJSONArray("items");
                        if (rows == null) rows = r.optJSONArray("sessions");
                        if (rows == null) {
                            JSONObject pl = r.optJSONObject("payload");
                            if (pl != null) rows = pl.optJSONArray("sessions");
                        }
                    } else {
                        err = r.optString("error", "读不到这台手机的会话");
                    }
                } catch (Exception e) {
                    err = shortErr(e);
                }
                final org.json.JSONArray fr = rows;
                final String fe = err;
                ui.post(new Runnable() {
                    public void run() {
                        amooSessionsLoading = false;
                        if (fr != null) lastAmooSessions = fr;
                        renderAmooSessions(fr, fe);
                    }
                });
            }
        }).start();
    }

    /** 另一台手机的会话：看历史，也能直接往那条会话里发消息 */
    private void showRemoteThread(final String key, final String title) {
        final String host = amooDevHost;
        if (host.length() == 0) return;
        final String devName = amooDevId.length() == 0 ? "本机" : nameOfDev(amooDevId);
        new Thread(new Runnable() {
            public void run() {
                final String body = fetchRemoteThread(host, key);
                ui.post(new Runnable() {
                    public void run() { showRemoteDialog(host, key, title, devName, body); }
                });
            }
        }).start();
    }

    private String nameOfDev(String id) {
        for (int i = 0; i < amooDevPeers.size(); i++) {
            if (amooDevPeers.get(i)[0].equals(id)) return amooDevPeers.get(i)[1];
        }
        return "那台手机";
    }

    private String fetchRemoteThread(String host, String key) {
        StringBuilder sb = new StringBuilder();
        try {
            JSONObject r = new JSONObject(httpGet("http://" + host + "/gw-history?key="
                    + java.net.URLEncoder.encode(key, "UTF-8") + "&limit=80"));
            JSONArray msgs = r.optJSONArray("messages");
            if (msgs == null) {
                JSONObject pl = r.optJSONObject("payload");
                if (pl != null) msgs = pl.optJSONArray("messages");
            }
            for (int i = 0; msgs != null && i < msgs.length(); i++) {
                JSONObject m = msgs.optJSONObject(i);
                if (m == null) continue;
                String role = m.optString("role", "");
                String txt = m.optString("text", "");
                if (txt.length() == 0) txt = m.optString("content", "");
                if (txt.length() == 0) continue;
                if (txt.length() > 2000) txt = txt.substring(0, 2000) + "…";
                boolean mine = "user".equals(role) || "我".equals(role);
                sb.append(mine ? "我：" : "Amoo：").append(txt).append("\n\n");
            }
        } catch (Exception e) {
            sb.append("读取失败：").append(shortErr(e));
        }
        return sb.length() == 0 ? "（没有可显示的内容）" : sb.toString();
    }

    private void showRemoteDialog(final String host, final String key, String title,
                                  String devName, String body) {
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);

        android.widget.ScrollView sv = new android.widget.ScrollView(this);
        TextView tv = new TextView(this);
        tv.setText(body);
        tv.setTextSize(13);
        tv.setTextColor(TEXT);
        tv.setPadding(dp(16), dp(10), dp(16), dp(10));
        tv.setTextIsSelectable(true);
        sv.addView(tv);
        box.addView(sv, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(340)));

        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(dp(12), dp(4), dp(12), dp(4));
        final EditText et = new EditText(this);
        et.setHint("在这条会话里说点什么");
        et.setTextSize(13);
        et.setSingleLine(false);
        et.setMaxLines(3);
        row.addView(et, new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        Button send = new Button(this);
        send.setText("发送");
        send.setAllCaps(false);
        send.setTextSize(13);
        row.addView(send);
        box.addView(row);

        final android.app.AlertDialog dlg = new android.app.AlertDialog.Builder(this)
                .setTitle(devName + " · " + (title == null || title.length() == 0 ? "会话" : title))
                .setView(box)
                .setNegativeButton("关闭", null)
                .create();

        send.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) {
                final String txt = et.getText() == null ? "" : et.getText().toString().trim();
                if (txt.length() == 0) return;
                send.setEnabled(false);
                send.setText("发送中");
                new Thread(new Runnable() {
                    public void run() {
                        String err = "";
                        try {
                            JSONObject body = new JSONObject();
                            body.put("key", key);
                            body.put("text", txt);
                            body.put("src", "phone");
                            JSONObject r = new JSONObject(httpPost("http://" + host + "/gw-send",
                                    body.toString()));
                            if (!r.optBoolean("ok", false)) {
                                err = r.optString("error", "对方没接住这条消息");
                            }
                        } catch (Exception e) {
                            err = shortErr(e);
                        }
                        final String fe = err;
                        ui.post(new Runnable() {
                            public void run() {
                                if (fe.length() == 0) {
                                    Toast.makeText(MainActivity.this, "已发到那台手机", Toast.LENGTH_SHORT).show();
                                    dlg.dismiss();
                                } else {
                                    send.setEnabled(true);
                                    send.setText("发送");
                                    Toast.makeText(MainActivity.this, "没发出去：" + fe, Toast.LENGTH_LONG).show();
                                }
                            }
                        });
                    }
                }).start();
            }
        });
        dlg.show();
    }

    private void loadAmooSessions() {
        if (amooSessionsLoading || amooList == null) return;
        if (amooDevId.length() > 0) { loadRemoteSessions(); return; }
        amooSessionsLoading = true;
        if (amooTitle != null) amooTitle.setText("正在读取…");
        new Thread(new Runnable() {
            public void run() {
                org.json.JSONArray rows = null;
                String err = "";
                try {
                    JSONObject params = new JSONObject();
                    params.put("limit", 500);
                    JSONObject r = OpenClawClient.call(MainActivity.this, "sessions.list", params, 20000);
                    if (r.optBoolean("ok", false)) {
                        JSONObject pl = r.optJSONObject("payload");
                        rows = pl == null ? null : pl.optJSONArray("sessions");
                    } else {
                        err = r.optString("error", "读不到 Amoo 会话");
                    }
                } catch (Exception e) {
                    err = shortErr(e);
                }
                final org.json.JSONArray fr = rows;
                final String fe = err;
                ui.post(new Runnable() {
                    public void run() {
                        amooSessionsLoading = false;
                        if (fr != null) lastAmooSessions = fr;
                        renderAmooSessions(fr, fe);
                        // 列表刷新过：正在搜的话按老关键词重扫一遍，否则内容命中会掉
                        if (amooQuery.length() > 0 && !amooSearching) onAmooQuery(amooQuery);
                    }
                });
            }
        }).start();
    }

    private static String shortTime(long ms) {
        if (ms <= 0) return "";
        java.text.SimpleDateFormat f = new java.text.SimpleDateFormat("MM-dd HH:mm");
        return f.format(new java.util.Date(ms));
    }

    private void renderAmooSessions(org.json.JSONArray rows, String err) {
        if (rows != null && amooDevId.length() == 0) {
            for (int i = 0; i < rows.length(); i++) {
                org.json.JSONObject o = rows.optJSONObject(i);
                if (o == null) continue;
                String id = o.optString("id", "");
                String st = o.optString("status", "");
                if (id.length() > 0 && st.length() > 0) amooStatus.put(id, st);
            }
        }
        renderSessions(amooList, amooTitle, rows, err, "Amoo 里还没有对话");
    }

    /** 服务端已经说这个会话结束了，就别再显示「思考中」 */
    private boolean curTaskSettled() {
        if (curTaskId == null) return false;
        String st = amooStatus.get(curTaskId);
        return "done".equals(st) || "aborted".equals(st) || "failed".equals(st);
    }

    /**
     * 会话列表渲染：Amoo 对话和控制电脑的任务列表共用这一套，
     * 排序、置顶标记、⋯ 菜单、点击进入的详情页完全一致。
     */
    /** 搜索框变了：标题当场过滤，对话内容交给后台逐条比对 */
    private void onAmooQuery(String q) {
        amooQuery = q == null ? "" : q;
        amooSearchHint = "";
        amooSearchGen++;                 // 上一轮扫描看到代号变了就自己退出
        amooHitSnippet.clear();
        amooSearching = false;
        renderAmooSessions(lastAmooSessions, "");
        if (amooDevId.length() > 0) return;   // 别人手机的历史不在本机，只按标题过滤
        if (amooQuery.length() > 0) scanAmooContent(amooQuery, amooSearchGen);
    }

    /** 后台逐会话读最近 60 条，命中就记下片段，边扫边刷新 */
    private void scanAmooContent(final String q, final int gen) {
        final org.json.JSONArray rows = lastAmooSessions;
        if (rows == null || rows.length() == 0) return;
        amooSearching = true;
        amooSearchHint = "";
        final String lower = q.toLowerCase();
        new Thread(new Runnable() {
            public void run() {
                // 每个会话都要走一次网关，会话太多会等很久，先扫最近的 40 个
                int total = Math.min(rows.length(), 40);
                int fail = 0;
                for (int i = 0; i < total; i++) {
                    if (gen != amooSearchGen) return;
                    org.json.JSONObject o = rows.optJSONObject(i);
                    if (o == null) continue;
                    final String key = o.optString("key", "");
                    if (key.length() == 0) continue;
                    if (amooHitSnippet.containsKey(key)) continue;
                    String title = AmooMeta.alias(MainActivity.this, key);
                    if (title.length() == 0) title = o.optString("title", "");
                    if (title.toLowerCase().contains(lower)) continue;   // 标题已命中，不用再翻内容
                    org.json.JSONObject h = LocalServer.amooHistory(MainActivity.this, key, 60);
                    if (!h.optBoolean("ok", false)) fail++;
                    String snip = snippetOf(h.optJSONArray("messages"), lower);
                    if (snip != null) {
                        amooHitSnippet.put(key, snip);
                        ui.post(new Runnable() {
                            public void run() {
                                if (gen == amooSearchGen) renderAmooSessions(lastAmooSessions, "");
                            }
                        });
                    }
                }
                amooSearching = false;
                if (fail > 0 && amooHitSnippet.isEmpty()) {
                    amooSearchHint = "（内容没搜成，Amoo 通道可能没连上）";
                } else if (rows.length() > total) {
                    amooSearchHint = "（内容只搜了最近 40 条对话）";
                }
                ui.post(new Runnable() {
                    public void run() {
                        if (gen == amooSearchGen) renderAmooSessions(lastAmooSessions, "");
                    }
                });
            }
        }, "amoo-search").start();
    }

    /** 在消息里找关键词，命中就截一小段前后文 */
    private static String snippetOf(org.json.JSONArray msgs, String lower) {
        if (msgs == null) return null;
        for (int i = msgs.length() - 1; i >= 0; i--) {
            org.json.JSONObject m = msgs.optJSONObject(i);
            if (m == null) continue;
            String t = m.optString("text", "");
            if (t.length() == 0) continue;
            int at = t.toLowerCase().indexOf(lower);
            if (at < 0) continue;
            int a = Math.max(0, at - 16);
            int b = Math.min(t.length(), at + lower.length() + 24);
            String seg = t.substring(a, b).replace('\n', ' ').trim();
            return (a > 0 ? "…" : "") + seg + (b < t.length() ? "…" : "");
        }
        return null;
    }

    private void renderSessions(LinearLayout parent, TextView titleView,
                                org.json.JSONArray rows, String err, String emptyText) {
        if (parent == null) return;
        parent.removeAllViews();
        if (rows == null) {
            if (titleView != null) titleView.setText(feMaybe(err));
            return;
        }

        // 远端手机的会话只读，不套本机的置顶/隐藏/改名
        final boolean remote = (parent == amooList) && amooDevId.length() > 0;
        // 先按本机设置过滤隐藏的、置顶排前面，其余按最近更新
        java.util.List<JSONObject> list = new ArrayList<JSONObject>();
        for (int i = 0; i < rows.length(); i++) {
            JSONObject o = rows.optJSONObject(i);
            if (o == null) continue;
            String key = o.optString("key", "");
            if (key.length() == 0) continue;
            if (!remote && AmooMeta.hidden(this, key)) continue;
            // 电脑发起的那条只属于那台电脑，手机上不列出来
            if (!remote && AmooMeta.pcOwned(this, key)) continue;
            list.add(o);
        }
        java.util.Collections.sort(list, new java.util.Comparator<JSONObject>() {
            public int compare(JSONObject a, JSONObject b) {
                boolean pa = remote ? a.optBoolean("pinned", false)
                        : AmooMeta.pinned(MainActivity.this, a.optString("key", ""));
                boolean pb = remote ? b.optBoolean("pinned", false)
                        : AmooMeta.pinned(MainActivity.this, b.optString("key", ""));
                if (pa != pb) return pa ? -1 : 1;
                return Long.compare(b.optLong("updatedAt", 0), a.optLong("updatedAt", 0));
            }
        });

        // Amoo 对话列表按搜索词过滤：标题命中，或对话内容命中
        String q = (parent == amooList && amooQuery.length() > 0) ? amooQuery.toLowerCase() : "";
        if (q.length() > 0) {
            java.util.List<JSONObject> hit = new ArrayList<JSONObject>();
            for (int i = 0; i < list.size(); i++) {
                JSONObject o = list.get(i);
                String key = o.optString("key", "");
                String t = remote ? "" : AmooMeta.alias(this, key);
                if (t.length() == 0) t = o.optString("title", "");
                if (t.toLowerCase().contains(q) || (!remote && amooHitSnippet.containsKey(key))) hit.add(o);
            }
            list = hit;
        }

        if (titleView != null) {
            if (q.length() > 0) {
                titleView.setText((amooSearching ? "搜索中… " : "") + list.size() + " 条匹配" + amooSearchHint);
            } else {
                titleView.setText(list.size() + " 条对话");
            }
        }

        if (list.isEmpty()) {
            TextView empty = new TextView(this);
            empty.setText(q.length() > 0 ? "没有匹配的对话" : emptyText);
            empty.setTextColor(MUTED);
            empty.setTextSize(12);
            parent.addView(empty);
            return;
        }

        for (int i = 0; i < list.size(); i++) {
            final JSONObject o = list.get(i);
            final String key = o.optString("key", "");
            String alias = remote ? "" : AmooMeta.alias(this, key);
            String title = alias.length() > 0 ? alias : o.optString("title", "");
            if (title.length() == 0) title = "未命名对话";
            long up = o.optLong("updatedAt", 0);
            boolean pinned = remote ? o.optBoolean("pinned", false) : AmooMeta.pinned(this, key);

            LinearLayout row = new LinearLayout(this);
            row.setOrientation(LinearLayout.HORIZONTAL);
            row.setGravity(Gravity.CENTER_VERTICAL);
            row.setPadding(dp(12), dp(11), dp(6), dp(11));
            GradientDrawable bg = new GradientDrawable();
            bg.setColor(0xFF1C2027);
            bg.setCornerRadius(dp(9));
            bg.setStroke(1, LINE);
            row.setBackground(bg);

            LinearLayout bodyBox = new LinearLayout(this);
            bodyBox.setOrientation(LinearLayout.VERTICAL);
            row.addView(bodyBox, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

            TextView ttl = new TextView(this);
            ttl.setText(title);
            ttl.setTextColor(TEXT);
            ttl.setTextSize(13);
            bodyBox.addView(ttl);

            TextView mt = new TextView(this);
            mt.setText(shortTime(up) + (pinned ? " · 已置顶" : ""));
            mt.setTextColor(MUTED);
            mt.setTextSize(10);
            mt.setPadding(0, dp(3), 0, 0);
            bodyBox.addView(mt);

            if (q.length() > 0 && amooHitSnippet.containsKey(key)) {
                TextView sn = new TextView(this);
                sn.setText(amooHitSnippet.get(key));
                sn.setTextColor(0xFF8B93A3);
                sn.setTextSize(11);
                sn.setMaxLines(2);
                sn.setPadding(0, dp(3), 0, 0);
                bodyBox.addView(sn);
            }

            if (!remote) {
                TextView more = new TextView(this);
                more.setText("⋯");
                more.setTextColor(MUTED);
                more.setTextSize(18);
                more.setGravity(Gravity.CENTER);
                more.setPadding(dp(10), dp(2), dp(10), dp(2));
                more.setOnClickListener(new View.OnClickListener() {
                    public void onClick(View v) { amooItemMenu(key, o.optString("title", "")); }
                });
                row.addView(more);
            }

            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            lp.topMargin = dp(7);
            parent.addView(row, lp);

            row.setOnClickListener(new View.OnClickListener() {
                public void onClick(View v) {
                    String al = AmooMeta.alias(MainActivity.this, key);
                    String t = al.length() > 0 ? al : o.optString("title", "");
                    if (amooDevId.length() > 0) { showRemoteThread(key, t); return; }
                    openAmooSession(key, t);
                }
            });
        }
    }

    /** Amoo 对话右侧三个点：置顶 / 改名 / 删除 */
    private void amooItemMenu(final String key, final String rawTitle) {
        final boolean pinned = AmooMeta.pinned(this, key);
        String alias = AmooMeta.alias(this, key);
        final String show = alias.length() > 0 ? alias : rawTitle;
        final String[] items = new String[]{pinned ? "取消置顶" : "置顶", "重命名", "删除"};
        new android.app.AlertDialog.Builder(this)
                .setTitle(show == null || show.length() == 0 ? "对话" : show)
                .setItems(items, new android.content.DialogInterface.OnClickListener() {
                    public void onClick(android.content.DialogInterface d, int which) {
                        if (which == 0) {
                            AmooMeta.put(MainActivity.this, key, "pinned", !pinned);
                            refreshSessionLists();
                        } else if (which == 1) {
                            renameAmoo(key, show);
                        } else {
                            new android.app.AlertDialog.Builder(MainActivity.this)
                                    .setMessage("删除这个对话？Amoo 那边也会一起删掉")
                                    .setPositiveButton("删除", new android.content.DialogInterface.OnClickListener() {
                                        public void onClick(android.content.DialogInterface dd, int ww) {
                                            new Thread(new Runnable() {
                                                public void run() {
                                                    final org.json.JSONObject r = LocalServer.amooDelete(MainActivity.this, key);
                                                    ui.post(new Runnable() {
                                                        public void run() {
                                                            if (r.optBoolean("ok", false)) {
                                                                AmooMeta.put(MainActivity.this, key, "hidden", true);
                                                                amooCache.remove("amoo:" + key);
                                                                amooCache.remove(key);
                                                                Toast.makeText(MainActivity.this, "已删除", Toast.LENGTH_SHORT).show();
                                                                if (curTaskId != null && curTaskId.equals("amoo:" + key)) {
                                                                    curTaskId = null;
                                                                    ui.removeCallbacks(amooTick);
                                                                    if (rootTask != null) rootTask.setVisibility(View.GONE);
                                                                    refreshSessionLists();
                                                                } else {
                                                                    refreshSessionLists();
                                                                }
                                                            } else {
                                                                Toast.makeText(MainActivity.this,
                                                                        "删除失败：" + shortErr(new Exception(r.optString("error", ""))),
                                                                        Toast.LENGTH_LONG).show();
                                                            }
                                                        }
                                                    });
                                                }
                                            }).start();
                                        }
                                    })
                                    .setNegativeButton("取消", null)
                                    .show();
                        }
                    }
                })
                .show();
    }

    private void renameAmoo(final String key, String cur) {
        final EditText et = new EditText(this);
        et.setText(cur == null ? "" : cur);
        et.setSelection(et.getText().length());
        et.setSingleLine(true);
        new android.app.AlertDialog.Builder(this)
                .setTitle("重命名")
                .setView(et)
                .setPositiveButton("保存", new android.content.DialogInterface.OnClickListener() {
                    public void onClick(android.content.DialogInterface d, int w) {
                        String v = et.getText().toString().trim();
                        AmooMeta.put(MainActivity.this, key, "alias", v.length() == 0 ? null : v);
                        loadAmooSessions();
                    }
                })
                .setNegativeButton("取消", null)
                .show();
    }

    private String feMaybe(String s) { return (s == null || s.length() == 0) ? "读不到 Amoo 会话" : s; }

    private void openAmooSession(String key, String title) {
        try {
            JSONObject o = new JSONObject();
            o.put("id", "amoo:" + key);
            o.put("title", title == null || title.length() == 0 ? "Amoo 对话" : title);
            o.put("status", "done");
            o.put("source", "amoo");
            openTask(o);
        } catch (Exception ignored) {
        }
    }

    /* ===== Amoo 会话：实时把对话读回来 ===== */

    private int amooLoadedCount = -1;
    // 用户往上翻看历史时，别被自动滚动打断
    private boolean chatAutoScroll = true;
    private int amooVer = 0;
    private int amooRenderedVer = -1;
    private final java.util.HashMap<String, org.json.JSONArray> amooCache = new java.util.HashMap<String, org.json.JSONArray>();
    private final java.util.HashMap<String, Integer> amooSeq = new java.util.HashMap<String, Integer>();

    private void loadAmooThread() {
        final String id = curTaskId;
        // curTaskId 会在删掉当前会话后被置空，这里必须判空，否则轮询线程会空指针闪退
        if (id == null || id.length() == 0) return;
        if (!id.startsWith("amoo:")) return;
        synchronized (loadingKeys) {
            if (loadingKeys.contains(id)) return;
            loadingKeys.add(id);
        }
        new Thread(new Runnable() {
            public void run() {
                org.json.JSONArray got = null;
                int newSeq = 0;
                String err = "";
                for (int attempt = 0; attempt < 3; attempt++) {
                    try {
                        JSONObject params = new JSONObject();
                        params.put("sessionKey", id.substring(5));
                        org.json.JSONArray cachedNow = amooCache.get(id);
                        boolean cold = cachedNow == null || cachedNow.length() == 0;
                        Integer sinceObj = amooSeq.get(id);
                        int sinceVal = (cold || sinceObj == null) ? 0 : sinceObj;
                        if (cold) {
                            // 没有缓存就走整段读，避免 since 大于缓存导致的“空增量”
                            params.put("limit", 30);  // 首次只取最近 30 条，够看首屏，剩下的按需展开
                            JSONObject r = OpenClawClient.call(MainActivity.this, "chat.history", params, 20000);
                            if (r.optBoolean("ok", false)) {
                                JSONObject pl = r.optJSONObject("payload");
                                got = pl == null ? null : pl.optJSONArray("messages");
                                newSeq = 0;
                                if (got != null) {
                                    for (int i = 0; i < got.length(); i++) {
                                        JSONObject o = got.optJSONObject(i);
                                        if (o != null) newSeq = Math.max(newSeq, o.optInt("seq", 0));
                                    }
                                    err = "";
                                    break;
                                }
                                err = "读不到对话";
                            } else {
                                err = r.optString("error", "读不到对话");
                            }
                            try { Thread.sleep(600); } catch (InterruptedException ignored) {}
                            continue;
                        }
                        params.put("since", sinceVal);
                        // 长轮询：有新增服务端立刻回，没有就挂着等，别自己 0.8 秒压一次
                        params.put("wait", 5);
                        JSONObject r = OpenClawClient.call(MainActivity.this, "chat.sync", params, 20000);
                        if (r.optBoolean("ok", false)) {
                            JSONObject pl = r.optJSONObject("payload");
                            got = pl == null ? null : pl.optJSONArray("messages");
                            newSeq = pl == null ? 0 : pl.optInt("seq", 0);
                            if (got != null) { err = ""; break; }
                            err = "读不到对话";
                        } else {
                            err = r.optString("error", "读不到对话");
                        }
                    } catch (Exception e) {
                        err = shortErr(e);
                    } catch (Throwable t2) {
                        err = "读取异常";
                    }
                    try { Thread.sleep(600); } catch (InterruptedException ignored) {}
                }
                final org.json.JSONArray fgot = got;
                final int fseq = newSeq;
                final String fe = err;
                ui.post(new Runnable() {
                    public void run() {
                        synchronized (loadingKeys) {
                            loadingKeys.remove(id);
                        }
                        if (curTaskId == null || !curTaskId.equals(id)) return;
                        boolean grew = false;
                        if (fgot != null) {
                            grew = fgot.length() > 0;
                            mergeAmoo(id, fgot, fseq);
                        }
                        // 收到新内容就主动推一下电脑，别让它等下一次轮询
                        if (grew && fgot != null) {
                            // 直接把消息本体推过去：电脑端并进去就显示，不用回拉
                            final String nk = id.startsWith("amoo:") ? id.substring(5) : id;
                            final org.json.JSONArray fmsgs = fgot;
                            final int fseq2 = fseq;
                            new Thread(new Runnable() {
                                public void run() { WsServer.pushMsgs(nk, fseq2, fmsgs); }
                            }).start();
                        }
                        org.json.JSONArray keep = amooCache.get(id);
                        if (keep != null && keep.length() > 0) {
                            renderAmooMsgs(keep);
                        } else if (taskChat.getChildCount() <= 1) {
                            taskChat.removeAllViews();
                            taskChat.addView(bubble(friendlyAmooError(fe), false));
                        }
                        if (svHome.getVisibility() != View.VISIBLE && rootTask.getVisibility() == View.VISIBLE) {
                            ui.removeCallbacks(amooTick);
                            // 只读模式：打开会话时读一次，之后不再轮询，避免抢官方接收
                            if (!Prefs.readOnly(MainActivity.this)) {
                                ui.postDelayed(amooTick, fgot == null ? 3000 : 800);
                            }
                        }
                    }
                });
            }
        }).start();
    }

    /** 把读取失败翻译成人话：分不清原因时用户只会以为坏了 */
    private String friendlyAmooError(String fe) {
        String e = fe == null ? "" : fe.trim();
        if (e.length() == 0) return "这个会话还没有消息";
        String low = e.toLowerCase();
        if (low.contains("timeout") || low.contains("timed out") || e.contains("超时")) {
            return "读取超时，下拉重试一次";
        }
        if (low.contains("not found") || low.contains("404") || e.contains("不存在")) {
            return "会话不存在，可能已被删除";
        }
        if (low.contains("refused") || low.contains("connect") || e.contains("连不上") || e.contains("失败")) {
            if (!OpenClawClient.proxyAlive()) return "转发服务没连上，稍后自动重试";
        }
        return "读取失败：" + e;
    }

    /** 卡住自愈：界面一直“思考中”、但服务端其实已经结束，就自动收尾 */
    private final java.util.HashSet<String> autoAborted = new java.util.HashSet<String>();
    private final java.util.HashSet<String> stuckHinted = new java.util.HashSet<String>();
    private long lastStuckCheckAt = 0;

    private void checkStuck() {
        if (rootTask == null || rootTask.getVisibility() != View.VISIBLE) return;
        if (System.currentTimeMillis() - lastStuckCheckAt < 60000) return;
        lastStuckCheckAt = System.currentTimeMillis();
        final String id = curTaskId;
        if (id == null || id.length() < 6) return;
        org.json.JSONArray arr = amooCache.get(id);
        if (arr == null || arr.length() == 0) return;
        JSONObject last = arr.optJSONObject(arr.length() - 1);
        if (last == null) return;
        if (!"user".equals(last.optString("role"))) return;
        long ts = last.optLong("timestamp", 0);
        if (ts <= 0) return;
        long age = System.currentTimeMillis() - ts;
        // 5 分钟没动静先给一句解释，别让人干等：这类服务授权只能去官方点
        if (age > 5 * 60 * 1000 && !stuckHinted.contains(id)) {
            stuckHinted.add(id);
            ui.post(new Runnable() {
                public void run() {
                    if (curTaskId == null || !curTaskId.equals(id)) return;
                    taskChat.addView(bubble("如果一直停在这里，可能是需要授权。这类服务授权要在官方 Amoo 里点一下，点完这边会自动接着走。", false));
                }
            });
        }
        if (age < 20 * 60 * 1000) return;
        if (autoAborted.contains(id)) return;
        new Thread(new Runnable() {
            public void run() {
                boolean done = false;
                try {
                    JSONObject pr = new JSONObject();
                    pr.put("limit", 50);
                    JSONObject r = OpenClawClient.call(MainActivity.this, "sessions.list", pr, 8000);
                    if (r.optBoolean("ok", false)) {
                        JSONObject pl = r.optJSONObject("payload");
                        org.json.JSONArray ss = pl == null ? null : pl.optJSONArray("sessions");
                        String want = id.startsWith("amoo:") ? id.substring(5) : id;
                        if (ss != null) {
                            for (int i = 0; i < ss.length(); i++) {
                                JSONObject o = ss.optJSONObject(i);
                                if (o == null) continue;
                                if (!want.equals(o.optString("key", ""))) continue;
                                String st = o.optString("status", "");
                                done = "done".equals(st) || "killed".equals(st) || "idle".equals(st);
                                break;
                            }
                        }
                    }
                } catch (Throwable ignored) {
                }
                if (!done) return;
                autoAborted.add(id);
                try {
                    JSONObject pr2 = new JSONObject();
                    String k2 = id.startsWith("amoo:") ? id.substring(5) : id;
                    pr2.put("sessionKey", k2);
                    pr2.put("sessionId", k2);
                    OpenClawClient.call(MainActivity.this, "chat.abort", pr2, 8000);
                } catch (Throwable ignored) {
                }
                ui.post(new Runnable() {
                    public void run() {
                        Toast.makeText(MainActivity.this, "这个任务看起来已经结束，已自动收尾", Toast.LENGTH_SHORT).show();
                        ui.removeCallbacks(amooTick);
                        ui.postDelayed(amooTick, 300);
                    }
                });
            }
        }).start();
    }

    /** 把增量并进本地缓存（按 seq 去重、有序） */
    private void mergeAmoo(String id, org.json.JSONArray add, int maxSeq) {
        try { ui.post(new Runnable() { public void run() { scanAuthRequests(); } }); } catch (Throwable ignored) {}
        org.json.JSONArray old = amooCache.get(id);
        java.util.TreeMap<Integer, JSONObject> map = new java.util.TreeMap<Integer, JSONObject>();
        if (old != null) {
            for (int i = 0; i < old.length(); i++) {
                JSONObject o = old.optJSONObject(i);
                if (o == null) continue;
                map.put(o.optInt("seq", i), o);
            }
        }
        for (int i = 0; i < add.length(); i++) {
            JSONObject o = add.optJSONObject(i);
            if (o == null) continue;
            int sq = o.optInt("seq", 0);
            if (sq > 0) map.put(sq, o);
        }
        while (map.size() > 300) map.remove(map.firstKey());
        org.json.JSONArray merged = new org.json.JSONArray();
        for (Integer k : map.keySet()) merged.put(map.get(k));
        amooCache.put(id, merged);
        amooVer++;
        if (maxSeq > 0) {
            Integer prev = amooSeq.get(id);
            if (prev == null || prev.intValue() != maxSeq) {
                amooSeq.put(id, maxSeq);
                saveAmooSeq();
            }
        }
    }

    /** 对话游标落盘：App 重启后接着上次的位置增量，不用整段重读 */
    private void saveAmooSeq() {
        try {
            JSONObject o = new JSONObject();
            for (java.util.Map.Entry<String, Integer> e : amooSeq.entrySet()) {
                o.put(e.getKey(), e.getValue());
            }
            Prefs.set(this, "amoo_seq", o.toString());
        } catch (Exception ignored) {
        }
    }

    private void loadAmooSeq() {
        try {
            String raw = Prefs.get(this, "amoo_seq", "");
            if (raw == null || raw.length() == 0) return;
            JSONObject o = new JSONObject(raw);
            java.util.Iterator<String> it = o.keys();
            while (it.hasNext()) {
                String k = it.next();
                int v = o.optInt(k, 0);
                if (v > 0) amooSeq.put(k, v);
            }
        } catch (Exception ignored) {
        }
    }

    private void optAdd(String id, String text) {
        if (id == null || id.length() == 0 || text == null || text.trim().length() == 0) return;
        synchronized (optimistic) {
            java.util.ArrayList<String> l = optimistic.get(id);
            if (l == null) { l = new java.util.ArrayList<String>(); optimistic.put(id, l); }
            l.add(text);
            if (l.size() > 10) l.remove(0);
        }
        // 占位最多留 60 秒，防止历史一直没回来时一直挂着
        final String fid = id, ftext = text;
        ui.postDelayed(new Runnable() {
            public void run() {
                synchronized (optimistic) {
                    java.util.ArrayList<String> l = optimistic.get(fid);
                    if (l != null && l.remove(ftext)) loadAmooThread();
                }
            }
        }, 60000);
    }

    /** 排队中还没发出去的消息文本（同一内容可能排了多条，按次数算） */
    private java.util.HashMap<String, Integer> queuedTexts(String id) {
        java.util.HashMap<String, Integer> m = new java.util.HashMap<String, Integer>();
        try {
            if (id == null || !id.startsWith("amoo:")) return m;
            org.json.JSONArray a = AmooQueue.list(id.substring(5));
            if (a == null) return m;
            for (int i = 0; i < a.length(); i++) {
                JSONObject o = a.optJSONObject(i);
                if (o == null) continue;
                String t = o.optString("text", "").trim();
                if (t.length() == 0) continue;
                Integer c = m.get(t);
                m.put(t, Integer.valueOf(c == null ? 1 : c.intValue() + 1));
            }
        } catch (Throwable ignored) {
        }
        return m;
    }

    private java.util.ArrayList<String> optList(String id) {
        synchronized (optimistic) {
            return optimistic.get(id);
        }
    }

    /* ===== 全局授权浮层 =====
     * 会话里的卡片只有打开那个会话才看得到；
     * 用户退出会话、或者根本没进那个会话时，用这层浮在所有页面上面的卡片兜住。
     */
    private void buildAuthOverlay() {
        if (hostShell == null) return;
        authOverlay = new LinearLayout(this);
        authOverlay.setOrientation(LinearLayout.VERTICAL);
        authOverlay.setPadding(dp(12), dp(12), dp(12), 0);
        authOverlay.setVisibility(View.GONE);
        FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.gravity = Gravity.TOP;
        authOverlay.setLayoutParams(lp);
        hostShell.addView(authOverlay);
    }

    /** 扫所有缓存过的会话，找出还没人点过的授权请求，挑最新的一条顶到浮层上 */
    private void scanAuthRequests() {
        if (authOverlay == null) return;
        String bestKey = null;
        JSONObject best = null;
        long bestTs = -1;
        for (java.util.Map.Entry<String, org.json.JSONArray> e : amooCache.entrySet()) {
            String key = e.getKey();
            org.json.JSONArray msgs = e.getValue();
            if (msgs == null || msgs.length() == 0) continue;
            JSONObject req = null;
            int reqAt = -1;
            for (int i = msgs.length() - 1; i >= 0; i--) {
                JSONObject m = msgs.optJSONObject(i);
                if (m == null) continue;
                JSONObject a = parseAuth(m.optString("text", ""));
                if (a != null) { req = a; reqAt = i; break; }
            }
            if (req == null) continue;
            String aid = req.optString("id", "");
            if (AuthStore.handled(this, aid)) continue;
            boolean answered = false;
            for (int i = reqAt + 1; i < msgs.length(); i++) {
                JSONObject m = msgs.optJSONObject(i);
                if (m == null) continue;
                if (!"user".equals(m.optString("role", ""))) continue;
                String t = m.optString("text", "");
                if (t.startsWith("授权｜") && t.contains("｜" + aid)) { answered = true; break; }
            }
            if (answered) continue;
            JSONObject last = msgs.optJSONObject(msgs.length() - 1);
            long ts = last == null ? 0 : last.optLong("timestamp", 0);
            if (ts >= bestTs) {
                bestTs = ts;
                best = req;
                bestKey = key;
            }
        }
        if (best == null) {
            AuthPopup.hide();
            if (authNotifiedId != null) {
                AuthNotify.clear(this, authNotifiedId);
                authNotifiedId = null;
            }
            authOverlay.removeAllViews();
            authOverlay.setVisibility(View.GONE);
            return;
        }
        // 统一用一个悬浮卡：在 App 里、在桌面、在别的应用中都弹它
        final String nid = best.optString("id", "");
        if (AuthPopup.canDraw(this)) {
            AuthPopup.show(this, nid, bestKey,
                    best.optString("title", "需要你确认一下"),
                    best.optString("detail", ""));
            // 有悬浮卡就不再用会话浮层和通知，避免同时冒出来好几个
            authOverlay.removeAllViews();
            authOverlay.setVisibility(View.GONE);
            if (authNotifiedId != null) {
                AuthNotify.clear(this, authNotifiedId);
                authNotifiedId = null;
            }
            return;
        }
        // 没有「显示在其他应用上层」权限：先要一次权限，同时用 App 内浮层顶着
        if (!askedOverlayPerm) {
            askedOverlayPerm = true;
            try {
                android.content.Intent it = new android.content.Intent(
                        android.provider.Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                        android.net.Uri.parse("package:" + getPackageName()));
                it.addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK);
                startActivity(it);
            } catch (Throwable ignored) {
            }
        }
        if (!nid.equals(authNotifiedId)) {
            if (authNotifiedId != null) AuthNotify.clear(this, authNotifiedId);
            AuthNotify.show(this, nid, bestKey,
                    best.optString("title", "需要你确认一下"),
                    best.optString("detail", ""));
            authNotifiedId = nid;
        }
        showAuthOverlay(bestKey, best);
    }

    private void showAuthOverlay(final String sessionKey, JSONObject req) {
        authOverlay.removeAllViews();
        final String aid = req.optString("id", "");
        String title = req.optString("title", "需要你确认一下");
        String detail = req.optString("detail", "");

        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        GradientDrawable cg = new GradientDrawable();
        cg.setColor(0xFF1F2733);
        cg.setCornerRadius(dp(10));
        cg.setStroke(1, 0xFFFFC24B);
        card.setBackground(cg);
        card.setPadding(dp(12), dp(10), dp(12), dp(10));

        TextView h = new TextView(this);
        h.setText("需要你确认 · 不在当前会话");
        h.setTextColor(0xFFE6E8EB);
        h.setTextSize(12);
        h.setTypeface(null, Typeface.BOLD);
        card.addView(h);

        TextView t1 = new TextView(this);
        t1.setText(title);
        t1.setTextColor(Color.WHITE);
        t1.setTextSize(13);
        t1.setPadding(0, dp(4), 0, 0);
        card.addView(t1);

        if (detail.length() > 0) {
            TextView t2 = new TextView(this);
            t2.setText(detail);
            t2.setTextColor(0xFF9AA4B2);
            t2.setTextSize(11);
            t2.setPadding(0, dp(2), 0, 0);
            card.addView(t2);
        }

        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setPadding(0, dp(8), 0, 0);
        row.addView(overlayBtn("\u5141\u8bb8\u4e00\u6b21", 0xFF2E7D32, sessionKey, aid, "\u5141\u8bb8\u4e00\u6b21"));
        row.addView(overlayBtn("\u59cb\u7ec8\u5141\u8bb8", 0xFF1565C0, sessionKey, aid, "\u59cb\u7ec8\u5141\u8bb8"));
        row.addView(overlayBtn("\u62d2\u7edd", 0xFF7A2E2E, sessionKey, aid, "\u62d2\u7edd"));
        card.addView(row);

        TextView go = new TextView(this);
        go.setText("\u70b9\u4e00\u4e0b\u8fdb\u5165\u8be5\u4f1a\u8bdd");
        go.setTextColor(0xFF7AB0FF);
        go.setTextSize(11);
        go.setPadding(0, dp(8), 0, 0);
        go.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) {
                openAmooSession(sessionKey, "");
                scanAuthRequests();
            }
        });
        card.addView(go);

        authOverlay.addView(card);
        authOverlay.setVisibility(View.VISIBLE);
    }

    private Button overlayBtn(String label, int color, final String sessionKey,
                              final String id, final String choice) {
        Button b = new Button(this);
        b.setText(label);
        b.setAllCaps(false);
        b.setTextSize(12);
        b.setTextColor(Color.WHITE);
        GradientDrawable d = new GradientDrawable();
        d.setColor(color);
        d.setCornerRadius(dp(8));
        b.setBackground(d);
        b.setPadding(dp(10), 0, dp(10), 0);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, dp(34));
        lp.rightMargin = dp(8);
        b.setLayoutParams(lp);
        b.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) {
                answerFromOverlay(sessionKey, id, choice);
            }
        });
        return b;
    }

    /** 不在会话里也能作答：直接把答复发进那个会话，跟会话内点按钮效果一致 */
    private void answerFromOverlay(final String sessionKey, final String id, final String choice) {
        AuthStore.markHandled(this, id, choice);
        if (authOverlay != null) {
            authOverlay.removeAllViews();
            authOverlay.setVisibility(View.GONE);
        }
        final String text = "\u6388\u6743\uff5c" + choice + "\uff5c" + id;
        if (sessionKey == null || sessionKey.length() == 0) return;
        new Thread(new Runnable() {
            public void run() {
                try {
                    AmooQueue.fastSend(MainActivity.this, sessionKey, text, "phone");
                    WsServer.notifyChanged(sessionKey);
                } catch (Throwable ignored) {
                }
            }
        }).start();
        if (curTaskId != null && curTaskId.equals(sessionKey)) {
            refreshAuthCard();
            loadAmooThread();
        }
    }

    /* ===== 授权卡片：助手在等确认时，两端会话都能看到、都能点 =====
     *
     * 约定：助手在回复里带一行 [[AUTH]]{json}，端上据此渲染成卡片；
     * 谁点了就往会话里发一条「授权｜允许一次｜<id>」，
     * 这条消息会同步到另一端，另一端看到答复后卡片自动收起。
     */
    private static final String AUTH_TAG = "[[AUTH]]";

    /** 从文本里取出授权请求（没有就返回 null） */
    private static JSONObject parseAuth(String text) {
        if (text == null) return null;
        int i = text.indexOf(AUTH_TAG);
        if (i < 0) return null;
        int from = i + AUTH_TAG.length();
        int to = text.indexOf('\n', from);
        String js = (to < 0 ? text.substring(from) : text.substring(from, to)).trim();
        try {
            JSONObject o = new JSONObject(js);
            if (o.optString("id", "").length() == 0) return null;
            return o;
        } catch (Exception e) {
            return null;
        }
    }

    /** 把授权标记那一行从正文里去掉，别让用户看到原始 json */
    private static String stripAuthLine(String text) {
        if (text == null || text.indexOf(AUTH_TAG) < 0) return text == null ? "" : text;
        StringBuilder sb = new StringBuilder();
        String[] lines = text.split("\n", -1);
        for (int i = 0; i < lines.length; i++) {
            if (lines[i].indexOf(AUTH_TAG) >= 0) continue;
            if (sb.length() > 0) sb.append('\n');
            sb.append(lines[i]);
        }
        return sb.toString();
    }

    /** 授权答复在会话里显示成一行小字，不占一个大气泡 */
    private View authAnswerLine(String text) {
        TextView tv = new TextView(this);
        String[] parts = text.split("｜");
        String choice = parts.length > 1 ? parts[1] : "已处理";
        String who = "user".equals("user") ? "" : "";
        tv.setText("已授权：" + choice);
        tv.setTextColor(0xFF8A93A3);
        tv.setTextSize(11);
        tv.setGravity(Gravity.CENTER);
        tv.setPadding(0, dp(6), 0, dp(6));
        return tv;
    }

    /** 按当前会话里的最后一条授权请求刷新卡片 */
    private void refreshAuthCard() {
        // 统一走悬浮卡，会话里不再单独画一张
        if (authBar == null) return;
        authBar.removeAllViews();
        authBar.setVisibility(View.GONE);
        if (true) return;
        if (curTaskId == null || !curTaskId.startsWith("amoo:")) return;
        org.json.JSONArray msgs = amooCache.get(curTaskId);
        if (msgs == null || msgs.length() == 0) return;

        JSONObject req = null;
        int reqAt = -1;
        for (int i = msgs.length() - 1; i >= 0; i--) {
            JSONObject m = msgs.optJSONObject(i);
            if (m == null) continue;
            JSONObject a = parseAuth(m.optString("text", ""));
            if (a != null) { req = a; reqAt = i; break; }
        }
        if (req == null) return;
        final String aid = req.optString("id", "");

        // 这条请求之后已经有人答过了（本人点、或者另一端点的），就不用再显示
        for (int i = reqAt + 1; i < msgs.length(); i++) {
            JSONObject m = msgs.optJSONObject(i);
            if (m == null) continue;
            if (!"user".equals(m.optString("role", ""))) continue;
            String t = m.optString("text", "");
            if (t.startsWith("授权｜") && t.contains("｜" + aid)) return;
        }
        if (AuthStore.handled(this, aid)) return;

        String title = req.optString("title", "需要你确认一下");
        String detail = req.optString("detail", "");

        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        GradientDrawable cg = new GradientDrawable();
        cg.setColor(0xFF1F2733);
        cg.setCornerRadius(dp(10));
        cg.setStroke(1, 0xFF3A6EA5);
        card.setBackground(cg);
        card.setPadding(dp(12), dp(10), dp(12), dp(10));

        TextView h = new TextView(this);
        h.setText("需要你确认");
        h.setTextColor(0xFFFFC24B);
        h.setTextSize(13);
        h.setTypeface(null, Typeface.BOLD);
        card.addView(h);

        TextView t1 = new TextView(this);
        t1.setText(title);
        t1.setTextColor(Color.WHITE);
        t1.setTextSize(13);
        t1.setPadding(0, dp(4), 0, 0);
        card.addView(t1);

        if (detail.length() > 0) {
            TextView t2 = new TextView(this);
            t2.setText(detail);
            t2.setTextColor(0xFF9AA4B2);
            t2.setTextSize(11);
            t2.setPadding(0, dp(2), 0, 0);
            card.addView(t2);
        }

        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setPadding(0, dp(8), 0, 0);
        row.addView(authBtn("允许一次", 0xFF2E7D32, aid, "允许一次"));
        row.addView(authBtn("始终允许", 0xFF1565C0, aid, "始终允许"));
        row.addView(authBtn("拒绝", 0xFF7A2E2E, aid, "拒绝"));
        card.addView(row);

        authBar.addView(card, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        authBar.setVisibility(View.VISIBLE);
    }

    private Button authBtn(String label, int color, final String id, final String choice) {
        Button b = new Button(this);
        b.setText(label);
        b.setAllCaps(false);
        b.setTextSize(12);
        b.setTextColor(Color.WHITE);
        GradientDrawable d = new GradientDrawable();
        d.setColor(color);
        d.setCornerRadius(dp(8));
        b.setBackground(d);
        b.setPadding(dp(10), 0, dp(10), 0);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, dp(34));
        lp.rightMargin = dp(8);
        b.setLayoutParams(lp);
        b.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) {
                sendAuthAnswer(id, choice);
            }
        });
        return b;
    }

    /** 点按钮：本机先收起卡片，再把答复当一条消息发进会话，另一端收到后同步收起 */
    private void sendAuthAnswer(String id, String choice) {
        AuthStore.markHandled(this, id, choice);
        if (authBar != null) authBar.setVisibility(View.GONE);
        if (etTaskInput == null) return;
        etTaskInput.setText("授权｜" + choice + "｜" + id);
        sendTaskMsg();
    }

    private void renderAmooMsgs(org.json.JSONArray msgs) {
        maybeSpeakLatest(msgs);
        renderQueueBar();
        refreshAuthCard();
        int n = msgs.length();
        if (n == amooLoadedCount && amooVer == amooRenderedVer) return;
        amooLoadedCount = n;
        amooRenderedVer = amooVer;
        taskChat.removeAllViews();
        // 会话很长时只画最近 40 条，上面的按需展开，打开更快
        int startAt = 0;
        if (!amooShowAll && n > 40) startAt = n - 40;
        if (startAt > 0) {
            TextView more = new TextView(this);
            more.setText("查看更早的 " + startAt + " 条");
            more.setTextColor(0xFF6E8BB5);
            more.setTextSize(11);
            more.setPadding(0, dp(6), 0, dp(6));
            more.setOnClickListener(new View.OnClickListener() {
                public void onClick(View v) {
                    amooShowAll = true;
                    amooLoadedCount = -1;
                    amooRenderedVer = -1;
                    org.json.JSONArray a = amooCache.get(curTaskId);
                    if (a != null) renderAmooMsgs(a);
                }
            });
            taskChat.addView(more);
        }
        boolean any = false;
        java.util.ArrayList<String> pendTools = new java.util.ArrayList<String>();
        StringBuilder pendThink = new StringBuilder();
        int pendCount = 0;
        for (int i = startAt; i < n; i++) {
            JSONObject m = msgs.optJSONObject(i);
            if (m == null) continue;
            String txt = m.optString("text", "");
            boolean hasText = txt != null && txt.trim().length() > 0;
            String who = m.optString("who", "");
            boolean mine = "me".equals(who) || "user".equals(m.optString("role", ""));
            String src = m.optString("src", "");
            String ts = String.valueOf(m.optLong("timestamp", 0));
            if (MsgHidden.has(this, curTaskId + "|" + ts)) continue;

            if (!mine && !hasText) {
                // 只有工具调用、没有正文的中间态：攒着，别一条一行地糊满屏
                String th = plainText(m.optString("thinking", "")).trim();
                if (th.length() > 0) {
                    if (pendThink.length() > 0) pendThink.append("\n");
                    pendThink.append(th);
                }
                org.json.JSONArray tools = m.optJSONArray("tools");
                if (tools != null) {
                    for (int k = 0; k < tools.length(); k++) {
                        String nm = tools.optString(k, "");
                        if (nm.length() > 0 && !pendTools.contains(nm)) pendTools.add(nm);
                    }
                }
                pendCount++;
                continue;
            }
            if (pendCount > 0) {
                taskChat.addView(amooThinkGroup(pendTools, pendThink.toString(), pendCount, false, false));
                pendTools = new java.util.ArrayList<String>();
                pendThink = new StringBuilder();
                pendCount = 0;
                any = true;
            }
            if (!mine) {
                String shown = stripAuthLine(txt);
                if (shown.trim().length() > 0) taskChat.addView(amooText(shown, ts));
            } else if (txt.startsWith("授权｜")) {
                taskChat.addView(authAnswerLine(txt));
            } else {
                String label = "pc".equals(src) ? "电脑" : "手机";
                taskChat.addView(myBubble(txt, label, ts));
            }
            any = true;
        }
        // 刚发出去还没同步回来的消息，先挂在最底下
        java.util.ArrayList<String> opt = optList(curTaskId);
        // 还在排队、没真发出去的消息只该出现在输入框上面的小字里
        java.util.HashMap<String, Integer> queued = queuedTexts(curTaskId);
        if (opt != null && opt.size() > 0) {
            for (String t : new java.util.ArrayList<String>(opt)) {
                Integer qc = queued.get(t.trim());
                if (qc != null && qc.intValue() > 0) {        // 排着的，先不画
                    queued.put(t.trim(), Integer.valueOf(qc.intValue() - 1));
                    continue;
                }
                boolean inHistory = false;
                for (int i = 0; i < n; i++) {
                    JSONObject m0 = msgs.optJSONObject(i);
                    if (m0 == null) continue;
                    if (!"user".equals(m0.optString("role", ""))) continue;
                    if (m0.optString("text", "").trim().equals(t.trim())) { inHistory = true; break; }
                }
                if (inHistory) {
                    opt.remove(t);
                } else {
                    taskChat.addView(myBubble(t, "手机", String.valueOf(System.currentTimeMillis())));
                    any = true;
                }
            }
        }
        amooRunning = false;
        if (pendCount == 0 && curTaskId != null && curTaskId.startsWith("amoo:")) {
            // 消息发出去了但还没回复：用队列的“在跑”标记兜底，和电脑端同一个判据
            java.util.ArrayList<String> tlist = new java.util.ArrayList<String>();
            if (!curTaskSettled() && AmooQueue.isRunning(curTaskId.substring(5))) {
                Long at2 = abortedAt.get(curTaskId);
                boolean justAborted2 = at2 != null && System.currentTimeMillis() - at2.longValue() < 5 * 60 * 1000;
                if (!justAborted2) {
                    taskChat.addView(amooThinkGroup(tlist, "", 0, true, false));
                    any = true;
                }
            }
        }
        if (pendCount > 0) {
            // 最后一组还没落正文，就是正在干活；这个会话刚中止过就先不当成在跑
            Long at = abortedAt.get(curTaskId);
            boolean justAborted = at != null && System.currentTimeMillis() - at.longValue() < 5 * 60 * 1000;
            boolean stillRunning = !justAborted && !curTaskSettled();
            amooRunning = stillRunning;
            taskChat.addView(amooThinkGroup(pendTools, pendThink.toString(), pendCount, stillRunning, justAborted));
            any = true;
        }
        // 最后一条是 Amoo 的回复 → 这一轮结束了，排队里的可以放行
        for (int i = n - 1; i >= 0; i--) {
            JSONObject m0 = msgs.optJSONObject(i);
            if (m0 == null) continue;
            boolean mine0 = "me".equals(m0.optString("who", ""))
                    || "user".equals(m0.optString("role", ""));
            if (!mine0 && curTaskId != null && curTaskId.startsWith("amoo:")) {
                AmooQueue.markIdle(curTaskId.substring(5));
            }
            break;
        }

        if (!any) {
            TextView empty = new TextView(this);
            empty.setText("这里还没有消息");
            empty.setTextColor(MUTED);
            empty.setTextSize(12);
            taskChat.addView(empty);
        }
        scrollChatToBottom();
    }

    /** 中止当前会话正在跑的这一轮，并清掉排队里的消息 */
    private void abortCurrentTask() {
        if (curTaskId == null || !curTaskId.startsWith("amoo:")) return;
        final String key = curTaskId.substring(5);
        new Thread(new Runnable() {
            public void run() {
                JSONObject pr = new JSONObject();
                try {
                    pr.put("sessionKey", key);
                    pr.put("sessionId", key);
                } catch (Exception ignored) {
                }
                final JSONObject r = OpenClawClient.call(MainActivity.this, "chat.abort", pr, 25000);
                if (r.optBoolean("ok", false)) {
                    // 只叫停这一轮，排队里的不清理，接着往下发
                    AmooQueue.releaseNow(key);
                    String tk = curTaskId == null ? "" : curTaskId;
                    if (tk.length() > 0) abortedAt.put(tk, Long.valueOf(System.currentTimeMillis()));
                }
                ui.post(new Runnable() {
                    public void run() {
                        if (r.optBoolean("ok", false)) {
                            Toast.makeText(MainActivity.this, "已中止，排队里的会接着发", Toast.LENGTH_SHORT).show();
                        } else {
                            Toast.makeText(MainActivity.this,
                                    "中止失败：" + r.optString("error", "没连上"), Toast.LENGTH_LONG).show();
                        }
                        renderQueueBar();
                        loadAmooThread();
                    }
                });
            }
        }).start();
    }

    /** 把一段工具调用合成一行灰字，点一下才展开详情 */
    private LinearLayout amooThinkGroup(java.util.List<String> tools, String think, int steps, boolean running, boolean aborted) {
        LinearLayout wrap = new LinearLayout(this);
        wrap.setOrientation(LinearLayout.VERTICAL);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.topMargin = dp(8);
        wrap.setLayoutParams(lp);

        final StringBuilder h = new StringBuilder(running ? "思考中…" : "思考过程");
        if (steps > 1) h.append(" · ").append(steps).append(" 步");
        if (tools != null && tools.size() > 0) {
            h.append(" · ");
            for (int i = 0; i < tools.size() && i < 3; i++) {
                if (i > 0) h.append("、");
                h.append(tools.get(i));
            }
            if (tools.size() > 3) h.append(" 等");
        }

        final TextView head = new TextView(this);
        head.setTextColor(0xFF7C8798);
        head.setTextSize(10);
        head.setPadding(0, dp(2), 0, dp(2));
        if (running) {
            // 正在跑的时候给个「中止」，发错了能立刻叫停
            LinearLayout topRow = new LinearLayout(this);
            topRow.setOrientation(LinearLayout.HORIZONTAL);
            topRow.setGravity(Gravity.CENTER_VERTICAL);
            topRow.addView(head, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
            TextView abort = new TextView(this);
            abort.setText("中止");
            abort.setTextColor(0xFFD9534F);
            abort.setTextSize(10);
            abort.setPadding(dp(8), dp(2), dp(2), dp(2));
            abort.setOnClickListener(new View.OnClickListener() {
                public void onClick(View v) {
                    abortCurrentTask();
                }
            });
            topRow.addView(abort);
            wrap.addView(topRow);
        } else if (aborted) {
            // 叫停之后把红色「中止」换成绿色「已中止」，状态一眼看得出来
            LinearLayout topRow = new LinearLayout(this);
            topRow.setOrientation(LinearLayout.HORIZONTAL);
            topRow.setGravity(Gravity.CENTER_VERTICAL);
            topRow.addView(head, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
            TextView done = new TextView(this);
            done.setText("已中止");
            done.setTextColor(0xFF2E9E5B);
            done.setTextSize(10);
            done.setPadding(dp(8), dp(2), dp(2), dp(2));
            topRow.addView(done);
            wrap.addView(topRow);
        } else {
            wrap.addView(head);
        }

        final TextView body = new TextView(this);
        boolean hasBody = think != null && think.trim().length() > 0;
        if (hasBody) {
            String t2 = think.trim();
            if (t2.length() > 800) t2 = t2.substring(0, 800) + "…";
            body.setText(t2);
            body.setTextColor(0xFF6E7889);
            body.setTextSize(11);
            body.setLineSpacing(dp(3), 1f);
            LinearLayout.LayoutParams bl = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            bl.topMargin = dp(2);
            wrap.addView(body, bl);
            body.setVisibility(View.GONE);
        }
        final boolean canFold = hasBody;
        head.setText(h.toString() + (canFold ? " ▸" : ""));
        head.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) {
                if (!canFold) return;
                boolean show = body.getVisibility() != View.VISIBLE;
                body.setVisibility(show ? View.VISIBLE : View.GONE);
                head.setText(h.toString() + (show ? " ▾" : " ▸"));
            }
        });
        return wrap;
    }

    /** 正文里的链接：自己用 Span 挂上，不依赖系统的 Linkify 猜测 */
    private static final java.util.regex.Pattern URL_PAT = java.util.regex.Pattern.compile(
            "(?i)(?:https?://[^\\s\\u4e00-\\u9fa5\"'`<>\\[\\](){}（）【】「」，。；：、！？]+"
                    + "|(?<![\\w./])(?:\\d{1,3}\\.\\d{1,3}\\.\\d{1,3}\\.\\d{1,3}|[a-z0-9-]+\\.[a-z]{2,})(?::\\d+)?/[^\\s\\u4e00-\\u9fa5\"'`<>\\[\\](){}（）【】「」，。；：、！？]*)");

    /** 切断尾巴上粘着的标点和反引号 */
    private static String trimUrl(String u) {
        if (u == null) return "";
        String junk = "`'\".,;:!?)]}>）】」，。；：、！？";
        int end = u.length();
        while (end > 0 && junk.indexOf(u.charAt(end - 1)) >= 0) end--;
        return u.substring(0, end);
    }

    private void linkify(TextView tv) {
        CharSequence src = tv.getText();
        if (src == null) return;
        String text = src.toString();
        android.text.SpannableString sp = new android.text.SpannableString(text);
        java.util.regex.Matcher m = URL_PAT.matcher(text);
        boolean any = false;
        while (m.find()) {
            int a = m.start();
            String url = trimUrl(m.group());
            if (url.length() < 6) continue;
            int b = a + url.length();
            final String target = url.startsWith("http") ? url : "http://" + url;
            sp.setSpan(new android.text.style.ClickableSpan() {
                public void onClick(View v) { openUrl(target); }
                public void updateDrawState(android.text.TextPaint ds) {
                    ds.setColor(0xFF7FB2FF);
                    ds.setUnderlineText(true);
                }
            }, a, b, android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            any = true;
        }
        tv.setText(any ? sp : text);
        if (any) tv.setMovementMethod(android.text.method.LinkMovementMethod.getInstance());
    }

    private static final java.util.regex.Pattern IMG_URL = java.util.regex.Pattern.compile(
            "(?i)https?://[^\\s\\)\\]\\}>\"'，。；]+?\\.(?:png|jpe?g|gif|webp|bmp)(?:\\?[^\\s\\)\\]\\}>\"']*)?");

    private java.util.List<String> imageUrlsOf(String text) {
        java.util.List<String> out = new java.util.ArrayList<String>();
        if (text == null) return out;
        java.util.regex.Matcher m = IMG_URL.matcher(text);
        while (m.find()) {
            String u = m.group();
            if (!out.contains(u)) out.add(u);
        }
        return out;
    }

    /** 这条消息的附件里有没有「本机真实存在」的图片（电脑路径、已删文件都不算，那些还得靠直链） */
    private static boolean hasLocalImage(String body) {
        List<String> paths = attachOf(body);
        for (int i = 0; i < paths.size(); i++) {
            String p = paths.get(i);
            // 相册选出来的附件是 content:// 或 file:// 的 URI：没有扩展名、也不是 File 路径，
            // 原来会被判成“本机没有这张图”，于是又画了一张直链缩略图，看着就是两张一样的
            if (p.startsWith("content://")) return true;
            if (p.startsWith("file://")) {
                if (isImgPath(p.substring(7))) return true;
                continue;
            }
            if (!isImgPath(p)) continue;
            // 分区存储下 File.exists() 对 /storage/emulated/0 常常返回 false，
            // 于是被判成“本机没有”，又去画直链那张，看着就是两张一样的图
            if (p.startsWith("/storage/") || p.startsWith("/sdcard/")) return true;
            try {
                if (new java.io.File(p).exists()) return true;
            } catch (Throwable ignored) {
            }
        }
        return false;
    }

    /** 去掉末尾「图片直链：...」那一段（直链是给电脑和云端看的，本机不需要再画一张） */
    private static String withoutLinkLine(String body) {
        if (body == null) return "";
        int i = body.indexOf(LINK_TAG);
        if (i < 0) return body;
        return body.substring(0, i).trim();
    }

    /** 正文配图：本地附件已经有图时，直链那张就是同一张，只留一个缩略图 */
    private void addBodyImages(LinearLayout wrap, String text) {
        addWebImages(wrap, hasLocalImage(text) ? withoutLinkLine(text) : text);
    }

    /** 正文里的网络图片：显示成缩略图，点一下用浏览器打开原图 */
    private void addWebImages(LinearLayout wrap, String text) {
        java.util.List<String> urls = imageUrlsOf(text);
        if (urls.isEmpty()) return;
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams rlp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        rlp.topMargin = dp(6);
        for (int i = 0; i < urls.size() && i < 4; i++) {
            final String u = urls.get(i);
            ImageView iv = new ImageView(this);
            iv.setScaleType(ImageView.ScaleType.CENTER_CROP);
            GradientDrawable bgd = new GradientDrawable();
            bgd.setColor(0xFF1C2027);
            bgd.setCornerRadius(dp(8));
            bgd.setStroke(1, LINE);
            iv.setBackground(bgd);
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(dp(96), dp(96));
            if (i > 0) lp.leftMargin = dp(6);
            row.addView(iv, lp);
            loadThumbUrl(u, iv);
            iv.setOnClickListener(new View.OnClickListener() {
                public void onClick(View v) { openUrl(u); }
            });
        }
        wrap.addView(row, rlp);
    }

    private void openUrl(String url) {
        try {
            Intent it = new Intent(Intent.ACTION_VIEW, android.net.Uri.parse(url));
            it.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            startActivity(it);
        } catch (Throwable e) {
            Toast.makeText(this, "没有能打开这个链接的应用", Toast.LENGTH_SHORT).show();
        }
    }

    private void loadThumbUrl(final String url, final ImageView iv) {
        final java.util.HashMap<String, Bitmap> cache = urlThumbCache;
        Bitmap cached = cache.get(url);
        if (cached != null) { iv.setImageBitmap(cached); return; }
        new Thread(new Runnable() {
            public void run() {
                try {
                    java.net.HttpURLConnection c = (java.net.HttpURLConnection) new java.net.URL(url).openConnection();
                    c.setConnectTimeout(6000);
                    c.setReadTimeout(10000);
                    c.setRequestProperty("User-Agent", "Mozilla/5.0");
                    java.io.InputStream in = c.getInputStream();
                    java.io.ByteArrayOutputStream bos = new java.io.ByteArrayOutputStream();
                    byte[] buf = new byte[8192];
                    int n;
                    while ((n = in.read(buf)) > 0) bos.write(buf, 0, n);
                    in.close();
                    byte[] bytes = bos.toByteArray();
                    android.graphics.BitmapFactory.Options o = new android.graphics.BitmapFactory.Options();
                    o.inJustDecodeBounds = true;
                    android.graphics.BitmapFactory.decodeByteArray(bytes, 0, bytes.length, o);
                    int scale = 1;
                    while (o.outWidth / (scale * 2) >= 200 && o.outHeight / (scale * 2) >= 200) scale *= 2;
                    android.graphics.BitmapFactory.Options o2 = new android.graphics.BitmapFactory.Options();
                    o2.inSampleSize = scale;
                    final Bitmap bmp = android.graphics.BitmapFactory.decodeByteArray(bytes, 0, bytes.length, o2);
                    if (bmp == null) return;
                    cache.put(url, bmp);
                    ui.post(new Runnable() {
                        public void run() { iv.setImageBitmap(bmp); }
                    });
                } catch (Throwable ignored) {
                }
            }
        }).start();
    }

    /** 毫秒时间戳 → 10:24 / 3-14 10:24 */
    private String hhmmOf(String ts) {
        try {
            long v = Long.parseLong(ts == null ? "" : ts.trim());
            if (v <= 0) return "";
            java.util.Calendar c = java.util.Calendar.getInstance();
            c.setTimeInMillis(v);
            java.util.Calendar now = java.util.Calendar.getInstance();
            String hh = String.format(java.util.Locale.US, "%02d:%02d",
                    c.get(java.util.Calendar.HOUR_OF_DAY), c.get(java.util.Calendar.MINUTE));
            boolean sameDay = c.get(java.util.Calendar.YEAR) == now.get(java.util.Calendar.YEAR)
                    && c.get(java.util.Calendar.DAY_OF_YEAR) == now.get(java.util.Calendar.DAY_OF_YEAR);
            if (sameDay) return hh;
            return (c.get(java.util.Calendar.MONTH) + 1) + "-"
                    + String.format(java.util.Locale.US, "%02d", c.get(java.util.Calendar.DAY_OF_MONTH))
                    + " " + hh;
        } catch (Throwable e) {
            return "";
        }
    }

    /** 长按消息：复制 / 编辑 / 选取文本 / 删除 */
    private void msgMenu(final String text, final String hideId, final View msgView) {
        final String[] items = new String[]{"复制", "编辑", "选取文本…", "删除"};
        new android.app.AlertDialog.Builder(this)
                .setItems(items, new android.content.DialogInterface.OnClickListener() {
                    public void onClick(android.content.DialogInterface d, int w) {
                        if (w == 0) {
                            copyText(text);
                        } else if (w == 1) {
                            // 在聊天页就放聊天输入框，在任务页就放任务输入框
                            boolean onChat = rootChat != null && rootChat.getVisibility() == View.VISIBLE;
                            EditText target = (onChat && etChatInput != null) ? etChatInput : etTaskInput;
                            if (target != null) {
                                target.setText(text == null ? "" : text);
                                target.setSelection(target.getText().length());
                                target.requestFocus();
                                Toast.makeText(MainActivity.this, "已放进输入框，改完按回车发送", Toast.LENGTH_SHORT).show();
                            }
                        } else if (w == 2) {
                            showSelectable(text);
                        } else {
                            if (hideId != null && hideId.length() > 0) {
                                MsgHidden.add(MainActivity.this, hideId);
                                amooLoadedCount = -1;
                                if (curTaskObj != null && String.valueOf(curTaskId).startsWith("amoo:")) {
                                    loadAmooThread();
                                } else if (msgView != null) {
                                    msgView.setVisibility(View.GONE);
                                }
                            } else if (msgView != null) {
                                msgView.setVisibility(View.GONE);
                            }
                        }
                    }
                })
                .show();
    }

    /** 缓存统计文字 */
    private void refreshCacheInfo() {
        if (tvCacheInfo == null) return;
        long n = CacheMgr.totalBytes();
        int c = CacheMgr.count();
        tvCacheInfo.setText("共 " + c + " 个文件，占用 " + CacheMgr.human(n)
                + "（聊天里的图片和文件）");
    }

    /** 选日期清理：只清这天及更早的 */
    private void pickCacheDate() {
        final java.util.Calendar cal = java.util.Calendar.getInstance();
        new android.app.DatePickerDialog(this, new android.app.DatePickerDialog.OnDateSetListener() {
            public void onDateSet(android.widget.DatePicker v, int y, int m, int d) {
                final int yy = y, mm = m + 1, dd = d;
                new android.app.AlertDialog.Builder(MainActivity.this)
                        .setTitle("清理缓存")
                        .setMessage("删除 " + yy + "-" + (mm < 10 ? "0" : "") + mm + "-"
                                + (dd < 10 ? "0" : "") + dd + " 及更早的图片和文件？删掉就找不回来了")
                        .setNegativeButton("取消", null)
                        .setPositiveButton("清理", new android.content.DialogInterface.OnClickListener() {
                            public void onClick(android.content.DialogInterface dlg, int w) {
                                long[] r = CacheMgr.cleanBefore(yy, mm, dd);
                                Toast.makeText(MainActivity.this,
                                        "已删除 " + r[0] + " 个文件，释放 " + CacheMgr.human(r[1]),
                                        Toast.LENGTH_SHORT).show();
                                refreshCacheInfo();
                            }
                        })
                        .show();
            }
        }, cal.get(java.util.Calendar.YEAR), cal.get(java.util.Calendar.MONTH),
                cal.get(java.util.Calendar.DAY_OF_MONTH)).show();
    }

    /** 采集关掉时，「上报通知」没有数据可发，置灰并说明 */
    private void syncReportBox() {
        if (cbReport == null) return;
        boolean on = cbEnabled == null || cbEnabled.isChecked();
        cbReport.setEnabled(on);
        cbReport.setAlpha(on ? 1f : 0.45f);
        cbReport.setText(on ? "上报通知（把采集到的通知发给电脑）"
                : "上报通知（先勾选上面的「启用采集」）");
    }

    /**
     * 对话正文：普通文字照旧，``` 代码块和 | 表格画成卡片。
     * bubble=true 用于聊天气泡（带底色圆角），false 用于任务对话（无底色）。
     */
    private void addRichBody(LinearLayout wrap, String rawText, boolean mine,
                             String hideId, View delTarget, boolean bubble) {
        // 反引号必须先留着给切分器识别 ```，只在普通文本段里剥掉；
        // 早先在这里先 plainText 再切分，反引号已经被删干净，代码块永远切不出来。
        String raw = bodyWithoutAttach(rawText);
        java.util.List<RichTextSplit.Seg> segs = RichText.split(raw);
        boolean rich = false;
        for (RichTextSplit.Seg sg : segs) {
            if (sg.kind != RichText.KIND_TEXT) { rich = true; break; }
        }
        if (!rich) {
            String body = plainText(raw);
            if (body.length() > 0) {
                wrap.addView(bodyTextView(body, mine, hideId, delTarget, bubble), bodyLp());
            }
            return;
        }
        for (RichTextSplit.Seg sg : segs) {
            if (sg.kind == RichText.KIND_TEXT) {
                String txt = plainText(sg.text);
                if (txt.trim().length() == 0) continue;
                wrap.addView(bodyTextView(txt, mine, hideId, delTarget, bubble), bodyLp());
            } else if (sg.kind == RichText.KIND_CODE) {
                wrap.addView(RichText.codeCard(this, sg.lang, sg.code), richLp());
            } else {
                wrap.addView(RichText.tableView(this, sg.rows), richLp());
            }
        }
    }

    private TextView bodyTextView(final String body, final boolean mine,
                                  final String hideId, final View delTarget, boolean bubble) {
        TextView b = new TextView(this);
        b.setText(body);
        b.setTextSize(13);
        b.setTextColor(bubble ? (mine ? 0xFFEAF0FF : 0xFFDBE2EE) : 0xFFDBE2EE);
        b.setLineSpacing(dp(4), 1f);
        if (bubble) {
            b.setPadding(dp(12), dp(10), dp(12), dp(10));
            GradientDrawable bg = new GradientDrawable();
            bg.setColor(mine ? 0xFF24304A : CARD);
            bg.setCornerRadius(dp(10));
            bg.setStroke(1, mine ? 0xFF33456B : LINE);
            b.setBackground(bg);
            b.setMaxWidth(getResources().getDisplayMetrics().widthPixels * 3 / 4);
        } else {
            b.setPadding(0, 0, dp(10), 0);
        }
        linkify(b);
        final String raw = bodyWithoutAttach(body);
        final String hide = hideId;
        b.setOnLongClickListener(new View.OnLongClickListener() {
            public boolean onLongClick(View v) {
                msgMenu(raw, hide, delTarget);
                return true;
            }
        });
        return b;
    }

    private LinearLayout.LayoutParams bodyLp() {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.topMargin = dp(3);
        return lp;
    }

    private LinearLayout.LayoutParams richLp() {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.topMargin = dp(8);
        lp.rightMargin = dp(4);
        return lp;
    }

    /** 代码块「复制」按钮用：给静态工具类留的入口 */
    static void copyToClipboardStatic(android.content.Context ctx, String text) {
        try {
            android.content.ClipboardManager cm = (android.content.ClipboardManager)
                    ctx.getSystemService(android.content.Context.CLIPBOARD_SERVICE);
            cm.setPrimaryClip(android.content.ClipData.newPlainText("stepLink",
                    text == null ? "" : text));
            Toast.makeText(ctx, "已复制", Toast.LENGTH_SHORT).show();
        } catch (Throwable e) {
            Toast.makeText(ctx, "复制失败", Toast.LENGTH_SHORT).show();
        }
    }

    private void copyText(String text) {
        try {
            android.content.ClipboardManager cm =
                    (android.content.ClipboardManager) getSystemService(android.content.Context.CLIPBOARD_SERVICE);
            cm.setPrimaryClip(android.content.ClipData.newPlainText("stepLink", text == null ? "" : text));
            Toast.makeText(this, "已复制", Toast.LENGTH_SHORT).show();
        } catch (Throwable e) {
            Toast.makeText(this, "复制失败", Toast.LENGTH_SHORT).show();
        }
    }

    /** 选取文本：弹一个能自由选中复制的小窗 */
    private void showSelectable(String text) {
        TextView tv = new TextView(this);
        tv.setText(text == null ? "" : text);
        tv.setTextSize(14);
        tv.setTextColor(0xFFE6E9EF);
        tv.setTextIsSelectable(true);
        tv.setPadding(dp(16), dp(12), dp(16), dp(12));
        android.widget.ScrollView sv = new android.widget.ScrollView(this);
        sv.addView(tv);
        new android.app.AlertDialog.Builder(this)
                .setTitle("选取文本")
                .setView(sv)
                .setPositiveButton("关闭", null)
                .show();
    }

    /** 任务对话里，用户是不是本来就在最底下 */
    private boolean taskChatAtBottom() {
        if (svTaskChat == null || taskChat == null) return true;
        int limit = taskChat.getHeight() - svTaskChat.getHeight();
        if (limit <= 0) return true;
        return svTaskChat.getScrollY() >= limit - dp(80);
    }

    /** 滚到最底部：用户自己往上翻着看的时候不打扰他 */
    private void scrollChatToBottom() {
        if (svTaskChat == null) return;
        if (!chatAutoScroll && !taskChatAtBottom()) return;
        svTaskChat.post(new Runnable() {
            public void run() {
                svTaskChat.fullScroll(View.FOCUS_DOWN);
                if (taskChat != null) svTaskChat.scrollTo(0, taskChat.getBottom());
            }
        });
        svTaskChat.postDelayed(new Runnable() {
            public void run() {
                if (taskChat != null) svTaskChat.scrollTo(0, taskChat.getBottom());
            }
        }, 120);
    }

    /** 简单去掉 markdown 记号，正文里别露出 ** 和反引号 */
    private static String plainText(String s) {
        if (s == null) return "";
        String t = s;
        t = t.replace("**", "").replace("`", "");
        t = t.replaceAll("(?m)^#{1,6}\\s*", "");
        return t;
    }

    /** Amoo 的话：在左边，不加气泡，直接一段文字 */
    private LinearLayout amooText(String text, String ts) {
        LinearLayout wrap = new LinearLayout(this);
        wrap.setOrientation(LinearLayout.VERTICAL);
        wrap.setGravity(Gravity.START);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.topMargin = dp(12);
        wrap.setLayoutParams(lp);

        String hm = hhmmOf(ts);
        if (hm.length() > 0) {
            TextView tline = new TextView(this);
            tline.setText(hm);
            tline.setTextSize(10);
            tline.setTextColor(0xFF6B7484);
            tline.setGravity(Gravity.START);
            LinearLayout.LayoutParams tlp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            tlp.bottomMargin = dp(2);
            tline.setLayoutParams(tlp);
            wrap.addView(tline);
        }

        final String amooHide = curTaskId + "|" + ts;
        addRichBody(wrap, text, false, amooHide, null, false);
        addAttachViews(wrap, text, false);
        addBodyImages(wrap, text);
        return wrap;
    }

    /** 思考过程：灰色小字，贴在 Amoo 回复上方 */
    private LinearLayout amooThink(String think, org.json.JSONArray tools, boolean running) {
        LinearLayout wrap = new LinearLayout(this);
        wrap.setOrientation(LinearLayout.VERTICAL);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.topMargin = dp(10);
        wrap.setLayoutParams(lp);

        StringBuilder h = new StringBuilder(running ? "思考中…" : "思考过程");
        if (tools != null && tools.length() > 0) {
            h.append(" · 调用 ");
            for (int i = 0; i < tools.length() && i < 3; i++) {
                if (i > 0) h.append("、");
                h.append(tools.optString(i, ""));
            }
        }
        final TextView head = new TextView(this);
        head.setTextColor(0xFF7C8798);
        head.setTextSize(10);
        wrap.addView(head);

        final TextView body = new TextView(this);
        boolean hasBody = think != null && think.trim().length() > 0;
        if (hasBody) {
            String t2 = think.trim();
            if (t2.length() > 600) t2 = t2.substring(0, 600) + "…";
            body.setText(t2);
            body.setTextColor(0xFF6E7889);
            body.setTextSize(11);
            body.setLineSpacing(dp(3), 1f);
            LinearLayout.LayoutParams bl = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            bl.topMargin = dp(2);
            wrap.addView(body, bl);
            // 默认折叠，点标题才展开，免得一大段思考内容占着屏幕挡着滑
            body.setVisibility(View.GONE);
        }
        final boolean canFold = hasBody;
        final String base = h.toString();
        head.setText(base + (canFold ? " ▸" : ""));
        head.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) {
                if (!canFold) return;
                boolean show = body.getVisibility() != View.VISIBLE;
                body.setVisibility(show ? View.VISIBLE : View.GONE);
                head.setText(base + (show ? " ▾" : " ▸"));
            }
        });
        return wrap;
    }

    /** 我这边发的（手机 / 电脑）：在右边，带气泡，上面标来源 */
    private LinearLayout myBubble(String text, String label, String ts) {
        LinearLayout wrap = new LinearLayout(this);
        wrap.setOrientation(LinearLayout.VERTICAL);
        wrap.setGravity(Gravity.END);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.topMargin = dp(12);
        wrap.setLayoutParams(lp);

        TextView who = new TextView(this);
        String hm = hhmmOf(ts);
        who.setText(label + (hm.length() > 0 ? "  " + hm : ""));
        who.setTextColor(0xFF6B7484);
        who.setTextSize(10);
        who.setGravity(Gravity.END);
        wrap.addView(who);

        addRichBody(wrap, text, true, curTaskId + "|" + ts, wrap, true);
        addAttachViews(wrap, text, true);
        addBodyImages(wrap, text);
        return wrap;
    }

    private void stopAmooTick() {
        ui.removeCallbacks(amooTick);
    }

    /* ===== 附件：图片出缩略图，点开看原图 ===== */

    private static final String ATT_TAG = "附件：";
    private static final String LINK_TAG = "图片直链：";
    private final java.util.HashMap<String, Bitmap> thumbCache = new java.util.HashMap<String, Bitmap>();
    private final java.util.HashMap<String, Bitmap> urlThumbCache = new java.util.HashMap<String, Bitmap>();

    private static boolean isImgPath(String p) {
        return p != null && p.matches("(?i).*\\.(png|jpe?g|gif|webp|bmp|svg|ico|heic|heif|avif|tiff?)$");
    }

    /** 消息正文里去掉「附件：...」那一行，附件单独用缩略图显示 */
    private static String bodyWithoutAttach(String body) {
        if (body == null) return "";
        String s = body;
        int i = s.indexOf(ATT_TAG);
        if (i >= 0) s = s.substring(0, i);
        // 直链是给电脑和云端取图用的，不该出现在消息正文里
        int j = s.indexOf(LINK_TAG);
        if (j >= 0) s = s.substring(0, j);
        return s.trim();
    }

    private static List<String> attachOf(String body) {
        List<String> out = new ArrayList<String>();
        if (body == null) return out;
        int i = body.indexOf(ATT_TAG);
        if (i < 0) return out;
        String tail = body.substring(i + ATT_TAG.length());
        int nl = tail.indexOf('\n');
        if (nl >= 0) tail = tail.substring(0, nl);
        for (String p : tail.split("、")) {
            p = p.trim();
            if (p.length() > 0) out.add(p);
        }
        return out;
    }

    private void addAttachViews(LinearLayout wrap, String body, boolean mine) {
        List<String> paths = attachOf(body);
        if (paths.isEmpty()) return;
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(mine ? Gravity.END : Gravity.START);
        row.setLayoutParams(new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        for (int i = 0; i < paths.size(); i++) {
            String p = paths.get(i);
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            if (i > 0) lp.leftMargin = dp(6);
            if (isImgPath(p)) {
                View iv = thumbView(p);              // 图片只出缩略图，不显示文件名
                ViewGroup.LayoutParams own = iv.getLayoutParams();
                if (own instanceof LinearLayout.LayoutParams) {
                    ((LinearLayout.LayoutParams) own).leftMargin = i > 0 ? dp(6) : 0;
                }
                row.addView(iv);
            } else {
                if (lp instanceof LinearLayout.LayoutParams) {
                    ((LinearLayout.LayoutParams) lp).leftMargin = i > 0 ? dp(6) : 0;
                }
                row.addView(fileChip(p), lp);        // 文件出图标卡片
            }
        }
        LinearLayout.LayoutParams rlp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        rlp.topMargin = dp(4);
        wrap.addView(row, rlp);
    }

    /** 文件卡片：图标 + 文件名 + 大小，和电脑端一个样式 */
    private View fileChip(String path) {
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.HORIZONTAL);
        box.setGravity(Gravity.CENTER_VERTICAL);
        box.setPadding(dp(10), dp(8), dp(12), dp(8));
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(0xFF1C2027);
        bg.setCornerRadius(dp(8));
        bg.setStroke(1, LINE);
        box.setBackground(bg);

        TextView icon = new TextView(this);
        icon.setText(fileIconOf(path));
        icon.setTextSize(16);
        box.addView(icon);

        String base = path;
        int cut = Math.max(base.lastIndexOf('/'), base.lastIndexOf('\\'));
        if (cut >= 0) base = base.substring(cut + 1);
        TextView name = new TextView(this);
        name.setText(base);
        name.setTextSize(12);
        name.setTextColor(0xFFDBE2EE);
        name.setSingleLine(true);
        name.setEllipsize(android.text.TextUtils.TruncateAt.MIDDLE);
        name.setMaxWidth(dp(140));
        LinearLayout.LayoutParams nlp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        nlp.leftMargin = dp(6);
        box.addView(name, nlp);

        long size = 0;
        try {
            java.io.File f = new java.io.File(path);
            if (f.exists()) size = f.length();
        } catch (Throwable ignored) {
        }
        if (size > 0) {
            TextView sz = new TextView(this);
            sz.setText(humanSize(size));
            sz.setTextSize(11);
            sz.setTextColor(0xFF8C97A8);
            LinearLayout.LayoutParams slp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            slp.leftMargin = dp(8);
            box.addView(sz, slp);
        }
        box.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) { openLocalFile(path); }
        });
        return box;
    }

    /* ---- 界面规则：来自 assets/link2-ui.json，由 link2/sync-ui.py 生成，两端共用一份 ---- */

    private static JSONObject uiCfg = null;

    static void initUiConfig(Context ctx) {
        if (uiCfg != null || ctx == null) return;
        java.io.InputStream in = null;
        try {
            in = ctx.getAssets().open("link2-ui.json");
            java.io.ByteArrayOutputStream bos = new java.io.ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) > 0) bos.write(buf, 0, n);
            in.close();
            in = null;
            uiCfg = new JSONObject(new String(bos.toByteArray(), "UTF-8"));
        } catch (Throwable ignored) {
        } finally {
            try {
                if (in != null) in.close();
            } catch (Throwable ignored) {
            }
        }
    }

    private static JSONObject uiSection(String name) {
        return uiCfg == null ? null : uiCfg.optJSONObject(name);
    }

    static String humanSize(long n) {
        JSONObject cfg = uiSection("size");
        String sep = cfg == null ? " " : cfg.optString("sep", " ");
        boolean emptyWhenZero = cfg == null || cfg.optBoolean("emptyWhenZero", true);
        if (n <= 0) return emptyWhenZero ? "" : "0" + sep + "B";
        JSONArray units = cfg == null ? null : cfg.optJSONArray("units");
        if (units != null) {
            for (int i = 0; i < units.length(); i++) {
                JSONObject u = units.optJSONObject(i);
                if (u == null) continue;
                long limit = u.optLong("limit", 0);
                if (limit != 0 && n >= limit) continue;
                double div = u.optDouble("div", 1);
                if (div <= 0) div = 1;
                int dec = u.optInt("dec", 0);
                double v = n / div;
                String num = dec > 0
                        ? String.format(java.util.Locale.ROOT, "%." + dec + "f", v)
                        : String.valueOf(Math.round(v));
                return num + sep + u.optString("suffix", "");
            }
        }
        return n + sep + "B";
    }

    static String fileIconOf(String path) {
        String n = path == null ? "" : path.toLowerCase();
        int cut = n.lastIndexOf('.');
        String ext = cut >= 0 ? n.substring(cut + 1) : "";
        JSONArray list = uiCfg == null ? null : uiCfg.optJSONArray("icons");
        if (list != null && ext.length() > 0) {
            for (int i = 0; i < list.length(); i++) {
                JSONObject o = list.optJSONObject(i);
                if (o == null) continue;
                JSONArray exts = o.optJSONArray("ext");
                if (exts == null) continue;
                for (int j = 0; j < exts.length(); j++) {
                    if (ext.equals(exts.optString(j))) return o.optString("icon", "");
                }
            }
            String fb = uiCfg.optString("fallbackIcon", "");
            if (fb.length() > 0) return fb;
        }
        return "📎";
    }

    /** 点文件卡片：本地有就用系统应用打开 */
    private void openLocalFile(String path) {
        try {
            java.io.File f = new java.io.File(path);
            if (!f.exists()) {
                Toast.makeText(this, "本地还没有这个文件", Toast.LENGTH_SHORT).show();
                return;
            }
            android.net.Uri uri = androidxCoreUri(f);
            Intent it = new Intent(Intent.ACTION_VIEW);
            it.setDataAndType(uri, mimeOfLocal(path));
            it.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_ACTIVITY_NEW_TASK);
            startActivity(it);
        } catch (Throwable e) {
            Toast.makeText(this, "没有能打开这个文件的应用", Toast.LENGTH_SHORT).show();
        }
    }

    private android.net.Uri androidxCoreUri(java.io.File f) {
        try {
            return android.net.Uri.fromFile(f);
        } catch (Throwable e) {
            return android.net.Uri.parse("file://" + f.getAbsolutePath());
        }
    }

    static String mimeOfLocal(String path) {
        String n = path == null ? "" : path.toLowerCase();
        if (n.endsWith(".jpg") || n.endsWith(".jpeg")) return "image/jpeg";
        if (n.endsWith(".png")) return "image/png";
        if (n.endsWith(".gif")) return "image/gif";
        if (n.endsWith(".webp")) return "image/webp";
        if (n.endsWith(".pdf")) return "application/pdf";
        if (n.endsWith(".txt") || n.endsWith(".md")) return "text/plain";
        if (n.endsWith(".mp4")) return "video/mp4";
        if (n.endsWith(".mp3")) return "audio/mpeg";
        if (n.endsWith(".apk")) return "application/vnd.android.package-archive";
        return "application/octet-stream";
    }

    private ImageView thumbView(final String path) {
        ImageView iv = new ImageView(this);
        // 按原图比例摆，别裁成方块（竖图、长图会被切得只剩中间一块）
        JSONObject imgCfg = uiSection("image");
        int cMaxW = imgCfg == null ? 120 : imgCfg.optInt("phoneMaxW", 120);
        int cMaxH = imgCfg == null ? 180 : imgCfg.optInt("phoneMaxH", 180);
        int cMinH = imgCfg == null ? 56 : imgCfg.optInt("phoneMinH", 56);
        int tw = dp(cMaxW), th = dp(cMaxW);
        try {
            BitmapFactory.Options o = new BitmapFactory.Options();
            o.inJustDecodeBounds = true;
            BitmapFactory.decodeFile(path, o);
            int w = o.outWidth, h = o.outHeight;
            if (w > 0 && h > 0) {
                float sc = Math.min((float) dp(cMaxW) / w, (float) dp(cMaxH) / h);
                if (sc > 1f) sc = 1f;
                tw = Math.max(dp(cMinH), Math.round(w * sc));
                th = Math.max(dp(cMinH), Math.round(h * sc));
            }
        } catch (Throwable ignored) {
        }
        iv.setLayoutParams(new LinearLayout.LayoutParams(tw, th));
        iv.setScaleType(ImageView.ScaleType.FIT_CENTER);
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(0xFF1C2027);
        bg.setCornerRadius(dp(8));
        bg.setStroke(1, LINE);
        iv.setBackground(bg);
        Bitmap cached = thumbCache.get(path);
        if (cached != null) iv.setImageBitmap(cached);
        else loadThumb(path, iv);
        iv.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) { showFullImage(path); }
        });
        return iv;
    }

    /** 手机上的路径直接读文件，别绕去电脑端取 */
    private byte[] readImageBytes(String path) throws Exception {
        if (path != null && (path.startsWith("/storage") || path.startsWith("/sdcard"))) {
            java.io.File f = new java.io.File(path);
            if (f.exists()) {
                java.io.FileInputStream in = new java.io.FileInputStream(f);
                java.io.ByteArrayOutputStream bos = new java.io.ByteArrayOutputStream();
                byte[] buf = new byte[32 * 1024];
                int n;
                while ((n = in.read(buf)) > 0) bos.write(buf, 0, n);
                in.close();
                return bos.toByteArray();
            }
        }
        return ApiClient.download(MainActivity.this, path);
    }

    private void loadThumb(final String path, final ImageView iv) {
        new Thread(new Runnable() {
            public void run() {
                try {
                    byte[] bytes = readImageBytes(path);
                    if (bytes == null || bytes.length == 0) return;
                    BitmapFactory.Options o = new BitmapFactory.Options();
                    o.inJustDecodeBounds = true;
                    BitmapFactory.decodeByteArray(bytes, 0, bytes.length, o);
                    int scale = 1;
                    while (o.outWidth / (scale * 2) >= 200 && o.outHeight / (scale * 2) >= 200) scale *= 2;
                    BitmapFactory.Options o2 = new BitmapFactory.Options();
                    o2.inSampleSize = scale;
                    final Bitmap bmp = BitmapFactory.decodeByteArray(bytes, 0, bytes.length, o2);
                    if (bmp == null) return;
                    thumbCache.put(path, bmp);
                    ui.post(new Runnable() {
                        public void run() { iv.setImageBitmap(bmp); }
                    });
                } catch (Exception ignored) {}
            }
        }).start();
    }

    /** 点缩略图：全屏看原图，点一下关掉 */
    private void showFullImage(final String path) {
        final Dialog dlg = new Dialog(this, android.R.style.Theme_Black_NoTitleBar_Fullscreen);
        FrameLayout root = new FrameLayout(this);
        root.setBackgroundColor(0xFF000000);

        final ImageView big = new ImageView(this);
        big.setScaleType(ImageView.ScaleType.FIT_CENTER);
        root.addView(big, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        final TextView tip = new TextView(this);
        tip.setText("正在加载原图…");
        tip.setTextColor(0xFF9AA3B2);
        tip.setTextSize(13);
        FrameLayout.LayoutParams tlp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        tlp.gravity = Gravity.CENTER;
        root.addView(tip, tlp);

        root.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) { dlg.dismiss(); }
        });
        dlg.setContentView(root);
        Window w = dlg.getWindow();
        if (w != null) w.setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT);
        dlg.show();

        new Thread(new Runnable() {
            public void run() {
                try {
                    byte[] bytes = readImageBytes(path);
                    final Bitmap bmp = BitmapFactory.decodeByteArray(bytes, 0, bytes.length);
                    ui.post(new Runnable() {
                        public void run() {
                            if (bmp == null) { tip.setText("打不开这张图"); return; }
                            tip.setVisibility(View.GONE);
                            big.setImageBitmap(bmp);
                        }
                    });
                } catch (final Exception e) {
                    ui.post(new Runnable() {
                        public void run() { tip.setText("加载失败：" + shortErr(e)); }
                    });
                }
            }
        }).start();
    }

    private LinearLayout bubble(String text, boolean me) {
        LinearLayout wrap = new LinearLayout(this);
        wrap.setOrientation(LinearLayout.VERTICAL);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.topMargin = dp(8);
        wrap.setLayoutParams(lp);

        TextView who = new TextView(this);
        who.setText(me ? "我" : "Amoo");
        who.setTextColor(0xFF6B7484);
        who.setTextSize(10);
        wrap.addView(who);

        String vis = bodyWithoutAttach(text);
        TextView b = new TextView(this);
        b.setText(vis);
        if (vis.length() == 0) b.setVisibility(View.GONE);
        b.setTextSize(13);
        b.setTextColor(me ? 0xFFEAF0FF : 0xFFDBE2EE);
        b.setPadding(dp(12), dp(10), dp(12), dp(10));
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(me ? 0xFF24304A : CARD);
        bg.setCornerRadius(dp(10));
        bg.setStroke(1, me ? 0xFF33456B : LINE);
        b.setBackground(bg);
        b.setMaxWidth(getResources().getDisplayMetrics().widthPixels * 3 / 4);
        final String locTxt = bodyWithoutAttach(text);
        b.setOnLongClickListener(new View.OnLongClickListener() {
            public boolean onLongClick(View v) {
                msgMenu(locTxt, null, wrap);
                return true;
            }
        });
        LinearLayout.LayoutParams bl = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        bl.topMargin = dp(3);
        wrap.addView(b, bl);
        addAttachViews(wrap, text, me);
        return wrap;
    }

    /* ================= 聊天详情（跟电脑端一样） ================= */

    private void buildChatPage() {
        rootChat.setPadding(0, dp(8), 0, 0);

        LinearLayout bar = new LinearLayout(this);
        bar.setOrientation(LinearLayout.HORIZONTAL);
        bar.setGravity(Gravity.CENTER_VERTICAL);
        Button back = smallButton("返回");
        back.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) { showPage(0); switchTab(1); }
        });
        bar.addView(back);

        LinearLayout col = new LinearLayout(this);
        col.setOrientation(LinearLayout.VERTICAL);
        col.setPadding(dp(12), 0, 0, 0);
        tvChatTitle = new TextView(this);
        tvChatTitle.setTextColor(TEXT);
        tvChatTitle.setTextSize(15);
        tvChatTitle.setTypeface(null, Typeface.BOLD);
        col.addView(tvChatTitle);
        tvChatSub = new TextView(this);
        tvChatSub.setTextColor(MUTED);
        tvChatSub.setTextSize(10);
        tvChatSub.setPadding(0, dp(2), 0, 0);
        col.addView(tvChatSub);
        bar.addView(col, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        Button refresh = smallButton("刷新");
        refresh.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) { loadChatHistory(); }
        });
        bar.addView(refresh);
        rootChat.addView(bar);

        LinearLayout c = new LinearLayout(this);
        c.setOrientation(LinearLayout.VERTICAL);
        GradientDrawable cbg2 = new GradientDrawable();
        cbg2.setColor(BG);
        cbg2.setCornerRadius(0);
        cbg2.setStroke(0, 0);
        c.setBackground(cbg2);
        c.setPadding(dp(10), 0, dp(10), 0);
        LinearLayout.LayoutParams clp2 = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f);
        clp2.topMargin = dp(4);
        rootChat.addView(c, clp2);

        TextView ct2 = new TextView(this);
        ct2.setText("消息");
        ct2.setTextColor(TEXT);
        ct2.setTextSize(14);
        ct2.setTypeface(null, Typeface.BOLD);
        c.addView(ct2);

        chatMsgBox = new LinearLayout(this);
        chatMsgBox.setOrientation(LinearLayout.VERTICAL);
        chatMsgBox.setPadding(0, dp(8), 0, dp(8));
        svChatMsgs = new ScrollView(this);
        svChatMsgs.setVerticalScrollBarEnabled(false);
        svChatMsgs.addView(chatMsgBox);
        c.addView(svChatMsgs, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        chatAttachBar = new LinearLayout(this);
        chatAttachBar.setOrientation(LinearLayout.VERTICAL);
        chatAttachBar.setPadding(0, dp(10), 0, 0);
        chatAttachBar.setVisibility(View.GONE);
        c.addView(chatAttachBar);

        LinearLayout tools = new LinearLayout(this);
        tools.setOrientation(LinearLayout.HORIZONTAL);
        tools.setGravity(Gravity.CENTER_VERTICAL);
        tools.setBackgroundColor(0xFF14171E);
        tools.setPadding(dp(6), dp(8), dp(6), dp(8));
        buildEmojiBar(c);   // 表情面板在输入行上面，点表情按钮展开
        LinearLayout.LayoutParams tpl = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        tpl.topMargin = dp(6);
        c.addView(tools, tpl);

        tools.addView(emojiButton(), plusLp());
        tools.addView(attachPlus(), plusLp());
        tools.addView(micButton(), plusLp());

        etChatInput = new EditText(this);
        etChatInput.setHint("输入消息，回车发送");
        etChatInput.setTextSize(13);
        etChatInput.setTextColor(Color.WHITE);
        etChatInput.setHintTextColor(0xFF5F6878);
        // 多行：默认一行高，内容多了自己长高，最多 5 行，再多就在框里滚
        etChatInput.setSingleLine(false);
        etChatInput.setMaxLines(5);
        etChatInput.setHorizontallyScrolling(false);
        etChatInput.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_MULTI_LINE);
        etChatInput.setMinHeight(dp(38));
        etChatInput.setMaxHeight(dp(150));
        etChatInput.setPadding(dp(10), dp(8), dp(10), dp(8));
        GradientDrawable ibg = new GradientDrawable();
        ibg.setColor(0xFF1C2027);
        ibg.setCornerRadius(dp(9));
        ibg.setStroke(1, LINE);
        etChatInput.setBackground(ibg);
        tools.addView(etChatInput, new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        Button send = smallButton("发送");
        send.setTextColor(Color.WHITE);
        GradientDrawable sbg = new GradientDrawable();
        sbg.setColor(BLUE);
        sbg.setCornerRadius(dp(8));
        send.setBackground(sbg);
        LinearLayout.LayoutParams slp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, dp(32));
        slp.leftMargin = dp(6);
        send.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) { sendChatMsg(); }
        });
        tools.addView(send, slp);
    }

    // 收到推送消息：正在看这个会话就静默刷新，否则标记一下，回到聊天页再刷
    private void onPushedMessage(org.json.JSONObject m) {
        if (m == null) return;
        String to = m.optString("to", "");
        org.json.JSONObject f = m.optJSONObject("from");
        String from = f == null ? "" : f.optString("id", "");
        boolean pub = to.length() == 0;
        String peer = pub ? "public" : (from.equals(Prefs.deviceId(this)) ? to : from);
        chatDirty = true;
        if (rootChat != null && rootChat.getVisibility() == View.VISIBLE && peer.equals(chatPeer)) {
            loadChatHistory(false);
        }
    }

    // 滚到最新一条
    private void scrollChatToBottom(final boolean force) {
        if (svChatMsgs == null) return;
        svChatMsgs.postDelayed(new Runnable() {
            public void run() {
                svChatMsgs.fullScroll(android.view.View.FOCUS_DOWN);
            }
        }, 30);
    }

    // 现在是不是已经贴在最底部（差 60dp 以内都算）
    private boolean chatAtBottom() {
        if (svChatMsgs == null) return true;
        if (svChatMsgs.getHeight() == 0) return true;   // 还没量好，按底部算
        android.view.View child = svChatMsgs.getChildAt(0);
        if (child == null) return true;
        int gap = child.getBottom() - (svChatMsgs.getScrollY() + svChatMsgs.getHeight());
        return gap <= dp(60);
    }

    private void pollChat() {
        ui.postDelayed(new Runnable() {
            public void run() {
                try {
                    // 有长连接就靠推送，只有连不上中转时才退化成定时拉
                    boolean live = RelayClient.online();
                    if (!live && rootChat != null && rootChat.getVisibility() == View.VISIBLE) {
                        loadChatHistory(false);
                    }
                } catch (Throwable ignored) {}
                ui.postDelayed(this, 6000);
            }
        }, 2500);
    }

    private void openChat() {
        tvChatTitle.setText(chatPeerName);
        tvChatSub.setText("public".equals(chatPeer) ? "所有设备都在这个流里" : "私聊 · 只有对方能看到");
        chatAttach.clear();
        renderChatAttach();
        if (chatEmojiBar != null) chatEmojiBar.setVisibility(View.GONE);
        chatMsgBox.removeAllViews();
        chatLastCount = -1;
        chatDirty = false;
        loadChatHistory();
        showPage(2);
        scrollChatToBottom(true);
    }

    private void loadChatHistory() { loadChatHistory(true); }

    // showLoading=false 用于轮询：不清屏、不显示「正在读取…」，有变化才重画
    private void loadChatHistory(final boolean showLoading) {
        if (chatRefreshing) return;          // 上一次还没回来，别叠加请求
        // 刚发出去的消息电脑那边可能还没落库，这 3 秒内先别刷，免得把自己刚发的气泡刷没了
        if (!showLoading && System.currentTimeMillis() - chatSentAt < 3000) return;
        if (showLoading && chatMsgBox.getChildCount() == 0) {
            android.view.View load = bubble("正在读取…", false);
            load.setTag("loading");
            chatMsgBox.addView(load);
        }
        chatRefreshing = true;
        new Thread(new Runnable() {
            public void run() {
                try {
                    final JSONObject j;
                    if ("public".equals(chatPeer)) {
                        j = ApiClient.get(MainActivity.this, "/api/history?channel=public"
                                + "&room=" + android.net.Uri.encode(Prefs.room(MainActivity.this)));
                    } else {
                        j = new JSONObject(ApiClient.get2(MainActivity.this, "/api/history",
                                "channel=dm&self=" + android.net.Uri.encode(Prefs.deviceId(MainActivity.this))
                                        + "&peer=" + android.net.Uri.encode(chatPeer)
                                        + "&room=" + android.net.Uri.encode(Prefs.room(MainActivity.this))));
                    }
                    ui.post(new Runnable() {
                        public void run() {
                            chatRefreshing = false;
                            applyChatHistory(j, showLoading);
                        }
                    });
                } catch (final Exception e) {
                    ui.post(new Runnable() {
                        public void run() {
                            chatRefreshing = false;
                            // 轮询失败就保持原样，别把已经显示的记录刷成报错
                            if (!showLoading) return;
                            chatMsgBox.removeAllViews();
                            chatMsgBox.addView(bubble("读取失败：" + shortErr(e), false));
                        }
                    });
                }
            }
        }).start();
    }

    private void applyChatHistory(JSONObject j, boolean showLoading) {
        JSONArray arr = j.optJSONArray("messages");
        int n = arr == null ? 0 : arr.length();
        boolean hasLoading = chatMsgBox.getChildCount() == 1
                && chatMsgBox.getChildAt(0) != null
                && "loading".equals(chatMsgBox.getChildAt(0).getTag());
        // 条数没变且屏上不是「正在读取…」就别重画，免得轮询把气泡刷得一闪一闪
        if (n == chatLastCount && !hasLoading && chatMsgBox.getChildCount() > 0) return;
        chatLastCount = n;
        boolean wasBottom = chatAtBottom();
        int keepY = svChatMsgs == null ? 0 : svChatMsgs.getScrollY();
        chatMsgBox.removeAllViews();
        if (arr == null || arr.length() == 0) {
            chatMsgBox.addView(bubble("还没有消息，说点什么", false));
            scrollChatToBottom(true);
            return;
        }
        String me = Prefs.deviceId(this);
        int from = Math.max(0, arr.length() - 60);
        for (int i = from; i < arr.length(); i++) {
            JSONObject m = arr.optJSONObject(i);
            if (m == null) continue;
            if ("notice".equals(m.optString("kind"))) continue;
            JSONObject f = m.optJSONObject("from");
            String fromId = f == null ? "" : f.optString("id", "");
            String who = f == null ? "未知" : f.optString("name", "未知");
            String body = m.optString("body", "");
            boolean mine = me.equals(fromId);
            if (body.length() == 0) {
                // 文件类消息没有正文：用文件名兜一个气泡，别再整条吞掉
                String fname = m.optString("name", "");
                if (fname.length() > 0) {
                    String mime = m.optString("mime", "");
                    String show = (mime != null && mime.startsWith("image/") ? "🖼 " : "📎 ") + fname;
                    chatMsgBox.addView(chatBubble(who, show, mine));
                }
                continue;
            }
            chatMsgBox.addView(chatBubble(who, body, mine));
        }
        if (wasBottom) {
            scrollChatToBottom(true);          // 原来就在底部：跟着新消息走
        } else if (svChatMsgs != null) {
            final int y = keepY;               // 正在翻历史：留在原地，别乱跳
            svChatMsgs.postDelayed(new Runnable() {
                public void run() { svChatMsgs.scrollTo(0, y); }
            }, 30);
        }
    }

    private static final String[] EMOJIS = ("😀 😃 😄 😁 😊 🙂 😉 😍 🥰 😘 😜 🤪 😎 🤔 🤨 😮 😴 😢 😭 😤 " +
            "😡 🥺 😱 🤯 🤗 🤝 👍 👎 👏 🙏 💪 👌 ✌️ 🤞 👋 🤙 💐 🌹 🎉 🎁 ❤️ 💔 🔥 ⭐ " +
            "🌙 ☀️ 🌈 ✅ ❌ ⏰ 📌 📎 📷 🎵 🍀 🍺 ☕ 🍜 🍎 🐶 🐱 💤 💯 🆗 🚀").split(" ");

    /** 表情面板：点一下插到光标处，再点表情按钮收起 */
    private void buildEmojiBar(LinearLayout parent) {
        chatEmojiBar = new LinearLayout(this);
        chatEmojiBar.setOrientation(LinearLayout.VERTICAL);
        chatEmojiBar.setVisibility(View.GONE);
        LinearLayout.LayoutParams blp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        blp.topMargin = dp(8);
        parent.addView(chatEmojiBar, blp);

        int perRow = 8;
        LinearLayout line = null;
        for (int i = 0; i < EMOJIS.length; i++) {
            if (i % perRow == 0) {
                line = new LinearLayout(this);
                line.setOrientation(LinearLayout.HORIZONTAL);
                chatEmojiBar.addView(line, new LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
            }
            final String e = EMOJIS[i];
            TextView tv = new TextView(this);
            tv.setText(e);
            tv.setTextSize(20);
            tv.setGravity(Gravity.CENTER);
            tv.setPadding(dp(2), dp(6), dp(2), dp(6));
            tv.setOnClickListener(new View.OnClickListener() {
                public void onClick(View v) { insertEmoji(e); }
            });
            LinearLayout.LayoutParams elp = new LinearLayout.LayoutParams(0,
                    ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
            if (line != null) line.addView(tv, elp);
        }
    }

    private void insertEmoji(String e) {
        if (etChatInput == null) return;
        try {
            int st = Math.max(0, etChatInput.getSelectionStart());
            etChatInput.getText().insert(st, e);
        } catch (Exception ex) {
            etChatInput.append(e);
        }
        etChatInput.requestFocus();
    }

    /** 输入框左边的表情按钮 */
    private TextView emojiButton() {
        TextView b = new TextView(this);
        b.setText("\uD83D\uDE0A");
        b.setTextSize(18);
        b.setGravity(Gravity.CENTER);
        GradientDrawable bg = new GradientDrawable();
        bg.setShape(GradientDrawable.OVAL);
        bg.setColor(0xFF232A36);
        bg.setStroke(1, LINE);
        b.setBackground(bg);
        b.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) {
                if (chatEmojiBar == null) return;
                boolean show = chatEmojiBar.getVisibility() != View.VISIBLE;
                chatEmojiBar.setVisibility(show ? View.VISIBLE : View.GONE);
            }
        });
        return b;
    }

    private LinearLayout chatBubble(String who, String text, boolean mine) {
        // 外框占满一行，靠左/靠右由 gravity 决定；气泡本身按内容宽度收缩
        LinearLayout wrap = new LinearLayout(this);
        wrap.setOrientation(LinearLayout.VERTICAL);
        wrap.setGravity(mine ? Gravity.END : Gravity.START);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.topMargin = dp(8);
        wrap.setLayoutParams(lp);

        TextView w = new TextView(this);
        w.setText(who);
        w.setTextColor(0xFF6B7484);
        w.setTextSize(10);
        w.setGravity(mine ? Gravity.END : Gravity.START);
        wrap.addView(w);

        // 正文：普通文字用气泡，代码块/表格用卡片（长按菜单仍在文字上）
        addRichBody(wrap, text, mine, null, wrap, true);
        addAttachViews(wrap, text, mine);
        addBodyImages(wrap, text);   // 正文里的图片链接也出缩略图（和本地附件重复时只留一个）
        return wrap;
    }

    private void renderChatAttach() {
        if (chatAttachBar == null) return;
        chatAttachBar.removeAllViews();
        if (chatAttach.isEmpty()) {
            chatAttachBar.setVisibility(View.GONE);
            return;
        }
        chatAttachBar.setVisibility(View.VISIBLE);
        LinearLayout line = new LinearLayout(this);
        line.setOrientation(LinearLayout.HORIZONTAL);
        line.setGravity(Gravity.CENTER_VERTICAL);
        for (int i = 0; i < chatAttach.size(); i++) {
            final int idx = i;
            String p = chatAttach.get(i);
            String base = p;
            int cut = Math.max(base.lastIndexOf('/'), base.lastIndexOf('\\'));
            if (cut >= 0) base = base.substring(cut + 1);
            LinearLayout chip = new LinearLayout(this);
            chip.setOrientation(LinearLayout.HORIZONTAL);
            chip.setGravity(Gravity.CENTER_VERTICAL);
            chip.setPadding(dp(10), dp(5), dp(8), dp(5));
            GradientDrawable cb = new GradientDrawable();
            cb.setColor(0xFF1C2027);
            cb.setCornerRadius(dp(999));
            cb.setStroke(1, LINE);
            chip.setBackground(cb);
            TextView tv = new TextView(this);
            tv.setText("📎 " + base);
            tv.setTextColor(0xFFC3CCDA);
            tv.setTextSize(11);
            chip.addView(tv);
            TextView x = new TextView(this);
            x.setText("  ×");
            x.setTextColor(MUTED);
            x.setTextSize(12);
            chip.addView(x);
            chip.setOnClickListener(new View.OnClickListener() {
                public void onClick(View v) {
                    chatAttach.remove(idx);
                    renderChatAttach();
                }
            });
            LinearLayout.LayoutParams clp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            clp.rightMargin = dp(6);
            line.addView(chip, clp);
        }
        chatAttachBar.addView(line);
    }

    private void sendChatMsg() {
        if (etChatInput == null) return;
        String text = etChatInput.getText().toString().trim();
        final List<String> files = new ArrayList<String>(chatAttach);
        if (text.length() == 0 && files.isEmpty()) return;
        etChatInput.setText("");
        chatAttach.clear();
        renderChatAttach();

        String body = text;
        if (!files.isEmpty()) body += (body.length() > 0 ? "\n" : "") + "附件：" + join(files, "、");
        final String payload = body;
        chatMsgBox.addView(chatBubble(Prefs.device(this), payload, true));
        chatSentAt = System.currentTimeMillis();
        chatLastCount = -1;   // 让下一次刷新一定重画
        scrollChatToBottom(true);

        new Thread(new Runnable() {
            public void run() {
                try {
                    JSONObject b = new JSONObject();
                    b.put("device", Prefs.device(MainActivity.this));
                    b.put("deviceId", Prefs.deviceId(MainActivity.this));
                    b.put("room", Prefs.room(MainActivity.this));
                    b.put("body", payload);
                    if (!"public".equals(chatPeer)) b.put("to", chatPeer);
                    final JSONObject j = ApiClient.post(MainActivity.this, "/api/send", b);
                    ui.post(new Runnable() {
                        public void run() {
                            if (!j.optBoolean("ok", true)) {
                                Toast.makeText(MainActivity.this, j.optString("error", "没发出去"), Toast.LENGTH_SHORT).show();
                            }
                        }
                    });
                } catch (final Exception e) {
                    ui.post(new Runnable() {
                        public void run() {
                            Toast.makeText(MainActivity.this, "发送失败：" + shortErr(e), Toast.LENGTH_LONG).show();
                        }
                    });
                }
            }
        }).start();
    }

    /* ================= 设置页 ================= */

    private void buildSettings() {
        rootSettings.setPadding(dp(16), dp(16), dp(16), dp(28));

        LinearLayout bar = new LinearLayout(this);
        bar.setOrientation(LinearLayout.HORIZONTAL);
        bar.setGravity(Gravity.CENTER_VERTICAL);
        TextView t = new TextView(this);
        t.setText("设置");
        t.setTextColor(TEXT);
        t.setTextSize(20);
        t.setTypeface(null, Typeface.BOLD);
        bar.addView(t, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        Button back = smallButton("返回");
        back.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) { showPage(0); }
        });
        bar.addView(back);
        rootSettings.addView(bar);

        LinearLayout c1 = card(rootSettings, "中转服务器");
        hint(c1, "填中转服务器的 IP 和端口；没有中转就填电脑的局域网 IP，端口填电脑端显示的端口");
        String[] hp = splitServer(Prefs.server(this));
        etServer = field(c1, "服务器 IP", "例如 127.0.0.1", hp[0], InputType.TYPE_TEXT_VARIATION_URI);
        etPort = field(c1, "端口", "例如 8686", hp[1], InputType.TYPE_CLASS_NUMBER);
        hint(c1, "电脑端「设置」里的房间号，两边要一模一样");
        etRoom = field(c1, "房间号", "例如 CE0001", Prefs.room(this), InputType.TYPE_CLASS_TEXT);
        hint(c1, "电脑端没设加密码就留空");
        etToken = field(c1, "加密码", "留空表示不需要密码", Prefs.token(this), InputType.TYPE_CLASS_TEXT);
        Button save = primaryButton("保存并测试连接");
        save.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) { saveAndTest(); }
        });
        c1.addView(save);

        LinearLayout c2 = card(rootSettings, "权限");
        // 一行一个权限：左边按钮，右边状态，逐行对齐
        tvPerm = permRow(c2, "1. 通知使用权", new View.OnClickListener() {
            public void onClick(View v) {
                try {
                    startActivity(new Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS));
                    Toast.makeText(MainActivity.this, "在列表里找到 StepLink 并打开", Toast.LENGTH_LONG).show();
                } catch (Exception e) {
                    Toast.makeText(MainActivity.this, "请到系统设置里找「通知使用权」", Toast.LENGTH_LONG).show();
                }
            }
        });
        tvPermData = permRow(c2, "2. 数据权限", new View.OnClickListener() {
            public void onClick(View v) { requestDataPermissions(); }
        });
        tvA11y = permRow(c2, "3. 无障碍执行", new View.OnClickListener() {
            public void onClick(View v) {
                try {
                    startActivity(new Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS));
                    String tip = (a11yEnabled() && !A11yService.ready())
                            ? "把「StepLink 执行」先关掉、再重新打开（装完新版本常需要这样一次）"
                            : "在列表里找到「StepLink 执行」并打开";
                    Toast.makeText(MainActivity.this, tip, Toast.LENGTH_LONG).show();
                } catch (Exception e) {
                    Toast.makeText(MainActivity.this, "请到系统设置 → 无障碍 里打开「StepLink 执行」", Toast.LENGTH_LONG).show();
                }
            }
        });

        tvBus = permRow(c2, "4. Amoo 通道", new View.OnClickListener() {
            public void onClick(View v) {
                Toast.makeText(MainActivity.this, "正在唤醒 Amoo 通道…", Toast.LENGTH_SHORT).show();
                new Thread(new Runnable() {
                    public void run() {
                        final boolean ok = Wake.ensure(MainActivity.this, 10000);
                        ui.post(new Runnable() {
                            public void run() {
                                refreshSettingState();
                                String why = Wake.lastReason;
                                Toast.makeText(MainActivity.this,
                                        ok ? "通道已连上"
                                           : ("没唤醒成功：" + (why.length() > 0 ? why : "原因不明")),
                                        Toast.LENGTH_LONG).show();
                            }
                        });
                    }
                }).start();
            }
        });


        // 网关地址和令牌可以改：新手机换了端口，或者网关不在本机时用得上
        hint(c2, "系统侧网关地址，默认 127.0.0.1:18789；只填 ip:port 也行，会自动补 http://");
        etGwAddr = field(c2, "网关地址", "127.0.0.1:18789",
                Prefs.get(this, "gwAddr", ""), InputType.TYPE_TEXT_VARIATION_URI);
        hint(c2, "令牌优先用这里填的；留空就读 /sdcard/StepLink/gateway.token（由 Amoo 侧维护）");
        etGwToken = field(c2, "网关令牌", "留空则用文件里的令牌",
                Prefs.get(this, "gwToken", ""),
                InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
        Button saveGw = smallButton("保存并试唤醒");
        saveGw.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) { saveGatewayAndWake(); }
        });
        c2.addView(saveGw);

        // 离线语音包：本机没有系统 TTS / 识别服务，播报靠这套自己带的模型
        final TextView[] vp = new TextView[1];
        vp[0] = permRow(c2, "5. 离线语音包", new View.OnClickListener() {
            public void onClick(View v) {
                if (SherpaVoice.ready(MainActivity.this)) {
                    Toast.makeText(MainActivity.this, "语音包已就绪", Toast.LENGTH_SHORT).show();
                    return;
                }
                vp[0].setText("○ 下载中 0%");
                SherpaVoice.download(MainActivity.this, new SherpaVoice.Progress() {
                    public void onProgress(int p, String err) {
                        if (err != null && err.length() > 0) {
                            vp[0].setText("○ 下载失败：" + err + "（点我重试）");
                            return;
                        }
                        if (p >= 100) {
                            vp[0].setText("● 已就绪");
                            Toast.makeText(MainActivity.this, "语音包下载完成", Toast.LENGTH_SHORT).show();
                        } else {
                            vp[0].setText("○ 下载中 " + p + "%");
                        }
                    }
                });
            }
        });
        vp[0].setText(SherpaVoice.ready(this) ? "● 已就绪"
                : SherpaVoice.ttsFilesReady(this) ? "○ 已下播报，还差识别模型 25MB（点我补齐）"
                : "○ 未下载（点这里，约 149MB）");

        LinearLayout c3 = card(rootSettings, "本机");
        etDevice = field(c3, "设备名称", "显示在电脑端设备列表里", Prefs.device(this), InputType.TYPE_CLASS_TEXT);
        Button saveName = smallButton("保存名称");
        saveName.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) {
                Prefs.set(MainActivity.this, "device", etDevice.getText().toString().trim());
                Toast.makeText(MainActivity.this, "已保存", Toast.LENGTH_SHORT).show();
            }
        });
        LinearLayout.LayoutParams snlp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        snlp.topMargin = dp(10);
        c3.addView(saveName, snlp);

        LinearLayout c4 = card(rootSettings, "通知");
        hint(c4, "采集：手机端收集通知并存到手机本地；上报：把采集到的通知发给电脑。两个都不勾选，就既不采集也不上报。");

        cbEnabled = new CheckBox(this);
        cbEnabled.setText("启用采集（只在本机收集，不联网）");
        cbEnabled.setTextColor(0xFFC9D2E0);
        cbEnabled.setTextSize(13);
        cbEnabled.setChecked(Prefs.enabled(this));
        cbEnabled.setPadding(0, dp(6), 0, dp(6));
        cbEnabled.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) {
                Prefs.setEnabled(MainActivity.this, cbEnabled.isChecked());
                syncReportBox();
            }
        });
        c4.addView(cbEnabled);

        cbReport = new CheckBox(this);
        cbReport.setText("上报通知（把采集到的通知发给电脑）");
        cbReport.setTextColor(0xFFC9D2E0);
        cbReport.setTextSize(13);
        cbReport.setChecked(Prefs.report(this));
        cbReport.setPadding(0, dp(2), 0, dp(6));
        cbReport.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) {
                Prefs.setReport(MainActivity.this, cbReport.isChecked());
            }
        });
        c4.addView(cbReport);
        syncReportBox();

        // 缓存：聊天里的图片和文件都落在本机，这里能看大小、按日期清、直接打开目录
        LinearLayout cCache = card(rootSettings, "缓存");
        tvCacheInfo = new TextView(this);
        tvCacheInfo.setTextColor(0xFF9AA3B2);
        tvCacheInfo.setTextSize(12);
        tvCacheInfo.setPadding(0, dp(2), 0, dp(8));
        cCache.addView(tvCacheInfo);

        LinearLayout cacheRow = new LinearLayout(this);
        cacheRow.setOrientation(LinearLayout.HORIZONTAL);
        final Button btnCacheClean = smallButton("按日期清理");
        btnCacheClean.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) { pickCacheDate(); }
        });
        cacheRow.addView(btnCacheClean);
        Button btnCacheOpen = smallButton("打开缓存目录");
        LinearLayout.LayoutParams colp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        colp.leftMargin = dp(8);
        btnCacheOpen.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) { CacheMgr.openDir(MainActivity.this); }
        });
        cacheRow.addView(btnCacheOpen, colp);
        cCache.addView(cacheRow);

        // 缓存要放公共目录（/storage/emulated/0/StepLink/cache），没有「所有文件访问」就写不进去
        if (android.os.Build.VERSION.SDK_INT >= 30
                && !android.os.Environment.isExternalStorageManager()) {
            TextView warn = new TextView(this);
            warn.setText("还没给「所有文件访问」权限，缓存暂时存不进公共目录，点下面给一下");
            warn.setTextColor(0xFFE0A030);
            warn.setTextSize(12);
            warn.setPadding(0, dp(8), 0, dp(4));
            cCache.addView(warn);
            Button grant = smallButton("去开「所有文件访问」");
            grant.setOnClickListener(new View.OnClickListener() {
                public void onClick(View v) {
                    try {
                        Intent i = new Intent(android.provider.Settings
                                .ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION);
                        i.setData(android.net.Uri.parse("package:" + getPackageName()));
                        startActivity(i);
                    } catch (Throwable e) {
                        Toast.makeText(MainActivity.this, "打不开权限页，去系统设置里搜「所有文件」",
                                Toast.LENGTH_LONG).show();
                    }
                }
            });
            cCache.addView(grant);
        }
        refreshCacheInfo();

        LinearLayout cSync = card(rootSettings, "同步");
        hint(cSync, "只读模式下手机端不与官方抢接收：进入会话只读一次，之后不轮询");

        cbReadOnly = new CheckBox(this);
        cbReadOnly.setText("只读模式（不跟官方抢接收，官方收发恢复正常）");
        cbReadOnly.setTextColor(0xFFC9D2E0);
        cbReadOnly.setTextSize(13);
        cbReadOnly.setChecked(Prefs.readOnly(this));
        cbReadOnly.setPadding(0, dp(6), 0, dp(6));
        cbReadOnly.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) {
                boolean on = cbReadOnly.isChecked();
                Prefs.setReadOnly(MainActivity.this, on);
                if (on) {
                    ui.removeCallbacks(amooTick);
                    Toast.makeText(MainActivity.this, "只读模式已开：不再轮询，官方收发不受影响", Toast.LENGTH_SHORT).show();
                } else {
                    Toast.makeText(MainActivity.this, "已关掉只读模式：恢复自动刷新", Toast.LENGTH_SHORT).show();
                    if (rootTask != null && rootTask.getVisibility() == View.VISIBLE) {
                        ui.removeCallbacks(amooTick);
                        ui.postDelayed(amooTick, 300);
                    }
                }
            }
        });
        cSync.addView(cbReadOnly);

        tvConnState = hint(c4, "");
        tvErr = hint(c4, "");

        LinearLayout c5 = card(rootSettings, "局域网服务");
        hint(c5, "开着这个，电脑才能在同一 Wi-Fi 下直接取相册、文件、短信、通话记录和任务");
        tvLanInfo = hint(c5, "");

        LinearLayout c6 = card(rootSettings, "关于");
        hint(c6, "StepLink 手机端 " + versionName() + " · 与电脑端、中转端配套使用");
    }

    /** 去掉用户误贴的协议头（http:// ws:// wss:// 等），只留 IP/域名 */
    private String stripScheme(String v) {
        String s = v == null ? "" : v.trim();
        String[] bad = {"ws://", "wss://", "http://", "https://"};
        boolean changed = true;
        while (changed) {
            changed = false;
            for (String b : bad) {
                if (s.toLowerCase().startsWith(b)) {
                    s = s.substring(b.length()).trim();
                    changed = true;
                }
            }
        }
        return s;
    }

    /** 把存下来的地址拆成 IP 和端口 */
    private String[] splitServer(String raw) {
        String v = raw == null ? "" : raw.trim();
        v = stripScheme(v);
        int slash = v.indexOf('/');
        if (slash >= 0) v = v.substring(0, slash);
        String host = v, port = "8686";
        int c = v.lastIndexOf(':');
        if (c > 0) {
            String p = v.substring(c + 1);
            if (p.length() > 0 && p.matches("[0-9]{1,5}")) {
                host = v.substring(0, c);
                port = p;
            }
        }
        return new String[]{host, port};
    }

    /** IP + 端口 拼成访问地址 */
    private String joinServer() {
        String host = stripScheme(etServer.getText().toString().trim());
        int slash = host.indexOf('/');
        if (slash >= 0) host = host.substring(0, slash);
        int c = host.lastIndexOf(':');
        if (c > 0) host = host.substring(0, c);
        String port = etPort == null ? "" : etPort.getText().toString().trim();
        if (host.length() == 0) return "";
        if (port.length() == 0) port = "8686";
        return "http://" + host + ":" + port;
    }

    private void saveAndTest() {
        String newServer = joinServer();
        String newRoom = etRoom.getText().toString().trim().toUpperCase();
        String newToken = etToken.getText().toString().trim();
        String newDev = etDevice == null ? Prefs.device(this) : etDevice.getText().toString().trim();
        // 只有地址/房间/密码真的变了才重连，否则连点几次保存会连出好几条连接
        boolean changed = !newServer.equals(Prefs.server(this))
                || !newRoom.equals(Prefs.room(this))
                || !newToken.equals(Prefs.token(this));
        Prefs.set(this, "server", newServer);
        Prefs.set(this, "room", newRoom);
        Prefs.set(this, "token", newToken);
        Prefs.set(this, "device", newDev);
        Sender.ensureWorker();
        LocalServer.start(this);
        if (changed) RelayClient.restart(this);   // 地址变了才按新地址重连中转
        Toast.makeText(this, "已保存，正在测试…", Toast.LENGTH_SHORT).show();
        new Thread(new Runnable() {
            public void run() {
                final boolean ok = Sender.ping(MainActivity.this);
                ui.post(new Runnable() {
                    public void run() {
                        Toast.makeText(MainActivity.this,
                                ok ? "连上电脑了" : "连不上：" + Sender.lastError, Toast.LENGTH_LONG).show();
                        refreshSettingState();
                        if (ok) loadDevices();
                    }
                });
            }
        }).start();
    }

    private void showPage(int which) {
        curPage = which;
        if (which != 1) stopAmooTick();
        svHome.setVisibility(which == 0 ? View.VISIBLE : View.GONE);
        rootTask.setVisibility(which == 1 ? View.VISIBLE : View.GONE);
        rootChat.setVisibility(which == 2 ? View.VISIBLE : View.GONE);
        svSettings.setVisibility(which == 3 ? View.VISIBLE : View.GONE);
        if (which == 0) {
            tvConn.setText(Prefs.server(this).length() == 0 ? "还没填电脑地址，去设置里填" : "正在连接…");
            tvConn.setTextColor(MUTED);
            refreshNetStatus(true);
            if (tab == 0) loadDevices();
            else if (tab == 1) loadChat();
            else {
                // 先用手上的列表垫上，再异步拉最新
                if (lastAmooSessions != null) renderAmooSessions(lastAmooSessions, "");
                loadAmooSessions();
            }
        }
        if (which == 3) { refreshSettingState(); checkA11yStale(); }
    }

    /**
     * 系统返回（含侧滑返回）：在详情页时回到首页对应 tab，不直接退出应用。
     * 只有已经在首页（tab 列表）时，才交给系统按返回退出。
     */
    /** 详情页是否在前台：以视图可见性为准，不单靠 curPage 计数 */
    private boolean inDetailPage() {
        if (rootTask != null && rootTask.getVisibility() == View.VISIBLE) return true;
        if (rootChat != null && rootChat.getVisibility() == View.VISIBLE) return true;
        return curPage != 0;
    }

    @Override
    public void onBackPressed() {
        if (inDetailPage()) {
            if (voiceLoop) stopVoiceLoop();
            showPage(0);
            // 回到进来时那个 tab，别把人甩到别的列表
            setCtrlVisible(tab == 0);
            if (chatBox != null) chatBox.setVisibility(tab == 1 ? View.VISIBLE : View.GONE);
            if (amooBox != null) amooBox.setVisibility(tab == 2 ? View.VISIBLE : View.GONE);
            return;
        }
        super.onBackPressed();
    }

    /* ---------- 内网 / 外网 状态 ---------- */

    /** 配置的电脑地址是不是局域网地址 */
    private boolean serverIsLan() {
        String host = serverHost();
        if (host.length() == 0) return false;
        if (host.equals("localhost")) return true;
        if (host.endsWith(".local")) return true;
        if (host.startsWith("192.168.") || host.startsWith("10.") || host.startsWith("127.")) return true;
        if (host.startsWith("172.")) {
            int dot = host.indexOf('.', 4);
            if (dot > 0) {
                try {
                    int n = Integer.parseInt(host.substring(4, dot));
                    return n >= 16 && n <= 31;
                } catch (Exception ignored) {}
            }
        }
        return false;
    }

    private String serverHost() {
        String b = Prefs.server(this).trim();
        if (b.length() == 0) return "";
        b = b.replace("http://", "").replace("https://", "");
        int slash = b.indexOf('/');
        if (slash > 0) b = b.substring(0, slash);
        int colon = b.lastIndexOf(':');
        if (colon > 0) b = b.substring(0, colon);
        return b.toLowerCase();
    }

    /** 探测连接状态；只有跟上次不一样才写界面，避免来回跳 */
    private void refreshNetStatus(final boolean force) {
        if (tvNet == null) return;
        long now = System.currentTimeMillis();
        if (!force && now - lastNetCheck < 7000) return;
        lastNetCheck = now;

        // 内网：手机这边的局域网服务开着，电脑就能直连手机
        final boolean lanOn = LocalServer.isRunning();
        final boolean hasServer = Prefs.server(this).trim().length() > 0;
        final boolean lanAddr = hasServer && serverIsLan();

        String lanTxt = lanOn ? "● 内网：已开启" : "● 内网：未开启";
        if (!hasServer || lanAddr) {
            // 没填地址，或者填的就是局域网电脑：内网状态看服务，外网就是没配
            applyNetText(lanTxt + "　● 外网：未配置", lanOn ? GREEN : AMBER);
        }
        if (!hasServer || lanAddr) return;

        // 填的是外网 / 中转地址：再探一下通不通
        new Thread(new Runnable() {
            public void run() {
                boolean ok;
                try {
                    ApiClient.get(MainActivity.this, "/api/health");
                    ok = true;
                } catch (Exception e) {
                    ok = false;
                }
                final boolean reach = ok;
                ui.post(new Runnable() {
                    public void run() {
                        String lanTxt2 = lanOn ? "● 内网：已开启" : "● 内网：未开启";
                        String wanTxt = reach ? "● 外网：已连通" : "● 外网：未连通";
                        applyNetText(lanTxt2 + "　" + wanTxt, reach ? GREEN : AMBER);
                    }
                });
            }
        }).start();
    }

    private void applyNetText(String text, int color) {
        if (tvNet == null) return;
        if (text.equals(lastNetText)) return;
        lastNetText = text;
        tvNet.setText(text);
        tvNet.setTextColor(color);
    }

    /** 状态文字：值没变就不重绘，避免闪 */
    private void setStateText(TextView v, String txt, int color) {
        if (!txt.equals(v.getText().toString())) {
            v.setText(txt);
            v.setTextColor(color);
        }
    }

    private boolean a11yWarned = false;

    /** 装完新版本后系统会把无障碍服务停掉，这里提示一次让用户重开 */
    private void checkA11yStale() {
        if (a11yWarned) return;
        if (!a11yEnabled() || A11yService.ready()) return;
        a11yWarned = true;
        Toast.makeText(this, "无障碍服务被系统停了：点第 3 项「无障碍执行」进去关一下再打开", Toast.LENGTH_LONG).show();
    }

    /** 无障碍服务是否已在系统里打开 */
    private boolean a11yEnabled() {
        if (A11yService.ready()) return true;
        try {
            String list = Settings.Secure.getString(getContentResolver(),
                    Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES);
            if (list == null) return false;
            String pkg = getPackageName();
            return list.contains(pkg + "/" + pkg + ".A11yService")
                    || list.contains(pkg + "/.A11yService")
                    || (list.contains(pkg) && list.contains("A11yService"));
        } catch (Exception e) {
            return false;
        }
    }

    /** 存下网关地址/令牌，顺手试一次唤醒，结果直接弹出来 */
    private void saveGatewayAndWake() {
        Prefs.set(this, "gwAddr", etGwAddr.getText().toString().trim());
        Prefs.set(this, "gwToken", etGwToken.getText().toString().trim());
        Toast.makeText(this, "正在连网关 " + Wake.base(this) + "…", Toast.LENGTH_SHORT).show();
        new Thread(new Runnable() {
            public void run() {
                final boolean gw = Wake.gatewayAlive(MainActivity.this);
                final boolean ok = Wake.ensure(MainActivity.this, 10000);
                final String reason = Wake.lastReason;
                ui.post(new Runnable() {
                    public void run() {
                        refreshSettingState();
                        String msg;
                        if (ok) {
                            msg = "通道已连上";
                        } else if (!gw) {
                            msg = "网关 " + Wake.base(MainActivity.this) + " 连不上：地址或端口不对，也可能系统侧没在跑";
                        } else {
                            msg = "网关在，但唤醒失败：" + (reason.length() > 0 ? reason : "原因不明");
                        }
                        Toast.makeText(MainActivity.this, msg, Toast.LENGTH_LONG).show();
                    }
                });
            }
        }).start();
    }

    private void refreshSettingState() {
        boolean n = listenerEnabled(), d = hasDataPerms(), a = a11yEnabled();
        if (tvPerm != null) {
            setStateText(tvPerm, n ? "● 已开" : "○ 未开", n ? GREEN : AMBER);
        }
        if (tvPermData != null) {
            setStateText(tvPermData, d ? "● 已开" : "○ 未开", d ? GREEN : AMBER);
        }
        if (tvA11y != null) {
            boolean live = A11yService.ready();
            String txt;
            if (a && live) txt = "● 已开";
            else if (a) txt = "● 已开（服务未就绪，点这里关掉再打开）";
            else txt = "○ 未开";
            setStateText(tvA11y, txt, (a && live) ? GREEN : AMBER);
        }
        if (tvBus != null) {
            boolean busOk = LocalServer.proxyOk();
            setStateText(tvBus, busOk ? "● 已连接" : "○ 未连接（点这里唤醒，也会自动重试）",
                    busOk ? GREEN : AMBER);
        }
        if (tvConnState != null) {
            long ago = Sender.lastSentAt == 0 ? -1 : (System.currentTimeMillis() - Sender.lastSentAt) / 1000;
            String s;
            if (!Prefs.enabled(this)) s = "采集已关";
            else if (!Prefs.report(this)) s = "只采集，不上报";
            else if (Sender.lastSentAt == 0) s = "还没连上电脑";
            else if (ago < 60) s = "已连接（" + ago + " 秒前同步）";
            else s = "上次同步 " + (ago / 60) + " 分钟前";
            tvConnState.setText(s + " · 已上报 " + Sender.sentCount + " 条");
            tvConnState.setTextColor(Sender.lastSentAt > 0 ? GREEN : MUTED);
        }
        if (tvErr != null) {
            if (Sender.lastError != null && Sender.lastError.length() > 0) {
                tvErr.setText("最近错误：" + Sender.lastError);
                tvErr.setTextColor(AMBER);
            } else {
                tvErr.setText("保持这个页面开着，通知会自动汇总到电脑");
                tvErr.setTextColor(MUTED);
            }
        }
        if (tvLanInfo != null) {
            String ip = LocalServer.Lan.ip(this);
            tvLanInfo.setText(LocalServer.isRunning()
                    ? "运行中  http://" + (ip.length() == 0 ? "未连 Wi-Fi" : ip + ":" + LocalServer.PORT)
                    : "未启动" + (LocalServer.lastError().length() > 0 ? "：" + LocalServer.lastError() : ""));
            tvLanInfo.setTextColor(LocalServer.isRunning() ? GREEN : MUTED);
        }
    }

    /* ---------------- 权限 ---------------- */

    private void requestDataPermissions() {
        java.util.List<String> need = new java.util.ArrayList<String>();
        if (checkSelfPermission(android.Manifest.permission.READ_SMS) != 0)
            need.add(android.Manifest.permission.READ_SMS);
        if (checkSelfPermission(android.Manifest.permission.READ_CALL_LOG) != 0)
            need.add(android.Manifest.permission.READ_CALL_LOG);
        if (checkSelfPermission(android.Manifest.permission.READ_CONTACTS) != 0)
            need.add(android.Manifest.permission.READ_CONTACTS);
        if (checkSelfPermission(android.Manifest.permission.READ_CALENDAR) != 0)
            need.add(android.Manifest.permission.READ_CALENDAR);
        if (checkSelfPermission(android.Manifest.permission.WRITE_CALENDAR) != 0)
            need.add(android.Manifest.permission.WRITE_CALENDAR);
        if (checkSelfPermission(android.Manifest.permission.ACCESS_COARSE_LOCATION) != 0)
            need.add(android.Manifest.permission.ACCESS_COARSE_LOCATION);
        if (checkSelfPermission(android.Manifest.permission.ACCESS_FINE_LOCATION) != 0)
            need.add(android.Manifest.permission.ACCESS_FINE_LOCATION);
        if (Build.VERSION.SDK_INT >= 33) {
            if (checkSelfPermission(android.Manifest.permission.READ_MEDIA_IMAGES) != 0)
                need.add(android.Manifest.permission.READ_MEDIA_IMAGES);
            if (checkSelfPermission(android.Manifest.permission.READ_MEDIA_VIDEO) != 0)
                need.add(android.Manifest.permission.READ_MEDIA_VIDEO);
        } else {
            if (checkSelfPermission(android.Manifest.permission.READ_EXTERNAL_STORAGE) != 0)
                need.add(android.Manifest.permission.READ_EXTERNAL_STORAGE);
        }
        if (!need.isEmpty()) {
            // 先把运行时权限弹窗走完，再跳「所有文件访问」，否则跳转会打断权限弹窗
            requestPermissions(need.toArray(new String[0]), 1001);
            Toast.makeText(this, "请依次允许短信、通话记录、通讯录、相册、日历和定位", Toast.LENGTH_LONG).show();
            return;
        }
        openAllFilesPage();
    }

    private void openAllFilesPage() {
        if (Build.VERSION.SDK_INT >= 30) {
            try {
                startActivity(new Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION,
                        Uri.parse("package:" + getPackageName())));
                return;
            } catch (Exception ignored) {
                try {
                    startActivity(new Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION));
                    return;
                } catch (Exception ignored2) {}
            }
        }
        Toast.makeText(this, "读取权限都开好了", Toast.LENGTH_SHORT).show();
    }

    private boolean hasDataPerms() {
        if (Build.VERSION.SDK_INT >= 33) {
            return checkSelfPermission(android.Manifest.permission.READ_MEDIA_IMAGES) == 0
                    && checkSelfPermission(android.Manifest.permission.READ_SMS) == 0;
        }
        return checkSelfPermission(android.Manifest.permission.READ_EXTERNAL_STORAGE) == 0
                && checkSelfPermission(android.Manifest.permission.READ_SMS) == 0;
    }

    private boolean listenerEnabled() {
        String flat = Settings.Secure.getString(getContentResolver(), "enabled_notification_listeners");
        if (flat == null) return false;
        ComponentName me = new ComponentName(this, NotifyService.class);
        return flat.contains(me.flattenToString()) || flat.contains(getPackageName());
    }

    private String shortErr(Exception e) {
        String m = e.getMessage();
        if (m == null) m = e.getClass().getSimpleName();
        return m.length() > 60 ? m.substring(0, 60) : m;
    }

    @Override
    protected void onResume() {
        super.onResume();
        appVisible = true;
        curAct = new java.lang.ref.WeakReference<MainActivity>(this);
        if (btnCast != null) paintCastBtn();
        // 电脑端请求过投屏、界面回到前台了：直接把授权弹窗弹出来
        if (wantCast && !Cast.isRunning()) {
            wantCast = false;
            ui.postDelayed(new Runnable() {
                public void run() { askCastPermission(); }
            }, 400);
        }
        goFullscreen();
        ui.postDelayed(tick, 800);
        if (!Prefs.readOnly(this)) {
            ui.postDelayed(new Runnable() {
                public void run() { scanAuthRequests(); }
            }, 300);
        }
    }

    @Override
    protected void onPause() {
        super.onPause();
        appVisible = false;
        ui.removeCallbacks(tick);
    }

    @Override
    protected void onDestroy() {
        MainActivity a = curAct == null ? null : curAct.get();
        if (a == this) curAct = null;
        super.onDestroy();
    }

    private final Runnable tick = new Runnable() {
        public void run() {
            if (svSettings.getVisibility() == View.VISIBLE) {
                refreshSettingState();
                nudgeBus();
            }
            if (svHome.getVisibility() == View.VISIBLE) refreshNetStatus(false);
            try { checkStuck(); } catch (Throwable ignored) {}
            ui.postDelayed(this, 4000);
        }
    };

    /** 通道没连上时后台悄悄唤醒一次（30 秒最多一次），不用用户手点 */
    private void nudgeBus() {
        if (LocalServer.proxyOk()) return;
        long now = System.currentTimeMillis();
        if (now - lastBusNudgeAt < 30000) return;
        lastBusNudgeAt = now;
        new Thread(new Runnable() {
            public void run() {
                if (!LocalServer.proxyOk()) {
                    try { Wake.ensure(MainActivity.this, 8000); } catch (Throwable ignored) {}
                }
                ui.post(new Runnable() {
                    public void run() { refreshSettingState(); }
                });
            }
        }, "amoo-bus-nudge").start();
    }

    private String versionName() {
        try {
            return getPackageManager().getPackageInfo(getPackageName(), 0).versionName;
        } catch (Exception e) {
            return "";
        }
    }

    /* ---------------- 控件小工具 ---------------- */

    private LinearLayout card(LinearLayout parent, String titleText) {
        return card(parent, titleText, null);
    }

    /** 卡片标题右侧可带一个圆形按钮（比如「+」） */
    private LinearLayout card(LinearLayout parent, String titleText, View.OnClickListener onAction) {
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(CARD);
        bg.setCornerRadius(dp(12));
        bg.setStroke(1, LINE);
        box.setBackground(bg);
        box.setPadding(dp(14), dp(12), dp(14), dp(14));

        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.topMargin = dp(12);
        parent.addView(box, lp);

        TextView t = new TextView(this);
        t.setText(titleText);
        t.setTextColor(TEXT);
        t.setTextSize(14);
        t.setTypeface(null, Typeface.BOLD);
        if (onAction == null) {
            box.addView(t);
            return box;
        }
        LinearLayout head = new LinearLayout(this);
        head.setOrientation(LinearLayout.HORIZONTAL);
        head.setGravity(Gravity.CENTER_VERTICAL);
        head.addView(t, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        head.addView(circlePlus(onAction));
        box.addView(head);
        return box;
    }

    /** 输入框左边的「+」：点一下走系统文件管理器，选图片或文件都行 */
    private TextView attachPlus() {
        TextView b = new TextView(this);
        b.setText("+");
        b.setTextSize(20);
        b.setTextColor(Color.WHITE);
        b.setGravity(Gravity.CENTER);
        GradientDrawable bg = new GradientDrawable();
        bg.setShape(GradientDrawable.OVAL);
        bg.setColor(0xFF232A36);
        bg.setStroke(1, LINE);
        b.setBackground(bg);
        b.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) { attachMenu(); }
        });
        return b;
    }

    /** 「+」弹出的两个入口：拍照 / 选文件 */
    private void attachMenu() {
        final String[] items = new String[]{"拍照", "选文件"};
        new android.app.AlertDialog.Builder(this)
                .setItems(items, new android.content.DialogInterface.OnClickListener() {
                    public void onClick(android.content.DialogInterface d, int which) {
                        if (which == 0) takePhoto();
                        else pickAny();
                    }
                })
                .show();
    }

    /** 调系统相机拍照，拍完直接作为附件 */
    private void takePhoto() {
        attachTarget = (rootChat != null && rootChat.getVisibility() == View.VISIBLE) ? "chat" : "task";
        try {
            android.content.ContentValues cv = new android.content.ContentValues();
            String name = "相机-" + System.currentTimeMillis() + ".jpg";
            cv.put(android.provider.MediaStore.Images.Media.DISPLAY_NAME, name);
            cv.put(android.provider.MediaStore.Images.Media.MIME_TYPE, "image/jpeg");
            cv.put(android.provider.MediaStore.Images.Media.RELATIVE_PATH,
                    android.os.Environment.DIRECTORY_PICTURES + "/StepLink");
            camUri = getContentResolver().insert(
                    android.provider.MediaStore.Images.Media.EXTERNAL_CONTENT_URI, cv);
            if (camUri == null) {
                Toast.makeText(this, "没拿到相册写入权限", Toast.LENGTH_SHORT).show();
                return;
            }
            Intent it = new Intent(android.provider.MediaStore.ACTION_IMAGE_CAPTURE);
            it.putExtra(android.provider.MediaStore.EXTRA_OUTPUT, camUri);
            startActivityForResult(it, REQ_CAM);
        } catch (Exception e) {
            Toast.makeText(this, "打不开相机：" + shortErr(e), Toast.LENGTH_SHORT).show();
        }
    }

    private LinearLayout.LayoutParams plusLp() {
        // 按钮缩小、间距收紧，把宽度让给输入框
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(dp(32), dp(32));
        lp.leftMargin = dp(6);
        lp.rightMargin = dp(2);
        return lp;
    }

    /** 圆形「+」按钮 */
    private TextView circlePlus(View.OnClickListener onClick) {
        TextView b = new TextView(this);
        b.setText("+");
        b.setTextSize(18);
        b.setTextColor(Color.WHITE);
        b.setGravity(Gravity.CENTER);
        GradientDrawable bg = new GradientDrawable();
        bg.setShape(GradientDrawable.OVAL);
        bg.setColor(0xFF232A36);
        bg.setStroke(1, LINE);
        b.setBackground(bg);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(dp(30), dp(30));
        b.setLayoutParams(lp);
        b.setOnClickListener(onClick);
        return b;
    }

    private TextView hint(LinearLayout parent, String text) {
        TextView t = new TextView(this);
        t.setText(text);
        t.setTextColor(MUTED);
        t.setTextSize(11);
        t.setPadding(0, dp(5), 0, dp(2));
        parent.addView(t);
        return t;
    }

    private EditText field(LinearLayout parent, String label, String hintText, String value, int inputType) {
        if (label != null && label.length() > 0) {
            TextView l = new TextView(this);
            l.setText(label);
            l.setTextColor(0xFF9AA3B2);
            l.setTextSize(12);
            l.setPadding(0, dp(10), 0, dp(4));
            parent.addView(l);
        }
        EditText e = new EditText(this);
        e.setHint(hintText);
        e.setText(value);
        e.setTextSize(14);
        e.setTextColor(Color.WHITE);
        e.setHintTextColor(0xFF5F6878);
        e.setInputType(inputType);
        e.setSingleLine(true);
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(0xFF1C2027);
        bg.setCornerRadius(dp(8));
        bg.setStroke(1, LINE);
        e.setBackground(bg);
        e.setPadding(dp(12), dp(10), dp(12), dp(10));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.topMargin = dp(6);
        parent.addView(e, lp);
        return e;
    }

    private LinearLayout rowWrap(LinearLayout parent) {
        LinearLayout r = new LinearLayout(this);
        r.setOrientation(LinearLayout.HORIZONTAL);
        r.setPadding(0, dp(8), 0, 0);
        parent.addView(r);
        return r;
    }

    private Button primaryButton(String text) {
        Button b = new Button(this);
        b.setText(text);
        b.setAllCaps(false);
        b.setTextSize(15);
        b.setTextColor(Color.WHITE);
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(BLUE);
        bg.setCornerRadius(dp(9));
        b.setBackground(bg);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(46));
        lp.topMargin = dp(12);
        b.setLayoutParams(lp);
        return b;
    }

    /** 权限一行：左边按钮，右边状态文字，天然对齐 */
    private TextView permRow(LinearLayout parent, String btnText, View.OnClickListener click) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout.LayoutParams rlp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        rlp.topMargin = dp(9);
        parent.addView(row, rlp);

        Button b = smallButton(btnText);
        b.setTextSize(12.5f);
        b.setPadding(dp(6), dp(9), dp(6), dp(9));
        b.setOnClickListener(click);
        row.addView(b, new LinearLayout.LayoutParams(dp(124), ViewGroup.LayoutParams.WRAP_CONTENT));

        TextView st = new TextView(this);
        st.setTextSize(12);
        st.setTextColor(MUTED);
        st.setPadding(dp(12), 0, 0, 0);
        row.addView(st, new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        return st;
    }

    private Button smallButton(String text) {
        Button b = new Button(this);
        b.setText(text);
        b.setAllCaps(false);
        b.setTextSize(13);
        b.setTextColor(0xFFD5DCE8);
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(0xFF232A36);
        bg.setCornerRadius(dp(8));
        bg.setStroke(1, LINE);
        b.setBackground(bg);
        b.setPadding(dp(12), dp(8), dp(12), dp(8));
        return b;
    }

    private LinearLayout.LayoutParams weightWithMargin() {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        lp.rightMargin = dp(8);
        return lp;
    }

    @Override
    public void onRequestPermissionsResult(int code, String[] perms, int[] grants) {
        super.onRequestPermissionsResult(code, perms, grants);
        refreshSettingState();
        if (code == 1001) {
            openAllFilesPage();
        }
        if (code == REQ_MIC) {
            if (grants.length > 0 && grants[0] == android.content.pm.PackageManager.PERMISSION_GRANTED) {
                if (pendingVoiceLoop) {
                    pendingVoiceLoop = false;
                    initTts();
                    voiceLoop = true;
                    lastSpokenTs = 0;
                    paintVoiceLoopBtn();
                    Toast.makeText(this, "连续对话已开，请说话", Toast.LENGTH_SHORT).show();
                    beginListening();
                } else {
                    startVoice();
                }
            } else {
                Toast.makeText(this, "没有麦克风权限，语音发不了", Toast.LENGTH_SHORT).show();
            }
        }
    }
}
