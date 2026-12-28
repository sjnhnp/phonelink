import android.app.Activity;
import android.app.Instrumentation;
import android.app.UiAutomation;
import android.content.ComponentName;
import android.view.accessibility.AccessibilityNodeInfo;
import android.view.accessibility.AccessibilityWindowInfo;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.Consumer;

/**
 * Asynchronous guard for system SMS send confirmation dialogs (e.g. MIUI/HyperOS CTA
 * SendSmsVerificationActivity, AOSP short-code confirmation, OEM permission prompts).
 *
 * - Exits silently without waking the screen whenever normal sent receipts arrive quickly.
 * - Shares ShellPlatform.UI_AUTOMATION_LOCK with StkProfileSwitcher to prevent UiAutomation races.
 * - Verifies package allowlist, SMS intent text, target recipient number, and button safety via SmsConfirmPolicy.
 * - Reports a clear sent failure if a credential/PIN lockscreen blocks handling a detected confirmation dialog.
 */
final class SmsConfirmGuard {
    static final long GUARD_WINDOW_MS = 7_500L;
    static final long FALLBACK_WAKE_DELAY_MS = 1_200L;
    static final long PASSIVE_POLL_MS = 150L;
    static final long ACTIVE_POLL_MS = 250L;
    static final long CLICK_COOLDOWN_MS = 800L;
    static final long POST_CLICK_WAIT_MS = 500L;
    static final int FALLBACK_MAX_EMPTY_POLLS = 6;
    private static final String LOCK_BLOCKED_ERROR =
        "托管机已设置密码锁屏，阻挡了系统短信发送确认弹窗，请先解锁屏幕或关闭锁屏密码";

    private static final ExecutorService EXECUTOR = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "sms-confirm-guard");
        t.setDaemon(true);
        return t;
    });

    static final class Tracker {
        final String id;
        final String number;
        final String body;
        final int totalParts;
        private final Set<Integer> sentParts = new HashSet<>();
        private boolean failed;

        Tracker(String id, String number, String body, int totalParts) {
            this.id = id;
            this.number = number == null ? "" : number;
            this.body = body == null ? "" : body;
            this.totalParts = Math.max(1, totalParts);
        }

        synchronized void markPartSent(int part, int resultCode) {
            sentParts.add(part);
            if (resultCode != Activity.RESULT_OK) {
                failed = true;
            }
            notifyAll();
        }

        synchronized boolean anySent() {
            return failed || !sentParts.isEmpty();
        }

        synchronized boolean isDone() {
            return failed || sentParts.size() >= totalParts;
        }

        synchronized boolean awaitDone(long timeoutMs) throws InterruptedException {
            if (isDone()) return true;
            if (timeoutMs <= 0) return false;
            long end = System.currentTimeMillis() + timeoutMs;
            while (!isDone()) {
                long remaining = end - System.currentTimeMillis();
                if (remaining <= 0) return false;
                wait(remaining);
            }
            return true;
        }
    }

    private SmsConfirmGuard() {}

    static void launchAsync(
        ShellPlatform platform,
        Tracker tracker,
        Consumer<String> onLockBlocked,
        Runnable onComplete
    ) {
        if (platform == null || tracker == null) {
            if (onComplete != null) onComplete.run();
            return;
        }
        EXECUTOR.execute(() -> {
            try {
                runGuard(platform, tracker, onLockBlocked);
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            } catch (Throwable error) {
                System.err.println("SmsConfirmGuard error for " + tracker.id + ": " + TelephonyCore.error(error));
            } finally {
                if (onComplete != null) {
                    try { onComplete.run(); } catch (Throwable ignored) {}
                }
            }
        });
    }

    private static void runGuard(
        ShellPlatform platform,
        Tracker tracker,
        Consumer<String> onLockBlocked
    ) throws InterruptedException {
        if (tracker.isDone()) return;

        long startMs = System.currentTimeMillis();
        long deadlineMs = startMs + GUARD_WINDOW_MS;
        boolean detectedKnownDialog = false;

        // Phase 1: Passive observation without waking the screen or touching UiAutomation.
        while (!tracker.isDone()) {
            long now = System.currentTimeMillis();
            if (now >= deadlineMs) return;

            if (isKnownDialogOnTop(platform)) {
                detectedKnownDialog = true;
                break;
            }
            if (!tracker.anySent() && (now - startMs) >= FALLBACK_WAKE_DELAY_MS) {
                break;
            }
            long waitMs = Math.min(PASSIVE_POLL_MS, deadlineMs - now);
            if (tracker.awaitDone(waitMs)) return;
        }

        if (tracker.isDone()) return;

        // Credential/PIN lockscreen cannot be dismissed automatically.
        if (platform.isDeviceLocked()) {
            if (detectedKnownDialog) {
                notifyLockBlocked(onLockBlocked);
                return;
            }
            // Fallback delay hit while device is PIN-locked: keep watching passively in case a known
            // SMS confirmation Activity actually appears, avoiding false errors on slow carrier sends.
            while (!tracker.isDone() && System.currentTimeMillis() < deadlineMs) {
                if (isKnownDialogOnTop(platform)) {
                    notifyLockBlocked(onLockBlocked);
                    return;
                }
                long remaining = deadlineMs - System.currentTimeMillis();
                if (tracker.awaitDone(Math.min(PASSIVE_POLL_MS, remaining))) return;
            }
            return;
        }

        // Phase 2: Acquire shared UiAutomation lock, wake if needed, verify and confirm dialog.
        String lockBlockedError = null;
        synchronized (ShellPlatform.UI_AUTOMATION_LOCK) {
            if (tracker.isDone() || System.currentTimeMillis() >= deadlineMs) return;
            if (platform.isDeviceLocked()) {
                if (detectedKnownDialog || isKnownDialogOnTop(platform)) {
                    lockBlockedError = LOCK_BLOCKED_ERROR;
                }
            } else {
                Instrumentation inst = ShellPlatform.instrumentation;
                if (inst == null) return;

                boolean wasInteractive = platform.isScreenInteractive();
                boolean wokeScreen = false;
                boolean clicked = false;
                long lastClickAt = 0L;
                int emptyPolls = 0;
                UiAutomation uia = null;

                try {
                    uia = inst.getUiAutomation(0);
                    if (uia == null) return;
                    ShellPlatform.adoptBaselinePermissions(uia, platform.context);

                    if (!wasInteractive || platform.isKeyguardShowing()) {
                        ShellPlatform.wakeAndDismissKeyguard(uia, platform, wasInteractive);
                        wokeScreen = !wasInteractive;
                    }

                    while (!tracker.isDone() && System.currentTimeMillis() < deadlineMs) {
                        if (platform.isDeviceLocked()) {
                            if (detectedKnownDialog || isKnownDialogOnTop(platform)) {
                                lockBlockedError = LOCK_BLOCKED_ERROR;
                            }
                            break;
                        }

                        if (!detectedKnownDialog && isKnownDialogOnTop(platform)) {
                            detectedKnownDialog = true;
                        }

                        DialogAttempt outcome = inspectAndConfirmDialog(uia, tracker, lastClickAt);
                        if (outcome == DialogAttempt.CLICKED) {
                            clicked = true;
                            lastClickAt = System.currentTimeMillis();
                            emptyPolls = 0;
                            long remaining = deadlineMs - lastClickAt;
                            if (tracker.awaitDone(Math.min(POST_CLICK_WAIT_MS, Math.max(0L, remaining)))) {
                                break;
                            }
                            continue;
                        }
                        if (outcome == DialogAttempt.WAITING_COUNTDOWN || outcome == DialogAttempt.COOLDOWN) {
                            emptyPolls = 0;
                        } else {
                            emptyPolls++;
                            if (!detectedKnownDialog && !clicked && emptyPolls >= FALLBACK_MAX_EMPTY_POLLS) {
                                break;
                            }
                            if (clicked && emptyPolls >= 4) {
                                break;
                            }
                        }

                        long remaining = deadlineMs - System.currentTimeMillis();
                        if (remaining <= 0) break;
                        if (tracker.awaitDone(Math.min(ACTIVE_POLL_MS, remaining))) break;
                    }
                } finally {
                    if (uia != null && wokeScreen) {
                        try {
                            if (clicked && !tracker.isDone()) {
                                tracker.awaitDone(400L);
                            }
                            ShellPlatform.sleepScreen(uia);
                        } catch (Throwable ignored) {}
                    }
                    ShellPlatform.releaseAccessibilityAutomation(uia);
                }
            }
        }

        // Emit outside UI_AUTOMATION_LOCK to avoid lock-order inversion with TelephonyCore synchronized methods.
        if (lockBlockedError != null && !tracker.isDone()) {
            notifyLockBlocked(onLockBlocked, lockBlockedError);
        }
    }

    private static boolean isKnownDialogOnTop(ShellPlatform platform) {
        ComponentName top = platform.getTopActivity();
        return top != null && SmsConfirmPolicy.isKnownSmsConfirmActivity(top.getPackageName(), top.getClassName());
    }

    private static void notifyLockBlocked(Consumer<String> onLockBlocked) {
        notifyLockBlocked(onLockBlocked, LOCK_BLOCKED_ERROR);
    }

    private static void notifyLockBlocked(Consumer<String> onLockBlocked, String message) {
        if (onLockBlocked != null) {
            try { onLockBlocked.accept(message); } catch (Throwable ignored) {}
        }
    }

    private enum DialogAttempt {
        NOT_FOUND,
        WAITING_COUNTDOWN,
        COOLDOWN,
        CLICKED
    }

    private static DialogAttempt inspectAndConfirmDialog(UiAutomation uia, Tracker tracker, long lastClickAt) {
        AccessibilityNodeInfo activeRoot = null;
        try {
            activeRoot = uia.getRootInActiveWindow();
            if (activeRoot != null) {
                DialogAttempt result = tryConfirmInRoot(activeRoot, tracker, lastClickAt);
                if (result != DialogAttempt.NOT_FOUND) return result;
            }
        } catch (Throwable ignored) {
        } finally {
            if (activeRoot != null) {
                try { activeRoot.recycle(); } catch (Throwable ignored) {}
            }
        }

        // Also inspect overlay/system windows in case the ROM renders the SMS confirmation as an AlertDialog window.
        try {
            List<AccessibilityWindowInfo> windows = uia.getWindows();
            if (windows != null) {
                for (AccessibilityWindowInfo window : windows) {
                    if (window == null) continue;
                    AccessibilityNodeInfo root = null;
                    try {
                        root = window.getRoot();
                        if (root == null) continue;
                        String pkg = root.getPackageName() != null ? root.getPackageName().toString() : "";
                        if (!SmsConfirmPolicy.isAllowedDialogPackage(pkg)) continue;
                        DialogAttempt result = tryConfirmInRoot(root, tracker, lastClickAt);
                        if (result != DialogAttempt.NOT_FOUND) return result;
                    } catch (Throwable ignored) {
                    } finally {
                        if (root != null) {
                            try { root.recycle(); } catch (Throwable ignored) {}
                        }
                        try { window.recycle(); } catch (Throwable ignored) {}
                    }
                }
            }
        } catch (Throwable ignored) {}
        return DialogAttempt.NOT_FOUND;
    }

    private static final class ButtonSearch {
        AccessibilityNodeInfo bestClickable;
        int bestPriority = Integer.MAX_VALUE;
        boolean sawDisabledConfirmButton;
        final List<AccessibilityNodeInfo> ownedNodes = new ArrayList<>();

        void recycleOwned() {
            for (AccessibilityNodeInfo node : ownedNodes) {
                try { node.recycle(); } catch (Throwable ignored) {}
            }
            ownedNodes.clear();
            bestClickable = null;
        }
    }

    private static DialogAttempt tryConfirmInRoot(AccessibilityNodeInfo root, Tracker tracker, long lastClickAt) {
        String pkg = root.getPackageName() != null ? root.getPackageName().toString() : "";
        if (!SmsConfirmPolicy.isAllowedDialogPackage(pkg)) return DialogAttempt.NOT_FOUND;

        StringBuilder buf = new StringBuilder();
        ShellPlatform.collectSubtreeText(root, buf);
        String allText = buf.toString();
        if (!SmsConfirmPolicy.isEligibleConfirmDialog(pkg, allText, tracker.number, tracker.body)) {
            return DialogAttempt.NOT_FOUND;
        }

        if (lastClickAt > 0L && (System.currentTimeMillis() - lastClickAt) < CLICK_COOLDOWN_MS) {
            return DialogAttempt.COOLDOWN;
        }

        ButtonSearch search = new ButtonSearch();
        try {
            scanConfirmButtons(root, true, search);
            if (search.bestClickable != null) {
                if (search.bestClickable.performAction(AccessibilityNodeInfo.ACTION_CLICK)) {
                    return DialogAttempt.CLICKED;
                }
            }
            return search.sawDisabledConfirmButton ? DialogAttempt.WAITING_COUNTDOWN : DialogAttempt.NOT_FOUND;
        } finally {
            search.recycleOwned();
        }
    }

    private static void scanConfirmButtons(AccessibilityNodeInfo node, boolean isRoot, ButtonSearch search) {
        if (node == null) return;
        int priority = bestLabelPriority(node);
        if (priority > 0) {
            AccessibilityNodeInfo clickable = findSafeClickableTarget(node, search);
            if (clickable != null) {
                if (priority < search.bestPriority) {
                    search.bestPriority = priority;
                    search.bestClickable = clickable;
                }
            } else {
                search.sawDisabledConfirmButton = true;
            }
        }
        int count = node.getChildCount();
        for (int i = 0; i < count; i++) {
            AccessibilityNodeInfo child = node.getChild(i);
            if (child == null) continue;
            search.ownedNodes.add(child);
            scanConfirmButtons(child, false, search);
        }
    }

    private static int bestLabelPriority(AccessibilityNodeInfo node) {
        String text = node.getText() != null ? node.getText().toString() : "";
        String desc = node.getContentDescription() != null ? node.getContentDescription().toString() : "";
        if (SmsConfirmPolicy.containsDangerousKeyword(text) || SmsConfirmPolicy.containsDangerousKeyword(desc)) {
            return -1;
        }
        if (SmsConfirmPolicy.isNegativeButtonText(text) || SmsConfirmPolicy.isNegativeButtonText(desc)) {
            return -1;
        }
        int pText = SmsConfirmPolicy.confirmButtonPriority(text);
        int pDesc = SmsConfirmPolicy.confirmButtonPriority(desc);
        if (pText > 0 && pDesc > 0) return Math.min(pText, pDesc);
        return pText > 0 ? pText : pDesc;
    }

    private static AccessibilityNodeInfo findSafeClickableTarget(AccessibilityNodeInfo start, ButtonSearch search) {
        AccessibilityNodeInfo cur = start;
        for (int depth = 0; depth < 6 && cur != null; depth++) {
            String t = cur.getText() != null ? cur.getText().toString() : "";
            String d = cur.getContentDescription() != null ? cur.getContentDescription().toString() : "";
            if (SmsConfirmPolicy.containsDangerousKeyword(t) || SmsConfirmPolicy.containsDangerousKeyword(d)) {
                return null;
            }
            if (SmsConfirmPolicy.isNegativeButtonText(t) || SmsConfirmPolicy.isNegativeButtonText(d)) {
                return null;
            }
            if (cur.isClickable() && cur.isEnabled()) {
                return cur;
            }
            AccessibilityNodeInfo parent = cur.getParent();
            if (parent != null) {
                search.ownedNodes.add(parent);
            }
            cur = parent;
        }
        return null;
    }
}
