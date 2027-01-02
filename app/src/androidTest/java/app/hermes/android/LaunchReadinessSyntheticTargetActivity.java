package app.hermes.android;

import android.app.Activity;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.graphics.Color;
import android.os.Bundle;
import android.text.Editable;
import android.text.InputFilter;
import android.text.InputType;
import android.view.Gravity;
import android.view.View;
import android.view.WindowManager;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.TextView;

/**
 * Dedicated zero-data synthetic launcher target used only by instrumentation tests to exercise
 * real cold-launch foreground readiness and (when {@link #EXTRA_REPLY_FILL_MODE} is true) live
 * cross-process {@code ACTION_SET_TEXT} reply insertion without touching user or system apps.
 *
 * <p>Kept in pure Java because the standalone {@code app.hermes.android.debug.test} APK executes
 * in its own process/UID without bundling {@code kotlin-stdlib}.
 */
public class LaunchReadinessSyntheticTargetActivity extends Activity {
    public static final String LABEL = "Hermes Launch Probe";
    public static final String READY_TEXT = "Hermes Launch Probe Ready";
    public static final String EXTRA_FINISH = "finish_probe";
    public static final String EXTRA_REPLY_FILL_MODE = "reply_fill_mode";
    public static final String ACTION_REPLY_FILL_CONTROL =
            "app.hermes.android.debug.test.REPLY_FILL_CONTROL";
    public static final String EXTRA_RESET = "reset_fields";
    public static final String EXTRA_NORMAL_TEXT = "normal_text";
    public static final String EXTRA_PASSWORD_TEXT = "password_text";
    public static final String EXTRA_OVERFLOW_TEXT = "overflow_text";
    public static final String EXTRA_FOCUS_FIELD = "focus_field";
    public static final String FOCUS_NORMAL = "normal";
    public static final String FOCUS_PASSWORD = "password";
    public static final String FOCUS_OVERFLOW = "overflow";
    public static final String KEY_NORMAL = "normal";
    public static final String KEY_PASSWORD = "password";
    public static final String KEY_OVERFLOW = "overflow";
    public static final String NORMAL_FIELD_DESC = "PH10 Normal Field";
    public static final String PASSWORD_FIELD_DESC = "PH10 Password Field";
    public static final String OVERFLOW_FIELD_DESC = "PH10 Short Field";
    public static final int MAX_SHORT_LENGTH = 8;

    private boolean replyFillActive = false;
    private boolean receiverRegistered = false;
    private EditText normalField;
    private EditText passwordField;
    private EditText overflowField;

    private final BroadcastReceiver controlReceiver =
            new BroadcastReceiver() {
                @Override
                public void onReceive(Context context, Intent intent) {
                    if (intent == null) {
                        return;
                    }
                    if (intent.getBooleanExtra(EXTRA_FINISH, false)) {
                        finishAndRemoveTask();
                        if (isOrderedBroadcast()) {
                            setResultCode(RESULT_OK);
                        }
                        return;
                    }
                    if (!replyFillActive) {
                        return;
                    }
                    applyControlExtras(intent);
                    if (isOrderedBroadcast()) {
                        Bundle extras = new Bundle();
                        extras.putString(KEY_NORMAL, textOf(normalField));
                        extras.putString(KEY_PASSWORD, textOf(passwordField));
                        extras.putString(KEY_OVERFLOW, textOf(overflowField));
                        setResultCode(RESULT_OK);
                        setResultExtras(extras);
                    }
                }
            };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        Intent intent = getIntent();
        if (intent != null && intent.getBooleanExtra(EXTRA_FINISH, false)) {
            finishAndRemoveTask();
            return;
        }
        if (intent != null && intent.getBooleanExtra(EXTRA_REPLY_FILL_MODE, false)) {
            showReplyFillUi();
            applyControlExtras(intent);
        } else {
            showLaunchReadinessUi();
        }
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        if (intent == null) {
            return;
        }
        if (intent.getBooleanExtra(EXTRA_FINISH, false)) {
            finishAndRemoveTask();
            return;
        }
        if (intent.getBooleanExtra(EXTRA_REPLY_FILL_MODE, false)) {
            showReplyFillUi();
            applyControlExtras(intent);
        } else if (Intent.ACTION_MAIN.equals(intent.getAction())) {
            showLaunchReadinessUi();
        }
    }

    @Override
    protected void onDestroy() {
        unregisterControlReceiver();
        super.onDestroy();
    }

    private void showLaunchReadinessUi() {
        replyFillActive = false;
        unregisterControlReceiver();
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setGravity(Gravity.CENTER);
        root.setBackgroundColor(Color.WHITE);
        root.setPadding(48, 48, 48, 48);

        TextView label = new TextView(this);
        label.setText(READY_TEXT);
        label.setTextSize(20f);
        label.setTextColor(Color.BLACK);
        label.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_YES);
        root.addView(label);
        setContentView(root);
    }

    private void showReplyFillUi() {
        getWindow().setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_HIDDEN);
        if (!replyFillActive) {
            LinearLayout root = new LinearLayout(this);
            root.setOrientation(LinearLayout.VERTICAL);
            root.setGravity(Gravity.TOP);
            root.setBackgroundColor(Color.WHITE);
            root.setPadding(dp(16), dp(72), dp(16), dp(24));

            TextView header = new TextView(this);
            header.setText(LABEL);
            header.setTextSize(18f);
            header.setTextColor(Color.BLACK);
            header.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_YES);
            header.setPadding(0, 0, 0, dp(12));
            root.addView(header);

            normalField = buildField(NORMAL_FIELD_DESC, InputType.TYPE_CLASS_TEXT, new InputFilter[0]);
            passwordField =
                    buildField(
                            PASSWORD_FIELD_DESC,
                            InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD,
                            new InputFilter[0]);
            overflowField =
                    buildField(
                            OVERFLOW_FIELD_DESC,
                            InputType.TYPE_CLASS_TEXT,
                            new InputFilter[] {new InputFilter.LengthFilter(MAX_SHORT_LENGTH)});
            addLabeledField(root, "Normal", normalField);
            addLabeledField(root, "Password", passwordField);
            addLabeledField(root, "Short (max " + MAX_SHORT_LENGTH + ")", overflowField);
            setContentView(root);
            replyFillActive = true;
        }
        if (!receiverRegistered) {
            registerReceiver(
                    controlReceiver,
                    new IntentFilter(ACTION_REPLY_FILL_CONTROL),
                    Context.RECEIVER_EXPORTED);
            receiverRegistered = true;
        }
    }

    private void unregisterControlReceiver() {
        if (!receiverRegistered) {
            return;
        }
        receiverRegistered = false;
        try {
            unregisterReceiver(controlReceiver);
        } catch (IllegalArgumentException ignored) {
            // Already unregistered by the platform.
        }
    }

    private void applyControlExtras(Intent intent) {
        if (intent.getBooleanExtra(EXTRA_RESET, false)) {
            normalField.setText(nonNull(intent.getStringExtra(EXTRA_NORMAL_TEXT)));
            passwordField.setText(nonNull(intent.getStringExtra(EXTRA_PASSWORD_TEXT)));
            overflowField.setText(nonNull(intent.getStringExtra(EXTRA_OVERFLOW_TEXT)));
        }
        String focus = intent.getStringExtra(EXTRA_FOCUS_FIELD);
        EditText focusTarget = null;
        if (FOCUS_NORMAL.equals(focus)) {
            focusTarget = normalField;
        } else if (FOCUS_PASSWORD.equals(focus)) {
            focusTarget = passwordField;
        } else if (FOCUS_OVERFLOW.equals(focus)) {
            focusTarget = overflowField;
        }
        if (focusTarget != null) {
            focusTarget.requestFocus();
            Editable editable = focusTarget.getText();
            focusTarget.setSelection(editable != null ? editable.length() : 0);
        }
    }

    private void addLabeledField(LinearLayout parent, String title, EditText field) {
        TextView label = new TextView(this);
        label.setText(title);
        label.setTextSize(14f);
        label.setTextColor(Color.DKGRAY);
        label.setPadding(0, dp(8), 0, dp(2));
        parent.addView(label);
        parent.addView(
                field,
                new LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT));
    }

    private EditText buildField(String description, int fieldInputType, InputFilter[] fieldFilters) {
        EditText field = new EditText(this);
        field.setContentDescription(description);
        field.setInputType(fieldInputType);
        field.setFilters(fieldFilters);
        field.setShowSoftInputOnFocus(false);
        field.setSaveEnabled(false);
        field.setFocusable(true);
        field.setFocusableInTouchMode(true);
        field.setEnabled(true);
        field.setMinimumHeight(dp(52));
        field.setTextColor(Color.BLACK);
        field.setBackgroundColor(Color.rgb(244, 244, 246));
        field.setPadding(dp(12), dp(10), dp(12), dp(10));
        field.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_YES);
        return field;
    }

    private int dp(int value) {
        return (int) (value * getResources().getDisplayMetrics().density + 0.5f);
    }

    private static String textOf(EditText field) {
        Editable editable = field.getText();
        return editable != null ? editable.toString() : "";
    }

    private static String nonNull(String value) {
        return value != null ? value : "";
    }
}
