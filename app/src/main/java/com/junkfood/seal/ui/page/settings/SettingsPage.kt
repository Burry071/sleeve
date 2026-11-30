package com.junkfood.seal.ui.page.settings

import android.os.Build
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.calculateEndPadding
import androidx.compose.foundation.layout.calculateStartPadding
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.AudioFile
import androidx.compose.material.icons.rounded.BugReport
import androidx.compose.material.icons.rounded.EnergySavingsLeaf
import androidx.compose.material.icons.rounded.Folder
import androidx.compose.material.icons.rounded.Info
import androidx.compose.material.icons.rounded.Palette
import androidx.compose.material.icons.rounded.QueueMusic
import androidx.compose.material.icons.rounded.SettingsApplications
import androidx.compose.material.icons.rounded.SignalCellular4Bar
import androidx.compose.material.icons.rounded.SignalWifi4Bar
import androidx.compose.material.icons.rounded.Terminal
import androidx.compose.material.icons.rounded.VideoFile
import androidx.compose.material.icons.rounded.ViewComfy
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.LargeTopAppBar
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.junkfood.seal.App
import com.junkfood.seal.R
import com.junkfood.seal.ui.common.Route
import com.junkfood.seal.ui.common.intState
import com.junkfood.seal.ui.common.rememberBatterySettings
import com.junkfood.seal.ui.component.BackButton
import com.junkfood.seal.ui.component.PreferencesGroupCard
import com.junkfood.seal.ui.component.PreferencesHintCard
import com.junkfood.seal.ui.component.SettingItem
import com.junkfood.seal.util.EXTRACT_AUDIO
import com.junkfood.seal.util.PreferenceUtil.getBoolean
import com.junkfood.seal.util.PreferenceUtil.updateInt

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SettingsPage(onNavigateBack: () -> Unit, onNavigateTo: (String) -> Unit) {
    val battery = rememberBatterySettings()
    val scrollBehavior = TopAppBarDefaults.exitUntilCollapsedScrollBehavior()

    var showSpotifyDialog by remember { mutableStateOf(false) }

    val typography = MaterialTheme.typography

    Scaffold(
        modifier = Modifier.fillMaxSize().nestedScroll(scrollBehavior.nestedScrollConnection),
        topBar = {
            val overrideTypography =
                remember(typography) { typography.copy(headlineMedium = typography.displaySmall) }

            MaterialTheme(typography = overrideTypography) {
                LargeTopAppBar(
                    title = { Text(text = stringResource(id = R.string.settings)) },
                    navigationIcon = { BackButton(onNavigateBack) },
                    scrollBehavior = scrollBehavior,
                    expandedHeight = TopAppBarDefaults.LargeAppBarExpandedHeight + 24.dp,
                )
            }
        },
    ) { innerPadding ->
        val layoutDirection = LocalLayoutDirection.current
        LazyColumn(
            modifier = Modifier,
            contentPadding =
                PaddingValues(
                    start = innerPadding.calculateStartPadding(layoutDirection),
                    top = innerPadding.calculateTopPadding(),
                    end = innerPadding.calculateEndPadding(layoutDirection),
                    bottom = innerPadding.calculateBottomPadding() + 24.dp,
                ),
        ) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                item {
                    AnimatedVisibility(
                        visible = !battery.isExempt,
                        exit = shrinkVertically() + fadeOut(),
                    ) {
                        PreferencesHintCard(
                            title = stringResource(R.string.battery_configuration),
                            icon = Icons.Rounded.EnergySavingsLeaf,
                            description = stringResource(R.string.battery_configuration_desc),
                        ) {
                            battery.open()
                        }
                    }
                }
            }
            item {
                PreferencesGroupCard {
                    SettingItem(
                        title = stringResource(id = R.string.general_settings),
                        description = stringResource(id = R.string.general_settings_desc),
                        icon = Icons.Rounded.SettingsApplications,
                    ) {
                        onNavigateTo(Route.GENERAL_DOWNLOAD_PREFERENCES)
                    }
                    SettingItem(
                        title = stringResource(id = R.string.download_directory),
                        description = stringResource(id = R.string.download_directory_desc),
                        icon = Icons.Rounded.Folder,
                    ) {
                        onNavigateTo(Route.DOWNLOAD_DIRECTORY)
                    }
                    SettingItem(
                        title = stringResource(id = R.string.format),
                        description = stringResource(id = R.string.format_settings_desc),
                        icon =
                            if (EXTRACT_AUDIO.getBoolean()) Icons.Rounded.AudioFile
                            else Icons.Rounded.VideoFile,
                    ) {
                        onNavigateTo(Route.DOWNLOAD_FORMAT)
                    }
                    SettingItem(
                        title = stringResource(id = R.string.settings_spotify),
                        description = stringResource(id = R.string.settings_spotify_desc),
                        icon = Icons.Rounded.QueueMusic,
                    ) {
                        showSpotifyDialog = true
                    }
                    SettingItem(
                        title = stringResource(id = R.string.network),
                        description = stringResource(id = R.string.network_settings_desc),
                        icon =
                            if (App.connectivityManager.isActiveNetworkMetered)
                                Icons.Rounded.SignalCellular4Bar
                            else Icons.Rounded.SignalWifi4Bar,
                    ) {
                        onNavigateTo(Route.NETWORK_PREFERENCES)
                    }
                    SettingItem(
                        title = stringResource(id = R.string.custom_command),
                        description = stringResource(id = R.string.custom_command_settings_desc),
                        icon = Icons.Rounded.Terminal,
                    ) {
                        onNavigateTo(Route.TEMPLATE)
                    }
                }
            }
            item {
                PreferencesGroupCard {
                    SettingItem(
                        title = stringResource(id = R.string.look_and_feel),
                        description = stringResource(id = R.string.display_settings),
                        icon = Icons.Rounded.Palette,
                    ) {
                        onNavigateTo(Route.APPEARANCE)
                    }
                    SettingItem(
                        title = stringResource(id = R.string.interface_and_interaction),
                        description = stringResource(id = R.string.settings_before_download),
                        icon = Icons.Rounded.ViewComfy,
                    ) {
                        onNavigateTo(Route.INTERACTION)
                    }
                }
            }
            item {
                PreferencesGroupCard {
                    SettingItem(
                        title = stringResource(R.string.trouble_shooting),
                        description = stringResource(R.string.trouble_shooting_desc),
                        icon = Icons.Rounded.BugReport,
                    ) {
                        onNavigateTo(Route.TROUBLESHOOTING)
                    }
                    SettingItem(
                        title = stringResource(id = R.string.about),
                        description = stringResource(id = R.string.about_page),
                        icon = Icons.Rounded.Info,
                    ) {
                        onNavigateTo(Route.ABOUT)
                    }
                }
            }
        }
    }

    if (showSpotifyDialog) {
        SpotifyCredentialsDialog(onDismissRequest = { showSpotifyDialog = false })
    }
}
