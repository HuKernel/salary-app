package com.hukernel.salary;

import android.Manifest;
import android.app.DownloadManager;
import android.app.KeyguardManager;
import android.content.ContentResolver;
import android.content.ContentUris;
import android.content.ContentValues;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.content.res.Configuration;
import android.database.Cursor;
import android.graphics.Color;
import android.graphics.drawable.ColorDrawable;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.os.SystemClock;
import android.provider.MediaStore;
import android.provider.Settings;
import android.security.keystore.KeyGenParameterSpec;
import android.security.keystore.KeyProperties;
import android.util.Base64;
import android.view.HapticFeedbackConstants;
import android.view.View;
import android.view.Window;
import android.view.WindowInsetsController;
import android.view.WindowManager;
import android.webkit.DownloadListener;
import android.webkit.JavascriptInterface;
import android.webkit.URLUtil;
import android.webkit.ValueCallback;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.Toast;
import android.window.SplashScreenView;

import androidx.activity.OnBackPressedCallback;
import androidx.activity.result.ActivityResultLauncher;
import androidx.activity.result.contract.ActivityResultContracts;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.annotation.RequiresApi;
import androidx.biometric.BiometricManager;
import androidx.biometric.BiometricPrompt;
import androidx.core.content.ContextCompat;
import androidx.core.content.FileProvider;
import androidx.core.graphics.Insets;
import androidx.core.view.ViewCompat;
import androidx.core.view.WindowInsetsCompat;
import androidx.fragment.app.FragmentActivity;
import androidx.webkit.WebViewAssetLoader;

import org.json.JSONException;
import org.json.JSONObject;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.SocketTimeoutException;
import java.net.URL;
import java.net.UnknownHostException;
import java.nio.ByteBuffer;
import java.security.KeyStore;
import javax.crypto.Cipher;
import javax.crypto.KeyGenerator;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;

/**
 * 安卓安装包的外壳：把仓库里的网页（salary.html）装进应用，用一个 WebView 显示。
 * <p>
 * 网页通过 {@link WebViewAssetLoader} 以固定地址加载，所以应用有一块自己独立的本地存储，
 * 覆盖安装新版本不会丢数据。壳只做网页自己做不了的事：
 * 导出文件（备份、日历提醒）、选择导入文件、检查到新版本后下载并调起系统安装器，
 * 到点提醒的通知（{@link ReminderScheduler}），应用锁，
 * 另外让窗口底色、状态栏跟页面的浅色 / 深色一致，处理返回键和桌面快捷方式。
 * <p>
 * 继承 FragmentActivity（它本身继承 ComponentActivity）只是为了能用官方的生物识别库验证指纹。
 */
public class MainActivity extends FragmentActivity {
    private static final String ASSET_HOST = "appassets.androidplatform.net";
    private static final String START_URL = "https://" + ASSET_HOST + "/salary/salary.html";
    private static final String APK_MIME = "application/vnd.android.package-archive";
    /* 应用内更新（见下面"应用内更新"一段）：下好的安装包放在应用私有目录的 update/ 子目录里（FileProvider 只开放这一个目录） */
    private static final String UPDATE_DIR = "update";
    private static final String UPDATE_APK = "salary-app-update.apk";            // 下好并校验过的安装包：留着随时一键安装
    private static final String UPDATE_PART = "salary-app-update.apk.part";      // 还没下完的那一段：断了能接着下
    private static final String UPDATE_PUBLIC_PREFIX = "salary-app-";            // 公开"下载"目录里那一份的文件名开头（salary-app-<版本>.apk）
    private static final String PREFS_UPDATE = "update";
    private static final String KEY_UPDATE_URL = "url";                          // .part / 安装包对应的下载地址（同一个地址才能接着下）
    private static final String KEY_UPDATE_VERSION = "version";                  // 它是哪个版本（版本名）
    private static final String KEY_UPDATE_TOTAL = "total";                      // .part 对应的文件总长度（没下完时给页面显示进度用）
    private static final String KEY_UPDATE_PUBLIC = "public";                    // 公开"下载"目录里那一份存到了哪
    /** 给页面的状态：没事 / 正在下载 / 没下完（用户取消了或者断了，能接着下）/ 出错了（能接着下）/ 下好校验过、等着装 */
    private static final String STATE_NONE = "none", STATE_DOWNLOADING = "downloading", STATE_PAUSED = "paused",
            STATE_FAILED = "failed", STATE_READY = "ready";
    /** 下载进度推给页面的最小间隔（毫秒）；状态变化不等，马上推 */
    private static final long UPDATE_PUSH_INTERVAL = 150;
    /** 只允许打开 / 安装本项目 GitHub 发行版里的东西 */
    private static final String RELEASE_PAGE_PREFIX = "https://github.com/HuKernel/salary-app/releases";
    private static final String RELEASE_DOWNLOAD_PREFIX = RELEASE_PAGE_PREFIX + "/download/";
    /** 长按图标"记一笔"的快捷方式带着这个动作启动（见 res/xml-v25/shortcuts.xml），点开每日记账的通知也是 */
    static final String ACTION_ENTRY = "com.hukernel.salary.action.ENTRY";
    private static final String JS_BACK =
            "(function(){try{return !!(window.SalaryAppBack&&window.SalaryAppBack());}catch(e){return false;}})()";
    private static final String JS_ENTRY =
            "(function(){try{return !!(window.SalaryAppShortcut&&window.SalaryAppShortcut('entry'));}catch(e){return false;}})()";
    private static final String JS_SYSTEM_THEME =
            "(function(){try{window.__salarySystemTheme&&window.__salarySystemTheme();}catch(e){}})()";

    /** 页面告诉过我们的"外观设置"和"自动备份存在哪"，冷启动时直接用 */
    private static final String PREFS_UI = "ui";
    /** 用户在页面里选的外观：auto（跟随系统）/ light / dark */
    private static final String KEY_THEME_MODE = "theme_mode";
    private static final String KEY_AUTO_BACKUP_URI = "auto_backup_uri";
    /** 旧版明文自动备份清理过了（cleanupLegacyPlaintextBackup 只跑一次） */
    private static final String KEY_LEGACY_CLEANUP_DONE = "legacy_plaintext_cleaned";
    /** 应用锁的开关 */
    private static final String PREFS_SECURITY = "security";
    private static final String KEY_APP_LOCK = "app_lock";
    /** 备份加密密码派生出的备份密钥：用系统密钥库里一把不可导出的主密钥封起来，封好的存在这里（见 Bridge.getBackupKeyInfo）。
     *  页面从不把密码或密钥本身存进 localStorage；自动备份要用的密钥每次经 Bridge.unwrapBackupKey 临时取回 */
    private static final String PREFS_BACKUP = "backup_key";
    private static final String KEY_BACKUP_SALT = "salt";          // base64
    private static final String KEY_BACKUP_ITER = "iter";          // PBKDF2 的迭代次数
    private static final String KEY_BACKUP_WRAPPED = "wrapped";    // base64(iv ‖ 密文 + tag)
    private static final String KEYSTORE_ALIAS = "salary_backup_wrap";
    /** 1.9.x 及之前的自动备份是明文 json，固定叫这个名字：升级后要把公共目录里那一份删掉（见 cleanupLegacyPlaintextBackup） */
    private static final String LEGACY_AUTO_BACKUP = "账本自动备份-最新.json";
    /** 离开应用时叫页面把临时展开的余额全部收起（页面上也有 visibilitychange / pagehide，这里再叫一次兜底） */
    private static final String JS_PRIVACY_RELOCK =
            "(function(){try{window.__salaryPrivacyRelock&&window.__salaryPrivacyRelock();}catch(e){}})()";

    private WebView webView;
    /** 这次存文件用的是哪一条 MediaStore 记录（自动备份下次直接写回同一条） */
    private String lastSavedUri;
    private ValueCallback<Uri[]> fileCallback;
    private Uri pendingInstall;

    /** 应用内更新的现状。下载线程和界面线程都会碰，全都锁在 updateLock 上（volatile 的那几个除外，它们只做单向的信号） */
    private final Object updateLock = new Object();
    private String updateState = STATE_NONE;
    private long updateDownloaded = 0, updateTotal = 0;
    private String updateUrl = null;             // 正在下 / 下了一半 / 下好的那个安装包的下载地址
    private String updateVersion = null;         // 它是哪个版本（版本名）
    private String updateError = null;           // 下载失败的原因（已经是一句给用户看的话）
    private String updatePublicPath = null;      // 公开"下载"目录里那一份存到了哪（没存成是 null）
    private int updateGeneration = 0;            // 每开始 / 停止一次下载加一：过期的线程发现自己不是最新那一次就停手，不再改状态
    private Thread updateThread = null;
    private volatile HttpURLConnection updateConnection = null;   // 取消时从界面线程 disconnect()：堵着的 read 立刻返回
    private volatile boolean updateCancelRequested = false;
    private volatile long updateLastPush = 0;    // 上一次推进度的时间（下载线程上记，省得往界面线程灌一堆重复的）
    private boolean resumed = false;             // 活动在前台：下完那一刻要不要马上调起安装器看它
    private boolean pageReady = false;      // 网页加载完了（至少执行到了脚本末尾）
    private boolean pagePainted = false;    // 网页已经画出第一帧带内容的画面
    private View splashHold;                // Android 12 起接管过来的系统启动画面：留着它，等网页画出第一帧再撤
    private long visualStateSeq = 0;        // postVisualStateCallback 的请求编号
    private String pendingAction = null;    // 页面还没加载完时收到的动作（如从快捷方式进入），加载完再执行
    private boolean uiDark = false;         // 窗口此刻按深色还是浅色铺底
    private int lastNightMode;              // 上一次看到的系统深浅色，变了才通知页面
    private String pendingReminderKind;     // 正在等通知权限的那个提醒（daily / payday）
    private final int[] lastInsets = {0, 0, 0, 0};   // 系统栏让页面让开多少（像素）：上、左、右、下
    private boolean imeVisible = false;   // 软键盘此刻露不露着（变了就告诉页面，见 setupWindowInsets）
    private OnBackPressedCallback backIntercept;   // 页面说有东西要关时才开着的那层返回键回调（Bridge.setBackIntercept）

    private View lockOverlay;               // 应用锁的遮罩
    private boolean lockEnabled;            // 开着应用锁
    private boolean locked;                 // 现在锁着：遮罩盖着，等验证通过
    private boolean authInFlight;           // 正在验证
    private boolean internalLaunch;         // 刚发起了自己人的跳转（选文件、问权限、系统安装器、锁屏密码的验证界面），回来时不用重新验证
    private boolean pausedSinceLaunch;      // 发起那次跳转之后确实离开过
    private boolean launchIsAuth;           // 那次跳转是锁屏密码的验证界面
    /** 页面要的一次"验证一下再继续"（导出明文表格、改备份密码）正等着结果：结果回报给页面的动作名。应用锁自己的验证不用它 */
    private String confirmAction;

    /** "导入备份"用的文件选择器 */
    private final ActivityResultLauncher<Intent> filePicker =
            registerForActivityResult(new ActivityResultContracts.StartActivityForResult(), result -> {
                if (fileCallback == null) return;
                fileCallback.onReceiveValue(WebChromeClient.FileChooserParams.parseResult(
                        result.getResultCode(), result.getData()));
                fileCallback = null;
            });

    /** 应用锁在没有指纹可用（或者系统太旧）时，用系统的锁屏密码界面验证 */
    private final ActivityResultLauncher<Intent> credentialLauncher =
            registerForActivityResult(new ActivityResultContracts.StartActivityForResult(), result -> {
                if (confirmAction != null) { onConfirmResult(result.getResultCode() == RESULT_OK); return; }   // 页面要的二次确认，不是应用锁
                if (result.getResultCode() == RESULT_OK) unlock(); else authInFlight = false;
            });

    /** Android 13 起发通知要先问用户 */
    private final ActivityResultLauncher<String> notificationPermission =
            registerForActivityResult(new ActivityResultContracts.RequestPermission(), this::onNotificationPermission);

    @Override
    protected void onCreate(@Nullable Bundle savedInstanceState) {
        // 冷启动的窗口底色要和页面一致，不闪白：按页面告诉过我们的外观设置铺底，第一次启动之前还没告诉过，就跟随系统。
        // 记的是"跟随系统 / 浅色 / 深色"而不是上次的深浅：跟随系统的用户在应用没开着的时候切换了系统外观，这次冷启动才对得上
        String themeMode = getSharedPreferences(PREFS_UI, MODE_PRIVATE).getString(KEY_THEME_MODE, "auto");
        uiDark = "dark".equals(themeMode) || (!"light".equals(themeMode) && isSystemDarkMode());
        setTheme(uiDark ? R.style.Theme_Salary_Dark : R.style.Theme_Salary);
        lastNightMode = getResources().getConfiguration().uiMode & Configuration.UI_MODE_NIGHT_MASK;
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_main);
        webView = findViewById(R.id.web);
        setupWindowInsets();
        applySystemBars();
        // 应用内更新：本地要是留着一份安装包，新版本已经装上了就清掉，还没装就让页面知道随时可以一键安装
        migrateLegacyUpdate();
        refreshUpdateState();
        // 1.10.0 起备份是加密的 .sbook：老版本留在公共"下载"目录里的明文自动备份删掉
        cleanupLegacyPlaintextBackup();
        // Android 12 起系统的启动画面在"应用画出第一帧"时就撤，而那一刻网页还没画出来，中间是一段只有底色的空白。
        // 把启动画面留住，等网页画出第一帧（Bridge.pagePainted）再淡出
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) holdSplash();

        // 应用锁：开着的话先盖上遮罩，验证通过之前不露出内容
        lockOverlay = findViewById(R.id.lockOverlay);
        lockEnabled = getSharedPreferences(PREFS_SECURITY, MODE_PRIVATE).getBoolean(KEY_APP_LOCK, false);
        findViewById(R.id.lockUnlockBtn).setOnClickListener(v -> startUnlock());
        if (lockEnabled) showLock();

        WebSettings settings = webView.getSettings();
        settings.setJavaScriptEnabled(true);
        settings.setDomStorageEnabled(true);
        settings.setAllowFileAccess(false);
        settings.setBuiltInZoomControls(false);
        settings.setDisplayZoomControls(false);
        // 跟随系统的字体大小（原来固定成 1 倍，系统调大字号的用户看不到变化）。界面是按 1 倍字号排的，最大放到 1.3 倍
        settings.setTextZoom(textZoomFor(getResources().getConfiguration().fontScale));
        // 网页是透明的：页面画出来之前（以及页面的透明处）露出来的是窗口底色，而不是 WebView 默认的白色
        webView.setBackgroundColor(0);
        // 页面在跨过一项 / 一个刻度 / 一条阈值时让 WebView 轻振一下（Bridge.haptic）：这个 View 自己的触感开关要开着才会响应，
        // 系统层面关了触感反馈的话照样没有
        webView.setHapticFeedbackEnabled(true);

        WebViewAssetLoader assetLoader = new WebViewAssetLoader.Builder()
                .setDomain(ASSET_HOST)
                .addPathHandler("/salary/", new WebViewAssetLoader.AssetsPathHandler(this))
                .build();

        webView.addJavascriptInterface(new Bridge(), "SalaryApp");
        webView.setWebViewClient(new WebViewClient() {
            @Override
            @Nullable
            public WebResourceResponse shouldInterceptRequest(WebView view, @NonNull WebResourceRequest request) {
                return assetLoader.shouldInterceptRequest(request.getUrl());
            }

            @Override
            public boolean shouldOverrideUrlLoading(WebView view, @NonNull WebResourceRequest request) {
                Uri uri = request.getUrl();
                if (ASSET_HOST.equals(uri.getHost())) return false;
                // 安装包之外的链接交给系统浏览器，不在应用里打开
                if ("http".equals(uri.getScheme()) || "https".equals(uri.getScheme())) {
                    try {
                        leavingInternally(false);
                        startActivity(new Intent(Intent.ACTION_VIEW, uri));
                    } catch (Exception e) {
                        internalLaunch = false;
                        // 没有能打开的应用
                    }
                }
                return true;
            }

            @Override
            public void onPageFinished(WebView view, String url) {
                if (!ASSET_HOST.equals(Uri.parse(url == null ? "" : url).getHost())) return;
                pageReady = true;
                if (pendingAction != null) runAction(pendingAction);
            }
        });

        webView.setWebChromeClient(new WebChromeClient() {
            @Override
            public boolean onShowFileChooser(WebView view, ValueCallback<Uri[]> callback, FileChooserParams params) {
                if (fileCallback != null) {
                    fileCallback.onReceiveValue(null);
                }
                fileCallback = callback;
                try {
                    leavingInternally(false);
                    filePicker.launch(params.createIntent());
                } catch (Exception e) {
                    fileCallback = null;
                    internalLaunch = false;
                    return false;
                }
                return true;
            }
        });

        // 网页里的导出都走下面的 SalaryApp.saveFile；这里只兜底处理直接点到的下载链接
        webView.setDownloadListener(new DownloadListener() {
            @Override
            public void onDownloadStart(String url, String userAgent, String contentDisposition,
                                        String mimeType, long contentLength) {
                if (url == null) return;
                if (url.startsWith("http://") || url.startsWith("https://")) {
                    try {
                        DownloadManager manager = (DownloadManager) getSystemService(DOWNLOAD_SERVICE);
                        if (manager == null) return;
                        DownloadManager.Request request = new DownloadManager.Request(Uri.parse(url));
                        request.setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED);
                        request.setDestinationInExternalPublicDir(Environment.DIRECTORY_DOWNLOADS,
                                URLUtil.guessFileName(url, contentDisposition, mimeType));
                        manager.enqueue(request);
                    } catch (Exception ignored) {
                        toast(R.string.save_failed);
                    }
                } else {
                    toast(R.string.save_failed);
                }
            }
        });

        // 返回键分两层：平时直接回到桌面（下次打开更快）；页面里有打开的下拉 / 弹层时，页面会通过 SalaryApp.setBackIntercept 要求接手返回键，
        // 这时才问页面——关掉最上面那个。答案是页面异步给的：返回 true 表示"已经处理了"，否则还是回到桌面。
        // 两层都在这里登记，后登记的优先：原来只有一个一直开着的回调，每次按返回都要先绕一圈页面
        getOnBackPressedDispatcher().addCallback(this, new OnBackPressedCallback(true) {
            @Override
            public void handleOnBackPressed() {
                moveTaskToBack(true);
            }
        });
        backIntercept = new OnBackPressedCallback(false) {
            @Override
            public void handleOnBackPressed() {
                // 锁着的时候不碰页面（遮罩下面可能有弹层），直接退到桌面
                if (locked || webView == null || !pageReady) {
                    moveTaskToBack(true);
                    return;
                }
                webView.evaluateJavascript(JS_BACK, handled -> {
                    if (webView != null && !"true".equals(handled)) moveTaskToBack(true);
                });
            }
        };
        getOnBackPressedDispatcher().addCallback(this, backIntercept);

        if (savedInstanceState == null || webView.restoreState(savedInstanceState) == null) {
            webView.loadUrl(START_URL);
        } else {
            // 系统回收后恢复出来的页面不会再来一次"加载完"：兜底认作已就绪，免得记下的动作一直不执行
            webView.postDelayed(() -> {
                if (!pageReady) {
                    pageReady = true;
                    if (pendingAction != null) runAction(pendingAction);
                }
            }, 1500);
        }
        handleLaunchIntent(getIntent());
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        handleLaunchIntent(intent);
    }

    /** 应用已经在运行时点了快捷方式（singleTask）：动作经 onNewIntent 进来；冷启动时经 onCreate */
    private void handleLaunchIntent(Intent intent) {
        if (intent != null && ACTION_ENTRY.equals(intent.getAction())) runAction("entry");
    }

    /** 让页面执行一个动作（目前只有"记一笔"）。页面还没加载完就先记着，加载完再执行 */
    private void runAction(String action) {
        if (webView == null || !pageReady) {
            pendingAction = action;
            return;
        }
        pendingAction = null;
        webView.evaluateJavascript(JS_ENTRY, null);
    }

    @Override
    public void onConfigurationChanged(@NonNull Configuration newConfig) {
        super.onConfigurationChanged(newConfig);
        int nightMode = newConfig.uiMode & Configuration.UI_MODE_NIGHT_MASK;
        if (nightMode != lastNightMode) {
            lastNightMode = nightMode;
            // 系统切换了深浅色：告诉页面重新决定外观（页面会再通过 SalaryApp.setUiTheme 告诉我们结果）
            if (webView != null && pageReady) webView.evaluateJavascript(JS_SYSTEM_THEME, null);
        }
        // 字体大小设置在应用运行时被改了
        if (webView != null) webView.getSettings().setTextZoom(textZoomFor(newConfig.fontScale));
    }

    @Override
    protected void onSaveInstanceState(@NonNull Bundle outState) {
        super.onSaveInstanceState(outState);
        webView.saveState(outState);
    }

    @Override
    protected void onResume() {
        super.onResume();
        // 回到前台：去掉"最近任务里不显示内容"的标记（1.10.0 起离开时不管开没开应用锁都会加，见 onPause），再看应用锁要不要验证
        getWindow().clearFlags(WindowManager.LayoutParams.FLAG_SECURE);
        if (lockEnabled) {
            if (internalLaunch && pausedSinceLaunch) {
                // 刚才是我们自己跳出去的（选文件、问权限、系统安装器）：回来不算"离开过"，不用重新验证。
                // 是锁屏密码的验证界面的话，结果由它的回调处理：通过了遮罩已经揭开，没通过就继续锁着
                internalLaunch = false;
                pausedSinceLaunch = false;
                if (launchIsAuth) launchIsAuth = false;
                else unlock();
            } else {
                // 第一次打开，或者从别的应用回来。刚才没验完的已经作废（离开应用时系统会把验证界面收掉）
                internalLaunch = false;
                pausedSinceLaunch = false;
                launchIsAuth = false;
                authInFlight = false;
                lockNow();
            }
        }
        // 刚才去系统设置里允许了"安装未知应用"：回来接着装
        if (pendingInstall != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.O
                && getPackageManager().canRequestPackageInstalls()) {
            Uri uri = pendingInstall;
            pendingInstall = null;
            installApk(uri);
        }
        // 提醒的闹钟按设置再对一遍（开机、权限变了之后可能已经被系统清掉了）
        ReminderScheduler.ensure(this);
        // 回到前台：本地有没有下好没装的安装包再看一眼（在后台下完的就是靠这一下让页面提示的）
        resumed = true;
        refreshUpdateState();
        pushUpdateState();
    }

    @Override
    protected void onPause() {
        resumed = false;
        if (internalLaunch) pausedSinceLaunch = true;
        if (lockEnabled) {
            // 要离开应用了：先盖上遮罩
            locked = true;
            showLock();
        }
        // 不让系统把内容截进"最近任务"：余额平时是打码的，但刚点开临时看过的那几项就在画面上。
        // 1.10.0 起不管开没开应用锁都加；回到前台（onResume）再去掉，所以在前台时截图、录屏照常
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_SECURE);
        // 让页面把临时展开的余额全部收起。页面自己也监听了 visibilitychange / pagehide，这里再叫一次兜底（WebView 里的事件不一定及时）
        if (webView != null && pageReady) webView.evaluateJavascript(JS_PRIVACY_RELOCK, null);
        super.onPause();
    }

    @Override
    protected void onDestroy() {
        cancelUpdateDownload();             // 活动没了下载线程也停（下了一半的 .part 留着，下次接着下）
        if (webView != null) {
            webView.removeJavascriptInterface("SalaryApp");
            webView.destroy();
            webView = null;
        }
        super.onDestroy();
    }

    /* ---------- 应用锁 ---------- */

    private void showLock() {
        if (lockOverlay != null) lockOverlay.setVisibility(View.VISIBLE);
    }

    private void unlock() {
        locked = false;
        authInFlight = false;
        if (lockOverlay != null) lockOverlay.setVisibility(View.GONE);
    }

    /** 锁上，并马上开始验证 */
    private void lockNow() {
        locked = true;
        showLock();
        startUnlock();
    }

    private void startUnlock() {
        if (authInFlight || isFinishing()) return;
        authInFlight = true;
        // 验证界面要等本应用真正回到前台之后才能弹出来，稍等一下再弹
        getWindow().getDecorView().postDelayed(() -> {
            if (!authInFlight || isFinishing()) return;
            authenticate();
        }, 250);
    }

    private void authenticate() {
        if (BiometricUnlock.available(this)) {
            try {
                BiometricUnlock.prompt(this);
                return;
            } catch (RuntimeException e) {
                // 系统的验证界面没弹出来：退到锁屏密码的界面
            }
        }
        // 没有指纹 / 面容可用（或者系统太旧）：让系统弹锁屏密码的界面
        KeyguardManager keyguard = (KeyguardManager) getSystemService(Context.KEYGUARD_SERVICE);
        Intent intent = keyguard != null && keyguard.isDeviceSecure()
                ? keyguard.createConfirmDeviceCredentialIntent(getString(R.string.lock_title), getString(R.string.lock_subtitle))
                : null;
        if (intent == null) {
            // 这台设备已经没有锁屏密码可验证了（比如开着应用锁之后又把系统里的锁屏密码去掉了）
            unlock();
            return;
        }
        leavingInternally(true);
        try {
            credentialLauncher.launch(intent);
        } catch (Exception e) {
            internalLaunch = false;
            launchIsAuth = false;
            authInFlight = false;
        }
    }

    /** 系统的验证界面给出的结果：通过了就揭开遮罩；没通过（取消、按了返回）就继续锁着，等用户点"解锁"再试 */
    private void onUnlockResult(boolean ok) {
        if (ok) unlock(); else authInFlight = false;
    }

    /** 一次验证有了结果：页面要的二次确认回报给页面，否则是应用锁的解锁 */
    private void onAuthResult(boolean ok) {
        if (confirmAction != null) { onConfirmResult(ok); return; }
        onUnlockResult(ok);
    }

    /** 页面要的二次确认（导出明文表格、改备份密码）结束：结果告诉页面。开着应用锁时这次验证也算一次解锁 */
    private void onConfirmResult(boolean ok) {
        String action = confirmAction;
        confirmAction = null;
        if (lockEnabled) onUnlockResult(ok); else authInFlight = false;
        reportToPage(action, ok, ok ? "" : "cancelled");
    }

    /** 这台设备能不能验证：生物识别库说能验（指纹 / 面容 / 锁屏密码），或者设置了锁屏密码 */
    private boolean canLock() {
        if (BiometricUnlock.available(this)) return true;
        KeyguardManager keyguard = (KeyguardManager) getSystemService(Context.KEYGUARD_SERVICE);
        return keyguard != null && keyguard.isDeviceSecure();
    }

    /**
     * 接下来要跳到别的界面去（选文件、问权限、系统安装器、锁屏密码的验证界面）。
     * 这是我们自己发起的，回来的时候不算"离开过应用"，不用重新验证
     */
    private void leavingInternally(boolean isAuth) {
        internalLaunch = true;
        pausedSinceLaunch = false;
        launchIsAuth = isAuth;
    }

    /** 官方的生物识别库（androidx.biometric）：系统的验证界面，有指纹 / 面容就用，没有或者没认出来会自己退到锁屏密码 */
    private static final class BiometricUnlock {
        // Android 11 起可以要求"强"生物识别（指纹 / 3D 面容）并允许退到锁屏密码；更早的系统只有"弱"生物识别 + 锁屏密码这一种组合
        private static final int AUTHENTICATORS = BiometricManager.Authenticators.DEVICE_CREDENTIAL
                | (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R
                ? BiometricManager.Authenticators.BIOMETRIC_STRONG
                : BiometricManager.Authenticators.BIOMETRIC_WEAK);

        static boolean available(Context context) {
            try {
                // Android 9 / 10 上"生物识别 + 锁屏密码"这个组合系统不支持，这里会返回不行：那就走下面的锁屏密码界面
                return BiometricManager.from(context).canAuthenticate(AUTHENTICATORS) == BiometricManager.BIOMETRIC_SUCCESS;
            } catch (RuntimeException e) {
                return false;
            }
        }

        static void prompt(MainActivity activity) {
            prompt(activity, activity.getString(R.string.lock_title), activity.getString(R.string.lock_subtitle));
        }

        /** 同一个验证界面，标题可以换（页面要的二次确认用它） */
        static void prompt(MainActivity activity, String title, String subtitle) {
            BiometricPrompt.PromptInfo info = new BiometricPrompt.PromptInfo.Builder()
                    .setTitle(title)
                    .setSubtitle(subtitle)
                    .setAllowedAuthenticators(AUTHENTICATORS)
                    .build();
            new BiometricPrompt(activity, ContextCompat.getMainExecutor(activity),
                    new BiometricPrompt.AuthenticationCallback() {
                        @Override
                        public void onAuthenticationSucceeded(BiometricPrompt.AuthenticationResult result) {
                            activity.onAuthResult(true);
                        }

                        @Override
                        public void onAuthenticationError(int errorCode, CharSequence errString) {
                            activity.onAuthResult(false);
                        }
                    })
                    .authenticate(info);
        }
    }

    /* ---------- 到点提醒 ---------- */

    /** 问完通知权限：给了就把这个提醒的闹钟定上，没给就当没开，并告诉页面结果 */
    private void onNotificationPermission(boolean granted) {
        String kind = pendingReminderKind;
        pendingReminderKind = null;
        if (kind == null) return;
        if (granted) ReminderScheduler.schedule(this, kind);
        else ReminderScheduler.setSetting(this, kind, "");
        reportToPage("reminder:" + kind, granted, granted ? "" : "permission");
    }

    /** 原生这边的事情办完了（多半是问完权限之后），把结果告诉页面 */
    private void reportToPage(String action, boolean ok, String reason) {
        WebView view = webView;
        if (view == null || !pageReady) return;
        view.evaluateJavascript("(function(){try{window.__salaryNativeResult&&window.__salaryNativeResult("
                + JSONObject.quote(action) + "," + ok + "," + JSONObject.quote(reason == null ? "" : reason)
                + ")}catch(e){}})()", null);
    }

    private boolean isSystemDarkMode() {
        return (getResources().getConfiguration().uiMode & Configuration.UI_MODE_NIGHT_MASK)
                == Configuration.UI_MODE_NIGHT_YES;
    }

    private static int textZoomFor(float fontScale) {
        return Math.round(100 * Math.min(1.3f, fontScale));
    }

    /* ---------- 启动图：留到网页画出第一帧 ---------- */

    /** Android 12 起：接管系统的启动画面。系统准备撤下它的时候（应用画出了第一帧）会交给这里，不调用 remove 它就一直盖在窗口上 */
    @RequiresApi(Build.VERSION_CODES.S)
    private void holdSplash() {
        getSplashScreen().setOnExitAnimationListener(splash -> {
            splashHold = splash;
            // 网页万一一直没有报"画出来了"（比如脚本中途出错）：过几秒也撤，不能让启动图一直留着
            if (webView != null) webView.postDelayed(() -> { if (splashHold != null) dismissSplash(); }, 6000);
            if (pagePainted) dismissSplash();
        });
    }

    /** 网页画出第一帧了（网页启动后通过 SalaryApp.pagePainted 告诉我们） */
    private void onPagePainted() {
        pagePainted = true;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) dismissSplash();
    }

    /** 撤下启动图：等 WebView 把网页的这一帧真正画到屏幕上，再淡出 */
    @RequiresApi(Build.VERSION_CODES.S)
    private void dismissSplash() {
        final SplashScreenView splash = (SplashScreenView) splashHold;
        final WebView web = webView;
        if (splash == null || web == null) return;
        splashHold = null;
        final Runnable fade = new Runnable() {
            private boolean done = false;
            @Override
            public void run() {
                if (done) return;
                done = true;
                if (splash.getParent() != null) splash.animate().alpha(0f).setDuration(220).withEndAction(splash::remove).start();
            }
        };
        // postVisualStateCallback：调用那一刻的网页状态可以画出来的时候回调（和 WebView 的绘制对上的官方办法）。
        // 它万一不回调，稍等一会儿也淡出
        web.postVisualStateCallback(++visualStateSeq, new WebView.VisualStateCallback() {
            @Override
            public void onComplete(long requestId) { fade.run(); }
        });
        web.postDelayed(fade, 400);
    }

    /** 状态栏 / 导航栏的底色和图标颜色、窗口底色，和页面当前的浅色 / 深色保持一致 */
    private void applySystemBars() {
        int bg = ContextCompat.getColor(this, uiDark ? R.color.app_background_dark : R.color.app_background);
        Window window = getWindow();
        View decor = window.getDecorView();
        int flags = uiDark ? 0 : View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR;
        if (!uiDark && Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            flags |= View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR;
        }
        // 网页铺到屏幕边：状态栏透明，透出来的是页面自己的渐变——原来状态栏是一块纯色，和页面顶上的渐变对不上，有一道接缝。
        // Android 15 起系统本来就强制这样铺。系统栏的留白由 setupWindowInsets 交给页面处理
        flags |= View.SYSTEM_UI_FLAG_LAYOUT_STABLE | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) flags |= View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION;
        decor.setSystemUiVisibility(flags);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            // Android 11 起用这个设置状态栏 / 导航栏图标的颜色（上面的旧写法在新的系统上不一定生效）
            WindowInsetsController controller = window.getInsetsController();
            if (controller != null) {
                int all = WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS
                        | WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS;
                controller.setSystemBarsAppearance(uiDark ? 0 : all, all);
            }
        }
        // Android 15 起系统栏是透明的（内容铺到屏幕边），下面两个设置不再生效，就不再调用：
        // 运行时调用会让系统重新分发系统栏的边距，嵌在里面的网页视图可能跟着重排一下
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.VANILLA_ICE_CREAM) {
            if (window.getStatusBarColor() != Color.TRANSPARENT) window.setStatusBarColor(Color.TRANSPARENT);
            // Android 10 起导航栏透明，页面自己的背景一直铺到屏幕底边；
            // 之前的系统导航栏还是一块不透明的纯色（透明的话浅色的导航键出不来），和窗口底色一致
            int nav = Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q ? Color.TRANSPARENT : bg;
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && window.getNavigationBarColor() != nav) window.setNavigationBarColor(nav);
        }
        // 页面画出来之前（以及页面透明的地方）露出来的是窗口底色
        window.setBackgroundDrawable(new ColorDrawable(bg));
    }

    /**
     * 系统栏的留白。网页铺到屏幕边，状态栏 / 导航栏的区域由页面自己让开：这里量好了告诉页面
     * （Bridge.getInsets；之后变了再调页面上的 __salaryInsets）。键盘弹出时把网页的底边抬到键盘上面
     */
    private void setupWindowInsets() {
        View root = findViewById(R.id.mainRoot);
        ViewCompat.setOnApplyWindowInsetsListener(root, (v, insets) -> {
            Insets bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() | WindowInsetsCompat.Type.displayCutout());
            Insets ime = insets.getInsets(WindowInsetsCompat.Type.ime());
            int padBottom = 0;
            int bottom = bars.bottom;
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
                // Android 10 之前导航栏是不透明的纯色：内容只让导航栏（和以前一样），页面不用留这个地方
                padBottom = bottom;
                bottom = 0;
            } else if (ime.bottom > bars.bottom) {
                // 键盘露出来了：网页的底边抬到键盘上面，页面就不必再给导航栏留地方
                padBottom = ime.bottom;
                bottom = 0;
            }
            v.setPadding(bars.left, 0, bars.right, padBottom);
            boolean changed = lastInsets[0] != bars.top || lastInsets[1] != bars.left
                    || lastInsets[2] != bars.right || lastInsets[3] != bottom;
            lastInsets[0] = bars.top;
            lastInsets[1] = bars.left;
            lastInsets[2] = bars.right;
            lastInsets[3] = bottom;
            if (changed && webView != null) {
                webView.evaluateJavascript("window.__salaryInsets&&window.__salaryInsets("
                        + bars.top + "," + bars.left + "," + bars.right + "," + bottom + ")", null);
            }
            // 键盘弹出 / 收起也告诉页面：标签栏让开，页面底部不再给标签栏留地方（Android 11 起边距里才带键盘；
            // 更早的系统页面自己按"输入框聚焦着、窗口矮了一截"判断）
            boolean shown = ime.bottom > bars.bottom;
            if (shown != imeVisible) {
                imeVisible = shown;
                if (webView != null) {
                    webView.evaluateJavascript("window.__salaryKeyboard&&window.__salaryKeyboard(" + shown + ")", null);
                }
            }
            return insets;
        });
    }

    /** 网页通过 window.SalaryApp 调用的方法。除注明外都在 WebView 的后台线程里执行 */
    private final class Bridge {
        @JavascriptInterface
        public int getVersionCode() {
            return BuildConfig.VERSION_CODE;
        }

        @JavascriptInterface
        public String getVersionName() {
            return BuildConfig.VERSION_NAME;
        }

        /** 把一段文本存成文件。返回存到了哪里，失败返回 null */
        @JavascriptInterface
        public String saveFile(String name, String mimeType, String base64) {
            return saveToDownloads(name, mimeType, base64, false, null);
        }

        /** 自动备份：每次都是同一个文件，覆盖上一次的那份（下载文件夹里不会越攒越多） */
        @JavascriptInterface
        public String saveAutoBackup(String name, String mimeType, String base64) {
            SharedPreferences ui = getSharedPreferences(PREFS_UI, MODE_PRIVATE);
            String knownUri = ui.getString(KEY_AUTO_BACKUP_URI, null);
            // 记着的那条不是这个名字（1.9.x 留下的明文 json 记录、或者换过文件名）：不复用，新建一条
            String knownName = downloadItemName(knownUri);
            if (knownUri != null && !name.equals(safeFileName(knownName == null ? "" : knownName))) knownUri = null;
            String where = saveToDownloads(name, mimeType, base64, true, knownUri);
            // 没存成就不记：下次还是重新建一条，免得记成一个别的文件
            if (where != null && lastSavedUri != null) ui.edit().putString(KEY_AUTO_BACKUP_URI, lastSavedUri).apply();
            return where;
        }

        /** 页面当前的浅色 / 深色，以及用户选的外观（auto / light / dark）：窗口底色、状态栏跟着变，并记下来给下次冷启动用 */
        @JavascriptInterface
        public void setUiTheme(boolean dark, String mode) {
            getSharedPreferences(PREFS_UI, MODE_PRIVATE).edit()
                    .putString(KEY_THEME_MODE, mode == null ? "auto" : mode).apply();
            runOnUiThread(() -> {
                if (uiDark == dark) return;
                uiDark = dark;
                applySystemBars();
            });
        }

        /** 网页已经画出第一帧带内容的画面：可以撤下启动图了 */
        @JavascriptInterface
        public void pagePainted() {
            runOnUiThread(MainActivity.this::onPagePainted);
        }

        /** 系统此刻是不是深色模式。页面用它判断"跟随系统"时该用哪种外观 */
        @JavascriptInterface
        public boolean isSystemDarkMode() {
            return MainActivity.this.isSystemDarkMode();
        }

        @JavascriptInterface
        public boolean isAppLockEnabled() {
            return getSharedPreferences(PREFS_SECURITY, MODE_PRIVATE).getBoolean(KEY_APP_LOCK, false);
        }

        /** 开关应用锁。这台设备既没有指纹也没有锁屏密码时开不了，返回 false。开着的时候马上让用户验证一次 */
        @JavascriptInterface
        public boolean setAppLock(boolean enabled) {
            if (enabled && !canLock()) return false;
            getSharedPreferences(PREFS_SECURITY, MODE_PRIVATE).edit().putBoolean(KEY_APP_LOCK, enabled).commit();
            runOnUiThread(() -> {
                lockEnabled = enabled;
                if (enabled) lockNow(); else unlock();
            });
            return true;
        }

        /** 系统栏让页面让开多少（像素）："上,左,右,下"。页面除以 devicePixelRatio 换成 CSS 像素 */
        @JavascriptInterface
        public String getInsets() {
            return lastInsets[0] + "," + lastInsets[1] + "," + lastInsets[2] + "," + lastInsets[3];
        }

        /**
         * 页面此刻有没有要接手返回键的东西（打开的下拉 / 弹层）。有就把返回键交给页面（页面上的 SalaryAppBack），
         * 没有就按默认的回到桌面。页面在下拉 / 弹层开关的时候调用
         */
        @JavascriptInterface
        public void setBackIntercept(boolean on) {
            runOnUiThread(() -> {
                if (backIntercept != null) backIntercept.setEnabled(on);
            });
        }

        /** 两个到点提醒的现状（JSON，见 ReminderScheduler.stateJson） */
        @JavascriptInterface
        public String getReminders() {
            return ReminderScheduler.stateJson(MainActivity.this);
        }

        /**
         * 到点通知的开关。hour / minute 是提醒时间，day 是发薪日（每天的提醒传 0）。
         * 返回 "done"（已经办好）、"pending"（正在问通知权限，结果稍后由页面上的 __salaryNativeResult 接收）或 "error"
         */
        @JavascriptInterface
        public String setReminder(String kind, boolean enabled, int hour, int minute, int day) {
            boolean daily = ReminderScheduler.KIND_DAILY.equals(kind);
            if (!daily && !ReminderScheduler.KIND_PAYDAY.equals(kind)) return "error";
            if (enabled && (hour < 0 || hour > 23 || minute < 0 || minute > 59 || (!daily && (day < 1 || day > 31)))) {
                return "error";
            }
            Context context = MainActivity.this;
            ReminderScheduler.setSetting(context, kind,
                    enabled ? ReminderScheduler.formatSetting(hour, minute, daily ? 0 : day) : "");
            if (!enabled) {
                ReminderScheduler.cancel(context, kind);
                return "done";
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU
                    && ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS)
                    != PackageManager.PERMISSION_GRANTED) {
                pendingReminderKind = kind;
                runOnUiThread(() -> {
                    try {
                        leavingInternally(false);
                        notificationPermission.launch(Manifest.permission.POST_NOTIFICATIONS);
                    } catch (Exception e) {
                        pendingReminderKind = null;
                        internalLaunch = false;
                    }
                });
                return "pending";
            }
            ReminderScheduler.schedule(context, kind);
            return "done";
        }

        /** 打开系统里本应用的通知设置（用户把通知关了的时候，页面上的提示条可以带用户过去） */
        @JavascriptInterface
        public void openAppSettings() {
            runOnUiThread(() -> {
                leavingInternally(false);
                try {
                    Intent intent = Build.VERSION.SDK_INT >= Build.VERSION_CODES.O
                            ? new Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_APP_PACKAGE, getPackageName())
                            : new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:" + getPackageName()));
                    startActivity(intent);
                } catch (Exception e) {
                    try {
                        startActivity(new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:" + getPackageName())));
                    } catch (Exception ignored) {
                        internalLaunch = false;
                        // 连应用详情页也打不开（个别系统）
                    }
                }
            });
        }

        /** 更新的现状（JSON：state / version / downloaded / total / percent / publicPath / error / url，见 updateStateJson）。
         *  每次都先看一眼本地：新版本已经装上了就清掉残留的安装包，有下好没装的就是 ready（页面启动、回到前台、
         *  打开"显示与外观"、点"检查更新"时都会来问） */
        @JavascriptInterface
        public String getUpdateState() {
            refreshUpdateState();
            return updateStateJson();
        }

        /** 下载（或者从断点接着下）发行版里的新安装包。本地已经有下好、校验过的新版安装包而又没要求重来（force）时什么都不做：
         *  那一份是留着随时一键安装的，绝不删掉重下 */
        @JavascriptInterface
        public void downloadUpdate(String url, String version, boolean force) {
            if (url == null || !url.startsWith(RELEASE_DOWNLOAD_PREFIX)) return;
            runOnUiThread(() -> beginUpdateDownload(url, version, force));
        }

        /** 不下了：下了一半的留着，下次从断点接着下 */
        @JavascriptInterface
        public void cancelUpdateDownload() {
            runOnUiThread(MainActivity.this::cancelUpdateDownload);
        }

        /** 装本地那份下好的新版本（调起系统安装器；第一次会先去系统设置里允许"安装未知应用"） */
        @JavascriptInterface
        public void installUpdate() {
            runOnUiThread(MainActivity.this::installUpdate);
        }

        /** 在系统浏览器里打开一个发行版页面（发行版没有附带安装包时，让用户去页面上下载） */
        @JavascriptInterface
        public void openUrl(String url) {
            if (url == null || !url.startsWith(RELEASE_PAGE_PREFIX)) return;
            runOnUiThread(() -> {
                try {
                    leavingInternally(false);
                    startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(url)));
                } catch (Exception e) {
                    internalLaunch = false;
                    // 没有浏览器
                }
            });
        }

        /**
         * 触感反馈（不需要任何权限）：拖动跨过一项、滚轮滚过一格用 tick；越过"再过去就生效"的阈值用 confirm。
         * 系统里关了触感反馈就没有（performHapticFeedback 默认遵守系统设置）。同一个刻度不会连着振——页面那边只在
         * 下标 / 阈值真的变了时才调。 JavaScript 线程上不能碰 View，转到界面线程
         */
        @JavascriptInterface
        public void haptic(String kind) {
            final int feedback = "confirm".equals(kind) ? HapticFeedbackConstants.CONTEXT_CLICK : HapticFeedbackConstants.CLOCK_TICK;
            runOnUiThread(() -> {
                if (webView != null) webView.performHapticFeedback(feedback);
            });
        }

        /* ---------- 1.10.0：敏感操作的二次确认、加密备份的密钥 ---------- */

        /**
         * 让用户验证一下（指纹 / 面容 / 锁屏密码）再继续，用于导出明文表格、改备份密码这类操作。
         * 返回 "pending"（验证界面已经弹出，结果稍后由页面上的 __salaryNativeResult 以 "device:" + id 收）、
         * "unavailable"（这台设备既没有指纹也没有锁屏密码，页面改用别的方式验证）或 "error"
         */
        @JavascriptInterface
        public String confirmDevice(String id, String title, String subtitle) {
            if (id == null || !id.matches("[A-Za-z0-9_-]{1,40}") || title == null || subtitle == null) return "error";
            if (!canLock()) return "unavailable";
            final String action = "device:" + id;
            final String t = title.length() > 60 ? title.substring(0, 60) : title;
            final String s = subtitle.length() > 120 ? subtitle.substring(0, 120) : subtitle;
            runOnUiThread(() -> {
                if (isFinishing()) { reportToPage(action, false, "error"); return; }
                if (authInFlight || confirmAction != null) { reportToPage(action, false, "busy"); return; }   // 已经有一个验证界面开着
                authInFlight = true;
                confirmAction = action;
                if (BiometricUnlock.available(MainActivity.this)) {
                    try {
                        BiometricUnlock.prompt(MainActivity.this, t, s);       // 和应用锁同一个验证界面，结果走 onAuthResult
                        return;
                    } catch (RuntimeException e) {
                        // 系统的验证界面没弹出来：退到锁屏密码的界面
                    }
                }
                KeyguardManager keyguard = (KeyguardManager) getSystemService(Context.KEYGUARD_SERVICE);
                Intent intent = keyguard != null && keyguard.isDeviceSecure()
                        ? keyguard.createConfirmDeviceCredentialIntent(t, s) : null;
                if (intent == null) { authInFlight = false; confirmAction = null; reportToPage(action, false, "unavailable"); return; }
                leavingInternally(true);                                   // 回来不算离开过：开着应用锁也不用再验一遍，结果由回调交给页面
                try {
                    credentialLauncher.launch(intent);
                } catch (Exception e) {
                    internalLaunch = false;
                    launchIsAuth = false;
                    authInFlight = false;
                    confirmAction = null;
                    reportToPage(action, false, "error");
                }
            });
            return "pending";
        }

        /** 备份加密密码设了没有：JSON { set, salt, iter }（不带密钥本身） */
        @JavascriptInterface
        public String getBackupKeyInfo() {
            SharedPreferences prefs = getSharedPreferences(PREFS_BACKUP, MODE_PRIVATE);
            JSONObject o = new JSONObject();
            try {
                o.put("set", prefs.contains(KEY_BACKUP_WRAPPED));
                o.put("salt", prefs.getString(KEY_BACKUP_SALT, ""));
                o.put("iter", prefs.getInt(KEY_BACKUP_ITER, 0));
            } catch (JSONException ignored) {
            }
            return o.toString();
        }

        /** 存备份密钥（页面用备份密码派生出来的 32 字节，base64）：用系统密钥库里不可导出的主密钥封起来再存 */
        @JavascriptInterface
        public boolean setBackupKey(String saltB64, int iterations, String keyB64) {
            if (saltB64 == null || keyB64 == null || iterations < 1000 || iterations > 10000000) return false;
            try {
                byte[] key = Base64.decode(keyB64, Base64.NO_WRAP);
                if (key.length != 32) return false;
                SecretKey kek = wrapKey(true);
                return getSharedPreferences(PREFS_BACKUP, MODE_PRIVATE).edit()
                        .putString(KEY_BACKUP_SALT, saltB64)
                        .putInt(KEY_BACKUP_ITER, iterations)
                        .putString(KEY_BACKUP_WRAPPED, seal(kek, key))
                        .commit();
            } catch (Exception e) {
                return false;
            }
        }

        /** 取回备份密钥（base64）；没设过、或者解不开（系统恢复过、密钥库里的主密钥没了）返回 null。
         *  只给页面在内存里临时用一下（加密一份备份），页面不存它 */
        @JavascriptInterface
        public String unwrapBackupKey() {
            try {
                String sealed = getSharedPreferences(PREFS_BACKUP, MODE_PRIVATE).getString(KEY_BACKUP_WRAPPED, null);
                if (sealed == null) return null;
                SecretKey kek = wrapKey(false);
                if (kek == null) return null;
                return Base64.encodeToString(unseal(kek, sealed), Base64.NO_WRAP);
            } catch (Exception e) {
                return null;
            }
        }

        /** 清掉备份密钥（用户清除了备份密码）。主密钥留着，下次设密码接着用 */
        @JavascriptInterface
        public boolean clearBackupKey() {
            return getSharedPreferences(PREFS_BACKUP, MODE_PRIVATE).edit().clear().commit();
        }
    }

    /**
     * 把一段 base64 的内容存到"下载 / 资产分配"。
     * overwrite 为 true 时（自动备份）：knownUri 是上次那条记录，还在就原样写回去；没有或写不进就新建一条。
     * 返回存到了哪里，失败返回 null。存成功的话 lastSavedUri 是这次写到的那条记录（只在自动备份里用）
     */
    private String saveToDownloads(String name, String mimeType, String base64, boolean overwrite, String knownUri) {
        lastSavedUri = null;
        if (base64 == null) return null;
        String safeName = safeFileName(name);
        byte[] bytes;
        try {
            bytes = Base64.decode(base64, Base64.DEFAULT);
        } catch (IllegalArgumentException e) {
            return null;
        }
        String folder = getString(R.string.app_name);
        Uri inserted = null;                 // 这次新建的记录（写失败了要删掉）
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                // Android 10 起通过 MediaStore 写入公共的"下载"文件夹，不需要存储权限
                Uri uri = overwrite ? reuseDownloadItem(knownUri, bytes) : null;
                if (uri == null) {
                    ContentValues values = new ContentValues();
                    values.put(MediaStore.MediaColumns.DISPLAY_NAME, safeName);
                    values.put(MediaStore.MediaColumns.MIME_TYPE, mimeType);
                    values.put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/" + folder);
                    values.put(MediaStore.MediaColumns.IS_PENDING, 1);
                    inserted = getContentResolver().insert(
                            MediaStore.Downloads.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY), values);
                    if (inserted == null) return null;
                    writeAll(inserted, bytes);
                    values.clear();
                    values.put(MediaStore.MediaColumns.IS_PENDING, 0);
                    getContentResolver().update(inserted, values, null, null);
                    uri = inserted;
                }
                lastSavedUri = uri.toString();
                return Environment.DIRECTORY_DOWNLOADS + "/" + folder + "/" + safeName;
            }
            // 更老的系统没有免权限写公共目录的办法：存到应用自己的目录里（同名文件直接覆盖）
            File dir = getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS);
            if (dir == null) dir = getFilesDir();
            File target = new File(dir, safeName);
            try (OutputStream out = new FileOutputStream(target)) {
                out.write(bytes);
            }
            return target.getAbsolutePath();
        } catch (Exception e) {
            // 新建了记录却没写完：把这条还没公开的记录删掉，不留一个空文件
            if (inserted != null) {
                try {
                    getContentResolver().delete(inserted, null, null);
                } catch (Exception ignored) {
                    // 删不掉也无妨：没写完的记录本来就不会显示出来
                }
            }
            return null;
        }
    }

    private void writeAll(Uri uri, byte[] bytes) throws Exception {
        // "wt"：从头写并截掉原来的内容（覆盖旧备份时不会留下尾巴）
        try (OutputStream out = getContentResolver().openOutputStream(uri, "wt")) {
            if (out == null) throw new IllegalStateException("no stream");
            out.write(bytes);
        }
    }

    /** 自动备份：上次那个文件还在的话，直接写回去。不在了（或这条记录不再归我们）返回 null，调用方新建一条 */
    private Uri reuseDownloadItem(String knownUri, byte[] bytes) {
        if (knownUri == null || knownUri.isEmpty()) return null;
        try {
            Uri uri = Uri.parse(knownUri);
            writeAll(uri, bytes);
            ContentValues values = new ContentValues();
            values.put(MediaStore.MediaColumns.IS_PENDING, 0);
            getContentResolver().update(uri, values, null, null);
            return uri;
        } catch (Exception e) {
            return null;
        }
    }

    private static String safeFileName(String name) {
        String cleaned = name == null ? "" : name.replaceAll("[\\\\/:*?\"<>|\\p{Cntrl}]", "_").trim();
        if (cleaned.isEmpty() || ".".equals(cleaned) || "..".equals(cleaned)) cleaned = "download";
        return cleaned.length() > 120 ? cleaned.substring(cleaned.length() - 120) : cleaned;
    }

    /** "下载"里那条记录此刻的文件名（Android 10 之前没有记录、记录已经不在了都返回 null） */
    private String downloadItemName(String uriString) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q || uriString == null || uriString.isEmpty()) return null;
        try (Cursor c = getContentResolver().query(Uri.parse(uriString),
                new String[]{ MediaStore.MediaColumns.DISPLAY_NAME }, null, null, null)) {
            return c != null && c.moveToFirst() ? c.getString(0) : null;
        } catch (Exception e) {
            return null;
        }
    }

    /**
     * 1.9.x 及之前的自动备份是明文 json。升级后跑一次把那一份删掉：偏好里记住的那条记录就是它（自动备份一直是写回同一条），删掉并忘掉——
     * 下一份自动备份是 .sbook，要新建一条；再按文件名兜底找一遍；Android 10 之前文件在应用自己的目录里。
     * 做完记一笔，之后的启动不再碰记住的记录（不然每次启动后第一份 .sbook 自动备份都会新建一条，越攒越多）
     */
    private void cleanupLegacyPlaintextBackup() {
        SharedPreferences ui = getSharedPreferences(PREFS_UI, MODE_PRIVATE);
        if (ui.getBoolean(KEY_LEGACY_CLEANUP_DONE, false)) return;
        String known = ui.getString(KEY_AUTO_BACKUP_URI, null);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ContentResolver cr = getContentResolver();
            if (LEGACY_AUTO_BACKUP.equals(downloadItemName(known))) {
                try { cr.delete(Uri.parse(known), null, null); } catch (Exception ignored) { /* 删不掉也无妨，下面按名字再找 */ }
                ui.edit().remove(KEY_AUTO_BACKUP_URI).apply();
            }
            String folder = Environment.DIRECTORY_DOWNLOADS + "/" + getString(R.string.app_name);
            try (Cursor c = cr.query(MediaStore.Downloads.EXTERNAL_CONTENT_URI,
                    new String[]{ MediaStore.MediaColumns._ID, MediaStore.MediaColumns.RELATIVE_PATH },
                    MediaStore.MediaColumns.DISPLAY_NAME + " = ?", new String[]{ LEGACY_AUTO_BACKUP }, null)) {
                while (c != null && c.moveToNext()) {
                    String relative = c.getString(1);
                    if (!folder.equals(relative) && !(folder + "/").equals(relative)) continue;   // 同名但不在我们的文件夹里：不是我们的
                    try { cr.delete(ContentUris.withAppendedId(MediaStore.Downloads.EXTERNAL_CONTENT_URI, c.getLong(0)), null, null); } catch (Exception ignored) { /* 别的应用建的记录删不掉 */ }
                }
            } catch (Exception ignored) {
                // 个别系统查不了"下载"：至少上面记住的那条已经删了
            }
        }
        File dir = getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS);
        if (dir == null) dir = getFilesDir();
        File legacy = new File(dir, LEGACY_AUTO_BACKUP);
        if (legacy.isFile()) legacy.delete();
        ui.edit().putBoolean(KEY_LEGACY_CLEANUP_DONE, true).apply();
    }

    /* ---------- 备份密钥的封装：系统密钥库（AndroidKeyStore）里一把不可导出的 AES-256 主密钥，GCM 封装备份密钥 ---------- */

    /** 主密钥；还没有且 create 为 true 时生成一把 */
    private SecretKey wrapKey(boolean create) throws Exception {
        KeyStore ks = KeyStore.getInstance("AndroidKeyStore");
        ks.load(null);
        SecretKey key = (SecretKey) ks.getKey(KEYSTORE_ALIAS, null);
        if (key == null && create) {
            KeyGenerator generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore");
            generator.init(new KeyGenParameterSpec.Builder(KEYSTORE_ALIAS,
                    KeyProperties.PURPOSE_ENCRYPT | KeyProperties.PURPOSE_DECRYPT)
                    .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                    .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                    .setKeySize(256)
                    .setRandomizedEncryptionRequired(true)
                    .build());
            key = generator.generateKey();
        }
        return key;
    }

    /** 封装：输出 iv（12 字节）‖ 密文 + 16 字节 tag，base64 */
    private static String seal(SecretKey kek, byte[] plain) throws Exception {
        Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(Cipher.ENCRYPT_MODE, kek);                 // 每次封一枚随机的 iv（下面 getIV 取出来）
        byte[] iv = cipher.getIV(), ct = cipher.doFinal(plain);   // 系统密钥库的 GCM 要一口气 doFinal
        return Base64.encodeToString(ByteBuffer.allocate(iv.length + ct.length).put(iv).put(ct).array(), Base64.NO_WRAP);
    }

    private static byte[] unseal(SecretKey kek, String sealed) throws Exception {
        byte[] all = Base64.decode(sealed, Base64.NO_WRAP);
        if (all.length < 12 + 16) throw new IllegalStateException("short");
        Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(Cipher.DECRYPT_MODE, kek, new GCMParameterSpec(128, all, 0, 12));
        return cipher.doFinal(all, 12, all.length - 12);       // tag 对不上（主密钥换了、内容被改过）在这里抛 AEADBadTagException
    }

    /* ---------- 应用内更新：原生自己流式下载 ----------
       原来是交给系统的 DownloadManager：国内连 GitHub 慢，切到后台 / 锁屏容易被挂起；在后台下完了，Android 10+ 又不让后台应用
       拉起安装器，回到应用里毫无反应（下载记录还只存在内存里）；三星的"自动拦截程序"拦下安装器之后再去点"立即更新"，
       还会把刚下好的包删掉重下。现在由这里用一个后台线程直接下（HttpURLConnection，跟住 GitHub 发行版到对象存储的 302），
       支持断点续传，进度实时推给页面；下完先校验（是本应用的包、版本号要比现在装着的新）才改名成正式的安装包，
       这一份一直留着随时一键安装，另外往公开的"下载 / 资产分配"存一份，被安全功能拦下时用户自己也能找到它 */

    private File updateApkFile() { return new File(getFilesDir(), UPDATE_DIR + "/" + UPDATE_APK); }
    private File updatePartFile() { return new File(getFilesDir(), UPDATE_DIR + "/" + UPDATE_PART); }
    private SharedPreferences updatePrefs() { return getSharedPreferences(PREFS_UPDATE, MODE_PRIVATE); }

    /** 安装包所在的子目录（FileProvider 只开放它）。建不出来返回 false */
    private boolean ensureUpdateDir() {
        File dir = updateApkFile().getParentFile();
        return dir == null || dir.isDirectory() || dir.mkdirs();
    }

    /** 读一个安装包文件的信息（不安装）。坏包、半截包系统解析不了：返回 null */
    @SuppressWarnings("deprecation")
    private PackageInfo readArchive(String path) {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                return getPackageManager().getPackageArchiveInfo(path, PackageManager.PackageInfoFlags.of(0));
            }
            return getPackageManager().getPackageArchiveInfo(path, 0);
        } catch (Exception e) {
            return null;
        }
    }

    @SuppressWarnings("deprecation")
    private static long versionCodeOf(PackageInfo info) {
        return Build.VERSION.SDK_INT >= Build.VERSION_CODES.P ? info.getLongVersionCode() : info.versionCode;
    }

    /** 这个包是不是本应用的、而且比现在装着的版本新（防坏包 / 半截包 / 旧包） */
    private boolean isNewerApk(PackageInfo info) {
        return info != null && getPackageName().equals(info.packageName) && versionCodeOf(info) > BuildConfig.VERSION_CODE;
    }

    /** 看一眼本地：新版本已经装上了就把残留的安装包清掉；有下好没装的就是 ready；有下了一半的就是 paused。
     *  正在下载时什么都不改（状态由下载线程说了算）；刚失败的留着失败的原因，不清成 paused */
    private void refreshUpdateState() {
        synchronized (updateLock) {
            if (STATE_DOWNLOADING.equals(updateState) || STATE_FAILED.equals(updateState)) return;
            SharedPreferences prefs = updatePrefs();
            File apk = updateApkFile(), part = updatePartFile();
            PackageInfo info = apk.isFile() ? readArchive(apk.getPath()) : null;
            if (apk.isFile() && !isNewerApk(info)) {                    // 新版本已经装上了（或者包坏了）：残留的清掉
                clearUpdateFiles(prefs);
                return;
            }
            if (apk.isFile()) {                                          // 下好校验过、还没装：随时可以一键安装
                updateState = STATE_READY;
                updateVersion = info.versionName == null ? prefs.getString(KEY_UPDATE_VERSION, "") : info.versionName;
                updateUrl = prefs.getString(KEY_UPDATE_URL, null);
                updatePublicPath = prefs.getString(KEY_UPDATE_PUBLIC, null);
                updateDownloaded = updateTotal = apk.length();
                return;
            }
            if (part.isFile() && part.length() > 0 && prefs.getString(KEY_UPDATE_URL, null) != null) {   // 上次下了一半：能接着下
                updateState = STATE_PAUSED;
                updateVersion = prefs.getString(KEY_UPDATE_VERSION, null);
                updateUrl = prefs.getString(KEY_UPDATE_URL, null);
                updatePublicPath = null;
                updateDownloaded = part.length();
                updateTotal = prefs.getLong(KEY_UPDATE_TOTAL, 0);
                return;
            }
            clearUpdateFiles(prefs);                                     // 什么都没有（.part 没有对应的地址，是过期的）
        }
    }

    /** 安装包、没下完的那一段、记着的地址全部清掉，回到 none（调用方拿着 updateLock） */
    private void clearUpdateFiles(SharedPreferences prefs) {
        updateApkFile().delete();
        updatePartFile().delete();
        prefs.edit().clear().apply();
        updateState = STATE_NONE;
        updateUrl = updateVersion = updateError = updatePublicPath = null;
        updateDownloaded = updateTotal = 0;
    }

    /** 开始下载（界面线程）。force：不要本地那份了，重新下载 */
    private void beginUpdateDownload(String url, String version, boolean force) {
        synchronized (updateLock) {
            if (STATE_DOWNLOADING.equals(updateState) && url.equals(updateUrl)) return;   // 已经在下这一个了
            SharedPreferences prefs = updatePrefs();
            if (!force) {
                File apk = updateApkFile();
                if (apk.isFile() && isNewerApk(readArchive(apk.getPath()))) {            // 本地已经有下好的新版安装包：绝不重下
                    updateState = STATE_NONE;
                    refreshUpdateState();                                              // 按"下好没装"重算一遍（synchronized 可以重入）
                    pushUpdateState();
                    return;
                }
            }
            stopUpdateThread();                                                        // 正在下别的版本：先停
            if (force) clearUpdateFiles(prefs);                                        // 用户要求重来：本地那份不要了
            File part = updatePartFile();
            if (part.isFile() && !url.equals(prefs.getString(KEY_UPDATE_URL, null))) {   // 下了一半的是别的地址的：不要了
                part.delete();
                prefs.edit().remove(KEY_UPDATE_TOTAL).apply();
            }
            updateState = STATE_DOWNLOADING;
            updateUrl = url;
            updateVersion = version;
            updateError = null;
            updatePublicPath = null;
            updateDownloaded = part.isFile() ? part.length() : 0;
            updateTotal = prefs.getLong(KEY_UPDATE_TOTAL, 0);
            updateCancelRequested = false;
            final int gen = ++updateGeneration;
            updateThread = new Thread(() -> updateDownloadLoop(url, version, gen), "salary-update");
            updateThread.start();
        }
        pushUpdateState();
    }

    /** 停掉正在跑的下载线程（调用方拿着 updateLock）：它读不到数据就自己发现过期了、不再改状态 */
    private void stopUpdateThread() {
        updateGeneration++;
        updateCancelRequested = true;
        HttpURLConnection conn = updateConnection;
        updateConnection = null;
        if (conn != null) {
            try {
                conn.disconnect();
            } catch (Exception ignored) {
                // 早就断开了
            }
        }
    }

    /** 不下了（界面线程）：线程停掉，下了一半的留着，状态是 paused */
    private void cancelUpdateDownload() {
        synchronized (updateLock) {
            if (!STATE_DOWNLOADING.equals(updateState)) return;
            stopUpdateThread();
            updateState = STATE_PAUSED;
            File part = updatePartFile();
            updateDownloaded = part.isFile() ? part.length() : 0;
        }
        pushUpdateState();
    }

    /** 调起系统安装器装本地那份下好的新版本（界面线程） */
    private void installUpdate() {
        File apk = updateApkFile();
        if (!apk.isFile() || isFinishing()) return;
        Uri uri;
        try {
            uri = FileProvider.getUriForFile(this, getPackageName() + ".fileprovider", apk);
        } catch (Exception e) {
            return;                                     // file_paths.xml 没开放这个目录
        }
        installApk(uri);
    }

    /** 下好了（界面线程）。这一刻应用正在前台、没锁着，就顺手调起一次安装器；在后台 / 锁屏时不强拉——Android 10+ 会把
     *  后台应用拉起安装器的请求直接吞掉——回到前台时页面会把"已下载完成，立即安装"醒目地摆出来 */
    private void onUpdateReady() {
        if (!resumed || locked || isFinishing()) return;
        installUpdate();
    }

    /** 下载线程：从 url 下（或者接着）写到 .part，下完校验、改名、存公开的一份；状态变了推给页面 */
    private void updateDownloadLoop(String url, String version, final int gen) {
        SharedPreferences prefs = updatePrefs();
        File part = updatePartFile();
        HttpURLConnection conn = null;
        String outcome = STATE_FAILED, error = null;
        try {
            if (!ensureUpdateDir()) throw new IOException("mkdir");
            long have = 0;
            if (part.isFile() && url.equals(prefs.getString(KEY_UPDATE_URL, null))) have = part.length();   // 上次下了一半的同一个地址：接着下
            else {
                part.delete();
                prefs.edit().remove(KEY_UPDATE_TOTAL).apply();
            }
            // 记下这一段是哪个地址、哪个版本的：断了（锁屏、断网、进程被杀）之后回来才接得上
            prefs.edit().putString(KEY_UPDATE_URL, url).putString(KEY_UPDATE_VERSION, version).apply();

            conn = openUpdateConnection(url, have > 0 ? "bytes=" + have + "-" : null);
            if (!adoptConnection(conn, gen)) throw new IOException("cancelled");
            int code = conn.getResponseCode();
            boolean append = code == 206 && have > 0;                   // 206：接着写；200：服务器不支持续传（或者文件换了），从头写
            if (!append && code == 416 && have > 0) {                   // 已有的那一段对不上（文件换了、或者其实已经下完）：删掉从头来
                conn.disconnect();
                part.delete();
                have = 0;
                conn = openUpdateConnection(url, null);
                if (!adoptConnection(conn, gen)) throw new IOException("cancelled");
                code = conn.getResponseCode();
            }
            if (!append && code != 200) throw new IOException("HTTP " + code);
            long length = Math.max(0, conn.getContentLengthLong());
            long total = append ? contentRangeTotal(conn.getHeaderField("Content-Range"), have + length) : length;
            prefs.edit().putLong(KEY_UPDATE_TOTAL, total).apply();
            synchronized (updateLock) {
                if (gen == updateGeneration) {
                    updateDownloaded = append ? have : 0;
                    updateTotal = total;
                }
            }
            publishUpdateProgress(true);
            try (InputStream in = conn.getInputStream(); OutputStream out = new FileOutputStream(part, append)) {
                byte[] buffer = new byte[64 * 1024];
                int n;
                while ((n = in.read(buffer)) > 0) {
                    out.write(buffer, 0, n);
                    have += n;
                    synchronized (updateLock) {
                        if (gen == updateGeneration) updateDownloaded = have;
                    }
                    publishUpdateProgress(false);
                    if (gen != updateGeneration || updateCancelRequested) break;
                }
            }
            if (gen != updateGeneration) return;                        // 过期了：状态已经由停它的那一方改好
            if (updateCancelRequested) {
                outcome = STATE_PAUSED;
            } else {
                error = finishUpdateDownload(part, url, version);
                outcome = error == null ? STATE_READY : STATE_FAILED;
            }
        } catch (Exception e) {
            outcome = (gen != updateGeneration || updateCancelRequested) ? STATE_PAUSED : STATE_FAILED;
            error = STATE_FAILED.equals(outcome) ? describeUpdateError(e) : null;
        } finally {
            try {
                conn.disconnect();
            } catch (Exception ignored) {
                // 没连上
            }
            synchronized (updateLock) {
                if (gen == updateGeneration) {
                    updateConnection = null;
                    updateThread = null;
                    updateState = outcome;
                    updateError = error;
                }
            }
        }
        final boolean ready = STATE_READY.equals(outcome);
        runOnUiThread(() -> {
            pushUpdateState();
            if (ready) onUpdateReady();
        });
    }

    /** 下载线程记下自己当前的连接（取消的时候要断开它）；发现自己已经过期就把它断开、返回 false */
    private boolean adoptConnection(HttpURLConnection conn, int gen) {
        synchronized (updateLock) {
            if (gen != updateGeneration) {
                conn.disconnect();
                return false;
            }
            updateConnection = conn;
            return true;
        }
    }

    /** 打开下载连接：自己跟重定向（GitHub 发行版的地址会 302 到对象存储上），每一跳都带着续传的 Range；
     *  15 秒连不上、20 秒读不到数据算超时 */
    private HttpURLConnection openUpdateConnection(String address, String range) throws IOException {
        String current = address;
        for (int hop = 0; hop < 6; hop++) {
            URL url = new URL(current);
            if (!"https".equals(url.getProtocol())) throw new IOException("not https");   // 第一跳的地址已经限定在发行版里，之后的也只走 https
            HttpURLConnection conn = (HttpURLConnection) url.openConnection();
            conn.setInstanceFollowRedirects(false);
            conn.setConnectTimeout(15000);
            conn.setReadTimeout(20000);
            conn.setRequestProperty("User-Agent", "salary-app/" + BuildConfig.VERSION_NAME + " (Android " + Build.VERSION.SDK_INT + ")");
            conn.setRequestProperty("Accept-Encoding", "identity");     // 不要 gzip：二进制的安装包按原始长度算进度和续传
            if (range != null) conn.setRequestProperty("Range", range);
            int code = conn.getResponseCode();
            if (code == HttpURLConnection.HTTP_MOVED_PERM || code == HttpURLConnection.HTTP_MOVED_TEMP
                    || code == HttpURLConnection.HTTP_SEE_OTHER || code == 307 || code == 308) {
                String location = conn.getHeaderField("Location");
                conn.disconnect();
                if (location == null || location.isEmpty()) throw new IOException("redirect without Location");
                current = new URL(url, location).toString();
                continue;
            }
            if (code >= 400 && code != 416) {                   // 416（已有的那一段对不上）交给调用方：它删掉 .part 从头来
                conn.disconnect();
                throw new IOException("HTTP " + code);
            }
            return conn;
        }
        throw new IOException("too many redirects");
    }

    /** Content-Range: bytes 100-999/1234 里的总长度（1234）；服务器没给（"*"）就用 fallback */
    private static long contentRangeTotal(String header, long fallback) {
        if (header == null) return fallback;
        int slash = header.lastIndexOf('/');
        if (slash < 0) return fallback;
        try {
            return Math.max(0, Long.parseLong(header.substring(slash + 1).trim()));
        } catch (NumberFormatException e) {
            return fallback;
        }
    }

    /** 下载线程上：把进度推给页面（最多每 150 毫秒一次；状态变化不等） */
    private void publishUpdateProgress(boolean force) {
        long now = SystemClock.uptimeMillis();
        if (!force && now - updateLastPush < UPDATE_PUSH_INTERVAL) return;
        updateLastPush = now;
        runOnUiThread(MainActivity.this::pushUpdateState);
    }

    /** 把现状推给页面（界面线程）：页面上的 window.__salaryUpdateState 接住 */
    private void pushUpdateState() {
        WebView view = webView;
        if (view == null || !pageReady) return;
        view.evaluateJavascript("(function(){try{window.__salaryUpdateState&&window.__salaryUpdateState(" + updateStateJson()
                + ")}catch(e){}})()", null);
    }

    private String updateStateJson() {
        synchronized (updateLock) {
            try {
                return new JSONObject()
                        .put("state", updateState)
                        .put("version", updateVersion == null ? "" : updateVersion)
                        .put("downloaded", updateDownloaded)
                        .put("total", updateTotal)
                        .put("percent", updateTotal > 0 ? (int) Math.min(100, updateDownloaded * 100 / updateTotal) : 0)
                        .put("publicPath", updatePublicPath == null ? "" : updatePublicPath)
                        .put("error", updateError == null ? "" : updateError)
                        .put("url", updateUrl == null ? "" : updateUrl)
                        .toString();
            } catch (JSONException e) {
                return "{\"state\":\"none\"}";
            }
        }
    }

    /** 下完了（下载线程上）：校验——是本应用的包、版本号要比现在装着的新；通过才改名成正式的安装包，
     *  再往公开的"下载 / 资产分配"存一份。返回 null 表示成功，否则是失败的原因 */
    private String finishUpdateDownload(File part, String url, String version) {
        PackageInfo info = readArchive(part.getPath());
        if (!isNewerApk(info)) {
            part.delete();
            prefsForgetPart();
            return getString(R.string.update_error_package);
        }
        File apk = updateApkFile();
        if (apk.isFile()) {
            PackageInfo old = readArchive(apk.getPath());
            if (isNewerApk(old) && versionCodeOf(old) >= versionCodeOf(info)) {    // 已经有一份一样新（或者更新）的了：留着那份
                part.delete();
                return null;
            }
            apk.delete();
        }
        if (!part.renameTo(apk)) {                      // 同一个目录里改名一般都能成；万一不行就复制一份
            try (InputStream in = new FileInputStream(part); OutputStream out = new FileOutputStream(apk)) {
                copyStream(in, out);
            } catch (IOException e) {
                apk.delete();
                return getString(R.string.update_error_io);
            }
            part.delete();
        }
        String name = info.versionName == null || info.versionName.isEmpty() ? version : info.versionName;
        String where = copyApkToDownloads(apk, name);   // 公开的那一份：存不存成都不影响安装
        updatePrefs().edit()
                .putString(KEY_UPDATE_PUBLIC, where)
                .putString(KEY_UPDATE_VERSION, name)
                .putString(KEY_UPDATE_URL, url)
                .apply();
        synchronized (updateLock) {
            updatePublicPath = where;
            updateVersion = name;
        }
        return null;
    }

    private void prefsForgetPart() {
        updatePrefs().edit().remove(KEY_UPDATE_URL).remove(KEY_UPDATE_VERSION).remove(KEY_UPDATE_TOTAL).apply();
    }

    private String describeUpdateError(Exception e) {
        if (e instanceof SocketTimeoutException) return getString(R.string.update_error_timeout);
        if (e instanceof UnknownHostException) return getString(R.string.update_error_network);
        String message = e.getMessage();
        if (message != null && message.startsWith("HTTP ")) return getString(R.string.update_error_http, message.substring(5));
        if ("mkdir".equals(message)) return getString(R.string.update_error_io);
        return getString(R.string.update_error_network);
    }

    private static void copyStream(InputStream in, OutputStream out) throws IOException {
        byte[] buffer = new byte[64 * 1024];
        int n;
        while ((n = in.read(buffer)) > 0) out.write(buffer, 0, n);
        out.flush();
    }

    /** 下好的安装包另外存一份到公开的"下载 / 资产分配"（和备份文件同一个目录）：应用私有目录里的那份在"我的文件"里看不见，
     *  被系统的安全功能拦下时，用户自己也能找到安装包点安装。这个目录里以前的自动更新包（同名、旧版本的）先删掉，不越攒越多。
     *  返回存到了哪；存不成返回 null（不影响安装） */
    private String copyApkToDownloads(File apk, String versionName) {
        String name = UPDATE_PUBLIC_PREFIX + safeFileName(versionName) + ".apk";
        String folder = getString(R.string.app_name);
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                ContentResolver resolver = getContentResolver();
                Uri collection = MediaStore.Downloads.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY);
                String relative = Environment.DIRECTORY_DOWNLOADS + "/" + folder;
                String[] columns = { MediaStore.MediaColumns._ID, MediaStore.MediaColumns.RELATIVE_PATH };
                try (Cursor cursor = resolver.query(collection, columns,
                        MediaStore.MediaColumns.DISPLAY_NAME + " LIKE ? AND " + MediaStore.MediaColumns.DISPLAY_NAME + " LIKE ?",
                        new String[]{ UPDATE_PUBLIC_PREFIX + "%", "%.apk" }, null)) {
                    while (cursor != null && cursor.moveToNext()) {
                        String where = cursor.getString(1);
                        if (where == null || where.startsWith(relative)) {
                            try {
                                resolver.delete(ContentUris.withAppendedId(collection, cursor.getLong(0)), null, null);
                            } catch (Exception ignored) {
                                // 别人正在用它就先留着
                            }
                        }
                    }
                }
                ContentValues values = new ContentValues();
                values.put(MediaStore.MediaColumns.DISPLAY_NAME, name);
                values.put(MediaStore.MediaColumns.MIME_TYPE, APK_MIME);
                values.put(MediaStore.MediaColumns.RELATIVE_PATH, relative);
                values.put(MediaStore.MediaColumns.IS_PENDING, 1);
                Uri inserted = resolver.insert(collection, values);
                if (inserted == null) return null;
                try (InputStream in = new FileInputStream(apk); OutputStream out = resolver.openOutputStream(inserted, "w")) {
                    if (out == null) throw new IOException("no stream");
                    copyStream(in, out);
                    values.clear();
                    values.put(MediaStore.MediaColumns.IS_PENDING, 0);
                    resolver.update(inserted, values, null, null);
                    return relative + "/" + name;
                } catch (Exception e) {
                    try {
                        resolver.delete(inserted, null, null);        // 没写完的那条删掉，不留一个空文件
                    } catch (Exception ignored) {
                        // 删不掉也无妨：没写完的记录本来就不会显示出来
                    }
                    return null;
                }
            }
            // Android 10 之前没有免权限写公共目录的办法（和 saveFile 一样）：存到应用自己的目录里
            File dir = getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS);
            if (dir == null) dir = getFilesDir();
            File target = new File(dir, name);
            try (InputStream in = new FileInputStream(apk); OutputStream out = new FileOutputStream(target)) {
                copyStream(in, out);
            }
            return target.getAbsolutePath();
        } catch (Exception e) {
            return null;
        }
    }

    /** 老版本的壳把下载的安装包放在外部私有目录（交给 DownloadManager 的那个时代）：比现在装着的新就挪到现在的地方，否则删掉 */
    private void migrateLegacyUpdate() {
        File dir = getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS);
        if (dir == null) return;
        File legacy = new File(dir, UPDATE_APK);
        if (!legacy.isFile()) return;
        File apk = updateApkFile();
        if (isNewerApk(readArchive(legacy.getPath())) && !apk.isFile() && ensureUpdateDir()) {
            try (InputStream in = new FileInputStream(legacy); OutputStream out = new FileOutputStream(apk)) {
                copyStream(in, out);
            } catch (IOException e) {
                apk.delete();
            }
        }
        legacy.delete();
    }

    private void installApk(Uri uri) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O
                && !getPackageManager().canRequestPackageInstalls()) {
            // 第一次安装更新要先去系统设置里允许"安装未知应用"，回来后接着装
            pendingInstall = uri;
            toast(R.string.update_allow_install);
            try {
                leavingInternally(false);
                startActivity(new Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                        Uri.parse("package:" + getPackageName())));
            } catch (Exception e) {
                internalLaunch = false;
                // 个别系统没有这个设置页
            }
            return;
        }
        Intent intent = new Intent(Intent.ACTION_VIEW);
        intent.setDataAndType(uri, APK_MIME);
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_GRANT_READ_URI_PERMISSION);
        try {
            leavingInternally(false);
            startActivity(intent);
        } catch (Exception e) {
            internalLaunch = false;
            toast(R.string.update_download_failed);
        }
    }

    private void toast(int resId) {
        Toast.makeText(this, resId, Toast.LENGTH_LONG).show();
    }
}
