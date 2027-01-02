package app.hermes.android

import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.saveable.SaveableStateHolder
import androidx.compose.ui.Modifier

@Composable
internal fun RootLibraryWorkspacePage(
    page: HermesWorkspace.Library,
    state: ChatState,
    taskAccess: TaskAccess,
    accountLibrary: AccountLibrary,
    wave2: Wave2WorkspaceController,
    onPullDirectory: () -> Unit,
    libraryActions: LibraryActions,
    navigation: MobileNavigation,
    homeState: SaveableStateHolder,
) {
    val manualRefreshing = state.directory.manualRefreshing
    if (isLibraryAccessMismatch(page, taskAccess::retains, accountLibrary::canRead)) {
        ProfileSettingsLayout("无法继续", onBack = navigation::closeWorkspace) {
            SettingsNoticeCard("成果或访问权限已变化。请重新选择。")
        }
        return
    }
    LaunchedEffect(page) { wave2.refreshLibraryArtifacts() }
    RefreshableContent(
        refreshing = manualRefreshing,
        onRefresh = {
            wave2.refreshLibraryArtifacts()
            onPullDirectory()
        },
        modifier = Modifier.fillMaxSize(),
    ) {
        homeState.SaveableStateProvider("library:${page.profile}:${page.artifactId}") {
            LibraryArtifactsScreen(
                artifacts = accountLibrary.visible,
                actions = libraryActions,
                initialArtifactId = page.artifactId,
                isSplitPane = false,
                onBack = navigation::closeWorkspace,
            )
        }
    }
}
