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
internal const val DEFAULT_DENIAL_REASON_HINT_EN = "Optional. Sent with denial; the server decides whether to use it."

internal fun String.denialReasonIssue(locale: HermesLocale = HermesLocale.ZH_CN): String? {
    val zh = locale == HermesLocale.ZH_CN
    return when {
        length > REASON_LIMIT * 2 || codePointCount(0, length) > REASON_LIMIT ->
            if (zh) "此应用最多可发送 500 字。请缩短原因。" else "This app can send up to 500 characters. Shorten the reason."
        !Charsets.UTF_8.newEncoder().canEncode(this) ->
            if (zh) "有字符不完整。请重新输入。" else "Some characters are incomplete. Please re-enter."
        else -> null
    }
}

internal fun String?.checkedDenialReason(locale: HermesLocale = HermesLocale.ZH_CN): String? =
    this?.trim()?.takeIf(String::isNotEmpty)?.also { reason ->
        require(reason.denialReasonIssue(locale) == null) {
            if (locale == HermesLocale.ZH_CN) "请检查拒绝原因。" else "Please check the denial reason."
        }
    }

@Composable
internal fun DenialReasonInput(
    value: String,
    issue: String?,
    enabled: Boolean = true,
    locale: HermesLocale = LocalHermesLocale.current,
    supportingHint: String = if (locale == HermesLocale.ZH_CN) DEFAULT_DENIAL_REASON_HINT else DEFAULT_DENIAL_REASON_HINT_EN,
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
        label = { Text(if (locale == HermesLocale.ZH_CN) "拒绝原因（可选）" else "Denial reason (optional)") },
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
