import android.app.ActivityManager;
import android.app.Instrumentation;
import android.app.KeyguardManager;
import android.app.UiAutomation;
import android.content.*;
import android.database.Cursor;
import android.net.Uri;
import android.os.*;
import android.telephony.SubscriptionInfo;
import android.telephony.SubscriptionManager;
import android.telephony.TelephonyManager;
import android.telephony.ims.ImsManager;
import android.telephony.ims.ImsMmTelManager;
import android.view.accessibility.AccessibilityNodeInfo;
import java.lang.reflect.*;
import java.util.*;
import java.util.function.BiConsumer;
import java.util.function.Consumer;

/** Android 12/13+ shell adapter. No commands or subprocesses are used for business data. */
final class ShellPlatform {
    /**
     * Process-wide mutex for switching Instrumentation UiAutomation flags between baseline
     * (FLAG_DONT_USE_ACCESSIBILITY) and interactive accessibility mode (0).
     * Shared by StkProfileSwitcher and SmsConfirmGuard to prevent concurrent UiAutomation clobbering.
     */
    static final Object UI_AUTOMATION_LOCK = new Object();
    static Context instrumentedContext;
    static Instrumentation instrumentation;
    final String callingPackage;
    final Context context;
    final Object activityManager;
    final Object attribution;
    ShellPlatform() throws Exception {
        if(instrumentedContext==null)throw new SecurityException("Shell permission adoption required");
        context=instrumentedContext;
        callingPackage=context.getPackageName();
        attribution=Build.VERSION.SDK_INT>=31?context.getClass().getMethod("getAttributionSource").invoke(context):null;
        activityManager=Class.forName("android.app.ActivityManager").getMethod("getService").invoke(null);
    }
    interface CursorReader<T> { T read(Cursor cursor) throws Exception; }

    static Object getBinderService(String name, String stubClass) throws Exception {
        IBinder service = (IBinder) Class.forName("android.os.ServiceManager").getMethod("getService", String.class).invoke(null, name);
        if (service == null) return null;
        return Class.forName(stubClass).getMethod("asInterface", IBinder.class).invoke(null, service);
    }

    /** Register precise call listener for a specific subscription ID (multi-SIM safe). */
    Object listenPreciseForSub(int subId, Consumer<int[]> changed, BiConsumer<Integer, Integer> disconnected, Consumer<android.telephony.ims.ImsReasonInfo> imsDisconnected) throws Exception {
        Class<?> listenerType = Class.forName("com.android.internal.telephony.IPhoneStateListener");
        Class<?> stub = Class.forName("com.android.internal.telephony.IPhoneStateListener$Stub");
        Field stateField = stub.getDeclaredField("TRANSACTION_onPreciseCallStateChanged");
        Field disconnectField = stub.getDeclaredField("TRANSACTION_onCallDisconnectCauseChanged");
        Field imsField = stub.getDeclaredField("TRANSACTION_onImsCallDisconnectCauseChanged");
        stateField.setAccessible(true); disconnectField.setAccessible(true); imsField.setAccessible(true);
        final int stateCode = stateField.getInt(null), disconnectCode = disconnectField.getInt(null), imsCode = imsField.getInt(null);
        Class<?> preciseType = Class.forName("android.telephony.PreciseCallState");
        final Parcelable.Creator<?> creator = (Parcelable.Creator<?>) preciseType.getField("CREATOR").get(null);
        final Method[] getters = new Method[5];
        String[] names = {"getRingingCallState", "getForegroundCallState", "getBackgroundCallState", "getDisconnectCause", "getPreciseDisconnectCause"};
        for (int i = 0; i < names.length; i++) getters[i] = preciseType.getMethod(names[i]);
        Handler handler = new Handler(Looper.getMainLooper());
        Binder binder = new Binder() {
            @Override protected boolean onTransact(int code, Parcel data, Parcel reply, int flags) throws RemoteException {
                if (code == INTERFACE_TRANSACTION) { if (reply != null) reply.writeString(listenerType.getName()); return true; }
                if (code != stateCode && code != disconnectCode && code != imsCode) return super.onTransact(code, data, reply, flags);
                data.enforceInterface(listenerType.getName());
                if (code == imsCode) {
                    android.telephony.ims.ImsReasonInfo reason = data.readInt() == 0 ? null : android.telephony.ims.ImsReasonInfo.CREATOR.createFromParcel(data);
                    if (reason != null) handler.post(() -> imsDisconnected.accept(reason));
                    return true;
                }
                if (code == disconnectCode) {
                    int cause = data.readInt(), precise = data.readInt();
                    handler.post(() -> disconnected.accept(cause, precise));
                    return true;
                }
                try {
                    Object value = data.readInt() == 0 ? null : creator.createFromParcel(data);
                    if (value != null) {
                        int[] states = new int[5];
                        for (int i = 0; i < states.length; i++) states[i] = (Integer) getters[i].invoke(value);
                        handler.post(() -> changed.accept(states));
                    }
                } catch (Exception error) { System.err.println("precise call callback: " + error); }
                return true;
            }
        };
        Object listener = Proxy.newProxyInstance(listenerType.getClassLoader(), new Class<?>[]{listenerType}, (proxy, method, args) -> {
            if (method.getName().equals("asBinder")) return binder;
            if (method.getName().equals("toString")) return "ShellPreciseCallListener(" + subId + ")";
            if (method.getName().equals("hashCode")) return System.identityHashCode(proxy);
            if (method.getName().equals("equals")) return proxy == args[0];
            throw new UnsupportedOperationException(method.getName());
        });
        Object registry = getBinderService("telephony.registry", "com.android.internal.telephony.ITelephonyRegistry$Stub");
        if (registry == null) throw new IllegalStateException("telephony.registry unavailable");
        if (Build.VERSION.SDK_INT >= 31) {
            Class<?> callback = Class.forName("android.telephony.TelephonyCallback");
            int[] events = {
                callback.getField("EVENT_PRECISE_CALL_STATE_CHANGED").getInt(null),
                callback.getField("EVENT_CALL_DISCONNECT_CAUSE_CHANGED").getInt(null),
                callback.getField("EVENT_IMS_CALL_DISCONNECT_CAUSE_CHANGED").getInt(null)
            };
            invokeRegistryListen(registry, listenerType, subId, listener, events);
        } else {
            int mask = phoneStateListenMask(
                "LISTEN_PRECISE_CALL_STATE",
                "LISTEN_CALL_DISCONNECT_CAUSES",
                "LISTEN_IMS_CALL_DISCONNECT_CAUSES"
            );
            invokeRegistryListenLegacy(registry, listenerType, subId, listener, mask);
        }
        return listener;
    }

    void unlistenPreciseForSub(int subId, Object listener) {
        if (listener == null) return;
        try {
            Class<?> listenerType = Class.forName("com.android.internal.telephony.IPhoneStateListener");
            Object registry = getBinderService("telephony.registry", "com.android.internal.telephony.ITelephonyRegistry$Stub");
            if (registry != null) {
                if (Build.VERSION.SDK_INT >= 31) {
                    invokeRegistryListen(registry, listenerType, subId, listener, new int[0]);
                } else {
                    invokeRegistryListenLegacy(registry, listenerType, subId, listener, 0);
                }
            }
        } catch (Exception ignored) {}
    }

    private int phoneStateListenMask(String... fieldNames) {
        int mask = 0;
        Class<?> psl = android.telephony.PhoneStateListener.class;
        for (String name : fieldNames) {
            try {
                Field f = psl.getField(name);
                mask |= f.getInt(null);
            } catch (Throwable ignored) {}
        }
        return mask;
    }

    private void invokeRegistryListenLegacy(Object registry, Class<?> listenerType, int subId, Object listener, int events) throws Exception {
        for (Method m : registry.getClass().getMethods()) {
            if (!m.getName().equals("listenForSubscriber")) continue;
            Class<?>[] p = m.getParameterTypes();
            if (p.length == 6 && p[0] == int.class && p[1] == String.class && p[2] == String.class && p[3] == listenerType) {
                m.invoke(registry, subId, callingPackage, null, listener, events, true);
                return;
            }
            if (p.length == 5 && p[0] == int.class && p[1] == String.class && p[2] == listenerType) {
                m.invoke(registry, subId, callingPackage, listener, events, true);
                return;
            }
        }
        throw new NoSuchMethodException("ITelephonyRegistry.listenForSubscriber (5 or 6 params)");
    }

    private void invokeRegistryListen(Object registry, Class<?> listenerType, int subId, Object listener, int[] events) throws Exception {
        for (Method m : registry.getClass().getMethods()) {
            if (!m.getName().equals("listenWithEventList")) continue;
            Class<?>[] p = m.getParameterTypes();
            if (p.length == 6 && p[0] == int.class && p[3] == listenerType) {
                m.invoke(registry, subId, callingPackage, null, listener, events, true);
                return;
            }
            if (p.length == 8 && p[0] == boolean.class && p[1] == boolean.class && p[2] == int.class && p[5] == listenerType) {
                m.invoke(registry, false, false, subId, callingPackage, null, listener, events, true);
                return;
            }
        }
        throw new NoSuchMethodException("ITelephonyRegistry.listenWithEventList (6 or 8 params)");
    }

    /** Fetch all known subscriptions (active + historical inactive) via ISub, fallback to active list. */
    @SuppressWarnings("unchecked")
    List<SubscriptionInfo> getAllSubscriptions(SubscriptionManager sm) {
        try {
            Object isub = getBinderService("isub", "com.android.internal.telephony.ISub$Stub");
            if (isub != null) {
                for (Method m : isub.getClass().getMethods()) {
                    if (!m.getName().equals("getAllSubInfoList")) continue;
                    Class<?>[] p = m.getParameterTypes();
                    if (p.length == 2 && p[0] == String.class && p[1] == String.class) {
                        List<SubscriptionInfo> list = (List<SubscriptionInfo>) m.invoke(isub, callingPackage, null);
                        if (list != null) return list;
                    }
                }
            }
        } catch (Throwable ignored) {}
        List<SubscriptionInfo> active = sm.getActiveSubscriptionInfoList();
        return active != null ? active : Collections.emptyList();
    }

    /** Safely read phone number for a subscription without falling back to default SIM on inactive or blank profiles. */
    String[] readPhoneNumber(SubscriptionInfo info, boolean active, SubscriptionManager sm, TelephonyManager tm, Set<String> otherKnownNumbers) {
        int subId = info.getSubscriptionId();
        // Safe for both active and inactive profiles: SubscriptionInfo.getNumber() reflects stored SIM/IMS record.
        String stored = "";
        try {
            @SuppressWarnings("deprecation")
            String raw = info.getNumber();
            if (raw != null && !raw.trim().isEmpty()) stored = raw.trim();
        } catch (Throwable ignored) {}

        if (active) {
            if (Build.VERSION.SDK_INT >= 33) {
                try {
                    String num = sm.getPhoneNumber(subId);
                    if (num != null && !num.trim().isEmpty()) {
                        String clean = num.trim();
                        if (!stored.isEmpty() || otherKnownNumbers == null || !otherKnownNumbers.contains(clean)) {
                            return new String[]{clean, "subscription_manager"};
                        }
                    }
                } catch (Throwable ignored) {}
            }
            try {
                @SuppressWarnings("deprecation")
                String line1 = tm.createForSubscriptionId(subId).getLine1Number();
                if (line1 != null && !line1.trim().isEmpty()) {
                    String clean = line1.trim();
                    if (!stored.isEmpty() || otherKnownNumbers == null || !otherKnownNumbers.contains(clean)) {
                        return new String[]{clean, "line1"};
                    }
                }
            } catch (Throwable ignored) {}
        }
        if (!stored.isEmpty()) return new String[]{stored, "sub_info"};
        return new String[]{"", "none"};
    }

    boolean isAirplaneModeOn() {
        try {
            return android.provider.Settings.Global.getInt(context.getContentResolver(), android.provider.Settings.Global.AIRPLANE_MODE_ON, 0) != 0;
        } catch (Throwable ignored) {
            return false;
        }
    }

    /** Temporarily toggle airplane mode via official ConnectivityManager while keeping mobile data disabled and Wi-Fi enabled. */
    void setAirplaneMode(boolean enabled) throws Exception {
        android.net.wifi.WifiManager wm = context.getSystemService(android.net.wifi.WifiManager.class);
        boolean wifiWasEnabled = wm != null && wm.isWifiEnabled();
        if (!enabled) {
            // Double-ensure mobile data stays disabled before turning off airplane mode
            try {
                TelephonyManager tm = context.getSystemService(TelephonyManager.class);
                if (tm != null) {
                    Method setData = tm.getClass().getMethod("setDataEnabled", boolean.class);
                    setData.invoke(tm, false);
                }
            } catch (Throwable ignored) {}
        }
        android.net.ConnectivityManager cm = context.getSystemService(android.net.ConnectivityManager.class);
        if (cm == null) throw new IllegalStateException("ConnectivityManager unavailable");
        Method setAirplane = cm.getClass().getMethod("setAirplaneMode", boolean.class);
        setAirplane.invoke(cm, enabled);
        if (enabled && wifiWasEnabled && wm != null) {
            try {
                Thread.sleep(600);
                @SuppressWarnings("deprecation")
                boolean ok = wm.setWifiEnabled(true);
            } catch (Throwable ignored) {}
        }
    }

    static final class ImsStatus {
        Boolean imsRegistered;
        String imsRegistrationTech = "unknown";
        Boolean wifiCallingEnabled;
        Boolean wifiCallingRegistered;
    }

    ImsStatus queryImsStatus(int subId, boolean active) {
        ImsStatus out = new ImsStatus();
        if (!active) {
            out.imsRegistered = false;
            out.imsRegistrationTech = "none";
            out.wifiCallingRegistered = false;
            return out;
        }
        try {
            Object iphone = getBinderService("phone", "com.android.internal.telephony.ITelephony$Stub");
            if (iphone != null) {
                try {
                    Object reg = iphone.getClass().getMethod("isImsRegistered", int.class).invoke(iphone, subId);
                    if (reg instanceof Boolean) out.imsRegistered = (Boolean) reg;
                } catch (Throwable ignored) {}
                try {
                    Object tech = iphone.getClass().getMethod("getImsRegTechnologyForMmTel", int.class).invoke(iphone, subId);
                    if (tech instanceof Integer) {
                        int t = (Integer) tech;
                        switch (t) {
                            case 0: out.imsRegistrationTech = "lte"; break;
                            case 1: out.imsRegistrationTech = "iwlan"; break;
                            case 2: out.imsRegistrationTech = "cross_sim"; break;
                            case 3: out.imsRegistrationTech = "nr"; break;
                            case -1: out.imsRegistrationTech = "none"; break;
                            default: out.imsRegistrationTech = "unknown"; break;
                        }
                    }
                } catch (Throwable ignored) {}
            }
        } catch (Throwable ignored) {}
        try {
            ImsManager imsManager = context.getSystemService(ImsManager.class);
            if (imsManager != null) {
                ImsMmTelManager mmTel = imsManager.getImsMmTelManager(subId);
                if (mmTel != null) out.wifiCallingEnabled = mmTel.isVoWiFiSettingEnabled();
            }
        } catch (Throwable ignored) {}
        if (out.imsRegistered != null) {
            out.wifiCallingRegistered = Boolean.TRUE.equals(out.imsRegistered) && "iwlan".equals(out.imsRegistrationTech);
        }
        return out;
    }

    org.json.JSONObject queryBattery() {
        try {
            android.content.IntentFilter filter = new android.content.IntentFilter(android.content.Intent.ACTION_BATTERY_CHANGED);
            android.content.Intent battery = context.registerReceiver(null, filter);
            if (battery == null) return null;
            int level = battery.getIntExtra(android.os.BatteryManager.EXTRA_LEVEL, -1);
            int scale = battery.getIntExtra(android.os.BatteryManager.EXTRA_SCALE, 100);
            int status = battery.getIntExtra(android.os.BatteryManager.EXTRA_STATUS, -1);
            int plugged = battery.getIntExtra(android.os.BatteryManager.EXTRA_PLUGGED, 0);
            int tempTenth = battery.getIntExtra(android.os.BatteryManager.EXTRA_TEMPERATURE, Integer.MIN_VALUE);
            int pct = (level >= 0 && scale > 0) ? Math.round((level * 100f) / scale) : -1;
            boolean charging = status == android.os.BatteryManager.BATTERY_STATUS_CHARGING;
            boolean full = status == android.os.BatteryManager.BATTERY_STATUS_FULL;
            String pluggedType = "none";
            if ((plugged & android.os.BatteryManager.BATTERY_PLUGGED_AC) != 0) pluggedType = "ac";
            else if ((plugged & android.os.BatteryManager.BATTERY_PLUGGED_USB) != 0) pluggedType = "usb";
            else if ((plugged & android.os.BatteryManager.BATTERY_PLUGGED_WIRELESS) != 0) pluggedType = "wireless";
            org.json.JSONObject obj = new org.json.JSONObject();
            obj.put("level", pct >= 0 ? pct : org.json.JSONObject.NULL);
            obj.put("charging", charging);
            obj.put("full", full);
            obj.put("plugged", plugged != 0);
            obj.put("pluggedType", pluggedType);
            if (tempTenth != Integer.MIN_VALUE) {
                obj.put("temperatureC", Math.round(tempTenth) / 10.0);
            }
            return obj;
        } catch (Throwable ignored) {
            return null;
        }
    }

    boolean isDeviceSecure() {
        try {
            KeyguardManager km = context.getSystemService(KeyguardManager.class);
            return km != null && km.isDeviceSecure();
        } catch (Throwable ignored) {
            return true;
        }
    }

    boolean isDeviceLocked() {
        try {
            KeyguardManager km = context.getSystemService(KeyguardManager.class);
            if (km == null) return false;
            // Only treat as blocking lock when a credential/PIN lock is actively engaged.
            // Unsecured swipe keyguard can be dismissed automatically during STK profile switching.
            return km.isDeviceSecure() && (km.isDeviceLocked() || km.isKeyguardLocked());
        } catch (Throwable ignored) {
            return true;
        }
    }

    boolean isKeyguardShowing() {
        try {
            KeyguardManager km = context.getSystemService(KeyguardManager.class);
            return km != null && km.isKeyguardLocked();
        } catch (Throwable ignored) {
            return false;
        }
    }

    boolean isScreenInteractive() {
        try {
            android.os.PowerManager pm = context.getSystemService(android.os.PowerManager.class);
            return pm != null && pm.isInteractive();
        } catch (Throwable ignored) {
            return true;
        }
    }

    /** Query the top-most Activity via IActivityTaskManager / ActivityManager using shell permissions. */
    @SuppressWarnings({"unchecked", "deprecation"})
    ComponentName getTopActivity() {
        try {
            Object atm = getBinderService("activity_task", "android.app.IActivityTaskManager$Stub");
            if (atm != null) {
                List<ActivityManager.RunningTaskInfo> tasks = invokeGetTasks(atm, 2);
                ComponentName top = firstTopActivity(tasks);
                if (top != null) return top;
            }
        } catch (Throwable ignored) {}
        try {
            ActivityManager am = context.getSystemService(ActivityManager.class);
            if (am != null) {
                ComponentName top = firstTopActivity(am.getRunningTasks(2));
                if (top != null) return top;
            }
        } catch (Throwable ignored) {}
        return null;
    }

    @SuppressWarnings("unchecked")
    private static List<ActivityManager.RunningTaskInfo> invokeGetTasks(Object atm, int maxNum) throws Exception {
        for (Method m : atm.getClass().getMethods()) {
            if (!m.getName().equals("getTasks")) continue;
            Class<?>[] p = m.getParameterTypes();
            if (p.length == 1 && p[0] == int.class) {
                return (List<ActivityManager.RunningTaskInfo>) m.invoke(atm, maxNum);
            }
            if (p.length == 3 && p[0] == int.class && p[1] == boolean.class && p[2] == boolean.class) {
                return (List<ActivityManager.RunningTaskInfo>) m.invoke(atm, maxNum, false, false);
            }
            if (p.length == 4 && p[0] == int.class && p[1] == boolean.class && p[2] == boolean.class && p[3] == int.class) {
                return (List<ActivityManager.RunningTaskInfo>) m.invoke(atm, maxNum, false, false, 0);
            }
        }
        return null;
    }

    private static ComponentName firstTopActivity(List<ActivityManager.RunningTaskInfo> tasks) {
        if (tasks == null) return null;
        for (ActivityManager.RunningTaskInfo info : tasks) {
            if (info != null && info.topActivity != null) return info.topActivity;
        }
        return null;
    }

    static void runShellCommand(UiAutomation uia, String cmd) {
        if (uia == null) return;
        try (android.os.ParcelFileDescriptor pfd = uia.executeShellCommand(cmd)) {
            if (pfd != null) {
                try (java.io.FileInputStream in = new java.io.FileInputStream(pfd.getFileDescriptor())) {
                    byte[] buf = new byte[256];
                    while (in.read(buf) > 0) {
                        // drain
                    }
                }
            }
        } catch (Throwable ignored) {}
    }

    /** Wake screen and dismiss unsecured swipe keyguard when the device is not PIN/password locked. */
    static void wakeAndDismissKeyguard(UiAutomation uia, ShellPlatform platform, boolean wasInteractive) throws InterruptedException {
        if (!wasInteractive || platform.isKeyguardShowing()) {
            runShellCommand(uia, "input keyevent KEYCODE_WAKEUP");
            Thread.sleep(500);
            runShellCommand(uia, "wm dismiss-keyguard");
            Thread.sleep(600);
        }
    }

    static void sleepScreen(UiAutomation uia) throws InterruptedException {
        if (uia == null) return;
        Thread.sleep(300);
        runShellCommand(uia, "input keyevent KEYCODE_SLEEP");
    }

    static void collectSubtreeText(AccessibilityNodeInfo node, StringBuilder out) {
        if (node == null) return;
        if (node.getText() != null) out.append(' ').append(node.getText());
        if (node.getContentDescription() != null) out.append(' ').append(node.getContentDescription());
        int count = node.getChildCount();
        for (int i = 0; i < count; i++) {
            AccessibilityNodeInfo child = node.getChild(i);
            if (child == null) continue;
            try {
                collectSubtreeText(child, out);
            } finally {
                child.recycle();
            }
        }
    }

    /**
     * Adopt shell permissions on UiAutomation while preserving Android 11 RECORD_AUDIO exclusion
     * so AudioRecord checks app.phonelink.host's own foreground grant instead of uid 2000 ([cch-s]).
     */
    static void adoptBaselinePermissions(UiAutomation uia, Context ctx) {
        if (uia == null) return;
        uia.adoptShellPermissionIdentity();
        if (Build.VERSION.SDK_INT < 31 && ctx != null) {
            try {
                String[] shellPerms = ctx.getPackageManager()
                    .getPackageInfo("com.android.shell", android.content.pm.PackageManager.GET_PERMISSIONS)
                    .requestedPermissions;
                ArrayList<String> filtered = new ArrayList<>();
                if (shellPerms != null) {
                    for (String p : shellPerms) {
                        if (!android.Manifest.permission.RECORD_AUDIO.equals(p)) filtered.add(p);
                    }
                }
                if (!filtered.isEmpty()) {
                    uia.adoptShellPermissionIdentity(filtered.toArray(new String[0]));
                    android.util.Log.i("PhonePrivilege", "Adopted " + filtered.size() + " shell permissions (excluded RECORD_AUDIO for Android 11)");
                }
            } catch (Exception err) {
                android.util.Log.w("PhonePrivilege", "Failed to filter shell permissions; keeping full adoption", err);
            }
        }
    }

    /** Release accessibility UiAutomation and restore the baseline non-accessibility shell session. */
    static void releaseAccessibilityAutomation(android.app.UiAutomation uia) {
        if (uia != null) {
            try { uia.dropShellPermissionIdentity(); } catch (Throwable ignored) {}
        }
        Instrumentation inst = instrumentation;
        if (inst != null) {
            try {
                // Switching back to FLAG_DONT_USE_ACCESSIBILITY disconnects the accessibility service;
                // re-adopting on the baseline non-accessibility instance restores process shell permissions.
                android.app.UiAutomation baseline = inst.getUiAutomation(android.app.UiAutomation.FLAG_DONT_USE_ACCESSIBILITY);
                adoptBaselinePermissions(baseline, instrumentedContext);
            } catch (Throwable ignored) {}
        }
    }

    <T> T queryProvider(String authority, Uri uri, String[] columns, Bundle query, CursorReader<T> reader) throws Exception {
        IBinder token = new Binder();
        Object holder = activityManager.getClass().getMethod("getContentProviderExternal", String.class, int.class, IBinder.class, String.class)
            .invoke(activityManager, authority, 0, token, "phone-telephony");
        if (holder == null) throw new IllegalStateException(authority + " Provider unavailable");
        try {
            Object provider = holder.getClass().getField("provider").get(holder);
            Class<?> cancelType = Class.forName("android.os.ICancellationSignal");
            Cursor cursor;
            if (Build.VERSION.SDK_INT >= 31 && attribution != null) {
                Class<?> attrType = Class.forName("android.content.AttributionSource");
                Method method = provider.getClass().getMethod("query", attrType, Uri.class, String[].class, Bundle.class, cancelType);
                cursor = (Cursor) method.invoke(provider, attribution, uri, columns, query, null);
            } else {
                try {
                    Method method = provider.getClass().getMethod("query", String.class, String.class, Uri.class, String[].class, Bundle.class, cancelType);
                    cursor = (Cursor) method.invoke(provider, callingPackage, null, uri, columns, query, null);
                } catch (NoSuchMethodException fallback) {
                    Method method = provider.getClass().getMethod("query", String.class, Uri.class, String[].class, Bundle.class, cancelType);
                    cursor = (Cursor) method.invoke(provider, callingPackage, uri, columns, query, null);
                }
            }
            try (Cursor c = cursor) {
                if (c == null) throw new IllegalStateException(authority + " query returned null");
                return reader.read(c);
            }
        } finally {
            activityManager.getClass().getMethod("removeContentProviderExternalAsUser", String.class, IBinder.class, int.class)
                .invoke(activityManager, authority, token, 0);
        }
    }

    <T> T querySms(String[] columns, Bundle query, CursorReader<T> reader) throws Exception {
        return queryProvider("sms", Uri.parse("content://sms"), columns, query, reader);
    }

    <T> T queryCallLog(String[] columns, Bundle query, CursorReader<T> reader) throws Exception {
        return queryProvider("call_log", Uri.parse("content://call_log/calls"), columns, query, reader);
    }
    android.app.PendingIntent receipt(BiConsumer<Intent, Integer> callback) throws Exception {
        Binder binder = new Binder() {
            @Override protected boolean onTransact(int code, Parcel data, Parcel reply, int flags) throws RemoteException {
                if (code == INTERFACE_TRANSACTION) { if (reply != null) reply.writeString("android.content.IIntentSender"); return true; }
                if (code != FIRST_CALL_TRANSACTION) return super.onTransact(code, data, reply, flags);
                data.enforceInterface("android.content.IIntentSender");
                int result = data.readInt();
                Intent intent = data.readInt() == 0 ? null : Intent.CREATOR.createFromParcel(data);
                callback.accept(intent, result); return true;
            }
        };
        Class<?> type = Class.forName("android.content.IIntentSender");
        Object sender = Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[]{type},
            (proxy, method, args) -> method.getName().equals("asBinder") ? binder : null);
        return (android.app.PendingIntent) android.app.PendingIntent.class.getConstructor(type).newInstance(sender);
    }
    Object receive(IntentFilter filter, BiConsumer<Intent, Integer> callback) throws Exception {
        Binder binder = new Binder() {
            @Override protected boolean onTransact(int code, Parcel data, Parcel reply, int flags) throws RemoteException {
                if (code == INTERFACE_TRANSACTION) { if (reply != null) reply.writeString("android.content.IIntentReceiver"); return true; }
                if (code != FIRST_CALL_TRANSACTION) return super.onTransact(code, data, reply, flags);
                data.enforceInterface("android.content.IIntentReceiver");
                Intent intent = data.readInt() == 0 ? null : Intent.CREATOR.createFromParcel(data);
                int result = data.readInt(); String resultData = data.readString();
                Bundle extras = data.readInt() == 0 ? null : Bundle.CREATOR.createFromParcel(data);
                boolean ordered = data.readInt() != 0;
                data.readInt(); data.readInt();
                try { if (intent != null) callback.accept(intent, result); }
                finally {
                    if (ordered) try {
                        activityManager.getClass().getMethod("finishReceiver", IBinder.class, int.class, String.class, Bundle.class, boolean.class, int.class)
                            .invoke(activityManager, this, result, resultData, extras, false, 0);
                    } catch (Exception e) { System.err.println("finishReceiver: " + e); }
                }
                return true;
            }
        };
        Class<?> receiverType = Class.forName("android.content.IIntentReceiver");
        Object receiver = Proxy.newProxyInstance(receiverType.getClassLoader(), new Class<?>[]{receiverType},
            (proxy, method, args) -> method.getName().equals("asBinder") ? binder : null);
        Class<?> appThreadType = Class.forName("android.app.IApplicationThread");
        Class<?> amClass = activityManager.getClass();
        int flags = Build.VERSION.SDK_INT >= 33 ? Context.RECEIVER_EXPORTED : 0;
        try {
            // Android 12+ (9 params: includes receiverId; Android 13+ requires RECEIVER_EXPORTED for system broadcasts)
            amClass.getMethod("registerReceiverWithFeature", appThreadType, String.class, String.class, String.class,
                receiverType, IntentFilter.class, String.class, int.class, int.class)
                .invoke(activityManager, null, callingPackage, null, "phone-telephony", receiver, filter, null, 0, flags);
        } catch (NoSuchMethodException e12) {
            try {
                // Android 11 (8 params: no receiverId)
                amClass.getMethod("registerReceiverWithFeature", appThreadType, String.class, String.class,
                    receiverType, IntentFilter.class, String.class, int.class, int.class)
                    .invoke(activityManager, null, callingPackage, null, receiver, filter, null, 0, 0);
            } catch (NoSuchMethodException e11) {
                // Android 10 fallback (7 params)
                amClass.getMethod("registerReceiver", appThreadType, String.class,
                    receiverType, IntentFilter.class, String.class, int.class, int.class)
                    .invoke(activityManager, null, callingPackage, receiver, filter, null, 0, 0);
            }
        }
        return receiver;
    }
    static String dumpService(String serviceName) throws Exception {
        android.os.ParcelFileDescriptor[] pipe = android.os.ParcelFileDescriptor.createPipe();
        java.io.ByteArrayOutputStream bytes = new java.io.ByteArrayOutputStream();
        java.util.concurrent.atomic.AtomicReference<Exception> failure = new java.util.concurrent.atomic.AtomicReference<>();
        Thread reader = new Thread(() -> {
            try (java.io.InputStream input = new android.os.ParcelFileDescriptor.AutoCloseInputStream(pipe[0])) {
                byte[] buffer = new byte[8192]; int count;
                while ((count = input.read(buffer)) != -1) {
                    if (bytes.size() + count > 1048576) throw new java.io.IOException(serviceName + " dump too large");
                    bytes.write(buffer, 0, count);
                }
            } catch (Exception error) { failure.set(error); }
        }, "telephony-dump-read");
        reader.setDaemon(true); reader.start();
        try {
            android.os.IBinder service = (android.os.IBinder) Class.forName("android.os.ServiceManager").getMethod("getService", String.class).invoke(null, serviceName);
            if (service == null) throw new java.io.IOException(serviceName + " service unavailable");
            service.dumpAsync(pipe[1].getFileDescriptor(), new String[0]); pipe[1].close(); reader.join(2000);
            if (reader.isAlive()) throw new java.io.IOException(serviceName + " dump timeout");
            if (failure.get() != null) throw failure.get();
            return new String(bytes.toByteArray(), java.nio.charset.StandardCharsets.UTF_8);
        } finally {
            try { pipe[1].close(); } catch (Exception ignored) {}
            try { pipe[0].close(); } catch (Exception ignored) {}
        }
    }

    static String dumpAudioPolicy() throws Exception {
        return dumpService("media.audio_policy");
    }

    static String readRingingNumberFromRegistry() {
        try {
            String dump = dumpService("telephony.registry");
            int lastState = -1;
            for (String line : dump.split("\\r?\\n")) {
                String trimmed = line.trim();
                if (trimmed.startsWith("mCallState=")) {
                    try {
                        lastState = Integer.parseInt(trimmed.substring("mCallState=".length()).trim());
                    } catch (NumberFormatException ignored) {
                        lastState = -1;
                    }
                } else if (trimmed.startsWith("mCallIncomingNumber=") && (lastState == 1 || lastState == 2)) {
                    String num = CallState.cleanNumber(trimmed.substring("mCallIncomingNumber=".length()));
                    if (!num.isEmpty()) return num;
                }
            }
        } catch (Throwable ignored) {}
        return "";
    }
}
