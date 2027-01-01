package app.hermes.android

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp

internal fun activeInlinePromptSuggestion(actions: NativeComposerActions?): Pair<PromptSuggestion, String>? {
    if (actions == null) return null
    val session = actions.session
    val candidate = session.suggestion ?: return null
    val text = candidate.text ?: return null
    val allowed =
        actions.owner.allowed() &&
            actions.state.current === session &&
            session.suggestion === candidate &&
            session.acceptsSuggestion() &&
            candidate.valid(text)
    return if (allowed) candidate to text else null
}

/**
 * Tight-hit-area inline "填入" pill shown ONLY when the composer is focused or IME is open
 * and the input is still empty with a valid suggestion. Deliberately omits 48dp minimum target
 * inflation so taps anywhere else on the input box focus/type without accidental fill.
 */
@Composable
internal fun InlinePromptSuggestionFillPill(
    actions: NativeComposerActions,
    candidate: PromptSuggestion,
    text: String,
    editorFocus: FocusRequester,
    modifier: Modifier = Modifier,
) {
    val locale = LocalHermesLocale.current
    val scheme = MaterialTheme.colorScheme
    val insertSuggestionLabel = stringResource(R.string.composer_insert_suggestion)
    val suggestionDesc = stringResource(R.string.composer_suggestion_cd, locale.isolateTitle(text))
    val suggestionFillLabel = stringResource(R.string.composer_suggestion_fill)

    fun allowed() =
        actions.owner.allowed() &&
            actions.state.current === actions.session &&
            actions.session.suggestion === candidate &&
            actions.session.acceptsSuggestion() &&
            candidate.valid(text)

    val chipShape = RoundedCornerShape(10.dp)
    Box(
        modifier =
            modifier
                .clip(chipShape)
                .background(scheme.surfaceContainerLow, chipShape)
                .border(0.5.dp, scheme.outlineVariant.copy(alpha = 0.6f), chipShape)
                .clickable(role = Role.Button, onClickLabel = insertSuggestionLabel) {
                    if (allowed() && actions.session.fillSuggestion(candidate, text)) {
                        if (actions.session.suggestion === candidate) actions.session.suggestion = null
                        candidate.close()
                        editorFocus.requestFocus()
                    }
                }.padding(horizontal = 7.dp, vertical = 2.dp)
                .semantics { contentDescription = suggestionDesc }
                .testTag("prompt-suggestion"),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = suggestionFillLabel,
            style = MaterialTheme.typography.labelSmall,
            fontWeight = FontWeight.Medium,
            color = scheme.onSurfaceVariant,
            maxLines = 1,
        )
    }
}

@Composable
internal fun PromptSuggestionChip(
    actions: NativeComposerActions,
    editorFocus: FocusRequester,
) {
    val pair = activeInlinePromptSuggestion(actions) ?: return
    val (candidate, text) = pair
    val locale = LocalHermesLocale.current
    val session = actions.session

    fun allowed() =
        actions.owner.allowed() &&
            actions.state.current === session &&
            session.suggestion === candidate &&
            session.acceptsSuggestion() &&
            candidate.valid(text)

    fun dismiss() {
        if (session.suggestion === candidate) session.suggestion = null
        candidate.close()
    }
    val suggestionDesc = stringResource(R.string.composer_suggestion_cd, locale.isolateTitle(text))
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        TextButton(
            onClick = {
                if (allowed() && session.fillSuggestion(candidate, text)) {
                    dismiss()
                    editorFocus.requestFocus()
                }
            },
            modifier =
                Modifier
                    .weight(1f)
                    .testTag("prompt-suggestion")
                    .semantics { contentDescription = suggestionDesc },
        ) {
            Text(
                text,
                style = MaterialTheme.typography.bodyMedium,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}
