package app.hermes.android

import android.app.Activity
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Color
import android.os.Bundle
import android.text.InputFilter
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import kotlin.math.roundToInt

/**
 * Dedicated zero-data synthetic launcher target used only by instrumentation tests to exercise
 * real cold-launch foreground readiness and (when [EXTRA_REPLY_FILL_MODE] is true) live
 * cross-process `ACTION_SET_TEXT` reply insertion without touching user or system applications.
 */
class LaunchReadinessSyntheticTargetActivity : Activity() {
    private var replyFillActive = false
    private var receiverRegistered = false
    private lateinit var normalField: EditText
    private lateinit var passwordField: EditText
    private lateinit var overflowField: EditText

    private val controlReceiver =
        object : BroadcastReceiver() {
            override fun onReceive(
                context: Context,
                intent: Intent,
            ) {
                if (intent.getBooleanExtra(EXTRA_FINISH, false)) {
                    finishAndRemoveTask()
                    if (isOrderedBroadcast) {
                        setResultCode(RESULT_OK)
                    }
                    return
                }
                if (!replyFillActive) return
                applyControlExtras(intent)
                if (isOrderedBroadcast) {
                    setResultCode(RESULT_OK)
                    setResultExtras(
                        Bundle().apply {
                            putString(KEY_NORMAL, normalField.text?.toString().orEmpty())
                            putString(KEY_PASSWORD, passwordField.text?.toString().orEmpty())
                            putString(KEY_OVERFLOW, overflowField.text?.toString().orEmpty())
                        },
                    )
                }
            }
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (intent?.getBooleanExtra(EXTRA_FINISH, false) == true) {
            finishAndRemoveTask()
            return
        }
        if (intent?.getBooleanExtra(EXTRA_REPLY_FILL_MODE, false) == true) {
            showReplyFillUi()
            applyControlExtras(intent)
        } else {
            showLaunchReadinessUi()
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        if (intent.getBooleanExtra(EXTRA_FINISH, false)) {
            finishAndRemoveTask()
            return
        }
        if (intent.getBooleanExtra(EXTRA_REPLY_FILL_MODE, false)) {
            showReplyFillUi()
            applyControlExtras(intent)
        } else if (intent.action == Intent.ACTION_MAIN) {
            showLaunchReadinessUi()
        }
    }

    override fun onDestroy() {
        unregisterControlReceiver()
        super.onDestroy()
    }

    private fun showLaunchReadinessUi() {
        replyFillActive = false
        unregisterControlReceiver()
        val root =
            LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER
                setBackgroundColor(Color.WHITE)
                setPadding(48, 48, 48, 48)
            }
        val label =
            TextView(this).apply {
                text = READY_TEXT
                textSize = 20f
                setTextColor(Color.BLACK)
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_YES
            }
        root.addView(label)
        setContentView(root)
    }

    private fun showReplyFillUi() {
        window.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_HIDDEN)
        if (!replyFillActive) {
            val root =
                LinearLayout(this).apply {
                    orientation = LinearLayout.VERTICAL
                    gravity = Gravity.TOP
                    setBackgroundColor(Color.WHITE)
                    setPadding(dp(16), dp(72), dp(16), dp(24))
                }
            root.addView(
                TextView(this).apply {
                    text = LABEL
                    textSize = 18f
                    setTextColor(Color.BLACK)
                    importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_YES
                    setPadding(0, 0, 0, dp(12))
                },
            )
            normalField =
                buildField(
                    description = NORMAL_FIELD_DESC,
                    fieldInputType = InputType.TYPE_CLASS_TEXT,
                    fieldFilters = emptyArray(),
                )
            passwordField =
                buildField(
                    description = PASSWORD_FIELD_DESC,
                    fieldInputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD,
                    fieldFilters = emptyArray(),
                )
            overflowField =
                buildField(
                    description = OVERFLOW_FIELD_DESC,
                    fieldInputType = InputType.TYPE_CLASS_TEXT,
                    fieldFilters = arrayOf(InputFilter.LengthFilter(MAX_SHORT_LENGTH)),
                )
            addLabeledField(root, "Normal", normalField)
            addLabeledField(root, "Password", passwordField)
            addLabeledField(root, "Short (max $MAX_SHORT_LENGTH)", overflowField)
            setContentView(root)
            replyFillActive = true
        }
        if (!receiverRegistered) {
            registerReceiver(
                controlReceiver,
                IntentFilter(ACTION_REPLY_FILL_CONTROL),
                Context.RECEIVER_EXPORTED,
            )
            receiverRegistered = true
        }
    }

    private fun unregisterControlReceiver() {
        if (!receiverRegistered) return
        receiverRegistered = false
        try {
            unregisterReceiver(controlReceiver)
        } catch (_: IllegalArgumentException) {
            // Already unregistered by the platform.
        }
    }

    private fun applyControlExtras(intent: Intent) {
        if (intent.getBooleanExtra(EXTRA_RESET, false)) {
            normalField.setText(intent.getStringExtra(EXTRA_NORMAL_TEXT).orEmpty())
            passwordField.setText(intent.getStringExtra(EXTRA_PASSWORD_TEXT).orEmpty())
            overflowField.setText(intent.getStringExtra(EXTRA_OVERFLOW_TEXT).orEmpty())
        }
        val focusTarget =
            when (intent.getStringExtra(EXTRA_FOCUS_FIELD)) {
                FOCUS_NORMAL -> normalField
                FOCUS_PASSWORD -> passwordField
                FOCUS_OVERFLOW -> overflowField
                else -> null
            }
        if (focusTarget != null) {
            focusTarget.requestFocus()
            focusTarget.setSelection(focusTarget.text?.length ?: 0)
        }
    }

    private fun addLabeledField(
        parent: LinearLayout,
        title: String,
        field: EditText,
    ) {
        parent.addView(
            TextView(this).apply {
                text = title
                textSize = 14f
                setTextColor(Color.DKGRAY)
                setPadding(0, dp(8), 0, dp(2))
            },
        )
        parent.addView(
            field,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ),
        )
    }

    private fun buildField(
        description: String,
        fieldInputType: Int,
        fieldFilters: Array<InputFilter>,
    ): EditText =
        EditText(this).apply {
            contentDescription = description
            inputType = fieldInputType
            filters = fieldFilters
            showSoftInputOnFocus = false
            isSaveEnabled = false
            isFocusable = true
            isFocusableInTouchMode = true
            isEnabled = true
            minimumHeight = dp(52)
            setTextColor(Color.BLACK)
            setBackgroundColor(Color.rgb(244, 244, 246))
            setPadding(dp(12), dp(10), dp(12), dp(10))
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_YES
        }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).roundToInt()

    companion object {
        const val LABEL = "Hermes Launch Probe"
        const val READY_TEXT = "Hermes Launch Probe Ready"
        const val EXTRA_FINISH = "finish_probe"
        const val EXTRA_REPLY_FILL_MODE = "reply_fill_mode"
        const val ACTION_REPLY_FILL_CONTROL = "app.hermes.android.debug.test.REPLY_FILL_CONTROL"
        const val EXTRA_RESET = "reset_fields"
        const val EXTRA_NORMAL_TEXT = "normal_text"
        const val EXTRA_PASSWORD_TEXT = "password_text"
        const val EXTRA_OVERFLOW_TEXT = "overflow_text"
        const val EXTRA_FOCUS_FIELD = "focus_field"
        const val FOCUS_NORMAL = "normal"
        const val FOCUS_PASSWORD = "password"
        const val FOCUS_OVERFLOW = "overflow"
        const val KEY_NORMAL = "normal"
        const val KEY_PASSWORD = "password"
        const val KEY_OVERFLOW = "overflow"
        const val NORMAL_FIELD_DESC = "PH10 Normal Field"
        const val PASSWORD_FIELD_DESC = "PH10 Password Field"
        const val OVERFLOW_FIELD_DESC = "PH10 Short Field"
        const val MAX_SHORT_LENGTH = 8
    }
}
