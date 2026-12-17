package app.hermes.android

import androidx.compose.foundation.layout.size
import androidx.compose.material3.Icon
import androidx.compose.material3.LocalContentColor
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

internal enum class AppIconName {
    Menu,
    Search,
    NewChat,
    SplitH,
    SplitV,
    Attach,
    Robot,
    Mic,
    Stop,
    Copy,
    Branch,
    FillApp,
    Translate,
    Speaker,
    Send,
    Settings,
    Shield,
    Share,
    Inbox,
    Kanban,
    Cron,
    Library,
    Analytics,
    Pin,
    Group,
    Attachment,
    Photo,
    Doc,
    Back,
    ChevronDown,
    ChevronRight,
    Check,
    Star,
    StarOff,
    Add,
    Help,
    Trash,
    Bolt,
    Sparkle,
    Comment,
    Download,
    Archive,
    Server,
    Cloud,
    Tool,
    Terminal,
    Pointer,
    Refresh,
    Edit,
    Close,
    Browser,
    Fullscreen,
    Source,
    Play,
    More,
}

internal fun simpleIcon(name: AppIconName): Int =
    when (name) {
        AppIconName.Menu -> R.drawable.ic_sidebar
        AppIconName.Search -> R.drawable.ic_session_search
        AppIconName.NewChat, AppIconName.Attach, AppIconName.Add -> R.drawable.ic_add
        AppIconName.Robot -> R.drawable.ic_robot
        AppIconName.Mic -> R.drawable.ic_mic
        AppIconName.Stop -> R.drawable.ic_stop
        AppIconName.Copy -> R.drawable.ic_reply_copy
        AppIconName.Translate -> R.drawable.ic_translate
        AppIconName.FillApp -> R.drawable.ic_phone_fill
        AppIconName.Branch -> R.drawable.ic_branch
        AppIconName.Send -> R.drawable.ic_send
        AppIconName.Share -> R.drawable.ic_share
        AppIconName.Settings -> R.drawable.ic_settings
        AppIconName.Inbox -> R.drawable.ic_inbox
        AppIconName.Cron -> R.drawable.ic_schedule
        AppIconName.Library -> R.drawable.ic_attach_file
        AppIconName.Pin -> R.drawable.ic_pin
        AppIconName.Group -> R.drawable.ic_group
        AppIconName.Photo -> R.drawable.ic_attach_photo
        AppIconName.Attachment, AppIconName.Doc -> R.drawable.ic_attach_document
        AppIconName.Back -> R.drawable.ic_arrow_back
        AppIconName.ChevronRight -> R.drawable.ic_chevron_right
        AppIconName.Help -> R.drawable.ic_setting_help
        AppIconName.Trash -> R.drawable.ic_delete
        AppIconName.Archive -> R.drawable.ic_archive
        AppIconName.Refresh -> R.drawable.ic_refresh
        AppIconName.Edit -> R.drawable.ic_edit
        AppIconName.Close -> R.drawable.ic_session_search_clear
        AppIconName.Browser -> R.drawable.ic_browser
        AppIconName.Fullscreen -> R.drawable.ic_fullscreen
        AppIconName.Source -> R.drawable.ic_source
        AppIconName.Play -> R.drawable.ic_play
        AppIconName.More -> R.drawable.ic_more_horiz
        AppIconName.SplitH -> R.drawable.ic_panels_horizontal
        AppIconName.SplitV -> R.drawable.ic_panels_vertical
        AppIconName.Speaker -> R.drawable.ic_speaker
        AppIconName.Shield -> R.drawable.ic_shield
        AppIconName.Kanban -> R.drawable.ic_columns
        AppIconName.Analytics -> R.drawable.ic_analytics
        AppIconName.ChevronDown -> R.drawable.ic_chevron_down
        AppIconName.Check -> R.drawable.ic_check
        AppIconName.Star -> R.drawable.ic_star
        AppIconName.StarOff -> R.drawable.ic_unstar
        AppIconName.Bolt -> R.drawable.ic_bolt
        AppIconName.Sparkle -> R.drawable.ic_sparkle
        AppIconName.Comment -> R.drawable.ic_comment
        AppIconName.Download -> R.drawable.ic_download
        AppIconName.Server -> R.drawable.ic_server
        AppIconName.Cloud -> R.drawable.ic_cloud
        AppIconName.Tool -> R.drawable.ic_tool
        AppIconName.Terminal -> R.drawable.ic_terminal
        AppIconName.Pointer -> R.drawable.ic_pointer
    }

@Composable
internal fun AppIcon(
    name: AppIconName,
    modifier: Modifier = Modifier,
    size: Dp = 20.dp,
    tint: Color = LocalContentColor.current,
    contentDescription: String? = null,
) {
    Icon(
        painter = painterResource(simpleIcon(name)),
        contentDescription = contentDescription,
        modifier = modifier.size(size),
        tint = tint,
    )
}
