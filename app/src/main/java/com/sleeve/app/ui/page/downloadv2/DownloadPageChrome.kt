package com.sleeve.app.ui.page.downloadv2

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.List
import androidx.compose.material.icons.outlined.FileDownload
import androidx.compose.material.icons.outlined.GridView
import androidx.compose.material.icons.outlined.Language
import androidx.compose.material.icons.outlined.Menu
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material3.FilledIconButton
import androidx.compose.material3.FloatingActionButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.windowsizeclass.WindowWidthSizeClass
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.sleeve.app.R
import com.sleeve.app.ui.common.LocalDarkTheme
import com.sleeve.app.ui.common.LocalWindowWidthState
import com.sleeve.app.ui.common.rememberBatterySettings

@Composable
fun Header(
    modifier: Modifier = Modifier,
    onMenuOpen: () -> Unit = {},
    onOpenBrowser: () -> Unit = {},
) {
    val windowWidthSizeClass = LocalWindowWidthState.current
    when (windowWidthSizeClass) {
        WindowWidthSizeClass.Expanded -> {
            HeaderExpanded(modifier = modifier, onOpenBrowser = onOpenBrowser)
        }
        else -> {
            HeaderCompact(
                modifier = modifier,
                onMenuOpen = onMenuOpen,
                onOpenBrowser = onOpenBrowser,
            )
        }
    }
}

@Composable
private fun HeaderCompact(
    modifier: Modifier = Modifier,
    onMenuOpen: () -> Unit,
    onOpenBrowser: () -> Unit,
) {
    Row(
        modifier = modifier.fillMaxWidth().height(64.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        IconButton(onClick = onMenuOpen, modifier = Modifier) {
            Icon(
                imageVector = Icons.Outlined.Menu,
                contentDescription = stringResource(R.string.show_navigation_drawer),
                modifier = Modifier,
            )
        }
        Spacer(modifier = Modifier.width(4.dp))
        Text(
            stringResource(R.string.nav_active_downloads),
            style =
                MaterialTheme.typography.titleLarge.copy(
                    fontSize = 20.sp,
                    fontWeight = FontWeight.Medium,
                ),
            modifier = Modifier.weight(1f),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        IconButton(onClick = onOpenBrowser) {
            Icon(
                imageVector = Icons.Outlined.Language,
                contentDescription = stringResource(R.string.browse_and_grab),
            )
        }
    }
}

@Composable
private fun HeaderExpanded(modifier: Modifier = Modifier, onOpenBrowser: () -> Unit) {
    Row(
        modifier = modifier.fillMaxWidth().height(64.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Spacer(modifier = Modifier.width(4.dp))
        Text(
            stringResource(R.string.nav_active_downloads),
            style = MaterialTheme.typography.headlineSmall.copy(fontWeight = FontWeight.Medium),
            modifier = Modifier.weight(1f),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        IconButton(onClick = onOpenBrowser) {
            Icon(
                imageVector = Icons.Outlined.Language,
                contentDescription = stringResource(R.string.browse_and_grab),
            )
        }
    }
    Spacer(Modifier.height(4.dp))
}

@Composable
fun FABs(
    modifier: Modifier = Modifier,
    downloadCallback: () -> Unit = {},
) {
    val expanded = LocalWindowWidthState.current != WindowWidthSizeClass.Compact
    Column(
        modifier = modifier.padding(6.dp),
        horizontalAlignment = Alignment.End,
    ) {
        FloatingActionButton(
            onClick = downloadCallback,
            content = {
                if (expanded) {
                    Row(
                        modifier = Modifier.widthIn(min = 80.dp).padding(horizontal = 16.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Icon(Icons.Outlined.FileDownload, contentDescription = null)
                        Spacer(Modifier.width(12.dp))
                        Text(stringResource(R.string.download))
                    }
                } else {
                    Icon(
                        Icons.Outlined.FileDownload,
                        contentDescription = stringResource(R.string.download),
                    )
                }
            },
            modifier = Modifier.padding(vertical = 12.dp),
        )
    }
}


@OptIn(ExperimentalLayoutApi::class)
@Composable
fun SubHeader(
    modifier: Modifier = Modifier,
    containerColor: Color =
        MaterialTheme.colorScheme.run {
            if (LocalDarkTheme.current.isDarkTheme()) surfaceContainer else surfaceContainerLowest
        },
    videoCount: Int = 0,
    audioCount: Int = 0,
    imageCount: Int = 0,
    isGridView: Boolean = true,
    onToggleView: () -> Unit,
    /** Removes finished cards, never their files. Null hides the action. */
    onClearFinished: (() -> Unit)? = null,
    /** Removes canceled/errored cards, never their files. Null hides the action. */
    onClearCanceled: (() -> Unit)? = null,
    /** Restarts retryable canceled/errored cards. Null hides the action. */
    onRetryCanceled: (() -> Unit)? = null,
) {
    val text =
        listOfNotNull(
                pluralStringResource(R.plurals.video_count, videoCount)
                    .format(videoCount)
                    .takeIf { videoCount > 0 },
                pluralStringResource(R.plurals.audio_count, audioCount)
                    .format(audioCount)
                    .takeIf { audioCount > 0 },
                pluralStringResource(R.plurals.image_count, imageCount)
                    .format(imageCount)
                    .takeIf { imageCount > 0 },
            )
            .joinToString(", ")

    FlowRow(
        modifier = modifier.fillMaxWidth().padding(top = 12.dp, bottom = 12.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Text(
            text = text,
            modifier =
                Modifier.padding(start = 8.dp, end = 8.dp).align(Alignment.CenterVertically),
            style = MaterialTheme.typography.labelLarge,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )

        FlowRow(
            modifier = Modifier.align(Alignment.CenterVertically),
            horizontalArrangement = Arrangement.End,
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            if (onClearFinished != null) {
                TextButton(
                    onClick = onClearFinished,
                    modifier = Modifier.align(Alignment.CenterVertically),
                    contentPadding = PaddingValues(horizontal = 8.dp),
                ) {
                    Text(
                        text = stringResource(R.string.clear_finished),
                        maxLines = 1,
                        softWrap = false,
                    )
                }
            }

            if (onRetryCanceled != null) {
                TextButton(
                    onClick = onRetryCanceled,
                    modifier = Modifier.align(Alignment.CenterVertically),
                    contentPadding = PaddingValues(horizontal = 8.dp),
                ) {
                    Text(
                        text = stringResource(R.string.retry_all),
                        maxLines = 1,
                        softWrap = false,
                    )
                }
            }

            if (onClearCanceled != null) {
                TextButton(
                    onClick = onClearCanceled,
                    modifier = Modifier.align(Alignment.CenterVertically),
                    contentPadding = PaddingValues(horizontal = 8.dp),
                ) {
                    Text(
                        text = stringResource(R.string.clear_canceled),
                        maxLines = 1,
                        softWrap = false,
                    )
                }
            }

            FilledIconButton(
                onClick = onToggleView,
                modifier =
                    Modifier.align(Alignment.CenterVertically)
                        .clearAndSetSemantics {}
                        .size(32.dp),
                colors = IconButtonDefaults.filledIconButtonColors(containerColor = containerColor),
            ) {
                Icon(
                    imageVector =
                        if (isGridView) Icons.AutoMirrored.Outlined.List else Icons.Outlined.GridView,
                    contentDescription = null,
                    modifier = Modifier.size(16.dp),
                )
            }
        }
    }
}

/** One line over the list after a restore: the queue outlived an app kill. */
@Composable
internal fun InterruptedRestoreHint(onDismiss: () -> Unit) {
    val battery = rememberBatterySettings()
    Surface(
        shape = MaterialTheme.shapes.medium,
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
        modifier = Modifier.fillMaxWidth().padding(bottom = 8.dp),
    ) {
        Column(modifier = Modifier.padding(start = 12.dp, end = 4.dp, top = 4.dp, bottom = 10.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = stringResource(R.string.interrupted_downloads_title),
                    modifier = Modifier.weight(1f),
                    style = MaterialTheme.typography.titleSmall,
                )
                IconButton(onClick = onDismiss) {
                    Icon(
                        imageVector = Icons.Rounded.Close,
                        contentDescription = stringResource(R.string.close),
                        modifier = Modifier.size(18.dp),
                    )
                }
            }
            Text(
                text = stringResource(R.string.interrupted_downloads_desc),
                modifier = Modifier.padding(end = 8.dp),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Text(
                text = stringResource(R.string.battery_settings),
                modifier =
                    Modifier.padding(top = 6.dp)
                        .clip(MaterialTheme.shapes.small)
                        .clickable { battery.open() }
                        .padding(vertical = 2.dp),
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.primary,
            )
        }
    }
}

/**
 * One banner for everything waiting on Wi-Fi, in place of a "Download anyway" on every
 * row. The button starts all waiting items for this session only.
 */
@Composable
internal fun MeteredBanner(
    waiting: Int,
    onDownloadAnyway: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Surface(
        modifier = modifier.fillMaxWidth().padding(bottom = 8.dp),
        color = MaterialTheme.colorScheme.secondaryContainer,
        contentColor = MaterialTheme.colorScheme.onSecondaryContainer,
        shape = MaterialTheme.shapes.large,
    ) {
        Row(
            modifier = Modifier.padding(start = 16.dp, end = 8.dp, top = 4.dp, bottom = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = stringResource(R.string.download_waiting_wifi_count, waiting),
                style = MaterialTheme.typography.bodyMedium,
                modifier = Modifier.weight(1f),
            )
            TextButton(onClick = onDownloadAnyway) {
                Text(stringResource(R.string.download_anyway))
            }
        }
    }
}
