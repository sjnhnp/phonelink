package app.phonelink.client;

import android.Manifest;
import android.annotation.SuppressLint;
import android.app.Activity;
import android.app.DownloadManager;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.view.View;
import android.webkit.CookieManager;
import android.webkit.JavascriptInterface;
import android.webkit.PermissionRequest;
import android.webkit.URLUtil;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceRequest;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.FrameLayout;
import android.widget.Toast;

import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;

public class MainActivity extends Activity {
    private static final int REQ_PERMISSIONS = 101;
    private static final int REQ_SETTINGS = 102;
    private static final String EXTRA_PATH = "path";
    private static final String EXTRA_HOST_ID = "hostId";
    private static final String EXTRA_AUTO_ANSWER = "autoAnswer";

    private WebView webView;
    private PermissionRequest pendingWebPermission;
    private boolean statusReceiverRegistered = false;
    private String loadedOrigin = "";

    private final BroadcastReceiver statusReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            pushNativeStatusToWeb();
        }
    };

    static Intent createOpenIntent(Context ctx, String path, String hostId, boolean autoAnswer) {
        Intent i = new Intent(ctx, MainActivity.class);
        i.putExtra(EXTRA_PATH, path);
        i.putExtra(EXTRA_HOST_ID, hostId);
        i.putExtra(EXTRA_AUTO_ANSWER, autoAnswer);
        i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        return i;
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        NotificationHelper.ensureChannels(this);
        buildUi();
        requestEssentialPermissions();

        ClientConfig cfg = ClientConfig.load(this);
        if (!cfg.isReady()) {
            startActivityForResult(new Intent(this, SettingsActivity.class), REQ_SETTINGS);
        } else {
            KeepAliveService.start(this);
            loadFromIntent(getIntent(), cfg);
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (!statusReceiverRegistered) {
            IntentFilter f = new IntentFilter(ClientConfig.ACTION_STATUS_CHANGED);
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                registerReceiver(statusReceiver, f, Context.RECEIVER_NOT_EXPORTED);
            } else {
                registerReceiver(statusReceiver, f);
            }
            statusReceiverRegistered = true;
        }
        pushNativeStatusToWeb();
        pushContactsUpdatedToWeb();
    }

    @Override
    protected void onPause() {
        if (statusReceiverRegistered) {
            try {
                unregisterReceiver(statusReceiver);
            } catch (Exception ignored) {
            }
            statusReceiverRegistered = false;
        }
        CookieManager.getInstance().flush();
        super.onPause();
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        ClientConfig cfg = ClientConfig.load(this);
        if (cfg.isReady()) {
            loadFromIntent(intent, cfg);
        }
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode == REQ_SETTINGS) {
            ClientConfig cfg = ClientConfig.load(this);
            if (resultCode == RESULT_OK && cfg.isReady()) {
                cfg.syncWebViewCookie();
                KeepAliveService.reconnect(this);
                loadedOrigin = cfg.origin;
                webView.loadUrl(cfg.buildWebUrl("/", null, false));
            } else if (!cfg.isReady()) {
                startActivityForResult(new Intent(this, SettingsActivity.class), REQ_SETTINGS);
            }
            pushNativeStatusToWeb();
        }
    }

    @Override
    public void onBackPressed() {
        if (webView != null && webView.canGoBack()) {
            webView.goBack();
        } else {
            super.onBackPressed();
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    private void buildUi() {
        FrameLayout root = new FrameLayout(this);
        root.setBackgroundColor(Color.parseColor("#0B1120"));
        root.setFitsSystemWindows(true);

        webView = new WebView(this);
        webView.setOverScrollMode(View.OVER_SCROLL_NEVER);
        webView.setBackgroundColor(Color.parseColor("#0B1120"));

        WebSettings ws = webView.getSettings();
        ws.setJavaScriptEnabled(true);
        ws.setDomStorageEnabled(true);
        ws.setMediaPlaybackRequiresUserGesture(false);
        ws.setDatabaseEnabled(true);
        ws.setAllowFileAccess(false);
        ws.setBuiltInZoomControls(false);

        CookieManager cm = CookieManager.getInstance();
        cm.setAcceptCookie(true);
        cm.setAcceptThirdPartyCookies(webView, true);

        webView.addJavascriptInterface(new NativeBridge(), "PhoneLinkNative");

        webView.setWebViewClient(new WebViewClient() {
            @Override
            public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest request) {
                return false;
            }

            @Override
            public void onPageFinished(WebView view, String url) {
                super.onPageFinished(view, url);
                pushNativeStatusToWeb();
                pushContactsUpdatedToWeb();
            }
        });

        webView.setWebChromeClient(new WebChromeClient() {
            @Override
            public void onPermissionRequest(PermissionRequest request) {
                runOnUiThread(() -> handleWebPermission(request));
            }
        });

        webView.setDownloadListener((url, userAgent, contentDisposition, mimetype, contentLength) ->
            enqueueSystemDownload(url, userAgent, contentDisposition, mimetype)
        );

        root.addView(webView, new FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT,
            FrameLayout.LayoutParams.MATCH_PARENT
        ));
        setContentView(root);
    }

    private void pushContactsUpdatedToWeb() {
        if (webView == null) return;
        ContactsHelper.invalidateCache();
        webView.post(() ->
            webView.evaluateJavascript("window.__phonelinkContactsUpdated && window.__phonelinkContactsUpdated();", null)
        );
    }

    private void pushNativeStatusToWeb() {
        if (webView == null) return;
        try {
            ClientConfig cfg = ClientConfig.load(this);
            JSONObject payload = new JSONObject();
            payload.put("enabled", cfg.keepAliveEnabled);
            payload.put("connected", KeepAliveService.isConnected());
            payload.put("statusText", cfg.keepAliveEnabled ? KeepAliveService.getStatusText() : "通知与保活已关闭");
            payload.put("versionName", BuildConfig.VERSION_NAME);
            payload.put("origin", cfg.origin);
            payload.put("username", cfg.username);
            final String js = "window.__phonelinkNativeStatus && window.__phonelinkNativeStatus(" + payload.toString() + ");";
            webView.post(() -> webView.evaluateJavascript(js, null));
        } catch (Exception ignored) {
        }
    }

    private final class NativeBridge {
        @JavascriptInterface
        public boolean isNative() {
            return true;
        }

        @JavascriptInterface
        public String getVersionName() {
            return BuildConfig.VERSION_NAME;
        }

        @JavascriptInterface
        public String getOrigin() {
            return ClientConfig.load(MainActivity.this).origin;
        }

        @JavascriptInterface
        public String getUsername() {
            return ClientConfig.load(MainActivity.this).username;
        }

        @JavascriptInterface
        public String getE2eePrivateKey() {
            return ClientConfig.load(MainActivity.this).e2eePrivateKey;
        }

        @JavascriptInterface
        public void setE2eePrivateKey(String key) {
            ClientConfig.setE2eePrivateKey(MainActivity.this, key);
        }

        @JavascriptInterface
        public String getContactsMap() {
            return ContactsHelper.getContactsMapJson(MainActivity.this);
        }

        @JavascriptInterface
        public void logout() {
            runOnUiThread(() -> {
                ClientConfig cfg = ClientConfig.load(MainActivity.this);
                ClientConfig.clearAuth(MainActivity.this);
                ClientConfig.clearWebViewCookie(cfg.origin);
                KeepAliveService.stop(MainActivity.this);
                startActivityForResult(new Intent(MainActivity.this, SettingsActivity.class), REQ_SETTINGS);
            });
        }

        @JavascriptInterface
        public boolean isKeepAliveEnabled() {
            return ClientConfig.load(MainActivity.this).keepAliveEnabled;
        }

        @JavascriptInterface
        public boolean isKeepAliveConnected() {
            return KeepAliveService.isConnected();
        }

        @JavascriptInterface
        public String getKeepAliveStatus() {
            ClientConfig cfg = ClientConfig.load(MainActivity.this);
            return cfg.keepAliveEnabled ? KeepAliveService.getStatusText() : "通知与保活已关闭";
        }

        @JavascriptInterface
        public void setKeepAliveEnabled(boolean enabled) {
            runOnUiThread(() -> {
                ClientConfig cfg = ClientConfig.load(MainActivity.this);
                ClientConfig.setKeepAliveEnabled(MainActivity.this, enabled);
                if (enabled) {
                    if (cfg.isReady()) {
                        KeepAliveService.start(MainActivity.this);
                    } else {
                        Toast.makeText(MainActivity.this, "请先在保活设置中登录账号", Toast.LENGTH_SHORT).show();
                    }
                } else {
                    KeepAliveService.stop(MainActivity.this);
                }
                pushNativeStatusToWeb();
            });
        }

        @JavascriptInterface
        public void openSettings() {
            runOnUiThread(() ->
                startActivityForResult(new Intent(MainActivity.this, SettingsActivity.class), REQ_SETTINGS)
            );
        }

        @JavascriptInterface
        public boolean isSpeakerphoneOn() {
            return AudioRouteHelper.isSpeakerOn(MainActivity.this);
        }

        @JavascriptInterface
        public boolean setSpeakerphoneOn(boolean on) {
            runOnUiThread(() -> {
                AudioRouteHelper.setCallSpeaker(MainActivity.this, on);
                // Re-apply shortly in case WebView/Chromium audio track re-routes after startup
                if (webView != null) {
                    webView.postDelayed(() -> AudioRouteHelper.setCallSpeaker(MainActivity.this, on), 350);
                }
            });
            return on;
        }

        @JavascriptInterface
        public void setCallAudioActive(boolean active) {
            runOnUiThread(() -> {
                AudioRouteHelper.setCallAudioActive(MainActivity.this, active);
                if (active && webView != null) {
                    // Re-apply route after WebRTC opens its AudioTrack
                    webView.postDelayed(
                        () -> AudioRouteHelper.setCallSpeaker(MainActivity.this, AudioRouteHelper.isSpeakerOn(MainActivity.this)),
                        600
                    );
                }
            });
        }

        @JavascriptInterface
        public void setTheme(String mode) {
            runOnUiThread(() -> {
                boolean isLight = "light".equals(mode);
                int bg = Color.parseColor(isLight ? "#F8FAFC" : "#0B1120");
                if (webView != null) webView.setBackgroundColor(bg);
                getWindow().setStatusBarColor(bg);
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                    View decor = getWindow().getDecorView();
                    int flags = decor.getSystemUiVisibility();
                    if (isLight) {
                        flags |= View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR;
                    } else {
                        flags &= ~View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR;
                    }
                    decor.setSystemUiVisibility(flags);
                }
            });
        }
    }

    private void enqueueSystemDownload(String url, String userAgent, String contentDisposition, String mimetype) {
        try {
            DownloadManager dm = getSystemService(DownloadManager.class);
            if (dm == null) {
                Toast.makeText(this, "系统下载服务不可用", Toast.LENGTH_SHORT).show();
                return;
            }
            String filename = URLUtil.guessFileName(url, contentDisposition, mimetype);
            if (filename == null || filename.isEmpty() || "downloadfile.bin".equals(filename)) {
                filename = "phonelink-client.apk";
            }
            DownloadManager.Request req = new DownloadManager.Request(Uri.parse(url));
            req.setTitle(filename);
            req.setDescription("正在下载 PhoneLink 更新包");
            if (mimetype != null && !mimetype.isEmpty()) {
                req.setMimeType(mimetype);
            }
            if (userAgent != null && !userAgent.isEmpty()) {
                req.addRequestHeader("User-Agent", userAgent);
            }
            String cookie = CookieManager.getInstance().getCookie(url);
            if (cookie != null && !cookie.isEmpty()) {
                req.addRequestHeader("Cookie", cookie);
            }
            ClientConfig cfg = ClientConfig.load(this);
            if (cfg.isReady() && url != null && url.startsWith(cfg.origin)) {
                req.addRequestHeader("Authorization", "Bearer " + cfg.apiToken);
            }
            req.setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED);
            req.setDestinationInExternalPublicDir(Environment.DIRECTORY_DOWNLOADS, filename);
            dm.enqueue(req);
            Toast.makeText(this, "开始下载 " + filename + "，完成后可在通知栏点击安装", Toast.LENGTH_LONG).show();
        } catch (Exception e) {
            Toast.makeText(this, "启动下载失败：" + e.getMessage(), Toast.LENGTH_LONG).show();
        }
    }

    private void handleWebPermission(PermissionRequest request) {
        String[] resources = request.getResources();
        boolean needsAudio = false;
        for (String r : resources) {
            if (PermissionRequest.RESOURCE_AUDIO_CAPTURE.equals(r)) {
                needsAudio = true;
                break;
            }
        }
        if (needsAudio && checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            pendingWebPermission = request;
            requestPermissions(new String[]{Manifest.permission.RECORD_AUDIO}, REQ_PERMISSIONS);
            return;
        }
        request.grant(resources);
    }

    private void requestEssentialPermissions() {
        List<String> perms = new ArrayList<>();
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU
            && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            perms.add(Manifest.permission.POST_NOTIFICATIONS);
        }
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            perms.add(Manifest.permission.RECORD_AUDIO);
        }
        if (checkSelfPermission(Manifest.permission.READ_CONTACTS) != PackageManager.PERMISSION_GRANTED) {
            perms.add(Manifest.permission.READ_CONTACTS);
        }
        if (!perms.isEmpty()) {
            requestPermissions(perms.toArray(new String[0]), REQ_PERMISSIONS);
        }
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode == REQ_PERMISSIONS) {
            ContactsHelper.invalidateCache();
            if (webView != null && checkSelfPermission(Manifest.permission.READ_CONTACTS) == PackageManager.PERMISSION_GRANTED) {
                webView.post(() -> webView.evaluateJavascript("window.__phonelinkContactsUpdated && window.__phonelinkContactsUpdated();", null));
            }
        }
        if (requestCode == REQ_PERMISSIONS && pendingWebPermission != null) {
            PermissionRequest req = pendingWebPermission;
            pendingWebPermission = null;
            if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
                req.grant(req.getResources());
            } else {
                req.deny();
            }
        }
    }

    private void loadFromIntent(Intent intent, ClientConfig cfg) {
        loadedOrigin = cfg.origin;
        cfg.syncWebViewCookie();
        String path = intent != null ? intent.getStringExtra(EXTRA_PATH) : null;
        String hostId = intent != null ? intent.getStringExtra(EXTRA_HOST_ID) : null;
        boolean autoAnswer = intent != null && intent.getBooleanExtra(EXTRA_AUTO_ANSWER, false);
        if (autoAnswer) {
            KeepAliveService.stopRinging(this, hostId);
            NotificationHelper.cancelIncomingCall(this);
        }
        String url = cfg.buildWebUrl(path, hostId, autoAnswer);
        webView.loadUrl(url);
    }
}
