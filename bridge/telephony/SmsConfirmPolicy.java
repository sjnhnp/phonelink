import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Pure-Java safety policy for identifying and validating system SMS send confirmation dialogs
 * (e.g. HyperOS/MIUI CTA SendSmsVerificationActivity, AOSP short-code confirmation, OEM permission dialogs).
 * Keeps matching logic deterministic and directly unit-testable without Android runtime dependencies.
 */
final class SmsConfirmPolicy {
    private static final Set<String> SECURITY_AND_PERMISSION_PACKAGES = new HashSet<>(Arrays.asList(
        "com.miui.securitycenter",
        "com.android.permissioncontroller",
        "com.google.android.permissioncontroller",
        "com.coloros.safecenter",
        "com.oplus.safecenter",
        "com.oplus.securitypermission",
        "com.coloros.securitypermission",
        "com.vivo.permissionmanager",
        "com.iqoo.secure",
        "com.huawei.systemmanager",
        "com.hihonor.systemmanager"
    ));

    private static final Set<String> ALLOWED_DIALOG_PACKAGES;
    static {
        Set<String> pkgs = new HashSet<>(SECURITY_AND_PERMISSION_PACKAGES);
        pkgs.add("com.android.phone");
        pkgs.add("android");
        ALLOWED_DIALOG_PACKAGES = Collections.unmodifiableSet(pkgs);
    }

    private static final String[] EXPLICIT_SMS_ACTIVITY_TOKENS = {
        "sendsms", "smsverify", "smsconfirm", "smspermission",
        "ctaverify", "shortcode", "smsusage", "premiumsms"
    };

    private static final String[] GENERIC_PERMISSION_DIALOG_TOKENS = {
        "perm", "verify", "confirm", "dialog", "alert", "grant", "cta", "sms", "intercept", "warning"
    };

    private static final String[] SMS_INTENT_KEYWORDS = {
        "短信", "发信", "彩信", "收信人", "发送至", "发送信息",
        "sms", "text message", "send message", "messaging", "short code", "premium sms"
    };

    // Destructive or unrelated high-risk system prompts that must never be confirmed.
    // Deliberately excludes billing/charge warnings ("费用"/"charges") because AOSP short-code dialogs include them.
    private static final String[] DANGEROUS_KEYWORDS = {
        "删除", "卸载", "清除数据", "清空", "格式化", "恢复出厂", "重置",
        "刷机", "bootloader", "root", "支付", "付款", "转账", "购买",
        "开通会员", "安装应用", "更新系统", "关闭保护", "停用", "注销",
        "delete", "uninstall", "erase", "format", "factory reset", "wipe",
        "payment", "purchase", "transfer", "install app", "deactivate"
    };

    private static final String[] NEGATIVE_BUTTON_KEYWORDS = {
        "取消", "拒绝", "禁止", "不允许", "不要", "放弃", "拦截", "关闭", "返回",
        "cancel", "deny", "reject", "don't", "do not", "never", "block", "refuse", "close", "back"
    };

    private static final Set<String> PRIORITY_1_SEND_BUTTONS = new HashSet<>(Arrays.asList(
        "确认发送", "继续发送", "仍然发送", "发送",
        "confirm send", "send anyway", "send"
    ));

    private static final Set<String> PRIORITY_2_ALLOW_BUTTONS = new HashSet<>(Arrays.asList(
        "始终允许", "允许本次", "仅本次允许", "允许",
        "always allow", "allow once", "allow"
    ));

    private static final Set<String> PRIORITY_3_CONFIRM_BUTTONS = new HashSet<>(Arrays.asList(
        "确认", "确定", "confirm", "ok"
    ));

    private static final Pattern COUNTDOWN_SUFFIX = Pattern.compile(
        "\\s*(?:\\(\\s*\\d+\\s*[sS秒]?\\s*\\)|（\\s*\\d+\\s*[sS秒]?\\s*）)\\s*$"
    );

    private static final Pattern PURE_DIGIT_RUN = Pattern.compile("[0-9]{3,}");
    private static final Pattern FORMATTED_NUMBER_TOKEN = Pattern.compile(
        "(?<![0-9A-Za-z])[+(]?[0-9](?:[ \\u00A0\\-()]?[0-9]){2,24}(?![0-9A-Za-z])"
    );

    private SmsConfirmPolicy() {}

    static boolean isAllowedDialogPackage(String packageName) {
        return packageName != null && ALLOWED_DIALOG_PACKAGES.contains(packageName);
    }

    static boolean isKnownSmsConfirmActivity(String packageName, String className) {
        if (packageName == null || packageName.isEmpty() || className == null || className.isEmpty()) {
            return false;
        }
        String lowerCls = className.toLowerCase(Locale.ROOT);
        if ("android".equals(packageName)) {
            for (String token : EXPLICIT_SMS_ACTIVITY_TOKENS) {
                if (lowerCls.contains(token)) return true;
            }
            return false;
        }
        if ("com.android.phone".equals(packageName)) {
            for (String token : EXPLICIT_SMS_ACTIVITY_TOKENS) {
                if (lowerCls.contains(token)) return true;
            }
            return lowerCls.contains("sms") && (lowerCls.contains("dialog") || lowerCls.contains("confirm") || lowerCls.contains("verify"));
        }
        if (!SECURITY_AND_PERMISSION_PACKAGES.contains(packageName)) {
            return false;
        }
        for (String token : EXPLICIT_SMS_ACTIVITY_TOKENS) {
            if (lowerCls.contains(token)) return true;
        }
        for (String token : GENERIC_PERMISSION_DIALOG_TOKENS) {
            if (lowerCls.contains(token)) return true;
        }
        return false;
    }

    static String normalizeCoreNumber(String number) {
        if (number == null) return "";
        String trimmed = number.trim();
        if (trimmed.isEmpty()) return "";

        boolean hadPlus = trimmed.startsWith("+");
        StringBuilder digits = new StringBuilder(trimmed.length());
        StringBuilder alnum = new StringBuilder(trimmed.length());
        for (int i = 0; i < trimmed.length(); i++) {
            char c = trimmed.charAt(i);
            if (c >= '0' && c <= '9') {
                digits.append(c);
                alnum.append(c);
            } else if ((c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z')) {
                alnum.append(Character.toLowerCase(c));
            }
        }

        if (alnum.length() == 0) return "";
        if (digits.length() != alnum.length()) {
            return alnum.toString();
        }

        String d = digits.toString();
        if (d.startsWith("0086") && d.length() >= 9) {
            return d.substring(4);
        }
        if (hadPlus && d.startsWith("86") && d.length() >= 7) {
            return d.substring(2);
        }
        if (d.startsWith("86") && d.length() == 13 && d.charAt(2) == '1') {
            return d.substring(2);
        }
        if (d.startsWith("00") && d.length() >= 9) {
            return d.substring(2);
        }
        return d;
    }

    static boolean matchesTargetNumber(String windowText, String targetNumber) {
        if (windowText == null || windowText.isEmpty()) return false;
        String targetCore = normalizeCoreNumber(targetNumber);
        if (targetCore.length() < 3) return false;

        boolean numericTarget = isAllDigits(targetCore);
        if (!numericTarget) {
            String compactWindow = windowText.toLowerCase(Locale.ROOT).replaceAll("[^0-9a-z]+", " ");
            for (String token : compactWindow.split("\\s+")) {
                if (token.equals(targetCore)) return true;
            }
            return false;
        }

        String targetRawDigits = digitsOnly(targetNumber);

        Matcher pure = PURE_DIGIT_RUN.matcher(windowText);
        while (pure.find()) {
            String candidate = pure.group();
            if (sameNumber(candidate, targetCore, targetRawDigits)) return true;
        }

        Matcher formatted = FORMATTED_NUMBER_TOKEN.matcher(windowText);
        while (formatted.find()) {
            String candidate = formatted.group();
            if (sameNumber(candidate, targetCore, targetRawDigits)) return true;
        }
        return false;
    }

    private static boolean sameNumber(String candidateRaw, String targetCore, String targetRawDigits) {
        String candCore = normalizeCoreNumber(candidateRaw);
        if (candCore.length() < 3) return false;
        if (candCore.equals(targetCore)) return true;
        String candDigits = digitsOnly(candidateRaw);
        if (!targetRawDigits.isEmpty() && candDigits.equals(targetRawDigits)) return true;
        return false;
    }

    private static boolean isAllDigits(String s) {
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c < '0' || c > '9') return false;
        }
        return !s.isEmpty();
    }

    private static String digitsOnly(String s) {
        if (s == null) return "";
        StringBuilder sb = new StringBuilder(s.length());
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c >= '0' && c <= '9') sb.append(c);
        }
        return sb.toString();
    }

    static boolean containsSmsIntentKeyword(String text) {
        if (text == null || text.trim().isEmpty()) return false;
        String lower = text.toLowerCase(Locale.ROOT);
        for (String kw : SMS_INTENT_KEYWORDS) {
            if (lower.contains(kw)) return true;
        }
        return false;
    }

    static boolean containsDangerousKeyword(String text) {
        if (text == null || text.trim().isEmpty()) return false;
        String lower = text.toLowerCase(Locale.ROOT);
        for (String kw : DANGEROUS_KEYWORDS) {
            if (lower.contains(kw)) return true;
        }
        return false;
    }

    static boolean isNegativeButtonText(String text) {
        if (text == null || text.trim().isEmpty()) return false;
        String lower = normalizeButtonLabel(text);
        for (String kw : NEGATIVE_BUTTON_KEYWORDS) {
            if (lower.contains(kw)) return true;
        }
        return false;
    }

    static int confirmButtonPriority(String text) {
        if (text == null || text.trim().isEmpty()) return -1;
        if (containsDangerousKeyword(text) || isNegativeButtonText(text)) return -1;
        String normalized = normalizeButtonLabel(text);
        if (normalized.isEmpty()) return -1;
        if (PRIORITY_1_SEND_BUTTONS.contains(normalized)) return 1;
        if (PRIORITY_2_ALLOW_BUTTONS.contains(normalized)) return 2;
        if (PRIORITY_3_CONFIRM_BUTTONS.contains(normalized)) return 3;
        return -1;
    }

    static boolean isConfirmButtonText(String text) {
        return confirmButtonPriority(text) > 0;
    }

    private static String normalizeButtonLabel(String raw) {
        String trimmed = raw.trim();
        String stripped = COUNTDOWN_SUFFIX.matcher(trimmed).replaceFirst("");
        return stripped.trim().replaceAll("\\s+", " ").toLowerCase(Locale.ROOT);
    }

    static boolean isEligibleConfirmDialog(String packageName, String windowText, String targetNumber, String messageBody) {
        if (!isAllowedDialogPackage(packageName)) return false;
        if (windowText == null || windowText.trim().isEmpty()) return false;
        if (!containsSmsIntentKeyword(windowText)) return false;
        if (!matchesTargetNumber(windowText, targetNumber)) return false;

        // Only strip a single occurrence of the outgoing SMS body when the body itself contains a
        // dangerous keyword, preventing single-char bodies (like "e" or "R") from corrupting prompt words
        // while allowing legitimate user messages (e.g. "please delete the draft").
        String promptOnly = windowText;
        if (messageBody != null) {
            String trimmedBody = messageBody.trim();
            if (trimmedBody.length() >= 2 && containsDangerousKeyword(trimmedBody)) {
                promptOnly = promptOnly.replaceFirst(Pattern.quote(trimmedBody), " ");
            }
        }
        return !containsDangerousKeyword(promptOnly);
    }
}
