package app.phonelink.client;

import android.Manifest;
import android.content.Context;
import android.content.pm.PackageManager;
import android.database.Cursor;
import android.provider.ContactsContract;

import org.json.JSONObject;

import java.util.HashMap;
import java.util.Map;

/**
 * Local-only system contacts matcher. Contact names NEVER leave the device.
 */
final class ContactsHelper {
    private static final long CACHE_TTL_MS = 60_000L;
    private static final Object LOCK = new Object();
    private static Map<String, String> cachedMap = new HashMap<>();
    private static long cachedAt = 0L;

    private ContactsHelper() {}

    static String normalizeDigits(String raw) {
        if (raw == null) return "";
        StringBuilder sb = new StringBuilder(raw.length());
        for (int i = 0; i < raw.length(); i++) {
            char c = raw.charAt(i);
            if (c >= '0' && c <= '9') sb.append(c);
        }
        return sb.toString();
    }

    static String stripCountryPrefix(String digits) {
        if (digits.startsWith("0086") && digits.length() > 11) return digits.substring(4);
        if (digits.startsWith("86") && digits.length() > 11) return digits.substring(2);
        return digits;
    }

    private static Map<String, String> loadMap(Context ctx) {
        if (ctx == null) return new HashMap<>();
        if (ctx.checkSelfPermission(Manifest.permission.READ_CONTACTS) != PackageManager.PERMISSION_GRANTED) {
            return new HashMap<>();
        }
        long now = System.currentTimeMillis();
        synchronized (LOCK) {
            if (now - cachedAt < CACHE_TTL_MS && !cachedMap.isEmpty()) {
                return cachedMap;
            }
        }
        Map<String, String> result = new HashMap<>();
        Cursor cursor = null;
        try {
            cursor = ctx.getContentResolver().query(
                ContactsContract.CommonDataKinds.Phone.CONTENT_URI,
                new String[]{
                    ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME,
                    ContactsContract.CommonDataKinds.Phone.NUMBER
                },
                null,
                null,
                null
            );
            if (cursor != null) {
                while (cursor.moveToNext()) {
                    String name = cursor.isNull(0) ? "" : cursor.getString(0).trim();
                    String num = cursor.isNull(1) ? "" : cursor.getString(1).trim();
                    if (name.isEmpty() || num.isEmpty()) continue;
                    String digits = normalizeDigits(num);
                    if (digits.isEmpty()) continue;
                    result.putIfAbsent(digits, name);
                    String stripped = stripCountryPrefix(digits);
                    if (!stripped.isEmpty()) result.putIfAbsent(stripped, name);
                }
            }
        } catch (Throwable ignored) {
        } finally {
            if (cursor != null) try { cursor.close(); } catch (Throwable ignored) {}
        }
        synchronized (LOCK) {
            cachedMap = result;
            cachedAt = now;
        }
        return result;
    }

    static void invalidateCache() {
        synchronized (LOCK) {
            cachedAt = 0L;
        }
    }

    static String lookupName(Context ctx, String number) {
        if (number == null || number.trim().isEmpty()) return "";
        String digits = normalizeDigits(number);
        if (digits.isEmpty()) return "";
        Map<String, String> map = loadMap(ctx);
        if (map.isEmpty()) return "";
        String hit = map.get(digits);
        if (hit != null && !hit.isEmpty()) return hit;
        String stripped = stripCountryPrefix(digits);
        hit = map.get(stripped);
        if (hit != null && !hit.isEmpty()) return hit;
        if (stripped.length() >= 7) {
            String tail = stripped.length() > 11 ? stripped.substring(stripped.length() - 11) : stripped;
            hit = map.get(tail);
            if (hit != null && !hit.isEmpty()) return hit;
        }
        return "";
    }

    static String getContactsMapJson(Context ctx) {
        try {
            Map<String, String> map = loadMap(ctx);
            JSONObject obj = new JSONObject();
            for (Map.Entry<String, String> e : map.entrySet()) {
                obj.put(e.getKey(), e.getValue());
            }
            return obj.toString();
        } catch (Throwable ignored) {
            return "{}";
        }
    }
}
