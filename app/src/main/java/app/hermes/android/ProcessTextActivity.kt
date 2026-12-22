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
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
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
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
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
        fun fromWire(raw: String?): ExternalHandoffSource? =
            entries.firstOrNull { it.wireValue == raw?.trim()?.lowercase() }
    }
}

internal enum class ProcessTextPreset(
    val label: String,
    val prefix: String,
) {
    ASK_DIRECTLY("直接发给 Agent", ""),
    EXPLAIN("解释说明", "请简明解释以下内容：\n\n"),
    SUMMARIZE("提炼总结", "请提炼以下内容的核心要点：\n\n"),
    TRANSLATE("翻译", "请将以下内容自然流畅地翻译为中文（若已是中文则译为英文）：\n\n"),
    POLISH("润色改写", "请润色改写以下文本，保持原意并提升清晰度：\n\n"),
}

internal data class ExternalHandoffRequest(
    val source: ExternalHandoffSource,
    val text: String,
    val readOnly: Boolean,
)

internal data class ParsedExternalHandoff(
    val source: ExternalHandoffSource,
    val profile: String,
    val prompt: String,
    val accountHash: String?,
)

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
    return filtered.trim()
}

internal fun parseProcessTextOrAssistIntent(intent: Intent?): ExternalHandoffRequest? {
    val action = intent?.action ?: return null
    return when (action) {
        Intent.ACTION_PROCESS_TEXT -> {
            val selected = sanitizeCapturedExternalText(intent.getCharSequenceExtra(Intent.EXTRA_PROCESS_TEXT))
            val readOnly = intent.getBooleanExtra(Intent.EXTRA_PROCESS_TEXT_READONLY, true)
            ExternalHandoffRequest(
                source = ExternalHandoffSource.PROCESS_TEXT,
                text = selected,
                readOnly = readOnly,
            )
        }
        Intent.ACTION_ASSIST -> {
            val captured =
                sanitizeCapturedExternalText(
                    intent.getCharSequenceExtra(Intent.EXTRA_TEXT)
                        ?: intent.getStringExtra(Intent.EXTRA_SUBJECT),
                )
            ExternalHandoffRequest(
                source = ExternalHandoffSource.ASSIST,
                text = captured,
                readOnly = true,
            )
        }
        else -> null
    }
}

internal fun buildHandoffPrompt(
    preset: ProcessTextPreset,
    capturedText: String,
    customInstruction: String = "",
): String {
    val cleanInstruction = customInstruction.trim()
    val cleanText = capturedText.trim()
    return when {
        cleanInstruction.isNotEmpty() && cleanText.isNotEmpty() -> "$cleanInstruction\n\n$cleanText"
        cleanInstruction.isNotEmpty() -> cleanInstruction
        cleanText.isNotEmpty() -> preset.prefix + cleanText
        else -> ""
    }.take(MAX_PROCESS_TEXT_CHARS)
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
            BackHandler { finish() }
            HermesTheme {
                val account = dashboard.account
                var profiles by remember { mutableStateOf(emptyList<String>()) }
                var selectedProfile by rememberSaveable { mutableStateOf("") }
                var selectedPreset by rememberSaveable { mutableStateOf(ProcessTextPreset.ASK_DIRECTLY) }
                var capturedText by rememberSaveable { mutableStateOf(request.text) }
                var customInstruction by rememberSaveable { mutableStateOf("") }
                var loadError by remember { mutableStateOf<String?>(null) }

                LaunchedEffect(account) {
                    if (account == null || !account.api.hasSession()) {
                        profiles = emptyList()
                        selectedProfile = ""
                        loadError = "请先在 Hermes 中登录或连接到服务器后再使用。"
                        return@LaunchedEffect
                    }
                    val known = account.api.nativeGateway.knownDirectory
                    if (known != null && known.profiles.isNotEmpty()) {
                        profiles = known.profiles
                        if (selectedProfile !in profiles) selectedProfile = known.defaultProfile
                    }
                    runCatching { account.api.nativeGateway.profileDirectory() }
                        .onSuccess { dir ->
                            profiles = dir.profiles
                            if (selectedProfile !in profiles) selectedProfile = dir.defaultProfile
                            loadError = null
                        }.onFailure { err ->
                            if (err is CancellationException) throw err
                            if (profiles.isEmpty()) {
                                loadError = "暂时无法获取可用 Agent 列表，请打开主应用重试。"
                            }
                        }
                }

                val finalPrompt = buildHandoffPrompt(selectedPreset, capturedText, customInstruction)
                val accountHash = account?.storage?.identity?.let(::externalHandoffAccountHash)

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
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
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

                        if (profiles.isNotEmpty()) {
                            Text("选择目标 Agent", style = MaterialTheme.typography.labelLarge)
                            Row(
                                modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                profiles.forEach { profile ->
                                    HermesFilterChip(
                                        label = profile,
                                        selected = selectedProfile == profile,
                                        onClick = { selectedProfile = profile },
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

                        OutlinedTextField(
                            value = customInstruction,
                            onValueChange = { customInstruction = it },
                            label = { Text("自定义要求（可选）") },
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth(),
                        )

                        OutlinedTextField(
                            value = capturedText,
                            onValueChange = { capturedText = it.take(MAX_PROCESS_TEXT_CHARS) },
                            label = { Text(if (request.source == ExternalHandoffSource.ASSIST) "输入问题或上下文" else "已捕获文本") },
                            modifier = Modifier.fillMaxWidth().heightIn(min = 84.dp, max = 180.dp),
                        )

                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
                        ) {
                            if (!request.readOnly && capturedText.isNotBlank()) {
                                TextButton(
                                    onClick = {
                                        setResult(
                                            Activity.RESULT_OK,
                                            Intent().putExtra(Intent.EXTRA_PROCESS_TEXT, capturedText),
                                        )
                                        finish()
                                    },
                                ) { Text("回填文本") }
                            }
                            Button(
                                enabled = selectedProfile.isNotBlank() && finalPrompt.isNotBlank(),
                                onClick = {
                                    val launch =
                                        Intent(this@ProcessTextActivity, MainActivity::class.java)
                                            .setAction(HERMES_ACTION_EXTERNAL_HANDOFF)
                                            .putExtra(EXTRA_HANDOFF_SOURCE, request.source.wireValue)
                                            .putExtra(EXTRA_HANDOFF_PROFILE, selectedProfile)
                                            .putExtra(EXTRA_HANDOFF_PROMPT, finalPrompt)
                                            .apply {
                                                accountHash?.let { putExtra(EXTRA_HANDOFF_ACCOUNT_HASH, it) }
                                            }.addFlags(
                                                Intent.FLAG_ACTIVITY_NEW_TASK or
                                                    Intent.FLAG_ACTIVITY_CLEAR_TOP or
                                                    Intent.FLAG_ACTIVITY_SINGLE_TOP,
                                            )
                                    startActivity(launch)
                                    finish()
                                },
                            ) { Text("发送到 Agent") }
                        }
                    }
                }
            }
        }
    }
}
