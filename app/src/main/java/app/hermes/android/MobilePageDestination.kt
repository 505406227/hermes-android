package app.hermes.android

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import java.util.UUID

/** A page stays in memory until the user confirms a private destination. It never enters the Android share ledger. */
internal class MobilePageDestination(
    draft: PhoneAssistDraft,
    val dismiss: () -> Unit,
) {
    val batch = SharedContentBatch(UUID.randomUUID().toString(), emptyList(), "来自 ${draft.appLabel} 的页面摘录\n${draft.text}")
    var notice by mutableStateOf<String?>(null)
        private set

    fun place(target: SessionState): Boolean {
        if (!target.appendToDraft(batch.text)) {
            notice = "未能保存页面摘录，请重试"
            return false
        }
        dismiss()
        return true
    }
}
