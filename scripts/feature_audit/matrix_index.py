"""Read one matched pair of inventories. All cross-links are evidence, not verdicts."""

from __future__ import annotations

import ast
from collections import Counter, defaultdict
import hashlib
import json
from pathlib import Path
import re

import service_check
import service_sources
from ui_check import check, delta, keys, indexed, records
from ui_source import ROOT
from matrix_facts import DOC, SHA, insist, tasks

BASE = ROOT / "build/feature-audit"
COMMIT = re.compile(r"[0-9a-f]{40}")
VERSION = re.compile(r"[A-Za-z0-9._-]+")
DECL_ID = re.compile(r"s-[0-9A-Za-z]+(?:-[0-9]+)?")
FROZEN = "13598e2fc2506bc332462dc3c587a89907658e94ae4e680f7777868e5b23a3db"
ORIGINAL = "b4ef4e149d56ee84189df31fa8a4d013bc08602b4ae2518ace2a2bbfdf052a0e"

# Work allocation hints only. Never used to classify network or guidance behavior.
ASSIGN = {
    "AC01": "ConnectionHeader NousLoginScreen HermesLoginProtocol",
    "AC02": "ServerManagement ServerSwitcher DashboardSessions ServerDiscoveryReads",
    "AC03": "PhoneAccountLogin PhoneGatewaySheet ServiceChoice PhoneGateway",
    "AC04 AC05 AC06": "GatewayConnectionScreen GatewayConnectionClient",
    "AC06": "CloudMachinesPanel MultiServerAndCloudClient",
    "AC07 AC08": "AccountPlanScreen AccountBillingClient",
    "AC09": "FeatureDiscoveryOverlay OnboardingFlowScreen ChatGuidance OnboardingStore OnboardingModels",
    "AC09 OP11": "ProjectIntroduction ProjectLinks",
    "MD01": "ProviderCatalog",
    "MD01 MD02": "ProviderManagementScreen ProviderManagementClient",
    "MD03": "BotCreationModel ChatParameterStrip SessionChoiceBar FirstTurnChoices",
    "MD03 MD04": "ModelCatalogPickerSheet",
    "MD04": "PickerQuotaButton ContextBreakdown ModelCatalogWatch",
    "MD05 MD06": "ModelAdvancedSettingsScreen ModelAdvancedClient",
    "MD07": "LocalModelsScreen LocalModelsClient",
    "AG01 AG02 AG03": "BotManagementScreen ProfileSettingsEditor ProfileSettingsBot BotProfileFooter BotProfilePicker",
    "AG03": "AgentQuickPanelSheet",
    "AG04": "ProfileSettingsAvatar",
    "AG05": "AgentDistributionScreen AgentDistributionClient",
    "AG06": "NewGroupScreen WorkgroupInvite WorkgroupInviteFields WorkgroupInviteForm WorkgroupInviteRole WorkgroupMaterials MeetingDraftReview",
    "AG07": "BotMentionOverlay GroupActionCards GroupEventRow GroupReplyBubble HostedGroupTimeline WorkgroupReplyAction",
    "AG08": "HostedGroupContextSheet HostedGroupManageDialog HostedGroupMembers HostedGroupMembersSheet",
    "AG09": "ParallelComparison ParallelWorkspace",
    "AG10": "IndependentReviewDialog ReviewMaterialPicker",
    "PJ01": "MobileProjectsScreen ProjectEditor ProjectEditorFields",
    "PJ02": "ProjectFilePane ProjectOrganizer ProjectSharingSection",
    "PJ03": "ProjectDecisionViews ProjectHandoffPicker",
    "CH01": "LegacyDraftRecovery ComposerDraftStore",
    "CH01 CH02 CH07 CH09 VO02": "ChatComposer ChatScreen ChatPromptDock",
    "CH03": "ComposerSmartPaste CrossDeviceInputHistory PromptSuggestionChip",
    "CH04": "TaskTemplateDialog",
    "CH05": "MessageReplyViews ReferencePicker",
    "CH06 AG09": "InlineRewrite MessageEditInPlace",
    "CH07": "ImageSteerDialog QueueCardFace QueueCards QueueDeckGesture QueueExecutionControls",
    "CH08": "ServerQueueDialog SessionActivityControls",
    "CH09": "SlashCommandOverlay",
    "CH10": "SideAttachmentDialog SideTaskHistoryPanel",
    "CH11": "GoalControlDialog WorkflowReviewPanel",
    "CH12": "PendingStop FourTierStopSheet",
    "CH13": "ErrorRecoveryCard RetryAfterScheduler",
    "RD01 RD02": "MessageList SessionSidebar MessagesHeader ChatOverflowMenu ChatSidePanel UnreadBadge",
    "RD02": "ArchiveUndoBar SessionMaintenanceDialogs",
    "RD03": "AutoArchiveSettingsSheet SessionBatchActions",
    "RD04": "MessageSearchScreen SessionSidebarSearch TranscriptSearch",
    "RD06": "ConversationTimelineSheet",
    "RD07": "CommandPaletteIndex CommandPaletteSheet SearchNavigation",
    "RD08": "AssistantMessageBody AssistantRichProse AssistantSvgCard LatexMathRenderer MermaidDiagramRenderer MoaAndReactionViews SessionFeedback",
    "RD09": "TranscriptExportActions TranscriptPreview TranscriptSelection TranscriptShare TranscriptToolDialog",
    "RD10": "ConversationRecheckAction DraftReplacement ReplacementPanel",
    "TK01": "ClarificationCard EditApprovalPreview",
    "TK02": "ApprovalSettings",
    "TK03": "CommandCenterScreen GlobalRunCapsule",
    "TK04": "SubagentActivity SubagentRosterViews",
    "TK05": "ServerRequestDialogs",
    "TK06 TK01": "ResultInboxView ActionInboxView InboxProjectFilter",
    "TK07": "KanbanBoardScreen KanbanClient",
    "TK08": "AnalyticsScreen AnalyticsReads",
    "AU01": "ScheduledTasksScreen ScheduledTimeline",
    "AU02": "CronSchedulePickers PausedCronEditor PausedCronSwitch ScheduledDraftReview ScheduledTaskEditor",
    "AU01 AU03": "ScheduledTaskViews",
    "AU04": "RoutinesInboxScreen RoutinesInboxClient",
    "AU05": "MessagingChannelsScreen MessagingChannelsClient",
    "AU06": "TelegramQuickSetupSheet WhatsAppQuickSetupSheet",
    "AU07": "HostedConnectorsScreen HostedConnectorsClient",
    "FL01": "AttachmentDock AttachmentLaunchers AttachmentPanel AttachmentTray ComposerPhotoViewer DroppedPhotoPreview RecentPhotoRow ScreenshotEditor",
    "FL02": "PhotoMessageArea PhotoReader UserMessagePhotoGrid",
    "FL03": "WorkspaceFileBrowserScreen",
    "FL05": "LibraryArtifactsScreen LibraryResults",
    "FL06": "DeliveryDocuments DocumentActions ManagedSaveCard",
    "FL07": "ReportExportPreview",
    "WB01": "MessageBrowser RichMediaEmbeds EmbeddedBrowser",
    "WB02 WB03 WB04": "WebCommentOverlay WebCommentBridge content",
    "CP01": "BotSkillDirectory PhoneSkillImport",
    "CP01 CP04": "BotCapabilitiesScreen",
    "CP02 CP03": "SkillCuratorSheet",
    "CP04": "PhoneMcpPage",
    "CP05 CP06": "PluginCenterScreen",
    "CP07": "MemoryEditorScreen MemoryEditorClient",
    "CP08": "StarMapScreen",
    "PH01 PH02 PH08": "MobileSharingPanel",
    "PH02": "MobileGrantPolicyViews",
    "PH03": "MobileActionChat MobileActionControls",
    "PH04": "CalendarAvailabilityDialog ReplyCalendarAction",
    "PH05": "GroupLocationTile LocationDial MobileLocationConsent",
    "PH07": "MobileReminderActivity MobileReminderNotifications",
    "PH09": "PhonePermissions",
    "PH10": "AssistOverlayWindow PhoneAssistActivity PhoneAssistOverlay PhoneAssistScreens ProfileSettingsAssistance",
    "PH11": "GuideBubble GuideNotice GuideSetup",
    "PH12": "MobileConnectorBackgroundService",
    "VO01": "VoiceDraftTarget",
    "VO02": "VoiceDictationRecorder",
    "VO03": "ProfileVoiceSettings VoiceChoiceDialog",
    "VO04": "ListeningService ListeningViews",
    "VO05": "LiveVoiceCallScreen",
    "OS01": "SharedContentDestination",
    "OS02": "ProcessTextActivity",
    "OS05": "HermesQuickTileService SystemIntegrationShortcuts",
    "OS06": "WorkspaceWidgetModel WorkspaceWidgetProvider",
    "OS07": "PromptNotifications ResultReminderService ResultReminderSettings",
    "OS08": "MobilePushCheck RelayNotifications RelaySettings",
    "OS09": "AgentProgressNotification KeepAwakeController",
    "OS10": "SessionBubbleHost SessionReplyActivity",
    "OS11": "SplitWorkspaceLayout",
    "OS12": "ExternalKeyboardShortcuts",
    "DV01 DV02 DV03": "GitReviewScreen GitClient",
    "DV04": "TerminalScreen TerminalClient",
    "DV05": "BotScreenView BotScreenClient",
    "OP01 OP02 OP03": "VaultAndConfigScreen VaultAndConfigClient",
    "OP04 OP05 OP06": "SystemDiagnosticsScreen SystemOpsClient",
    "OP07": "LogsViewerScreen",
    "OP08 OP09": "DataAndStorage",
    "OP10": "LegacyDataClaimScreen",
    "OP11": "AboutHermes",
    "OP12": "AppUpdateSheet AndroidUpdates AppUpdates ClientRelease",
    "UX01": "MobileNavigation AquaNavigation MobileHome ParitySettingsHub",
    "UX02": "TranscriptDisplayTitle",
    "UX07": "MobileReadingPresence PhoneLock",
    "UX01 UX07": "RefreshableContent",
    "TK01 TK06": "ResultReading",
    "UX03": "ProfileSettingsCustomPrompts ProfileSettingsLocation ProfileSettingsPromptPreview ProfileSettingsPrompts",
    "UX04": "ReadingPresetEditor",
    "UX05": "PromptBlockEditor PromptBlocksScreen PromptLibraryScreen",
    "UX06": "AssistantCardViews",
    "UX08": "ProfileSettingsAppearance",
    "UX09": "WallpaperEditor ThemeTransferMenu",
    "UX10": "ThemeGalleryScreen VsCodeThemeImporter",
    "UX11": "LanguageSettingsSheet",
    "LK01": "ExternalIssuePreviewCard",
}


def digest(*parts):
    value = json.dumps(parts, ensure_ascii=False, sort_keys=True, separators=(",", ":"))
    return hashlib.sha256(value.encode("utf-8")).hexdigest()


def short(file):
    return file.removeprefix("app/src/main/java/app/hermes/android/")


def symbol(owner):
    return owner.removeprefix("app.hermes.android.")


def ref(row):
    return f"{short(row['file'])}:{row['line']}#{symbol(row.get('owner', ''))}"


def joins(rows):
    return " | ".join(str(i) for i in dict.fromkeys(rows) if i)


class Routing:
    """Who should inspect a lead? Do not infer capability, implementation or reachability."""

    def __init__(self, scope):
        self.symbols = defaultdict(set)
        self.files = {}
        for key, record in scope.items():
            for item in re.findall(r"\x60([a-zA-Z][\w.]*)\x60", record["scope"]):
                for part in item.split("."):
                    if len(part) >= 5:
                        self.symbols[part].add(key)
        for identifiers, names in ASSIGN.items():
            for name in names.split():
                insist(name not in self.files, f"Duplicate routing for {name}")
                insist(set(identifiers.split()) <= scope.keys(), identifiers)
                self.files[name] = identifiers.split()

    def suggest(self, row):
        file = Path(row.get("file", "")).stem
        owner = row.get("owner", "").split(".")[-1]
        precise = None if owner in ("Root", "ParityWorkspaceRoutes") else self.symbols.get(owner)
        return tuple(sorted((precise if precise and len(precise) <= 3 else None)
                            or self.files.get(file) or self.symbols.get(file) or precise or []))


def partition_variants(loaded, action_keys, service_keys=()):
    """Keep active-tree variants visible. Surface missing anchors or ID collisions as stale."""
    active, stale = {}, {}
    for key, row in loaded.items():
        anchors = list(row.get("anchors") or ())
        missing = sorted(set(anchors) - action_keys)
        conflict = "id-collision" if (key in action_keys or key in service_keys) else ""
        if anchors and not missing and not conflict:
            active[key] = row
        else:
            detail = dict(row, missingAnchors=missing)
            if conflict:
                detail["conflict"] = conflict
            stale[key] = detail
    return active, stale


def history(path, expected):
    rows = indexed(records(path), "id")
    insist(rows and {r["sourceDigest"] for r in rows.values()} == {expected}, f"Wrong earlier index {path}")
    return rows


def _upstream_python_module(file):
    if not file.startswith("upstream/") or not file.endswith(".py"):
        return None
    rel = file.removeprefix("upstream/")
    parts = rel.split("/")
    if (any(p in ("", ".", "..") for p in parts)
            or parts[-1] == ".py" or "\\" in rel or ":" in rel or "\0" in rel):
        return None
    stem = rel.removesuffix(".py")
    if stem.endswith("/__init__"):
        stem = stem.removesuffix("/__init__")
    return stem.replace("/", ".") if stem else None


def _python_declarations(tree, module):
    found = defaultdict(list)

    def visit(nodes, prefix):
        for node in nodes:
            if isinstance(node, (ast.ClassDef, ast.FunctionDef, ast.AsyncFunctionDef)):
                owner = f"{prefix}.{node.name}"
                kind = "class" if isinstance(node, ast.ClassDef) else "function"
                found[owner].append((node.lineno, node.name, kind))
                visit(node.body, owner)
            else:
                for field in ("body", "orelse", "handlers", "finalbody", "cases"):
                    children = getattr(node, field, None)
                    if isinstance(children, list):
                        visit(children, prefix)

    visit(tree.body, module)
    return found


class Inventory:
    """Check both writers before a join. Never refresh a source snapshot in place."""

    def __init__(self, ui, service):
        self.ui, self.service = ui, service
        self.tasks = tasks()
        self.routing = Routing(self.tasks)
        self.manifest, self.actions, self.physical = check(ui)
        self.source_digest = self.manifest["sourceDigest"]
        self.keys = indexed(keys(self.manifest, self.actions), "id")
        self.manifest_net, = self.net("manifest")
        insist(self.source_digest == self.manifest_net["sourceDigest"], "Different sourceDigest. Cannot join snapshots.")
        self.services, self.hashes, self.check = service_check.check(service)
        insist(self.hashes == {r["file"]: r["sha256"] for r in self.table("files")}, "Unequal production files")
        self.files = indexed(self.net("files"), "file")
        self.links = indexed(self.net("ui-links"), "action")
        insist(self.actions.keys() == self.links.keys(), "Incomplete UI → service seeds")
        self.policies = indexed(self.net("policies"), "policy")
        self.catalog = indexed(self.net("catalog"), "service_id")
        self.decls = indexed(self.table("declarations"), "id")
        self._pinned_py_cache = {}
        self.by_file = defaultdict(set)
        self.symbols = defaultdict(set)
        self.api = defaultdict(set)
        for name in self.files:
            self.by_file[name.split("/")[-1]].add(name)
        for key, item in self.decls.items():
            self.symbols[item["file"], item["name"]].add(key)
        for key, item in self.services.items():
            self.api[item["file"], item["owner"]].add(key)
        self.reviews = {}
        self.variants = {}
        self.stale_variants = {}
        reviews_path = ROOT / "docs/network/ui-unbound.jsonl"
        variants_path = ROOT / "docs/network/ui-variants.jsonl"
        self.variant_sources = dict(
            mode="frozen" if self.source_digest == FROZEN else "active-carried",
            variantsFilePresent=variants_path.is_file(),
            reviewsFilePresent=reviews_path.is_file(),
        )
        if self.source_digest == FROZEN:
            self.reviews = indexed(records(reviews_path), "id")
            self.variants = indexed(records(variants_path), "id")
            for row in self.variants.values():
                insist(row.get("anchors") and set(row["anchors"]) <= self.actions.keys(), f"Stale variant {row['id']}")
        else:
            if reviews_path.is_file():
                self.reviews = indexed(records(reviews_path), "id")
            if variants_path.is_file():
                self.variants, self.stale_variants = partition_variants(
                    indexed(records(variants_path), "id"),
                    self.actions.keys(),
                    self.services.keys(),
                )

    def table(self, name):
        return records(self.ui / f"ui-{name}.jsonl")

    def net(self, name):
        return records(self.service / f"service-{name}.jsonl")

    def _pinned_python_decls(self, file, rel_path, module):
        entry = self.files.get(file)
        if not entry:
            return None, f"{file} 未在清单中"
        if entry.get("scope") != "pinned-runtime":
            return None, f"{file} 不是 pinned-runtime 清单文件"
        expected = entry.get("sha256")
        if not isinstance(expected, str) or not SHA.fullmatch(expected):
            return None, f"{file} 清单缺少有效 sha256"
        manifest = getattr(self, "manifest_net", None)
        rev = manifest.get("upstream") if isinstance(manifest, dict) else None
        version = manifest.get("upstream_version") if isinstance(manifest, dict) else None
        if (not isinstance(rev, str) or not COMMIT.fullmatch(rev)
                or not isinstance(version, str) or not VERSION.fullmatch(version)
                or version.startswith(".") or ".." in version):
            return None, f"{file} 缺少有效上游锁定信息"
        cache = getattr(self, "_pinned_py_cache", None)
        if cache is None:
            cache = {}
            self._pinned_py_cache = cache
        key = (rev, file, expected)
        if key in cache:
            return cache[key]
        directory = ROOT / "build/hermes-cache" / f"hermes-v{version}"
        try:
            items = list(service_sources.blobs(directory, rev, [rel_path]))
            if len(items) != 1 or items[0][0] != rel_path or not isinstance(items[0][1], (bytes, bytearray)):
                raise ValueError(f"Unexpected blob result for {rel_path}")
            text = bytes(items[0][1]).decode("utf-8-sig").replace("\r\n", "\n").replace("\r", "\n")
        except (RuntimeError, ValueError, OSError, UnicodeDecodeError) as error:
            result = (None, f"{file} 读取锁定源码失败: {error}")
            cache[key] = result
            return result
        if hashlib.sha256(text.encode("utf-8")).hexdigest() != expected:
            result = (None, f"{file} 锁定源码摘要不匹配")
            cache[key] = result
            return result
        try:
            tree = ast.parse(text, filename=rel_path)
        except (SyntaxError, ValueError) as error:
            result = (None, f"{file} 解析锁定源码失败: {error}")
            cache[key] = result
            return result
        result = (_python_declarations(tree, module), "")
        cache[key] = result
        return result

    def _find_pinned_python(self, spec, file, sep, name):
        if not sep or not name or "#" in name or "@" in name:
            return [], f"{spec} 须使用 upstream/完整路径.py#精确全限定声明"
        module = _upstream_python_module(file)
        if module is None:
            return [], f"{spec} 路径非法"
        function = name.endswith("()")
        owner = name.removesuffix("()")
        if not owner.startswith(module + "."):
            return [], f"{spec} 找到 0 个声明"
        rel_path = file.removeprefix("upstream/")
        found, error = Inventory._pinned_python_decls(self, file, rel_path, module)
        if error:
            return [], f"{spec} {error}"
        matches = found.get(owner, ())
        if len(matches) != 1:
            return [], f"{spec} 找到 {len(matches)} 个声明"
        line, short_name, kind = matches[0]
        if function and kind != "function":
            return [], f"{spec} 找到 0 个函数声明"
        rev = self.manifest_net["upstream"]
        expected = self.files[file]["sha256"]
        ident = f"pinned-decl:{digest(rev, file, expected, owner)[:16]}"
        if ident in self.services:
            return [], f"{spec} 声明标识与服务证据冲突"
        record = {
            "id": ident,
            "file": file,
            "line": line,
            "name": short_name,
            "owner": owner,
            "kind": kind,
            "scope": "pinned-runtime",
        }
        existing = self.decls.get(ident)
        if existing is not None and existing != record:
            return [], f"{spec} 声明标识冲突"
        self.decls[ident] = record
        return [ident], ""

    def find_symbol(self, spec):
        """Zero and multiple matches are distinct unresolved cases."""
        file, sep, name = spec.partition("#")
        if file.startswith("upstream/") and file.endswith(".py"):
            return Inventory._find_pinned_python(self, spec, file, sep, name)
        name, at, decl_id = name.partition("@")
        if at and (not file.endswith(".kt") or not sep or not name or "#" in name
                   or not DECL_ID.fullmatch(decl_id)):
            return [], f"{spec} 声明标识非法"
        function = name.endswith("()")
        name = name.removesuffix("()")
        files = {file} if file in self.files else self.by_file.get(file, set())
        if len(files) != 1:
            return [], f"{spec} 找到 {len(files)} 份文件"
        file, = files
        if at and not file.endswith(".kt"):
            return [], f"{spec} 声明标识非法"
        if file.endswith(".py") and self.files[file].get("scope") == "pinned-runtime":
            return [], f"{spec} 须使用 upstream/ 完整路径"
        member = name.split(".")[-1]
        candidates = self.symbols.get((file, member), ())
        owner_ids = [ident for ident in candidates
                     if (self.decls[ident]["owner"] == name or self.decls[ident]["owner"].endswith("." + name))
                     and (not function or self.decls[ident]["kind"] == "function")]
        recv_exact, recv_norm_hits = [], []
        if "." in name:
            recv_spec = name.rsplit(".", 1)[0].strip()
            for ident in candidates:
                decl = self.decls[ident]
                if decl["kind"] != "function":
                    continue
                recv = (decl.get("receiver") or "").strip()
                if not recv:
                    continue
                if recv == recv_spec:
                    recv_exact.append(ident)
                elif not recv_spec.endswith("?"):
                    recv_norm = recv.removesuffix("?").strip()
                    recv_base = recv_norm.split("<", 1)[0].strip()
                    if (recv_norm == recv_spec or recv_norm.endswith("." + recv_spec)
                            or recv_base == recv_spec or recv_base.endswith("." + recv_spec)):
                        recv_norm_hits.append(ident)
        ids = sorted(set(owner_ids) | set(recv_exact))
        if not ids and recv_norm_hits:
            ids = sorted(set(recv_norm_hits))
        if at:
            decl = self.decls.get(decl_id)
            if decl is None or decl.get("file") not in (None, file):
                return [], f"{spec} 声明标识不存在或不属 {file}"
            matched = [ident for ident in ids if ident == decl_id]
            if len(matched) != 1:
                return [], f"{spec} 找到 {len(matched)} 个声明"
            return matched, ""
        if not ids and not function and (linked := self.api.get((file, name))):
            return sorted(linked), ""
        return ids, "" if len(ids) == 1 else f"{spec} 找到 {len(ids)} 个声明"

    def compare(self, earlier):
        yield from delta(earlier, self.keys)

    def signatures(self, earlier):
        return {key: digest(self.source_digest, row["digest"], earlier.get(key, {}).get("digest"))
                for key, row in self.keys.items()}
