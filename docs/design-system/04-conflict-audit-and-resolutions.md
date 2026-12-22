# 04 · Product & Codebase Conflict Audit and Engineering Resolutions

> **Audit Scope**: Full bidirectional audit comparing the finalized mobile visual/interaction design baseline against the production `hermes-android` codebase (1.0.8 build 47 candidate, Android 14 / API 34+, [`docs/handoff.md`](../handoff.md) `R01–R28` & `U01–U22`, [`docs/mobile-interface.md`](../mobile-interface.md), [`docs/local-gateway.md`](../local-gateway.md), [`docs/mobile-actions-and-push.md`](../mobile-actions-and-push.md), [`docs/phone-deliveries-and-cron.md`](../phone-deliveries-and-cron.md), [`docs/compatibility.md`](../compatibility.md), [`AGENTS.md`](../../AGENTS.md)).
>
> **Core Dual-Baseline Mandate**:
> - **Visual & Interaction Baseline**: Finalized mobile design system (Material 3 Expressive tokens, gesture-native drawers, zero visible scrollbars, calm surfaces, inline rewrite, titleless approval dock, minimal bubble geometry, 4-layer onboarding).
> - **Functional Completeness & Safety Baseline**: `hermes-android` production codebase (every `R01–R28` / `U01–U22` safety invariant, per-account/Bot isolation, cryptographic/disk receipt checks, foreground-only device grants, 1.0.0–1.0.8 gateway compatibility, and all production modules).
> - **Zero-Loss Rule**: No conflict resolution silently sacrifices production functionality/security, and no resolution reverts the finalized visual/interaction direction to legacy flat chrome.

---

## 1. Executive Summary

- **Total Audited Conflicts**: **18** (`C-01` – `C-18`) across **9 Domains**
- **Severity Breakdown**: **10 × P0** (Safety, Permission, Auth, Data Loss, or Root IA blockers) · **7 × P1** (Feature Completeness, Parity, or Asset Fragmentation) · **1 × P2** (Visual/Surface Polish Harmonization)
- **Product Decisions Tracked**: **6** (`D-01` – `D-06`) — **6 已拍板 (Locked: `D-01` – `D-06`)** · **0 待确认**

| ID | Domain | Sev | Visual/Interaction Baseline | Production Evidence (`hermes-android`) | Resolution Pattern | Decision |
| --- | --- | --- | --- | --- | --- | --- |
| **C-01** | 1 · Navigation | **P0** | Drawer-first single-pane chat root; no bottom tab bar; global Workbench & Settings inside Left Drawer | `MobileHome.kt`, `MobileNavigation.kt`, `AquaNavigation.kt` (`HomeNavigationBar` 3-tab glass bar), `HermesWorkspace.kt`, `UnreadBadge.kt`, `R18` | **Chat-First Root on Compact (`<600dp`)** with full-parity Left Drawer housing Global Workbench, drag-to-mark-read `UnreadBadge`, and `UpdateDot` (`D-02` 已拍板) | **D-02（已拍板）** |
| **C-02** | 1 · Navigation | **P0** | Mobile-only single-pane; gesture-only Right Drawer (no topbar button, no `×`) | `SplitWorkspaceLayout.kt`, `ChatSidePanel.kt`, `TopBar.kt`, `Wave2SplitAndChatContracts.kt` (`SplitSecondaryPane` 6 panes, `>=600dp` dual-pane, IME 44dp summary) | Compact (`<600dp`): gesture-native `ChatSidePanel` (zero topbar trigger/zero `×`); Medium/Expanded (`>=600dp`): `SplitWorkspaceLayout` dual-pane styled with DS tokens | — |
| **C-03** | 1 · Navigation | **P1** | Right Drawer Overview hub (`子代理`/`产物`/`定时任务` + Context card + `/compact`) | `ChatSidePanel.kt` (bottom `HermesSegmentedControl`), `SessionChoiceBar.kt` (`SessionMenu.Usage`), `ServerQueue.kt` (`U02`), `GoalControls.kt` (`U11`), [`mobile-interface.md`](../mobile-interface.md) | Keep Right Drawer Overview aesthetic; surface `ServerQueue` (`U02`) & `SessionGoal` (`U11`) inside Session Tasks; sync Context formatting (`—` / `约`) with composer popup | — |
| **C-04** | 2 · Theme & Tokens | **P1** | 4 theme presets (including `森林随色` & OLED/Warm dark bases), Noto Serif, density, bubble shape, bot bubble; minor dark hex drifts | `Theme.kt`, `IndigoColors.kt`, `AppearancePreferences.kt`, `ReadingStyle.kt`, `ThemePack.kt` (`StrictJsonReader` legacy schema), `R18` | Adopt `HermesThemePack` (`Window`/`Paper`/`Forest`/`Dynamic`) + `HermesDarkBase` + typography/density/shape tokens; retain `harmonizeSemanticColors()` WCAG AA; **replace legacy ThemePack format outright with new single `HermesThemePackSpec`** (no legacy dual-format compat shim; obsolete imports show plain-Chinese unsupported-format notice) | **D-05（已拍板）** |
| **C-05** | 2 · Theme & Tokens | **P2** | Zero visible scrollbars + edge Peek rails; flat M3 topbars; simplified wallpaper preview with single `dim` slider | `ReadingWallpaper.kt`, `WallpaperEditor.kt` (real photo crop/zoom/blur/opacity/dim + SHA-256), `FoldMotion.kt` (`foldedHeader`), `GlassTrack.kt` (AGSL), [`mobile-interface.md`](../mobile-interface.md) | Enforce zero-scrollbar Peek rails globally; retain full `WallpaperEditor.kt` pipeline; standardize `UsageMode.Minimal` copy to **`极简`** and keep `foldedHeader` as subtle `<= 10%` alpha accent (off under `LocalHermesReducedMotion` / `UsageMode.Minimal`, `D-04` 已拍板) | **D-04（已拍板）** |
| **C-06** | 3 · Icons & Assets | **P1** | 64-icon core registry (59 repo vectors + 5 supplemental `starFill`/`kbd`/`pause`/`lock`/`eye`) | `AppIcons.kt` (55 enum entries / 52 XMLs), 74 `res/drawable/ic_*.xml` (22 bypass `AppIcons.kt`; 15 absent from core 64), `ActionGlyph.kt`, `AquaNavigation.kt` | Consolidate into 79-entry `HermesIcon` (64 core + 15 prod-only), add 5 supplemental 24dp VectorDrawables, retire `AppIcons.kt` & migrate all callers ([`AGENTS.md`](../../AGENTS.md)), preserve `ActionGlyph.kt` | — |
| **C-07** | 4 · Chat & Rewrite | **P0** | Inline rewrite slices feed & confirms resend; omits draft-diff guard, crash recovery, group edit, and targeted replacement | `InlineRewrite.kt`, `DraftReplacement.kt` (`R01`), `ChatParameterStrip.kt` (`PendingRewindRecoveryBanner`), `TargetedReplacement.kt` / `ReplacementPanel.kt` (`U15`) | Style `InlineRewriteComposer` with rewrite surface while preserving `DraftReplacement` diff-checked confirmation (`R01`), `PendingRewindRecoveryBanner`, `LocalGroupRewrite`, and `U15` dual-receipt replacement | — |
| **C-08** | 4 · Chat & Running | **P0** | Single Stop FAB (`!hasDraftContent`) / Stop+Send (`hasDraftContent`); simple 2-button running image modal | `ChatComposer.kt`, `ComposerQueueControls.kt` (`steerPrompt` crash staging `R05`/`R16`), `ImageSteerDialog.kt` (`R13`/`U05`/`R08`), `SideAttachmentDialog.kt` (`U14`) | Keep composer button choreography & bottom-sheet visual shell; preserve full `ImageSteerDialog` recipient/file/processed-copy/turn-generation checks (`R13`/`U05`) and `SideAttachmentDialog` (`U14`) | — |
| **C-09** | 4 · Chat & Queue | **P0** | Client-side queue stack only; zero server-queue controls or held-queue state | `ServerQueue.kt`, `ServerQueueDialog.kt` (`U02`), `ChatComposer.kt` (`ServerQueueHeldBanner`), `R02`, `R06`, `R10` | Keep local `QueueStack` above composer + add `HermesStateBanner` for `ServerQueueHeldBanner` + surface `ServerQueueDialog` (`U02`) inside Right Drawer Session Tasks | — |
| **C-10** | 4 · PromptDock | **P1** | Titleless Approval + Clarify cards with switcher; lacks diff preview, clarify conflict merge, restored-question state, read tracking | `ChatPromptDock.kt`, `UiBlocks.kt` (`ApprovalCard`), `EditApprovalPreview.kt`, `UnifiedDiffEngine.kt`, `ClarificationCard.kt` (`ClarificationConflict`), `R03`, `R14`, `U21` | Preserve titleless Approval & draft-select Clarify visual grammar; embed `EditApprovalPreview` diff gate, `ClarificationConflict` 2-column resolver, restored notice, and `VisibleRequestCard` (`R14`) | — |
| **C-11** | 4 · Rich & Exports | **P1** | Markdown/code/table/gallery + text/MD/long-card share; omits GeckoView HTML/SVG live preview, Office/PDF exports, structured quote identity, multi-turn merge, MoA, suggestions | `MessageBrowser.kt`, `EmbeddedBrowser.kt`, `OfficeDocuments.kt`, `ReportExports.kt` (`U10`), `ManagedSave.kt` (`R22`), `MessageReply.kt` (`U04`), `ReferencePicker.kt` (`U06`), `MoaAndReactionViews.kt`, `PromptSuggestionChip.kt` (`U18`), `PhotoReader.kt` (`R09`), `ReplyCalendar.kt`, `R21` | Define unified DS slots (`HermesDocumentPreviewCard`, `HermesExportMenuSheet`, `HermesMoaStrip`, `HermesSuggestionChip`, `HermesReferenceBar`) preserving 100% of verified streaming/export/identity protocols | — |
| **C-12** | 5 · Floating Bubble | **P0** | Single overlay with typewriter, live action name, `2/3` cap, `5s/10s/18s` auto-standby edge tuck, inline voice/kbd, inline Approval/Clarify, drag-to-bottom dismiss, flat draft | `GuideBubble.kt`, `AssistOverlayWindow.kt` (`FLAG_NOT_FOCUSABLE`/`FLAG_SECURE`), `SessionReplyActivity.kt`, `SessionBubble.kt` (`BubbleTarget`, `BubbleDraftStore`), `SessionBubbleHost.kt` (`R05`, `R12`, `R26`) | Hybrid Native Preservation (`D-03` 已拍板): adopt `2/3` cap, zero-avatar/zero-`×`, drag-to-bottom dismiss, answer typewriter, and `5s/10s/18s` edge tuck on `GuideBubble` + sanitized status phase & cue chip; retain `SessionReplyActivity` (`FLAG_SECURE`) for IME/dictation/explicit Send, Approvals/Clarify, `BubbleDraftStore` isolation (`R12`), and lock/logout teardown (`R26`) | **D-03（已拍板）** |
| **C-13** | 5 · Device Labeling | **P0** | Global `stripDeviceSuffix()` removes `· 这台手机` across approvals, tool steps, clarify prompts, and exports; bubble shows zero device label | `ToolLocations.kt` (`ToolDevice.Phone`/`User`, `DeviceBadge`, `ToolLabels`), `R20`, `R27`, [`docs/mobile-interface.md`](../mobile-interface.md) Rule 6 | Delete global `stripDeviceSuffix()` (`D-01` 已拍板); render subtle outlined `DeviceBadge` chip ONLY on non-server device actions (`这台手机`/`你的电脑`/`用户设备`/`含手机操作`) in Approvals, Expanded Tool Steps, and Mixed Collapsed Summaries; keep passive Bubble text clean | **D-01（已拍板）** |
| **C-14** | 6 · Device & Assist | **P0** | Global `手机操控` & `共享信息` master switches on Settings Home (onboarding Step 3 switches removed per `D-06`); free-text multi-folder list | `GuideGrant.kt`, `ProfileSettingsAssistance.kt`, `PhoneAssistScreens.kt`, `MobileSharingPanel.kt`, `MobileActionChat.kt` (5-min window), `LocalMobileActionDevice.kt`, `CalendarAvailability.kt`, `PhoneFolder.kt` (SAF), `R04`, `R27`, `U17`, `U20` | Keep clean 3-row Settings Home entry architecture, remove standing bundled `共享信息` switch, **converge Setup Wizard to 2 steps (removing Step 3 permission switches completely)**, and route directly to per-Bot, per-task foreground authorization & SAF folder picker | **D-06（已拍板）** |
| **C-15** | 6 · Phone Prompt | **P0** | Global prompt state; `<location>` gated by synthetic `shareInfoOn` with `reuse_minutes`; omits `PromptBlocks`/`PromptLibrary` | `PhoneContextPrompt.kt`, `MobileReadingPreset.kt`, `ProfileSettingsPrompts.kt`, `ReadingPresetEditor.kt`, `PromptBlocksScreen.kt`, `PromptLibraryScreen.kt`, `LocationDial.kt`, [`AGENTS.md`](../../AGENTS.md) parity rule | Enforce `previewPhonePrompt()` + `ReadingPart` as sole source of truth per Bot; retain collapsible 5-part preset editor & live preview card; keep `PromptBlocks`, `PromptLibrary`, and real `LocationDial` | — |
| **C-16** | 7 · External Share | **P1** | Full-screen picker with instant single-tap row insert; no multi-batch queue, no PDF, no processed-copy warning, no membership re-check | `SharedContentDestination.kt`, `SharedContentInbox.kt` (`SharedContentLedger`, `acceptUnassigned`), `SharedContentBatch.kt`, `R08`, `R25` | Adopt visual preview strip, Private/Group tabs & search pill inside `SharedContentDestination.kt`, keeping RadioButton + explicit "加入草稿" confirm (`R25`), `PROCESSED_PHOTO_NOTICE` (`R08`), multi-batch/PDF/pre-login inbox, and live access re-checks | — |
| **C-17** | 8 · Onboarding & Auth | **P0** | 2-step Setup Wizard (converged per `D-06`) + simulated in-app OAuth sheet + 1-click Local sign-in; omits device-code OAuth, `FLAG_SECURE`, `LegacyDataClaimScreen`, `1.0.0` gating | `PhoneGatewaySheet.kt`, `PhoneAccountLogin.kt`, `NousLoginScreen.kt`, `HermesNativeAuth.kt`, `HermesLoginProtocol.kt`, `LegacyDataClaimScreen.kt`, `MainActivity.kt`, `R17`, `R28` | **2-step Setup Wizard (`D-06`)**: Step 1 hosts real `PhoneGatewaySheet` (`PhoneAccountLogin` + `FLAG_SECURE`) & `NousLoginScreen` (external browser/Custom Tabs OAuth + `LegacyDataClaimScreen` `R17`); Step 2 configures verified Default Bot & Appearance → direct `开始使用` (Step 3 removed); gate Layers 2–4 Walkthrough/Tips by `HermesFeatures` (`R10`/`R28`) | **D-06（已拍板）** |
| **C-18** | 9 · Absent Modules | **P1** | 13 production screens/subsystems are absent or heavily mocked (Kanban, Paused Cron `U09`, Routines Inbox, Action/Result Inbox `R14`, Push Relay `U16`, Prompt Blocks/Library, GeckoView Browser, Listening TTS Service, Home Widget, Project Bot Sharing `U12`, Goals `U11`, App Updates `R28`) | `KanbanBoardScreen.kt`, `ScheduledTasksScreen.kt`, `PausedCronActivation.kt`, `RoutinesInboxScreen.kt`, `ActionInboxView.kt`, `ResultInboxView.kt`, `PushRelayCoordinator.kt`, `BotCapabilitiesScreen.kt`, `PromptBlocksScreen.kt`, `PromptLibraryScreen.kt`, `EmbeddedBrowser.kt`, `MessageBrowser.kt`, `ListeningService.kt`, `WorkspaceWidgetProvider.kt`, `ProjectSharingSection.kt`, `GoalControlDialog.kt`, `AppUpdateSheet.kt` | Explicit Module-by-Module Design System Adoption Blueprint (§2 Domain 9) applying `HermesDesign` tokens, shapes, zero-scrollbar rails, and unified `HermesIcon` to every production screen | — |

---

## 2. Detailed Conflict Analysis & Engineering Resolutions

---

### Domain 1 · Navigation & Layout Architecture

#### C-01 · Root Information Architecture: Drawer-First Single-Pane Chat vs. 3-Tab `HomeNavigationBar` (`P0`)

- **(a) Visual & Interaction Baseline**
  - App launches directly into the active Chat (`route === 'chat'`). There is **no bottom navigation bar**.
  - The Left Drawer houses: Search pill, Private/Group/Projects tabs, Bot filter rail, Global entries (`定时任务`, `全部产物`, `已归档`), Unread badges (with drag-to-mark-read), and a sticky footer (`默认 Bot` selector + `设置` icon button).
  - Minimal mode (`HermesUsageMode.Minimal`) hides Groups, Projects, Global Schedules, and Right Drawer.
- **(b) Functional Completeness Baseline (Production)**
  - `MobileHome.kt`, `MobileNavigation.kt`, `AquaNavigation.kt` (`HomeNavigationBar`), `MessagesHeader.kt`, `HermesWorkspace.kt`, `MainActivity.kt`:
    - Root shell is a **3-tab floating bottom bar** (`HomeTab.Messages`, `HomeTab.Workbench`, `HomeTab.Settings`) rendered on an AGSL `GlassTrack` with 28-unit Canvas `NavigationGlyph`s, a draggable `UnreadBadge` on `Messages` (drag `52dp` to clear all visible unread counts), and `UpdateDot` on `Settings`.
    - `HomePage` supports full-screen routes (`Messages`, `Chat`, `Search`, `CreateBot`, `CreateGroup`, `Templates`, `Projects`, `History`, `Archived`), `HorizontalPager` between Private and Group feeds, in-place Project capsule expansion when tapping the active Private tab, and `UsageMode.Minimal` bypassing Messages directly to `HomePage.Chat`.
    - `R18` ([`docs/handoff.md`](../handoff.md)): "默认「窗光」主题，正文优先，左侧会话、右侧任务。保留减弱动效与文字状态。"
- **(c) Exact Conflict Analysis**
  - Adopting a drawer-first root wholesale removes the 3-tab `HomeNavigationBar`, global "clear all unread" badge gesture (`UnreadBadge(all = true)`), and direct 1-tap tab switching to `Workbench` (`Library` / `Schedule`). Conversely, keeping `HomeNavigationBar` as the only home mental model leaves users 1 tap away from Chat on launch and conflicts with the zero-bottom-chrome chat-first canvas.
- **(d) Concrete Recommended Engineering Resolution**
  1. **Chat-First Root with Full-Parity Left Drawer & Global Unread Affordance (`D-02` 已拍板)**:
     - Launch directly into active Chat (`HomePage.Chat`) on Compact viewports (`<600dp`, zero bottom navigation bar), with gesture-native Left Drawer (`SessionSidebar.kt`) absorbing `Messages` (Private/Group/Projects), `Global Workbench` (`产物` & `定时任务` special views or full-screen push via `HermesWorkspace.Library`/`Schedule`), `Archived`, and `Settings` footer button.
     - Preserve **`UnreadBadge` drag-52dp-to-clear** on BOTH individual rows AND a `"全部未读"` header pill inside the Left Drawer (`ConversationReads.mark`), preserve **`UpdateDot`** on the Left Drawer Settings footer icon (`AppUpdates.kt`), and preserve `SessionSidebar.kt` row swipe (`Archive` + conditional `Delete`, blocked on pinned/running/pending-approval/external-channel rows).
     - Keep `MobileNavigation.saver()` deep-link restoration for all `HomePage` destinations (`Search`, `Projects`, `CreateBot`, `CreateGroup`, `Templates`, `Archived`, `History`).
- **(e) Compose Adoption Impact**
  - [`HermesGestures.kt`](../../app/src/main/java/app/hermes/android/designsystem/HermesGestures.kt): Use `Modifier.hermesEdgeSwipeDrawer` + `Modifier.hermesUnreadDragToRead` (`HermesUnreadDragConfig`, `52.dp` threshold) with TalkBack `CustomAccessibilityAction`.
  - `MobileHome.kt`, `SessionSidebar.kt`, `MainActivity.kt`: Wire `UpdateDot` (Left Drawer Settings footer) and global `UnreadBadge` (Left Drawer header pill + per-row drag-to-clear) directly into the locked Chat-First Compact root shell (`D-02` 已拍板).

---

#### C-02 · Gesture-Only Right Drawer vs. Adaptive Multi-Pane `SplitWorkspaceLayout` (`P0`)

- **(a) Visual & Interaction Baseline**
  - Strictly single-pane mobile canvas (including responsive hardening for `360dp` narrow, landscape `<=450dp`, and Android split-screen).
  - Right Drawer has **NO topbar button** and **NO `×` close button**: opened only via left-swipe on chat feed or tapping an inline subagent summary row; closed by right-swipe, scrim tap, or Predictive Back.
- **(b) Functional Completeness Baseline (Production)**
  - `ChatSidePanel.kt`: Already implements a gesture-only right edge sheet (`openChatSidePanel`, `minOf(420.dp, maxWidth - 32.dp)`, `400dp/s` velocity fling, `100–230ms` settle, scrim tap, BackHandler, TalkBack `CustomAccessibilityAction("查看会话活动与产出")`, **zero `×` button**).
  - `SplitWorkspaceLayout.kt`, `TopBar.kt` (`shouldShowTopBarSplitButton`), `Wave2SplitAndChatContracts.kt` (`WindowWidthTier`: `COMPACT < 600dp`, `MEDIUM 600–840dp`, `EXPANDED >= 840dp`; `SplitSecondaryPane`: `KANBAN`, `SUBAGENT`, `CRON`, `ROUTINES_INBOX`, `LIBRARY`, `ANALYTICS`):
    - Enables persistent split-screen from `>= 360dp` via TopBar split button (`ic_panels_horizontal`/`ic_panels_vertical`): Compact stacks Secondary 40% top / Chat 60% bottom with automatic IME collapse to 44dp `SplitCollapsedSummaryBar`; Medium/Expanded renders side-by-side dual pane with `SplitDividerHandle` (`30%..64%`, double-tap reset `40%`, `minPaneWidth = 280dp`, `displayCutout` insets).
- **(c) Exact Conflict Analysis**
  - The mobile design baseline forbids a Right Drawer / Split toggle button in the mobile Chat TopBar to keep the 3-slot header (`Menu` | Centered Title | `NewChat` + `More`) balanced and clean. Removing `SplitWorkspaceLayout.kt`, however, destroys tablet/foldable dual-pane productivity AND hides 3 `SplitSecondaryPane` screens (`KANBAN`, `ROUTINES_INBOX`, `ANALYTICS` split view).
- **(d) Concrete Recommended Engineering Resolution**
  - **Window-Class-Aware Dual-Mechanism Architecture**:
    1. **`Compact (< 600dp)` (Standard Phones)**: Make gesture-only `ChatSidePanel.kt` the primary right-hand workspace. **Remove the Split icon button from the phone `TopBar`** (restoring the symmetric TopBar), and expose an optional "分屏查看" action inside `ChatOverflowMenu.kt` only if `canShowSplitMode(widthDp)` is true. Keep `openChatSidePanel` TalkBack action and subagent summary tap trigger so zero-button gesture entry stays 100% accessible.
    2. **`Medium / Expanded (>= 600dp)` (Tablets, Unfolded Foldables, DeX/Landscape Tablets)**: Automatically allow persistent side-by-side `SplitWorkspaceLayout.kt` (showing the TopBar split button ONLY at `>= 600dp`, `minPaneWidth = 280dp`, draggable divider `30%..64%`, `displayCutout` padding), styled with `HermesDesign` surface containers and a zero-scrollbar horizontal **Peek pill rail** for the 6 `SplitSecondaryPane` tabs instead of unlabelled 5dp dots alone.
    3. Keep `ScheduleNavigation.canLeavePane()` and `blockDismissWhileWriting` guards active in both `ChatSidePanel` and `SplitWorkspaceLayout` so unsaved cron/kanban edits are never silently discarded.
- **(e) Compose Adoption Impact**
  - `TopBar.kt`: Change `shouldShowTopBarSplitButton` default threshold from `360dp` to `SPLIT_COMPACT_BREAKPOINT_DP (600f)` on primary TopBar, moving Compact split toggle to `ChatOverflowMenu.kt`.
  - [`HermesDimens.kt`](../../app/src/main/java/app/hermes/android/designsystem/HermesDimens.kt) (`HermesWindowClass`): Align `Narrow360` / `Standard390` / `Large430` / `Landscape` / `SplitScreen` breakpoints with `SplitWorkspaceLayout.kt` (`600dp` Medium, `840dp` Expanded, `450dp` short-landscape).

---

#### C-03 · Right Drawer Overview & Context Breakdown vs. `ChatSidePanel` Bottom Switcher & `SessionChoiceBar` (`P1`)

- **(a) Visual & Interaction Baseline**
  - Right Drawer opens to an **Overview** screen with a 3-row card (`子代理`, `产物`, `定时任务`) and a live **Context Breakdown** card (`已用 %`, 4-color segmented bar, System/History/Tools/Files token counts, cache hit %, tok/s, `/compact` button). Tapping a row pushes a subview with a Back header.
- **(b) Functional Completeness Baseline (Production)**
  - `ChatSidePanel.kt`: Opens directly to the active pane (`SUBAGENT` / `LIBRARY` / `CRON`) with a bottom `HermesSegmentedControl` switcher (hidden when `pageOrder.size <= 1` per [`docs/mobile-interface.md`](../mobile-interface.md)).
  - [`docs/mobile-interface.md`](../mobile-interface.md) ("聊天与工作台"):
    - `会话任务` (`SUBAGENT`) must expose **in-progress & historical subagents** PLUS **`服务器队列` (`ServerQueueDialog.kt`, `U02`)** AND **`当前目标` (`GoalControls.kt` / `GoalControlDialog.kt`, `U11`)**, forbidding treating a task ID as a sub-session ID.
    - Context ring popup (`SessionChoiceBar.kt` `SessionMenu.Usage`) shows exact token counts, available categories, cache, speed, **`—` for unknown**, **`约` for estimates**, **no redundant percentage duplication**, and `/compact` via slash command.
- **(c) Exact Conflict Analysis**
  - The Overview hub omits `服务器队列` (`U02`) and `当前目标` (`U11`), and placeholder `0%` / `0 tok/s` numbers when telemetry is absent violate `mobile-interface.md`'s `—` / `约` truthfulness rule. Conversely, production's `ChatSidePanel` drops the scannable at-a-glance Overview hub and Context card.
- **(d) Concrete Recommended Engineering Resolution**
  1. Adopt the Right Drawer Overview screen (`活动与产出` + `上下文`) as the entry view of `ChatSidePanel.kt`, OR retain 1-tap bottom `HermesSegmentedControl` with an Overview pill (`概览 | 任务 | 产物 | 定时`).
  2. Inside the **会话任务 (`subagent`)** subview, add capability-gated (`R10`) entry rows at top for **`服务器队列`** (`ServerQueueDialog.kt`, `U02`, showing queued count badge) and **`当前目标`** (`GoalControlDialog.kt`, `U11`, showing active/paused status pill).
  3. Apply one shared formatter (`formatContextBreakdown`) to BOTH `SessionChoiceBar.kt` (`SessionMenu.Usage`) and Right Drawer's Context card: unknown metrics render `—` (never fake `0%`), estimates carry `约`, and percentages are not redundantly repeated.
- **(e) Compose Adoption Impact**
  - `ChatSidePanel.kt`, `SessionChoiceBar.kt`, `ContextBreakdown.kt`: Share `HermesContextCard` composable and `HermesSegmentedControl` styling from [`HermesComponents.kt`](../../app/src/main/java/app/hermes/android/designsystem/HermesComponents.kt).

---

### Domain 2 · Design System & Theme Tokens

#### C-04 · Theme Packs, Dark Base Variants, Typography/Density/Bubble Controls & `ThemePack.kt` Schema (`P1`)

- **(a) Visual & Interaction Baseline**
  - **Palettes**: `window` (窗光, default), `paper` (Hermes 暖纸), `forest` (森林随色 `#1f6a5c` light / `#85d6c3` dark), and `dynamic` (跟随壁纸).
  - **Dark Bases**: `Standard`, `PureBlack` (`#000000` OLED), `WarmBlack` (`#0d0b09`).
  - **Typography & Layout**: 5 font scales (`0.86 / 0.93 / 1.0 / 1.12 / 1.26`), **Font Family** (`SystemSans` vs `NotoSerif`), **Density** (`Compact`/`Standard`/`Roomy`), **Bubble Shape** (`Rounded`/`Square`/`Tail`), **Bot Reply Bubble** toggle (`botBubbleEnabled`).
  - **Exact Hex Drifts vs Legacy Production `IndigoColors.kt` & `Theme.kt`**:
    - Window Dark: `surfaceContainerLowest` `#0b0f1b` vs `#0B1020`; `surfaceContainerHighest` `#303952` vs `#303950`; `outline` `#8d96ad` vs `#929BB3`; `outlineVariant` `rgba(229,234,250,0.12)` vs `#394259`; `tertiary` `#ffb694` vs `#FFC68C`; `tertiaryContainer` `#6c2d12` vs `#73371C`; `onTertiaryContainer` `#ffdbcb` vs `#FFE4BE`.
    - Paper Light: `surfaceContainerLowest` `#fffdf9` vs `#FFFFFF`; `outline` `#82796e` vs `#7E766B`.
    - Paper Dark: `surfaceContainerLowest` `#0e0c0a` vs `#0F0D0B`; `onSurfaceVariant` `#beb6aa` vs `#AFA89E`; `onPrimary` `#4e1c07` vs `#4A1806`; `secondaryContainer` `#3d3129` vs `#4A392E`.
- **(b) Functional Completeness Baseline (Production)**
  - `AppearancePreferences.kt`: `HermesColorSource` has only 3 entries (`INDIGO` "窗光", `WARM_PAPER` "Hermes 暖纸", `DYNAMIC` "跟随壁纸" using real Android 12+ `dynamicLightColorScheme`/`dynamicDarkColorScheme`). No `Forest` static pack, no `DarkBase`, no `FontFamily`, no `Density`, no `BubbleShape`, no `botBubble`.
  - `Theme.kt`: Implements pure-Kotlin WCAG 2.1 `relativeLuminance()`, `contrastRatio()`, `ensureMinimumContrast(>= 4.5)`, and `harmonizeSemanticColors()` (clamping semantic status colors to WCAG AA against Dynamic Color surfaces).
  - `ThemePack.kt`: Exports/imports declarative `.zip` theme archives (`theme.json` + `wallpaper.jpg`, SHA-256 verified, `MAX_WALL_IMAGE = 6 MiB`), parsed by `StrictJsonReader` with an **exact key whitelist** (`themeKeys` + `readingKeys`, `version == 1`). Unknown fields throw an exception.
  - `R18`: Default 「窗光」 theme, preserve reduced motion and explicit text status alongside color.
- **(c) Exact Conflict Analysis**
  1. On Android 14+, `Dynamic` MUST call `dynamicLightColorScheme(context)` / `dynamicDarkColorScheme(context)`, so `Forest` must be a **4th explicit static `HermesThemePack.Forest`**.
  2. Adding `Forest`, `HermesDarkBase`, `fontFamily`, `density`, `bubbleShape`, and `botBubble` to `HermesAppearanceConfig` conflicts with legacy `ThemePack.kt`'s fixed old-format `StrictJsonReader` schema (`version == 1`).
  3. Switching to OLED `PureBlack` (`#000000`) or translucent `rgba(229,234,250,0.12)` `outlineVariant` must still pass WCAG AA contrast for all semantic badges and text (`harmonizeSemanticColors`).
- **(d) Concrete Recommended Engineering Resolution**
  1. **Canonical 4-Pack System**: In `HermesThemePack`, ship all 4 packs: `Window` (窗光, default per `R18`), `Paper` (Hermes 暖纸), `Forest` (森林 — `#1f6a5c` / `#85d6c3` palette), and `Dynamic` (跟随壁纸 — real Android `dynamicLightColorScheme`/`dynamicDarkColorScheme`, falling back cleanly if unavailable).
  2. **Token Harmonization**: Adopt [`hermes-tokens.json`](./hermes-tokens.json) as the canonical palette values in [`HermesColors.kt`](../../app/src/main/java/app/hermes/android/designsystem/HermesColors.kt), replacing `IndigoColors.kt` & `WarmPaper*ColorScheme` in `Theme.kt` after verifying every foreground/container pair passes `contrastRatio >= 4.5` via JVM unit tests (`harmonizeSemanticColors()` stays mandatory for `Dynamic` and `PureBlack`/`WarmBlack`).
  3. **Brand-New Single `HermesThemePackSpec` Format (`D-05` 已拍板 — Zero Legacy Dual-Format Compat)**: Completely replace the legacy `ThemePack.kt` archive schema with the single brand-new design-system format **`HermesThemePackSpec`** (`FORMAT_ID = "hermes-compose-theme-pack"`, `SPEC_VERSION = 1` in [`HermesTheme.kt`](../../app/src/main/java/app/hermes/android/designsystem/HermesTheme.kt), covering `themePack`, `themeMode`, `darkBase`, `fontFamilyMode`, `readingSize`, `density`, `bubbleShapeStyle`, `botBubbleEnabled`, `wallpaperKind`, `wallpaperAreas`, wallpaper dim/blur/opacity/zoom/focus, `wallpaperSha256`, and `reduceMotion`). **Do NOT ship a legacy dual-version compatibility layer or decoder shim.** Keep `StrictJsonReader`, SHA-256 photo digest verification, and the `6 MiB` wall-image cap intact; importing an obsolete or unknown theme pack is cleanly rejected via `HermesThemePackSpec.validateFormat()` with plain-Chinese notice `UNSUPPORTED_FORMAT_MESSAGE` (`"不支持该旧版或未知主题包格式，请使用新版 Hermes 主题包。"`).
- **(e) Compose Adoption Impact**
  - [`HermesColors.kt`](../../app/src/main/java/app/hermes/android/designsystem/HermesColors.kt), [`HermesTheme.kt`](../../app/src/main/java/app/hermes/android/designsystem/HermesTheme.kt), [`HermesDimens.kt`](../../app/src/main/java/app/hermes/android/designsystem/HermesDimens.kt), [`HermesTypography.kt`](../../app/src/main/java/app/hermes/android/designsystem/HermesTypography.kt): Expose `HermesThemePack` (4 values), `HermesDarkBase` (3 values), `HermesFontFamilyMode`, `HermesDensity`, `HermesBubbleShapeStyle`, `HermesThemePackSpec`, and WCAG contrast helpers.
  - `AppearancePreferences.kt`, `ThemePack.kt`, `ProfileSettingsAppearance.kt`: Extend persistence keys (`KEY_DARK_BASE`, etc.) and replace legacy `ThemePack.kt` `decodeAppearance()`/`writeThemePack()` outright with the single new `HermesThemePackSpec` schema (strict `validateFormat()` + plain-Chinese `UNSUPPORTED_FORMAT_MESSAGE` rejection for obsolete imports, zero legacy fallback).

---

#### C-05 · Zero-Scrollbar Peek Rails vs. Production `WallpaperEditor`, `FoldedHeader` & AGSL `GlassTrack` (`P2`)

- **(a) Visual & Interaction Baseline**
  - Global zero visible scrollbars with edge-peek affordance on horizontal rails; flat tonal M3 TopAppBar; simplified wallpaper options (`plain`/`mist`/`photo` + 4 area toggles + `dim` slider).
- **(b) Functional Completeness Baseline (Production)**
  - `ReadingWallpaper.kt` & `WallpaperEditor.kt`: Real Android Photo Picker import, metadata-stripped local copy keyed by SHA-256, 2-pass worker-thread box blur (`blur 0..4`), `opacity 3..20`, `dim 0..100`, pinch/pan crop (`zoom 100..250`, `left/top 0..100`), and 24-hour orphan pruning (`ProfileSettingsAppearance.kt`).
  - `FoldMotion.kt` (`foldedHeader`) & `GlassTrack.kt` / `AquaNavigation.kt` (`glassSurface`): Delaunay/Kandinsky translucent geometric topbar facets and Android 14 AGSL edge-refraction capsules ([`docs/mobile-interface.md`](../mobile-interface.md) "折面与切换").
- **(c) Exact Conflict Analysis**
  - Replacing `WallpaperEditor.kt` with a simplified gradient placeholder would drop real user photo wallpapers, blur, opacity, and crop. Meanwhile, heavy uncalibrated header geometry or visible scrollbars clash with the clean typography-first layout.
- **(d) Concrete Recommended Engineering Resolution**
  1. **Zero-Scrollbar Peek Rails Everywhere**: Enforce zero visible scrollbars on all Compose `LazyRow`/`LazyColumn`/horizontal scrolls (do not attach scrollbar decorators; use edge padding + item peek + subtle fade edges matching `ReadingEdges.kt`).
  2. **Preserve Full `WallpaperEditor.kt` Pipeline**: Keep sticky `AppearanceChatPreview` and 4-area chip toggles on `ProfileSettingsAppearance.kt`, with "背景壁纸 →" opening `WallpaperEditor.kt` (real photo, blur, opacity, dim, zoom/pan crop, SHA-256).
  3. **Harmonize `FoldedHeader`, `GlassTrack` & `UsageMode.Minimal` Copy (`D-04` 已拍板)**: Standardize `UsageMode.Minimal` Chinese copy to **`"极简"`** (matching shipped 1.0.8 `MobileNavigation.kt`, replacing `"精简"`). Retain `foldedHeader` as a subtle, theme-token-driven low-alpha accent (`<= 10%` alpha) that automatically flattens to a static tonal surface with zero motion whenever `LocalHermesReducedMotion.current == true` or `UsageMode.Minimal` is active (`ReadingStyle.kt` `forMode(minimal)`).
- **(e) Compose Adoption Impact**
  - [`HermesComponents.kt`](../../app/src/main/java/app/hermes/android/designsystem/HermesComponents.kt) & [`HermesMotionTokens.kt`](../../app/src/main/java/app/hermes/android/designsystem/HermesMotionTokens.kt): Standardize `HermesPeekHorizontalRow` (zero scrollbar + edge fade) and honor `LocalHermesReducedMotion` in `FoldMotion.kt` and `GlassTrack.kt`.

---

### Domain 3 · Icons & Assets

#### C-06 · Three-Way Icon Registry Fragmentation (`64-icon core` vs. `AppIcons.kt` vs. `res/drawable/ic_*.xml`) (`P1`)

- **(a) Visual & Interaction Baseline**
  - Unified **64-icon** core registry on `24×24` viewBox, `1.7–1.85` round-cap strokes, matching **59 unique repo `ic_*.xml` drawables** + **5 supplemental icons**:
    1. `starFill` (filled star — shares `ic_star.xml` outline pathData, filled solid)
    2. `kbd` (keyboard toggle inside Floating Bubble)
    3. `pause` (pause TTS / task)
    4. `lock` (read-only composer & HTTPS OAuth indicator)
    5. `eye` (password visibility toggle in Login)
- **(b) Functional Completeness Baseline (Production)**
  - `app/src/main/res/drawable/ic_*.xml`: **74 VectorDrawable XML files** pre-exist in production.
  - `AppIcons.kt`: Defines **55 `AppIconName` enum entries** mapping to **52 unique `ic_*.xml`** (`NewChat`/`Attach`/`Add` → `ic_add`; `Attachment`/`Doc` → `ic_attach_document`), leaving **22 drawables bypassed** via raw `R.drawable.ic_*` calls across Settings/Chat/Browser screens.
  - **15 production `ic_*.xml` drawables are outside the 64-icon core set**:
    `ic_account.xml`, `ic_brain.xml`, `ic_columns.xml` (Kanban), `ic_fullscreen.xml` (GeckoView preview/browser), `ic_hermes_foreground.xml` (brand emblem), `ic_inbox.xml` (ActionInbox/RoutinesInbox), `ic_listening.xml` (ListeningService TTS queue), `ic_panels_vertical.xml` (SplitV), `ic_phone_assist_page.xml` (PhoneAssist), `ic_reply_copied.xml` (copied state), `ic_review.xml` (IndependentReview), `ic_source.xml` (HTML/SVG source toggle), `ic_steering_wheel.xml` (Steer/Interject), `ic_translate.xml` (PageTask translate), `ic_unstar.xml` (unfavorite).
  - `ActionGlyph.kt`: Adds non-blocking micro-kinetic icon feedback (copy paper shift, speaker wave expansion, branch split, rewrite nib pullback, attach `+ → ×`, split-panel spread) per [`docs/mobile-interface.md`](../mobile-interface.md).
- **(c) Exact Conflict Analysis**
  - Restricting Compose to only the 64 core icons would break 15 real production screens (Kanban, Routines/Action Inbox, GeckoView fullscreen/source toggle, Listening queue, Steer button, PhoneAssist, Translate). Conversely, keeping both `AppIcons.kt` and `HermesIconRegistry.kt` violates [`AGENTS.md`](../../AGENTS.md) ("替换实现时迁移全部调用方并移除旧实现").
- **(d) Concrete Recommended Engineering Resolution**
  1. Ship the **5 supplemental 24dp VectorDrawables** (`ic_star_fill.xml`, `ic_keyboard.xml`, `ic_pause.xml`, `ic_lock.xml`, `ic_eye.xml`) alongside the existing 74 drawables (total **79 drawables**).
  2. Include all 64 core icons PLUS all 15 production-only `ic_*.xml` files in [`HermesIconRegistry.kt`](../../app/src/main/java/app/hermes/android/designsystem/HermesIconRegistry.kt) so every screen uses ONE typed icon API (`HermesIconGlyph`).
  3. In Phase B, migrate all `AppIcons.kt` (`AppIconName`/`AppIcon`) and raw `R.drawable.ic_*` callers to `HermesIconGlyph` and remove `AppIcons.kt`, while retaining `ActionGlyph.kt` kinetic wrappers (gated by `LocalHermesReducedMotion`) and `LauncherArtwork.kt` (`ic_hermes_foreground`).
- **(e) Compose Adoption Impact**
  - [`HermesIconRegistry.kt`](../../app/src/main/java/app/hermes/android/designsystem/HermesIconRegistry.kt): Unified 79-icon typed enum covering 64 core + 15 production drawables (0 raw `R.drawable.ic_*` in migrated UI screens).
  - [`app/src/main/res/drawable/`](../../app/src/main/res/drawable/): Landed 5 supplemental 24dp Android VectorDrawables (`ic_star_fill.xml`, `ic_keyboard.xml`, `ic_pause.xml`, `ic_lock.xml`, `ic_eye.xml`).

---

### Domain 4 · Chat, Composer, Rewrite, Queue, Prompts & Rich Exports

#### C-07 · Inline Rewrite vs. Draft-Diff Safety, Crash Recovery, Group Rewrite & Targeted Replacement (`P0`)

- **(a) Visual & Interaction Baseline**
  - Clicking Edit on a user message hides subsequent turns, replaces the bottom composer with an inline rewrite input + attachment remove pills, and confirms via dialog ("回退并重新发送？") before splicing and streaming.
- **(b) Functional Completeness Baseline (Production)**
  - `InlineRewrite.kt`: Isolates the edit `TextFieldState` from the session's active draft/queue/attachments/references; shows `originalReply` ("原消息引用"); shows live error/staleness banners (`正在核对` / `会话已更新` / `未能发送，修改已保留`); supports **both** Private rewind AND Group edit (`LocalGroupRewrite` / `roomEvent`).
  - `DraftReplacement.kt` (`R01`): Before restoring an edited or undone message into the main composer, compares existing text, files, `ReferenceSelection`, and `DraftReply`; requires explicit user confirmation whenever any existing draft content would be overwritten, and re-validates if the draft changed while the dialog was open.
  - `ChatParameterStrip.kt` (`PendingRewindRecoveryBanner`): Recovers interrupted/crashed rewinds ("恢复草稿 / 仅带回文字 / 核对进度 / 关闭").
  - `TargetedReplacement.kt` & `ReplacementPanel.kt` (`U15`): Allows replacing a specific running turn with plain text via `prompt.submit(interrupt_admission_id=...)` with separate `old` and `next` receipt tracking (`ReplacementStatus`), never auto-stopping on unknown state.
- **(c) Exact Conflict Analysis**
  - A simplified rewrite flow omits `R01` draft-replacement comparison, crash recovery banners, Group message edit, and `U15` targeted replacement of running turns.
- **(d) Concrete Recommended Engineering Resolution**
  1. Style `InlineRewriteComposer` (`InlineRewrite.kt`) using the inline rewrite surface (`surfaceContainerHigh`, `24dp` radius, leading `Close`, trailing `Send`, attachment strip, and focused transcript truncation cue).
  2. Preserve 100% of `DraftReplacement.kt` (`R01`), `PendingRewindRecoveryBanner`, `LocalGroupRewrite`, and `ReplacementPanel` (`U15`), rendering their confirmation dialogs and recovery strips with `HermesDialog` and `HermesStateBanner` tokens.
- **(e) Compose Adoption Impact**
  - [`HermesComponents.kt`](../../app/src/main/java/app/hermes/android/designsystem/HermesComponents.kt): Reuse `HermesStateBanner` and inline rewrite tokens for `PendingRewindRecoveryBanner` and `ReplacementPanel`.

---

#### C-08 · Running Composer Controls, Photo Interject (`R13`/`U05`) & Selective Side Attachments (`U14`) (`P0`)

- **(a) Visual & Interaction Baseline**
  - While running, displays a single Stop FAB when `!hasDraftContent`, and `Stop + Send` when `hasDraftContent`. Selecting images while running opens a 2-button choice sheet (`[排队]` / `[本轮插话]`).
- **(b) Functional Completeness Baseline (Production)**
  - `ChatComposer.kt`, `ComposerQueueControls.kt` (`steerPrompt`):
    - Supports full `ComposerAction` state machine (`Send`, `Stop`, `Interject`, `Queue`, `ImageChoice`, `AttachmentsQueue`, `Clear` for paused queues with confirmation dialog, `Mic`), plus `separateStop` button when running with draft/side command.
    - `steerPrompt` (`R05`, `R16`) persists `SteeringPrompt` on disk **before** calling `session.steer` RPC so a dropped connection/crash becomes a recoverable `待核对` item rather than silently double-sending.
  - `ImageSteerDialog.kt` (`R13`, `U05`, `R08`): Displays recipient Bot (`发给 ...`), caption preview, **every filename + `PROCESSED_PHOTO_NOTICE`**, checks `request.sameDraft(session)` + `features.mediaInput`, explains `vision_analyze` requirement, and **disables `本轮插话` without auto-falling-back to next turn** if the running turn finishes or switches while the dialog is open.
  - `SideAttachmentDialog.kt` & `SideAttachmentPanel` (`U14`): Selective per-item attachment checkbox picker for `/bg`, `/btw`, `/review`, `/refine` enforcing media/Office capability rules ([`docs/mobile-upstream-verification.md`](../mobile-upstream-verification.md)), keeping unchecked attachments safely in draft, and persisting `sideReceiptKey` for unconfirmed command receipts.
- **(c) Exact Conflict Analysis**
  - A minimal 2-button image choice modal skips recipient verification, processed-copy notice (`R08`), per-file listing, capability gating, turn-ended staleness protection (`U05`/`R13`), and `U14` selective attachment dispatch for `/bg`/`/btw`/`/review`/`/refine`.
- **(d) Concrete Recommended Engineering Resolution**
  1. Preserve the clean composer right-slot choreography (single Stop when empty, Stop + Send/Steer/Queue when draft exists, Clear icon when paused queue is clearable).
  2. Restyle `ImageSteerDialog.kt` as an M3 Bottom Sheet / Dialog that **retains every `R08`/`R13`/`U05` guard** (recipient header, per-file chips with "处理副本" tags, `vision_analyze` explanation, live `sameDraft && canSteer` gating).
  3. Restyle `SideAttachmentDialog.kt` (`U14`) as an M3 Bottom Sheet with checkbox rows triggered when attachments accompany `/bg`/`/btw`/`/review`/`/refine` or via the "选择附件" action pill.
- **(e) Compose Adoption Impact**
  - `ChatComposer.kt`, `ImageSteerDialog.kt`, `SideAttachmentDialog.kt`: Align container shapes, spacing, and button choreography with [`HermesComponents.kt`](../../app/src/main/java/app/hermes/android/designsystem/HermesComponents.kt) without shifting IME focus.

---

#### C-09 · Local Client Queue vs. Dual Local + Server Queue Authority (`U02`, `R02`, `R06`) (`P0`)

- **(a) Visual & Interaction Baseline**
  - Renders client-side queue cards above composer (peek collapse at `>3` items, tap detail sheet to edit/reorder/return-to-composer/delete, `继续`/`插话` pills). Zero UI for server-held queues or server-side pending input edits.
- **(b) Functional Completeness Baseline (Production)**
  - `ServerQueue.kt` & `ServerQueueDialog.kt` (`U02`): Reads authoritative `pending` rows from `NativeAttachment.serverQueue()` (`SessionAuthority` contract), supports capability-gated **`prompt.replace_queued`** (edit & move to tail with persisted `ServerQueueEdit` + `PromptActionReceipt` before network write) and **`prompt.steer_queued`** (convert queued row to steer pinned to exact `execution_generation`), and degrades cleanly to read-only on older servers (`R10`).
  - `ChatComposer.kt`: Renders `ServerQueueHeldBanner` when the server holds the queue (`serverQueueHeld`), suppressing local queue auto-dispatch until explicitly resumed; `R02` (revoked Bot) & `R06` (offline) pause only the affected Bot's queue while preserving content.
- **(c) Exact Conflict Analysis**
  - Treating the client-side queue as the sole queue representation completely drops `U02` (cross-client server queue editing/steering) and `ServerQueueHeldBanner` visibility.
- **(d) Concrete Recommended Engineering Resolution**
  1. Keep the local `QueueStack` card deck (`QueueCards.kt` + `QueueCardDrag.kt`) above the composer.
  2. When `serverQueueHeld == true`, render `ServerQueueHeldBanner` using `HermesStateBanner` (`Warn` tone, `恢复服务器队列` CTA) in the composer top slot.
  3. Expose **`服务器队列`** (`ServerQueueDialog.kt` restyled as an M3 Bottom Sheet / Right Drawer subview inside "会话任务") with exact `ServerQueueEdit` & `PromptActionReceipt` durability (`U02`).
- **(e) Compose Adoption Impact**
  - `QueueCards.kt`, `ServerQueueDialog.kt`: Adopt `HermesStateBanner` and design system card tokens from [`HermesComponents.kt`](../../app/src/main/java/app/hermes/android/designsystem/HermesComponents.kt).

---

#### C-10 · PromptDock Visuals vs. Diff Preview Gate, Clarification Conflict Merge & Read Sync (`P1`)

- **(a) Visual & Interaction Baseline**
  - Titleless Approval card (command block, summary, category, countdown, Deny / Allow Once / Allow Session) + Clarification card (`问题 X/Y`, option pills, "输入其他回答", Skip / Prev / Next / Confirm) + multi-request switcher (`请求 X/Y · 切换`).
- **(b) Functional Completeness Baseline (Production)**
  - `ChatPromptDock.kt`, `UiBlocks.kt` (`ApprovalCard`), `EditApprovalPreview.kt`, `UnifiedDiffEngine.kt`, `ClarificationCard.kt`:
    1. **Inline Unified Diff & Safety Gate**: When `part.edit != null`, `ApprovalCard` renders `EditApprovalPreview` and **blocks approval** (`editBlocked = part.editUnavailable || !preview.safeToApprove`) if the diff cannot be safely displayed.
    2. **Clarification Conflict Resolution (`ClarificationConflict`)**: When a synced/stored answer differs from a local draft, shows a side-by-side 2-column compare card (`使用已存` vs `保留草稿`) and blocks submission until resolved.
    3. **Restored-After-Restart Banner (`PromptTiming`)**: Displays `"服务已恢复，回答将作为下一条消息排队"` ([`docs/compatibility.md`](../compatibility.md)) plus server-authoritative expiry countdown (keeps counting while away).
    4. **Per-Question Skip & Visibility Read Sync**: Supports `跳过本题` / `撤销跳过` in multi-question `HorizontalPager`, partial-save count (`已保存 X 题，待提交 Y 题`), and wraps cards in `VisibleRequestCard` so `R14` only marks a request read once actually rendered on screen.
    5. **Resolved Collapse**: Resolved approvals collapse in-place to a centered thin divider line (`formatResolvedApprovalDividerText`, no toast spam).
- **(c) Exact Conflict Analysis**
  - The baseline dock omits the diff safety gate (`EditApprovalPreview`), `ClarificationConflict` merge UI, restored-question queue notice, per-question skip, and `VisibleRequestCard` (`R14`).
- **(d) Concrete Recommended Engineering Resolution**
  - Keep the titleless Approval card & draft-select Clarification card surface/typography/button hierarchy in `ChatPromptDock.kt`, and embed the 4 production capabilities cleanly:
    1. Conditional `EditApprovalPreview` monospace diff block inside Approval card body (preserving `editBlocked` guard);
    2. `ClarificationConflict` side-by-side M3 tonal cards inside `ClarificationCard` pager page;
    3. `PromptTiming` metadata row showing both `restored` notice and server-authoritative countdown (`tabular()`);
    4. `VisibleRequestCard` wrapper (`R14`) + resolved thin divider collapse (`R03`).
- **(e) Compose Adoption Impact**
  - `ChatPromptDock.kt`, `ClarificationCard.kt`, `EditApprovalPreview.kt`: Adopt `HermesDesign` surface containers, `tabular()` countdown styling, and `HermesRadii.segmentedOuter`.

---

#### C-11 · Rich Previews, Office/Report Exports, Quote Identity (`U04`), Multi-Turn Merge (`U06`), MoA & Suggestions (`U18`) (`P1`)

- **(a) Visual & Interaction Baseline**
  - Implements Markdown, bounded foldable code block, sticky-col-1 wide table, image grid + gallery modal, `/btw` isolated cards, 6-emoji reactions, anchored branching, text/Markdown/long-card share modal, and basic `msgId`-based quote jump.
  - **Absent or simplified**: No live HTML/SVG GeckoView preview, no Word/Excel/PPT/PDF export, no verified `ManagedSave` download flow, no `row_id`/`historyEpoch` quote verification, no cross-session reference picker (`U06`), no MoA progress bar, no passive next-turn suggestion chip (`U18`), no LaTeX/Mermaid/ICS cards, no long-image scroll-position memory (`R09`).
- **(b) Functional Completeness Baseline (Production)**
  - **Inline HTML/SVG Live Preview (`MessageBrowser.kt`, `EmbeddedBrowser.kt`, [`docs/local-gateway.md`](../local-gateway.md))**: Sandboxed offline GeckoView (`BrowserTab`), `PendingDocument` waiting dots while streaming, auto-play once when latest reply is visible, auto-pause on typing/off-screen/background, static bitmap cover for history, play/pause + source code + save + fullscreen landscape rail.
  - **Exports & Managed File Save (`R22`, `U10`, `OfficeDocuments.kt`, `ReportExports.kt`, `ReportExportPreview.kt`, `ManagedSave.kt`, `TranscriptExportActions.kt`, `HistoryFileProof.kt`)**:
    - On-device reply export to `.docx` / `.pptx` / `.xlsx` (`OfficeDocuments.kt` / `phone_office`);
    - Server Workbench Markdown report preflight (`GET /api/fs/export-report/preflight`) & verified export to Markdown/Word/PDF (`POST /api/fs/export-report`, 8 MiB MD cap, SHA-256 `PublishedReport` verification);
    - Streaming managed download (32 KiB chunks, 32 MiB staging margin, no 256 MiB cap, "保存到下载" read-back verification vs "分块另存" SAF).
  - **Structured Quote Jump (`U04`, `MessageReply.kt`, `HermesWorkspace.kt` `TimelineLocation`)**: Binds `row_id` + `message_id` + `historyEpoch` + `grantRevision` so duplicate texts never jump to the wrong row; legacy servers require explicit `"文字引用"`.
  - **Multi-Segment Recovery & References (`U06`, `ReferencePicker.kt`, `ReferenceAccess.kt`, `SessionReferences.kt`, `CompleteHistory.kt`, `ProfileHistory.kt`)**: Merges/recovers multi-segment history under same connection/account/Bot with per-segment validation and failed-item isolation, plus `ReferenceDraftBar`.
  - **MoA Progress & Next-Turn Suggestion (`MoaAndReactionViews.kt`, `PromptSuggestionChip.kt` `U18`)**: `MoaProgressStrip` ("多模型参考中 (done/total)") and passive `PromptSuggestionChip` ("建议 · ... / 隐藏") shown only when draft/attachments/prompts are completely empty (`U18`).
  - **Long-Image Reader (`R09`, `PhotoReader.kt`, `PhotoReading.kt`)** + **ICS Calendar Cards (`ReplyCalendar.kt`)** + **LaTeX (`LatexMathRenderer.kt`)** + **Mermaid (`MermaidDiagramRenderer.kt`)**.
- **(c) Exact Conflict Analysis**
  - Implementing only a subset message renderer would drop core Hermes 1.0.8 differentiators (`R09`, `R21`, `R22`, `U04`, `U06`, `U10`, `U18`, GeckoView interactive artifacts).
- **(d) Concrete Recommended Engineering Resolution**
  - Adopt the unified visual grammar (card radii `16dp`/`20dp`, `surfaceContainerLow` fill, `outlineVariant` 1dp stroke, bottom-aligned share bar `R21`, zero-scrollbar horizontal strips) as the shared presentation layer for ALL production rich blocks and sheets:
    - `DocumentPreview` (`MessageBrowser.kt`) adopts `HermesDesign` card border, `HermesIcon` controls (`Play`/`Stop`/`Source`/`Download`/`Fullscreen`/`Close`), and `LocalHermesReducedMotion` auto-play suppression;
    - Long-press / double-tap message export sheet (`TranscriptExportActions.kt` + `OfficeDocuments.kt`) uses M3 Bottom Sheet action rows;
    - `PromptSuggestionChip`, `MoaProgressStrip`, `ReferenceDraftBar`, and `ReplyCalendar` card adopt `HermesDesign` tonal card tokens;
    - Keep `TimelineLocation` (`U04`), `HistoryFileProof` (`R22`), `ReferenceAccess` (`U06`), and `PhotoReading` (`R09`) logic completely untouched.
- **(e) Compose Adoption Impact**
  - `MessageBrowser.kt`, `AssistantTableView.kt`, `AssistantCodeFence.kt`, `MoaAndReactionViews.kt`, `PromptSuggestionChip.kt`: Adopt `HermesBoundedCodeBlock`, `HermesWideTableContainer`, and `HermesDesign` tokens.

---

### Domain 5 · Floating Bubble (`SessionBubble`)

#### C-12 · All-In-One Floating Bubble vs. Production Two-Surface Security Architecture (`P0`)

- **(a) Visual & Interaction Baseline**
  - **Minimal Overlay**: Zero avatar, zero bot name, zero `×` button (drag to bottom magnetic dismiss zone instead).
  - **Strict `2/3` Bounds**: Monotonic width curve capped at `min(264dp, floor(hostW * 2/3))` and height `<= 2/3` viewport.
  - **States**: `standby` (18dp left/right edge-tucked pill) → `thinking` (3 dots) → `working` (live action name, zero `"已完成 N 步"`) → `streaming` (char-by-char typewriter) → `reading` (adaptive auto-standby countdown: `5s` `<=30` chars / `10s` `<=120` chars / `18s` `>120` chars, dims in final `1.5s`, scroll extends `+10s` up to `30s`) → `actions` (Keyboard icon + hold-to-speak Mic) → `keyboard` (inline input + Send inside overlay) → `approval` / `clarify` (inline Allow/Deny/Options directly inside the overlay).
- **(b) Functional Completeness Baseline (Production)**
  - `GuideBubble.kt` + `AssistOverlayWindow.kt`:
    - Overlay uses `TYPE_APPLICATION_OVERLAY` / `TYPE_ACCESSIBILITY_OVERLAY` with **`FLAG_NOT_FOCUSABLE | FLAG_NOT_TOUCH_MODAL | FLAG_SECURE`** and `filterTouchesWhenObscured = true` — explicitly prohibiting passive screen reading or stealing IME focus from the underlying app.
    - `SessionBubble.kt` (`bubbleAnswer()`): Displays **only actual answer text** (neither the prompt, processing log, private reasoning nor tool outputs belong here).
  - `SessionReplyActivity.kt`:
    - Tapping `GuideBubble` launches a transparent foreground `ComponentActivity` with `FLAG_SECURE` and one-time `PHONE_ASSIST_TOKEN`.
    - Contains: conversation title (tap to return to `MainActivity`), `×` close-bubble button, scrollable `SelectionContainer` answer, **`BubbleRecovery`** (`"上次发送结果待核对，请先查看原会话"` / `恢复到输入框` / `丢弃`), **`GuideField`** active dictation + text input, explicit Send button (`发送`/`插话`/`排队`/`发送全文` for `>4096` chars — **user must tap Send; voice never auto-submits** per `R26`).
  - `SessionBubble.kt` (`BubbleTarget`, `BubbleDraftStore`) & `SessionBubbleHost.kt` (`R05`, `R12`, `R26`):
    - `BubbleTarget` pins to one exact private session (never "current chat");
    - `BubbleDraftStore` isolates drafts per `(account, Bot, session)` with compare-and-swap revision + crash `sending=true` checkpoint (`R12`, `R05`);
    - `SessionBubbleHost` watches `ACTION_SCREEN_OFF`, `KeyguardManager.isDeviceLocked`, `authGeneration`, and session validity — immediately tearing down the bubble on lock screen, logout, or session revocation (`R26`); closing the bubble never stops running turns.
- **(c) Exact Conflict Analysis**
  1. **Android Windowing & Security Constraint**: An Android `WindowManager` overlay with `FLAG_NOT_FOCUSABLE` cannot accept IME text input without toggling focusability (which breaks host-app touch/back semantics and risks focus hijacking). Executing **Approval / Clarify** inside an overlay window opens tapjacking risks and bypasses `SessionReplyActivity`'s foreground verification.
  2. **Data Integrity Constraint (`R05`/`R12`/`R26`)**: A flat draft string and hold-to-speak immediate submit violate `R12` (account/Bot/session draft isolation + recovery UI) and `R26` (active dictation MUST require explicit Send confirmation).
  3. **UX Gap in Legacy Implementation**: Legacy `GuideBubble.kt` uses hardcoded RGB colors, lacks `2/3` viewport scaling, lacks edge-tuck standby (`5s/10s/18s`), lacks drag-to-bottom dismiss, and lacks smooth char-by-char reveal.
- **(d) Concrete Recommended Engineering Resolution (Hybrid Native Preservation)**
  1. **Upgrade `GuideBubble.kt` + `AssistOverlayWindow.kt` to the Visual & Spatial Spec**:
     - Bind overlay background/ink/tint/stroke directly to `HermesDesign` active theme pack tokens (`surfaceContainerLow`, `onSurface`, `primary`, `outlineVariant`) instead of hardcoded RGBs.
     - Enforce `<= 2/3` screen width/height bounds, zero avatar, zero bot name, zero `×` on the floating overlay, and add the **drag-to-bottom magnetic Dismiss Zone** (`AssistOverlayWindow` + TalkBack `"关闭气泡"` custom action).
     - Add smooth char-by-char reveal for `bubbleAnswer()` AND adaptive **auto-standby edge-tuck** (`5s / 10s / 18s` → `18dp` edge pill, automatically paused/disabled when `LocalHermesReducedMotion` or TalkBack is enabled so assistive users never lose text).
     - Keep `FLAG_NOT_FOCUSABLE | FLAG_NOT_TOUCH_MODAL | FLAG_SECURE` and `filterTouchesWhenObscured = true`.
  2. **Restyle `SessionReplyActivity.kt` as the Bottom-Anchored Action/Keyboard Sheet**:
     - Tapping the bubble expands the clean `actions` / `keyboard` input capsule inside `SessionReplyActivity` (`FLAG_SECURE`, transparent scrim tap to collapse preserving draft).
     - **Preserve 100% of `BubbleTarget`, `BubbleDraftStore` (`R12`), `BubbleRecovery` (`R05`), active dictation requiring explicit Send tap (`R26`), dynamic `发送`/`插话`/`排队`/`发送全文` action labels, and instant teardown on `ACTION_SCREEN_OFF`/logout/session invalidation (`R26`)**.
  3. **Safe Handling of Pending Approval/Clarify & Working Action Name (`D-03` 已拍板)**:
     - Display a compact, sanitized working action label (e.g., `"处理中"` / safe tool verb, never raw shell commands or reasoning) while `busy == true`, and when a pending Approval/Clarify arrives, show a non-sensitive cue chip inside the bubble (`"有待确认请求 · 点开处理"`) that brings `MainActivity` / `SessionReplyActivity` to the foreground for `FLAG_SECURE` confirmation.
- **(e) Compose Adoption Impact**
  - [`HermesMotionTokens.kt`](../../app/src/main/java/app/hermes/android/designsystem/HermesMotionTokens.kt) & [`HermesGestures.kt`](../../app/src/main/java/app/hermes/android/designsystem/HermesGestures.kt): Use `HermesMotionTokens.BubbleTimers` (`5_000ms` / `10_000ms` / `18_000ms`, dim lead `1_500ms`), `HermesBubbleBoundsSpec` (`18.dp` edge pill, `2/3` viewport cap), and `HermesBubbleGestureConfig` (dismiss-zone drag threshold & flick velocity).
  - `GuideBubble.kt`, `AssistOverlayWindow.kt`, `SessionReplyActivity.kt`: Consume `HermesColors` & `HermesMotionTokens` without weakening `FLAG_SECURE` or `BubbleDraftStore`.

---

#### C-13 · Global `stripDeviceSuffix` Hiding `· 这台手机` vs. Mandatory Execution Device Labeling (`R20`, `R27`) (`P0`)

- **(a) Visual & Interaction Baseline**
  - Early prototype logic stripped `· 这台手机` globally across Approval commands, Approval summaries, Tool step labels, Clarify prompts, and Share exports; Floating Bubble also displays zero device indicator.
- **(b) Functional Completeness Baseline (Production)**
  - `R20` ([`docs/handoff.md`](../handoff.md)): `"标明操作设备，位置不明时不猜测。"`
  - `R27` ([`docs/handoff.md`](../handoff.md)): `"按任务授权，说明范围、设备和剩余时间。"`
  - [`docs/mobile-interface.md`](../mobile-interface.md) Rule 6: `"执行位置跟随对应动作。手机上已确认的动作标「这台手机」，电脑专属操作标「你的电脑」，只知道发给用户设备时标「用户设备」。普通服务器动作不加标记。多种位置混合时，折叠摘要用「含手机操作」等短语。"`
  - `ToolLocations.kt`: Cryptographic turn/row receipt verification (`phoneToolExecution`, `phoneResultRows`, `ToolDevice.Phone("这台手机")`, `ToolDevice.User("用户设备")`, `DeviceBadge`, `ToolLabels`). Never guesses phone origin when unverified; server tools show nothing.
- **(c) Exact Conflict Analysis**
  - Global `stripDeviceSuffix()` directly violates **P0/retained product requirements `R20` and `R27`**. When a remote Hermes agent invokes `computer_use` or `write_file(device="user")`, hiding whether an approval or tool step will mutate **this phone**, **your computer**, or **an unverified user device** is a critical user-trust and security regression.
  - The visual clutter that motivated suffix stripping came from concatenating `" · 这台手机"` as raw inline string suffixes everywhere (including redundant mentions inside the floating bubble).
- **(d) Concrete Recommended Engineering Resolution**
  1. **Remove `stripDeviceSuffix()` from Approvals, Tool Steps, and Collapsed Process Summaries**:
     - Render `ToolLocations.kt`'s `DeviceBadge` as a quiet, low-contrast outlined pill (`0.8dp` `outlineVariant` border, `labelSmall`, `onSurfaceVariant`, inside wrap-safe `ToolLabels`) **ONLY** on non-server device-routed tools (`这台手机` / `你的电脑` / `用户设备` / mixed `含手机操作`). Ordinary server tools remain 100% badge-free.
  2. **Preserve Clean Text Inside Floating Bubble (`GuideBubble`)**:
     - Passive floating bubble answers (`bubbleAnswer()`) carry zero device suffix (keeping the minimal aesthetic). Whenever a foreground approval or phone-action confirmation dialog opens (`ApprovalCard`, `MobileActionChat`), display the verified target device clearly per `R27`.
  3. **Locked Boundary (`D-01` 已拍板)**: Global `stripDeviceSuffix()` is removed; subtle outlined `DeviceBadge` chips render ONLY on non-server device actions in Approvals, Expanded Tool Steps, and Mixed Collapsed Summaries (`这台手机`/`你的电脑`/`用户设备`/`含手机操作`), while passive Floating Bubble answers remain completely clean.
- **(e) Compose Adoption Impact**
  - `ToolLocations.kt`: Style `DeviceBadge` with `HermesDesign.colors.outlineVariant`, `onSurfaceVariant`, and `HermesDesign.typography.labelSmall`.

---

### Domain 6 · Device Permissions, Phone Assist & Phone Context Prompt

#### C-14 · Unified `手机操控` & `共享信息` Master Switches vs. Scoped, Per-Task, Time-Bounded Grants (`R04`, `R27`, `U17`, `U20`) (`P0`)

- **(a) Visual & Interaction Baseline**
  - Settings Home ("本机与操控") exposes a two-target split switch for **`手机操控`**, a single master toggle **`共享信息`**, and **`共享文件夹`**.
  - An earlier onboarding design included a Step 3 ("手机协助") exposing standing device toggles prior to entering chat; under **locked Decision `D-06`**, this step is **completely removed** and Setup Wizard is converged to **2 steps**.
- **(b) Functional Completeness Baseline (Production)**
  - `R04`, `R27`, `U17`, `U20` ([`docs/handoff.md`](../handoff.md)), [`docs/mobile-actions-and-push.md`](../mobile-actions-and-push.md), [`docs/phone-deliveries-and-cron.md`](../phone-deliveries-and-cron.md):
    - **`U20` explicitly forbids standing/long-term device grants** ("暂缓健康数据、整本通讯录、长期设备授权及后台配置迁移").
    - **Screen Assist (`GuideGrant.kt`, `ProfileSettingsAssistance.kt`, `PhoneAssistScreens.kt`)**:
      - Scoped per `(server, account, Bot)`. `GuideGrant` is an in-memory foreground-only grant ("Never deserialized from a file or a model response") with separate `readAll`/`apps`, `controlAll`/`controls` (subset of `apps`), and `fill` (draft-only).
      - Manual page extract (`手动读取页面`, 1/3/5/10 screens, preview before choosing chat) and manual reply fill (`手动填入回复`) are independent toggles (`PhoneAssistPolicy.withPageRead` / `withManualFill`).
      - Immediately terminates on pause, stop, lock screen, logout, or Bot removal (`R04`).
    - **Calendar, Location & Reminders (`MobileSharingPanel.kt`, `MobileActionChat.kt`, `LocalMobileActionDevice.kt`, `CalendarAvailability.kt`, `U17`)**:
      - Probes connector version read-only (`2.0.2` read-only vs `2.0.3/2.0.4` write actions, `SharingAvailability`).
      - Calendar write (`calendar.write` with random alias) and Reminders/Timers (`alarms.manage`, `SCHEDULE_EXACT_ALARM`) are **mutually exclusive temporary grants** with a **maximum 5-minute foreground window** (`MobileActionWindow`), 25s per-poll deadline, live chat banner (`MobileActionChat.Banner`: host, Bot, scope, remaining seconds, `停止`, `未找到工具？`), per-item preview confirmation, and `MobileEffectLedger` anti-duplicate write guard.
      - Free/Busy (`CalendarAvailability.kt`) and Location (`MobileLocation.kt`) remain explicit per-request confirmations.
    - **Shared Folders (`PhoneFolder.kt`, `PhoneBackupRecords.kt`, `R04`)**:
      - **One Android SAF tree URI per `(server, account, Bot)`** via `takePersistableUriPermission` (never arbitrary typed paths), single-file `6 MiB` limit, one file modified at a time, and `Hermes-original-…` interrupted-rename recovery notices.
- **(c) Exact Conflict Analysis**
  - Implementing a bundled `共享信息` master switch or Setup Step 3 standing toggles directly violates `R04`, `R27`, `U17`, `U20`, and [`docs/mobile-actions-and-push.md`](../mobile-actions-and-push.md) ("无障碍授权、系统日历授权或打开通知均不会自动登记 Bot"). Typing free-text folder paths also violates Android 14 scoped storage / SAF security.
- **(d) Concrete Recommended Engineering Resolution**
  1. **Keep the Clean 3-Row Settings Home Entry Structure — Remove Illegal Master Switches**:
     - Under Settings Home ("本机与操控" / "自动化"):
       - Row 1: `手机操控` (status pill `"运行中"` / `"未授权"` → opens `ProfileSettingsAssistance.kt` per-Bot foreground grant & manual extract/fill controls; if active, shows a quick `"停止"` action, never a standing "enable" switch that bypasses `GuideGrant`).
       - Row 2: `日历、位置与提醒` (replaces bundled `共享信息` toggle → opens `MobileSharingPanel.kt` with connector status, free/busy, location, and 5-minute Calendar/Reminder session launcher).
       - Row 3: `共享文件夹` (shows current Bot's SAF folder display name or `"未选择"` → opens `PhoneFolderPanel` using Android `ACTION_OPEN_DOCUMENT_TREE`, read-only / read-write toggle, revoke, and `PhoneBackupRecords` check).
  2. **2-Step Setup Wizard Convergence (`D-06` 已拍板 — Step 3 Removed)**: Completely remove Step 3 (`手机协助`) and all device permission toggles from onboarding. Setup Wizard converges strictly to **2 steps**: Step 1 (`本机/远端连接与模型配置`) → Step 2 (`默认 Bot 与外观` → 直接 **`开始使用`**). All device capabilities remain strictly foreground, on-demand, per-task inside Settings (`ProfileSettingsAssistance.kt`, `MobileSharingPanel.kt`, `PhoneFolder.kt`).
  3. **Apply `HermesDesign` Visual Language**: Restyle `MobileActionChat.Banner`, `MobileSharingPanel.kt`, `ProfileSettingsAssistance.kt`, and `PhoneAssistScreens.kt` using `HermesSegmentedControl`, `HermesStateBanner`, and `HermesDesign` tokens.
- **(e) Compose Adoption Impact**
  - `ProfileSettingsScreen.kt`, `ProfileSettingsAssistance.kt`, `MobileSharingPanel.kt`, `MobileActionChat.kt`: Migrate to `HermesStateBanner` (with `tabular()` countdown seconds) and `HermesDesign` tokens while retaining 100% of `GuideGrant` / `MobileActionWindow` / `PhoneFolders` safety contracts.

---

#### C-15 · Phone Context Prompt & Reading Preset Parity (`AGENTS.md` Hard Rule) (`P0`)

- **(a) Visual & Interaction Baseline**
  - Stores prompt preferences globally in UI demos, gates `<location>` on a synthetic switch, and omits `PromptBlocks`/`PromptLibrary`, whereas the 5 `ReadingPart` XML strings align with [`MobileReadingPreset.kt`](../../app/src/main/java/app/hermes/android/MobileReadingPreset.kt).
- **(b) Functional Completeness Baseline (Production)**
  - [`AGENTS.md`](../../AGENTS.md): `"改动消息排版、输入方式、设备信息或手机动作时，核对 PhoneContextPrompt.kt 和 MobileReadingPreset.kt，确保设置预览与新会话首轮实际发送的「手机阅读说明」一致。"`
  - [`PhoneContextPrompt.kt`](../../app/src/main/java/app/hermes/android/PhoneContextPrompt.kt) (`previewPhonePrompt`, `PhonePromptPreview.forMessage(withImages)`), [`MobileReadingPreset.kt`](../../app/src/main/java/app/hermes/android/MobileReadingPreset.kt) (`ReadingPart` 5 parts, `ReadingTagLimit = 1024`), `ProfileSettingsPrompts.kt`, `ReadingPresetEditor.kt`, `PromptBlocksScreen.kt`, `PromptLibraryScreen.kt`, `LocationDial.kt` / `ProfileSettingsLocation.kt`:
    - Scoped **per Bot** (`@profile` header + `"沿用旧版提示词"` migration button + `DESKTOP_PHONE_PROMPT_NOTICE` for `PlainDesktop` contract).
    - Evaluates `PhonePrompts.blocks` (`PromptBlocks`) alongside stock switches and custom first/every text, using one shared `previewPhonePrompt()` planner for BOTH settings preview and actual first-turn send.
    - Wraps image-turn context in `<phone-context lines="N">...</phone-context>` (`imageCaption` stripping).
    - Location (`LocationDial.kt` 0–9 min reuse dial + staleness dot + real Android permission) never emits location without system permission.
- **(c) Exact Conflict Analysis**
  - Porting global prompt state or a synthetic location toggle would violate [`AGENTS.md`](../../AGENTS.md)'s hard preview-vs-send parity invariant, break per-Bot prompt isolation, and hide `PromptBlocks` / `PromptLibrary`.
- **(d) Concrete Recommended Engineering Resolution**
  1. Keep `PhoneContextPrompt.kt` (`previewPhonePrompt`) and `MobileReadingPreset.kt` (`ReadingPart`) as the **sole source of truth** — never duplicate XML string builders in UI code.
  2. Restyle `ProfileSettingsPrompts.kt` & `ReadingPresetEditor.kt` using crisp grouped cards, inline collapsible 5-part `ReadingPart` editor (pencil/check toggle + `恢复预设` appearing only when modified), and live monospace preview box — while preserving:
     - Per-Bot `@profile` scoping & legacy prompt adoption button;
     - Top segmented rows for **`提示词区块`** (`PromptBlocksScreen.kt`) and **`模板与常用片段`** (`PromptLibraryScreen.kt`);
     - Real `LocationDial.kt` (`0..9` min) + Android location permission gating.
- **(e) Compose Adoption Impact**
  - `ProfileSettingsPrompts.kt`, `ReadingPresetEditor.kt`: Apply `HermesDesign.textStyles.codeBlock`, grouped surface containers, and live preview container (`surfaceContainerLow`).

---

### Domain 7 · External Share & Media Intake

#### C-16 · Direct Single-Tap External Share vs. Durable Multi-Batch Inbox & `R08`/`R25` Verification (`P1`)

- **(a) Visual & Interaction Baseline**
  - Full-screen `"选择会话"` route with share preview strip (`N 图` + text), search pill, Private/Group segmented tabs, and **instant single-tap row** that drops text/images into the tapped conversation and navigates directly to Chat.
- **(b) Functional Completeness Baseline (Production)**
  - `SharedContentInbox.kt`: Durable `SharedContentLedger` supporting **multi-batch queuing**, byte-level deduplication (`samePendingContent`), pre-login share queuing + atomic account binding (`acceptUnassigned`), **PDF + Image + Text** import through `ComposerAttachmentStore.importUri` (which inspects/downscales/strips EXIF and sets `processedCopy = true` → `PROCESSED_PHOTO_NOTICE`, **`R08`**), and atomic `place()` checking `MAX_COMPOSER_IMAGES = 10` / `GROUP_ATTACHMENT_LIMIT = 8` & `AttachmentOwner.valid(state)`.
  - `SharedContentDestination.kt` (**`R25`**): Unified `ModalBottomSheet` serving 3 intake sources (`inbox` external share, `page` PhoneAssist excerpt, `library` Workbench artifact draft), displaying `server` origin, `PROCESSED_PHOTO_NOTICE` + `"处理副本"` image badges, search field, **RadioButton selection + explicit `"加入草稿"` confirmation button** (preventing mistaps and ensuring list filtering/removal can never retarget a share), and live re-checks of session editability and group membership (`group.members.isNotEmpty()`, `canEdit`, `canDisplayProfile`, `canUseEntry`).
- **(c) Exact Conflict Analysis**
  - Single-tap immediate insert risks sending private shared media to the wrong Bot/group on mistap (violating `R25`), drops `R08` processed-copy transparency, drops PDF/page-excerpt/library-forwarding modes, and drops durable multi-batch pre-login queuing.
- **(d) Concrete Recommended Engineering Resolution**
  - Upgrade `SharedContentDestination.kt` visually using the rich preview header strip, Private/Group `HermesSegmentedControl`, search pill, and avatar list rows, while **strictly preserving**:
    1. Two-step Radio selection + explicit `"加入草稿"` primary button (`R25`);
    2. `SharedContentInbox.kt` durable multi-batch queue, PDF support, and pre-login `unassignedCount` banner on `NousLoginScreen.kt`;
    3. `PROCESSED_PHOTO_NOTICE` + `"处理副本"` badge on inspected/compressed photos (`R08`);
    4. Live chat & group-membership re-checks on return (`R25`).
- **(e) Compose Adoption Impact**
  - `SharedContentDestination.kt`: Style with `HermesRadii.sheet` (`28dp` top radius), `HermesSegmentedControl`, and `HermesDesign` tokens.

---

### Domain 8 · Onboarding, Login & Local Gateway

#### C-17 · Setup Wizard & Simulated In-App Auth vs. Production Auth, Device-Code OAuth, `LegacyDataClaim` & `1.0.0` Compat (`P0`)

- **(a) Visual & Interaction Baseline**
  - 4-layer onboarding engine:
    1. **2-Step Setup Wizard (converged under locked `D-06`)**: Step 1 (`本机` account/API-key + model or `远端` HTTPS URL + Nous/Password); Step 2 (Default Bot + Theme + Usage Mode → direct **`开始使用`**). *(Earlier Step 3 `手机协助` permission toggles have been completely removed per `D-06`.)*
    2. **3-step Interactive Walkthrough** with live spotlight cutout.
    3. **Anchored Coach Marks** auto-flipping within viewport.
    4. **8 Progressive Contextual Tips** (`tip_approval`, `tip_inline_rewrite`, `tip_running_queue`, `tip_slash_btw`, `tip_right_drawer`, `tip_unread_drag`, `tip_group_mention`, `tip_bubble_gestures`) + Settings `"新用户引导"` replay hub.
- **(b) Functional Completeness Baseline (Production)**
  - **Local Gateway (`PhoneGatewaySheet.kt` + `PhoneAccountLogin.kt`, `R28`)**:
    - Unified `ConnectionHeader` (`本机` | `远端` segmented control).
    - **Real Device-Code OAuth (`PhoneAccountLogin.kt`)**: Displays `AccountChallenge.code` with `IS_SENSITIVE` clipboard copy and launches external system browser (`Intent.ACTION_VIEW` + `CATEGORY_BROWSABLE`) — never an in-app browser.
    - **Security**: Applies `WindowManager.LayoutParams.FLAG_SECURE` whenever an API key or OAuth challenge is active, uses `OutlinedSecureTextField` (excluded from saved state/logs), auto-discovers models (`binding.discover`) with manual fallback, and shows `"管理模型服务 / 停止运行"` when active.
  - **Remote Login (`NousLoginScreen.kt`, `HermesNativeAuth.kt`, `HermesLoginProtocol.kt`, `MainActivity.kt`)**:
    - Dynamically probes `GET /api/auth/providers` (`discoverProviders`) — only shows `Nous`/`密码` switcher if server actually advertises both.
    - Launches **system external browser** (`Intent.ACTION_VIEW`) for Nous OAuth PKCE (strictly separate from GeckoView `EmbeddedBrowser.kt`, preserving system browser passkeys/cookies and isolating credentials).
    - Wipes password `CharArray` in `finally` (`secretChars.fill('\u0000')`).
    - Displays pre-login `sharedCount` banner (`SharedContentInbox`) and `"关于与诊断"` (including offline diagnostic log export per [`docs/mobile-interface.md`](../mobile-interface.md)).
  - **Legacy Data Migration (`LegacyDataClaimScreen.kt`, `R17`)**: Mandatory explicit user confirmation dialog showing exact origin, provider, and `userId` before merging pre-isolation legacy drafts/attachments/sessions.
  - **1.0.0 Gateway Compatibility ([`docs/compatibility.md`](../compatibility.md), `R10`, `R28`)**: Must gracefully support Hermes 1.0.0 basic chat/recovery and gate unsupported features/tips cleanly.
- **(c) Exact Conflict Analysis**
  1. Simulated in-app OAuth sheets and 1-click Local sign-in bypass real OAuth PKCE, device-code verification, dynamic provider discovery, and `FLAG_SECURE` protection.
  2. Selecting a Default Bot before server authentication has verified the account's Bot roster breaks per-account isolation, and earlier Step 3 standing device switches conflicted with `R04`/`U20` (resolved under locked `D-06`, see `C-14`).
  3. Omitting `LegacyDataClaimScreen.kt` (`R17`), pre-login `sharedCount` notice, and `R10`/`R28` capability gating on progressive tips causes regressions.
- **(d) Concrete Recommended Engineering Resolution**
  1. **Real Auth Inside Setup Wizard Step 1**:
     - Embed real `ConnectionHeader` + `PhoneGatewaySheet` (`PhoneAccountLogin` device-code challenge, `FLAG_SECURE`, Android Keystore) and `NousLoginScreen` (real `discoverProviders`, external System Browser / Android Custom Tabs OAuth — **NEVER GeckoView `EmbeddedBrowser.kt`**, `CharArray` wipe, `sharedCount` banner, offline `"关于与诊断"`).
     - After login completes, if `dashboard.legacyOffer != null`, present **`LegacyDataClaimScreen.kt` (`R17`)** immediately before advancing to Step 2.
  2. **Post-Auth Step 2 & Direct Launch (`D-06` 已拍板 — 2-Step Setup Wizard)**:
     - Step 2 ("默认 Bot 与外观") populates exclusively from the verified `profiles.directory` (`canDisplayBotProfile`), defaulting seamlessly when only 1 Bot exists, and concludes directly with **`开始使用`** (entering the 3-step Walkthrough / Chat with zero Step 3 permission screen);
     - Device capabilities remain strictly foreground, on-demand, per-task inside Settings (see `C-14`).
  3. **Capability-Gated Layers 2–4 (Walkthrough, Coach Marks, 8 Progressive Tips)**:
     - Implement Layers 2–4 in Compose using `HermesDesign` coach tokens (`coachCardContainer`, `spotlightRing`, `LocalHermesReducedMotion`), strictly suppressing tips whose underlying feature is unsupported on the connected gateway (e.g., suppress `tip_slash_btw` on Hermes 1.0.0 when `SlashCommandCapabilities` disables `/btw` — `R10`/`R28`).
- **(e) Compose Adoption Impact**
  - [`HermesComponents.kt`](../../app/src/main/java/app/hermes/android/designsystem/HermesComponents.kt) & [`HermesColors.kt`](../../app/src/main/java/app/hermes/android/designsystem/HermesColors.kt): Implement `HermesCoachMarkCard`, `HermesSpotlightOverlay`, and `HermesSetupWizardStep` using `HermesSemanticColors.coachCard*` & `spotlightRing`.
  - `PhoneGatewaySheet.kt`, `PhoneAccountLogin.kt`, `NousLoginScreen.kt`, `LegacyDataClaimScreen.kt`: Adopt `HermesSegmentedControl`, `HermesStateBanner`, and `HermesDesign` tokens without altering any security/auth flow.

---

### Domain 9 · Production Screens & Subsystems Adoption Blueprint

#### C-18 · Complete Design System Adoption Blueprint for 13 Production Modules (`P1`)

- **(a) Scope**
  - **13 real production modules/screens in `hermes-android`** require explicit design system adoption mappings so every screen shares unified Material 3 Expressive tokens, shapes, zero-scrollbar rails, and `HermesIconGlyph`.
- **(b) Module-by-Module Adoption Plan**:

| # | Production Module (Verified `.kt` Files) | Req IDs | Current Status | Concrete Design System Adoption Plan (Preserving 100% Functionality + Visual Unity) |
| --- | --- | --- | --- | --- |
| **1** | **Kanban Board**<br>`KanbanBoardScreen.kt`, `KanbanClient.kt` | Split Pane | Production-only | Available in `SplitSecondaryPane.KANBAN` (Medium/Expanded split & Workbench overflow). Render columns in a zero-scrollbar horizontal `HermesPeekHorizontalRow` on Compact, `surfaceContainerLow` column tracks (`16dp` radius), `surfaceContainerLowest` task cards, tonal priority pills (`danger`/`warning`/`primary`/`neutral`), `HermesIcon` (`ic_columns.xml`), and M3 BottomSheet create/patch editor preserving `KANBAN_ALLOWED_*` / `KANBAN_FORBIDDEN_FIELDS` validation. |
| **2** | **Scheduled Tasks & Paused Cron Activation**<br>`ScheduledTasksScreen.kt`, `ScheduledTaskEditor.kt`, `CronSchedulePickers.kt`, `PausedCronActivation.kt`, `PausedCronEditor.kt`, `PausedCronSwitch.kt` | **U09**, `R10` | Enhanced in prod | Retain clean schedule cards in Drawer/Workbench; restyle `ScheduledTasksScreen` multi-Bot `当前 Bot`/`全部 Bot` switcher (`HermesSegmentedControl`, preserving selected date per [`docs/mobile-interface.md`](../mobile-interface.md)), Bot-grouped timeline, `ScheduledTaskEditor`, and **`U09` Paused Plan confirmation dialog** (`HermesStateBanner` warning when `gateway_running=false`) preserving UUID draft binding, `expected_profile`/`expected_install`, full-prompt diff past 100 chars, and single-shot persistence guard. |
| **3** | **Routines Delivery Inbox**<br>`RoutinesInboxScreen.kt`, `RoutinesInboxClient.kt` | `R14`, Split Pane | Production-only | Available in `SplitSecondaryPane.ROUTINES_INBOX` and Workbench/Drawer Schedules tab. Style with filter chips (`全部`/`未读`), segmented cards, `HermesIcon` (`ic_inbox.xml`), `HermesStateBanner` for denied/empty-body states, preserving `RoutinesInboxReadTracker` visibility-gated mark-read. |
| **4** | **Action Inbox & Task Result Inbox**<br>`ActionInboxView.kt`, `ActionInbox.kt`, `ResultInboxView.kt`, `ResultInbox.kt` | **R14**, **R20** | Production-only | Restyle `ActionInboxDialog` & `ResultDialog` (`surfaceContainerHigh`, `28dp` radius) with tonal badges (`warning` for pending actions, `primary` for unread results) and `PendingGroupBanner` as `HermesStateBanner` (`secondaryContainer`). Preserve `WhileReaderFocused` visibility-driven read sync (`R14`), offline read-only `ResultDialog`, `storageIssue` check/copy actions, and `R20` single-result read-only isolation. |
| **5** | **Push Relay & Background Notifications**<br>`PushRelayCoordinator.kt`, `RelaySettings.kt`, `RelayNotifications.kt`, `RelayFirebaseClient.kt`, `MobilePushCheck.kt`, `ResultReminderSettings.kt` | **U16**, **R14** | Production-only | Add `"离开应用后的提醒"` section inside `会话与语音` (`ProfileSettingsScreen.kt`) and read-only `"远程推送"` status card inside `日历、位置与提醒`. Style with `HermesDesign` tonal cards, status dots + explicit text status (`R18`), and one-time enrollment code sheet; preserve zero-body privacy notifications, per-device enrollment, periodic pull + optional FCM wake, and multi-device dedup (`R14`/`U16`). |
| **6** | **Bot Capabilities (Local Skill Import & MCP)**<br>`BotCapabilitiesScreen.kt`, `PhoneSkillImport.kt`, `PhoneMcpPage.kt`, `BotSkillDirectory.kt` | [`local-gateway.md`](../local-gateway.md) | Enhanced in prod | Apply search pill, category `HermesPeekHorizontalRow` chips, and grouped toggle cards onto `BotCapabilitiesScreen.kt`'s 3-tab `HorizontalPager` (`技能`/`MCP`/`记忆`). Strictly preserve `profile == "default" && localPhoneApi != null` gating on TopBar `+` (`ic_add.xml`), `SKILL.md` content review preview, and HTTPS MCP credential management. |
| **7** | **Structured Prompt Blocks & Prompt Library**<br>`PromptBlocksScreen.kt`, `PromptBlockEditor.kt`, `PromptLibraryScreen.kt` | [`PhoneContextPrompt.kt`](../../app/src/main/java/app/hermes/android/PhoneContextPrompt.kt) | Production-only | Expose `"提示词区块"` and `"模板与常用片段"` rows at the top of `系统提示词` (`ProfileSettingsPrompts.kt`), styled with grouped rows, tonal cards, switches, filter chips (`模板`/`常用片段`), and M3 BottomSheet JSON import/export confirmation. |
| **8** | **GeckoView Embedded Browser & Inline Web/SVG Preview**<br>`EmbeddedBrowser.kt`, `MessageBrowser.kt`, `PreviewOrigin.kt` | [`local-gateway.md`](../local-gateway.md) | Production-only | Style `PreviewFrame` (`20dp` radius matching `HermesDimens`, `surfaceContainerLow` toolbar, `1dp` `outlineVariant` border, `HermesIcon` controls `Play`/`Stop`/`Source`/`Download`/`Fullscreen`/`Close`), `PendingDocument` waiting dots honoring `LocalHermesReducedMotion`, `BrowserDialog` address pill (`surfaceContainerHigh`, `24dp` radius), and landscape right-edge action rail (`HermesWindowClass.Landscape`). Preserve strict offline/online GeckoSession isolation. |
| **9** | **Background Listening TTS Service & Queue**<br>`ListeningService.kt`, `ListeningQueue.kt`, `ListeningViews.kt`, `ListeningVoiceSettings.kt`, `ProfileVoiceSettings.kt` | Voice / Accessibility | Enhanced in prod | Keep inline TTS mini-bar in Chat, adding a Queue button (`ic_listening.xml`) opening `ListeningQueue` as an M3 Bottom Sheet. Expose all 3 `ListeningTtsEngineMode` options (`本机离线` / `离线优先` / `服务端合成`) in `会话与语音` (`ProfileVoiceSettings.kt`), preserving MediaSession lock-screen/headphone controls and `ListeningServerTtsBridge` account-switch cleanup. |
| **10** | **Android Home Screen Widget**<br>`WorkspaceWidgetProvider.kt`, `WorkspaceWidgetModel.kt`, `WorkspaceWidgetBridge.kt` | [`mobile-interface.md`](../mobile-interface.md) | Production-only | Align widget color tokens (`res/values/colors.xml`, `values-night/colors.xml`) with [`hermes-tokens.json`](./hermes-tokens.json) (`Window` default palette + Android 12+ dynamic widget fallback), aligning 1-layer (`消息 / 常用 Bot / 新对话`) and 2-layer (`待审批 / 等你回复`) `RemoteViews` geometry (`24dp` container / `16dp` tiles) while keeping process-local redacted state and instant logout clear. |
| **11** | **Project Bot Sharing & Stage Governance**<br>`MobileProjectsScreen.kt`, `ProjectSharingSection.kt`, `ProjectHandoffPicker.kt` | **U12** | Enhanced in prod | Extend Project Detail view with `ProjectSharingSection.kt` (`"共享给 Bot"` grouped switch card with readback verification, read-only badge when unauthorized/incomplete/archived per `U12`) and `ProjectHandoffPicker` styled with `HermesDesign` cards & filter chips. |
| **12** | **Session Goal Controls & Independent Review**<br>`GoalControls.kt`, `GoalControlDialog.kt`, `IndependentReviewDialog.kt`, `WorkflowReviewPanel.kt` | **U11** | Production-only | Surface `GoalControlDialog` (`U11`) inside Right Drawer `"会话任务"` and style `GoalControlDialog` / `IndependentReviewDialog` / `WorkflowReviewPanel` using `28dp` dialogs, tonal status pills, and `HermesStateBanner` wait-barrier notices, preserving `revision`/`epoch` optimistic concurrency checks. |
| **13** | **In-App Updates & Offline Diagnostics**<br>`AppUpdateSheet.kt`, `AppUpdates.kt`, `AppUpdateStore.kt`, `AboutHermes.kt` | **R28**, [`mobile-interface.md`](../mobile-interface.md) | Enhanced in prod | Retain Settings Home conditional update row + `UpdateDot` (`R28`, zero chat banners), style `AppUpdateSheet` as an M3 Bottom Sheet with changelog & `tabular()` progress bar, and preserve `"导出诊断日志"` (available both signed-in and logged-out on Login/About) with SHA-256/signature verification before installer launch. |

- **(c) Exact Conflict Analysis**
  - Without explicit adoption mappings for these 13 production modules, adopting the design system creates a "two-app seam" where Chat and Settings look unified while Kanban, Cron, Inboxes, Push Relay, GeckoView Browser, Prompt Blocks, Listening Queue, and App Updates remain visually inconsistent — or get accidentally omitted during UI refactors.
- **(e) Compose Adoption Impact**
  - Every module in the table above must consume `HermesTheme` (`HermesDesign.colors`, `HermesDesign.semanticColors`, `HermesDesign.typography`, `HermesDesign.dimens`, `LocalHermesReducedMotion`) and unified `HermesIconGlyph` (79 icons) without modifying underlying domain state machines or safety checks.

---

## 3. Product Decisions Tracker (6 Locked · 0 Pending)

All **6 / 6 tracked product trade-offs (`D-01` – `D-06`) are formally locked (`已拍板`)** and applied across the design system (**6 已拍板 · 0 待确认**), preserving both the finalized visual language and 100% of `R01–R28` / `U01–U22` compliance.

- [x] **D-01 · 【已拍板 (Locked)】 Execution Device Labeling (`R20`/`R27` vs. `stripDeviceSuffix` Minimalism — see `C-13`)**
  - **Status**: **已拍板 (Locked)**
  - **Conflict**: Stripping `· 这台手机` globally conflicts with `R20`/`R27`/`ToolLocations.kt`/`mobile-interface.md` Rule 6, which mandate showing `这台手机` / `你的电脑` / `用户设备` / `含手机操作` on device-routed tools and approvals.
  - **Locked Decision**: **Remove global `stripDeviceSuffix()`**; render a subtle outlined `DeviceBadge` chip ONLY on non-server device actions in Approvals, Expanded Tool Steps, and Mixed Collapsed Summaries, while keeping passive Floating Bubble answer text completely clean (no suffix).

- [x] **D-02 · 【已拍板 (Locked)】 Compact Phone Root Navigation Shell (Drawer-First vs. `AquaNavigation.kt` 3-Tab `HomeNavigationBar` — see `C-01`)**
  - **Status**: **已拍板 (Locked)**
  - **Conflict**: Chat-first drawer shell boots directly into Chat with zero bottom tab bar; legacy `MobileHome` boots into a 3-tab glass `HomeNavigationBar` (`消息` | `工作台` | `设置`) with global drag-to-clear `UnreadBadge`.
  - **Locked Decision**: **Chat-First Root on Compact (`<600dp`)**, moving global `UnreadBadge` drag-clear + `UpdateDot` + Global Workbench (`产物`/`定时任务`) into the Left Drawer while retaining `MobileNavigation.saver()` deep-link restoration and `>=600dp` adaptive layout.

- [x] **D-03 · 【已拍板 (Locked)】 Floating Bubble Working Action Name & In-Bubble Approvals (`GuideBubble.kt` / `SessionReplyActivity.kt` / `R26` — see `C-12`)**
  - **Status**: **已拍板 (Locked)**
  - **Conflict**: Rendering live tool action names and full Approval/Clarify buttons directly inside a floating overlay conflicts with `GuideBubble` `bubbleAnswer()` isolation and foreground `SessionReplyActivity` / `MainActivity` (`FLAG_SECURE`) security requirements.
  - **Locked Decision**: Adopt the minimal visual geometry (`2/3` cap, zero avatar/name/`×`, drag-to-bottom dismiss, `5s/10s/18s` edge tuck, answer typewriter) + high-level sanitized status phase, **AND keep Approvals/Clarify & IME/Dictation in foreground `SessionReplyActivity` (`FLAG_SECURE`, explicit Send tap per `R26`)** triggered by tapping a compact `"有待确认请求 · 点开处理"` cue chip in the bubble.

- [x] **D-04 · 【已拍板 (Locked)】 `UsageMode.Minimal` Copy (`极简`) & Expressive Header/Glass Chrome (`FoldMotion.kt` / `GlassTrack.kt` — see `C-05`)**
  - **Status**: **已拍板 (Locked)**
  - **Conflict**: Shipped `MobileNavigation.kt` names `UsageMode.Minimal` `"极简"` and renders Delaunay/Kandinsky `foldedHeader` + AGSL `GlassTrack`, whereas early drafts used `"精简"` and flat tonal TopAppBars.
  - **Locked Decision**: Standardize Chinese copy to **`"极简"`** (matching shipped 1.0.8 `MobileNavigation.kt` and `HermesUsageMode.Minimal`), and retain `foldedHeader` as a subtle low-alpha accent (`<= 10%` alpha, zero motion under `LocalHermesReducedMotion` and off in `UsageMode.Minimal`).

- [x] **D-05 · 【已拍板 (Locked)】 Single Brand-New `HermesThemePackSpec` Format (Reject Dual-Version Compat — see `C-04`)**
  - **Status**: **已拍板 (Locked)**
  - **Conflict**: Legacy `ThemePack.kt` validates a fixed old archive key whitelist (`StrictJsonReader`), whereas the new design system introduces `Forest` palette, `HermesDarkBase` (`PureBlack`/`WarmBlack`), `NotoSerif`, `Density`, `BubbleShape`, `BotBubble`, and full wallpaper areas.
  - **Locked Decision**: **Reject dual-version compatibility outright.** Completely replace the old ThemePack format with the single brand-new design-system format **`HermesThemePackSpec`** (`FORMAT_ID = "hermes-compose-theme-pack"`, `SPEC_VERSION = 1` in [`HermesTheme.kt`](../../app/src/main/java/app/hermes/android/designsystem/HermesTheme.kt)). Do **NOT** maintain any legacy decode or dual-format compatibility shim; keep `StrictJsonReader`, SHA-256 photo digest check, and `6 MiB` cap, and reject obsolete/unknown imported packs with the plain-Chinese notice `UNSUPPORTED_FORMAT_MESSAGE` (`"不支持该旧版或未知主题包格式，请使用新版 Hermes 主题包。"`).

- [x] **D-06 · 【已拍板 (Locked)】 Setup Wizard Converged to 2 Steps (Remove Step 3 Completely — see `C-14`, `C-17`)**
  - **Status**: **已拍板 (Locked)**
  - **Conflict**: Earlier Setup Wizard Step 3 exposed standing `手机操控` & `共享信息` toggles; Production (`R04`/`R27`/`U17`/`U20`) forbids standing/bundled device grants during onboarding.
  - **Locked Decision**: **Converge Setup Wizard from 3 steps to 2 steps**: Step 1 (`本机/远端连接与模型配置`) → Step 2 (`默认 Bot 与外观` → 直接 **`开始使用`**), followed by the 3-step Walkthrough and 8 Progressive Tips. Completely remove Step 3 (`手机协助`) and all device permission switches from onboarding; device capabilities remain strictly foreground, on-demand, per-task inside Settings.
