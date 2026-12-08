package com.sleeve.app.ui.page.settings.troubleshooting

import android.util.Log
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.OpenInNew
import androidx.compose.material.icons.outlined.Cookie
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material.icons.outlined.Spellcheck
import androidx.compose.material.icons.outlined.Update
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedCard
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.sleeve.app.R
import com.sleeve.app.download.DownloaderV2
import com.sleeve.app.download.engine.redactUrls
import com.sleeve.app.ui.common.Route
import com.sleeve.app.ui.common.booleanState
import com.sleeve.app.ui.component.PreferenceInfo
import com.sleeve.app.ui.component.PreferenceItem
import com.sleeve.app.ui.component.PreferenceSubtitle
import com.sleeve.app.ui.component.PreferenceSwitch
import com.sleeve.app.ui.component.PreferencesGroupCard
import com.sleeve.app.ui.page.settings.BasePreferencePage
import com.sleeve.app.ui.page.settings.general.YtdlpUpdateChannelDialog
import com.sleeve.app.util.PreferenceUtil.getInt
import com.sleeve.app.util.PreferenceUtil.getString
import com.sleeve.app.util.PreferenceUtil.updateBoolean
import com.sleeve.app.util.RESTRICT_FILENAMES
import com.sleeve.app.util.UpdateOutcome
import com.sleeve.app.util.UpdateUtil
import com.sleeve.app.util.UpdaterPolicy
import com.sleeve.app.util.YT_DLP_LAST_FAILURE_REASON
import com.sleeve.app.util.YT_DLP_UPDATE_FAILURES
import com.sleeve.app.util.makeToast
import com.yausername.youtubedl_android.YoutubeDL
import kotlinx.coroutines.launch
import org.koin.compose.koinInject

@Composable
fun TroubleShootingPage(
    modifier: Modifier = Modifier,
    onNavigateTo: (String) -> Unit,
    onBack: () -> Unit,
    downloader: DownloaderV2 = koinInject(),
) {
    val uriHandler = LocalUriHandler.current
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    BasePreferencePage(
        modifier = modifier,
        title = stringResource(R.string.trouble_shooting),
        onBack = onBack,
    ) {
        LazyColumn(contentPadding = it) {
            item {
                OutlinedCard(modifier = Modifier.padding(16.dp)) {
                    PreferenceInfo(
                        modifier = Modifier,
                        text = stringResource(R.string.issue_tracker_hint),
                    )
                    PreferenceItem(
                        title = "Sleeve repository",
                        description = "Report issues and track updates",
                        icon = Icons.AutoMirrored.Outlined.OpenInNew,
                        onClick = { uriHandler.openUri(com.sleeve.app.SleeveRepo.REPO_URL) },
                    )
                    PreferenceItem(
                        title = "Sleeve releases",
                        description = "New builds and updates",
                        icon = Icons.AutoMirrored.Outlined.OpenInNew,
                        onClick = { uriHandler.openUri(com.sleeve.app.SleeveRepo.RELEASES_URL) },
                    )

                    val knownIssueUrlYtdlp = "https://github.com/yt-dlp/yt-dlp/issues"
                    PreferenceItem(
                        title = "yt-dlp issue tracker (upstream)",
                        description = null,
                        icon = Icons.AutoMirrored.Outlined.OpenInNew,
                        onClick = { uriHandler.openUri(knownIssueUrlYtdlp) },
                    )

                    Spacer(Modifier.height(8.dp))
                }
            }
            item { PreferenceSubtitle(text = stringResource(R.string.update)) }
            item {
                PreferencesGroupCard {
                var isUpdating by remember { mutableStateOf(false) }
                var showYtdlpDialog by remember { mutableStateOf(false) }

                // Bumped after every attempt so the engine version and the
                // failure suffix are re-read once the outcome is known.
                var versionTick by remember { mutableIntStateOf(0) }
                val engineVersion =
                    remember(versionTick) {
                        YoutubeDL.getInstance().version(context.applicationContext)
                    }
                val versionLine = engineVersion ?: context.getString(R.string.ytdlp_update)
                val failureCount = remember(versionTick) { YT_DLP_UPDATE_FAILURES.getInt() }
                val failureReason = remember(versionTick) {
                    YT_DLP_LAST_FAILURE_REASON.getString()
                }
                // The suffix only ever sits next to a real version string, and
                // only from the second consecutive failure.
                val description =
                    if (engineVersion != null && failureCount >= 2 && failureReason.isNotBlank()) {
                        stringResource(
                            R.string.ytdlp_update_failed_suffix,
                            engineVersion,
                            failureReason,
                        )
                    } else {
                        versionLine
                    }
                PreferenceItem(
                    title = stringResource(id = R.string.ytdlp_update_action),
                    description = description,
                    leadingIcon = {
                        if (isUpdating) {
                            CircularProgressIndicator(
                                modifier =
                                    Modifier.padding(start = 8.dp, end = 16.dp)
                                        .size(24.dp)
                                        .padding(2.dp)
                            )
                        } else {
                            Icon(
                                imageVector = Icons.Outlined.Update,
                                contentDescription = null,
                                modifier = Modifier.padding(start = 8.dp, end = 16.dp).size(24.dp),
                                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    },
                    onClick = {
                        when {
                            isUpdating -> Unit
                            !UpdaterPolicy.canAttempt(downloader.activeTransfers()) ->
                                context.makeToast(R.string.ytdlp_update_finish_downloads)
                            else -> {
                                UpdateUtil.beginManualAttempt()
                                isUpdating = true
                                versionTick++
                                scope.launch {
                                    val outcome = UpdateUtil.updateYtDlp()
                                    isUpdating = false
                                    versionTick++
                                    when (outcome) {
                                        is UpdateOutcome.Succeeded ->
                                            context.makeToast(
                                                context.getString(R.string.yt_dlp_up_to_date) +
                                                    (outcome.version?.let { " ($it)" } ?: "")
                                            )
                                        is UpdateOutcome.Failed -> {
                                            Log.w("Troubleshooting", "yt-dlp update failed: ${redactUrls(outcome.cause.message)}")
                                            context.makeToast(
                                                context.getString(R.string.yt_dlp_update_fail)
                                            )
                                        }
                                        UpdateOutcome.Busy ->
                                            context.makeToast(
                                                context.getString(R.string.ytdlp_update_busy)
                                            )
                                    }
                                }
                            }
                        }
                    },
                    onClickLabel = stringResource(id = R.string.update),
                    trailingIcon = {
                        IconButton(onClick = { showYtdlpDialog = true }) {
                            Icon(
                                imageVector = Icons.Outlined.Settings,
                                contentDescription = stringResource(id = R.string.open_settings),
                            )
                        }
                    },
                )
                if (showYtdlpDialog) {
                    YtdlpUpdateChannelDialog(onDismissRequest = { showYtdlpDialog = false })
                }
                }
            }

            item { PreferenceSubtitle(text = stringResource(R.string.network)) }
            item {
                PreferencesGroupCard {
                PreferenceItem(
                    title = stringResource(R.string.cookies),
                    description = stringResource(R.string.cookies_desc),
                    icon = Icons.Outlined.Cookie,
                    onClick = { onNavigateTo(Route.COOKIE_PROFILE) },
                )
                }
            }
            item { PreferenceSubtitle(text = stringResource(R.string.download_directory)) }
            item {
                PreferencesGroupCard {
                var restrictFilenames by RESTRICT_FILENAMES.booleanState
                PreferenceSwitch(
                    title = stringResource(id = R.string.restrict_filenames),
                    icon = Icons.Outlined.Spellcheck,
                    description = stringResource(id = R.string.restrict_filenames_desc),
                    isChecked = restrictFilenames,
                ) {
                    restrictFilenames = !restrictFilenames
                    RESTRICT_FILENAMES.updateBoolean(restrictFilenames)
                }
                }
            }
        }
    }
}
