package app.phonelink.host;

import android.app.*;
import android.os.*;
import android.content.*;
import android.graphics.Typeface;
import android.text.InputType;
import android.widget.*;

/** Thin local setup/status screen; no SMS contents or phone controls are exposed here. */
public final class MainActivity extends Activity {
    private final Handler main = new Handler(Looper.getMainLooper());
    private TextView statuses;
    private Button recordAudioBtn;
    private Button callLogBtn;
    private EditText origin, hostId, token, e2eePublicKey;
    private final Runnable refresh = new Runnable() {
        public void run() {
            boolean hasCallLog = checkSelfPermission(android.Manifest.permission.READ_CALL_LOG) == android.content.pm.PackageManager.PERMISSION_GRANTED;
            boolean hasRecordAudio = checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) == android.content.pm.PackageManager.PERMISSION_GRANTED;
            String recordLine = Build.VERSION.SDK_INT < 31
                ? ("\n\n录音权限（Android 11 必需）：" + (hasRecordAudio ? "已授权" : "未授权（请点下方按钮授权，否则无法接听通话）"))
                : "";
            statuses.setText(
                "特权进程：" + HostService.bridgeState
                    + "\n\n服务端：" + HostService.connection
                    + "\n\n媒体：" + HostService.media
                    + recordLine
                    + "\n\n通话记录权限：" + (hasCallLog ? "已授权（支持备用机拨出取号）" : "未授权（仅影响备用机直接拨出取号）")
                    + "\n\n最近退出原因：\n" + ExitReasonHelper.formatRecentExits(MainActivity.this, 3, true)
            );
            if (recordAudioBtn != null) {
                recordAudioBtn.setVisibility(Build.VERSION.SDK_INT < 31 && !hasRecordAudio ? android.view.View.VISIBLE : android.view.View.GONE);
            }
            if (callLogBtn != null) {
                callLogBtn.setVisibility(hasCallLog ? android.view.View.GONE : android.view.View.VISIBLE);
            }
            main.postDelayed(this, 1000);
        }
    };

    @Override
    public void onCreate(Bundle state) {
        super.onCreate(state);
        ScrollView scroll = new ScrollView(this);
        LinearLayout body = new LinearLayout(this);
        body.setOrientation(LinearLayout.VERTICAL);
        int padding = (int) (24 * getResources().getDisplayMetrics().density);
        body.setPadding(padding, padding, padding, padding);
        scroll.addView(body);
        setContentView(scroll);

        TextView title = new TextView(this);
        title.setText("PhoneLink 托管");
        title.setTextSize(26);
        title.setTypeface(null, Typeface.BOLD);
        body.addView(title);

        statuses = new TextView(this);
        statuses.setTextSize(17);
        statuses.setPadding(0, padding, 0, padding);
        body.addView(statuses);

        var preferences = getSharedPreferences("host", MODE_PRIVATE);
        label(body, "服务地址");
        origin = new EditText(this);
        origin.setHint("HTTPS 服务地址");
        origin.setSingleLine(true);
        origin.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI);
        origin.setText(preferences.getString("origin", BuildConfig.HOST_ORIGIN));
        body.addView(origin);

        label(body, "线路标识 (hostId)");
        hostId = new EditText(this);
        hostId.setHint("如 line-1");
        hostId.setSingleLine(true);
        hostId.setInputType(InputType.TYPE_CLASS_TEXT);
        hostId.setText(preferences.getString("hostId", BuildConfig.HOST_ID));
        body.addView(hostId);

        label(body, "托管令牌");
        token = new EditText(this);
        token.setHint("64 位托管令牌");
        token.setContentDescription("托管令牌");
        token.setSingleLine(true);
        token.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
        token.setText(preferences.getString("token", BuildConfig.HOST_TOKEN));
        body.addView(token);

        label(body, "端到端加密公钥（可选，留空为明文）");
        e2eePublicKey = new EditText(this);
        e2eePublicKey.setHint("从主力机「设置 → 端到端加密」复制公钥粘贴至此");
        e2eePublicKey.setSingleLine(true);
        e2eePublicKey.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        e2eePublicKey.setText(preferences.getString("e2eePublicKey", ""));
        body.addView(e2eePublicKey);

        String[] hostKeys = HostService.ensureHostKeyPair(this);
        if (hostKeys != null) {
            TextView fp = new TextView(this);
            fp.setText("本机发送加密指纹：" + E2eeCrypto.fingerprint(hostKeys[0]));
            fp.setTextSize(12);
            fp.setTextIsSelectable(true);
            fp.setPadding(0, 6, 0, 12);
            body.addView(fp);
        }

        button(body, "保存并启动托管", () -> {
            String address = origin.getText().toString().trim();
            String id = hostId.getText().toString().trim();
            String secret = token.getText().toString().trim();
            String pubKey = e2eePublicKey.getText().toString().trim();
            if (
                !address.matches("https://[A-Za-z0-9.-]+(?::[0-9]{1,5})?") ||
                !id.matches("[a-z0-9][a-z0-9_-]{0,31}") ||
                !secret.matches("[a-f0-9]{64}")
            ) {
                Toast.makeText(this, "请填写有效 HTTPS 地址、小写 hostId 及 64 位十六进制令牌", Toast.LENGTH_LONG).show();
                return;
            }
            if (!pubKey.isEmpty() && !E2eeCrypto.isValidPublicKey(pubKey)) {
                Toast.makeText(this, "端到端加密公钥格式无效（请从主力机复制完整 P-256 公钥或留空）", Toast.LENGTH_LONG).show();
                return;
            }
            preferences.edit()
                .putString("origin", address)
                .putString("hostId", id)
                .putString("token", secret)
                .putString("e2eePublicKey", pubKey)
                .apply();
            stopService(new Intent(this, HostService.class));
            startForegroundService(new Intent(this, HostService.class));
        });

        TextView activation = new TextView(this);
        activation.setText("未激活时：插 USB，在电脑执行\n" + Activation.COMMAND);
        activation.setTextIsSelectable(true);
        body.addView(activation);

        if (Build.VERSION.SDK_INT < 31) {
            recordAudioBtn = new Button(this);
            recordAudioBtn.setText("授权录音权限（Android 11 通话音频必需）");
            recordAudioBtn.setMinHeight((int) (48 * getResources().getDisplayMetrics().density));
            recordAudioBtn.setOnClickListener(view -> requestPermissions(new String[]{android.Manifest.permission.RECORD_AUDIO}, 1002));
            body.addView(recordAudioBtn);
        }

        callLogBtn = new Button(this);
        callLogBtn.setText("授权通话记录（备用机直接拨出取号）");
        callLogBtn.setMinHeight((int) (48 * getResources().getDisplayMetrics().density));
        callLogBtn.setOnClickListener(view -> requestPermissions(new String[]{android.Manifest.permission.READ_CALL_LOG}, 1001));
        body.addView(callLogBtn);

        button(body, "停止托管", () -> stopService(new Intent(this, HostService.class)));

        TextView help = new TextView(this);
        help.setText("重启手机后：插 USB，在装有 adb 的电脑执行激活命令。已有配置会保留，托管自动连接，无需打开应用。激活后可拔线，运行不依赖 USB。\n\n请在系统设置中允许 PhoneLink 托管自启动与无限制后台运行。");
        help.setPadding(0, padding, 0, 0);
        body.addView(help);
    }

    private void label(LinearLayout body, String text) {
        TextView value = new TextView(this);
        value.setText(text);
        value.setTextSize(14);
        value.setPadding(0, 12, 0, 0);
        body.addView(value);
    }

    private void button(LinearLayout body, String text, Runnable action) {
        Button value = new Button(this);
        value.setText(text);
        value.setMinHeight((int) (48 * getResources().getDisplayMetrics().density));
        value.setOnClickListener(view -> action.run());
        body.addView(value);
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode == 1002 && checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) == android.content.pm.PackageManager.PERMISSION_GRANTED) {
            if (HostService.running) {
                try {
                    startForegroundService(new Intent(this, HostService.class));
                } catch (Exception ignored) {}
            }
            Toast.makeText(this, "录音权限已授权，通话音频已就绪", Toast.LENGTH_SHORT).show();
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        main.post(refresh);
    }

    @Override
    protected void onPause() {
        main.removeCallbacks(refresh);
        super.onPause();
    }
}
