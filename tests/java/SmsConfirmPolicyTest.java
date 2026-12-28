public class SmsConfirmPolicyTest {
    public static void main(String[] args) {
        testAllowedDialogPackages();
        testKnownSmsConfirmActivities();
        testCoreNumberNormalizationAndMatching();
        testEligibleConfirmDialog();
        testButtonClassificationAndPriority();
        System.out.println("SmsConfirmPolicyTest PASSED (packages, activities, number matching, dialog guard, button priority)");
    }

    private static void assertEq(Object actual, Object expected, String msg) {
        if (expected == null ? actual != null : !expected.equals(actual)) {
            throw new AssertionError(msg + " | expected=" + expected + " actual=" + actual);
        }
    }

    private static void assertTrue(boolean cond, String msg) {
        if (!cond) throw new AssertionError("Expected true: " + msg);
    }

    private static void assertFalse(boolean cond, String msg) {
        if (cond) throw new AssertionError("Expected false: " + msg);
    }

    private static void testAllowedDialogPackages() {
        String[] allowed = {
            "com.miui.securitycenter",
            "com.android.phone",
            "com.android.permissioncontroller",
            "com.google.android.permissioncontroller",
            "com.coloros.safecenter",
            "com.oplus.safecenter",
            "com.oplus.securitypermission",
            "com.coloros.securitypermission",
            "com.vivo.permissionmanager",
            "com.iqoo.secure",
            "com.huawei.systemmanager",
            "com.hihonor.systemmanager",
            "android"
        };
        for (String pkg : allowed) {
            assertTrue(SmsConfirmPolicy.isAllowedDialogPackage(pkg), "allowed package: " + pkg);
        }

        String[] denied = {
            null,
            "",
            "com.android.mms",
            "com.google.android.apps.messaging",
            "com.android.settings",
            "com.android.stk",
            "com.miui.home",
            "com.example.untrusted"
        };
        for (String pkg : denied) {
            assertFalse(SmsConfirmPolicy.isAllowedDialogPackage(pkg), "denied package: " + pkg);
        }
    }

    private static void testKnownSmsConfirmActivities() {
        assertTrue(
            SmsConfirmPolicy.isKnownSmsConfirmActivity(
                "com.miui.securitycenter",
                "com.miui.permcenter.ctaverify.SendSmsVerificationActivity"
            ),
            "HyperOS SendSmsVerificationActivity"
        );
        assertTrue(
            SmsConfirmPolicy.isKnownSmsConfirmActivity(
                "com.miui.securitycenter",
                ".permcenter.ctaverify.SendSmsVerificationActivity"
            ),
            "HyperOS short class name"
        );
        assertTrue(
            SmsConfirmPolicy.isKnownSmsConfirmActivity(
                "com.android.phone",
                "com.android.phone.SmsShortCodeConfirmationActivity"
            ),
            "AOSP phone short code confirmation"
        );
        assertTrue(
            SmsConfirmPolicy.isKnownSmsConfirmActivity(
                "com.oplus.safecenter",
                "com.oplus.safecenter.permission.SmsPermissionDialogActivity"
            ),
            "Oplus permission dialog"
        );
        assertTrue(
            SmsConfirmPolicy.isKnownSmsConfirmActivity(
                "com.vivo.permissionmanager",
                "com.vivo.permissionmanager.activity.SmsVerifyDialogActivity"
            ),
            "vivo permission verify dialog"
        );
        assertTrue(
            SmsConfirmPolicy.isKnownSmsConfirmActivity(
                "com.android.permissioncontroller",
                "com.android.permissioncontroller.permission.ui.GrantPermissionsActivity"
            ),
            "PermissionController grant dialog"
        );

        // Non-dialog activities in allowed packages must NOT trigger
        assertFalse(
            SmsConfirmPolicy.isKnownSmsConfirmActivity(
                "com.miui.securitycenter",
                "com.miui.securityscan.MainActivity"
            ),
            "MIUI security center home must not trigger"
        );
        assertFalse(
            SmsConfirmPolicy.isKnownSmsConfirmActivity(
                "com.android.phone",
                "com.android.phone.settings.MultiSimInfoEditorActivity"
            ),
            "SIM editor activity must not trigger"
        );
        assertFalse(
            SmsConfirmPolicy.isKnownSmsConfirmActivity(
                "com.android.mms",
                "com.android.mms.ui.SendSmsActivity"
            ),
            "SMS app activity must not trigger"
        );
        assertFalse(
            SmsConfirmPolicy.isKnownSmsConfirmActivity(
                "android",
                "com.android.internal.app.ResolverActivity"
            ),
            "Generic android resolver must not trigger"
        );
        assertFalse(
            SmsConfirmPolicy.isKnownSmsConfirmActivity(null, "SendSmsVerificationActivity"),
            "null package must not trigger"
        );
    }

    private static void testCoreNumberNormalizationAndMatching() {
        assertEq(SmsConfirmPolicy.normalizeCoreNumber("106900001234"), "106900001234", "service number");
        assertEq(SmsConfirmPolicy.normalizeCoreNumber("+86 138 0013 8000"), "13800138000", "+86 mobile with spaces");
        assertEq(SmsConfirmPolicy.normalizeCoreNumber("0086-138-0013-8000"), "13800138000", "0086 mobile with dashes");
        assertEq(SmsConfirmPolicy.normalizeCoreNumber("8613800138000"), "13800138000", "86 prefix 13-digit mobile");
        assertEq(SmsConfirmPolicy.normalizeCoreNumber("+44 7700 900123"), "447700900123", "UK international number");
        assertEq(SmsConfirmPolicy.normalizeCoreNumber("10086"), "10086", "short carrier code");

        String hyperOsText = "是否允许「PhoneLink 托管」发送短信 收信人：106900001234 内容：R 取消 确认发送";
        assertTrue(SmsConfirmPolicy.matchesTargetNumber(hyperOsText, "106900001234"), "exact HyperOS recipient");
        assertFalse(SmsConfirmPolicy.matchesTargetNumber(hyperOsText, "106900009999"), "different recipient rejected");
        assertFalse(SmsConfirmPolicy.matchesTargetNumber(hyperOsText, "10690"), "prefix substring must not false-match");

        String spacedMobileDialog = "安全提示：是否允许发送短信至 138 0013 8000？ 取消 确认发送";
        assertTrue(SmsConfirmPolicy.matchesTargetNumber(spacedMobileDialog, "+8613800138000"), "+86 target matches formatted local");
        assertTrue(SmsConfirmPolicy.matchesTargetNumber(spacedMobileDialog, "138-0013-8000"), "dashed target matches spaced local");

        String intlDialog = "Send SMS to +86 138-0013-8000? Cancel Send";
        assertTrue(SmsConfirmPolicy.matchesTargetNumber(intlDialog, "13800138000"), "local target matches +86 formatted dialog");

        String ukDialog = "Allow PhoneLink to send a text message to +447700900123? Deny Allow";
        assertTrue(SmsConfirmPolicy.matchesTargetNumber(ukDialog, "+44 7700 900123"), "UK formatted target matches dialog");

        String shortCodeDialog = "发送短信给 10086 可能会产生费用 取消 允许";
        assertTrue(SmsConfirmPolicy.matchesTargetNumber(shortCodeDialog, "10086"), "short code matches");
        assertFalse(SmsConfirmPolicy.matchesTargetNumber("收信人：1008612345 内容：hi", "10086"), "short code must not match longer number");

        assertFalse(SmsConfirmPolicy.matchesTargetNumber("收信人：12 内容：hi", "12"), "too-short number rejected");
        assertFalse(SmsConfirmPolicy.matchesTargetNumber(hyperOsText, ""), "empty target rejected");
        assertFalse(SmsConfirmPolicy.matchesTargetNumber(hyperOsText, null), "null target rejected");
    }

    private static void testEligibleConfirmDialog() {
        // 1. Real HyperOS CTA verification dialog (with synthetic number)
        String hyperOs = "是否允许「PhoneLink 托管」发送短信 收信人：106900001234 内容：R 取消 确认发送";
        assertTrue(
            SmsConfirmPolicy.isEligibleConfirmDialog("com.miui.securitycenter", hyperOs, "106900001234", "R"),
            "HyperOS CTA dialog is eligible"
        );

        // 2. AOSP premium/short-code charge warning dialog
        String aospShortCode = "PhoneLink would like to send a text message to 10086. This may cause charges on your mobile account. Cancel Send";
        assertTrue(
            SmsConfirmPolicy.isEligibleConfirmDialog("com.android.phone", aospShortCode, "10086", "CXLL"),
            "AOSP short-code charge dialog is eligible"
        );

        // 3. User's own SMS body contains words like "删除" or "付款" - should still be eligible
        String bodyWithSensitiveWord = "是否允许「PhoneLink 托管」发送短信 收信人：13800138000 内容：请帮我删除旧文件并确认付款 取消 确认发送";
        assertTrue(
            SmsConfirmPolicy.isEligibleConfirmDialog("com.miui.securitycenter", bodyWithSensitiveWord, "+8613800138000", "请帮我删除旧文件并确认付款"),
            "SMS body containing sensitive words must not block legitimate dialog"
        );

        // 4. Dangerous system dialog mentioning same number must be rejected
        String dangerousDialog = "是否卸载应用并清除数据？联系号码 13800138000 发送短信验证 取消 确定";
        assertFalse(
            SmsConfirmPolicy.isEligibleConfirmDialog("com.miui.securitycenter", dangerousDialog, "13800138000", "hello"),
            "Dangerous system prompt must be rejected"
        );

        // 4b. Single-char body ("e") must never corrupt dangerous English prompt keywords
        String dangerousEnglish = "Send SMS and delete all data for 13800138000? Cancel Confirm";
        assertFalse(
            SmsConfirmPolicy.isEligibleConfirmDialog("com.miui.securitycenter", dangerousEnglish, "13800138000", "e"),
            "Single-char body must not bypass dangerous keyword scan"
        );

        // 4c. Even when body itself contains a dangerous word, a dangerous system prompt is still rejected
        String doubleDangerous = "是否删除系统应用并发送短信 收信人：13800138000 内容：删除 取消 确认发送";
        assertFalse(
            SmsConfirmPolicy.isEligibleConfirmDialog("com.miui.securitycenter", doubleDangerous, "13800138000", "删除"),
            "Dangerous system prompt must still be rejected when body repeats the word"
        );

        // 5. Missing SMS intent keyword (e.g., location/contacts dialog) must be rejected
        String nonSmsDialog = "是否允许应用读取联系人 13800138000 取消 允许";
        assertFalse(
            SmsConfirmPolicy.isEligibleConfirmDialog("com.android.permissioncontroller", nonSmsDialog, "13800138000", "hello"),
            "Non-SMS dialog must be rejected"
        );

        // 6. Wrong target number must be rejected
        assertFalse(
            SmsConfirmPolicy.isEligibleConfirmDialog("com.miui.securitycenter", hyperOs, "13800138000", "R"),
            "Dialog for different recipient must be rejected"
        );

        // 7. Disallowed package must be rejected even if text matches
        assertFalse(
            SmsConfirmPolicy.isEligibleConfirmDialog("com.example.spoof", hyperOs, "106900001234", "R"),
            "Untrusted package must be rejected"
        );
    }

    private static void testButtonClassificationAndPriority() {
        assertTrue(SmsConfirmPolicy.isConfirmButtonText("确认发送"), "确认发送");
        assertTrue(SmsConfirmPolicy.isConfirmButtonText("发送"), "发送");
        assertTrue(SmsConfirmPolicy.isConfirmButtonText("允许"), "允许");
        assertTrue(SmsConfirmPolicy.isConfirmButtonText("始终允许"), "始终允许");
        assertTrue(SmsConfirmPolicy.isConfirmButtonText("仅本次允许"), "仅本次允许");
        assertTrue(SmsConfirmPolicy.isConfirmButtonText("继续发送"), "继续发送");
        assertTrue(SmsConfirmPolicy.isConfirmButtonText("Send"), "Send");
        assertTrue(SmsConfirmPolicy.isConfirmButtonText("Allow"), "Allow");
        assertTrue(SmsConfirmPolicy.isConfirmButtonText("Always allow"), "Always allow");
        assertTrue(SmsConfirmPolicy.isConfirmButtonText("Confirm"), "Confirm");
        assertTrue(SmsConfirmPolicy.isConfirmButtonText("OK"), "OK");

        // Countdown suffix variants used by MIUI/ColorOS/OriginOS
        assertTrue(SmsConfirmPolicy.isConfirmButtonText("确认发送(3s)"), "countdown ASCII s");
        assertTrue(SmsConfirmPolicy.isConfirmButtonText("确认发送（5秒）"), "countdown fullwidth Chinese");
        assertTrue(SmsConfirmPolicy.isConfirmButtonText("允许 (2)"), "countdown plain digits");
        assertTrue(SmsConfirmPolicy.isConfirmButtonText("Send (4s)"), "countdown English");

        // Priority ordering: explicit send > allow > generic confirm
        int pSend = SmsConfirmPolicy.confirmButtonPriority("确认发送");
        int pAllow = SmsConfirmPolicy.confirmButtonPriority("允许");
        int pOk = SmsConfirmPolicy.confirmButtonPriority("确定");
        assertTrue(pSend > 0 && pAllow > pSend && pOk > pAllow,
            "priority ordering send(" + pSend + ") < allow(" + pAllow + ") < ok(" + pOk + ")");

        // Negative & dangerous buttons MUST be rejected
        String[] rejectedButtons = {
            null,
            "",
            "取消",
            "拒绝",
            "禁止",
            "不允许",
            "取消发送",
            "不要发送",
            "放弃",
            "关闭",
            "返回",
            "Cancel",
            "Deny",
            "Reject",
            "Don't allow",
            "Do not send",
            "Never allow",
            "删除",
            "卸载",
            "确定删除",
            "Delete",
            "Uninstall",
            "确认付款"
        };
        for (String label : rejectedButtons) {
            assertFalse(SmsConfirmPolicy.isConfirmButtonText(label), "must reject button: " + label);
            assertEq(SmsConfirmPolicy.confirmButtonPriority(label), -1, "priority -1 for: " + label);
        }

        assertTrue(SmsConfirmPolicy.isNegativeButtonText("取消"), "negative 取消");
        assertTrue(SmsConfirmPolicy.isNegativeButtonText("不允许"), "negative 不允许");
        assertTrue(SmsConfirmPolicy.isNegativeButtonText("Cancel"), "negative Cancel");
        assertTrue(SmsConfirmPolicy.isNegativeButtonText("Don't allow"), "negative Don't allow");
        assertFalse(SmsConfirmPolicy.isNegativeButtonText("确认发送"), "positive not negative");
    }
}
