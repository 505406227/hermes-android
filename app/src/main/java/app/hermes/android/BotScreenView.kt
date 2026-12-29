package app.hermes.android

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okio.ByteString
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

private val botScreenTeardownScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

internal data class BotScreenStopOutcome(
    val status: BotDesktopStatus?,
    val stopped: Boolean,
    val requiresForceConfirm: Boolean = false,
    val notice: String? = null,
    val error: String? = null,
)

internal suspend fun performNormalDesktopStop(
    client: BotScreenClient,
    iHoldControl: Boolean,
    activeViewerId: String?,
    beforeSend: () -> Unit = {},
): BotScreenStopOutcome {
    var latestStatus: BotDesktopStatus? = null
    if (iHoldControl && !activeViewerId.isNullOrBlank()) {
        val released = client.releaseLease(viewerId = activeViewerId, force = false, beforeSend = beforeSend)
        if (released.humanHasControl) {
            val verified = runCatching { client.fetchStatus(beforeSend) }.getOrNull()
            return BotScreenStopOutcome(
                status = verified,
                stopped = false,
                requiresForceConfirm = true,
                error = "桌面已由其他人工观察者接管（epoch ${released.epoch}），未停止桌面",
            )
        }
    }
    client.stopDesktop(force = false, beforeSend = beforeSend)
    val verified = client.fetchStatus(beforeSend)
    latestStatus = verified
    return when {
        !verified.running ->
            BotScreenStopOutcome(
                status = latestStatus,
                stopped = true,
                notice = "Bot 桌面已停止（租约：${verified.lease.holder.label} · epoch ${verified.lease.epoch}）",
            )
        verified.lease.humanHasControl ->
            BotScreenStopOutcome(
                status = latestStatus,
                stopped = false,
                requiresForceConfirm = true,
                error = "桌面仍由其他人工观察者接管（epoch ${verified.lease.epoch}），未强制停止",
            )
        else ->
            BotScreenStopOutcome(
                status = latestStatus,
                stopped = false,
                error = "桌面仍在运行（${verified.lease.holder.label} · epoch ${verified.lease.epoch}），请刷新核对",
            )
    }
}

internal suspend fun performForceDesktopStop(
    client: BotScreenClient,
    beforeSend: () -> Unit = {},
): BotScreenStopOutcome {
    client.stopDesktop(force = true, beforeSend = beforeSend)
    val verified = client.fetchStatus(beforeSend)
    return if (!verified.running) {
        BotScreenStopOutcome(
            status = verified,
            stopped = true,
            notice = "已强制停止 Bot 桌面（租约：${verified.lease.holder.label} · epoch ${verified.lease.epoch}）",
        )
    } else {
        BotScreenStopOutcome(
            status = verified,
            stopped = false,
            error = "强制停止后桌面仍在运行（${verified.lease.holder.label} · epoch ${verified.lease.epoch}），请刷新核对",
        )
    }
}

internal suspend fun releaseOwnLeaseOnStreamFailure(
    client: BotScreenClient,
    viewerId: String?,
    beforeSend: () -> Unit = {},
): BotDesktopStatus? {
    if (!viewerId.isNullOrBlank()) {
        runCatching { client.releaseLease(viewerId = viewerId, force = false, beforeSend = beforeSend) }
    }
    return runCatching { client.fetchStatus(beforeSend) }.getOrNull()
}

/**
 * Portrait-first touch viewer for Hermes v1.0.8 Bot Desktop ("Bot Screen"):
 * - Manages `display.{status,start,stop,install,observe,thumbnail,lease.acquire,lease.release}`
 * - Connects live binary RFB stream over `WS /api/display/ws?display_ticket=...`
 * - Enforces human-takeover lease visual indicator (red border & pill), pan/zoom, tap-to-click,
 *   and clean hand-back on viewer exit.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun BotScreenView(
    client: BotScreenClient,
    onBack: () -> Unit,
    installLogs: List<String> = emptyList(),
    beforeSend: () -> Unit = {},
    onRfbFrame: (ByteString) -> Unit = {},
) {
    SelfAppControlGuard.ProtectScreen()
    val scope = rememberCoroutineScope()
    var status by remember { mutableStateOf<BotDesktopStatus?>(null) }
    var activeViewerId by remember { mutableStateOf<String?>(null) }
    var viewerRpcGen by remember { mutableLongStateOf(0L) }
    var streamSession by remember { mutableStateOf<BotScreenStreamSession?>(null) }
    var streamConnected by remember { mutableStateOf(false) }
    var rfbReady by remember { mutableStateOf(false) }
    var frameBytesReceived by remember { mutableLongStateOf(0L) }
    var liveBitmap by remember { mutableStateOf<ImageBitmap?>(null) }
    var liveDimensions by remember { mutableStateOf<Pair<Int, Int>?>(null) }
    var thumbnail by remember { mutableStateOf<BotScreenThumbnail?>(null) }
    var thumbnailBitmap by remember { mutableStateOf<ImageBitmap?>(null) }
    var viewport by remember { mutableStateOf(BotScreenViewportState()) }
    var canvasSize by remember { mutableStateOf(IntSize.Zero) }

    var loading by remember { mutableStateOf(true) }
    var busy by remember { mutableStateOf(false) }
    var notice by remember { mutableStateOf<String?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    var confirmForceStop by remember { mutableStateOf(false) }

    val currentViewerId = activeViewerId
    val lease = status?.lease ?: BotScreenLease()
    val iHoldControl = lease.isHeldByViewer(currentViewerId)
    val otherHoldsControl = lease.isHeldByAnotherHuman(currentViewerId)
    val latestHoldingControl by rememberUpdatedState(iHoldControl)
    val latestViewerId by rememberUpdatedState(currentViewerId)
    val latestOnRfbFrame by rememberUpdatedState(onRfbFrame)
    val disposedFlag = remember(client) { AtomicBoolean(false) }
    val exitReleaseSent = remember(client) { AtomicBoolean(false) }
    val exitReleaseJob = remember(client) { AtomicReference<Job?>(null) }
    val closeClientSent = remember(client) { AtomicBoolean(false) }
    val acquireInFlightViewerId = remember(client) { AtomicReference<String?>(null) }
    val pendingFrameSnapshot = remember(client) { AtomicReference<RfbFramebufferSnapshot?>(null) }
    val frameWorkerRunning = remember(client) { AtomicBoolean(false) }

    fun disconnectStream() {
        pendingFrameSnapshot.set(null)
        streamSession?.close()
        streamSession = null
        streamConnected = false
        rfbReady = false
        liveBitmap = null
        liveDimensions = null
    }

    fun releaseLeaseAndDisconnectOnExit(closeClient: Boolean = false) {
        disposedFlag.set(true)
        val shouldRelease = exitReleaseSent.compareAndSet(false, true)
        val shouldClose = closeClient && closeClientSent.compareAndSet(false, true)
        if (!shouldRelease && !shouldClose) return
        val inFlightViewer = if (shouldRelease) acquireInFlightViewerId.getAndSet(null) else null
        val viewer = if (shouldRelease) (if (latestHoldingControl) latestViewerId else inFlightViewer) else null
        if (shouldRelease) {
            activeViewerId = null
            disconnectStream()
        }
        val priorReleaseJob = if (shouldClose && !shouldRelease) exitReleaseJob.get() else null
        val job =
            botScreenTeardownScope.launch {
                if (shouldRelease && !viewer.isNullOrBlank()) {
                    runCatching { client.releaseLease(viewerId = viewer, force = false) }
                }
                if (shouldClose) {
                    priorReleaseJob?.join()
                    runCatching { client.close() }
                }
            }
        if (shouldRelease) {
            exitReleaseJob.set(job)
        }
    }

    DisposableEffect(client) {
        onDispose { releaseLeaseAndDisconnectOnExit(closeClient = true) }
    }

    suspend fun refreshThumbnail() {
        val grab =
            try {
                client.fetchThumbnail(beforeSend)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (e: Exception) {
                error = e.message ?: "无法刷新桌面缩略图"
                return
            }
        thumbnail = grab
        thumbnailBitmap =
            if (grab.suppressedByHumanControl) {
                null
            } else {
                withContext(Dispatchers.Default) {
                    grab.decodeImageBytes()?.let { bytes ->
                        BitmapFactory.decodeByteArray(bytes, 0, bytes.size)?.asImageBitmap()
                    }
                }
            }
    }

    suspend fun refreshStatus() {
        error = null
        try {
            val next = client.fetchStatus(beforeSend)
            status = next
            when {
                !next.running -> {
                    disconnectStream()
                    thumbnail = null
                    thumbnailBitmap = null
                }
                next.lease.humanHasControl -> {
                    thumbnailBitmap = null
                    thumbnail = BotScreenThumbnail(dataUrl = null, suppressed = "human_has_control")
                }
                else -> refreshThumbnail()
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (e: Exception) {
            error = e.message ?: "无法读取 Bot 桌面状态"
        } finally {
            loading = false
        }
    }

    LaunchedEffect(client) {
        loading = true
        refreshStatus()
    }

    suspend fun attachLiveStreamInternal(freshUnusedGrant: BotScreenObserveGrant? = null) {
        disconnectStream()
        if (client.rpcConnectionGeneration != viewerRpcGen) {
            activeViewerId = null
        }
        client.requireStreamReady()
        val grant = freshUnusedGrant ?: client.observe(viewerId = activeViewerId, beforeSend = beforeSend)
        activeViewerId = grant.viewerId
        viewerRpcGen = client.rpcConnectionGeneration
        status = grant.status
        var createdSession: BotScreenStreamSession? = null
        val session =
            client.openStream(
                grant = grant,
                canSendInput = { status?.lease?.isHeldByViewer(grant.viewerId) == true },
                callbacks =
                    object : BotScreenStreamCallbacks {
                        override fun onConnected() {
                            scope.launch {
                                if (streamSession !== createdSession) return@launch
                                streamConnected = true
                                notice = "已连接 Bot 桌面实时画面"
                            }
                        }

                        override fun onHandshakeReady(
                            width: Int,
                            height: Int,
                            desktopName: String,
                        ) {
                            scope.launch {
                                if (streamSession !== createdSession) return@launch
                                rfbReady = true
                                liveDimensions = width to height
                            }
                        }

                        override fun onFramebuffer(snapshot: RfbFramebufferSnapshot) {
                            fun startDrain() {
                                if (!frameWorkerRunning.compareAndSet(false, true)) return
                                scope.launch {
                                    try {
                                        while (true) {
                                            val nextSnapshot = pendingFrameSnapshot.getAndSet(null) ?: break
                                            if (streamSession !== createdSession) break
                                            val bitmap =
                                                withContext(Dispatchers.Default) {
                                                    Bitmap.createBitmap(
                                                        nextSnapshot.argbPixels,
                                                        nextSnapshot.width,
                                                        nextSnapshot.height,
                                                        Bitmap.Config.ARGB_8888,
                                                    )
                                                }
                                            if (streamSession !== createdSession || pendingFrameSnapshot.get() != null) {
                                                withContext(Dispatchers.Default) {
                                                    if (!bitmap.isRecycled) bitmap.recycle()
                                                }
                                                continue
                                            }
                                            liveDimensions = nextSnapshot.width to nextSnapshot.height
                                            liveBitmap = bitmap.asImageBitmap()
                                        }
                                    } finally {
                                        frameWorkerRunning.set(false)
                                        if (pendingFrameSnapshot.get() != null && streamSession === createdSession) {
                                            startDrain()
                                        }
                                    }
                                }
                            }
                            pendingFrameSnapshot.set(snapshot)
                            startDrain()
                        }

                        override fun onRfbFrame(bytes: ByteString) {
                            val size = bytes.size.toLong()
                            scope.launch {
                                if (streamSession !== createdSession) return@launch
                                latestOnRfbFrame(bytes)
                                frameBytesReceived += size
                            }
                        }

                        override fun onClosed(
                            code: Int,
                            reason: BotScreenCloseReason,
                            detail: String,
                        ) {
                            scope.launch {
                                if (streamSession !== createdSession) return@launch
                                streamConnected = false
                                rfbReady = false
                                streamSession = null
                                liveBitmap = null
                                notice = reason.label
                                if (reason.shouldDropToWatch) {
                                    refreshStatus()
                                }
                            }
                        }

                        override fun onFailure(message: String) {
                            scope.launch {
                                if (streamSession !== createdSession) return@launch
                                val heldAtFailure = latestHoldingControl
                                pendingFrameSnapshot.set(null)
                                streamConnected = false
                                rfbReady = false
                                streamSession = null
                                error =
                                    if (heldAtFailure) {
                                        "$message（已保留人工控制租约，请重连画面或主动交还给 Agent）"
                                    } else {
                                        message
                                    }
                            }
                        }
                    },
            )
        createdSession = session
        streamSession = session
    }

    fun attachLiveStream() {
        if (busy) return
        busy = true
        error = null
        notice = null
        scope.launch {
            try {
                attachLiveStreamInternal()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (e: Exception) {
                error = e.message ?: "无法建立实时画面连接"
            } finally {
                busy = false
            }
        }
    }

    fun runAction(
        successMessage: String? = null,
        block: suspend () -> Unit,
    ) {
        if (busy) return
        busy = true
        error = null
        notice = null
        scope.launch {
            try {
                block()
                if (successMessage != null) notice = successMessage
                refreshStatus()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (e: Exception) {
                error = e.message ?: "操作失败"
            } finally {
                busy = false
            }
        }
    }

    ProfileSettingsLayout(
        title = "Bot 桌面画面",
        onBack = {
            releaseLeaseAndDisconnectOnExit()
            onBack()
        },
        refreshing = loading,
        onRefresh = {
            scope.launch {
                loading = true
                refreshStatus()
            }
        },
    ) {
        if (error != null) SettingsNoticeCard(error.orEmpty(), tone = HermesBadgeTone.Danger)
        if (notice != null) SettingsNoticeCard(notice.orEmpty(), tone = HermesBadgeTone.Success)

        val current = status
        if (loading && current == null) {
            SettingsProgress()
            return@ProfileSettingsLayout
        }
        if (current == null) return@ProfileSettingsLayout

        BotScreenLeaseBanner(
            status = current,
            iHoldControl = iHoldControl,
            otherHoldsControl = otherHoldsControl,
            streamConnected = streamConnected,
            frameBytesReceived = frameBytesReceived,
        )

        if (!current.supported) {
            SettingsNoticeCard("当前 Gateway 主机不支持 Bot Desktop（仅支持 Linux 主机或带桌面栈的沙盒镜像）。")
            return@ProfileSettingsLayout
        }

        if (!current.installed) {
            SettingsControlSection("未安装桌面环境") {
                if (current.missing.isNotEmpty()) {
                    Text(
                        "缺少组件：${current.missing.joinToString(", ")}",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                current.installCommand?.let { cmd ->
                    Text(
                        cmd,
                        style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                if (!current.inSandbox) {
                    Button(
                        enabled = !busy,
                        onClick = {
                            runAction("已开始在主机安装 Bot Desktop 依赖") {
                                client.installDesktop(beforeSend)
                            }
                        },
                    ) { Text("在 Gateway 主机安装") }
                }
                if (installLogs.isNotEmpty()) {
                    Text(
                        installLogs.takeLast(12).joinToString("\n"),
                        style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                    )
                }
            }
            return@ProfileSettingsLayout
        }

        current.imageSwitch?.let { pendingSwitch ->
            SettingsControlSection("沙盒桌面镜像切换待确认") {
                Text(
                    "${pendingSwitch.currentImage} → ${pendingSwitch.targetImage}",
                    fontWeight = FontWeight.Medium,
                )
                if (pendingSwitch.reason.isNotBlank()) {
                    Text(pendingSwitch.reason, style = MaterialTheme.typography.bodySmall)
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(
                        enabled = !busy,
                        onClick = {
                            runAction("已切换到桌面沙盒镜像") {
                                client.switchSandboxImage(approve = true, beforeSend = beforeSend)
                            }
                        },
                    ) { Text("同意切换") }
                    OutlinedButton(
                        enabled = !busy,
                        onClick = {
                            runAction("已保留当前沙盒镜像") {
                                client.switchSandboxImage(approve = false, beforeSend = beforeSend)
                            }
                        },
                    ) { Text("保持当前") }
                }
            }
        }

        val (remoteWidth, remoteHeight) = liveDimensions ?: current.dimensions
        val latestViewport by rememberUpdatedState(viewport)
        val latestCanvasSize by rememberUpdatedState(canvasSize)
        val borderColor =
            when {
                iHoldControl -> MaterialTheme.colorScheme.error
                otherHoldsControl -> MaterialTheme.colorScheme.tertiary
                else -> MaterialTheme.colorScheme.outlineVariant
            }

        Box(
            modifier =
                Modifier
                    .fillMaxWidth()
                    .aspectRatio(remoteWidth.toFloat() / remoteHeight.toFloat())
                    .clip(RoundedCornerShape(14.dp))
                    .background(Color(0xFF101318))
                    .border(width = if (lease.humanHasControl) 2.5.dp else 1.dp, color = borderColor, shape = RoundedCornerShape(14.dp))
                    .onSizeChanged { canvasSize = it }
                    .pointerInput(current.running, remoteWidth, remoteHeight) {
                        detectTransformGestures { _, pan, zoom, _ ->
                            val size = latestCanvasSize
                            viewport =
                                latestViewport.withTransform(
                                    zoomDelta = zoom,
                                    panX = pan.x,
                                    panY = pan.y,
                                    viewWidth = size.width.toFloat(),
                                    viewHeight = size.height.toFloat(),
                                )
                        }
                    }.pointerInput(streamSession, iHoldControl, remoteWidth, remoteHeight) {
                        detectTapGestures { offset ->
                            if (!iHoldControl) return@detectTapGestures
                            val session = streamSession ?: return@detectTapGestures
                            val size = latestCanvasSize
                            val point =
                                latestViewport.mapViewPointToRemote(
                                    viewX = offset.x,
                                    viewY = offset.y,
                                    viewWidth = size.width.toFloat(),
                                    viewHeight = size.height.toFloat(),
                                    remoteWidth = remoteWidth,
                                    remoteHeight = remoteHeight,
                                ) ?: return@detectTapGestures
                            session.sendPointer(buttonMask = 1, x = point.first, y = point.second)
                            session.sendPointer(buttonMask = 0, x = point.first, y = point.second)
                        }
                    },
            contentAlignment = Alignment.Center,
        ) {
            val activeBitmap = liveBitmap ?: thumbnailBitmap
            when {
                !current.running -> {
                    Text("Bot 桌面当前未运行", color = Color.White.copy(alpha = 0.78f))
                }
                thumbnail?.suppressedByHumanControl == true && liveBitmap == null && !streamConnected -> {
                    Text(
                        "人工接管期间缩略图已自动遮蔽以保护输入隐私",
                        color = Color.White.copy(alpha = 0.86f),
                        modifier = Modifier.padding(16.dp),
                    )
                }
                activeBitmap != null -> {
                    Image(
                        bitmap = activeBitmap,
                        contentDescription = "Bot 桌面画面",
                        contentScale = ContentScale.Fit,
                        modifier =
                            Modifier
                                .fillMaxSize()
                                .graphicsLayer {
                                    scaleX = viewport.scale
                                    scaleY = viewport.scale
                                    translationX = viewport.offsetX
                                    translationY = viewport.offsetY
                                },
                    )
                }
                streamConnected -> {
                    Text(
                        if (rfbReady) {
                            "实时画面等待帧更新（已接收 ${formatLocalModelBytes(frameBytesReceived)}）"
                        } else {
                            "正在完成 RFB 3.8 握手…"
                        },
                        color = Color.White.copy(alpha = 0.86f),
                    )
                }
                else -> {
                    Text("点击下方「连接实时画面」开始观看", color = Color.White.copy(alpha = 0.78f))
                }
            }
        }

        SettingsControlSection("控制与租约") {
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                if (!current.running) {
                    Button(
                        enabled = !busy && current.blocker == null,
                        onClick = {
                            runAction("Bot 桌面已启动") {
                                status = client.startDesktop(beforeSend)
                            }
                        },
                    ) { Text("启动桌面") }
                } else {
                    if (!streamConnected) {
                        Button(enabled = !busy, onClick = ::attachLiveStream) { Text("连接实时画面") }
                    } else {
                        OutlinedButton(enabled = !busy, onClick = ::disconnectStream) { Text("断开画面") }
                    }
                    if (!iHoldControl) {
                        FilledTonalButton(
                            enabled = !busy,
                            onClick = {
                                if (busy) return@FilledTonalButton
                                busy = true
                                error = null
                                notice = null
                                scope.launch {
                                    var freshViewerId: String? = null
                                    var acquiredViewerId: String? = null
                                    var acquireSucceeded = false
                                    var acquireDefinitivelyFailed = false
                                    try {
                                        if (client.rpcConnectionGeneration != viewerRpcGen) {
                                            activeViewerId = null
                                        }
                                        client.requireStreamReady()
                                        val freshGrant = client.observe(viewerId = activeViewerId, beforeSend = beforeSend)
                                        if (disposedFlag.get()) return@launch
                                        freshViewerId = freshGrant.viewerId
                                        activeViewerId = freshGrant.viewerId
                                        viewerRpcGen = client.rpcConnectionGeneration
                                        acquireInFlightViewerId.set(freshGrant.viewerId)
                                        val nextLease = client.acquireLease(freshGrant.viewerId, beforeSend = beforeSend)
                                        acquiredViewerId = freshGrant.viewerId
                                        acquireSucceeded = true
                                        if (disposedFlag.get()) {
                                            withContext(NonCancellable) {
                                                runCatching { client.releaseLease(viewerId = freshGrant.viewerId, force = false) }
                                            }
                                            return@launch
                                        }
                                        status = (status ?: freshGrant.status).copy(lease = nextLease)
                                        acquireInFlightViewerId.compareAndSet(freshGrant.viewerId, null)
                                        if (!streamConnected) {
                                            try {
                                                val updatedGrant = freshGrant.copy(status = freshGrant.status.copy(lease = nextLease))
                                                attachLiveStreamInternal(updatedGrant)
                                            } catch (attachError: Exception) {
                                                withContext(NonCancellable) {
                                                    runCatching {
                                                        client.releaseLease(viewerId = freshGrant.viewerId, force = false)
                                                    }
                                                    runCatching { status = client.fetchStatus(beforeSend) }
                                                }
                                                throw attachError
                                            }
                                        }
                                        notice = "已接管桌面控制权（Agent 已暂停操作）"
                                    } catch (cancelled: CancellationException) {
                                        if (disposedFlag.get() && acquiredViewerId != null) {
                                            withContext(NonCancellable) {
                                                runCatching { client.releaseLease(viewerId = acquiredViewerId, force = false) }
                                            }
                                        }
                                        throw cancelled
                                    } catch (e: Exception) {
                                        val apiErr = e as? ApiException
                                        var reconciledAcquired = false
                                        val uncertain =
                                            apiErr == null ||
                                                apiErr.maybeAccepted ||
                                                apiErr.httpCode == 0 ||
                                                apiErr.httpCode in setOf(408, 500, 502, 503, 504)
                                        if (disposedFlag.get()) {
                                            val releaseTarget = acquiredViewerId ?: freshViewerId?.takeIf { uncertain }
                                            if (releaseTarget != null) {
                                                withContext(NonCancellable) {
                                                    runCatching { client.releaseLease(viewerId = releaseTarget, force = false) }
                                                }
                                            }
                                        } else if (uncertain && freshViewerId != null && acquiredViewerId == null) {
                                            val reconciled =
                                                withContext(NonCancellable) {
                                                    runCatching { client.fetchStatus(beforeSend) }.getOrNull()
                                                }
                                            if (reconciled != null) {
                                                status = reconciled
                                                if (reconciled.lease.isHeldByViewer(freshViewerId)) {
                                                    acquireInFlightViewerId.compareAndSet(freshViewerId, null)
                                                    reconciledAcquired = true
                                                    error = null
                                                    notice = "已确认接管桌面控制权（Agent 已暂停操作）"
                                                }
                                            }
                                        } else if (!uncertain) {
                                            acquireDefinitivelyFailed = true
                                        }
                                        if (!reconciledAcquired) {
                                            error = e.message ?: "无法接管桌面控制权"
                                        }
                                    } finally {
                                        if (freshViewerId != null && (acquireSucceeded || acquireDefinitivelyFailed)) {
                                            acquireInFlightViewerId.compareAndSet(freshViewerId, null)
                                        }
                                        busy = false
                                    }
                                }
                            },
                        ) { Text("接管控制") }
                    } else {
                        Button(
                            enabled = !busy,
                            colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error),
                            onClick = {
                                runAction("已交还控制权给 Agent") {
                                    val nextLease = client.releaseLease(viewerId = currentViewerId, force = false, beforeSend = beforeSend)
                                    status = status?.copy(lease = nextLease)
                                }
                            },
                        ) { Text("交还给 Agent") }
                    }
                    OutlinedButton(
                        enabled = !busy,
                        onClick = {
                            if (otherHoldsControl) {
                                confirmForceStop = true
                            } else {
                                if (busy) return@OutlinedButton
                                busy = true
                                error = null
                                notice = null
                                scope.launch {
                                    try {
                                        disconnectStream()
                                        val outcome =
                                            performNormalDesktopStop(
                                                client = client,
                                                iHoldControl = iHoldControl,
                                                activeViewerId = currentViewerId,
                                                beforeSend = beforeSend,
                                            )
                                        outcome.status?.let { status = it }
                                        if (outcome.requiresForceConfirm) confirmForceStop = true
                                        notice = outcome.notice
                                        error = outcome.error
                                    } catch (cancelled: CancellationException) {
                                        throw cancelled
                                    } catch (e: Exception) {
                                        error = e.message ?: "停止桌面失败"
                                    } finally {
                                        busy = false
                                    }
                                }
                            }
                        },
                    ) { Text("停止桌面") }
                }
            }
            current.blocker?.let { blocker ->
                Text(blocker, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
            }
            if (current.running) {
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(onClick = {
                        viewport =
                            viewport.withTransform(
                                zoomDelta = 1.25f,
                                panX = 0f,
                                panY = 0f,
                                viewWidth = canvasSize.width.toFloat(),
                                viewHeight = canvasSize.height.toFloat(),
                            )
                    }) { Text("放大") }
                    OutlinedButton(onClick = {
                        viewport =
                            viewport.withTransform(
                                zoomDelta = 0.8f,
                                panX = 0f,
                                panY = 0f,
                                viewWidth = canvasSize.width.toFloat(),
                                viewHeight = canvasSize.height.toFloat(),
                            )
                    }) { Text("缩小") }
                    OutlinedButton(onClick = { viewport = viewport.reset() }) { Text("适应屏幕") }
                    TextButton(enabled = !busy, onClick = { scope.launch { refreshThumbnail() } }) { Text("刷新快照") }
                }
            }
            if (iHoldControl && streamConnected) {
                FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    listOf(
                        "Esc" to RFB_KEYSYM_ESCAPE,
                        "Tab" to RFB_KEYSYM_TAB,
                        "Enter" to RFB_KEYSYM_RETURN,
                        "退格" to RFB_KEYSYM_BACKSPACE,
                    ).forEach { (label, keysym) ->
                        OutlinedButton(onClick = { streamSession?.sendKeyTap(keysym) }) { Text(label) }
                    }
                }
            }
        }
    }

    if (confirmForceStop) {
        val currentStatus = status
        val targetSummary =
            buildList {
                currentStatus?.profile?.takeIf { it.isNotBlank() }?.let { add("Bot：$it") }
                currentStatus?.display?.takeIf { it.isNotBlank() }?.let { add("显示：$it") }
            }.joinToString(" · ").ifBlank { "当前 Bot 桌面" }
        val leaseSummary =
            currentStatus?.lease?.let { l -> "${l.holder.label} · epoch ${l.epoch}" } ?: "未知"
        AlertDialog(
            onDismissRequest = { confirmForceStop = false },
            title = { Text("强制停止被他人接管的桌面？") },
            text = {
                Text(
                    "目标：$targetSummary\n" +
                        "当前租约：$leaseSummary\n" +
                        "后果：强制停止将立即终止 Xvnc 会话并丢弃当前控制者的未保存界面。",
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    confirmForceStop = false
                    if (busy) return@TextButton
                    busy = true
                    error = null
                    notice = null
                    scope.launch {
                        try {
                            disconnectStream()
                            val outcome = performForceDesktopStop(client, beforeSend)
                            outcome.status?.let { status = it }
                            notice = outcome.notice
                            error = outcome.error
                        } catch (cancelled: CancellationException) {
                            throw cancelled
                        } catch (e: Exception) {
                            error = e.message ?: "强制停止桌面失败"
                        } finally {
                            busy = false
                        }
                    }
                }) { Text("强制停止", color = MaterialTheme.colorScheme.error) }
            },
            dismissButton = {
                TextButton(onClick = { confirmForceStop = false }) { Text("取消") }
            },
        )
    }
}

@Composable
private fun BotScreenLeaseBanner(
    status: BotDesktopStatus,
    iHoldControl: Boolean,
    otherHoldsControl: Boolean,
    streamConnected: Boolean,
    frameBytesReceived: Long,
) {
    val containerColor =
        when {
            iHoldControl -> MaterialTheme.colorScheme.errorContainer
            otherHoldsControl -> MaterialTheme.colorScheme.tertiaryContainer
            else -> MaterialTheme.colorScheme.surfaceContainerHigh
        }
    val contentColor =
        when {
            iHoldControl -> MaterialTheme.colorScheme.onErrorContainer
            otherHoldsControl -> MaterialTheme.colorScheme.onTertiaryContainer
            else -> MaterialTheme.colorScheme.onSurface
        }
    Surface(
        color = containerColor,
        contentColor = contentColor,
        shape = RoundedCornerShape(14.dp),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(Modifier.padding(horizontal = 14.dp, vertical = 10.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            val headline =
                when {
                    iHoldControl -> "你正在接管控制（Agent 无法操作或截屏）"
                    otherHoldsControl -> "其他人工观察者正在接管（仅观看模式）"
                    status.running -> "观看模式 · ${status.lease.holder.label}"
                    else -> "桌面未运行 · ${status.placement}"
                }
            Text(headline, fontWeight = FontWeight.SemiBold, style = MaterialTheme.typography.bodyMedium)
            val meta =
                buildList {
                    add(status.geometry)
                    status.display?.let(::add)
                    add(if (status.inSandbox) status.placement else "Gateway 主机")
                    if (streamConnected) add("RFB 在线 (${formatLocalModelBytes(frameBytesReceived)})")
                }.joinToString(" · ")
            Text(meta, style = MaterialTheme.typography.bodySmall)
        }
    }
}
