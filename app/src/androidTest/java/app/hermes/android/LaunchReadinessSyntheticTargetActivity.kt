package app.hermes.android

import android.app.Activity
import android.content.Intent
import android.graphics.Color
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.widget.LinearLayout
import android.widget.TextView

/**
 * Dedicated zero-data synthetic launcher target used only by instrumentation tests to exercise
 * real cold-launch foreground readiness without touching user or system applications.
 */
class LaunchReadinessSyntheticTargetActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (intent?.getBooleanExtra(EXTRA_FINISH, false) == true) {
            finishAndRemoveTask()
            return
        }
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

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        if (intent.getBooleanExtra(EXTRA_FINISH, false)) {
            finishAndRemoveTask()
        }
    }

    companion object {
        const val LABEL = "Hermes Launch Probe"
        const val READY_TEXT = "Hermes Launch Probe Ready"
        const val EXTRA_FINISH = "finish_probe"
    }
}
