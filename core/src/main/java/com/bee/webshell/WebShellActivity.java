package com.bee.webshell;

import android.Manifest;
import android.app.Activity;
import android.app.AlertDialog;
import android.app.DownloadManager;
import android.content.ActivityNotFoundException;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;
import android.content.res.Configuration;
import android.graphics.Bitmap;
import android.net.ConnectivityManager;
import android.net.NetworkCapabilities;
import android.net.Uri;
import android.net.http.SslError;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.util.Log;
import android.view.KeyEvent;
import android.view.Menu;
import android.view.MenuItem;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.webkit.ConsoleMessage;
import android.webkit.CookieManager;
import android.webkit.DownloadListener;
import android.webkit.GeolocationPermissions;
import android.webkit.SslErrorHandler;
import android.webkit.URLUtil;
import android.webkit.ValueCallback;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceError;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebSettings;
import android.webkit.WebStorage;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.ImageButton;
import android.widget.LinearLayout;
import android.widget.PopupMenu;
import android.widget.ProgressBar;
import android.widget.TextView;
import android.widget.Toast;

import androidx.swiperefreshlayout.widget.SwipeRefreshLayout;

import java.net.URISyntaxException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.Locale;
import java.util.Set;

/** 站点 WebView 外壳，子类只需实现 getHomeUrl() */
public class WebShellActivity extends Activity {

    private static final String TAG = "shell";
    private static final String PREF = "shell_pref";
    private static final String KEY_DARK = "dark_mode";
    private static final int DARK_FOLLOW = 0;
    private static final int DARK_LIGHT = 1;
    private static final int DARK_DARK = 2;

    private static final int REQ_FILE = 1001;
    private static final int REQ_STORAGE = 1002;

    private static final int ID_REFRESH = Menu.FIRST;
    private static final int ID_BACK = Menu.FIRST + 1;
    private static final int ID_FORWARD = Menu.FIRST + 2;
    private static final int ID_HOME = Menu.FIRST + 3;
    private static final int ID_COPY = Menu.FIRST + 4;
    private static final int ID_BROWSER = Menu.FIRST + 5;
    private static final int ID_DESKTOP = Menu.FIRST + 6;
    private static final int ID_CLEAR = Menu.FIRST + 7;
    private static final int ID_DARKMODE = Menu.FIRST + 8;
    private static final int ID_ABOUT = Menu.FIRST + 9;

    /** API26-28 的深色反色脚本 */
    private static final String JS_INVERT_ON =
            "(function(){var f='invert(1) hue-rotate(180deg)';"
                    + "document.documentElement.style.filter=f;"
                    + "var a=document.querySelectorAll('img,video,canvas,svg,[style*=\"background-image\"]');"
                    + "for(var i=0;i<a.length;i++){a[i].style.filter=f;}})()";
    private static final String JS_INVERT_OFF =
            "(function(){document.documentElement.style.filter='';"
                    + "var a=document.querySelectorAll('img,video,canvas,svg,[style*=\"background-image\"]');"
                    + "for(var i=0;i<a.length;i++){a[i].style.filter='';}})()";

    private WebView web;
    private SwipeRefreshLayout swipe;
    private ProgressBar bar;
    private LinearLayout errorPanel;
    private TextView errText;

    private String homeUrl;
    private ValueCallback<Uri[]> pendingChooser;

    private String pendUrl;
    private String pendUa;
    private String pendCd;
    private String pendMime;
    private final Set<String> usedNames = new HashSet<>();

    private int darkMode = DARK_FOLLOW;
    private boolean themeDark;
    private boolean desktopMode;
    private boolean loaded;
    private long lastBack;
    private float touchX;
    private float touchY;

    /** 子类返回首页 URL，为 null 时直接结束 */
    protected String getHomeUrl() {
        return null;
    }

    /** 站点名，默认取 shell_app_name */
    protected String getSiteName() {
        return getString(R.string.shell_app_name);
    }

    @Override
    protected void onCreate(Bundle state) {
        darkMode = prefs().getInt(KEY_DARK, DARK_FOLLOW);
        themeDark = isDarkOn();
        if (themeDark) setTheme(R.style.Theme_WebShell_Dark);
        super.onCreate(state);

        // 网页调试跟随 debug 包
        WebView.setWebContentsDebuggingEnabled((getApplicationInfo().flags & ApplicationInfo.FLAG_DEBUGGABLE) != 0);
        getWindow().setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE);
        setContentView(R.layout.activity_webshell);

        swipe = findViewById(R.id.shell_swipe);
        bar = findViewById(R.id.shell_progress);
        errorPanel = findViewById(R.id.shell_error);
        errText = findViewById(R.id.shell_error_text);
        web = findViewById(R.id.shell_web);
        // 错误文字跟随深色模式
        errText.setTextColor(getColor(isDarkOn() ? R.color.shell_text_dark : R.color.shell_text));

        swipe.setColorSchemeColors(getColor(R.color.shell_primary));
        swipe.setOnRefreshListener(() -> {
            if (web != null) web.reload();
        });
        findViewById(R.id.shell_retry).setOnClickListener(v -> {
            errorPanel.setVisibility(View.GONE);
            if (web != null) web.reload();
        });
        ImageButton menu = findViewById(R.id.shell_menu_btn);
        menu.setOnClickListener(this::showMenu);

        setupWeb();
        getWindow().setStatusBarColor(getColor(R.color.shell_primary_dark));
        getWindow().setNavigationBarColor(getColor(isDarkOn() ? R.color.shell_background_dark : R.color.shell_background));

        homeUrl = getHomeUrl();
        if (state != null) {
            web.restoreState(state);
        } else if (homeUrl != null) {
            web.loadUrl(homeUrl);
        } else {
            finish();
        }
    }

    /** WebView 全套初始化 */
    private void setupWeb() {
        WebSettings s = web.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setDatabaseEnabled(true);
        s.setUseWideViewPort(true);
        s.setLoadWithOverviewMode(true);
        s.setSupportZoom(true);
        s.setBuiltInZoomControls(false);
        s.setDisplayZoomControls(false);
        s.setMediaPlaybackRequiresUserGesture(false);
        s.setAllowFileAccess(false);
        s.setAllowContentAccess(true);
        s.setCacheMode(WebSettings.LOAD_DEFAULT);
        s.setSaveFormData(true);
        s.setMixedContentMode(WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE);
        s.setGeolocationEnabled(false);
        s.setTextZoom(100);
        applyUserAgent();

        web.setRendererPriorityPolicy(WebView.RENDERER_PRIORITY_IMPORTANT, true);
        web.setWebViewClient(client);
        web.setWebChromeClient(chrome);
        web.setDownloadListener(downloader);
        web.setOnLongClickListener(this::onLongPress);
        web.setOnTouchListener((v, e) -> {
            touchX = e.getX();
            touchY = e.getY();
            return false;
        });

        CookieManager cm = CookieManager.getInstance();
        cm.setAcceptCookie(true);
        cm.setAcceptThirdPartyCookies(web, true);
    }

    /** UA = 默认 UA + BeeShell/1.0，桌面模式去掉 Mobile/Android 标记 */
    private void applyUserAgent() {
        if (web == null) return;
        String ua = WebSettings.getDefaultUserAgent(this);
        if (desktopMode) {
            ua = ua.replace(" Mobile", "").replaceFirst("Android [0-9.]+", "X11; Linux x86_64");
        }
        web.getSettings().setUserAgentString(ua + " BeeShell/1.0");
    }

    /** 按当前设置应用深色模式 */
    private void applyDarkMode() {
        if (web == null) return;
        boolean dark = isDarkOn();
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            web.getSettings().setAlgorithmicDarkeningAllowed(dark);
        } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            setForceDark(dark);
        } else {
            // API26-28 无原生支持，只有显式选暗色才反色
            applyCssInvert(darkMode == DARK_DARK);
        }
    }

    /** API29-32 强制深色开关 */
    @SuppressWarnings("deprecation")
    private void setForceDark(boolean dark) {
        if (web == null || Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return;
        web.getSettings().setForceDark(dark ? WebSettings.FORCE_DARK_ON : WebSettings.FORCE_DARK_OFF);
    }

    /** 注入/清除 CSS 反色 */
    private void applyCssInvert(boolean on) {
        if (web == null) return;
        web.evaluateJavascript(on ? JS_INVERT_ON : JS_INVERT_OFF, null);
    }

    /** 是否应使用暗色 */
    private boolean isDarkOn() {
        if (darkMode == DARK_DARK) return true;
        if (darkMode == DARK_LIGHT) return false;
        return (getResources().getConfiguration().uiMode & Configuration.UI_MODE_NIGHT_MASK)
                == Configuration.UI_MODE_NIGHT_YES;
    }

    @Override
    public void onConfigurationChanged(Configuration cfg) {
        super.onConfigurationChanged(cfg);
        applyDarkMode();
        syncTheme();
    }

    /** 深色设置与已应用主题不一致时重建，让对话框/错误面板跟上 */
    private void syncTheme() {
        if (isDarkOn() == themeDark) return;
        themeDark = isDarkOn();
        recreate();
    }

    /** 无主框架错误时显示错误面板 */
    private void showError(String msg) {
        if (errorPanel == null) return;
        errText.setText(msg);
        errorPanel.setVisibility(View.VISIBLE);
        bar.setVisibility(View.GONE);
        swipe.setRefreshing(false);
    }

    private void toast(String msg) {
        Toast.makeText(this, msg, Toast.LENGTH_SHORT).show();
    }

    private SharedPreferences prefs() {
        return getSharedPreferences(PREF, Context.MODE_PRIVATE);
    }

    /** 当前是否有可用网络 */
    private boolean netOk() {
        ConnectivityManager cm = (ConnectivityManager) getSystemService(Context.CONNECTIVITY_SERVICE);
        if (cm == null) return true;
        NetworkCapabilities nc = cm.getNetworkCapabilities(cm.getActiveNetwork());
        return nc != null && nc.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET);
    }

    /** 复制文本 */
    private void copy(String text) {
        if (text == null || text.length() == 0) return;
        ClipboardManager cm = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
        if (cm == null) return;
        cm.setPrimaryClip(ClipData.newPlainText("shell", text));
        toast(getString(R.string.shell_copied));
    }

    @Override
    public boolean onKeyDown(int code, KeyEvent event) {
        if (code == KeyEvent.KEYCODE_BACK) return handleBack();
        return super.onKeyDown(code, event);
    }

    @Override
    public void onBackPressed() {
        handleBack();
    }

    /** 可后退则后退，否则 2 秒内连按两次退出 */
    private boolean handleBack() {
        if (web != null && web.canGoBack()) {
            web.goBack();
            return true;
        }
        long now = System.currentTimeMillis();
        if (now - lastBack < 2000) {
            finish();
        } else {
            lastBack = now;
            toast(getString(R.string.shell_exit_hint));
        }
        return true;
    }

    /** 右下角菜单 */
    private void showMenu(View anchor) {
        PopupMenu pm = new PopupMenu(this, anchor);
        Menu m = pm.getMenu();
        m.add(0, ID_REFRESH, 0, R.string.shell_refresh);
        m.add(0, ID_BACK, 1, R.string.shell_back);
        m.add(0, ID_FORWARD, 2, R.string.shell_forward);
        m.add(0, ID_HOME, 3, R.string.shell_home);
        m.add(0, ID_COPY, 4, R.string.shell_copy_link);
        m.add(0, ID_BROWSER, 5, R.string.shell_open_browser);
        m.add(0, ID_DESKTOP, 6, R.string.shell_desktop).setCheckable(true).setChecked(desktopMode);
        m.add(0, ID_CLEAR, 7, R.string.shell_clear);
        m.add(0, ID_DARKMODE, 8, R.string.shell_dark);
        m.add(0, ID_ABOUT, 9, R.string.shell_about);
        m.findItem(ID_BACK).setEnabled(web != null && web.canGoBack());
        m.findItem(ID_FORWARD).setEnabled(web != null && web.canGoForward());
        pm.setOnMenuItemClickListener(this::onMenuClick);
        pm.show();
    }

    /** 菜单项分发 */
    private boolean onMenuClick(MenuItem item) {
        switch (item.getItemId()) {
            case ID_REFRESH:
                if (web != null) web.reload();
                return true;
            case ID_BACK:
                if (web != null && web.canGoBack()) web.goBack();
                return true;
            case ID_FORWARD:
                if (web != null && web.canGoForward()) web.goForward();
                return true;
            case ID_HOME:
                if (web != null && homeUrl != null) web.loadUrl(homeUrl);
                return true;
            case ID_COPY:
                copy(web == null ? null : web.getUrl());
                return true;
            case ID_BROWSER:
                openInBrowser();
                return true;
            case ID_DESKTOP:
                desktopMode = !desktopMode;
                applyUserAgent();
                if (web != null) web.reload();
                return true;
            case ID_CLEAR:
                clearAll();
                return true;
            case ID_DARKMODE:
                showDarkDialog();
                return true;
            case ID_ABOUT:
                showAbout();
                return true;
            default:
                return false;
        }
    }

    /** 用外部浏览器打开当前页 */
    private void openInBrowser() {
        if (web == null || web.getUrl() == null) return;
        Intent it = new Intent(Intent.ACTION_VIEW, Uri.parse(web.getUrl()));
        if (!tryStart(it)) toast(getString(R.string.shell_no_app));
    }

    /** 清空 WebStorage/Cookie/缓存后刷新 */
    private void clearAll() {
        WebStorage.getInstance().deleteAllData();
        CookieManager cm = CookieManager.getInstance();
        cm.removeAllCookies(null);
        cm.flush();
        if (web == null) return;
        web.clearCache(true);
        web.clearHistory();
        toast(getString(R.string.shell_clear_done));
        web.reload();
    }

    /** 深色模式单选 */
    private void showDarkDialog() {
        new AlertDialog.Builder(this)
                .setTitle(R.string.shell_dark)
                .setSingleChoiceItems(new CharSequence[]{
                        getString(R.string.shell_dark_follow),
                        getString(R.string.shell_dark_light),
                        getString(R.string.shell_dark_dark)}, darkMode, (d, which) -> {
                    darkMode = which;
                    prefs().edit().putInt(KEY_DARK, which).apply();
                    applyDarkMode();
                    d.dismiss();
                    syncTheme();
                })
                .show();
    }

    /** 关于对话框 */
    private void showAbout() {
        String ver = "";
        try {
            ver = getPackageManager().getPackageInfo(getPackageName(), 0).versionName;
        } catch (PackageManager.NameNotFoundException e) {
            Log.w(TAG, "package info missing: " + getPackageName());
        }
        new AlertDialog.Builder(this)
                .setTitle(R.string.shell_about)
                .setMessage(getSiteName() + " " + ver + "\n" + getString(R.string.shell_about_desc))
                .setPositiveButton(android.R.string.ok, null)
                .show();
    }

    /** 长按分发，非链接/图片返回 false 保留原生行为 */
    private boolean onLongPress(View v) {
        if (web == null) return false;
        WebView.HitTestResult hit = web.getHitTestResult();
        if (hit == null) return false;
        int type = hit.getType();
        String extra = hit.getExtra();
        if (type == WebView.HitTestResult.IMAGE_TYPE) {
            imageMenu(extra);
            return true;
        }
        if (type == WebView.HitTestResult.IMAGE_ANCHOR_TYPE) {
            resolveImage(extra);
            return true;
        }
        if (type == WebView.HitTestResult.ANCHOR_TYPE || type == WebView.HitTestResult.SRC_ANCHOR_TYPE) {
            linkMenu(extra);
            return true;
        }
        return false;
    }

    /** 图片长按菜单 */
    private void imageMenu(final String img) {
        if (img == null || img.length() == 0) return;
        new AlertDialog.Builder(this)
                .setTitle(getSiteName())
                .setItems(new CharSequence[]{
                        getString(R.string.shell_save_image),
                        getString(R.string.shell_copy_image_url),
                        getString(R.string.shell_open_new)}, (d, which) -> {
                    if (which == 0) {
                        startDownload(img, null, null, null);
                    } else if (which == 1) {
                        copy(img);
                    } else if (web != null) {
                        web.loadUrl(img);
                    }
                })
                .show();
    }

    /** 链接长按菜单 */
    private void linkMenu(final String url) {
        if (url == null || url.length() == 0) return;
        new AlertDialog.Builder(this)
                .setTitle(getSiteName())
                .setItems(new CharSequence[]{
                        getString(R.string.shell_copy_link),
                        getString(R.string.shell_open_browser)}, (d, which) -> {
                    if (which == 0) copy(url);
                    else openExternal(url);
                })
                .show();
    }

    /** 图片锚点：按长按点取图片地址，取不到就按链接处理 */
    private void resolveImage(final String link) {
        if (web == null) return;
        if (touchX <= 0f && touchY <= 0f) {
            linkMenu(link);
            return;
        }
        String js = "(function(){var f=(window.devicePixelRatio||1)*((window.visualViewport&&window.visualViewport.scale)||1);"
                + "var x=" + touchX + "/f,y=" + touchY + "/f;"
                + "var e=document.elementFromPoint(x,y);"
                + "if(!e)return '';"
                + "if(e.tagName==='IMG')return e.src||'';"
                + "var a=e.closest?e.closest('a'):null;"
                + "var i=a?a.querySelector('img'):null;"
                + "return i?(i.src||''):'';})()";
        web.evaluateJavascript(js, value -> {
            String img = unquote(value);
            if (img == null || img.length() == 0) linkMenu(link);
            else imageMenu(img);
        });
    }

    /** evaluateJavascript 返回的是 JSON 字符串，去掉外层引号 */
    private static String unquote(String v) {
        if (v == null || v.length() < 2 || v.charAt(0) != '"') return null;
        return v.substring(1, v.length() - 1).replace("\\/", "/").replace("\\\"", "\"");
    }

    /** 交给外部 App 打开，intent: 走 parseUri 与 fallback */
    private boolean openExternal(String url) {
        if (url == null || url.length() == 0) return false;
        if (url.startsWith("intent:")) {
            Intent it;
            try {
                it = Intent.parseUri(url, Intent.URI_INTENT_SCHEME);
            } catch (URISyntaxException e) {
                Log.w(TAG, "bad intent url: " + url);
                toast(getString(R.string.shell_no_app));
                return true;
            }
            it.addCategory(Intent.CATEGORY_BROWSABLE);
            it.setComponent(null);
            it.setSelector(null);
            if (tryStart(it)) return true;
            Object fb = it.getExtras() == null ? null : it.getExtras().get("browser_fallback_url");
            if (fb instanceof String && ((String) fb).length() > 0) {
                if (web != null) web.loadUrl((String) fb);
                return true;
            }
            String pkg = it.getPackage();
            if (pkg != null && openMarket(pkg)) return true;
            toast(getString(R.string.shell_no_app));
            return true;
        }
        Intent it = new Intent(Intent.ACTION_VIEW, Uri.parse(url));
        if (tryStart(it)) return true;
        toast(getString(R.string.shell_no_app));
        return true;
    }

    /** 按包名进应用市场，缺市场时退回商店网页 */
    private boolean openMarket(String pkg) {
        Intent it = new Intent(Intent.ACTION_VIEW, Uri.parse("market://details?id=" + pkg));
        if (tryStart(it)) return true;
        it = new Intent(Intent.ACTION_VIEW,
                Uri.parse("https://play.google.com/store/apps/details?id=" + pkg));
        return tryStart(it);
    }

    /** 启动外部 Activity，失败返回 false */
    private boolean tryStart(Intent it) {
        try {
            startActivity(it);
            return true;
        } catch (ActivityNotFoundException e) {
            Log.w(TAG, "no activity for " + it);
            return false;
        }
    }

    /** API<=28 先申请写权限再把下载入队 */
    private void startDownload(String url, String ua, String cd, String mime) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q
                && checkSelfPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE) != PackageManager.PERMISSION_GRANTED) {
            pendUrl = url;
            pendUa = ua;
            pendCd = cd;
            pendMime = mime;
            requestPermissions(new String[]{Manifest.permission.WRITE_EXTERNAL_STORAGE}, REQ_STORAGE);
            return;
        }
        enqueue(url, ua, cd, mime);
    }

    /** 走系统 DownloadManager 下载 */
    private void enqueue(String url, String ua, String cd, String mime) {
        String name = safeName(URLUtil.guessFileName(url, cd, mime));
        if (usedNames.contains(name)) {
            name = System.currentTimeMillis() + "-" + name;
        }
        usedNames.add(name);
        if (ua == null && web != null) ua = web.getSettings().getUserAgentString();
        try {
            DownloadManager.Request req = new DownloadManager.Request(Uri.parse(url));
            req.setTitle(name);
            req.setDescription(getSiteName());
            req.setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED);
            req.setDestinationInExternalPublicDir(Environment.DIRECTORY_DOWNLOADS, name);
            String cookie = CookieManager.getInstance().getCookie(url);
            if (cookie != null) req.addRequestHeader("Cookie", cookie);
            if (ua != null) req.addRequestHeader("User-Agent", ua);
            DownloadManager dm = (DownloadManager) getSystemService(Context.DOWNLOAD_SERVICE);
            dm.enqueue(req);
            toast(getString(R.string.shell_download_start));
        } catch (RuntimeException e) {
            Log.w(TAG, "download failed: " + url + " " + e.getMessage());
            toast(e.getMessage() == null ? "download failed" : e.getMessage());
        }
    }

    /** 去掉文件名里的分隔符与非法字符 */
    private static String safeName(String name) {
        if (name == null) return "download";
        StringBuilder sb = new StringBuilder(name.length());
        for (int i = 0; i < name.length(); i++) {
            char c = name.charAt(i);
            if (c < 32 || c == '/' || c == '\\' || c == ':' || c == '*' || c == '?' || c == '"'
                    || c == '<' || c == '>' || c == '|') {
                sb.append('_');
            } else {
                sb.append(c);
            }
        }
        String s = sb.toString().trim();
        return s.length() == 0 ? "download" : s;
    }

    @Override
    public void onRequestPermissionsResult(int code, String[] perms, int[] results) {
        super.onRequestPermissionsResult(code, perms, results);
        if (code != REQ_STORAGE) return;
        String url = pendUrl;
        pendUrl = null;
        if (url == null) return;
        if (results.length > 0 && results[0] == PackageManager.PERMISSION_GRANTED) {
            enqueue(url, pendUa, pendCd, pendMime);
        } else {
            toast("storage permission denied");
        }
    }

    private final WebViewClient client = new WebViewClient() {

        @Override
        public boolean shouldOverrideUrlLoading(WebView v, WebResourceRequest req) {
            Uri u = req == null ? null : req.getUrl();
            if (u == null) return false;
            String scheme = u.getScheme() == null ? "" : u.getScheme().toLowerCase(Locale.US);
            // 站内链接留在本 WebView
            if (scheme.equals("http") || scheme.equals("https")) return false;
            // data/blob/about 交给 WebView 自己处理
            if (scheme.equals("data") || scheme.equals("blob") || scheme.equals("about")
                    || scheme.equals("javascript")) return false;
            openExternal(u.toString());
            return true;
        }

        @Override
        public void onPageStarted(WebView v, String url, Bitmap favicon) {
            if (web == null) return;
            errorPanel.setVisibility(View.GONE);
            bar.setVisibility(View.VISIBLE);
            bar.setProgress(0);
        }

        @Override
        public void onPageFinished(WebView v, String url) {
            if (web == null) return;
            bar.setVisibility(View.GONE);
            swipe.setRefreshing(false);
            loaded = true;
            applyDarkMode();
        }

        @Override
        public void onReceivedError(WebView v, WebResourceRequest req, WebResourceError err) {
            if (req == null || !req.isForMainFrame()) return;
            int code = err == null ? -1 : err.getErrorCode();
            String desc = err == null ? null : String.valueOf(err.getDescription());
            Log.w(TAG, "load failed: " + req.getUrl() + " code=" + code + " " + desc);
            if (!netOk()) {
                showError(getString(R.string.shell_offline));
            } else if (desc == null || desc.length() == 0) {
                showError("load failed (" + code + ")");
            } else {
                showError(desc + " (" + code + ")");
            }
        }

        @Override
        public void onReceivedHttpError(WebView v, WebResourceRequest req, WebResourceResponse res) {
            // 只有首次加载就失败时才提示，别把已成功页面的 404 内容替换掉
            if (loaded || req == null || !req.isForMainFrame()) return;
            int code = res == null ? 0 : res.getStatusCode();
            if (code < 400) return;
            Log.w(TAG, "http error " + code + " " + req.getUrl());
            showError(netOk() ? "HTTP " + code : getString(R.string.shell_offline));
        }

        @Override
        public void onReceivedSslError(WebView v, SslErrorHandler handler, SslError error) {
            handler.cancel();
            toast(getString(R.string.shell_ssl_error));
        }
    };

    private final WebChromeClient chrome = new WebChromeClient() {

        @Override
        public void onProgressChanged(WebView v, int p) {
            if (bar == null) return;
            if (p >= 100) {
                bar.setVisibility(View.GONE);
            } else {
                bar.setVisibility(View.VISIBLE);
                bar.setProgress(p);
            }
        }

        @Override
        public boolean onShowFileChooser(WebView v, ValueCallback<Uri[]> cb, FileChooserParams params) {
            if (pendingChooser != null) {
                pendingChooser.onReceiveValue(null);
                pendingChooser = null;
            }
            pendingChooser = cb;
            Intent it = new Intent(Intent.ACTION_GET_CONTENT);
            it.addCategory(Intent.CATEGORY_OPENABLE);
            it.setType("*/*");
            ArrayList<String> types = new ArrayList<>();
            if (params != null && params.getAcceptTypes() != null) {
                for (String t : params.getAcceptTypes()) {
                    if (t != null && t.length() > 0) types.add(t);
                }
            }
            if (!types.isEmpty()) {
                it.putExtra(Intent.EXTRA_MIME_TYPES, types.toArray(new String[0]));
                if (types.size() == 1 && !"*/*".equals(types.get(0))) it.setType(types.get(0));
            }
            if (params != null && params.getMode() == WebChromeClient.FileChooserParams.MODE_OPEN_MULTIPLE) {
                it.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true);
            }
            try {
                startActivityForResult(Intent.createChooser(it, params == null ? null : params.getTitle()), REQ_FILE);
                return true;
            } catch (ActivityNotFoundException e) {
                Log.w(TAG, "no file picker");
                pendingChooser.onReceiveValue(null);
                pendingChooser = null;
                return true;
            }
        }

        @Override
        public void onGeolocationPermissionsShowPrompt(String origin, GeolocationPermissions.Callback cb) {
            cb.invoke(origin, false, false);
        }

        @Override
        public boolean onConsoleMessage(ConsoleMessage m) {
            // 仅 debug 包输出网页控制台
            if ((getApplicationInfo().flags & ApplicationInfo.FLAG_DEBUGGABLE) != 0) {
                Log.d(TAG, "console: " + m.message() + " @ " + m.sourceId() + ":" + m.lineNumber());
            }
            return true;
        }
    };

    private final DownloadListener downloader = (url, ua, cd, mime, len) -> {
        if (url == null) return;
        String scheme = Uri.parse(url).getScheme();
        scheme = scheme == null ? "" : scheme.toLowerCase(Locale.US);
        // data/blob 交给 WebView 自己处理
        if (scheme.equals("data") || scheme.equals("blob")) return;
        if (!scheme.equals("http") && !scheme.equals("https")) {
            openExternal(url);
            return;
        }
        startDownload(url, ua, cd, mime);
    };

    @Override
    protected void onActivityResult(int req, int res, Intent data) {
        if (req != REQ_FILE) {
            super.onActivityResult(req, res, data);
            return;
        }
        if (pendingChooser == null) return;
        pendingChooser.onReceiveValue(WebChromeClient.FileChooserParams.parseResult(res, data));
        pendingChooser = null;
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        if (intent == null || intent.getData() == null || web == null) return;
        String url = intent.getData().toString();
        if (url.startsWith("http://") || url.startsWith("https://")) web.loadUrl(url);
    }

    @Override
    protected void onSaveInstanceState(Bundle outState) {
        super.onSaveInstanceState(outState);
        if (web != null) web.saveState(outState);
    }

    @Override
    protected void onPause() {
        super.onPause();
        if (web == null) return;
        web.onPause();
        CookieManager.getInstance().flush();
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (web != null) web.onResume();
    }

    @Override
    protected void onDestroy() {
        if (pendingChooser != null) {
            pendingChooser.onReceiveValue(null);
            pendingChooser = null;
        }
        if (web != null) {
            ViewGroup parent = (ViewGroup) web.getParent();
            if (parent != null) parent.removeView(web);
            web.stopLoading();
            web.destroy();
            web = null;
        }
        super.onDestroy();
    }
}
