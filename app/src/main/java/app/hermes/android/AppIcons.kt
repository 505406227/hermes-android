package app.hermes.android

import androidx.compose.material3.LocalContentColor
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.Dp
import app.hermes.android.designsystem.HermesIcon
import app.hermes.android.designsystem.HermesIconGlyph

/** Distinct command roles (e.g. new chat vs attach) may share a glyph. */
internal enum class AppIconName(
    val glyph: HermesIcon,
) {
    Menu(HermesIcon.Menu),
    Search(HermesIcon.Search),
    NewChat(HermesIcon.Plus),
    SplitH(HermesIcon.Mode),
    SplitV(HermesIcon.PanelsVertical),
    Attach(HermesIcon.Plus),
    Robot(HermesIcon.Bot),
    Mic(HermesIcon.Mic),
    Stop(HermesIcon.Stop),
    Pause(HermesIcon.Pause),
    Copy(HermesIcon.Copy),
    Branch(HermesIcon.Branch),
    FillApp(HermesIcon.Phone),
    Translate(HermesIcon.Translate),
    Speaker(HermesIcon.Speaker),
    Send(HermesIcon.Send),
    Settings(HermesIcon.Settings),
    Shield(HermesIcon.Shield),
    Share(HermesIcon.Share),
    Inbox(HermesIcon.Inbox),
    Kanban(HermesIcon.Columns),
    Cron(HermesIcon.Clock),
    Library(HermesIcon.Folder),
    Analytics(HermesIcon.Chart),
    Pin(HermesIcon.Pin),
    Group(HermesIcon.Group),
    Attachment(HermesIcon.File),
    Paperclip(HermesIcon.Paperclip),
    Photo(HermesIcon.Image),
    Doc(HermesIcon.File),
    Back(HermesIcon.Back),
    ChevronDown(HermesIcon.ChevronDown),
    ChevronRight(HermesIcon.ChevronRight),
    Check(HermesIcon.Check),
    Star(HermesIcon.Star),
    StarFill(HermesIcon.StarFill),
    StarOff(HermesIcon.Unstar),
    Add(HermesIcon.Plus),
    Help(HermesIcon.Help),
    Trash(HermesIcon.Trash),
    Bolt(HermesIcon.Bolt),
    Sparkle(HermesIcon.Spark),
    Comment(HermesIcon.Comment),
    Download(HermesIcon.Download),
    Archive(HermesIcon.Archive),
    Server(HermesIcon.Server),
    Cloud(HermesIcon.Cloud),
    Tool(HermesIcon.Tool),
    Terminal(HermesIcon.Terminal),
    Pointer(HermesIcon.Pointer),
    Refresh(HermesIcon.Refresh),
    Edit(HermesIcon.Edit),
    Close(HermesIcon.Close),
    Browser(HermesIcon.Browser),
    Fullscreen(HermesIcon.Fullscreen),
    Source(HermesIcon.Source),
    Play(HermesIcon.Play),
    More(HermesIcon.More),
}

internal fun simpleIcon(name: AppIconName): Int = name.glyph.drawableRes

@Composable
internal fun AppIcon(
    name: AppIconName,
    modifier: Modifier = Modifier,
    size: Dp = name.glyph.defaultSize.dp,
    tint: Color = LocalContentColor.current,
    contentDescription: String? = null,
) {
    HermesIconGlyph(
        icon = name.glyph,
        contentDescription = contentDescription,
        modifier = modifier,
        size = size,
        tint = tint,
    )
}
