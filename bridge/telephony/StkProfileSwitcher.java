import android.app.Instrumentation;
import android.app.UiAutomation;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.provider.Settings;
import android.view.accessibility.AccessibilityNodeInfo;
import java.util.*;

/**
 * Guarded BeeSIM / STK UI profile switcher running inside the existing privileged instrumentation process.
 * Launches SIM info directly by subId/slot from launcher, follows exact verified BeeSIM STK states:
 *   SIM Info -> USIM卡应用 -> eSIM Manage管理 -> eSIM列表 -> exact ICCID -> 启用Enable -> Option Done!确定 -> Refresh刷新
 * Never blind-clicks coordinates, never bypasses lockscreen, blocks destructive menu items,
 * and never clicks unrelated confirmation dialogs.
 */
final class StkProfileSwitcher {
    private static final Set<String> ALLOWED_PACKAGES = new HashSet<>(Arrays.asList(
        "com.android.stk",
        "com.android.phone",
        "com.android.settings"
    ));

    private static final String[] DANGEROUS_KEYWORDS = {
        "删除", "移除", "卸载", "下载", "添加", "新增", "重置", "格式化", "覆盖", "清空",
        "恢复出厂", "编辑", "重命名", "修改", "锁定", "关闭disable", "pin", "puk",
        "delete", "remove", "erase", "download", "add", "install", "reset",
        "format", "overwrite", "clear", "wipe", "edit", "rename", "lock", "disable"
    };

    private static final String[] UNRELATED_DIALOG_KEYWORDS = {
        "失败", "错误", "异常", "无法", "超时", "网络", "更新", "权限",
        "error", "failed", "failure", "timeout", "unable", "update", "permission"
    };

    private static final String[] STK_ENTRY_LABELS = {
        "USIM卡应用", "USIM 卡应用", "SIM卡应用", "SIM 卡应用", "SIM Toolkit", "SIM工具包", "卡应用"
    };

    private static final String[] ESIM_MANAGE_LABELS = {
        "eSIM Manage管理", "eSIM Manage", "Profile", "Profiles", "配置文件"
    };

    private static final String[] ESIM_LIST_LABELS = {
        "eSIM列表", "eSIM List", "Profile List", "卡列表"
    };

    private static final String[] ENABLE_ACTION_LABELS = {
        "启用Enable", "启用", "Enable"
    };

    private static final String[] REFRESH_ACTION_LABELS = {
        "Refresh刷新", "Refresh", "刷新"
    };

    static boolean containsDangerousKeyword(String text) {
        if (text == null || text.trim().isEmpty()) return false;
        String lower = text.toLowerCase(Locale.ROOT);
        for (String kw : DANGEROUS_KEYWORDS) {
            if (lower.contains(kw)) return true;
        }
        return false;
    }

    static boolean isRelatedSwitchConfirmation(String dialogText, String cleanTarget) {
        if (dialogText == null || dialogText.trim().isEmpty()) return false;
        if (containsDangerousKeyword(dialogText)) return false;
        String lower = dialogText.toLowerCase(Locale.ROOT);
        for (String kw : UNRELATED_DIALOG_KEYWORDS) {
            if (lower.contains(kw)) return false;
        }
        // BeeSIM verified completion dialog: "启用Enable" + "Option Done!"
        if (lower.contains("option done") && (lower.contains("enable") || lower.contains("启用"))) {
            return true;
        }
        if (cleanTarget != null && !cleanTarget.isEmpty() && lower.contains(cleanTarget.toLowerCase(Locale.ROOT))) {
            return true;
        }
        return false;
    }

    static String switchProfile(
        ShellPlatform platform,
        String targetLabel,
        String expectedIccid,
        int slot,
        int currentSlotSubId,
        long deadlineMs
    ) throws Exception {
        String cleanTarget = (targetLabel != null && !targetLabel.trim().isEmpty())
            ? targetLabel.trim()
            : (expectedIccid != null ? expectedIccid.trim() : "");
        if (cleanTarget.isEmpty()) {
            throw new IllegalArgumentException("缺少目标 STK 菜单项名称或 ICCID");
        }
        if (containsDangerousKeyword(cleanTarget)) {
            throw new IllegalArgumentException("目标名称命中危险操作黑名单，已拒绝执行");
        }
        if (platform.isDeviceLocked()) {
            throw new IllegalStateException("设备已设置密码锁屏，无法执行受保护 STK 界面切卡，请先解锁屏幕或关闭锁屏密码");
        }
        Instrumentation inst = ShellPlatform.instrumentation;
        if (inst == null) {
            throw new IllegalStateException("特权 Instrumentation 不可用");
        }

        synchronized (ShellPlatform.UI_AUTOMATION_LOCK) {
            boolean wasInteractive = platform.isScreenInteractive();
            UiAutomation uia = null;
            try {
                uia = inst.getUiAutomation(0);
                if (uia == null) throw new IllegalStateException("无法获取受保护 UiAutomation 实例");
                ShellPlatform.adoptBaselinePermissions(uia, platform.context);

                // Wake screen and dismiss unsecured swipe keyguard automatically when device has no PIN lock
                ShellPlatform.wakeAndDismissKeyguard(uia, platform, wasInteractive);

                // Always start cleanly from target SIM info page by subId/slot so it works from launcher
                launchSimInfoActivity(platform.context, slot, currentSlotSubId);
                Thread.sleep(1500);

                boolean targetSelected = false;
                boolean enableClicked = false;
                boolean enabledTriggered = false;
                boolean refreshTriggered = false;
                String lastScreen = "none";

                for (int step = 0; step < 30; step++) {
                    if (System.currentTimeMillis() >= deadlineMs) {
                        throw new IllegalStateException("受保护 STK 界面导航超时（停留在：" + lastScreen + "），已安全中止");
                    }
                    if (platform.isDeviceLocked()) {
                        throw new IllegalStateException("切卡过程中设备锁屏，已中止操作");
                    }
                    AccessibilityNodeInfo root = uia.getRootInActiveWindow();
                    if (root == null) {
                        lastScreen = "null-root";
                        Thread.sleep(500);
                        continue;
                    }
                    try {
                        String pkg = root.getPackageName() != null ? root.getPackageName().toString() : "";
                        StringBuilder snapBuf = new StringBuilder();
                        ShellPlatform.collectSubtreeText(root, snapBuf);
                        String allText = snapBuf.toString();
                        String compactText = allText.trim().replaceAll("\\s+", " ");
                        lastScreen = pkg + ":" + (compactText.length() > 80 ? compactText.substring(0, 80) : compactText);

                        if (!ALLOWED_PACKAGES.contains(pkg)) {
                            // If we already confirmed "Option Done!" (enabledTriggered) and STK auto-dismissed back to launcher,
                            // treat as refresh triggered and hand off to TelephonyCore's ICCID activation verification loop.
                            if (enabledTriggered) {
                                return "已启用目标 eSIM 且 STK 会话已结束，交由卡槽核实目标 ICCID（目标：" + expectedIccid + "）";
                            }
                            // Re-launch once if still transitioning from launcher
                            if (step < 3) {
                                launchSimInfoActivity(platform.context, slot, currentSlotSubId);
                                Thread.sleep(1200);
                                continue;
                            }
                            throw new IllegalStateException("前台窗口非受允许的 SIM/STK 界面（当前：" + lastScreen + "），已安全中止");
                        }

                        if ("com.android.stk".equals(pkg)) {
                            // State E-fail: BeeSIM returned explicit failure dialog (e.g. "启用Enable" + "failed")
                            if (allText.toLowerCase(Locale.ROOT).contains("failed")) {
                                AccessibilityNodeInfo okBtn = findAnyExactSafeNode(root, new String[]{"确定", "确认", "OK", "取消"});
                                if (okBtn != null) clickSafe(okBtn);
                                throw new IllegalStateException("BeeSIM STK 返回失败（failed），请重试或检查卡槽状态");
                            }

                            // State E: BeeSIM completion confirmation dialog ("启用Enable" + "Option Done!")
                            if (isRelatedSwitchConfirmation(allText, cleanTarget)) {
                                AccessibilityNodeInfo okBtn = findAnyExactSafeNode(root, new String[]{"确定", "确认", "OK"});
                                if (okBtn != null && clickSafe(okBtn)) {
                                    enabledTriggered = true;
                                    enableClicked = false;
                                    Thread.sleep(1200);
                                    continue;
                                }
                            }

                            // State A: BeeSIM main menu ("eSIM Manage管理" + "Refresh刷新")
                            AccessibilityNodeInfo manageNode = findAnyExactSafeNode(root, ESIM_MANAGE_LABELS);
                            AccessibilityNodeInfo refreshNode = findAnyExactSafeNode(root, REFRESH_ACTION_LABELS);
                            if (manageNode != null || refreshNode != null) {
                                if (enabledTriggered) {
                                    if (refreshNode != null && clickSafe(refreshNode)) {
                                        refreshTriggered = true;
                                        Thread.sleep(1000);
                                        return "已通过受保护 BeeSIM STK 完成启用并触发 Refresh刷新（目标：" + expectedIccid + "）";
                                    }
                                    throw new IllegalStateException("已完成启用但未找到 Refresh刷新 入口");
                                }
                                if (manageNode != null && clickSafe(manageNode)) {
                                    Thread.sleep(1200);
                                    continue;
                                }
                            }

                            // Once enabledTriggered is true, always navigate back to BeeSIM main menu for Refresh
                            // instead of re-entering eSIM列表 or re-clicking targetNode.
                            if (enabledTriggered) {
                                AccessibilityNodeInfo backBtn = findAnyClickableSafeNode(root, new String[]{"返回", "Back", "Navigate up"});
                                if (backBtn != null && clickSafe(backBtn)) {
                                    Thread.sleep(1000);
                                    continue;
                                }
                                uia.performGlobalAction(android.accessibilityservice.AccessibilityService.GLOBAL_ACTION_BACK);
                                Thread.sleep(1000);
                                continue;
                            }

                            // State B: Secondary menu ("eSIM列表")
                            AccessibilityNodeInfo listNode = findAnyExactSafeNode(root, ESIM_LIST_LABELS);
                            if (listNode != null && clickSafe(listNode)) {
                                Thread.sleep(1200);
                                continue;
                            }

                            // State D: Option menu ("启用Enable" / "关闭Disable" / "删除Delete")
                            // CRITICAL: Only click "启用Enable" AFTER we have explicitly selected targetNode in this session!
                            // If StkMenuActivity resumed on a stale Option 2 menu from a previous session,
                            // GLOBAL_ACTION_BACK may not leave it — click "结束会话" or "返回" explicitly.
                            AccessibilityNodeInfo enableNode = findAnyClickableSafeNode(root, ENABLE_ACTION_LABELS);
                            if (enableNode != null) {
                                if (!targetSelected) {
                                    AccessibilityNodeInfo endSession = findAnyClickableSafeNode(root, new String[]{"结束会话", "End session", "返回"});
                                    if (endSession != null && clickSafe(endSession)) {
                                        Thread.sleep(1000);
                                        continue;
                                    }
                                    uia.performGlobalAction(android.accessibilityservice.AccessibilityService.GLOBAL_ACTION_BACK);
                                    Thread.sleep(1000);
                                    continue;
                                }
                                if (!enableClicked) {
                                    if (clickSafe(enableNode)) {
                                        enableClicked = true;
                                        Thread.sleep(1800);
                                        continue;
                                    }
                                } else {
                                    // Still waiting for BeeSIM eUICC to finish enabling and show "Option Done!"
                                    Thread.sleep(900);
                                    continue;
                                }
                            }

                            // If we already clicked Enable and BeeSIM is showing a transitional/loading dialog, wait patiently
                            if (enableClicked) {
                                Thread.sleep(900);
                                continue;
                            }

                            // State C: eSIM profile list (items are 20-digit ICCIDs; active item has '>' prefix)
                            AccessibilityNodeInfo alreadyActive = findExactSafeNode(root, ">" + expectedIccid);
                            if (alreadyActive != null) {
                                enabledTriggered = true;
                                uia.performGlobalAction(android.accessibilityservice.AccessibilityService.GLOBAL_ACTION_BACK);
                                Thread.sleep(1000);
                                continue;
                            }
                            AccessibilityNodeInfo targetNode = findExactSafeNode(root, expectedIccid);
                            if (targetNode == null && !cleanTarget.equals(expectedIccid)) {
                                targetNode = findExactSafeNode(root, cleanTarget);
                            }
                            if (targetNode != null) {
                                if (!clickSafe(targetNode)) {
                                    throw new IllegalStateException("找到目标项「" + expectedIccid + "」但无法安全点击");
                                }
                                targetSelected = true;
                                Thread.sleep(1200);
                                continue;
                            }

                            // Scroll down once if in eSIM list and target not yet visible
                            if (allText.contains("eSIMs") && scrollForward(root)) {
                                Thread.sleep(800);
                                continue;
                            }

                            // If stuck on a submenu or residual dialog, step back
                            AccessibilityNodeInfo dismissBtn = findAnyExactSafeNode(root, new String[]{"确定", "确认", "OK", "取消"});
                            if (dismissBtn != null && clickSafe(dismissBtn)) {
                                Thread.sleep(1000);
                                continue;
                            }
                            if (enabledTriggered) {
                                uia.performGlobalAction(android.accessibilityservice.AccessibilityService.GLOBAL_ACTION_BACK);
                                Thread.sleep(1000);
                                continue;
                            }

                            throw new IllegalStateException("在 USIM 卡应用中未找到目标项「" + expectedIccid + "」，已安全中止");
                        }

                        // Inside com.android.phone / com.android.settings
                        AccessibilityNodeInfo stkEntry = findAnyExactSafeNode(root, STK_ENTRY_LABELS);
                        if (stkEntry != null) {
                            if (!stkEntry.isEnabled()) {
                                // Wait briefly for radio to come up after disabling airplane mode
                                Thread.sleep(1000);
                                continue;
                            }
                            if (clickSafe(stkEntry)) {
                                Thread.sleep(1500);
                                continue;
                            }
                        }

                        // Fallback if landed on MobileNetworkSettings (dual SIM overview): tap target slot card
                        String slotText = slot == 1 ? "卡 2" : "卡 1";
                        String slotAlt = slot == 1 ? "SIM 2" : "SIM 1";
                        AccessibilityNodeInfo slotNode = findAnyExactSafeNode(root, new String[]{slotText, slotAlt, "卡" + (slot + 1)});
                        if (slotNode != null && clickSafe(slotNode)) {
                            Thread.sleep(1200);
                            continue;
                        }
                    } finally {
                        root.recycle();
                    }
                    Thread.sleep(800);
                }
                if (refreshTriggered) {
                    return "已通过受保护 BeeSIM STK 完成切卡与刷新";
                }
                throw new IllegalStateException("未能完成 BeeSIM STK 切卡导航（目标：" + expectedIccid + "，停留在：" + lastScreen + "），已安全中止");
            } finally {
                if (uia != null) {
                    try {
                        ShellPlatform.runShellCommand(uia, "input keyevent KEYCODE_HOME");
                    } catch (Throwable ignored) {}
                    if (!wasInteractive) {
                        try {
                            ShellPlatform.sleepScreen(uia);
                        } catch (Throwable ignored) {}
                    }
                }
                ShellPlatform.releaseAccessibilityAutomation(uia);
            }
        }
    }

    private static void launchSimInfoActivity(Context ctx, int slot, int subId) {
        // Priority 1: Direct MultiSimInfoEditorActivity with official SUB_ID & slot extras (MIUI/HyperOS verified)
        try {
            Intent direct = new Intent();
            direct.setComponent(new ComponentName("com.android.phone", "com.android.phone.settings.MultiSimInfoEditorActivity"));
            direct.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TASK);
            if (subId > 0) {
                direct.putExtra("android.provider.extra.SUB_ID", subId);
                direct.putExtra("android.telephony.extra.SUBSCRIPTION_INDEX", subId);
            }
            direct.putExtra("slot_id", slot);
            direct.putExtra("sim_slot_id", slot);
            ctx.startActivity(direct);
            return;
        } catch (Exception ignored) {}

        // Priority 2: Official Settings.ACTION_NETWORK_OPERATOR_SETTINGS with EXTRA_SUB_ID
        Intent official = new Intent(Settings.ACTION_NETWORK_OPERATOR_SETTINGS);
        official.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        if (subId > 0) {
            official.putExtra("android.provider.extra.SUB_ID", subId);
        }
        ctx.startActivity(official);
    }

    private static boolean scrollForward(AccessibilityNodeInfo node) {
        if (node == null) return false;
        if (node.isScrollable() && node.performAction(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD)) {
            return true;
        }
        for (int i = 0; i < node.getChildCount(); i++) {
            if (scrollForward(node.getChild(i))) return true;
        }
        return false;
    }

    private static AccessibilityNodeInfo findAnyExactSafeNode(AccessibilityNodeInfo root, String[] candidates) {
        for (String c : candidates) {
            AccessibilityNodeInfo found = findExactSafeNode(root, c);
            if (found != null) return found;
        }
        return null;
    }

    private static AccessibilityNodeInfo findAnyClickableSafeNode(AccessibilityNodeInfo root, String[] candidates) {
        for (String c : candidates) {
            AccessibilityNodeInfo found = findClickableExactSafeNode(root, c);
            if (found != null) return found;
        }
        return null;
    }

    private static AccessibilityNodeInfo findClickableExactSafeNode(AccessibilityNodeInfo node, String target) {
        if (node == null) return null;
        String text = node.getText() != null ? node.getText().toString().trim() : "";
        String desc = node.getContentDescription() != null ? node.getContentDescription().toString().trim() : "";
        if ((text.equalsIgnoreCase(target) || desc.equalsIgnoreCase(target))
            && !containsDangerousKeyword(text) && !containsDangerousKeyword(desc)
            && hasClickableAncestor(node)) {
            return node;
        }
        for (int i = 0; i < node.getChildCount(); i++) {
            AccessibilityNodeInfo found = findClickableExactSafeNode(node.getChild(i), target);
            if (found != null) return found;
        }
        return null;
    }

    private static boolean hasClickableAncestor(AccessibilityNodeInfo node) {
        AccessibilityNodeInfo cur = node;
        for (int depth = 0; depth < 6 && cur != null; depth++) {
            if (cur.isClickable() && cur.isEnabled()) return true;
            cur = cur.getParent();
        }
        return false;
    }

    private static AccessibilityNodeInfo findExactSafeNode(AccessibilityNodeInfo node, String target) {
        if (node == null) return null;
        String text = node.getText() != null ? node.getText().toString().trim() : "";
        String desc = node.getContentDescription() != null ? node.getContentDescription().toString().trim() : "";
        if ((text.equalsIgnoreCase(target) || desc.equalsIgnoreCase(target))
            && !containsDangerousKeyword(text) && !containsDangerousKeyword(desc)) {
            return node;
        }
        for (int i = 0; i < node.getChildCount(); i++) {
            AccessibilityNodeInfo child = node.getChild(i);
            AccessibilityNodeInfo found = findExactSafeNode(child, target);
            if (found != null) return found;
        }
        return null;
    }

    private static boolean clickSafe(AccessibilityNodeInfo node) {
        AccessibilityNodeInfo cur = node;
        for (int depth = 0; depth < 6 && cur != null; depth++) {
            String t = cur.getText() != null ? cur.getText().toString() : "";
            String d = cur.getContentDescription() != null ? cur.getContentDescription().toString() : "";
            if (containsDangerousKeyword(t) || containsDangerousKeyword(d)) return false;
            if (cur.isClickable() && cur.isEnabled()) {
                return cur.performAction(AccessibilityNodeInfo.ACTION_CLICK);
            }
            cur = cur.getParent();
        }
        return false;
    }
}
