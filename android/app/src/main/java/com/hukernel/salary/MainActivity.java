package com.hukernel.salary;

import android.Manifest;
import android.app.DownloadManager;
import android.app.KeyguardManager;
import android.content.BroadcastReceiver;
import android.content.ContentValues;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.content.res.Configuration;
import android.database.Cursor;
import android.graphics.Color;
import android.graphics.drawable.ColorDrawable;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.provider.MediaStore;
import android.provider.Settings;
import android.util.Base64;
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

import org.json.JSONObject;

import java.io.File;
import java.io.FileOutputStream;
import java.io.OutputStream;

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
    private static final String UPDATE_FILE = "salary-app-update.apk";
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
    /** 应用锁的开关 */
    private static final String PREFS_SECURITY = "security";
    private static final String KEY_APP_LOCK = "app_lock";

    private WebView webView;
    /** 这次存文件用的是哪一条 MediaStore 记录（自动备份下次直接写回同一条） */
    private String lastSavedUri;
    private ValueCallback<Uri[]> fileCallback;
    private Uri pendingInstall;
    private long updateDownloadId = -1;
    private BroadcastReceiver downloadReceiver;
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
        if (lockEnabled) {
            // 回到前台：去掉"最近任务里不显示内容"的标记，再看要不要验证
            getWindow().clearFlags(WindowManager.LayoutParams.FLAG_SECURE);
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
    }

    @Override
    protected void onPause() {
        if (internalLaunch) pausedSinceLaunch = true;
        if (lockEnabled) {
            // 要离开应用了：先盖上遮罩，并且不让系统把内容截进"最近任务"
            locked = true;
            showLock();
            getWindow().addFlags(WindowManager.LayoutParams.FLAG_SECURE);
        }
        super.onPause();
    }

    @Override
    protected void onDestroy() {
        if (downloadReceiver != null) {
            unregisterReceiver(downloadReceiver);
            downloadReceiver = null;
        }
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
            BiometricPrompt.PromptInfo info = new BiometricPrompt.PromptInfo.Builder()
                    .setTitle(activity.getString(R.string.lock_title))
                    .setSubtitle(activity.getString(R.string.lock_subtitle))
                    .setAllowedAuthenticators(AUTHENTICATORS)
                    .build();
            new BiometricPrompt(activity, ContextCompat.getMainExecutor(activity),
                    new BiometricPrompt.AuthenticationCallback() {
                        @Override
                        public void onAuthenticationSucceeded(BiometricPrompt.AuthenticationResult result) {
                            activity.onUnlockResult(true);
                        }

                        @Override
                        public void onAuthenticationError(int errorCode, CharSequence errString) {
                            activity.onUnlockResult(false);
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
            String where = saveToDownloads(name, mimeType, base64, true, ui.getString(KEY_AUTO_BACKUP_URI, null));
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

        /** 下载发行版里的新安装包，下载完调起系统安装器 */
        @JavascriptInterface
        public void downloadUpdate(String url) {
            if (url == null || !url.startsWith(RELEASE_DOWNLOAD_PREFIX)) return;
            runOnUiThread(() -> startUpdateDownload(url));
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

    private void startUpdateDownload(String url) {
        DownloadManager manager = (DownloadManager) getSystemService(DOWNLOAD_SERVICE);
        if (manager == null) {
            toast(R.string.update_download_failed);
            return;
        }
        File old = new File(getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS), UPDATE_FILE);
        if (old.exists()) old.delete();                        // 上次没装成的包，先清掉

        DownloadManager.Request request = new DownloadManager.Request(Uri.parse(url));
        request.setTitle(getString(R.string.update_notification_title));
        request.setDescription(getString(R.string.update_notification_text));
        request.setMimeType(APK_MIME);
        request.setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED);
        request.setDestinationInExternalFilesDir(this, Environment.DIRECTORY_DOWNLOADS, UPDATE_FILE);
        updateDownloadId = manager.enqueue(request);

        if (downloadReceiver == null) {
            downloadReceiver = new BroadcastReceiver() {
                @Override
                public void onReceive(Context context, Intent intent) {
                    long id = intent.getLongExtra(DownloadManager.EXTRA_DOWNLOAD_ID, -1);
                    if (id == updateDownloadId) onUpdateDownloaded();
                }
            };
            ContextCompat.registerReceiver(this, downloadReceiver,
                    new IntentFilter(DownloadManager.ACTION_DOWNLOAD_COMPLETE), ContextCompat.RECEIVER_EXPORTED);
        }
        toast(R.string.update_download_started);
    }

    private void onUpdateDownloaded() {
        DownloadManager manager = (DownloadManager) getSystemService(DOWNLOAD_SERVICE);
        if (manager != null) {
            try (Cursor cursor = manager.query(new DownloadManager.Query().setFilterById(updateDownloadId))) {
                if (cursor != null && cursor.moveToFirst()
                        && cursor.getInt(cursor.getColumnIndexOrThrow(DownloadManager.COLUMN_STATUS))
                        == DownloadManager.STATUS_SUCCESSFUL) {
                    File file = new File(getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS), UPDATE_FILE);
                    Uri uri = FileProvider.getUriForFile(this, getPackageName() + ".fileprovider", file);
                    installApk(uri);
                    return;
                }
            } catch (Exception ignored) {
                // 查不到下载记录或文件没了：按失败处理
            }
        }
        toast(R.string.update_download_failed);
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
