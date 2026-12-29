package app.hermes.android

import android.graphics.Bitmap
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DatePicker
import androidx.compose.material3.DatePickerDefaults
import androidx.compose.material3.DatePickerDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TimePicker
import androidx.compose.material3.rememberDatePickerState
import androidx.compose.material3.rememberTimePickerState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.hermes.android.designsystem.HermesShimmerCard
import app.hermes.android.designsystem.hermesChevron
import app.hermes.android.designsystem.tabular
import kotlinx.coroutines.delay
import org.json.JSONObject
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId
import java.time.ZoneOffset

internal fun ScheduledTask.toAdvancedOptions(): CronAdvancedOptionsInput {
    val normalizedDeliver = normalizeCronDeliverSelection(deliver)
    return CronAdvancedOptionsInput(
        model = model?.trim()?.takeIf(String::isNotEmpty),
        provider = provider?.trim()?.takeIf(String::isNotEmpty),
        reasoningEffort = reasoningEffort?.trim()?.takeIf(String::isNotEmpty),
        repeat = repeat?.takeIf { it >= 1 },
        catchUp = catchUp,
        graceMinutes = graceMinutes?.takeIf { it in 0..1440 },
        roomDeliveryTarget = normalizedDeliver?.takeIf { it.startsWith("room:", ignoreCase = true) },
    )
}

internal fun resolveCronEditorInitialAdvancedOptions(
    original: ScheduledTask?,
    initialAdvancedOptions: CronAdvancedOptionsInput?,
): CronAdvancedOptionsInput? = initialAdvancedOptions ?: original?.toAdvancedOptions()

// Explicit draft slots isolate editable values from other Bots and from stale Bundle state.
@Composable
private fun <T : Any> rememberEditorValue(
    slot: ScheduledDraftStore.Slot?,
    vararg keys: Any?,
    initial: () -> T,
): T =
    if (slot == null) {
        rememberSaveable(*keys, init = initial)
    } else {
        remember(slot, *keys, calculation = initial)
    }

@OptIn(ExperimentalLayoutApi::class, ExperimentalMaterial3Api::class, ExperimentalMaterial3ExpressiveApi::class)
@Composable
internal fun ScheduledTaskEditor(
    original: ScheduledTask?,
    enabled: Boolean,
    initialPrompt: String? = null,
    executionBot: String,
    editable: Boolean = enabled,
    allowEdit: Boolean = true,
    deliveryTargets: List<CronDeliveryTargetOption> = emptyList(),
    safeBlueprints: List<SafeCronBlueprintPrefill> = emptyList(),
    blueprints: List<CronBlueprintItem> = emptyList(),
    requestedBlueprint: String? = null,
    blueprintLoaded: Boolean = true,
    onRefreshBlueprints: (() -> Unit)? = null,
    onInstantiateBlueprint: ((blueprintKey: String, values: Map<String, Any?>) -> Unit)? = null,
    onSaveInput: ((CronTaskWriteInput) -> Unit)? = null,
    hostedGroupTargets: List<CronRoomDeliveryOption> = emptyList(),
    modelCatalog: ModelCatalogSnapshot? = null,
    initialAdvancedOptions: CronAdvancedOptionsInput? = null,
    onSaveAdvanced: ((CronAdvancedOptionsInput) -> Unit)? = null,
    targetBotOptions: List<Pair<String, String>> = emptyList(),
    selectedTargetBot: String? = null,
    onSelectTargetBot: ((String) -> Unit)? = null,
    draftSlot: ScheduledDraftStore.Slot? = null,
    avatars: Map<String, Bitmap> = emptyMap(),
    pausedOption: PausedCronOption? = null,
    onSavePaused: ((JSONObject, PausedCronTarget) -> Unit)? = null,
    allRoomOptions: List<CronRoomDeliveryOption> = hostedGroupTargets,
    roomDeliveryNotice: String? = null,
    onSave: (JSONObject) -> Unit,
) {
    val deviceZone = ZoneId.systemDefault()
    val originalId = original?.id
    val originalTimezone = original?.timezone
    val initialZone =
        remember(originalId, originalTimezone, deviceZone) {
            originalTimezone
                ?.trim()
                ?.takeIf(::isValidIanaTimezone)
                ?.let(ZoneId::of) ?: deviceZone
        }
    val parsedOriginal =
        remember(originalId, initialZone) {
            original?.let { parseCronScheduleInput(it.schedule, initialZone) }
        }
    val preserveOriginal = original != null && (original.schedule.preserveOriginal || parsedOriginal == null)
    val defaultSchedule =
        remember(originalId, parsedOriginal, initialZone) {
            parsedOriginal ?: CronScheduleInput(
                kind = CronScheduleKind.ONCE,
                hour = 9,
                minute = 0,
                weekdays = setOf(1),
                dayOfMonth = 1,
                intervalValue = 30,
                intervalUnit = CronIntervalUnit.MINUTES,
            )
        }
    val defaultDate =
        remember(originalId, parsedOriginal, initialZone) {
            parsedOriginal?.onceEpochMillis?.let { Instant.ofEpochMilli(it).atZone(initialZone).toLocalDate() }
                ?: LocalDate.now(initialZone).plusDays(1)
        }

    val restored = remember(draftSlot) { draftSlot?.draft }
    var pausedInstall by rememberEditorValue(draftSlot, originalId) {
        mutableStateOf(restored?.pausedInstall?.takeIf { original == null })
    }
    val pausedTarget =
        pausedOption?.target?.takeIf {
            it.installId == pausedInstall && it.profile == selectedTargetBot && it.draftId == draftSlot?.draftId
        }
    val restoredZone =
        restored?.phoneZone?.takeIf {
            restored.kind == CronScheduleKind.ONCE && it != deviceZone.id && isValidIanaTimezone(it)
        }
    val forTarget =
        remember(draftSlot, selectedTargetBot) {
            draftSlot?.draft?.takeIf { it.target == (selectedTargetBot ?: original?.profile) }
        }
    var name by rememberEditorValue(draftSlot, originalId, initialPrompt) {
        mutableStateOf(
            restored?.title ?: original?.name ?: initialPrompt?.let(::taskNameFromPrompt).orEmpty(),
        )
    }
    var prompt by rememberEditorValue(draftSlot, originalId, initialPrompt) {
        mutableStateOf(restored?.prompt ?: original?.prompt ?: initialPrompt.orEmpty())
    }
    var kindName by rememberEditorValue(draftSlot, originalId, originalTimezone) {
        mutableStateOf(
            restored?.kind?.name ?: defaultSchedule.kind.name,
        )
    }
    var dateText by rememberEditorValue(draftSlot, originalId, originalTimezone) {
        mutableStateOf((restored?.date ?: defaultDate).toString())
    }
    var timeText by rememberEditorValue(draftSlot, originalId, originalTimezone) {
        mutableStateOf((restored?.time ?: LocalTime.of(defaultSchedule.hour, defaultSchedule.minute)).toString())
    }
    var weekdaysCsv by rememberEditorValue(draftSlot, originalId, originalTimezone) {
        mutableStateOf((restored?.weekdays ?: defaultSchedule.weekdays).sorted().joinToString(","))
    }
    var dayOfMonth by rememberEditorValue(draftSlot, originalId, originalTimezone) {
        mutableIntStateOf(
            restored?.day ?: defaultSchedule.dayOfMonth,
        )
    }
    var intervalValue by rememberEditorValue(draftSlot, originalId, originalTimezone) {
        mutableIntStateOf(
            restored?.interval ?: defaultSchedule.intervalValue,
        )
    }
    var intervalUnitName by rememberEditorValue(draftSlot, originalId, originalTimezone) {
        mutableStateOf(
            restored?.unit?.name ?: defaultSchedule.intervalUnit.name,
        )
    }
    val effectiveEditable = editable && (original == null || allowEdit)
    val effectiveSaveEnabled = enabled && (original == null || allowEdit)
    var selectedTimezone by rememberEditorValue(draftSlot, originalId, originalTimezone) {
        mutableStateOf(if (restored != null) restored.timezone ?: restoredZone else originalTimezone?.trim()?.takeIf(::isValidIanaTimezone))
    }
    var selectedDeliver by rememberEditorValue(draftSlot, originalId, selectedTargetBot) {
        mutableStateOf(normalizeCronDeliverSelection(if (forTarget != null) forTarget.deliver else original?.deliver))
    }
    val resolvedInitialAdvanced =
        remember(original, initialAdvancedOptions) {
            resolveCronEditorInitialAdvancedOptions(original, initialAdvancedOptions)
        }
    var selectedModel by rememberEditorValue(draftSlot, originalId, selectedTargetBot) {
        mutableStateOf(
            if (forTarget != null) forTarget.model else resolvedInitialAdvanced?.model,
        )
    }
    var selectedProvider by rememberEditorValue(draftSlot, originalId, selectedTargetBot) {
        mutableStateOf(
            if (forTarget != null) forTarget.provider else resolvedInitialAdvanced?.provider,
        )
    }
    var selectedReasoningEffort by rememberEditorValue(draftSlot, originalId, selectedTargetBot) {
        mutableStateOf(if (forTarget != null) forTarget.reasoningEffort else resolvedInitialAdvanced?.reasoningEffort)
    }
    var repeatLimitText by rememberEditorValue(draftSlot, originalId) {
        mutableStateOf(restored?.repeat ?: resolvedInitialAdvanced?.repeat?.toString().orEmpty())
    }
    var repeatTouched by rememberEditorValue(draftSlot, originalId) {
        mutableStateOf(restored?.repeatTouched ?: false)
    }
    var catchUpEnabled by rememberEditorValue(draftSlot, originalId) {
        mutableStateOf(
            restored?.catchUp
                ?: (resolvedInitialAdvanced?.catchUp == true || (resolvedInitialAdvanced?.graceMinutes ?: 0) > 0),
        )
    }
    var catchUpUnlimited by rememberEditorValue(draftSlot, originalId) {
        mutableStateOf(if (restored != null) restored.catchUpUnlimited else resolvedInitialAdvanced?.catchUp == true)
    }
    var catchUpTouched by rememberEditorValue(draftSlot, originalId) {
        mutableStateOf(restored?.catchUpTouched ?: false)
    }
    var graceMinutes by rememberEditorValue(draftSlot, originalId) {
        mutableIntStateOf(
            restored?.grace?.takeIf { it in 1..1440 }
                ?: resolvedInitialAdvanced?.graceMinutes?.takeIf { it in 1..1440 }
                ?: 60,
        )
    }
    val extDefaults = remember(originalId) { resolveCronExtendedFormDefaults(original) }
    var useRawSchedule by rememberEditorValue(draftSlot, originalId) {
        mutableStateOf(
            if (restored != null) {
                !restored.rawScheduleExpr.isNullOrBlank()
            } else {
                preserveOriginal
            },
        )
    }
    var rawScheduleExpr by rememberEditorValue(draftSlot, originalId) {
        mutableStateOf(restored?.rawScheduleExpr ?: extDefaults.rawSchedule)
    }
    var scheduleVisualEdited by rememberSaveable(originalId) { mutableStateOf(false) }
    var scriptText by rememberEditorValue(draftSlot, originalId) {
        mutableStateOf(if (restored != null) restored.script.orEmpty() else extDefaults.script)
    }
    var noAgent by rememberEditorValue(draftSlot, originalId) {
        mutableStateOf(restored?.noAgent ?: extDefaults.noAgent)
    }
    var monitorScript by rememberEditorValue(draftSlot, originalId) {
        mutableStateOf(if (restored != null) restored.monitorScript.orEmpty() else extDefaults.monitorScript)
    }
    var monitorUrl by rememberEditorValue(draftSlot, originalId) {
        mutableStateOf(if (restored != null) restored.monitorUrl.orEmpty() else extDefaults.monitorUrl)
    }
    var skillsCsv by rememberEditorValue(draftSlot, originalId) {
        mutableStateOf(if (restored != null) restored.skillsCsv else extDefaults.skillsCsv)
    }
    var contextFromCsv by rememberEditorValue(draftSlot, originalId) {
        mutableStateOf(if (restored != null) restored.contextFromCsv else extDefaults.contextFromCsv)
    }
    var failureDeliverText by rememberEditorValue(draftSlot, originalId) {
        mutableStateOf(if (restored != null) restored.failureDeliver.orEmpty() else extDefaults.failureDeliver)
    }
    var enabledToolsetsCsv by rememberEditorValue(draftSlot, originalId) {
        mutableStateOf(if (restored != null) restored.enabledToolsetsCsv else extDefaults.enabledToolsetsCsv)
    }
    var workdirText by rememberEditorValue(draftSlot, originalId) {
        mutableStateOf(if (restored != null) restored.workdir.orEmpty() else extDefaults.workdir)
    }
    var baseUrlText by rememberEditorValue(draftSlot, originalId) {
        mutableStateOf(if (restored != null) restored.baseUrl.orEmpty() else extDefaults.baseUrl)
    }
    var attachToSession by rememberEditorValue(draftSlot, originalId) {
        mutableStateOf(if (restored != null) restored.attachToSession else extDefaults.attachToSession)
    }
    var wrapResponse by rememberEditorValue(draftSlot, originalId) {
        mutableStateOf(restored?.wrapResponse ?: extDefaults.wrapResponse)
    }
    var wrapResponseTouched by rememberEditorValue(draftSlot, originalId) {
        mutableStateOf(if (restored != null) restored.wrapResponse != null else extDefaults.wrapResponseTouched)
    }
    var advancedOpen by rememberSaveable(originalId) { mutableStateOf(false) }
    var developerOpen by rememberSaveable(originalId) {
        mutableStateOf(
            extDefaults.script.isNotBlank() ||
                extDefaults.noAgent ||
                extDefaults.monitorScript.isNotBlank() ||
                extDefaults.monitorUrl.isNotBlank() ||
                extDefaults.enabledToolsetsCsv.isNotBlank() ||
                extDefaults.workdir.isNotBlank() ||
                extDefaults.baseUrl.isNotBlank() ||
                extDefaults.attachToSession != null ||
                extDefaults.wrapResponseTouched,
        )
    }
    var showDatePicker by remember { mutableStateOf(false) }
    var showTimePicker by remember { mutableStateOf(false) }
    var showTimezoneSheet by remember { mutableStateOf(false) }
    var showDeliverySheet by remember(selectedTargetBot, executionBot) { mutableStateOf(false) }
    var showModelSheet by remember(selectedTargetBot, executionBot) { mutableStateOf(false) }
    var showBlueprintSheet by remember(selectedTargetBot, executionBot) { mutableStateOf(false) }
    var pendingBlueprint by remember(selectedTargetBot, executionBot) { mutableStateOf<SafeCronBlueprintPrefill?>(null) }
    var pendingInstantiateBlueprint by remember(selectedTargetBot, executionBot) { mutableStateOf<CronBlueprintItem?>(null) }
    var error by rememberSaveable(originalId) { mutableStateOf("") }

    val kind = CronScheduleKind.valueOf(kindName)
    val parsedDate = runCatching { LocalDate.parse(dateText) }.getOrDefault(defaultDate)
    val parsedTime = runCatching { LocalTime.parse(timeText) }.getOrDefault(LocalTime.of(9, 0))
    val weekdays =
        weekdaysCsv
            .split(",")
            .mapNotNull { it.trim().toIntOrNull() }
            .filter { it in 1..7 }
            .toSet()
            .ifEmpty { setOf(1) }
    val intervalUnit = CronIntervalUnit.valueOf(intervalUnitName)
    val effectiveZone =
        selectedTimezone?.takeIf(::isValidIanaTimezone)?.let(ZoneId::of) ?: deviceZone
    val showReasoningEffort = shouldShowCronReasoningEffortField(isEditingExisting = original != null, allowEdit = allowEdit)
    val allowedRoomTargets = remember(hostedGroupTargets) { hostedGroupTargets.mapTo(mutableSetOf()) { it.wireTarget } }

    val form =
        ScheduledDraft(
            target = selectedTargetBot ?: original?.profile,
            title = name,
            prompt = prompt,
            kind = kind,
            date = parsedDate,
            time = parsedTime,
            weekdays = weekdays,
            day = dayOfMonth,
            interval = intervalValue,
            unit = intervalUnit,
            timezone = selectedTimezone,
            phoneZone = deviceZone.id,
            repeat = repeatLimitText,
            repeatTouched = repeatTouched,
            catchUp = catchUpEnabled,
            catchUpUnlimited = catchUpUnlimited,
            catchUpTouched = catchUpTouched,
            grace = graceMinutes,
            deliver = selectedDeliver,
            model = selectedModel,
            provider = selectedProvider,
            reasoningEffort = selectedReasoningEffort.takeIf { showReasoningEffort },
            pausedInstall = pausedInstall,
            rawScheduleExpr = rawScheduleExpr.trim().takeIf { useRawSchedule && it.isNotEmpty() },
            script = scriptText.trim().takeIf(String::isNotEmpty),
            noAgent = noAgent,
            skillsCsv = skillsCsv.trim(),
            contextFromCsv = contextFromCsv.trim(),
            enabledToolsetsCsv = enabledToolsetsCsv.trim(),
            workdir = workdirText.trim().takeIf(String::isNotEmpty),
            baseUrl = baseUrlText.trim().takeIf(String::isNotEmpty),
            wrapResponse = if (wrapResponseTouched) wrapResponse else null,
            failureDeliver = failureDeliverText.trim().takeIf(String::isNotEmpty),
            monitorScript = monitorScript.trim().takeIf(String::isNotEmpty),
            monitorUrl = monitorUrl.trim().takeIf(String::isNotEmpty),
            attachToSession = attachToSession,
        )
    var stale by remember(draftSlot) { mutableStateOf(false) }
    if (draftSlot != null) {
        SideEffect {
            if (!draftSlot.submitted && !draftSlot.edit(form)) stale = true
        }
    }

    val currentScheduleInput =
        CronScheduleInput(
            kind = kind,
            hour = parsedTime.hour,
            minute = parsedTime.minute,
            onceEpochMillis =
                if (kind == CronScheduleKind.ONCE) {
                    runCatching {
                        val local = parsedDate.atTime(parsedTime)
                        effectiveZone.rules
                            .getValidOffsets(local)
                            .singleOrNull()
                            ?.let { local.toInstant(it).toEpochMilli() }
                    }.getOrNull()
                } else {
                    null
                },
            weekdays = weekdays,
            dayOfMonth = dayOfMonth,
            intervalValue = intervalValue,
            intervalUnit = intervalUnit,
        )

    fun applyBlueprint(blueprint: SafeCronBlueprintPrefill) {
        val blueprintZone =
            blueprint.timezone
                ?.trim()
                ?.takeIf(::isValidIanaTimezone)
                ?.let(ZoneId::of) ?: deviceZone
        val blueprintZoned = blueprint.scheduleInput.onceEpochMillis?.let { Instant.ofEpochMilli(it).atZone(blueprintZone) }
        name = blueprint.name
        prompt = blueprint.prompt
        kindName = blueprint.scheduleInput.kind.name
        timeText =
            if (blueprint.scheduleInput.kind == CronScheduleKind.ONCE && blueprintZoned != null) {
                LocalTime.of(blueprintZoned.hour, blueprintZoned.minute).toString()
            } else {
                LocalTime
                    .of(blueprint.scheduleInput.hour.coerceIn(0, 23), blueprint.scheduleInput.minute.coerceIn(0, 59))
                    .toString()
            }
        blueprintZoned?.let {
            dateText = it.toLocalDate().toString()
        }
        weekdaysCsv =
            blueprint.scheduleInput.weekdays
                .filter { it in 1..7 }
                .ifEmpty { setOf(1) }
                .sorted()
                .joinToString(",")
        dayOfMonth = blueprint.scheduleInput.dayOfMonth.coerceIn(1, 31)
        intervalValue = blueprint.scheduleInput.intervalValue.coerceIn(cronIntervalRange(blueprint.scheduleInput.intervalUnit))
        intervalUnitName = blueprint.scheduleInput.intervalUnit.name
        useRawSchedule = false
        rawScheduleExpr = ""
        scheduleVisualEdited = true
        selectedTimezone = blueprint.timezone?.takeIf(::isValidIanaTimezone)
        // Security invariant: blueprints never preselect an external delivery target.
        selectedDeliver = CRON_DELIVER_LOCAL
        error = ""
    }

    var now by remember { mutableStateOf(Instant.now()) }
    LaunchedEffect(Unit) {
        while (true) {
            now = Instant.now()
            delay(60_000L - now.toEpochMilli() % 60_000L)
        }
    }
    val scheme = MaterialTheme.colorScheme
    val typography = MaterialTheme.typography

    Column(
        Modifier
            .fillMaxWidth()
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        if (original == null && requestedBlueprint != null) {
            val requested = blueprints.exactBlueprint(requestedBlueprint)
            when {
                onRefreshBlueprints == null -> SettingsNoticeCard("请连接原 Bot 后再查看任务模板。")
                !blueprintLoaded -> HermesShimmerCard(lines = 2)
                requested == null -> {
                    SettingsNoticeCard("无法确认模板「$requestedBlueprint」。请检查名称和连接后重试。")
                    TextButton(onClick = onRefreshBlueprints) { Text("刷新模板") }
                }
                else -> {
                    Text(requested.title, style = typography.titleMedium)
                    Text(
                        listOf(requested.key, requested.source, requested.plugin.orEmpty()).filter(String::isNotBlank).joinToString(" · "),
                        style = typography.bodySmall,
                    )
                    if (requested.description.isNotBlank()) Text(requested.description)
                    HermesButton(
                        text = if (requested.fields.isNotEmpty() || requested.prefill == null) "检查模板和参数" else "使用模板",
                        enabled = editable,
                        maxLines = 3,
                        onClick = {
                            if (requested.fields.isNotEmpty() || requested.prefill == null) {
                                pendingInstantiateBlueprint = requested
                            } else if (shouldConfirmBlueprintOverwrite(name, prompt)) {
                                pendingBlueprint = requested.prefill
                            } else {
                                applyBlueprint(requested.prefill)
                            }
                        },
                    )
                }
            }
        }
        if (original == null && targetBotOptions.isNotEmpty() && onSelectTargetBot != null) {
            val activeTargetBot = selectedTargetBot?.takeIf(String::isNotBlank) ?: executionBot
            Column(
                modifier =
                    Modifier
                        .fillMaxWidth()
                        .hermesSegmentedCard(index = 0, count = 1)
                        .padding(horizontal = 14.dp, vertical = 12.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(
                    text = "执行 Bot",
                    color = scheme.onSurfaceVariant,
                    fontSize = 12.sp,
                )
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    targetBotOptions.forEach { (profile, label) ->
                        HermesFilterChip(
                            label = label.ifBlank { profile },
                            selected = profile == activeTargetBot,
                            enabled = effectiveEditable,
                            leadingContent = { BotAvatar(botKey = profile, bitmap = avatars[profile], size = 16.dp) },
                            onClick = { onSelectTargetBot(profile) },
                        )
                    }
                }
            }
        } else {
            Row(
                modifier =
                    Modifier
                        .fillMaxWidth()
                        .hermesSegmentedCard(index = 0, count = 1)
                        .padding(horizontal = 14.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                val owner = selectedTargetBot ?: original?.profile ?: executionBot
                val ownerLabel =
                    targetBotOptions
                        .firstOrNull { it.first == owner }
                        ?.second
                        ?.takeIf(String::isNotBlank)
                        ?: if (owner.equals("default", ignoreCase = true)) "默认助手" else owner
                BotAvatar(botKey = owner, bitmap = avatars[owner], size = 24.dp)
                Text(
                    text = ownerLabel,
                    color = scheme.onSurface,
                    fontSize = 13.sp,
                    fontWeight = FontWeight.Medium,
                )
            }
        }

        if (original == null && (safeBlueprints.isNotEmpty() || blueprints.isNotEmpty())) {
            ProfileSettingsRow(
                title = "选用模板",
                enabled = effectiveEditable,
                iconRes = R.drawable.ic_template,
                index = 0,
                count = 1,
            ) {
                showBlueprintSheet = true
            }
        }

        Column(
            modifier =
                Modifier
                    .fillMaxWidth()
                    .hermesSegmentedCard(index = 0, count = 1)
                    .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            OutlinedTextField(
                value = name,
                onValueChange = {
                    name = it
                    error = ""
                },
                modifier = Modifier.fillMaxWidth(),
                enabled = effectiveEditable,
                singleLine = true,
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Next),
                label = { Text("任务名称") },
                placeholder = { if (original == null && prompt.isNotBlank()) Text(taskNameFromPrompt(prompt), maxLines = 1) },
                shape = RoundedCornerShape(16.dp),
            )
            OutlinedTextField(
                value = prompt,
                onValueChange = {
                    prompt = it
                    error = ""
                },
                modifier = Modifier.fillMaxWidth(),
                enabled = effectiveEditable,
                minLines = 3,
                maxLines = 10,
                label = { Text("任务内容") },
                shape = RoundedCornerShape(16.dp),
            )
        }

        Column(
            modifier =
                Modifier
                    .fillMaxWidth()
                    .hermesSegmentedCard(index = 0, count = 1)
                    .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            FlowRow(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Text("重复方式", color = scheme.onSurface, style = typography.titleSmallEmphasized)
                HermesFilterChip(
                    label = if (useRawSchedule) "可视化选择" else "Cron 表达式",
                    selected = useRawSchedule,
                    enabled = effectiveEditable,
                    onClick = {
                        useRawSchedule = !useRawSchedule
                        if (useRawSchedule && rawScheduleExpr.isBlank()) {
                            rawScheduleExpr =
                                runCatching { serializeCronSchedule(currentScheduleInput, effectiveZone, now, parsedDate) }
                                    .getOrDefault("0 9 * * *")
                        }
                        error = ""
                    },
                )
            }
            if (useRawSchedule) {
                OutlinedTextField(
                    value = rawScheduleExpr,
                    onValueChange = {
                        rawScheduleExpr = it
                        error = ""
                    },
                    modifier = Modifier.fillMaxWidth(),
                    enabled = effectiveEditable,
                    singleLine = true,
                    label = { Text("原始 Cron 表达式") },
                    placeholder = { Text("例如 */15 9-17 * * 1-5 或 every 45m") },
                    textStyle = HermesCodeTextStyle,
                    shape = RoundedCornerShape(16.dp),
                )
                Text(
                    text = "支持 5 段 cron、@daily/@hourly、every 30m、in 10m 或 ISO-8601 时间戳。",
                    color = scheme.onSurfaceVariant,
                    style = typography.bodySmall,
                )
            } else {
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    for (option in CronScheduleKind.entries) {
                        HermesFilterChip(
                            label = option.displayLabel(),
                            selected = kind == option,
                            enabled = effectiveEditable,
                            onClick = {
                                kindName = option.name
                                scheduleVisualEdited = true
                                error = ""
                            },
                        )
                    }
                }
                when (kind) {
                    CronScheduleKind.ONCE -> {
                        OutlinedButton(
                            onClick = { showDatePicker = true },
                            enabled = effectiveEditable,
                            modifier = Modifier.heightIn(min = 48.dp),
                        ) { Text("日期  $dateText", style = typography.labelLarge.tabular()) }
                    }
                    CronScheduleKind.DAILY -> Unit
                    CronScheduleKind.WEEKLY -> {
                        CronWeeklyDaySelector(
                            weekdays = weekdays,
                            enabled = effectiveEditable,
                            onChange = { nextDays ->
                                weekdaysCsv = nextDays.sorted().joinToString(",")
                                scheduleVisualEdited = true
                                error = ""
                            },
                        )
                    }
                    CronScheduleKind.MONTHLY -> {
                        CronMonthlyDaySelector(
                            dayOfMonth = dayOfMonth,
                            enabled = effectiveEditable,
                            onSelect = { nextDay ->
                                dayOfMonth = nextDay
                                scheduleVisualEdited = true
                                error = ""
                            },
                        )
                    }
                    CronScheduleKind.INTERVAL -> {
                        CronIntervalSelector(
                            intervalValue = intervalValue,
                            intervalUnit = intervalUnit,
                            enabled = effectiveEditable,
                            onValueChange = { nextVal ->
                                intervalValue = nextVal
                                scheduleVisualEdited = true
                                error = ""
                            },
                            onUnitChange = { nextUnit ->
                                intervalUnitName = nextUnit.name
                                scheduleVisualEdited = true
                                error = ""
                            },
                        )
                    }
                }
                if (kind != CronScheduleKind.INTERVAL) {
                    OutlinedButton(
                        onClick = { showTimePicker = true },
                        enabled = effectiveEditable,
                        modifier = Modifier.heightIn(min = 48.dp),
                    ) { Text("时间  $timeText", style = typography.labelLarge.tabular()) }
                }
                val next = nextCronRunAt(currentScheduleInput, effectiveZone, now, parsedDate)
                if (next != null) {
                    val differsFromDevice = effectiveZone != deviceZone
                    val timestamp = taskTimestamp(next.toString(), deviceZone, includeOffset = differsFromDevice)
                    val preview =
                        when {
                            differsFromDevice && kind != CronScheduleKind.INTERVAL -> {
                                val runAt = taskTimestamp(next.toString(), effectiveZone, includeOffset = true)
                                "任务 ${effectiveZone.id}  $runAt\n手机 ${deviceZone.id}  $timestamp"
                            }
                            kind == CronScheduleKind.ONCE -> "下次执行  $timestamp"
                            kind == CronScheduleKind.INTERVAL -> "预计下次执行  $timestamp"
                            selectedTimezone != null -> "预计下次执行  $timestamp"
                            else -> "按服务器时区执行 · 手机时间预估 $timestamp"
                        }
                    Text(
                        text = preview,
                        color = scheme.onSurface,
                        style = typography.bodyMedium.tabular(),
                    )
                } else if (kind == CronScheduleKind.ONCE) {
                    val issue = runCatching { resolveOnceInstant(parsedDate, parsedTime, effectiveZone, now) }.exceptionOrNull()
                    Text(issue?.message ?: "请核对执行时间", color = scheme.error, style = typography.bodyMedium)
                }
            }
        }

        val normalizedSelectedDeliver = normalizeCronDeliverSelection(selectedDeliver)
        val matchedRoomOption =
            normalizedSelectedDeliver?.let { id ->
                allRoomOptions.firstOrNull { it.wireTarget == id }
                    ?: hostedGroupTargets.firstOrNull { it.wireTarget == id }
            }
        val matchedDeliverOption =
            normalizedSelectedDeliver?.let { id ->
                deliveryTargets.firstOrNull { it.id == id }
            }
        val deliverDisplayLabel =
            when {
                isLocalCronDeliver(normalizedSelectedDeliver) -> "仅保存到服务器"
                matchedRoomOption != null -> "群聊 · ${matchedRoomOption.roomName}（归属 ${matchedRoomOption.hostProfile}）"
                normalizedSelectedDeliver?.startsWith("room:", ignoreCase = true) == true -> {
                    val host = normalizedSelectedDeliver.substringAfter('@', missingDelimiterValue = "")
                    if (host.isNotBlank()) "托管群聊（归属 $host）" else "托管群聊"
                }
                matchedDeliverOption != null -> matchedDeliverOption.name.ifBlank { matchedDeliverOption.id }
                else -> normalizedSelectedDeliver.orEmpty()
            }
        val modelDisplayLabel =
            selectedModel?.takeIf(String::isNotBlank)?.let { model ->
                val shortName = shortModelDisplayName(model)
                selectedProvider?.takeIf(String::isNotBlank)?.let { "$shortName · $it" } ?: shortName
            } ?: "跟随默认"
        val parsedRepeat = repeatLimitText.trim().toIntOrNull()?.takeIf { it >= 1 }
        val advancedSummary =
            buildList {
                selectedTimezone?.let(::add)
                if (!isLocalCronDeliver(normalizedSelectedDeliver)) add("投递 $deliverDisplayLabel")
                selectedModel?.takeIf(String::isNotBlank)?.let { add(shortModelDisplayName(it)) }
                if (!preserveOriginal && kind != CronScheduleKind.ONCE && parsedRepeat != null) add("最多 $parsedRepeat 次")
                if (kind.usesCronClock && catchUpEnabled) add("补跑 $graceMinutes 分钟")
                if (showReasoningEffort &&
                    !selectedReasoningEffort.isNullOrBlank()
                ) {
                    add("思考 ${reasoningEffortLabel(selectedReasoningEffort)}")
                }
            }.joinToString(" · ")

        Column(
            modifier =
                Modifier
                    .fillMaxWidth()
                    .hermesSegmentedCard(index = 0, count = 1),
        ) {
            Row(
                modifier =
                    Modifier
                        .fillMaxWidth()
                        .heightIn(min = 52.dp)
                        .clickable(role = Role.Button) { advancedOpen = !advancedOpen }
                        .semantics { stateDescription = if (advancedOpen) "已展开" else "已收起" }
                        .padding(horizontal = 16.dp, vertical = 12.dp),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text("高级选项", color = scheme.onSurface, style = typography.titleSmallEmphasized)
                    if (!advancedOpen &&
                        advancedSummary.isNotBlank()
                    ) {
                        Text(advancedSummary, color = scheme.onSurfaceVariant, style = typography.bodySmall)
                    }
                }
                AppIcon(
                    name = AppIconName.ChevronRight,
                    size = 18.dp,
                    tint = scheme.onSurfaceVariant,
                    contentDescription = if (advancedOpen) "收起高级选项" else "展开高级选项",
                    modifier = Modifier.hermesChevron(open = advancedOpen),
                )
            }
            if (advancedOpen) {
                Column(
                    modifier = Modifier.fillMaxWidth().padding(start = 12.dp, end = 12.dp, bottom = 14.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    val showDeliverRow =
                        deliveryTargets.isNotEmpty() ||
                            hostedGroupTargets.isNotEmpty() ||
                            !isLocalCronDeliver(normalizedSelectedDeliver)
                    HermesListRow(
                        title = "执行时区",
                        subtitle = selectedTimezone ?: if (kind == CronScheduleKind.ONCE) effectiveZone.id else "跟随服务器",
                        icon = AppIconName.Cron,
                        enabled = effectiveEditable,
                        trailingContent = { AppIcon(AppIconName.ChevronRight, size = 16.dp, tint = scheme.onSurfaceVariant) },
                        onClick = { showTimezoneSheet = true },
                    )
                    if (showDeliverRow) {
                        HermesListRow(
                            title = "投递目标",
                            subtitle = deliverDisplayLabel,
                            icon = AppIconName.Inbox,
                            enabled = effectiveEditable,
                            trailingContent = { AppIcon(AppIconName.ChevronRight, size = 16.dp, tint = scheme.onSurfaceVariant) },
                            onClick = { showDeliverySheet = true },
                        )
                    }
                    if (!roomDeliveryNotice.isNullOrBlank()) {
                        Text(
                            text = roomDeliveryNotice,
                            color = scheme.onSurfaceVariant,
                            style = typography.bodySmall,
                            modifier = Modifier.padding(horizontal = 4.dp),
                        )
                    }
                    HermesListRow(
                        title = "任务模型",
                        subtitle = modelDisplayLabel,
                        icon = AppIconName.Sparkle,
                        enabled = effectiveEditable,
                        trailingContent = { AppIcon(AppIconName.ChevronRight, size = 16.dp, tint = scheme.onSurfaceVariant) },
                        onClick = { showModelSheet = true },
                    )

                    // Reasoning effort is available for both creating and editing tasks.
                    if (showReasoningEffort) {
                        Column(
                            modifier = Modifier.fillMaxWidth().padding(horizontal = 4.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            Text("思考等级", fontSize = 12.sp, color = scheme.onSurfaceVariant)
                            FlowRow(
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                                verticalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                HermesFilterChip(
                                    label = "默认",
                                    selected = selectedReasoningEffort.isNullOrBlank(),
                                    enabled = effectiveEditable,
                                    onClick = { selectedReasoningEffort = null },
                                )
                                listOf("none", "minimal", "low", "medium", "high", "xhigh", "max", "ultra").forEach { effort ->
                                    HermesFilterChip(
                                        label = reasoningEffortLabel(effort),
                                        selected = selectedReasoningEffort == effort,
                                        enabled = effectiveEditable,
                                        onClick = { selectedReasoningEffort = effort },
                                    )
                                }
                            }
                        }
                    }

                    // Repeat count limit: available for recurring schedules (visual and raw expressions).
                    val activeIsRecurring =
                        if (useRawSchedule) {
                            effectiveScheduleIsRecurring(true, rawScheduleExpr, kind)
                        } else {
                            !preserveOriginal && kind != CronScheduleKind.ONCE
                        }
                    if (activeIsRecurring) {
                        Column(
                            modifier = Modifier.fillMaxWidth().padding(horizontal = 4.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            Text("重复次数上限", fontSize = 12.sp, color = scheme.onSurfaceVariant)
                            FlowRow(
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                                verticalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                HermesFilterChip(
                                    label = "不限",
                                    selected = repeatLimitText.isBlank(),
                                    enabled = effectiveEditable,
                                    onClick = {
                                        repeatLimitText = ""
                                        repeatTouched = true
                                    },
                                )
                                CRON_REPEAT_PRESETS.forEach { preset ->
                                    HermesFilterChip(
                                        label = "$preset 次",
                                        selected = repeatLimitText == preset.toString(),
                                        enabled = effectiveEditable,
                                        onClick = {
                                            repeatLimitText = preset.toString()
                                            repeatTouched = true
                                        },
                                    )
                                }
                            }
                            OutlinedTextField(
                                value = repeatLimitText,
                                onValueChange = { raw ->
                                    repeatLimitText = raw.filter(Char::isDigit).take(4)
                                    repeatTouched = true
                                    error = ""
                                },
                                enabled = effectiveEditable,
                                singleLine = true,
                                label = { Text("自定义次数（留空为不限）") },
                                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                                textStyle = typography.bodyMedium.tabular(),
                                modifier = Modifier.fillMaxWidth(),
                                shape = RoundedCornerShape(16.dp),
                            )
                        }
                    }

                    // Native grace_minutes only applies to a recurring wall-clock expression.
                    val activeUsesCronClock = effectiveScheduleUsesCronClock(useRawSchedule, rawScheduleExpr, kind)
                    if (activeUsesCronClock) {
                        Column(
                            modifier = Modifier.fillMaxWidth().padding(horizontal = 4.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            ProfileSettingSwitch(
                                title = "错过时自动补跑",
                                supporting =
                                    when {
                                        catchUpEnabled && catchUpUnlimited -> "服务恢复后始终补跑已错过执行"
                                        catchUpEnabled -> "仅在错过后 $graceMinutes 分钟内补跑"
                                        else -> "不自动补跑已错过的执行"
                                    },
                                checked = catchUpEnabled,
                                enabled = effectiveEditable,
                                onCheckedChange = {
                                    catchUpEnabled = it
                                    catchUpTouched = true
                                    if (!it) catchUpUnlimited = false
                                },
                            )
                            if (catchUpEnabled) {
                                Text("最晚补跑时间", fontSize = 12.sp, color = scheme.onSurfaceVariant)
                                FlowRow(
                                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                                    verticalArrangement = Arrangement.spacedBy(6.dp),
                                ) {
                                    val presets =
                                        if (graceMinutes in CRON_GRACE_MINUTE_PRESETS) {
                                            CRON_GRACE_MINUTE_PRESETS
                                        } else {
                                            (CRON_GRACE_MINUTE_PRESETS + graceMinutes).sorted()
                                        }
                                    presets.forEach { mins ->
                                        val label = if (mins >= 60 && mins % 60 == 0) "${mins / 60} 小时" else "$mins 分钟"
                                        HermesFilterChip(
                                            label = label,
                                            selected = !catchUpUnlimited && graceMinutes == mins,
                                            enabled = effectiveEditable,
                                            onClick = {
                                                catchUpUnlimited = false
                                                graceMinutes = mins
                                                catchUpTouched = true
                                            },
                                        )
                                    }
                                    HermesFilterChip(
                                        label = "不限时间",
                                        selected = catchUpUnlimited,
                                        enabled = effectiveEditable,
                                        onClick = {
                                            catchUpUnlimited = true
                                            catchUpTouched = true
                                        },
                                    )
                                }
                            }
                        }
                    }

                    // Common advanced options: failure delivery, skills, context sources.
                    Column(
                        modifier = Modifier.fillMaxWidth().padding(horizontal = 4.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        original?.jitterSeconds?.let { currentJitter ->
                            Text(
                                text = "错峰抖动：当前为 $currentJitter 秒（暂不支持通过手机修改，保存其他改动时将保持原值）",
                                color = scheme.onSurfaceVariant,
                                style = typography.bodySmall,
                            )
                        }
                        Text("常用高级", fontSize = 12.sp, color = scheme.onSurfaceVariant)
                        OutlinedTextField(
                            value = failureDeliverText,
                            onValueChange = {
                                failureDeliverText = it
                                error = ""
                            },
                            enabled = effectiveEditable,
                            singleLine = true,
                            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Next),
                            label = { Text("失败时投递目标") },
                            placeholder = { Text("如 local、push、telegram:123") },
                            modifier = Modifier.fillMaxWidth(),
                            shape = RoundedCornerShape(16.dp),
                        )
                        OutlinedTextField(
                            value = skillsCsv,
                            onValueChange = {
                                skillsCsv = it
                                error = ""
                            },
                            enabled = effectiveEditable,
                            singleLine = true,
                            label = { Text("绑定技能") },
                            placeholder = { Text("多个技能用逗号分隔") },
                            modifier = Modifier.fillMaxWidth(),
                            shape = RoundedCornerShape(16.dp),
                        )
                        OutlinedTextField(
                            value = contextFromCsv,
                            onValueChange = {
                                contextFromCsv = it
                                error = ""
                            },
                            enabled = effectiveEditable,
                            singleLine = true,
                            label = { Text("上下文来源") },
                            placeholder = { Text("多个来源用逗号分隔") },
                            modifier = Modifier.fillMaxWidth(),
                            shape = RoundedCornerShape(16.dp),
                        )
                    }

                    // Collapsible script & developer options (all parity fields preserved).
                    Column(
                        modifier =
                            Modifier
                                .fillMaxWidth()
                                .hermesSegmentedCard(index = 0, count = 1, containerColor = scheme.surfaceContainer),
                    ) {
                        val developerSummary =
                            buildList {
                                if (noAgent) add("纯脚本模式")
                                if (scriptText.isNotBlank()) add("已设脚本")
                                if (monitorScript.isNotBlank() || monitorUrl.isNotBlank()) add("已设监控")
                                if (enabledToolsetsCsv.isNotBlank()) add("指定工具集")
                                if (workdirText.isNotBlank()) add("指定目录")
                                if (baseUrlText.isNotBlank()) add("自定义地址")
                                if (attachToSession != null) add(if (attachToSession == true) "附加到会话" else "不附加会话")
                                if (wrapResponseTouched) add(if (wrapResponse) "包裹回复" else "不包裹回复")
                            }.joinToString(" · ")
                        Row(
                            modifier =
                                Modifier
                                    .fillMaxWidth()
                                    .heightIn(min = 52.dp)
                                    .clickable(role = Role.Button) { developerOpen = !developerOpen }
                                    .semantics { stateDescription = if (developerOpen) "已展开" else "已收起" }
                                    .padding(horizontal = 14.dp, vertical = 10.dp),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                Text("脚本与开发者选项", color = scheme.onSurface, style = typography.titleSmall)
                                if (!developerOpen && developerSummary.isNotBlank()) {
                                    Text(developerSummary, color = scheme.onSurfaceVariant, style = typography.bodySmall)
                                }
                            }
                            AppIcon(
                                name = AppIconName.ChevronRight,
                                size = 18.dp,
                                tint = scheme.onSurfaceVariant,
                                contentDescription = if (developerOpen) "收起脚本与开发者选项" else "展开脚本与开发者选项",
                                modifier = Modifier.hermesChevron(open = developerOpen),
                            )
                        }
                        if (developerOpen) {
                            Column(
                                modifier = Modifier.fillMaxWidth().padding(start = 12.dp, end = 12.dp, bottom = 12.dp),
                                verticalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                OutlinedTextField(
                                    value = scriptText,
                                    onValueChange = {
                                        scriptText = it
                                        error = ""
                                    },
                                    enabled = effectiveEditable,
                                    minLines = 2,
                                    maxLines = 6,
                                    label = { Text("前置/执行脚本") },
                                    textStyle = HermesCodeTextStyle,
                                    modifier = Modifier.fillMaxWidth(),
                                    shape = RoundedCornerShape(16.dp),
                                )
                                ProfileSettingSwitch(
                                    title = "纯脚本模式",
                                    supporting = "直接运行脚本，不调用模型 Agent",
                                    checked = noAgent,
                                    enabled = effectiveEditable,
                                    onCheckedChange = { noAgent = it },
                                )
                                OutlinedTextField(
                                    value = monitorScript,
                                    onValueChange = {
                                        monitorScript = it
                                        error = ""
                                    },
                                    enabled = effectiveEditable,
                                    singleLine = true,
                                    label = { Text("监控脚本") },
                                    textStyle = HermesCodeTextStyle,
                                    modifier = Modifier.fillMaxWidth(),
                                    shape = RoundedCornerShape(16.dp),
                                )
                                OutlinedTextField(
                                    value = monitorUrl,
                                    onValueChange = {
                                        monitorUrl = it
                                        error = ""
                                    },
                                    enabled = effectiveEditable,
                                    singleLine = true,
                                    label = { Text("监控地址") },
                                    placeholder = { Text("https://example.com/health") },
                                    modifier = Modifier.fillMaxWidth(),
                                    shape = RoundedCornerShape(16.dp),
                                )
                                OutlinedTextField(
                                    value = enabledToolsetsCsv,
                                    onValueChange = {
                                        enabledToolsetsCsv = it
                                        error = ""
                                    },
                                    enabled = effectiveEditable,
                                    singleLine = true,
                                    label = { Text("启用工具集") },
                                    placeholder = { Text("多个工具集用逗号分隔") },
                                    modifier = Modifier.fillMaxWidth(),
                                    shape = RoundedCornerShape(16.dp),
                                )
                                OutlinedTextField(
                                    value = workdirText,
                                    onValueChange = {
                                        workdirText = it
                                        error = ""
                                    },
                                    enabled = effectiveEditable,
                                    singleLine = true,
                                    label = { Text("工作目录") },
                                    modifier = Modifier.fillMaxWidth(),
                                    shape = RoundedCornerShape(16.dp),
                                )
                                OutlinedTextField(
                                    value = baseUrlText,
                                    onValueChange = {
                                        baseUrlText = it
                                        error = ""
                                    },
                                    enabled = effectiveEditable,
                                    singleLine = true,
                                    label = { Text("模型自定义地址") },
                                    modifier = Modifier.fillMaxWidth(),
                                    shape = RoundedCornerShape(16.dp),
                                )
                                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                    Text("附加到会话", fontSize = 12.sp, color = scheme.onSurfaceVariant)
                                    FlowRow(
                                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                                        verticalArrangement = Arrangement.spacedBy(6.dp),
                                    ) {
                                        listOf(null to "默认", true to "开启", false to "关闭").forEach { (value, label) ->
                                            HermesFilterChip(
                                                label = label,
                                                selected = attachToSession == value,
                                                enabled = effectiveEditable,
                                                onClick = {
                                                    attachToSession = value
                                                    error = ""
                                                },
                                            )
                                        }
                                    }
                                }
                                ProfileSettingSwitch(
                                    title = "包裹回复头部与页脚",
                                    supporting = "覆盖服务端默认回复包裹设置",
                                    checked = wrapResponse,
                                    enabled = effectiveEditable,
                                    onCheckedChange = {
                                        wrapResponse = it
                                        wrapResponseTouched = true
                                    },
                                )
                            }
                        }
                    }
                }
            }
        }

        if (original == null && pausedOption != null) {
            PausedCronPicker(pausedOption, pausedInstall, effectiveEditable && !stale) { pausedInstall = it }
        }
        val failureBlocksPaused =
            failureDeliverText.isNotBlank() &&
                !(pausedInstall != null && allowEdit && isExplicitLocalCronDeliver(failureDeliverText))
        val hasPutOnlyFollowUp =
            original == null &&
                (
                    (showReasoningEffort && !selectedReasoningEffort.isNullOrBlank()) ||
                        failureBlocksPaused ||
                        monitorScript.isNotBlank() ||
                        monitorUrl.isNotBlank() ||
                        attachToSession != null
                )
        if (hasPutOnlyFollowUp) {
            SettingsNoticeCard(
                text =
                    if (pausedInstall != null) {
                        "「先保存，暂不执行」暂不支持思考等级、失败投递、监控或关联会话；清空这些选项或保存后再补充。"
                    } else {
                        "部分高级选项会在创建后追加保存；若追加失败请进入详情补充，勿重复创建。"
                    },
                tone = if (pausedInstall != null) HermesBadgeTone.Warning else HermesBadgeTone.Secondary,
            )
        }
        if (stale) {
            SettingsNoticeCard("草稿已变化，当前内容未保存。请返回后重新打开核对。", tone = HermesBadgeTone.Danger)
        }
        if (error.isNotBlank()) SettingsNoticeCard(text = error, tone = HermesBadgeTone.Danger)
        HermesButton(
            text =
                when {
                    original != null -> "保存修改"
                    pausedInstall != null -> "保存为暂停"
                    else -> "创建任务"
                },
            onClick = {
                if (draftSlot != null && !draftSlot.edit(form)) {
                    stale = true
                    return@HermesButton
                }
                if (original == null && (form.model != null || form.provider != null)) {
                    val available = modelCatalog?.providers?.any { it.slug == form.provider && form.model in it.models }
                    if (available != true) {
                        error = "模型不可用，请重新选择或跟随 Bot"
                        return@HermesButton
                    }
                }
                val writeInput =
                    CronTaskWriteInput(
                        name = name,
                        prompt = prompt,
                        schedule = if (useRawSchedule || (preserveOriginal && !scheduleVisualEdited)) null else currentScheduleInput,
                        timezone = selectedTimezone,
                        deliver = normalizedSelectedDeliver,
                    )
                val schedulePreservedUnedited =
                    original != null && preserveOriginal && !scheduleVisualEdited && !useRawSchedule
                val activeIsRecurring =
                    if (useRawSchedule) {
                        effectiveScheduleIsRecurring(true, rawScheduleExpr, kind)
                    } else {
                        !preserveOriginal && kind != CronScheduleKind.ONCE
                    }
                if (activeIsRecurring &&
                    repeatTouched &&
                    repeatLimitText.isNotBlank() &&
                    repeatLimitText.toIntOrNull()?.takeIf { it > 0 } == null
                ) {
                    error = "至少执行一次"
                    return@HermesButton
                }
                val (repeatVal, clearRepeat) =
                    resolveEditorRepeatField(
                        original = resolvedInitialAdvanced,
                        preserveUnedited = schedulePreservedUnedited,
                        isRecurring = activeIsRecurring,
                        repeatTouched = repeatTouched,
                        repeatLimitText = repeatLimitText,
                    )
                val activeUsesCronClock = effectiveScheduleUsesCronClock(useRawSchedule, rawScheduleExpr, kind)
                val (resolvedCatchUp, resolvedGrace) =
                    resolveEditorCatchUpFields(
                        original = resolvedInitialAdvanced,
                        preserveUnedited = schedulePreservedUnedited,
                        usesCronClock = activeUsesCronClock,
                        catchUpEnabled = catchUpEnabled,
                        catchUpUnlimited = catchUpUnlimited,
                        catchUpTouched = catchUpTouched,
                        graceMinutes = graceMinutes,
                    )
                val advanced =
                    CronAdvancedOptionsInput(
                        model = selectedModel?.trim()?.takeIf(String::isNotEmpty),
                        provider = selectedProvider?.trim()?.takeIf(String::isNotEmpty),
                        reasoningEffort = if (showReasoningEffort) selectedReasoningEffort else null,
                        repeat = repeatVal,
                        catchUp = resolvedCatchUp,
                        graceMinutes = resolvedGrace,
                        roomDeliveryTarget =
                            normalizedSelectedDeliver?.takeIf { it.startsWith("room:", ignoreCase = true) },
                    )
                // Preserve existing jitter_seconds unchanged so PUT never emits unsupported `jitter_seconds` (400).
                val jitterVal = original?.jitterSeconds
                val extended =
                    buildCronExtendedFieldsInput(
                        original = original,
                        useRawSchedule = useRawSchedule,
                        rawScheduleExpr = rawScheduleExpr,
                        scriptText = scriptText,
                        noAgent = noAgent,
                        monitorScript = monitorScript,
                        monitorUrl = monitorUrl,
                        skillsCsv = skillsCsv,
                        contextFromCsv = contextFromCsv,
                        failureDeliverText = failureDeliverText,
                        jitterVal = jitterVal,
                        baseUrlText = baseUrlText,
                        enabledToolsetsCsv = enabledToolsetsCsv,
                        workdirText = workdirText,
                        attachToSession = attachToSession,
                        wrapResponse = wrapResponse,
                        wrapResponseTouched = wrapResponseTouched,
                    )
                val payload =
                    try {
                        buildCronTaskPayload(
                            original = original,
                            input = writeInput,
                            deliveryTargets = deliveryTargets,
                            zone = deviceZone,
                            now = Instant.now(),
                            onceDate = parsedDate,
                            originalTimezone = original?.timezone,
                            originalDeliver = original?.deliver,
                            advancedOptions = advanced,
                            originalAdvancedOptions = resolvedInitialAdvanced,
                            allowedRoomTargets = allowedRoomTargets,
                            allowReasoningEffortWrite = showReasoningEffort,
                            extendedOptions = extended,
                            replacePreservedSchedule = !useRawSchedule && scheduleVisualEdited,
                            clearRepeat = clearRepeat,
                        )
                    } catch (e: IllegalArgumentException) {
                        error = e.message.orEmpty()
                        return@HermesButton
                    }
                error = ""
                onSaveInput?.invoke(writeInput)
                onSaveAdvanced?.invoke(advanced)
                if (pausedInstall != null) {
                    if (pausedTarget != null && onSavePaused != null) onSavePaused(payload, pausedTarget)
                } else {
                    onSave(payload)
                }
            },
            style = HermesButtonStyle.Primary,
            maxLines = 3,
            enabled =
                effectiveSaveEnabled &&
                    !stale &&
                    (pausedInstall == null || pausedTarget != null && onSavePaused != null && !hasPutOnlyFollowUp),
            modifier = Modifier.fillMaxWidth(),
        )
    }

    if (showDatePicker) {
        val datePickerState =
            rememberDatePickerState(
                initialSelectedDateMillis =
                    parsedDate
                        .atStartOfDay(ZoneOffset.UTC)
                        .toInstant()
                        .toEpochMilli(),
            )
        DatePickerDialog(
            onDismissRequest = { showDatePicker = false },
            shape = RoundedCornerShape(28.dp),
            colors = DatePickerDefaults.colors(containerColor = scheme.surfaceContainerHigh),
            dismissButton = {
                TextButton(
                    onClick = { showDatePicker = false },
                    modifier = Modifier.heightIn(min = 48.dp),
                ) { Text("取消") }
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        datePickerState.selectedDateMillis?.let { millis ->
                            dateText =
                                Instant
                                    .ofEpochMilli(millis)
                                    .atZone(ZoneOffset.UTC)
                                    .toLocalDate()
                                    .toString()
                            scheduleVisualEdited = true
                            error = ""
                        }
                        showDatePicker = false
                    },
                    modifier = Modifier.heightIn(min = 48.dp),
                ) { Text("确定") }
            },
        ) {
            DatePicker(
                state = datePickerState,
                colors = DatePickerDefaults.colors(containerColor = scheme.surfaceContainerHigh),
            )
        }
    }

    if (showTimePicker) {
        val timePickerState =
            rememberTimePickerState(
                initialHour = parsedTime.hour,
                initialMinute = parsedTime.minute,
                is24Hour = true,
            )
        AlertDialog(
            onDismissRequest = { showTimePicker = false },
            containerColor = scheme.surfaceContainerHigh,
            shape = RoundedCornerShape(28.dp),
            title = {
                Text(
                    text = "选择时间",
                    style = typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                    color = scheme.onSurface,
                )
            },
            text = {
                Column(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    TimePicker(state = timePickerState)
                }
            },
            confirmButton = {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    HermesButton(
                        text = "取消",
                        onClick = { showTimePicker = false },
                        style = HermesButtonStyle.Tonal,
                        modifier = Modifier.weight(1f),
                    )
                    HermesButton(
                        text = "确定",
                        onClick = {
                            timeText = LocalTime.of(timePickerState.hour, timePickerState.minute).toString()
                            scheduleVisualEdited = true
                            error = ""
                            showTimePicker = false
                        },
                        style = HermesButtonStyle.Primary,
                        modifier = Modifier.weight(1f),
                    )
                }
            },
        )
    }

    if (showTimezoneSheet) {
        CronTimezonePickerSheet(
            selectedTimezone = selectedTimezone,
            deviceTimezone = deviceZone.id,
            allowServerDefault = original?.timezone.isNullOrBlank(),
            onSelect = { nextTz ->
                selectedTimezone = nextTz
                showTimezoneSheet = false
            },
            onDismiss = { showTimezoneSheet = false },
        )
    }

    if (showDeliverySheet) {
        CronDeliveryTargetSheet(
            targets = deliveryTargets,
            selectedTargetId = selectedDeliver,
            roomTargets = hostedGroupTargets,
            onSelect = { nextDeliver ->
                selectedDeliver = nextDeliver
                showDeliverySheet = false
            },
            onDismiss = { showDeliverySheet = false },
        )
    }

    if (showModelSheet) {
        CronModelPickerSheet(
            catalog = modelCatalog,
            selectedModel = selectedModel,
            selectedProvider = selectedProvider,
            onSelect = { model, provider ->
                selectedModel = model
                selectedProvider = provider
                showModelSheet = false
            },
            onDismiss = { showModelSheet = false },
        )
    }

    if (showBlueprintSheet) {
        if (blueprints.isNotEmpty() && onInstantiateBlueprint != null) {
            CronFullBlueprintPickerSheet(
                blueprints = blueprints,
                onSelect = { bp ->
                    showBlueprintSheet = false
                    if (bp.fields.isNotEmpty() || bp.prefill == null) {
                        pendingInstantiateBlueprint = bp
                    } else if (shouldConfirmBlueprintOverwrite(name, prompt)) {
                        pendingBlueprint = bp.prefill
                    } else {
                        applyBlueprint(bp.prefill)
                    }
                },
                onDismiss = { showBlueprintSheet = false },
            )
        } else {
            CronBlueprintPickerSheet(
                blueprints = safeBlueprints,
                zone = deviceZone,
                onSelect = { chosen ->
                    showBlueprintSheet = false
                    if (shouldConfirmBlueprintOverwrite(name, prompt)) {
                        pendingBlueprint = chosen
                    } else {
                        applyBlueprint(chosen)
                    }
                },
                onDismiss = { showBlueprintSheet = false },
            )
        }
    }

    pendingInstantiateBlueprint?.let { bp ->
        val slotValues =
            remember(bp.key) {
                androidx.compose.runtime.mutableStateMapOf<String, String>().apply {
                    bp.fields.forEach { field -> put(field.name, field.defaultValue) }
                }
            }
        var slotError by remember(bp.key) { mutableStateOf("") }
        HermesConfirmDialog(
            title = bp.title,
            confirmLabel = "创建并启用",
            cancelLabel = "取消",
            confirmEnabled = enabled && editable,
            onDismiss = { pendingInstantiateBlueprint = null },
            onConfirm = {
                if (pendingInstantiateBlueprint !== bp || blueprints.exactBlueprint(bp.key) != bp) {
                    slotError = "模板已变化。请取消后重新选择。"
                } else {
                    val validationError = validateBlueprintInstantiateValues(bp, slotValues)
                    if (validationError != null) {
                        slotError = validationError
                    } else {
                        val values = bp.fields.associate { field -> field.name to slotValues[field.name].orEmpty().trim() }
                        pendingInstantiateBlueprint = null
                        onInstantiateBlueprint?.invoke(bp.key, values)
                    }
                }
            },
            body = {
                Column(
                    modifier = Modifier.heightIn(max = 380.dp).verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text("执行 Bot · $executionBot")
                    bp.scheduleHuman
                        .ifBlank { bp.schedule }
                        .takeIf(String::isNotBlank)
                        ?.let { Text(it) }
                    if (bp.description.isNotBlank()) Text(bp.description, color = scheme.onSurfaceVariant)
                    Text(
                        "将在「$executionBot」直接创建并启用该模板计划。",
                        color = scheme.onSurfaceVariant,
                        style = typography.bodySmall,
                    )
                    if (!enabled) Text("请先联网刷新，确认有权创建任务。")
                    bp.fields.forEach { field ->
                        val currentValue = slotValues[field.name].orEmpty()
                        if (field.options.isNotEmpty()) {
                            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                Text(
                                    text = if (field.required) "${field.label} *" else field.label,
                                    style = typography.labelMedium,
                                    color = scheme.onSurfaceVariant,
                                )
                                FlowRow(
                                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                                    verticalArrangement = Arrangement.spacedBy(6.dp),
                                ) {
                                    field.options.forEach { opt ->
                                        HermesFilterChip(
                                            label = opt,
                                            selected = currentValue == opt,
                                            enabled = enabled && editable,
                                            onClick = {
                                                slotValues[field.name] = opt
                                                slotError = ""
                                            },
                                        )
                                    }
                                }
                            }
                        } else {
                            OutlinedTextField(
                                value = currentValue,
                                onValueChange = {
                                    slotValues[field.name] = it
                                    slotError = ""
                                },
                                singleLine = true,
                                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Next),
                                isError = field.required && slotError.isNotBlank() && currentValue.trim().isEmpty(),
                                label = { Text(if (field.required) "${field.label} *" else field.label) },
                                placeholder = { if (field.placeholder.isNotBlank()) Text(field.placeholder) },
                                modifier = Modifier.fillMaxWidth(),
                                shape = RoundedCornerShape(14.dp),
                            )
                        }
                    }
                    if (slotError.isNotBlank()) {
                        Text(slotError, color = scheme.error, style = typography.bodySmall)
                    }
                }
            },
        )
    }

    pendingBlueprint?.let { blueprint ->
        HermesConfirmDialog(
            title = "覆盖当前已填内容？",
            confirmLabel = "确认覆盖",
            cancelLabel = "保留草稿",
            impact = "使用模板「${blueprint.title.ifBlank { blueprint.name }}」将替换当前已填写的任务名称、任务内容与执行计划。",
            onConfirm = {
                applyBlueprint(blueprint)
                pendingBlueprint = null
            },
            onDismiss = { pendingBlueprint = null },
        )
    }
}

internal fun List<CronBlueprintItem>.exactBlueprint(key: String): CronBlueprintItem? = singleOrNull { it.key == key && key.isNotBlank() }

internal fun validateBlueprintInstantiateValues(
    blueprint: CronBlueprintItem,
    values: Map<String, String>,
): String? {
    val missing =
        blueprint.fields.filter { field ->
            field.required && values[field.name].orEmpty().trim().isEmpty()
        }
    return if (missing.isNotEmpty()) {
        "请填写必填项：${missing.joinToString("、") { it.label }}"
    } else {
        null
    }
}

private data class CronExtendedFormDefaults(
    val rawSchedule: String = "",
    val script: String = "",
    val noAgent: Boolean = false,
    val monitorScript: String = "",
    val monitorUrl: String = "",
    val skillsCsv: String = "",
    val contextFromCsv: String = "",
    val failureDeliver: String = "",
    val enabledToolsetsCsv: String = "",
    val workdir: String = "",
    val baseUrl: String = "",
    val attachToSession: Boolean? = null,
    val wrapResponse: Boolean = false,
    val wrapResponseTouched: Boolean = false,
)

private fun resolveCronExtendedFormDefaults(original: ScheduledTask?): CronExtendedFormDefaults {
    if (original == null) return CronExtendedFormDefaults()
    return CronExtendedFormDefaults(
        rawSchedule = original.schedule.value,
        script = original.script.orEmpty(),
        noAgent = original.noAgent,
        monitorScript = original.monitorScript.orEmpty(),
        monitorUrl = original.monitorUrl.orEmpty(),
        skillsCsv = original.skills.joinToString(", "),
        contextFromCsv = original.contextFrom.joinToString(", "),
        failureDeliver = original.failureDeliver.orEmpty(),
        enabledToolsetsCsv = original.enabledToolsets?.joinToString(", ").orEmpty(),
        workdir = original.workdir.orEmpty(),
        baseUrl = original.baseUrl.orEmpty(),
        attachToSession = original.attachToSession,
        wrapResponse = original.wrapResponse == true,
        wrapResponseTouched = original.wrapResponse != null,
    )
}

private fun buildCronExtendedFieldsInput(
    original: ScheduledTask?,
    useRawSchedule: Boolean,
    rawScheduleExpr: String,
    scriptText: String,
    noAgent: Boolean,
    monitorScript: String,
    monitorUrl: String,
    skillsCsv: String,
    contextFromCsv: String,
    failureDeliverText: String,
    jitterVal: Int?,
    baseUrlText: String,
    enabledToolsetsCsv: String,
    workdirText: String,
    attachToSession: Boolean?,
    wrapResponse: Boolean,
    wrapResponseTouched: Boolean,
): CronExtendedFieldsInput {
    val parsedSkills = skillsCsv.split(",").map(String::trim).filter(String::isNotEmpty)
    val parsedContextFrom = contextFromCsv.split(",").map(String::trim).filter(String::isNotEmpty)
    val parsedToolsets = enabledToolsetsCsv.split(",").map(String::trim).filter(String::isNotEmpty)
    return CronExtendedFieldsInput(
        rawScheduleExpr = rawScheduleExpr.trim().takeIf { useRawSchedule },
        script = scriptText.takeIf { it.isNotBlank() || original != null && original.script != null },
        noAgent = if (noAgent || original != null && original.noAgent) noAgent else null,
        monitorScript = monitorScript.takeIf { it.isNotBlank() || original != null && original.monitorScript != null },
        monitorUrl = monitorUrl.takeIf { it.isNotBlank() || original != null && original.monitorUrl != null },
        skills = parsedSkills.takeIf { it.isNotEmpty() || original != null && original.skills.isNotEmpty() },
        contextFrom = parsedContextFrom.takeIf { it.isNotEmpty() || original != null && original.contextFrom.isNotEmpty() },
        failureDeliver = failureDeliverText.takeIf { it.isNotBlank() || original != null && original.failureDeliver != null },
        jitterSeconds = jitterVal,
        baseUrl = baseUrlText.takeIf { it.isNotBlank() || original != null && original.baseUrl != null },
        enabledToolsets = parsedToolsets.takeIf { it.isNotEmpty() || original != null && original.enabledToolsets != null },
        workdir = workdirText.takeIf { it.isNotBlank() || original != null && original.workdir != null },
        attachToSession = attachToSession,
        wrapResponse = if (wrapResponseTouched) wrapResponse else null,
    )
}

internal fun resolveEditorRepeatField(
    original: CronAdvancedOptionsInput?,
    preserveUnedited: Boolean,
    isRecurring: Boolean,
    repeatTouched: Boolean,
    repeatLimitText: String,
): Pair<Int?, Boolean> {
    if (preserveUnedited) return original?.repeat to false
    if (!isRecurring) return (if (original == null) null else original.repeat) to false
    if (!repeatTouched && original != null) return original.repeat to false
    return if (repeatLimitText.isBlank()) {
        null to (original?.repeat != null)
    } else {
        repeatLimitText.toIntOrNull()?.takeIf { it > 0 } to false
    }
}

internal fun resolveEditorCatchUpFields(
    original: CronAdvancedOptionsInput?,
    preserveUnedited: Boolean,
    usesCronClock: Boolean,
    catchUpEnabled: Boolean,
    catchUpUnlimited: Boolean,
    catchUpTouched: Boolean,
    graceMinutes: Int,
    creating: Boolean = original == null,
): Pair<Boolean?, Int?> {
    if (preserveUnedited) return original?.catchUp to original?.graceMinutes
    if (!usesCronClock) return if (creating) null to null else original?.catchUp to original?.graceMinutes
    if (!catchUpTouched && !creating && original != null) return original.catchUp to original.graceMinutes
    return resolveCronCatchUpAndGrace(
        usesCronClock = true,
        catchUpEnabled = catchUpEnabled,
        catchUpUnlimited = catchUpUnlimited,
        graceMinutes = graceMinutes,
    )
}
