package com.hukernel.salary;

import android.app.DownloadManager;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.database.Cursor;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.provider.MediaStore;
import android.provider.Settings;
import android.util.Base64;
import android.view.View;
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

import androidx.activity.ComponentActivity;
import androidx.activity.OnBackPressedCallback;
import androidx.activity.result.ActivityResultLauncher;
import androidx.activity.result.contract.ActivityResultContracts;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.core.content.ContentValues;
import androidx.core.content.ContextCompat;
import androidx.core.content.FileProvider;
import androidx.webkit.WebViewAssetLoader;

import java.io.File;
import java.io.FileOutputStream;
import java.io.OutputStream;

/**
 * 安卓安装包的外壳：把仓库里的网页（salary.html）装进应用，用一个 WebView 显示。
 * <p>
 * 网页通过 {@link WebViewAssetLoader} 以固定地址加载，所以应用有一块自己独立的本地存储，
 * 覆盖安装新版本不会丢数据。壳只做网页自己做不了的事：
 * 导出文件（备份、日历提醒）、选择导入文件、检查到新版本后下载并调起系统安装器。
 */
public class MainActivity extends ComponentActivity {
    private static final String ASSET_HOST = "appassets.androidplatform.net";
    private static final String START_URL = "https://" + ASSET_HOST + "/salary/salary.html";
    private static final String APK_MIME = "application/vnd.android.package-archive";
    private static final String UPDATE_FILE = "salary-app-update.apk";
    /** 只允许打开 / 安装本项目 GitHub 发行版里的东西 */
    private static final String RELEASE_PAGE_PREFIX = "https://github.com/HuKernel/salary-app/releases";
    private static final String RELEASE_DOWNLOAD_PREFIX = RELEASE_PAGE_PREFIX + "/download/";

    private WebView webView;
    private ValueCallback<Uri[]> fileCallback;
    private Uri pendingInstall;
    private long updateDownloadId = -1;
    private BroadcastReceiver downloadReceiver;

    /** "导入备份"用的文件选择器 */
    private final ActivityResultLauncher<Intent> filePicker =
            registerForActivityResult(new ActivityResultContracts.StartActivityForResult(), result -> {
                if (fileCallback == null) return;
                fileCallback.onReceiveValue(WebChromeClient.FileChooserParams.parseResult(
                        result.getResultCode(), result.getData()));
                fileCallback = null;
            });

    @Override
    protected void onCreate(@Nullable Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_main);
        webView = findViewById(R.id.web);

        // 状态栏、导航栏用和应用一致的浅色底 + 深色图标
        int flags = View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            flags |= View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR;
        }
        getWindow().getDecorView().setSystemUiVisibility(flags);

        WebSettings settings = webView.getSettings();
        settings.setJavaScriptEnabled(true);
        settings.setDomStorageEnabled(true);
        settings.setAllowFileAccess(false);
        settings.setBuiltInZoomControls(false);
        settings.setDisplayZoomControls(false);
        settings.setTextZoom(100);                              // 界面按 1 倍字号排版，不跟随系统字号缩放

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
                        startActivity(new Intent(Intent.ACTION_VIEW, uri));
                    } catch (Exception ignored) {
                        // 没有能打开的应用
                    }
                }
                return true;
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
                    filePicker.launch(params.createIntent());
                } catch (Exception e) {
                    fileCallback = null;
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

        // 网页是单页应用，没有可以返回的历史：返回键回到桌面（下次打开更快）
        getOnBackPressedDispatcher().addCallback(this, new OnBackPressedCallback(true) {
            @Override
            public void handleOnBackPressed() {
                moveTaskToBack(true);
            }
        });

        if (savedInstanceState == null || webView.restoreState(savedInstanceState) == null) {
            webView.loadUrl(START_URL);
        }
    }

    @Override
    protected void onSaveInstanceState(@NonNull Bundle outState) {
        super.onSaveInstanceState(outState);
        webView.saveState(outState);
    }

    @Override
    protected void onResume() {
        super.onResume();
        // 刚才去系统设置里允许了"安装未知应用"：回来接着装
        if (pendingInstall != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.O
                && getPackageManager().canRequestPackageInstalls()) {
            Uri uri = pendingInstall;
            pendingInstall = null;
            installApk(uri);
        }
    }

    @Override
    protected void onDestroy() {
        if (downloadReceiver != null) {
            ContextCompat.unregisterReceiver(this, downloadReceiver);
            downloadReceiver = null;
        }
        if (webView != null) {
            webView.removeJavascriptInterface("SalaryApp");
            webView.destroy();
            webView = null;
        }
        super.onDestroy();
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
            return saveToDownloads(name, mimeType, base64);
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
                    startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(url)));
                } catch (Exception ignored) {
                    // 没有浏览器
                }
            });
        }
    }

    private String saveToDownloads(String name, String mimeType, String base64) {
        if (base64 == null) return null;
        String safeName = safeFileName(name);
        byte[] bytes;
        try {
            bytes = Base64.decode(base64, Base64.DEFAULT);
        } catch (IllegalArgumentException e) {
            return null;
        }
        String folder = getString(R.string.app_name);
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                // Android 10 起通过 MediaStore 写入公共的"下载"文件夹，不需要存储权限
                ContentValues values = new ContentValues();
                values.put(MediaStore.MediaColumns.DISPLAY_NAME, safeName);
                values.put(MediaStore.MediaColumns.MIME_TYPE, mimeType);
                values.put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/" + folder);
                values.put(MediaStore.MediaColumns.IS_PENDING, 1);
                Uri uri = getContentResolver().insert(
                        MediaStore.Downloads.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY), values);
                if (uri == null) return null;
                try (OutputStream out = getContentResolver().openOutputStream(uri)) {
                    if (out == null) throw new IllegalStateException("no stream");
                    out.write(bytes);
                }
                values.clear();
                values.put(MediaStore.MediaColumns.IS_PENDING, 0);
                getContentResolver().update(uri, values, null, null);
                return Environment.DIRECTORY_DOWNLOADS + "/" + folder + "/" + safeName;
            }
            // 更老的系统没有免权限写公共目录的办法：存到应用自己的目录里
            File dir = getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS);
            if (dir == null) dir = getFilesDir();
            File target = new File(dir, safeName);
            try (OutputStream out = new FileOutputStream(target)) {
                out.write(bytes);
            }
            return target.getAbsolutePath();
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
                startActivity(new Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                        Uri.parse("package:" + getPackageName())));
            } catch (Exception ignored) {
                // 个别系统没有这个设置页
            }
            return;
        }
        Intent intent = new Intent(Intent.ACTION_VIEW);
        intent.setDataAndType(uri, APK_MIME);
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_GRANT_READ_URI_PERMISSION);
        try {
            startActivity(intent);
        } catch (Exception e) {
            toast(R.string.update_download_failed);
        }
    }

    private void toast(int resId) {
        Toast.makeText(this, resId, Toast.LENGTH_LONG).show();
    }
}
