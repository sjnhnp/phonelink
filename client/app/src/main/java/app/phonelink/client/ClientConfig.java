package app.phonelink.client;

import android.content.Context;
import android.content.SharedPreferences;
import android.net.Uri;
import android.webkit.CookieManager;

final class ClientConfig {
    private static final String PREFS = "phonelink_client_prefs";
    private static final String KEY_ORIGIN = "origin";
    private static final String KEY_TOKEN = "api_token";
    private static final String KEY_USERNAME = "username";
    private static final String KEY_SMS_NOTIFY = "notify_sms";
    private static final String KEY_OFFLINE_NOTIFY = "notify_offline";
    private static final String KEY_KEEPALIVE_ENABLED = "keepalive_enabled";
    private static final String KEY_E2EE_PRIVATE_KEY = "e2ee_private_key";

    static final String ACTION_STATUS_CHANGED = "app.phonelink.client.STATUS_CHANGED";
    static final String ACTION_CALL_ENDED = "app.phonelink.client.CALL_ENDED";

    final String origin;
    final String apiToken;
    final String username;
    final boolean notifySms;
    final boolean notifyOffline;
    final boolean keepAliveEnabled;
    final String e2eePrivateKey;

    ClientConfig(String origin, String apiToken, String username, boolean notifySms, boolean notifyOffline, boolean keepAliveEnabled) {
        this(origin, apiToken, username, notifySms, notifyOffline, keepAliveEnabled, "");
    }

    ClientConfig(String origin, String apiToken, String username, boolean notifySms, boolean notifyOffline, boolean keepAliveEnabled, String e2eePrivateKey) {
        this.origin = normalizeOrigin(origin);
        this.apiToken = apiToken == null ? "" : apiToken.trim();
        this.username = username == null ? "" : username.trim();
        this.notifySms = notifySms;
        this.notifyOffline = notifyOffline;
        this.keepAliveEnabled = keepAliveEnabled;
        this.e2eePrivateKey = e2eePrivateKey == null ? "" : e2eePrivateKey.trim();
    }

    boolean isReady() {
        return !origin.isEmpty() && !apiToken.isEmpty();
    }

    String buildWsUrl() {
        if (origin.startsWith("https://")) {
            return "wss://" + origin.substring("https://".length()) + "/ws/client";
        }
        if (origin.startsWith("http://")) {
            return "ws://" + origin.substring("http://".length()) + "/ws/client";
        }
        return "wss://" + origin + "/ws/client";
    }

    String buildWebUrl(String path, String hostId, boolean autoAnswer) {
        String cleanPath = (path == null || path.isEmpty()) ? "/" : (path.startsWith("/") ? path : "/" + path);
        Uri.Builder b = Uri.parse(origin + cleanPath).buildUpon();
        if (hostId != null && !hostId.isEmpty()) {
            b.appendQueryParameter("host", hostId);
        }
        if (autoAnswer) {
            b.appendQueryParameter("autoAnswer", "1");
        }
        return b.build().toString();
    }

    void syncWebViewCookie() {
        if (!isReady()) return;
        try {
            CookieManager cm = CookieManager.getInstance();
            cm.setAcceptCookie(true);
            StringBuilder cookie = new StringBuilder("phonelink_session=")
                .append(Uri.encode(apiToken))
                .append("; Path=/; SameSite=Lax; Max-Age=31536000");
            if (origin.startsWith("https://")) {
                cookie.append("; Secure");
            }
            cm.setCookie(origin, cookie.toString());
            cm.flush();
        } catch (Exception ignored) {
        }
    }

    static void clearWebViewCookie(String origin) {
        try {
            CookieManager cm = CookieManager.getInstance();
            if (origin != null && !origin.isEmpty()) {
                cm.setCookie(origin, "phonelink_session=; Path=/; Max-Age=0");
            }
            cm.flush();
        } catch (Exception ignored) {
        }
    }

    static ClientConfig load(Context ctx) {
        SharedPreferences sp = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        String origin = sp.getString(KEY_ORIGIN, BuildConfig.DEFAULT_ORIGIN);
        String token = sp.getString(KEY_TOKEN, BuildConfig.DEFAULT_API_TOKEN);
        String username = sp.getString(KEY_USERNAME, "");
        boolean notifySms = sp.getBoolean(KEY_SMS_NOTIFY, true);
        boolean notifyOffline = sp.getBoolean(KEY_OFFLINE_NOTIFY, true);
        boolean keepAliveEnabled = sp.getBoolean(KEY_KEEPALIVE_ENABLED, true);
        String e2eePrivateKey = sp.getString(KEY_E2EE_PRIVATE_KEY, "");
        return new ClientConfig(origin, token, username, notifySms, notifyOffline, keepAliveEnabled, e2eePrivateKey);
    }

    static void save(Context ctx, String origin, String apiToken, String username, boolean notifySms, boolean notifyOffline) {
        SharedPreferences sp = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        sp.edit()
            .putString(KEY_ORIGIN, normalizeOrigin(origin))
            .putString(KEY_TOKEN, apiToken == null ? "" : apiToken.trim())
            .putString(KEY_USERNAME, username == null ? "" : username.trim())
            .putBoolean(KEY_SMS_NOTIFY, notifySms)
            .putBoolean(KEY_OFFLINE_NOTIFY, notifyOffline)
            .apply();
    }

    static void setKeepAliveEnabled(Context ctx, boolean enabled) {
        SharedPreferences sp = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        sp.edit().putBoolean(KEY_KEEPALIVE_ENABLED, enabled).apply();
    }

    static void saveNotificationPrefs(Context ctx, boolean notifySms, boolean notifyOffline) {
        SharedPreferences sp = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        sp.edit()
            .putBoolean(KEY_SMS_NOTIFY, notifySms)
            .putBoolean(KEY_OFFLINE_NOTIFY, notifyOffline)
            .apply();
    }

    static void setE2eePrivateKey(Context ctx, String key) {
        SharedPreferences sp = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        sp.edit().putString(KEY_E2EE_PRIVATE_KEY, key == null ? "" : key.trim()).apply();
    }

    static void clearAuth(Context ctx) {
        SharedPreferences sp = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        sp.edit().putString(KEY_TOKEN, "").putString(KEY_USERNAME, "").apply();
    }

    static String normalizeOrigin(String raw) {
        if (raw == null) return "";
        String s = raw.trim();
        while (s.endsWith("/")) {
            s = s.substring(0, s.length() - 1);
        }
        if (!s.isEmpty() && !s.startsWith("https://") && !s.startsWith("http://")) {
            s = "https://" + s;
        }
        return s;
    }
}
