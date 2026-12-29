package app.hermes.android

import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.PersistableBundle
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.sizeIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Checkbox
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import app.hermes.android.designsystem.HermesSegmentedControl
import app.hermes.android.designsystem.HermesShimmerBox
import app.hermes.android.designsystem.HermesShimmerList
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import java.util.Locale

/**
 * Pure-Kotlin ISO/IEC 18004 QR Code matrix encoder (Byte mode, Error Correction Level L,
 * Versions 1..15, supporting up to 520 UTF-8 bytes — covering both Telegram deep links and
 * WhatsApp pairing QR payloads without requiring external native/ZXing dependencies).
 */
@Immutable
internal data class QrCodeMatrix(
    val version: Int,
    val size: Int,
    val modules: BooleanArray,
) {
    fun isDark(
        row: Int,
        col: Int,
    ): Boolean = modules[row * size + col]

    override fun equals(other: Any?): Boolean =
        other is QrCodeMatrix && version == other.version && size == other.size && modules.contentEquals(other.modules)

    override fun hashCode(): Int = 31 * (31 * version + size) + modules.contentHashCode()
}

internal object QrCodeEncoder {
    private data class VersionSpec(
        val version: Int,
        val totalDataCodewords: Int,
        val ecCodewordsPerBlock: Int,
        val group1Blocks: Int,
        val group1DataCw: Int,
        val group2Blocks: Int,
        val group2DataCw: Int,
        val alignmentCenters: IntArray,
    )

    // Exact ISO/IEC 18004 EC Level L block specs for Versions 1..15.
    private val specs: List<VersionSpec> =
        listOf(
            VersionSpec(1, 19, 7, 1, 19, 0, 0, intArrayOf()),
            VersionSpec(2, 34, 10, 1, 34, 0, 0, intArrayOf(6, 18)),
            VersionSpec(3, 55, 15, 1, 55, 0, 0, intArrayOf(6, 22)),
            VersionSpec(4, 80, 20, 1, 80, 0, 0, intArrayOf(6, 26)),
            VersionSpec(5, 108, 26, 1, 108, 0, 0, intArrayOf(6, 30)),
            VersionSpec(6, 136, 18, 2, 68, 0, 0, intArrayOf(6, 34)),
            VersionSpec(7, 156, 20, 2, 78, 0, 0, intArrayOf(6, 22, 38)),
            VersionSpec(8, 194, 24, 2, 97, 0, 0, intArrayOf(6, 24, 42)),
            VersionSpec(9, 232, 30, 2, 116, 0, 0, intArrayOf(6, 26, 46)),
            VersionSpec(10, 274, 18, 2, 68, 2, 69, intArrayOf(6, 28, 50)),
            VersionSpec(11, 324, 20, 4, 81, 0, 0, intArrayOf(6, 30, 54)),
            VersionSpec(12, 370, 24, 2, 92, 2, 93, intArrayOf(6, 32, 58)),
            VersionSpec(13, 428, 26, 4, 107, 0, 0, intArrayOf(6, 34, 62)),
            VersionSpec(14, 461, 30, 3, 115, 1, 116, intArrayOf(6, 26, 46, 66)),
            VersionSpec(15, 523, 22, 5, 87, 1, 88, intArrayOf(6, 26, 48, 70)),
        )

    private val gfExp = IntArray(512)
    private val gfLog = IntArray(256)

    init {
        var x = 1
        for (i in 0 until 255) {
            gfExp[i] = x
            gfLog[x] = i
            x = x shl 1
            if (x >= 256) x = x xor 0x11D
        }
        for (i in 255 until 512) gfExp[i] = gfExp[i - 255]
    }

    private fun gfMul(
        a: Int,
        b: Int,
    ): Int = if (a == 0 || b == 0) 0 else gfExp[gfLog[a] + gfLog[b]]

    private fun rsGeneratorPoly(degree: Int): IntArray {
        var poly = intArrayOf(1)
        for (i in 0 until degree) {
            val next = IntArray(poly.size + 1)
            val factor = gfExp[i]
            for (j in poly.indices) {
                next[j] = next[j] xor poly[j]
                next[j + 1] = next[j + 1] xor gfMul(poly[j], factor)
            }
            poly = next
        }
        return poly
    }

    private fun rsComputeRemainder(
        data: ByteArray,
        ecLen: Int,
    ): ByteArray {
        val gen = rsGeneratorPoly(ecLen)
        val rem = IntArray(ecLen)
        for (b in data) {
            val factor = (b.toInt() and 0xFF) xor rem[0]
            System.arraycopy(rem, 1, rem, 0, ecLen - 1)
            rem[ecLen - 1] = 0
            if (factor != 0) {
                for (j in 0 until ecLen) {
                    rem[j] = rem[j] xor gfMul(gen[j + 1], factor)
                }
            }
        }
        return ByteArray(ecLen) { rem[it].toByte() }
    }

    fun encode(payload: String): QrCodeMatrix {
        val raw = payload.encodeToByteArray()
        require(raw.isNotEmpty()) { "QR 内容不能为空" }
        val spec =
            specs.firstOrNull { candidate ->
                val countBits = if (candidate.version < 10) 8 else 16
                val neededBits = 4 + countBits + raw.size * 8
                neededBits <= candidate.totalDataCodewords * 8
            } ?: throw IllegalArgumentException("QR 载荷超出支持长度上限 (${raw.size} 字节)")

        val bits = ArrayList<Boolean>(spec.totalDataCodewords * 8)

        fun appendBits(
            value: Int,
            count: Int,
        ) {
            for (shift in count - 1 downTo 0) {
                bits.add(((value ushr shift) and 1) != 0)
            }
        }

        // Mode indicator: Byte mode = 0100
        appendBits(0b0100, 4)
        appendBits(raw.size, if (spec.version < 10) 8 else 16)
        for (b in raw) appendBits(b.toInt() and 0xFF, 8)
        // Terminator (up to 4 zero bits)
        val capacityBits = spec.totalDataCodewords * 8
        repeat(minOf(4, capacityBits - bits.size)) { bits.add(false) }
        while (bits.size % 8 != 0) bits.add(false)
        // Pad codewords 0xEC, 0x11 alternating
        var padIndex = 0
        while (bits.size < capacityBits) {
            appendBits(if (padIndex % 2 == 0) 0xEC else 0x11, 8)
            padIndex++
        }
        val dataBytes =
            ByteArray(spec.totalDataCodewords) { byteIdx ->
                var v = 0
                for (b in 0 until 8) {
                    v = (v shl 1) or (if (bits[byteIdx * 8 + b]) 1 else 0)
                }
                v.toByte()
            }

        // Split into RS blocks & interleave
        val dataBlocks = ArrayList<ByteArray>(spec.group1Blocks + spec.group2Blocks)
        val ecBlocks = ArrayList<ByteArray>(spec.group1Blocks + spec.group2Blocks)
        var offset = 0
        repeat(spec.group1Blocks) {
            val block = dataBytes.copyOfRange(offset, offset + spec.group1DataCw)
            offset += spec.group1DataCw
            dataBlocks.add(block)
            ecBlocks.add(rsComputeRemainder(block, spec.ecCodewordsPerBlock))
        }
        repeat(spec.group2Blocks) {
            val block = dataBytes.copyOfRange(offset, offset + spec.group2DataCw)
            offset += spec.group2DataCw
            dataBlocks.add(block)
            ecBlocks.add(rsComputeRemainder(block, spec.ecCodewordsPerBlock))
        }
        val maxDataCw = maxOf(spec.group1DataCw, spec.group2DataCw)
        val interleaved = ArrayList<Byte>(dataBytes.size + ecBlocks.size * spec.ecCodewordsPerBlock)
        for (i in 0 until maxDataCw) {
            for (block in dataBlocks) {
                if (i < block.size) interleaved.add(block[i])
            }
        }
        for (i in 0 until spec.ecCodewordsPerBlock) {
            for (ec in ecBlocks) interleaved.add(ec[i])
        }

        val size = spec.version * 4 + 17
        val baseModules = BooleanArray(size * size)
        val isFunction = BooleanArray(size * size)

        fun setFunction(
            r: Int,
            c: Int,
            dark: Boolean,
        ) {
            baseModules[r * size + c] = dark
            isFunction[r * size + c] = true
        }

        // Timing patterns
        for (i in 0 until size) {
            setFunction(6, i, i % 2 == 0)
            setFunction(i, 6, i % 2 == 0)
        }

        // Finder patterns + separators
        fun drawFinder(
            top: Int,
            left: Int,
        ) {
            for (dr in -1..7) {
                for (dc in -1..7) {
                    val r = top + dr
                    val c = left + dc
                    if (r !in 0 until size || c !in 0 until size) continue
                    val dark =
                        dr in 0..6 &&
                            dc in 0..6 &&
                            (dr == 0 || dr == 6 || dc == 0 || dc == 6 || (dr in 2..4 && dc in 2..4))
                    setFunction(r, c, dark)
                }
            }
        }
        drawFinder(0, 0)
        drawFinder(0, size - 7)
        drawFinder(size - 7, 0)

        // Alignment patterns
        for (cy in spec.alignmentCenters) {
            for (cx in spec.alignmentCenters) {
                val overlapsFinder =
                    (cy <= 8 && cx <= 8) || (cy <= 8 && cx >= size - 9) || (cy >= size - 9 && cx <= 8)
                if (overlapsFinder) continue
                for (dr in -2..2) {
                    for (dc in -2..2) {
                        val dist = maxOf(kotlin.math.abs(dr), kotlin.math.abs(dc))
                        setFunction(cy + dr, cx + dc, dist != 1)
                    }
                }
            }
        }

        // Reserve format info areas & dark module
        for (i in 0..8) {
            if (i != 6) {
                isFunction[8 * size + i] = true
                isFunction[i * size + 8] = true
            }
        }
        for (i in 0 until 8) {
            isFunction[8 * size + (size - 1 - i)] = true
            isFunction[(size - 1 - i) * size + 8] = true
        }
        setFunction(size - 8, 8, true)

        // Version information (V >= 7)
        if (spec.version >= 7) {
            val vBits = computeVersionBits(spec.version)
            for (i in 0 until 18) {
                val dark = ((vBits ushr i) and 1) != 0
                val a = size - 11 + (i % 3)
                val b = i / 3
                setFunction(b, a, dark)
                setFunction(a, b, dark)
            }
        }

        // Place data bits in upward/downward 2-column zigzag
        var bitCursor = 0
        val totalBits = interleaved.size * 8
        var col = size - 1
        var upward = true
        while (col > 0) {
            if (col == 6) col--
            for (step in 0 until size) {
                val r = if (upward) size - 1 - step else step
                for (dx in 0..1) {
                    val c = col - dx
                    if (!isFunction[r * size + c]) {
                        val dark =
                            if (bitCursor < totalBits) {
                                val b = interleaved[bitCursor / 8].toInt() and 0xFF
                                ((b ushr (7 - (bitCursor % 8))) and 1) != 0
                            } else {
                                false
                            }
                        baseModules[r * size + c] = dark
                        bitCursor++
                    }
                }
            }
            upward = !upward
            col -= 2
        }

        // Evaluate all 8 masks and choose lowest penalty
        var bestPenalty = Int.MAX_VALUE
        var bestMatrix = baseModules
        for (mask in 0 until 8) {
            val candidate = baseModules.copyOf()
            for (r in 0 until size) {
                for (c in 0 until size) {
                    if (!isFunction[r * size + c] && maskMatches(mask, r, c)) {
                        candidate[r * size + c] = !candidate[r * size + c]
                    }
                }
            }
            writeFormatBits(candidate, size, mask)
            val penalty = computePenalty(candidate, size)
            if (penalty < bestPenalty) {
                bestPenalty = penalty
                bestMatrix = candidate
            }
        }
        return QrCodeMatrix(version = spec.version, size = size, modules = bestMatrix)
    }

    private fun maskMatches(
        mask: Int,
        r: Int,
        c: Int,
    ): Boolean =
        when (mask) {
            0 -> (r + c) % 2 == 0
            1 -> r % 2 == 0
            2 -> c % 3 == 0
            3 -> (r + c) % 3 == 0
            4 -> ((r / 2) + (c / 3)) % 2 == 0
            5 -> ((r * c) % 2) + ((r * c) % 3) == 0
            6 -> (((r * c) % 2) + ((r * c) % 3)) % 2 == 0
            else -> (((r + c) % 2) + ((r * c) % 3)) % 2 == 0
        }

    // EC Level L format indicator = 01 (binary)
    private fun computeFormatBits(mask: Int): Int {
        val data = (0b01 shl 3) or mask
        var rem = data shl 10
        for (bit in 14 downTo 10) {
            if (((rem ushr bit) and 1) != 0) {
                rem = rem xor (0x537 shl (bit - 10))
            }
        }
        return ((data shl 10) or rem) xor 0x5412
    }

    private fun computeVersionBits(version: Int): Int {
        var rem = version shl 12
        for (bit in 17 downTo 12) {
            if (((rem ushr bit) and 1) != 0) {
                rem = rem xor (0x1F25 shl (bit - 12))
            }
        }
        return (version shl 12) or rem
    }

    private fun writeFormatBits(
        modules: BooleanArray,
        size: Int,
        mask: Int,
    ) {
        val bits = computeFormatBits(mask)
        for (i in 0..5) modules[i * size + 8] = ((bits ushr i) and 1) != 0
        modules[7 * size + 8] = ((bits ushr 6) and 1) != 0
        modules[8 * size + 8] = ((bits ushr 7) and 1) != 0
        modules[8 * size + 7] = ((bits ushr 8) and 1) != 0
        for (i in 9..14) modules[8 * size + (14 - i)] = ((bits ushr i) and 1) != 0

        for (i in 0..7) modules[8 * size + (size - 1 - i)] = ((bits ushr i) and 1) != 0
        for (i in 8..14) modules[(size - 15 + i) * size + 8] = ((bits ushr i) and 1) != 0
    }

    private fun computePenalty(
        m: BooleanArray,
        size: Int,
    ): Int {
        var penalty = 0
        // Rule 1: adjacent runs >= 5 in rows and cols
        for (r in 0 until size) {
            var runColor = m[r * size]
            var runLen = 1
            for (c in 1 until size) {
                if (m[r * size + c] == runColor) {
                    runLen++
                } else {
                    if (runLen >= 5) penalty += 3 + (runLen - 5)
                    runColor = m[r * size + c]
                    runLen = 1
                }
            }
            if (runLen >= 5) penalty += 3 + (runLen - 5)
        }
        for (c in 0 until size) {
            var runColor = m[c]
            var runLen = 1
            for (r in 1 until size) {
                if (m[r * size + c] == runColor) {
                    runLen++
                } else {
                    if (runLen >= 5) penalty += 3 + (runLen - 5)
                    runColor = m[r * size + c]
                    runLen = 1
                }
            }
            if (runLen >= 5) penalty += 3 + (runLen - 5)
        }
        // Rule 2: 2x2 blocks
        for (r in 0 until size - 1) {
            for (c in 0 until size - 1) {
                val color = m[r * size + c]
                if (color == m[r * size + c + 1] && color == m[(r + 1) * size + c] && color == m[(r + 1) * size + c + 1]) {
                    penalty += 3
                }
            }
        }
        return penalty
    }
}

@Composable
internal fun QrCodeMatrixView(
    payload: String,
    modifier: Modifier = Modifier,
) {
    val matrix = remember(payload) { runCatching { QrCodeEncoder.encode(payload) }.getOrNull() }
    if (matrix == null) {
        SettingsNoticeCard("无法生成二维码，请使用下方链接继续操作。", tone = HermesBadgeTone.Warning)
        return
    }
    Box(
        modifier =
            modifier
                .sizeIn(maxWidth = 240.dp, maxHeight = 240.dp)
                .aspectRatio(1f)
                .clip(RoundedCornerShape(16.dp))
                .background(Color.White)
                .padding(12.dp)
                .testTag("qr-code-matrix"),
        contentAlignment = Alignment.Center,
    ) {
        Canvas(modifier = Modifier.fillMaxWidth().aspectRatio(1f)) {
            val quiet = 4
            val total = matrix.size + quiet * 2
            val cell = size.minDimension / total.toFloat()
            val offsetX = (size.width - cell * total) / 2f
            val offsetY = (size.height - cell * total) / 2f
            for (r in 0 until matrix.size) {
                for (c in 0 until matrix.size) {
                    if (matrix.isDark(r, c)) {
                        drawRect(
                            color = Color.Black,
                            topLeft = Offset(offsetX + (c + quiet) * cell, offsetY + (r + quiet) * cell),
                            size = Size(cell + 0.5f, cell + 0.5f),
                        )
                    }
                }
            }
        }
    }
}

/**
 * Native **Telegram Quick Setup** bottom sheet (Section P):
 * 1. `POST /api/messaging/telegram/onboarding/start`
 * 2. Renders real scannable QR code + one-tap Telegram deep link launch + 2s status polling (`GET .../{pairing_id}`)
 * 3. On `ready`: pre-fills `owner_user_id`, allows editing numeric allowlist, applies (`POST .../apply`)
 * 4. Cancels cleanly via `DELETE .../{pairing_id}` if dismissed before applying.
 */
@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
internal fun TelegramQuickSetupSheet(
    client: MessagingChannelsClient,
    profile: String?,
    onDismiss: () -> Unit,
    onCompleted: (OnboardingApplyResult) -> Unit,
    beforeWrite: () -> Unit = {},
    pendingApplyPairingIds: Set<String> = emptySet(),
    onPendingApplyPairingIdsChange: ((Set<String>) -> Unit)? = null,
) {
    SelfAppControlGuard.ProtectScreen()
    ProtectSetupSecrets(active = true)
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    var botName by rememberSaveable { mutableStateOf("Hermes Agent") }
    var session by remember { mutableStateOf<TelegramOnboardingSession?>(null) }
    var pollState by remember { mutableStateOf<TelegramOnboardingPollState?>(null) }
    val allowedUserIds = remember { mutableStateListOf<String>() }
    var newUserIdInput by rememberSaveable { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var applyResult by remember { mutableStateOf<OnboardingApplyResult?>(null) }
    var localPendingApplyIds by rememberSaveable(stateSaver = pendingPairingIdsSaver) { mutableStateOf(emptySet()) }
    val effectivePendingApplyIds = if (onPendingApplyPairingIdsChange != null) pendingApplyPairingIds else localPendingApplyIds
    val updatePendingApplyIds: (Set<String>) -> Unit = { next ->
        if (onPendingApplyPairingIdsChange != null) {
            onPendingApplyPairingIdsChange(next)
        } else {
            localPendingApplyIds = next
        }
    }
    var pollNonce by remember { mutableIntStateOf(0) }
    val pairingGuard =
        remember(profile) {
            OnboardingPairingCleanupGuard().also { it.restorePendingUncertainIds(effectivePendingApplyIds) }
        }
    LaunchedEffect(pairingGuard, effectivePendingApplyIds) {
        pairingGuard.restorePendingUncertainIds(effectivePendingApplyIds)
    }

    val telegramPendingApplyIds by rememberUpdatedState(effectivePendingApplyIds)
    DisposableEffect(pairingGuard) {
        onDispose { pairingGuard.dispose() }
    }

    // Cancel unapplied pairing session at most once across manual cancel and sheet disposal.
    // Never fire DELETE for an unconfirmed pairing ID whose apply may already have succeeded.
    DisposableEffect(pairingGuard, session?.pairingId) {
        val activeId = session?.pairingId
        onDispose {
            if (activeId !in telegramPendingApplyIds &&
                !pairingGuard.isPendingUncertain(activeId) &&
                pairingGuard.claimCancel(activeId)
            ) {
                val idToCancel = requireNotNull(activeId)
                CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
                    runCatching { client.cancelTelegramOnboarding(idToCancel) }
                }
            }
        }
    }

    // Automatic 2s polling while waiting for Telegram confirmation.
    LaunchedEffect(session?.pairingId, pollNonce) {
        val pairingId = session?.pairingId ?: return@LaunchedEffect
        while (isActive) {
            if (!pairingGuard.canAcceptPoll(pairingId)) break
            try {
                val state = client.pollTelegramOnboarding(pairingId)
                if (!pairingGuard.canAcceptPoll(pairingId)) break
                pollState = state
                when (state) {
                    is TelegramOnboardingPollState.Ready -> {
                        state.ownerUserId?.takeIf { it.isNotBlank() && it !in allowedUserIds }?.let {
                            allowedUserIds.add(it)
                        }
                        break
                    }
                    is TelegramOnboardingPollState.Expired,
                    is TelegramOnboardingPollState.NotFound,
                    -> break
                    is TelegramOnboardingPollState.Waiting -> delay(2000L)
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                if (!pairingGuard.canAcceptPoll(pairingId)) break
                error = failure.message ?: "轮询 Telegram 配置状态失败"
                delay(resolveOnboardingPollRetryDelayMs(failure))
            }
        }
    }

    fun startPairing() {
        if (busy) return
        val startGen = pairingGuard.nextStartToken()
        busy = true
        error = null
        scope.launch {
            try {
                beforeWrite()
                val started = client.startTelegramOnboarding(botName)
                if (!pairingGuard.acceptStarted(startGen, started.pairingId)) {
                    if (pairingGuard.claimCancel(started.pairingId)) {
                        CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
                            runCatching { client.cancelTelegramOnboarding(started.pairingId) }
                        }
                    }
                    return@launch
                }
                pollState = null
                applyResult = null
                allowedUserIds.clear()
                session = started
                pollNonce++
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                error = failure.message ?: "启动 Telegram 快速配置失败"
            } finally {
                busy = false
            }
        }
    }

    val scheme = MaterialTheme.colorScheme
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        containerColor = scheme.surfaceContainerHigh,
        contentColor = scheme.onSurface,
        shape = RoundedCornerShape(topStart = 28.dp, topEnd = 28.dp),
        dragHandle = { HermesBottomSheetHandle() },
    ) {
        SecureDialogWindowEffect()
        Column(
            modifier =
                Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState())
                    .navigationBarsPadding()
                    .padding(horizontal = 16.dp, vertical = 8.dp)
                    .testTag("telegram-quick-setup-sheet"),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text(
                text = "Telegram 快速配置",
                style = MaterialTheme.typography.titleLarge,
                fontWeight = FontWeight.SemiBold,
            )
            error?.let { SettingsNoticeCard(it, tone = HermesBadgeTone.Danger) }
            if (busy) HermesShimmerBox(modifier = Modifier.fillMaxWidth().height(6.dp))

            val applied = applyResult
            if (applied != null && applied.ok) {
                SettingsNoticeCard(
                    text =
                        buildString {
                            append("Telegram Bot 配置已保存")
                            applied.botUsername?.let { append("（@$it）") }
                            append(if (applied.needsRestart) "。请重启网关以生效。" else "，网关正在热重启生效。")
                        },
                    tone = if (applied.needsRestart) HermesBadgeTone.Warning else HermesBadgeTone.Success,
                )
                HermesButton(
                    text = "完成",
                    onClick = {
                        onCompleted(applied)
                        onDismiss()
                    },
                    modifier = Modifier.fillMaxWidth(),
                )
                Spacer(Modifier.height(8.dp))
                return@Column
            }

            val currentSession = session
            val currentPoll = pollState
            when {
                currentSession == null -> {
                    Text(
                        text = "在本机打开 Telegram 或扫码完成绑定",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    OutlinedTextField(
                        value = botName,
                        onValueChange = { botName = it },
                        label = { Text("Bot 显示名称") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    HermesButton(
                        text = "开始快速配置",
                        enabled = !busy && botName.isNotBlank(),
                        onClick = ::startPairing,
                        modifier = Modifier.fillMaxWidth().testTag("telegram-setup-start"),
                    )
                }
                currentPoll is TelegramOnboardingPollState.Expired || currentPoll is TelegramOnboardingPollState.NotFound -> {
                    val msg =
                        when (currentPoll) {
                            is TelegramOnboardingPollState.Expired -> currentPoll.message
                            is TelegramOnboardingPollState.NotFound -> currentPoll.message
                            else -> "配对已失效"
                        }
                    SettingsNoticeCard(msg, tone = HermesBadgeTone.Warning)
                    HermesButton(
                        text = "重新发起配对",
                        enabled = !busy,
                        onClick = ::startPairing,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
                currentPoll is TelegramOnboardingPollState.Ready -> {
                    SettingsNoticeCard(
                        text =
                            buildString {
                                append("已检测到 Telegram Bot")
                                currentPoll.botUsername?.let { append(" @$it") }
                                append("！请确认允许与 Bot 对话的 Telegram 数字用户 ID。")
                            },
                        tone = HermesBadgeTone.Success,
                    )
                    if (allowedUserIds.isNotEmpty()) {
                        FlowRow(
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            allowedUserIds.forEach { uid ->
                                HermesFilterChip(
                                    label = "$uid ×",
                                    selected = true,
                                    onClick = { allowedUserIds.remove(uid) },
                                )
                            }
                        }
                    }
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        OutlinedTextField(
                            value = newUserIdInput,
                            onValueChange = { newUserIdInput = it },
                            label = { Text("添加允许的数字 User ID") },
                            singleLine = true,
                            modifier = Modifier.weight(1f),
                        )
                        HermesButton(
                            text = "添加",
                            style = HermesButtonStyle.Tonal,
                            enabled = newUserIdInput.trim().all(Char::isDigit) && newUserIdInput.isNotBlank(),
                            onClick = {
                                val clean = newUserIdInput.trim()
                                if (clean.isNotEmpty() && clean !in allowedUserIds) allowedUserIds.add(clean)
                                newUserIdInput = ""
                            },
                        )
                    }
                    val isPendingApply =
                        currentSession.pairingId in effectivePendingApplyIds ||
                            pairingGuard.isPendingUncertain(currentSession.pairingId)
                    if (isPendingApply) {
                        SettingsNoticeCard(
                            text = "配置可能已写入服务端并触发重启，未收到明确回执；请刷新渠道列表核对是否已生效，系统不会自动重发。",
                            tone = HermesBadgeTone.Warning,
                        )
                        HermesButton(
                            text = "重新发起配对",
                            style = HermesButtonStyle.Tonal,
                            enabled = !busy,
                            onClick = ::startPairing,
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                    HermesButton(
                        text = "保存并应用到网关",
                        enabled = !busy && allowedUserIds.isNotEmpty() && !isPendingApply,
                        modifier = Modifier.fillMaxWidth().testTag("telegram-setup-apply"),
                        onClick = {
                            if (busy || isPendingApply) return@HermesButton
                            if (!pairingGuard.beginApply(currentSession.pairingId)) return@HermesButton
                            updatePendingApplyIds(pairingGuard.pendingUncertainIds())
                            busy = true
                            error = null
                            scope.launch {
                                var appliedOk = false
                                var retainUncertain = true
                                try {
                                    beforeWrite()
                                    val res =
                                        client.applyTelegramOnboarding(
                                            pairingId = currentSession.pairingId,
                                            allowedUserIds = allowedUserIds.toList(),
                                            profile = profile,
                                        )
                                    if (!res.ok) {
                                        error = "服务端未确认保存 Telegram 配置，请刷新渠道列表核对。"
                                    } else {
                                        appliedOk = true
                                        retainUncertain = false
                                        applyResult = res
                                    }
                                } catch (cancelled: CancellationException) {
                                    throw cancelled
                                } catch (failure: Exception) {
                                    retainUncertain = shouldRetainPendingOnboardingApply(failure)
                                    error = failure.message ?: "保存 Telegram 配置失败"
                                } finally {
                                    pairingGuard.endApply(
                                        currentSession.pairingId,
                                        ok = appliedOk,
                                        retainUncertain = retainUncertain,
                                    )
                                    updatePendingApplyIds(pairingGuard.pendingUncertainIds())
                                    busy = false
                                }
                            }
                        },
                    )
                }
                else -> {
                    Column(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        QrCodeMatrixView(payload = currentSession.qrPayload)
                        if (currentSession.suggestedUsername.isNotBlank()) {
                            Text(
                                text = "建议用户名：@${currentSession.suggestedUsername}",
                                style = MaterialTheme.typography.labelMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        Text(
                            text = "等待在 Telegram 中确认创建（自动轮询中...）",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.primary,
                        )
                    }
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        HermesButton(
                            text = "在 Telegram 中打开",
                            leadingIcon = AppIconName.Browser,
                            modifier = Modifier.weight(1f).testTag("telegram-open-deeplink"),
                            onClick = {
                                if (!openTelegramDeepLink(context, currentSession.deepLink)) {
                                    error = "未能打开 Telegram 链接，请复制链接或扫码继续。"
                                }
                            },
                        )
                        HermesButton(
                            text = "复制链接",
                            style = HermesButtonStyle.Tonal,
                            leadingIcon = AppIconName.Copy,
                            onClick = { copyToClipboard(context, "Telegram 配对链接", currentSession.deepLink) },
                        )
                    }
                    HermesButton(
                        text = "取消本次配对",
                        style = HermesButtonStyle.Text,
                        destructive = true,
                        modifier = Modifier.fillMaxWidth(),
                        onClick = {
                            if (pairingGuard.claimCancel(currentSession.pairingId)) {
                                CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
                                    runCatching { client.cancelTelegramOnboarding(currentSession.pairingId) }
                                }
                            }
                            session = null
                            pollState = null
                        },
                    )
                }
            }
            Spacer(Modifier.height(8.dp))
        }
    }
}

/**
 * Native **WhatsApp QR Onboarding** bottom sheet (Section P):
 * `POST /api/messaging/whatsapp/onboarding/start`, 2s poll `GET .../{pairing_id}`,
 * real QR rendering, `POST .../apply`, and `DELETE .../{pairing_id}` cancellation cleanup.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun WhatsAppQuickSetupSheet(
    client: MessagingChannelsClient,
    profile: String?,
    onDismiss: () -> Unit,
    onCompleted: (OnboardingApplyResult) -> Unit,
    beforeWrite: () -> Unit = {},
    pendingApplyPairingIds: Set<String> = emptySet(),
    onPendingApplyPairingIdsChange: ((Set<String>) -> Unit)? = null,
) {
    SelfAppControlGuard.ProtectScreen()
    ProtectSetupSecrets(active = true)
    val scope = rememberCoroutineScope()
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    var modeIndex by rememberSaveable { mutableIntStateOf(0) } // 0 = bot, 1 = self-chat
    var allowedUsers by rememberSaveable { mutableStateOf("") }
    var resetSession by rememberSaveable { mutableStateOf(false) }
    var state by remember { mutableStateOf<WhatsAppOnboardingState?>(null) }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var applyResult by remember { mutableStateOf<OnboardingApplyResult?>(null) }
    var localPendingApplyIds by rememberSaveable(stateSaver = pendingPairingIdsSaver) { mutableStateOf(emptySet()) }
    val effectivePendingApplyIds = if (onPendingApplyPairingIdsChange != null) pendingApplyPairingIds else localPendingApplyIds
    val updatePendingApplyIds: (Set<String>) -> Unit = { next ->
        if (onPendingApplyPairingIdsChange != null) {
            onPendingApplyPairingIdsChange(next)
        } else {
            localPendingApplyIds = next
        }
    }
    var pollNonce by remember { mutableIntStateOf(0) }
    val pairingGuard =
        remember(profile) {
            OnboardingPairingCleanupGuard().also { it.restorePendingUncertainIds(effectivePendingApplyIds) }
        }
    LaunchedEffect(pairingGuard, effectivePendingApplyIds) {
        pairingGuard.restorePendingUncertainIds(effectivePendingApplyIds)
    }

    val selectedMode = if (modeIndex == 0) "bot" else "self-chat"

    val whatsAppPendingApplyIds by rememberUpdatedState(effectivePendingApplyIds)
    DisposableEffect(pairingGuard) {
        onDispose { pairingGuard.dispose() }
    }

    DisposableEffect(pairingGuard, state?.pairingId) {
        val activeId = state?.pairingId?.takeIf(String::isNotBlank)
        onDispose {
            if (activeId !in whatsAppPendingApplyIds &&
                !pairingGuard.isPendingUncertain(activeId) &&
                pairingGuard.claimCancel(activeId)
            ) {
                val idToCancel = requireNotNull(activeId)
                CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
                    runCatching { client.cancelWhatsAppOnboarding(idToCancel) }
                }
            }
        }
    }

    LaunchedEffect(state?.pairingId, pollNonce) {
        val pairingId = state?.pairingId?.takeIf(String::isNotBlank) ?: return@LaunchedEffect
        while (isActive) {
            if (!pairingGuard.canAcceptPoll(pairingId)) break
            val current = state
            if (current != null && current.isTerminal) break
            delay(2000L)
            if (!pairingGuard.canAcceptPoll(pairingId)) break
            try {
                val next = client.pollWhatsAppOnboarding(pairingId)
                if (!pairingGuard.canAcceptPoll(pairingId)) break
                state = next
                if (next.isTerminal) break
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                if (!pairingGuard.canAcceptPoll(pairingId)) break
                error = failure.message ?: "轮询 WhatsApp 绑定状态失败"
                delay(resolveOnboardingPollRetryDelayMs(failure))
            }
        }
    }

    fun startWhatsApp() {
        if (busy) return
        val startGen = pairingGuard.nextStartToken()
        busy = true
        error = null
        scope.launch {
            try {
                beforeWrite()
                val started =
                    client.startWhatsAppOnboarding(
                        mode = selectedMode,
                        allowedUsers = allowedUsers,
                        profile = profile,
                        resetSession = resetSession,
                    )
                if (!pairingGuard.acceptStarted(startGen, started.pairingId)) {
                    if (pairingGuard.claimCancel(started.pairingId)) {
                        CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
                            runCatching { client.cancelWhatsAppOnboarding(started.pairingId) }
                        }
                    }
                    return@launch
                }
                applyResult = null
                state = started
                pollNonce++
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                error = failure.message ?: "启动 WhatsApp 扫码绑定失败"
            } finally {
                busy = false
            }
        }
    }

    val scheme = MaterialTheme.colorScheme
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        containerColor = scheme.surfaceContainerHigh,
        contentColor = scheme.onSurface,
        shape = RoundedCornerShape(topStart = 28.dp, topEnd = 28.dp),
        dragHandle = { HermesBottomSheetHandle() },
    ) {
        SecureDialogWindowEffect()
        Column(
            modifier =
                Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState())
                    .navigationBarsPadding()
                    .padding(horizontal = 16.dp, vertical = 8.dp)
                    .testTag("whatsapp-quick-setup-sheet"),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text(
                text = "WhatsApp 扫码绑定",
                style = MaterialTheme.typography.titleLarge,
                fontWeight = FontWeight.SemiBold,
            )
            error?.let { SettingsNoticeCard(it, tone = HermesBadgeTone.Danger) }
            if (busy) HermesShimmerBox(modifier = Modifier.fillMaxWidth().height(6.dp))

            val applied = applyResult
            if (applied != null && applied.ok) {
                SettingsNoticeCard(
                    text = if (applied.needsRestart) "WhatsApp 配置已保存，请重启网关生效。" else "WhatsApp 已保存并触发网关重载。",
                    tone = if (applied.needsRestart) HermesBadgeTone.Warning else HermesBadgeTone.Success,
                )
                HermesButton(
                    text = "完成",
                    onClick = {
                        onCompleted(applied)
                        onDismiss()
                    },
                    modifier = Modifier.fillMaxWidth(),
                )
                Spacer(Modifier.height(8.dp))
                return@Column
            }

            val current = state
            if (current == null) {
                HermesSegmentedControl(
                    options = listOf("独立 Bot 模式", "本人自聊模式"),
                    selectedIndex = modeIndex,
                    onSelect = { modeIndex = it },
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = allowedUsers,
                    onValueChange = { allowedUsers = it },
                    label = { Text("允许的手机号列表（逗号分隔，可选）") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Checkbox(checked = resetSession, onCheckedChange = { resetSession = it })
                    Text("重置已有的 WhatsApp 会话并重新扫码", style = MaterialTheme.typography.bodySmall)
                }
                HermesButton(
                    text = "生成绑定二维码",
                    enabled = !busy,
                    onClick = ::startWhatsApp,
                    modifier = Modifier.fillMaxWidth().testTag("whatsapp-setup-start"),
                )
            } else {
                when (current.status) {
                    "installing", "starting" -> {
                        HermesShimmerList(count = 2, lines = 1)
                        Text(
                            text = if (current.status == "installing") "正在准备 WhatsApp 桥接环境..." else "正在请求配对二维码...",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    "waiting" -> {
                        Column(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(10.dp),
                        ) {
                            current.qrPayload?.let { qr ->
                                QrCodeMatrixView(payload = qr)
                            }
                            Text(
                                text = "请打开 WhatsApp → 已关联的设备 → 扫描此二维码",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.primary,
                            )
                        }
                    }
                    "connected" -> {
                        val linkedLabel =
                            listOfNotNull(current.accountName, current.accountPhone, current.accountId)
                                .joinToString(" · ")
                                .ifBlank { "WhatsApp 账号" }
                        SettingsNoticeCard("已成功关联：$linkedLabel", tone = HermesBadgeTone.Success)
                        val isPendingApply =
                            current.pairingId in effectivePendingApplyIds ||
                                pairingGuard.isPendingUncertain(current.pairingId)
                        if (isPendingApply) {
                            SettingsNoticeCard(
                                text = "配置可能已写入服务端并触发重启，未收到明确回执；请刷新渠道列表核对是否已生效，系统不会自动重发。",
                                tone = HermesBadgeTone.Warning,
                            )
                            HermesButton(
                                text = "重新发起配对",
                                style = HermesButtonStyle.Tonal,
                                enabled = !busy,
                                onClick = ::startWhatsApp,
                                modifier = Modifier.fillMaxWidth(),
                            )
                        }
                        HermesButton(
                            text = "保存并重启网关",
                            enabled = !busy && !isPendingApply,
                            modifier = Modifier.fillMaxWidth().testTag("whatsapp-setup-apply"),
                            onClick = {
                                if (busy || isPendingApply) return@HermesButton
                                if (!pairingGuard.beginApply(current.pairingId)) return@HermesButton
                                updatePendingApplyIds(pairingGuard.pendingUncertainIds())
                                busy = true
                                error = null
                                scope.launch {
                                    var appliedOk = false
                                    var retainUncertain = true
                                    try {
                                        beforeWrite()
                                        val res =
                                            client.applyWhatsAppOnboarding(
                                                pairingId = current.pairingId,
                                                mode = selectedMode,
                                                allowedUsers = allowedUsers,
                                                profile = profile,
                                            )
                                        if (!res.ok) {
                                            error = "服务端未确认保存 WhatsApp 配置，请刷新渠道列表核对。"
                                        } else {
                                            appliedOk = true
                                            retainUncertain = false
                                            applyResult = res
                                        }
                                    } catch (cancelled: CancellationException) {
                                        throw cancelled
                                    } catch (failure: Exception) {
                                        retainUncertain = shouldRetainPendingOnboardingApply(failure)
                                        error = failure.message ?: "保存 WhatsApp 配置失败"
                                    } finally {
                                        pairingGuard.endApply(
                                            current.pairingId,
                                            ok = appliedOk,
                                            retainUncertain = retainUncertain,
                                        )
                                        updatePendingApplyIds(pairingGuard.pendingUncertainIds())
                                        busy = false
                                    }
                                }
                            },
                        )
                    }
                    "error", "expired", "not_found", "cancelled" -> {
                        SettingsNoticeCard(current.error ?: "WhatsApp 绑定已中断（${current.status}）", tone = HermesBadgeTone.Warning)
                        HermesButton(
                            text = "重新扫码",
                            enabled = !busy,
                            onClick = ::startWhatsApp,
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                }
                if (current.status in setOf("installing", "starting", "waiting")) {
                    HermesButton(
                        text = "取消扫码",
                        style = HermesButtonStyle.Text,
                        destructive = true,
                        modifier = Modifier.fillMaxWidth(),
                        onClick = {
                            if (pairingGuard.claimCancel(current.pairingId)) {
                                CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
                                    runCatching { client.cancelWhatsAppOnboarding(current.pairingId) }
                                }
                            }
                            state = null
                        },
                    )
                }
            }
            Spacer(Modifier.height(8.dp))
        }
    }
}

/** Coordinates single-shot cancel DELETE and rejects stale starts/polls across sheet updates. */
internal class OnboardingPairingCleanupGuard {
    private val lock = Any()
    private var generation = 0L
    private var disposed = false
    private var activePairingId: String? = null
    private val cancelledIds = mutableSetOf<String>()
    private val applyingIds = mutableSetOf<String>()
    private val appliedIds = mutableSetOf<String>()
    private val pendingUncertainIds = mutableSetOf<String>()

    /** Restores previously persisted uncertain apply IDs without dropping in-memory entries. */
    fun restorePendingUncertainIds(ids: Set<String>) {
        synchronized(lock) {
            ids.forEach { raw ->
                val clean = raw.trim()
                if (clean.isNotEmpty() && clean !in appliedIds) {
                    pendingUncertainIds.add(clean)
                }
            }
        }
    }

    fun pendingUncertainIds(): Set<String> = synchronized(lock) { pendingUncertainIds.toSet() }

    fun isPendingUncertain(pairingId: String?): Boolean =
        synchronized(lock) {
            val clean = pairingId?.trim()?.takeIf(String::isNotEmpty) ?: return false
            clean in pendingUncertainIds
        }

    /** Issues a start token without clearing the currently displayed active/expired pairing until start succeeds. */
    fun nextStartToken(): Long =
        synchronized(lock) {
            ++generation
        }

    fun beginStart(): Long =
        synchronized(lock) {
            activePairingId = null
            ++generation
        }

    fun dispose() {
        synchronized(lock) {
            disposed = true
            activePairingId = null
            generation++
        }
    }

    fun acceptStarted(
        gen: Long,
        pairingId: String,
    ): Boolean =
        synchronized(lock) {
            val clean = pairingId.trim()
            if (disposed || clean.isEmpty() || gen != generation || clean in cancelledIds || clean in appliedIds) {
                return false
            }
            activePairingId = clean
            true
        }

    fun canAcceptPoll(pairingId: String): Boolean =
        synchronized(lock) {
            val clean = pairingId.trim()
            clean.isNotEmpty() && activePairingId == clean && clean !in cancelledIds && clean !in appliedIds
        }

    fun beginApply(pairingId: String): Boolean =
        synchronized(lock) {
            val clean = pairingId.trim()
            if (
                clean.isEmpty() ||
                clean in cancelledIds ||
                clean in appliedIds ||
                clean in pendingUncertainIds ||
                !applyingIds.add(clean)
            ) {
                return false
            }
            pendingUncertainIds.add(clean)
            true
        }

    fun endApply(
        pairingId: String,
        ok: Boolean,
        retainUncertain: Boolean = !ok,
    ) {
        synchronized(lock) {
            val clean = pairingId.trim()
            if (clean.isEmpty()) return
            applyingIds.remove(clean)
            if (ok) {
                pendingUncertainIds.remove(clean)
                appliedIds.add(clean)
                if (activePairingId == clean) {
                    activePairingId = null
                    generation++
                }
            } else if (!retainUncertain) {
                pendingUncertainIds.remove(clean)
            }
        }
    }

    fun markApplied(pairingId: String) {
        endApply(pairingId, ok = true, retainUncertain = false)
    }

    fun claimCancel(pairingId: String?): Boolean =
        synchronized(lock) {
            val clean = pairingId?.trim()?.takeIf(String::isNotEmpty) ?: return false
            if (clean in appliedIds || clean in applyingIds || clean in pendingUncertainIds || !cancelledIds.add(clean)) {
                return false
            }
            if (activePairingId == clean) {
                activePairingId = null
                generation++
            }
            true
        }
}

internal fun resolveOnboardingPollRetryDelayMs(
    failure: Throwable,
    defaultMs: Long = 3_000L,
    nowMs: Long = System.currentTimeMillis(),
    nowElapsedMs: Long = System.nanoTime() / 1_000_000L,
): Long {
    val headerMs =
        when (failure) {
            is ServiceReadDeferred -> failure.retryAtMs?.let { (it - nowElapsedMs).coerceAtLeast(0L) }
            is AuthRefreshBackoffApiException -> failure.retryAfterMs
            is AuthRefreshBackoffException -> failure.retryAfterMs
            is MessagingChannelsHttpException ->
                failure.retryAfterMs
                    ?: retryAfterMillis(failure.retryAfterHeader, failure.dateHeader, nowMs)
            is ApiException -> retryAfterMillis(failure.retryAfterHeader, null, nowMs)
            else -> null
        }
    return headerMs?.coerceIn(2_000L, 86_400_000L) ?: defaultMs
}

internal fun shouldRetainPendingOnboardingApply(error: Throwable): Boolean {
    fun isPreSendBackoff(t: Throwable): Boolean =
        t is ServiceReadDeferred ||
            t is RpcActionDeferred ||
            t is AuthRefreshBackoffException ||
            t is AuthRefreshBackoffIOException ||
            t is AuthRefreshBackoffApiException
    if (error is CancellationException || isPreSendBackoff(error)) return false
    if (error.cause?.let(::isPreSendBackoff) == true) return false
    return (error is ApiException && error.maybeAccepted) || error !is ApiException
}

internal val pendingPairingIdsSaver =
    listSaver<Set<String>, String>(
        save = { it.toList() },
        restore = { it.toSet() },
    )

internal fun shouldCancelPairingOnDispose(
    pairingId: String?,
    appliedOk: Boolean,
    pendingApply: Boolean = false,
): Boolean = !pairingId.isNullOrBlank() && !appliedOk && !pendingApply

private val allowedTelegramHosts = setOf("t.me", "telegram.me", "telegram.org")

private fun rawAuthority(url: String): String? {
    val afterScheme = url.substringAfter(':', missingDelimiterValue = "")
    if (!afterScheme.startsWith("//")) return null
    return afterScheme
        .removePrefix("//")
        .substringBefore('/')
        .substringBefore('?')
        .substringBefore('#')
}

private fun parseSafeHttpsDocsUrl(url: String): HttpUrl? {
    val trimmed = url.trim()
    if (trimmed.isEmpty() || trimmed.any { it.isISOControl() || it == '\\' || it.isWhitespace() }) return null
    val authority = rawAuthority(trimmed) ?: return null
    if (authority.isEmpty() || authority.contains('@')) return null
    val parsed = trimmed.toHttpUrlOrNull() ?: return null
    return parsed.takeIf {
        it.isHttps &&
            it.username.isEmpty() &&
            it.password.isEmpty() &&
            it.host.isNotBlank()
    }
}

private fun parseSafeTelegramDeepLinkUri(url: String): String? {
    val trimmed = url.trim()
    if (trimmed.isEmpty() || trimmed.any { it.isISOControl() || it == '\\' || it.isWhitespace() }) return null
    val scheme = trimmed.substringBefore(':', missingDelimiterValue = "").lowercase(Locale.ROOT)
    return when (scheme) {
        "https" -> {
            val authority = rawAuthority(trimmed) ?: return null
            if (authority.isEmpty() || authority.contains('@')) return null
            val parsed = trimmed.toHttpUrlOrNull() ?: return null
            parsed
                .takeIf {
                    it.isHttps &&
                        it.username.isEmpty() &&
                        it.password.isEmpty() &&
                        it.host.lowercase(Locale.ROOT) in allowedTelegramHosts
                }?.toString()
        }
        "tg" -> {
            val authority = rawAuthority(trimmed) ?: return null
            val rest = trimmed.substringAfter("://", missingDelimiterValue = "")
            val pathPart =
                rest
                    .removePrefix(authority)
                    .substringBefore('?')
                    .substringBefore('#')
            if (authority.equals("resolve", ignoreCase = true) &&
                !authority.contains('@') &&
                (pathPart.isEmpty() || pathPart == "/")
            ) {
                trimmed
            } else {
                null
            }
        }
        else -> null
    }
}

internal fun isSafeHttpsDocsUrl(url: String): Boolean = parseSafeHttpsDocsUrl(url) != null

internal fun isSafeTelegramDeepLink(url: String): Boolean = parseSafeTelegramDeepLinkUri(url) != null

internal fun openExternalDocsUrl(
    context: Context,
    url: String,
): Boolean {
    val canonical = parseSafeHttpsDocsUrl(url)?.toString() ?: return false
    val uri = runCatching { Uri.parse(canonical) }.getOrNull() ?: return false
    val intent = Intent(Intent.ACTION_VIEW, uri).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    return runCatching { context.startActivity(intent) }.isSuccess
}

internal fun openTelegramDeepLink(
    context: Context,
    url: String,
): Boolean {
    val canonical = parseSafeTelegramDeepLinkUri(url) ?: return false
    val uri = runCatching { Uri.parse(canonical) }.getOrNull() ?: return false
    val intent = Intent(Intent.ACTION_VIEW, uri).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    return runCatching { context.startActivity(intent) }.isSuccess
}

private fun copyToClipboard(
    context: Context,
    label: String,
    text: String,
) {
    val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return
    val clip = ClipData.newPlainText(label, text)
    clip.description.extras =
        PersistableBundle().apply {
            putBoolean(ClipDescription.EXTRA_IS_SENSITIVE, true)
        }
    cm.setPrimaryClip(clip)
}
