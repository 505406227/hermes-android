package app.hermes.android

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier

// Android's existing outbound approval limit counts Unicode code points, not UTF-16 code units.
private const val REASON_LIMIT = 500

internal fun String.denialReasonIssue(): String? =
    when {
        length > REASON_LIMIT * 2 || codePointCount(0, length) > REASON_LIMIT -> "此应用最多可发送 500 字。请缩短原因。"
        !Charsets.UTF_8.newEncoder().canEncode(this) -> "有字符不完整。请重新输入。"
        else -> null
    }

internal fun String?.checkedDenialReason(): String? =
    this?.trim()?.takeIf(String::isNotEmpty)?.also { reason ->
        require(reason.denialReasonIssue() == null) { "请检查拒绝原因。" }
    }

@Composable
internal fun DenialReasonInput(
    value: String,
    issue: String?,
    onValueChange: (String) -> Unit,
) {
    OutlinedTextField(
        value = value,
        onValueChange = onValueChange,
        modifier = Modifier.fillMaxWidth(),
        maxLines = 3,
        label = { Text("拒绝原因（可选）") },
        isError = issue != null,
        supportingText = { Text(issue ?: "拒绝时会将原因发给服务器。") },
    )
}
