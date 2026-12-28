package app.phonelink.client;

import android.app.Activity;
import android.app.KeyguardManager;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.os.Build;
import android.os.Bundle;
import android.view.Gravity;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.TextView;

public class IncomingCallActivity extends Activity {
    private static final String EXTRA_HOST_ID = "hostId";
    private static final String EXTRA_HOST_NAME = "hostName";
    private static final String EXTRA_NUMBER = "number";
    private static final String EXTRA_CONTACT_NAME = "contactName";
    private static final String EXTRA_DETAIL = "detail";

    private String hostId;
    private TextView numView;
    private TextView rawNumView;
    private TextView subView;
    private boolean receiverRegistered = false;

    private final BroadcastReceiver callEndedReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            String endedHost = intent.getStringExtra(KeepAliveService.EXTRA_HOST_ID);
            if (endedHost == null || endedHost.equals(hostId)) {
                finish();
            }
        }
    };

    static Intent createIntent(Context ctx, String hostId, String hostName, String number, String detail) {
        return createIntent(ctx, hostId, hostName, number, "", detail);
    }

    static Intent createIntent(Context ctx, String hostId, String hostName, String number, String contactName, String detail) {
        Intent i = new Intent(ctx, IncomingCallActivity.class);
        i.putExtra(EXTRA_HOST_ID, hostId);
        i.putExtra(EXTRA_HOST_NAME, hostName);
        i.putExtra(EXTRA_NUMBER, number);
        i.putExtra(EXTRA_CONTACT_NAME, contactName == null ? "" : contactName);
        i.putExtra(EXTRA_DETAIL, detail);
        i.addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        return i;
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        enableLockScreenDisplay();
        buildUi();
        updateUi(getIntent());
        registerEndReceiver();
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        updateUi(intent);
    }

    @Override
    protected void onDestroy() {
        if (receiverRegistered) {
            try {
                unregisterReceiver(callEndedReceiver);
            } catch (Exception ignored) {
            }
            receiverRegistered = false;
        }
        super.onDestroy();
    }

    private void enableLockScreenDisplay() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
            setShowWhenLocked(true);
            setTurnScreenOn(true);
        }
        getWindow().addFlags(
            WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON
                | WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED
                | WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON
        );
    }

    private void buildUi() {
        int pad = dp(28);
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(Color.parseColor("#0F172A"));
        root.setPadding(pad, dp(72), pad, dp(56));
        root.setGravity(Gravity.CENTER_HORIZONTAL);

        TextView tag = new TextView(this);
        tag.setText("PHONELINK 远程来电");
        tag.setTextColor(Color.parseColor("#38BDF8"));
        tag.setTextSize(14);
        tag.setTypeface(Typeface.DEFAULT_BOLD);
        root.addView(tag);

        numView = new TextView(this);
        numView.setText("未知号码");
        numView.setTextColor(Color.WHITE);
        numView.setTextSize(34);
        numView.setTypeface(Typeface.DEFAULT_BOLD);
        numView.setGravity(Gravity.CENTER);
        LinearLayout.LayoutParams numLp = new LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
        );
        numLp.topMargin = dp(20);
        root.addView(numView, numLp);

        rawNumView = new TextView(this);
        rawNumView.setTextColor(Color.parseColor("#E2E8F0"));
        rawNumView.setTextSize(19);
        rawNumView.setGravity(Gravity.CENTER);
        rawNumView.setVisibility(android.view.View.GONE);
        LinearLayout.LayoutParams rawLp = new LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
        );
        rawLp.topMargin = dp(8);
        root.addView(rawNumView, rawLp);

        subView = new TextView(this);
        subView.setTextColor(Color.parseColor("#CBD5E1"));
        subView.setTextSize(16);
        subView.setGravity(Gravity.CENTER);
        LinearLayout.LayoutParams subLp = new LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
        );
        subLp.topMargin = dp(12);
        root.addView(subView, subLp);

        LinearLayout spacer = new LinearLayout(this);
        root.addView(spacer, new LinearLayout.LayoutParams(1, 0, 1f));

        LinearLayout actions = new LinearLayout(this);
        actions.setOrientation(LinearLayout.HORIZONTAL);
        actions.setGravity(Gravity.CENTER);
        LinearLayout.LayoutParams actionsLp = new LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
        );

        Button rejectBtn = makeCircleButton("挂断", "#EF4444");
        rejectBtn.setOnClickListener(v -> {
            Intent hangup = new Intent(this, KeepAliveService.class);
            hangup.setAction(KeepAliveService.ACTION_HANGUP);
            hangup.putExtra(KeepAliveService.EXTRA_HOST_ID, hostId);
            startService(hangup);
            finish();
        });

        Button answerBtn = makeCircleButton("接听", "#22C55E");
        answerBtn.setOnClickListener(v -> {
            KeepAliveService.stopRinging(this, hostId);
            NotificationHelper.cancelIncomingCall(this);
            KeyguardManager km = getSystemService(KeyguardManager.class);
            if (km != null && km.isKeyguardLocked()) {
                km.requestDismissKeyguard(this, new KeyguardManager.KeyguardDismissCallback() {
                    @Override
                    public void onDismissSucceeded() {
                        openAnswerScreen();
                    }

                    @Override
                    public void onDismissCancelled() {
                        openAnswerScreen();
                    }

                    @Override
                    public void onDismissError() {
                        openAnswerScreen();
                    }
                });
            } else {
                openAnswerScreen();
            }
        });

        LinearLayout.LayoutParams btnLp1 = new LinearLayout.LayoutParams(dp(120), dp(64));
        btnLp1.rightMargin = dp(24);
        actions.addView(rejectBtn, btnLp1);

        LinearLayout.LayoutParams btnLp2 = new LinearLayout.LayoutParams(dp(120), dp(64));
        btnLp2.leftMargin = dp(24);
        actions.addView(answerBtn, btnLp2);

        root.addView(actions, actionsLp);
        setContentView(root);
    }

    private void updateUi(Intent intent) {
        if (intent == null) return;
        hostId = intent.getStringExtra(EXTRA_HOST_ID);
        String hostName = intent.getStringExtra(EXTRA_HOST_NAME);
        String number = intent.getStringExtra(EXTRA_NUMBER);
        String contactName = intent.getStringExtra(EXTRA_CONTACT_NAME);
        String detail = intent.getStringExtra(EXTRA_DETAIL);
        String cleanNumber = number == null ? "" : number.trim();
        String cleanContact = contactName == null ? "" : contactName.trim();
        boolean hasContact = !cleanContact.isEmpty();

        if (numView != null) {
            numView.setText(hasContact ? cleanContact : (cleanNumber.isEmpty() ? "未知号码" : cleanNumber));
        }
        if (rawNumView != null) {
            if (hasContact && !cleanNumber.isEmpty()) {
                rawNumView.setText(cleanNumber);
                rawNumView.setVisibility(android.view.View.VISIBLE);
            } else {
                rawNumView.setVisibility(android.view.View.GONE);
            }
        }
        if (subView != null) {
            String lineInfo = (hostName != null && !hostName.isEmpty() ? hostName : hostId);
            subView.setText(detail != null && !detail.isEmpty() ? (lineInfo + " · " + detail) : ("线路：" + lineInfo));
        }
    }

    private void openAnswerScreen() {
        Intent open = MainActivity.createOpenIntent(this, "/", hostId, true);
        startActivity(open);
        finish();
    }

    private Button makeCircleButton(String text, String colorHex) {
        Button b = new Button(this);
        b.setText(text);
        b.setTextColor(Color.WHITE);
        b.setTextSize(18);
        b.setTypeface(Typeface.DEFAULT_BOLD);
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(Color.parseColor(colorHex));
        bg.setCornerRadius(dp(32));
        b.setBackground(bg);
        return b;
    }

    private void registerEndReceiver() {
        if (receiverRegistered) return;
        IntentFilter filter = new IntentFilter(ClientConfig.ACTION_CALL_ENDED);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(callEndedReceiver, filter, Context.RECEIVER_NOT_EXPORTED);
        } else {
            registerReceiver(callEndedReceiver, filter);
        }
        receiverRegistered = true;
    }

    private int dp(int v) {
        return Math.round(v * getResources().getDisplayMetrics().density);
    }
}
