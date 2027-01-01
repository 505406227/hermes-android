package app.hermes.android

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException

internal const val HERMES_ACTION_EXTERNAL_HANDOFF: String = "app.hermes.android.EXTERNAL_TEXT_HANDOFF"
internal const val EXTRA_HANDOFF_PROFILE: String = "hermes_handoff_profile"
internal const val EXTRA_HANDOFF_PROMPT: String = "hermes_handoff_prompt"
internal const val EXTRA_HANDOFF_SOURCE: String = "hermes_handoff_source"
internal const val EXTRA_HANDOFF_ACCOUNT_HASH: String = "hermes_handoff_account_hash"

internal const val MAX_PROCESS_TEXT_CHARS: Int = 32_000

/**
 * Canonical 64-character SHA-256 account identity digest shared across [ProcessTextActivity]
 * (`ACTION_PROCESS_TEXT` / `ACTION_ASSIST`), `MainActivity`, and notification quick replies.
 */
internal fun externalHandoffAccountHash(identity: String): String = phoneTextDigest(identity)

internal fun matchesExternalHandoffAccountHash(
    accountHashRaw: String?,
    expectedAccountHash: String?,
): Boolean {
    val expected = expectedAccountHash?.trim()?.takeIf { it.isNotEmpty() } ?: return false
    val actual = accountHashRaw?.trim()?.takeIf { it.isNotEmpty() } ?: return false
    return actual == expected
}

internal enum class ExternalHandoffSource(
    val wireValue: String,
    val label: String,
) {
    PROCESS_TEXT("process_text", "划词选中"),
    ASSIST("assist", "数字助理"),
    ;

    companion object {
        fun fromWire(raw: String?): ExternalHandoffSource? = entries.firstOrNull { it.wireValue == raw?.trim()?.lowercase() }
    }
}

internal enum class ProcessTextPreset(
    val label: String,
    val prefix: String,
) {
    ASK_DIRECTLY("保留原文", ""),
    EXPLAIN("解释说明", "请简明解释以下内容：\n\n"),
    SUMMARIZE("提炼总结", "请提炼以下内容的核心要点：\n\n"),
    TRANSLATE("翻译", "请将以下内容自然流畅地翻译为中文（若已是中文则译为英文）：\n\n"),
    POLISH("润色改写", "请润色改写以下文本，保持原意并提升清晰度：\n\n"),
}

internal data class ExternalHandoffRequest(
    val source: ExternalHandoffSource,
    val text: String,
    val readOnly: Boolean,
    val truncated: Boolean = false,
) {
    override fun toString() = "ExternalHandoffRequest(source=$source, text=redacted)"
}

internal data class ParsedExternalHandoff(
    val source: ExternalHandoffSource,
    val profile: String,
    val prompt: String,
    val accountHash: String?,
) {
    override fun toString(): String = "ExternalHandoff(source=$source, profile=$profile, prompt=redacted)"
}

internal fun sanitizeCapturedExternalText(raw: CharSequence?): String {
    if (raw == null) return ""
    val filtered =
        buildString(minOf(raw.length, MAX_PROCESS_TEXT_CHARS)) {
            for (ch in raw) {
                if (length >= MAX_PROCESS_TEXT_CHARS) break
                if (ch == '\n' || ch == '\t' || !ch.isISOControl()) {
                    append(ch)
                }
            }
        }
    return filtered.dropLastWhile { it.isHighSurrogate() }.trim()
}

/** Android text extras and the editor use UTF-16 offsets. Never split a scalar at the boundary. */
internal fun completeUtf16PrefixLength(
    text: CharSequence,
    limit: Int,
): Int {
    val end = minOf(text.length, limit)
    var index = 0
    while (index < end) {
        val c = text[index]
        when {
            c.isLowSurrogate() -> break
            !c.isHighSurrogate() -> index++
            index + 1 < end && text[index + 1].isLowSurrogate() -> index += 2
            else -> break
        }
    }
    return index
}

internal fun parseProcessTextOrAssistIntent(intent: Intent?): ExternalHandoffRequest? {
    val source =
        when (intent?.action ?: return null) {
            Intent.ACTION_PROCESS_TEXT -> ExternalHandoffSource.PROCESS_TEXT
            Intent.ACTION_ASSIST -> ExternalHandoffSource.ASSIST
            else -> return null
        }
    val selection = source == ExternalHandoffSource.PROCESS_TEXT
    val raw =
        if (selection) {
            intent.getCharSequenceExtra(Intent.EXTRA_PROCESS_TEXT)
        } else {
            intent.getCharSequenceExtra(Intent.EXTRA_TEXT) ?: intent.getStringExtra(Intent.EXTRA_SUBJECT)
        }
    val original = raw ?: ""
    val end = completeUtf16PrefixLength(original, MAX_PROCESS_TEXT_CHARS)
    return ExternalHandoffRequest(
        source = source,
        text = original.subSequence(0, end).toString(),
        readOnly = !selection || intent.getBooleanExtra(Intent.EXTRA_PROCESS_TEXT_READONLY, true),
        truncated = end < original.length,
    )
}

/** Reject an invalid change as a whole. Neither button may act on stale text after a rejected edit. */
internal class HandoffField(
    initial: String,
    rejected: String = "",
) {
    var text by mutableStateOf(initial)
        private set
    var error by mutableStateOf(rejected)
        private set

    fun edit(proposed: String) {
        error =
            when {
                proposed.length > MAX_PROCESS_TEXT_CHARS -> "文字过长，内容未改。请分段粘贴。"
                !complete(proposed) -> "有字符不完整，内容未改。请重新粘贴。"
                else -> {
                    text = proposed
                    ""
                }
            }
    }

    private fun complete(value: String) = completeUtf16PrefixLength(value, MAX_PROCESS_TEXT_CHARS) == value.length

    fun accepted(): String? = text.takeIf { error.isEmpty() && complete(it) }

    fun replacementFor(request: ExternalHandoffRequest): String? {
        if (request.source != ExternalHandoffSource.PROCESS_TEXT || request.readOnly || request.truncated) return null
        return accepted()?.takeIf { it.isNotEmpty() }
    }

    companion object {
        val Saver =
            listSaver<HandoffField, String>(
                save = { listOf(it.text, it.error) },
                restore = { HandoffField(it[0], it[1]) },
            )
    }
}

internal fun buildHandoffPrompt(
    preset: ProcessTextPreset,
    capturedText: String,
    customInstruction: String = "",
): String {
    val cleanInstruction = sanitizeCapturedExternalText(customInstruction)
    val cleanText = sanitizeCapturedExternalText(capturedText)
    return when {
        cleanInstruction.isNotEmpty() && cleanText.isNotEmpty() -> "$cleanInstruction\n\n$cleanText"
        cleanInstruction.isNotEmpty() -> cleanInstruction
        cleanText.isNotEmpty() -> preset.prefix + cleanText
        else -> ""
    }
}

internal fun parseExternalHandoffParams(
    action: String?,
    sourceWire: String?,
    profileRaw: String?,
    promptRaw: CharSequence?,
    accountHashRaw: String?,
    expectedAccountHash: String?,
): ParsedExternalHandoff? {
    if (action != HERMES_ACTION_EXTERNAL_HANDOFF) return null
    if (!matchesExternalHandoffAccountHash(accountHashRaw, expectedAccountHash)) return null
    val hash = accountHashRaw!!.trim()
    val source = ExternalHandoffSource.fromWire(sourceWire) ?: return null
    val profile =
        profileRaw
            ?.trim()
            ?.takeIf { nativeProfileName.matches(it) && it !in setOf("all", "current") }
            ?: return null
    if (promptRaw == null || completeUtf16PrefixLength(promptRaw, MAX_PROCESS_TEXT_CHARS) != promptRaw.length) return null
    val prompt = sanitizeCapturedExternalText(promptRaw)
    if (prompt.isEmpty()) return null
    return ParsedExternalHandoff(
        source = source,
        profile = profile,
        prompt = prompt,
        accountHash = hash,
    )
}

internal fun parseExternalHandoffIntent(
    intent: Intent?,
    expectedAccountHash: String?,
): ParsedExternalHandoff? {
    if (intent == null) return null
    return parseExternalHandoffParams(
        action = intent.action,
        sourceWire = intent.getStringExtra(EXTRA_HANDOFF_SOURCE),
        profileRaw = intent.getStringExtra(EXTRA_HANDOFF_PROFILE),
        promptRaw = intent.getStringExtra(EXTRA_HANDOFF_PROMPT),
        accountHashRaw = intent.getStringExtra(EXTRA_HANDOFF_ACCOUNT_HASH),
        expectedAccountHash = expectedAccountHash,
    )
}

internal fun parseExternalHandoffIntentForIdentity(
    intent: Intent?,
    activeAccountIdentity: String?,
): ParsedExternalHandoff? {
    val expectedHash = activeAccountIdentity?.takeIf { it.isNotBlank() }?.let(::externalHandoffAccountHash)
    return parseExternalHandoffIntent(intent, expectedHash)
}

/**
 * Handles Android `ACTION_PROCESS_TEXT` (text-selection context menu) and `ACTION_ASSIST`
 * (digital assistant trigger), allowing the user to pick the target authorized Agent
 * and action preset before handing off cleanly to `MainActivity`.
 */
@OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)
class ProcessTextActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val request = parseProcessTextOrAssistIntent(intent)
        if (request == null) {
            finish()
            return
        }
        window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        window.setBackgroundDrawableResource(android.R.color.transparent)

        val dashboard = DashboardSessions.get(applicationContext)
        setContent {
            ProvideActivityHermesLocale {
                BackHandler { finish() }
                HermesAppTheme(remember { HermesThemePreferences.create(applicationContext) }) {
                    val account = remember { dashboard.account }
                    val accountHash = account?.storage?.identity?.let(::externalHandoffAccountHash)
                    val expectedHash = rememberSaveable { accountHash.orEmpty() }
                    val gateway = account?.api?.nativeGateway
                    val authentication = rememberSaveable { mutableStateOf(gateway?.authenticationGeneration) }.value

                    fun sameAccount() =
                        dashboard.account === account &&
                            accountHash.orEmpty() == expectedHash &&
                            gateway?.authenticationGeneration == authentication
                    if (!sameAccount()) {
                        LaunchedEffect(Unit) { finish() }
                        return@HermesAppTheme
                    }
                    var profiles by remember { mutableStateOf(gateway?.knownDirectory?.profiles.orEmpty()) }
                    var selectedProfile by remember { mutableStateOf("") }
                    var selectedAccess by remember { mutableStateOf<PhoneProfileAccess?>(null) }
                    var selectedPreset by rememberSaveable { mutableStateOf(ProcessTextPreset.ASK_DIRECTLY) }
                    val signedIn = account != null && account.api.hasSession()
                    var loadError by remember { mutableStateOf(if (signedIn) null else "请先在 Hermes 中连接服务器。") }
                    var refresh by remember { mutableStateOf(0) }
                    var loading by remember { mutableStateOf(false) }
                    LaunchedEffect(refresh) {
                        if (refresh == 0 || gateway == null || !signedIn || !sameAccount()) return@LaunchedEffect
                        try {
                            val directory = gateway.profileDirectory()
                            if (!sameAccount()) return@LaunchedEffect
                            profiles = directory.profiles
                            loadError = if (profiles.isEmpty()) "没有可用的 Bot。请检查连接。" else null
                        } catch (err: CancellationException) {
                            throw err
                        } catch (_: Exception) {
                            loadError = "无法刷新 Bot 列表。检查连接后重试。"
                        } finally {
                            loading = false
                        }
                    }
                    LaunchedEffect(selectedAccess) {
                        val original = selectedAccess ?: return@LaunchedEffect
                        original.awaitRevocation()
                        if (selectedAccess === original) {
                            profiles = profiles - selectedProfile
                            selectedAccess = null
                            selectedProfile = ""
                            loadError = "原 Bot 已不可用。请重新选择。"
                        }
                    }
                    Surface(
                        shape = RoundedCornerShape(24.dp),
                        modifier = Modifier.fillMaxWidth().padding(16.dp),
                    ) {
                        Column(
                            modifier =
                                Modifier
                                    .fillMaxWidth()
                                    .padding(16.dp)
                                    .verticalScroll(rememberScrollState()),
                            verticalArrangement = Arrangement.spacedBy(10.dp),
                        ) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Text(
                                    text = "交给 Hermes · ${request.source.label}",
                                    style = MaterialTheme.typography.titleMedium,
                                    fontWeight = FontWeight.SemiBold,
                                    modifier = Modifier.weight(1f),
                                )
                                TextButton(onClick = { finish() }) { Text("取消") }
                            }

                            if (!loadError.isNullOrBlank()) {
                                Text(
                                    text = loadError.orEmpty(),
                                    color = MaterialTheme.colorScheme.error,
                                    style = MaterialTheme.typography.bodySmall,
                                )
                            }

                            if (signedIn) {
                                TextButton(
                                    enabled = !loading,
                                    onClick = {
                                        if (!loading) {
                                            loading = true
                                            refresh++
                                        }
                                    },
                                ) {
                                    Text(
                                        if (loading) {
                                            "正在获取 Bot…"
                                        } else if (profiles.isEmpty()) {
                                            "获取 Bot 列表"
                                        } else {
                                            "刷新 Bot 列表"
                                        },
                                    )
                                }
                            }
                            if (profiles.isNotEmpty()) {
                                Text("选择接收草稿的 Bot", style = MaterialTheme.typography.labelLarge)
                                Row(
                                    modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                                ) {
                                    profiles.forEach { profile ->
                                        HermesFilterChip(
                                            label = profile,
                                            selected = selectedProfile == profile,
                                            onClick = {
                                                val access = gateway?.phoneProfileAccess(profile)
                                                if (sameAccount() && access?.current == true) {
                                                    selectedProfile = profile
                                                    selectedAccess = access
                                                } else {
                                                    loadError = "原 Bot 已不可用。请刷新列表。"
                                                }
                                            },
                                        )
                                    }
                                }
                            }

                            Text("快捷指令", style = MaterialTheme.typography.labelLarge)
                            Row(
                                modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                ProcessTextPreset.entries.forEach { preset ->
                                    HermesFilterChip(
                                        label = preset.label,
                                        selected = selectedPreset == preset,
                                        onClick = { selectedPreset = preset },
                                    )
                                }
                            }

                            ProcessTextFields(
                                request = request,
                                preset = selectedPreset,
                                ready = signedIn && !loading && selectedProfile in profiles && selectedAccess?.current == true,
                                onReplace = { exactText ->
                                    setResult(Activity.RESULT_OK, Intent().putExtra(Intent.EXTRA_PROCESS_TEXT, exactText))
                                    finish()
                                },
                                onReview = { prompt ->
                                    if (loading ||
                                        !sameAccount() ||
                                        account?.api?.hasSession() != true ||
                                        selectedAccess?.current != true ||
                                        selectedProfile !in profiles ||
                                        gateway?.phoneProfileAccess(selectedProfile) !== selectedAccess
                                    ) {
                                        loadError = "连接或权限已变化。请重新选择。"
                                    } else {
                                        val launch =
                                            Intent(this@ProcessTextActivity, MainActivity::class.java)
                                                .setAction(HERMES_ACTION_EXTERNAL_HANDOFF)
                                                .putExtra(EXTRA_HANDOFF_SOURCE, request.source.wireValue)
                                                .putExtra(EXTRA_HANDOFF_PROFILE, selectedProfile)
                                                .putExtra(EXTRA_HANDOFF_PROMPT, prompt)
                                                .putExtra(EXTRA_HANDOFF_ACCOUNT_HASH, accountHash)
                                                .addFlags(
                                                    Intent.FLAG_ACTIVITY_NEW_TASK or
                                                        Intent.FLAG_ACTIVITY_CLEAR_TOP or
                                                        Intent.FLAG_ACTIVITY_SINGLE_TOP,
                                                )
                                        startActivity(launch)
                                        finish()
                                    }
                                },
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun HandoffError(message: String) {
    if (message.isNotEmpty()) {
        Text(
            message,
            modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
            color = MaterialTheme.colorScheme.error,
            style = MaterialTheme.typography.bodySmall,
        )
    }
}

@OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)
@Composable
internal fun ProcessTextFields(
    request: ExternalHandoffRequest,
    preset: ProcessTextPreset,
    ready: Boolean,
    onReplace: (String) -> Unit,
    onReview: (String) -> Unit,
) {
    val source = rememberSaveable(request, saver = HandoffField.Saver) { HandoffField(request.text) }
    val instruction = rememberSaveable(request, saver = HandoffField.Saver) { HandoffField("") }

    fun currentPrompt(): String {
        val text = source.accepted() ?: return ""
        val custom = instruction.accepted() ?: return ""
        return buildHandoffPrompt(preset, text, custom)
    }
    val prompt = currentPrompt()
    OutlinedTextField(
        value = instruction.text,
        onValueChange = instruction::edit,
        label = { Text("自定义要求（可选）") },
        singleLine = true,
        isError = instruction.error.isNotEmpty(),
        modifier = Modifier.fillMaxWidth().testTag("handoff-instruction"),
    )
    HandoffError(instruction.error)
    OutlinedTextField(
        value = source.text,
        onValueChange = source::edit,
        label = { Text(if (request.source == ExternalHandoffSource.ASSIST) "输入问题或上下文" else "选中文字") },
        isError = source.error.isNotEmpty(),
        minLines = 2,
        maxLines = 6,
        modifier = Modifier.fillMaxWidth().testTag("handoff-selection"),
    )
    HandoffError(source.error)
    if (request.truncated) {
        Text(
            if (request.readOnly) {
                "只导入了前一部分。请分段选择。"
            } else {
                "只导入了前一部分，无法回填。请返回原应用分段选择。"
            },
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
    if (prompt.length > MAX_PROCESS_TEXT_CHARS) HandoffError("文字和指令合起来过长。请缩短后再试。")
    FlowRow(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
    ) {
        if (request.source == ExternalHandoffSource.PROCESS_TEXT && !request.readOnly && !request.truncated) {
            TextButton(
                enabled = source.replacementFor(request) != null,
                onClick = { source.replacementFor(request)?.let(onReplace) },
            ) { Text("回填文本") }
        }
        Button(
            enabled = ready && prompt.isNotBlank() && prompt.length <= MAX_PROCESS_TEXT_CHARS,
            onClick = {
                val latest = currentPrompt()
                if (ready && latest.isNotBlank() && latest.length <= MAX_PROCESS_TEXT_CHARS) onReview(latest)
            },
        ) { Text("检查草稿") }
    }
}
