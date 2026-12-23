package app.hermes.android

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.BottomSheetDefaults
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

internal const val GROUP_PURPOSE_MAX_CHARS: Int = 500
internal const val GROUP_NOTES_MAX_UTF8_BYTES: Int = 4096

@Immutable
internal data class HostedGroupContextValidation(
    val purposeChars: Int,
    val notesUtf8Bytes: Int,
    val purposeTooLong: Boolean,
    val notesTooLarge: Boolean,
    val routingInvalid: Boolean,
    val leadInvalid: Boolean,
    val hasChanges: Boolean,
    val canSubmit: Boolean,
    val errorMessage: String? = null,
)

internal fun groupRoutingModeLabel(mode: String): String =
    when (mode.trim().lowercase()) {
        "round_robin" -> "轮流发言"
        "lead", "leader" -> "指定负责人"
        "mention", "mentions" -> "按 @提及"
        "everyone", "broadcast", "all", "open" -> "全员讨论"
        "auto" -> "自动选择"
        "directed" -> "指定成员"
        else -> mode.trim()
    }

internal fun validateGroupContextDraft(
    initial: HostedGroupRoomContext,
    draft: HostedGroupContextDraft,
    members: List<HostedGroupMember>,
    contextLoaded: Boolean = true,
): HostedGroupContextValidation {
    val purposeChars = draft.purpose.codePointCount(0, draft.purpose.length)
    val notesUtf8Bytes = draft.notes.toByteArray(Charsets.UTF_8).size
    val purposeTooLong = purposeChars > GROUP_PURPOSE_MAX_CHARS
    val notesTooLarge = notesUtf8Bytes > GROUP_NOTES_MAX_UTF8_BYTES

    val allowedModes = initial.routingModes.filter { it.isNotBlank() }.distinct()
    val normalizedRouting = draft.routing?.trim()?.takeIf { it.isNotEmpty() }
    val routingInvalid =
        normalizedRouting != null &&
            allowedModes.isNotEmpty() &&
            normalizedRouting !in allowedModes

    val memberIds = members.map { it.id }.toSet()
    val initialLead = initial.leadMemberId?.trim()?.takeIf { it.isNotEmpty() }
    val needsLead = (normalizedRouting ?: initial.routing?.trim()) == "lead"
    val normalizedLead = draft.leadMemberId?.trim()?.takeIf { needsLead && it.isNotEmpty() }
    val leadInvalid = needsLead && (normalizedLead == null || normalizedLead !in memberIds)

    val hasChanges =
        draft.purpose != initial.purpose ||
            draft.notes != initial.notes ||
            normalizedRouting != initial.routing?.trim()?.takeIf { it.isNotEmpty() } ||
            (needsLead && normalizedLead != initialLead)

    val error =
        when {
            !contextLoaded -> null
            purposeTooLong -> "群目标最多 $GROUP_PURPOSE_MAX_CHARS 字"
            notesTooLarge -> "请缩短共享笔记"
            routingInvalid -> "请重新选择回答方式"
            leadInvalid -> "请指定负责人"
            else -> null
        }

    return HostedGroupContextValidation(
        purposeChars = purposeChars,
        notesUtf8Bytes = notesUtf8Bytes,
        purposeTooLong = purposeTooLong,
        notesTooLarge = notesTooLarge,
        routingInvalid = routingInvalid,
        leadInvalid = leadInvalid,
        hasChanges = hasChanges,
        canSubmit = contextLoaded && error == null && hasChanges,
        errorMessage = error,
    )
}

@Immutable
internal data class HostedGroupContextSheetDisplay(
    val effectiveInitial: HostedGroupRoomContext,
    val draft: HostedGroupContextDraft,
    val allowedRoutingModes: List<String>,
    val showLeadSelector: Boolean,
)

internal fun resolveHostedGroupContextSheetDisplay(
    initial: HostedGroupRoomContext,
    draft: HostedGroupContextDraft,
    members: List<HostedGroupMember>,
    contextLoaded: Boolean,
): HostedGroupContextSheetDisplay {
    if (!contextLoaded) {
        return HostedGroupContextSheetDisplay(
            effectiveInitial = HostedGroupRoomContext(),
            draft = HostedGroupContextDraft(purpose = "", notes = "", routing = null, leadMemberId = null),
            allowedRoutingModes = emptyList(),
            showLeadSelector = false,
        )
    }
    return HostedGroupContextSheetDisplay(
        effectiveInitial = initial,
        draft = draft,
        allowedRoutingModes = initial.routingModes.filter { it.isNotBlank() }.distinct(),
        showLeadSelector = members.isNotEmpty() && (draft.routing ?: initial.routing)?.trim() == "lead",
    )
}

@Immutable
internal data class HostedGroupContextDraftState(
    val draft: HostedGroupContextDraft,
    val purposeDirty: Boolean = false,
    val notesDirty: Boolean = false,
    val routingDirty: Boolean = false,
    val leadDirty: Boolean = false,
    val initializedFromLoaded: Boolean = false,
) {
    val dirty: Boolean
        get() = purposeDirty || notesDirty || routingDirty || leadDirty
}

internal fun initialHostedGroupContextDraftState(
    initial: HostedGroupRoomContext,
    contextLoaded: Boolean,
): HostedGroupContextDraftState =
    if (contextLoaded) {
        HostedGroupContextDraftState(
            draft =
                HostedGroupContextDraft(
                    purpose = initial.purpose,
                    notes = initial.notes,
                    routing = initial.routing,
                    leadMemberId = initial.leadMemberId,
                ),
            initializedFromLoaded = true,
        )
    } else {
        HostedGroupContextDraftState(
            draft = HostedGroupContextDraft(purpose = "", notes = "", routing = null, leadMemberId = null),
            initializedFromLoaded = false,
        )
    }

internal fun syncHostedGroupContextDraftOnExternalUpdate(
    current: HostedGroupContextDraftState,
    initial: HostedGroupRoomContext,
    contextLoaded: Boolean,
): HostedGroupContextDraftState {
    if (!contextLoaded) return current
    val merged =
        HostedGroupContextDraft(
            purpose = if (current.purposeDirty) current.draft.purpose else initial.purpose,
            notes = if (current.notesDirty) current.draft.notes else initial.notes,
            routing = if (current.routingDirty) current.draft.routing else initial.routing,
            leadMemberId = if (current.leadDirty) current.draft.leadMemberId else initial.leadMemberId,
        )
    return if (current.initializedFromLoaded && current.draft == merged) {
        current
    } else {
        current.copy(draft = merged, initializedFromLoaded = true)
    }
}

internal enum class SharedField { Purpose, Notes, Routing, Lead }

/** No overlapping change may be overwritten on a one-tap save. Compatible fields still merge. */
internal fun HostedGroupContextDraftState.changedElsewhere(
    before: HostedGroupRoomContext,
    now: HostedGroupRoomContext,
): Set<SharedField> =
    buildSet {
        if (purposeDirty && before.purpose != now.purpose && draft.purpose != now.purpose) add(SharedField.Purpose)
        if (notesDirty && before.notes != now.notes && draft.notes != now.notes) add(SharedField.Notes)
        if (routingDirty && before.routing != now.routing && draft.routing != now.routing) add(SharedField.Routing)
        if (leadDirty && before.leadMemberId != now.leadMemberId && draft.leadMemberId != now.leadMemberId) add(SharedField.Lead)
    }

internal fun HostedGroupContextDraftState.overlapsUpdate(
    before: HostedGroupRoomContext,
    now: HostedGroupRoomContext,
): Boolean = changedElsewhere(before, now).isNotEmpty()

internal fun editHostedGroupContextDraft(
    current: HostedGroupContextDraftState,
    transform: (HostedGroupContextDraft) -> HostedGroupContextDraft,
): HostedGroupContextDraftState {
    val updated = transform(current.draft)
    return current.copy(
        draft = updated,
        purposeDirty = current.purposeDirty || updated.purpose != current.draft.purpose,
        notesDirty = current.notesDirty || updated.notes != current.draft.notes,
        routingDirty = current.routingDirty || updated.routing != current.draft.routing,
        leadDirty = current.leadDirty || updated.leadMemberId != current.draft.leadMemberId,
    )
}

@OptIn(ExperimentalMaterial3Api::class, ExperimentalMaterial3ExpressiveApi::class, ExperimentalLayoutApi::class)
@Composable
internal fun HostedGroupContextSheet(
    roomName: String,
    initial: HostedGroupRoomContext,
    members: List<HostedGroupMember>,
    busy: Boolean = false,
    error: String? = null,
    contextLoaded: Boolean = true,
    onSave: suspend (HostedGroupContextDraft) -> Result<Unit>,
    onDismiss: () -> Unit,
    roomKey: String = roomName,
) {
    val scope = rememberCoroutineScope()
    val scheme = MaterialTheme.colorScheme
    val typography = MaterialTheme.typography
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)

    val effectiveInitial = if (contextLoaded) initial else HostedGroupRoomContext()
    var purpose by rememberSaveable(roomKey) { mutableStateOf(effectiveInitial.purpose) }
    var notes by rememberSaveable(roomKey) { mutableStateOf(effectiveInitial.notes) }
    var routing by rememberSaveable(roomKey) { mutableStateOf(effectiveInitial.routing) }
    var leadMemberId by rememberSaveable(roomKey) { mutableStateOf(effectiveInitial.leadMemberId) }
    var purposeDirty by rememberSaveable(roomKey) { mutableStateOf(false) }
    var notesDirty by rememberSaveable(roomKey) { mutableStateOf(false) }
    var routingDirty by rememberSaveable(roomKey) { mutableStateOf(false) }
    var leadDirty by rememberSaveable(roomKey) { mutableStateOf(false) }
    var initializedFromLoaded by rememberSaveable(roomKey) { mutableStateOf(contextLoaded) }
    var localBusy by remember(roomKey) { mutableStateOf(false) }
    var localError by remember(roomKey) { mutableStateOf<String?>(null) }

    val draftState =
        syncHostedGroupContextDraftOnExternalUpdate(
            current =
                HostedGroupContextDraftState(
                    draft = HostedGroupContextDraft(purpose, notes, routing, leadMemberId),
                    purposeDirty = purposeDirty,
                    notesDirty = notesDirty,
                    routingDirty = routingDirty,
                    leadDirty = leadDirty,
                    initializedFromLoaded = initializedFromLoaded,
                ),
            initial = initial,
            contextLoaded = contextLoaded,
        )

    var originalPurpose by rememberSaveable(roomKey) { mutableStateOf(effectiveInitial.purpose) }
    var originalNotes by rememberSaveable(roomKey) { mutableStateOf(effectiveInitial.notes) }
    var originalRoute by rememberSaveable(roomKey) { mutableStateOf(effectiveInitial.routing) }
    var originalLead by rememberSaveable(roomKey) { mutableStateOf(effectiveInitial.leadMemberId) }
    val baseline =
        effectiveInitial.copy(
            purpose = originalPurpose,
            notes = originalNotes,
            routing = originalRoute,
            leadMemberId = originalLead,
        )
    val conflicts = draftState.changedElsewhere(baseline, effectiveInitial)
    var reviewed by remember(roomKey, conflicts, effectiveInitial, draftState.draft) { mutableStateOf(false) }
    LaunchedEffect(roomKey, contextLoaded, effectiveInitial) {
        if (contextLoaded) {
            val synced =
                syncHostedGroupContextDraftOnExternalUpdate(
                    current =
                        HostedGroupContextDraftState(
                            draft = HostedGroupContextDraft(purpose, notes, routing, leadMemberId),
                            purposeDirty = purposeDirty,
                            notesDirty = notesDirty,
                            routingDirty = routingDirty,
                            leadDirty = leadDirty,
                            initializedFromLoaded = initializedFromLoaded,
                        ),
                    initial = initial,
                    contextLoaded = contextLoaded,
                )
            purpose = synced.draft.purpose
            notes = synced.draft.notes
            routing = synced.draft.routing
            leadMemberId = synced.draft.leadMemberId
            initializedFromLoaded = synced.initializedFromLoaded
        }
    }

    fun applyDraftEdit(transform: (HostedGroupContextDraft) -> HostedGroupContextDraft) {
        val updated = editHostedGroupContextDraft(draftState, transform)
        if (updated.purposeDirty && !purposeDirty) originalPurpose = effectiveInitial.purpose
        if (updated.notesDirty && !notesDirty) originalNotes = effectiveInitial.notes
        if (updated.routingDirty && !routingDirty) originalRoute = effectiveInitial.routing
        if (updated.leadDirty && !leadDirty) originalLead = effectiveInitial.leadMemberId
        purpose = updated.draft.purpose
        notes = updated.draft.notes
        routing = updated.draft.routing
        leadMemberId = updated.draft.leadMemberId
        purposeDirty = updated.purposeDirty
        notesDirty = updated.notesDirty
        routingDirty = updated.routingDirty
        leadDirty = updated.leadDirty
        initializedFromLoaded = updated.initializedFromLoaded
        localError = null
    }

    val isBusy = busy || localBusy
    val editable = !isBusy && contextLoaded
    val rawDraft = draftState.draft
    val display =
        remember(initial, rawDraft, members, contextLoaded) {
            resolveHostedGroupContextSheetDisplay(
                initial = initial,
                draft = rawDraft,
                members = members,
                contextLoaded = contextLoaded,
            )
        }
    val draft = display.draft
    val validation =
        remember(display.effectiveInitial, draft, members, contextLoaded) {
            validateGroupContextDraft(
                initial = display.effectiveInitial,
                draft = draft,
                members = members,
                contextLoaded = contextLoaded,
            )
        }
    val allowedRoutingModes = display.allowedRoutingModes

    fun submit() {
        if (isBusy || !validation.canSubmit || conflicts.isNotEmpty() && !reviewed) return
        val submitDraft =
            syncHostedGroupContextDraftOnExternalUpdate(
                current = draftState,
                initial = display.effectiveInitial,
                contextLoaded = contextLoaded,
            ).draft
        localBusy = true
        localError = null
        scope.launch {
            try {
                onSave(submitDraft).fold(
                    onSuccess = { onDismiss() },
                    onFailure = { failure ->
                        localError = failure.groupActionNotice("未能保存群信息，请重试")
                    },
                )
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                localError = failure.groupActionNotice("未能保存群信息，请重试")
            } finally {
                localBusy = false
            }
        }
    }

    ModalBottomSheet(
        onDismissRequest = { if (!isBusy) onDismiss() },
        sheetState = sheetState,
        containerColor = scheme.surfaceContainer,
        dragHandle = { BottomSheetDefaults.DragHandle() },
    ) {
        Column(
            modifier =
                Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState())
                    .padding(start = 20.dp, end = 20.dp, bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(
                    text = "群目标与共享笔记",
                    color = scheme.onSurface,
                    style = typography.titleLargeEmphasized,
                )
                if (roomName.isNotBlank()) {
                    Text(
                        text = roomName,
                        color = scheme.onSurfaceVariant,
                        style = typography.bodySmall,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }

            if (contextLoaded && conflicts.isNotEmpty()) {
                SettingsNoticeCard(
                    if (reviewed) {
                        "将用草稿覆盖下列内容。保存前仍可更改。"
                    } else {
                        "其他成员也改了这些内容。请核对群里的最新版本。"
                    },
                    tone = HermesBadgeTone.Warning,
                )
                for (field in conflicts) {
                    val (title, value) =
                        when (field) {
                            SharedField.Purpose -> "群目标" to effectiveInitial.purpose
                            SharedField.Notes -> "共享笔记" to effectiveInitial.notes
                            SharedField.Routing -> "回答方式" to effectiveInitial.routing?.let(::groupRoutingModeLabel).orEmpty()
                            SharedField.Lead ->
                                "负责人" to
                                    members
                                        .singleOrNull { it.id == effectiveInitial.leadMemberId }
                                        ?.let { "${it.label} · @${it.handle}" }
                                        .orEmpty()
                        }
                    Text(title, style = typography.labelLarge, color = scheme.onSurfaceVariant)
                    Text(value.ifBlank { "未设置" }, style = typography.bodyMedium)
                }
                FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    HermesButton(
                        "采用上面的内容",
                        style = HermesButtonStyle.Tonal,
                        enabled = editable,
                        maxLines = 2,
                        onClick = {
                            if (SharedField.Purpose in conflicts) {
                                purpose = effectiveInitial.purpose
                                purposeDirty = false
                            }
                            if (SharedField.Notes in conflicts) {
                                notes = effectiveInitial.notes
                                notesDirty = false
                            }
                            if (SharedField.Routing in conflicts) {
                                routing = effectiveInitial.routing
                                routingDirty = false
                            }
                            if (SharedField.Lead in conflicts) {
                                leadMemberId = effectiveInitial.leadMemberId
                                leadDirty = false
                            }
                            localError = null
                        },
                    )
                    HermesButton(
                        "使用我的草稿",
                        style = HermesButtonStyle.Text,
                        enabled = editable && !reviewed,
                        maxLines = 2,
                        onClick = {
                            reviewed = true
                            localError = null
                        },
                    )
                }
            }

            val shownError = error?.takeIf { it.isNotBlank() } ?: localError
            if (shownError != null) {
                SettingsNoticeCard(text = shownError, tone = HermesBadgeTone.Danger)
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
                    value = draft.purpose,
                    onValueChange = {
                        if (contextLoaded) {
                            applyDraftEdit { current -> current.copy(purpose = it) }
                        }
                    },
                    modifier = Modifier.fillMaxWidth(),
                    enabled = editable,
                    minLines = 2,
                    maxLines = 5,
                    isError = validation.purposeTooLong,
                    label = { Text("群目标") },
                    shape = MaterialTheme.shapes.medium,
                )

                OutlinedTextField(
                    value = draft.notes,
                    onValueChange = {
                        if (contextLoaded) {
                            applyDraftEdit { current -> current.copy(notes = it) }
                        }
                    },
                    modifier = Modifier.fillMaxWidth(),
                    enabled = editable,
                    minLines = 4,
                    maxLines = 10,
                    isError = validation.notesTooLarge,
                    label = { Text("共享笔记") },
                    shape = MaterialTheme.shapes.medium,
                )
            }

            if (allowedRoutingModes.isNotEmpty()) {
                Column(
                    modifier =
                        Modifier
                            .fillMaxWidth()
                            .hermesSegmentedCard(index = 0, count = 1)
                            .padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text(
                        text = "默认回答方式",
                        color = scheme.onSurface,
                        style = typography.titleSmallEmphasized,
                    )
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        for (mode in allowedRoutingModes) {
                            FilterChip(
                                selected = draft.routing == mode,
                                enabled = editable,
                                onClick = {
                                    applyDraftEdit { current ->
                                        current.copy(
                                            routing = mode,
                                            leadMemberId = current.leadMemberId.takeIf { mode == "lead" && current.routing == "lead" },
                                        )
                                    }
                                },
                                label = { Text(groupRoutingModeLabel(mode)) },
                                modifier = Modifier.heightIn(min = 48.dp),
                            )
                        }
                    }
                }
            }

            if (display.showLeadSelector) {
                Column(
                    modifier =
                        Modifier
                            .fillMaxWidth()
                            .hermesSegmentedCard(index = 0, count = 1)
                            .padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text(
                        text = "负责人",
                        color = scheme.onSurface,
                        style = typography.titleSmallEmphasized,
                    )
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        for (member in members) {
                            FilterChip(
                                selected = draft.leadMemberId == member.id,
                                enabled = editable,
                                onClick = {
                                    applyDraftEdit { current -> current.copy(leadMemberId = member.id) }
                                },
                                label = { Text("${member.label} · @${member.handle}") },
                                modifier = Modifier.heightIn(min = 48.dp),
                            )
                        }
                    }
                }
            }

            if (contextLoaded && validation.errorMessage != null) {
                SettingsNoticeCard(text = validation.errorMessage, tone = HermesBadgeTone.Danger)
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                TextButton(
                    enabled = !isBusy,
                    onClick = onDismiss,
                    modifier = Modifier.heightIn(min = 48.dp),
                ) {
                    Text("取消")
                }
                Button(
                    enabled = !isBusy && validation.canSubmit && (conflicts.isEmpty() || reviewed),
                    onClick = ::submit,
                    modifier = Modifier.heightIn(min = 48.dp),
                ) {
                    Text(if (reviewed && conflicts.isNotEmpty()) "覆盖并保存" else "保存")
                }
            }
        }
    }
}
