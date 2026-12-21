package com.sleeve.app.ui.page.settings.troubleshooting

import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.OpenInNew
import androidx.compose.material.icons.outlined.Cookie
import androidx.compose.material.icons.outlined.Spellcheck
import androidx.compose.material.icons.outlined.Update
import androidx.compose.material3.OutlinedCard
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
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
import com.sleeve.app.ui.common.Route
import com.sleeve.app.ui.common.booleanState
import com.sleeve.app.ui.component.PreferenceInfo
import com.sleeve.app.ui.component.PreferenceItem
import com.sleeve.app.ui.component.PreferenceSubtitle
import com.sleeve.app.ui.component.PreferenceSwitch
import com.sleeve.app.ui.component.PreferencesGroupCard
import com.sleeve.app.ui.page.settings.BasePreferencePage
import com.sleeve.app.util.PreferenceUtil.updateBoolean
import com.sleeve.app.util.RESTRICT_FILENAMES
import com.yausername.youtubedl_android.YoutubeDL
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
                    // Updating lives in General; the row shows what is installed and opens it.
                    PreferenceItem(
                        title = stringResource(id = R.string.ytdlp_update_action),
                        description =
                            remember { YoutubeDL.getInstance().version(context.applicationContext) }
                                ?: stringResource(R.string.ytdlp_version_unknown),
                        icon = Icons.Outlined.Update,
                        onClick = { onNavigateTo(Route.GENERAL_DOWNLOAD_PREFERENCES) },
                    )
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
