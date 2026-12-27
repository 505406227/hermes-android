package app.hermes.android

import android.content.Context
import android.content.SharedPreferences
import android.content.pm.PackageManager
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.displayCutoutPadding
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.dp
import androidx.core.content.edit
import app.hermes.android.designsystem.HermesDesign
import app.hermes.android.designsystem.HermesIcon
import app.hermes.android.designsystem.HermesIconGlyph
import app.hermes.android.designsystem.hermesEnter

/** Installation-wide acknowledgement. Neither account reset nor replaying contextual help touches it. */
internal class ProjectIntroduction(
    private val prefs: SharedPreferences,
    upgraded: Boolean,
) {
    var pending by mutableStateOf(!upgraded && !prefs.getBoolean("continued", false))
        private set

    fun finish() {
        if (!pending) return
        pending = false
        prefs.edit { putBoolean("continued", true) }
    }
}

@Composable
internal fun rememberProjectIntroduction(dashboard: DashboardSessions): ProjectIntroduction? {
    val context = LocalContext.current.applicationContext
    val introduction =
        remember(context) {
            val prefs = context.getSharedPreferences("project_introduction", Context.MODE_PRIVATE)
            val upgraded =
                !prefs.contains("continued") &&
                    runCatching {
                        val info = context.packageManager.getPackageInfo(context.packageName, PackageManager.PackageInfoFlags.of(0))
                        info.lastUpdateTime > info.firstInstallTime
                    }.getOrDefault(false)
            ProjectIntroduction(prefs, upgraded)
        }
    if (!introduction.pending) return null
    val configured =
        dashboard.account != null ||
            dashboard.resumeHome != null ||
            dashboard.legacyOffer != null ||
            dashboard.selected != null ||
            dashboard.servers.isNotEmpty() ||
            dashboard.switching != null
    if (configured) {
        SideEffect { introduction.finish() }
        return null
    }
    return introduction
}

/** A small, non-interactive pair of paths. Both start together and continue independently. */
@Composable
internal fun ProjectMark() {
    val colors = HermesDesign.colors
    val dimensions = HermesDesign.dimens
    Canvas(
        Modifier
            .size(dimensions.sizes.topBarHeight, dimensions.sizes.iconCanvas)
            .hermesEnter(enabled = true),
    ) {
        val start = Offset(size.width * 0.06f, size.height * 0.5f)
        val endX = size.width * 0.94f
        val radius = dimensions.spacing.xxs.toPx()

        fun branch(y: Float) =
            Path().apply {
                moveTo(start.x, start.y)
                cubicTo(size.width * 0.55f, start.y, size.width * 0.45f, y, endX, y)
            }
        val stroke = Stroke(width = radius, cap = StrokeCap.Round)
        val upper = size.height * 0.2f
        val lower = size.height * 0.8f
        drawPath(branch(lower), colors.tertiary, style = stroke)
        drawPath(branch(upper), colors.primary, style = stroke)
        drawCircle(colors.onSurface, radius * 1.5f, start)
        drawCircle(colors.primary, radius * 1.25f, Offset(endX, upper))
        drawCircle(colors.tertiary, radius * 1.25f, Offset(endX, lower))
    }
}

@Composable
internal fun ProjectHeading(
    title: String,
    modifier: Modifier = Modifier,
) {
    Text(
        title,
        modifier.fillMaxWidth().semantics { heading() },
        style = HermesDesign.typography.titleLarge,
        color = HermesDesign.colors.onSurface,
    )
}

/** Inline help stays with this form. It never replays the welcome screen or changes connection state. */
@Composable
internal fun ConnectionGuide(
    local: Boolean,
    onOpen: () -> Unit,
) {
    val focus = LocalFocusManager.current
    var expanded by remember(local) { mutableStateOf(false) }
    val expansion = hermesString(if (expanded) AppStringKey.SETUP_EXPANDED else AppStringKey.SETUP_COLLAPSED)
    BackHandler(enabled = expanded) { expanded = false }
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        TextButton(
            onClick = {
                if (!expanded) {
                    onOpen()
                    focus.clearFocus()
                }
                expanded = !expanded
            },
            modifier =
                Modifier
                    .fillMaxWidth()
                    .heightIn(min = HermesDesign.dimens.sizes.minTouchTarget)
                    .testTag("connection-guide")
                    .semantics { stateDescription = expansion },
        ) {
            Text(hermesString(if (expanded) AppStringKey.START_HIDE else AppStringKey.START_INTRO))
        }
        if (expanded) {
            Text(
                hermesString(if (local) AppStringKey.START_LOCAL_HELP else AppStringKey.START_SERVER_HELP),
                modifier = Modifier.testTag(if (local) "connection-guide-local" else "connection-guide-remote"),
                style = HermesDesign.typography.bodyMedium,
            )
            QuickStartGuide()
        }
    }
}

@Composable
internal fun ProjectIdentity(welcome: Boolean = false) {
    val dimensions = HermesDesign.dimens
    val space = dimensions.spacing
    val largeText = HermesDesign.windowProfile.metrics.isLargeFont
    val title: @Composable () -> Unit = {
        Text(
            stringResource(R.string.app_name),
            modifier = Modifier.semantics { heading() },
            style = HermesDesign.typography.headlineMedium,
        )
    }
    if (largeText && welcome) {
        // Give the first lines to the title and the independent-client disclosure.
        title()
    } else if (largeText) {
        Column(verticalArrangement = Arrangement.spacedBy(space.sm)) {
            LauncherArtwork(dimensions.sizes.topBarHeight)
            title()
        }
    } else {
        Row(
            horizontalArrangement = Arrangement.spacedBy(space.md),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            LauncherArtwork(dimensions.sizes.topBarHeight)
            title()
        }
    }
}

@Composable
private fun WelcomeConnections(
    compactHeight: Boolean,
    onContinue: (local: Boolean) -> Unit,
) {
    val space = HermesDesign.dimens.spacing
    val sizes = HermesDesign.dimens.sizes
    val type = HermesDesign.typography
    val localTitle = hermesString(AppStringKey.START_LOCAL_CHOICE)
    val localDetail = hermesString(AppStringKey.START_LOCAL_DETAIL)
    val remoteTitle = hermesString(AppStringKey.START_SERVER_CHOICE)
    val remoteDetail = hermesString(AppStringKey.START_SERVER_DETAIL)
    val text = rememberTextMeasurer()
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        // Measure the actual typeface and scale, including Android's non-linear large-text sizes.
        val lineWidth =
            with(LocalDensity.current) {
                maxOf(
                    text.measure(localTitle, type.titleMedium, softWrap = false).size.width,
                    text.measure(localDetail, type.bodyMedium, softWrap = false).size.width,
                    text.measure(remoteTitle, type.titleMedium, softWrap = false).size.width,
                    text.measure(remoteDetail, type.bodyMedium, softWrap = false).size.width,
                ).toDp()
            }
        val fullWidth = lineWidth + space.lg * 2 + sizes.iconButtonVisual + space.md
        val across = maxWidth >= maxOf(sizes.sheetLandscapeMaxWidth, fullWidth * 2 + space.md)
        val compactWidth = maxWidth < fullWidth
        val actions: @Composable (Modifier) -> Unit = { modifier ->
            WelcomeConnection(
                localTitle,
                localDetail,
                HermesIcon.Phone,
                compactWidth,
                compactHeight,
                modifier.testTag("welcome-local"),
            ) { onContinue(true) }
            WelcomeConnection(
                remoteTitle,
                remoteDetail,
                HermesIcon.Server,
                compactWidth,
                compactHeight,
                modifier.testTag("welcome-remote"),
            ) { onContinue(false) }
        }
        if (across) {
            Row(
                Modifier.fillMaxWidth().height(IntrinsicSize.Min),
                horizontalArrangement = Arrangement.spacedBy(space.md),
            ) {
                actions(Modifier.weight(1f).fillMaxHeight())
            }
        } else {
            Column(verticalArrangement = Arrangement.spacedBy(space.md)) {
                actions(Modifier.fillMaxWidth())
            }
        }
    }
}

@Composable
private fun WelcomeConnection(
    title: String,
    detail: String,
    icon: HermesIcon,
    compactWidth: Boolean,
    compactHeight: Boolean,
    modifier: Modifier,
    onClick: () -> Unit,
) {
    val dimensions = HermesDesign.dimens
    val sizes = dimensions.sizes
    val space = dimensions.spacing
    val colors = HermesDesign.colors
    val shape = RoundedCornerShape(dimensions.radii.card)
    Row(
        modifier
            .matteTonalSurface(
                shape = shape,
                containerColor = colors.surfaceContainerLow,
                elevation = dimensions.elevation.none,
            ).clip(shape)
            .clickable(role = Role.Button, onClick = onClick)
            .heightIn(min = sizes.minTouchTarget)
            .padding(
                horizontal = if (compactWidth) space.md else space.lg,
                vertical = if (compactHeight) space.sm else space.lg,
            ),
        horizontalArrangement = Arrangement.spacedBy(if (compactWidth) space.sm else space.md),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (compactWidth) {
            HermesIconGlyph(icon, contentDescription = null, size = sizes.iconStandard, tint = colors.primary)
        } else {
            Box(
                Modifier
                    .size(sizes.iconButtonVisual)
                    .background(colors.primaryContainer, RoundedCornerShape(dimensions.radii.md)),
                contentAlignment = Alignment.Center,
            ) {
                HermesIconGlyph(icon, contentDescription = null, size = sizes.iconStandard, tint = colors.onPrimaryContainer)
            }
        }
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(space.xs)) {
            // Both paragraphs and their accessibility layouts use the whole column beside the icon.
            // Let the height grow when a label needs another line.
            Text(
                title,
                modifier = Modifier.fillMaxWidth(),
                style = HermesDesign.typography.titleMedium,
                color = colors.onSurface,
            )
            Text(
                detail,
                modifier = Modifier.fillMaxWidth(),
                style = HermesDesign.typography.bodyMedium,
                color = colors.onSurfaceVariant,
            )
        }
    }
}

/** Choosing a mode opens its form. Only an explicit link tap leaves the app. */
@Composable
internal fun ProjectWelcome(
    sharedCount: Int,
    onContinue: (local: Boolean) -> Unit,
    links: ProjectLinks = rememberProjectLinks(),
) {
    val space = HermesDesign.dimens.spacing
    val colors = HermesDesign.colors
    val styles = HermesDesign.typography
    val scroll = rememberScrollState()
    val largeText = HermesDesign.windowProfile.metrics.isLargeFont
    var about by rememberSaveable { mutableStateOf(false) }
    var guideExpanded by rememberSaveable { mutableStateOf(false) }
    BoxWithConstraints(
        Modifier.fillMaxSize().statusBarsPadding().displayCutoutPadding(),
        contentAlignment = Alignment.TopCenter,
    ) {
        if (about) {
            AboutHermes(onBack = { about = false }, signedIn = false, links = links)
            return@BoxWithConstraints
        }
        // Use the space above the first choice consistently. A changing Play status below must not move it.
        val short = maxHeight < 480.dp
        val compactHeight = short && largeText
        val inset = if (largeText || maxWidth < 360.dp) space.lg else space.xxl
        val sectionGap =
            when {
                compactHeight -> space.md
                short || largeText -> space.lg
                else -> space.xxl
            }
        Column(
            Modifier
                .widthIn(max = 720.dp)
                .fillMaxWidth()
                .verticalScroll(scroll)
                .navigationBarsPadding()
                .padding(
                    start = inset,
                    end = inset,
                    top =
                        when {
                            compactHeight -> space.sm
                            short || largeText -> space.md
                            else -> space.xxxl
                        },
                    bottom = space.xxl,
                ).testTag("project-welcome"),
            verticalArrangement = Arrangement.spacedBy(sectionGap),
        ) {
            Column(verticalArrangement = Arrangement.spacedBy(if (compactHeight) space.xs else space.sm)) {
                ProjectIdentity(welcome = true)
                Text(
                    hermesString(if (compactHeight) AppStringKey.START_UNOFFICIAL_SHORT else AppStringKey.START_UNOFFICIAL),
                    modifier = Modifier.testTag("project-disclosure"),
                    style = styles.bodyLarge,
                )
            }
            WelcomeConnections(compactHeight, onContinue)
            if (sharedCount > 0) {
                Text(
                    hermesString(AppStringKey.START_SHARED_COUNT, sharedCount),
                    modifier = Modifier.fillMaxWidth(),
                    style = styles.bodyMedium,
                    color = colors.onSurfaceVariant,
                )
            }
            Column(
                modifier = Modifier.padding(top = if (short || largeText) space.xs else space.sm),
                verticalArrangement = Arrangement.spacedBy(space.sm),
            ) {
                ProjectMark()
                Text(
                    hermesString(AppStringKey.START_CREDIT),
                    modifier = Modifier.fillMaxWidth().semantics { heading() },
                    style = styles.titleMedium,
                    color = colors.onSurface,
                )
                Text(
                    hermesString(AppStringKey.START_OFFICIAL),
                    style = styles.bodyMedium,
                    color = colors.onSurfaceVariant,
                )
                OfficialMobileLink(links)
            }
            WelcomeQuickStart(guideExpanded) { guideExpanded = !guideExpanded }
            TextButton(
                onClick = { about = true },
                modifier = Modifier.align(Alignment.CenterHorizontally).heightIn(min = HermesDesign.dimens.sizes.minTouchTarget),
            ) {
                Text(hermesString(AppStringKey.SETUP_ABOUT))
            }
        }
    }
}
