package app.hermes.android

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.text.input.ImeAction

// Android's existing outbound approval limit counts Unicode code points, not UTF-16 code units.
private const val REASON_LIMIT = 500
internal const val DEFAULT_DENIAL_REASON_HINT = "可选。拒绝时会附带提交，是否采纳由服务端决定。"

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
    enabled: Boolean = true,
    supportingHint: String = DEFAULT_DENIAL_REASON_HINT,
    onValueChange: (String) -> Unit,
) {
    val focusManager = LocalFocusManager.current
    val keyboard = LocalSoftwareKeyboardController.current
    OutlinedTextField(
        value = value,
        onValueChange = onValueChange,
        enabled = enabled,
        modifier = Modifier.fillMaxWidth(),
        maxLines = 3,
        label = { Text("拒绝原因（可选）") },
        isError = issue != null,
        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
        keyboardActions =
            KeyboardActions(
                onDone = {
                    focusManager.clearFocus()
                    keyboard?.hide()
                },
            ),
        supportingText = { Text(issue ?: supportingHint) },
    )
}
