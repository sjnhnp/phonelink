package app.phonelink.host;
final class Activation {
    static final String COMMAND="adb shell \u0027dumpsys deviceidle whitelist +app.phonelink.host && appops set app.phonelink.host RUN_ANY_IN_BACKGROUND allow && (content call --uri content://app.phonelink.host.bridge --method status | grep -q activated=true || (if [ \"$(getprop ro.build.version.sdk 2>/dev/null || echo 0)\" -ge 31 ] 2>/dev/null; then am startservice -n app.phonelink.host/.PrivilegeAnchor && nohup am instrument --no-restart -w app.phonelink.host/.HostInstrumentation </dev/null >/data/local/tmp/phonelink-host.log 2>&1 & else nohup am instrument -w app.phonelink.host/.HostInstrumentation </dev/null >/data/local/tmp/phonelink-host.log 2>&1 & fi))\u0027";
}
