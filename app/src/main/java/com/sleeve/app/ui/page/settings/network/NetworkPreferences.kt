package com.sleeve.app.ui.page.settings.network

import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Bolt
import androidx.compose.material.icons.outlined.Cookie
import androidx.compose.material.icons.outlined.OfflineBolt
import androidx.compose.material.icons.outlined.SettingsEthernet
import androidx.compose.material.icons.outlined.Shield
import androidx.compose.material.icons.outlined.SignalCellular4Bar
import androidx.compose.material.icons.outlined.SignalCellularConnectedNoInternet4Bar
import androidx.compose.material.icons.outlined.Speed
import androidx.compose.material.icons.outlined.VpnKey
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.LargeTopAppBar
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.material3.rememberTopAppBarState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.sleeve.app.R
import com.sleeve.app.download.engine.AdFilterLists
import com.sleeve.app.ui.common.booleanState
import com.sleeve.app.ui.component.BackButton
import com.sleeve.app.ui.component.PreferenceInfo
import com.sleeve.app.ui.component.PreferenceItem
import com.sleeve.app.ui.component.PreferenceSingleChoiceItem
import com.sleeve.app.ui.component.PreferenceSubtitle
import com.sleeve.app.ui.component.PreferenceSwitch
import com.sleeve.app.ui.component.PreferenceSwitchWithDivider
import com.sleeve.app.ui.component.PreferencesGroupCard
import com.sleeve.app.util.ARIA2C
import com.sleeve.app.util.CELLULAR_DOWNLOAD
import com.sleeve.app.util.CONCURRENT
import com.sleeve.app.util.COOKIES
import com.sleeve.app.util.CUSTOM_COMMAND
import com.sleeve.app.util.FORCE_IPV4
import com.sleeve.app.util.GHOST_HTTP
import com.sleeve.app.util.NM3U8_ENGINE
import com.sleeve.app.util.PARTS_AUTO
import com.sleeve.app.util.PROXY
import com.sleeve.app.util.PreferenceUtil
import com.sleeve.app.util.PreferenceUtil.getBoolean
import com.sleeve.app.util.PreferenceUtil.getInt
import com.sleeve.app.util.PreferenceUtil.updateBoolean
import com.sleeve.app.util.PreferenceUtil.updateValue
import com.sleeve.app.util.RATE_LIMIT
import com.sleeve.app.util.SpeedMode
import com.sleeve.app.util.ToastUtil
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun NetworkPreferences(navigateToCookieProfilePage: () -> Unit = {}, onNavigateBack: () -> Unit) {
    val scrollBehavior =
        TopAppBarDefaults.exitUntilCollapsedScrollBehavior(
            rememberTopAppBarState(),
            canScroll = { true },
        )

    var showConcurrentDownloadDialog by remember { mutableStateOf(false) }
    var partsUserSet by remember { mutableStateOf(SpeedMode.partsAreUserSet()) }
    var showRateLimitDialog by remember { mutableStateOf(false) }
    var showProxyDialog by remember { mutableStateOf(false) }
    var aria2c by remember { mutableStateOf(ARIA2C.getBoolean()) }
    var speedMode by remember { mutableStateOf(SpeedMode.current()) }
    var ghostHttp by remember { mutableStateOf(GHOST_HTTP.getBoolean()) }
    var nm3u8 by remember { mutableStateOf(NM3U8_ENGINE.getBoolean()) }
    var proxy by PROXY.booleanState
    var isCookiesEnabled by COOKIES.booleanState
    var forceIpv4 by FORCE_IPV4.booleanState

    Scaffold(
        modifier = Modifier.fillMaxSize().nestedScroll(scrollBehavior.nestedScrollConnection),
        topBar = {
            LargeTopAppBar(
                title = { Text(modifier = Modifier, text = stringResource(id = R.string.network)) },
                navigationIcon = { BackButton { onNavigateBack() } },
                scrollBehavior = scrollBehavior,
            )
        },
        content = {
            val isCustomCommandEnabled by CUSTOM_COMMAND.booleanState

            LazyColumn(contentPadding = it) {
                if (isCustomCommandEnabled)
                    item {
                        PreferenceInfo(
                            text = stringResource(id = R.string.custom_command_enabled_hint)
                        )
                    }
                item { PreferenceSubtitle(text = stringResource(R.string.download_speed)) }
                item {
                    PreferencesGroupCard {
                        PreferenceSingleChoiceItem(
                            text = stringResource(R.string.speed_fast),
                            selected = speedMode == SpeedMode.Fast,
                        ) {
                            speedMode = SpeedMode.Fast
                            SpeedMode.save(SpeedMode.Fast)
                        }
                        PreferenceSingleChoiceItem(
                            text = stringResource(R.string.speed_compatible),
                            selected = speedMode == SpeedMode.Compatible,
                        ) {
                            speedMode = SpeedMode.Compatible
                            SpeedMode.save(SpeedMode.Compatible)
                        }
                        Text(
                            text =
                                stringResource(
                                    if (speedMode == SpeedMode.Fast) R.string.speed_fast_desc
                                    else R.string.speed_compatible_desc
                                ),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier =
                                Modifier.fillMaxWidth()
                                    .padding(start = 16.dp, end = 16.dp, bottom = 12.dp),
                        )
                    }
                }
                // Power-user knobs. Engines only matter in Fast, parts only in
                // Compatible, so each row is live only where it changes something.
                item { PreferenceSubtitle(text = stringResource(R.string.speed_advanced)) }
                item {
                    PreferencesGroupCard {
                        PreferenceSwitch(
                            title = stringResource(R.string.ghost_engine),
                            icon = Icons.Outlined.Speed,
                            description = stringResource(R.string.ghost_engine_desc),
                            enabled = speedMode == SpeedMode.Fast,
                            isChecked = ghostHttp,
                            onClick = {
                                ghostHttp = !ghostHttp
                                updateValue(GHOST_HTTP, ghostHttp)
                            },
                        )
                        PreferenceSwitch(
                            title = stringResource(R.string.nm3u8_engine),
                            icon = Icons.Outlined.Speed,
                            description = stringResource(R.string.nm3u8_engine_desc),
                            enabled = speedMode == SpeedMode.Fast,
                            isChecked = nm3u8,
                            onClick = {
                                nm3u8 = !nm3u8
                                updateValue(NM3U8_ENGINE, nm3u8)
                            },
                        )
                        PreferenceSwitch(
                            title = stringResource(R.string.aria2),
                            icon = Icons.Outlined.Bolt,
                            description = stringResource(R.string.aria2_desc),
                            enabled = speedMode == SpeedMode.Fast,
                            isChecked = aria2c && speedMode == SpeedMode.Fast,
                            onClick = {
                                aria2c = !aria2c
                                updateValue(ARIA2C, aria2c)
                            },
                        )
                        // One line, not a paragraph: it only answers "why is my
                        // multi-threaded setting greyed out?".
                        Text(
                            text = stringResource(R.string.aria2_over_ghost),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier =
                                Modifier.fillMaxWidth()
                                    .padding(start = 48.dp, end = 16.dp, bottom = 12.dp),
                        )
                        PreferenceItem(
                            title = stringResource(id = R.string.concurrent_download),
                            description = stringResource(R.string.concurrent_download_desc),
                            icon = Icons.Outlined.OfflineBolt,
                            // Fast picks the part count itself until the user sets one here.
                            enabled = !isCustomCommandEnabled,
                            trailingIcon = {
                                Text(
                                    text =
                                        if (speedMode == SpeedMode.Fast && !partsUserSet)
                                            stringResource(R.string.concurrent_download_auto)
                                        else
                                            stringResource(
                                                R.string.concurrent_download_parts,
                                                CONCURRENT.getInt(),
                                            ),
                                    style = MaterialTheme.typography.labelMedium,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            },
                        ) {
                            showConcurrentDownloadDialog = true
                        }
                    }
                }

                item { PreferenceSubtitle(text = stringResource(R.string.general_settings)) }
                item {
                    PreferencesGroupCard {
                    var isRateLimitEnabled by remember { mutableStateOf(RATE_LIMIT.getBoolean()) }

                    PreferenceSwitchWithDivider(
                        title = stringResource(R.string.rate_limit),
                        description = stringResource(R.string.rate_limit_desc),
                        icon = Icons.Outlined.Speed,
                        enabled = !isCustomCommandEnabled,
                        isChecked = isRateLimitEnabled,
                        onChecked = {
                            isRateLimitEnabled = !isRateLimitEnabled
                            updateValue(RATE_LIMIT, isRateLimitEnabled)
                        },
                        onClick = { showRateLimitDialog = true },
                    )

                    var isDownloadWithCellularEnabled by remember {
                        mutableStateOf(CELLULAR_DOWNLOAD.getBoolean())
                    }
                    PreferenceSwitch(
                        title = stringResource(R.string.download_with_cellular),
                        description = stringResource(R.string.download_with_cellular_desc),
                        icon =
                            if (isDownloadWithCellularEnabled) Icons.Outlined.SignalCellular4Bar
                            else Icons.Outlined.SignalCellularConnectedNoInternet4Bar,
                        isChecked = isDownloadWithCellularEnabled,
                        onClick = {
                            isDownloadWithCellularEnabled = !isDownloadWithCellularEnabled
                            updateValue(CELLULAR_DOWNLOAD, isDownloadWithCellularEnabled)
                        },
                    )
                    }
                }

                item { PreferenceSubtitle(text = stringResource(id = R.string.advanced_settings)) }

                item {
                    PreferencesGroupCard {
                    PreferenceSwitchWithDivider(
                        title = stringResource(id = R.string.proxy),
                        description = stringResource(id = R.string.proxy_desc),
                        icon = Icons.Outlined.VpnKey,
                        isChecked = proxy,
                        onChecked = {
                            proxy = !proxy
                            PROXY.updateBoolean(proxy)
                        },
                        onClick = { showProxyDialog = true },
                        enabled = !isCustomCommandEnabled,
                    )
                    PreferenceSwitch(
                        title = stringResource(R.string.force_ipv4),
                        description = stringResource(id = R.string.force_ipv4_desc),
                        icon = Icons.Outlined.SettingsEthernet,
                        enabled = !isCustomCommandEnabled,
                        isChecked = forceIpv4,
                    ) {
                        forceIpv4 = !forceIpv4
                        FORCE_IPV4.updateBoolean(forceIpv4)
                    }
                    PreferenceItem(
                        title = stringResource(R.string.cookies),
                        description = stringResource(R.string.cookies_desc),
                        icon = Icons.Outlined.Cookie,
                        onClick = { navigateToCookieProfilePage() },
                    )
                    AdListsPreference()
                    }
                }
            }
        },
    )

    if (showConcurrentDownloadDialog) {
        ConcurrentDownloadDialog(
            onAuto =
                if (speedMode == SpeedMode.Fast) {
                    { PreferenceUtil.updateValue(PARTS_AUTO, true); partsUserSet = false }
                } else null,
            onSet = { partsUserSet = true },
        ) {
            showConcurrentDownloadDialog = false
        }
    }

    if (showRateLimitDialog) {
        RateLimitDialog { showRateLimitDialog = false }
    }
    if (showProxyDialog) {
        ProxyConfigurationDialog { showProxyDialog = false }
    }
}

/** EasyList + EasyPrivacy for the browser: shipped with the app, refreshed only when tapped. */
@Composable
private fun AdListsPreference() {
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    var updating by remember { mutableStateOf(false) }
    var updatedAt by remember { mutableLongStateOf(AdFilterLists.lastUpdated()) }
    PreferenceItem(
        title = stringResource(R.string.ad_lists_update),
        description =
            if (updating) stringResource(R.string.ad_lists_updating)
            else if (updatedAt == 0L) stringResource(R.string.ad_lists_never)
            else
                stringResource(
                    R.string.ad_lists_updated_at,
                    android.text.format.DateFormat.getDateFormat(context).format(java.util.Date(updatedAt)),
                ),
        icon = Icons.Outlined.Shield,
        enabled = !updating,
    ) {
        updating = true
        scope.launch {
            val result = withContext(Dispatchers.IO) { AdFilterLists.update() }
            updating = false
            updatedAt = AdFilterLists.lastUpdated()
            ToastUtil.makeToast(
                result.fold(
                    { context.getString(R.string.ad_lists_done, it) },
                    { context.getString(R.string.ad_lists_failed) },
                )
            )
        }
    }
}
