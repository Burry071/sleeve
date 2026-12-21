@file:OptIn(ExperimentalMaterial3ExpressiveApi::class)

package com.sleeve.app.ui.page.downloadv2

import android.content.res.Configuration
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.outlined.Cancel
import androidx.compose.material.icons.outlined.MoreVert
import androidx.compose.material.icons.rounded.AudioFile
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Download
import androidx.compose.material.icons.rounded.Error
import androidx.compose.material.icons.rounded.Image
import androidx.compose.material.icons.rounded.Pause
import androidx.compose.material.icons.rounded.Movie
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.RestartAlt
import androidx.compose.material.icons.rounded.Warning
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.CircularWavyProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.FilledIconButton
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilledTonalIconButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.LinearWavyProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ProgressIndicatorDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.sleeve.app.R
import com.sleeve.app.download.MatchPhase
import com.sleeve.app.download.MatchResult
import com.sleeve.app.download.Task
import com.sleeve.app.download.Task.DownloadState.Canceled
import com.sleeve.app.download.Task.DownloadState.Completed
import com.sleeve.app.download.Task.DownloadState.Error
import com.sleeve.app.download.Task.DownloadState.FetchingInfo
import com.sleeve.app.download.Task.DownloadState.Idle
import com.sleeve.app.download.Task.DownloadState.ReadyWithInfo
import com.sleeve.app.download.Task.DownloadState.Running
import com.sleeve.app.download.Task.RestartableAction
import com.sleeve.app.download.phase
import com.sleeve.app.ui.common.AsyncImageImpl
import com.sleeve.app.ui.common.LocalDarkTheme
import com.sleeve.app.ui.common.LocalFixedColorRoles
import com.sleeve.app.ui.common.motion.materialSharedAxisY
import com.sleeve.app.ui.theme.SealTheme
import com.sleeve.app.ui.theme.StatusTone
import com.sleeve.app.ui.theme.accent
import com.sleeve.app.ui.theme.container
import com.sleeve.app.ui.theme.onContainer
import com.sleeve.app.util.NetworkPolicy
import com.sleeve.app.util.toDurationText
import com.sleeve.app.util.toFileSizeText
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay

private val IconButtonSize = 64.dp
private val IconSize = 36.dp
private val CompactActionVisualSize = 40.dp
private val CompactActionIconSize = 20.dp
private val ActionButtonContainerColor: Color
    @Composable get() = LocalFixedColorRoles.current.onSecondaryFixed.copy(alpha = 0.68f)
private val ActionButtonContentColor: Color
    @Composable get() = LocalFixedColorRoles.current.secondaryFixed

/** True when a card has a non-blank artwork model to render as a 16:9 thumbnail. */
/** A clapperboard for video, a note for audio, a picture for images. */
internal fun mediaPlaceholderIcon(isAudio: Boolean, isImage: Boolean) =
    when {
        isAudio -> Icons.Rounded.AudioFile
        isImage -> Icons.Rounded.Image
        else -> Icons.Rounded.Movie
    }

internal fun hasVisualThumbnail(thumbnailModel: Any?): Boolean =
    when (thumbnailModel) {
        null -> false
        is String -> thumbnailModel.isNotBlank()
        else -> true
    }

/**
 * Omit the top-left percentage pill on Grid cards when [LiveTransferTelemetrySection]
 * already renders the live percentage next to the progress/chunk bar.
 */
internal fun shouldOmitProgressPercentageInStatePill(
    downloadState: Task.DownloadState,
    hasLiveTelemetry: Boolean,
): Boolean = hasLiveTelemetry && downloadState is Running

/** Thumbnail scrim keeps badge text legible over bright artwork. */
private val ThumbnailScrim: Brush =
    Brush.verticalGradient(
        0f to Color.Transparent,
        0.72f to Color.Black.copy(alpha = 0.08f),
        1f to Color.Black.copy(alpha = 0.42f),
    )

@Composable
fun VideoCardV2(
    modifier: Modifier = Modifier,
    viewState: Task.ViewState,
    stateIndicator: @Composable (BoxScope.() -> Unit)? = null,
    actionButton: @Composable (BoxScope.() -> Unit)? = null,
    progress: Float? = null,
    postProcessing: Boolean = false,
    liveTelemetry: TransferTelemetryUi? = null,
    footerContent: (@Composable () -> Unit)? = null,
    statusLine: Int? = null,
    statusText: String? = null,
    isAudio: Boolean = false,
    isImage: Boolean = false,
    pauseMotion: Boolean = false,
    fallbackUrl: String = "",
    onStatusClick: (() -> Unit)? = null,
    onButtonClick: () -> Unit,
) {
    with(viewState) {
        VideoCardV2(
            modifier = modifier,
            thumbnailModel = thumbnailUrl,
            title = title,
            uploader = uploader,
            duration = duration,
            fileSizeApprox = fileSizeApprox,
            stateIndicator = stateIndicator,
            actionButton = actionButton,
            progress = progress,
            postProcessing = postProcessing,
            liveTelemetry = liveTelemetry,
            footerContent = footerContent,
            statusLine = statusLine,
            statusText = statusText,
            isAudio = isAudio,
            isImage = isImage,
            pauseMotion = pauseMotion,
            fallbackUrl =
                fallbackUrl.ifBlank { url.takeUnless { it == "https://www.example.com" }.orEmpty() },
            onStatusClick = onStatusClick,
            onButtonClick = onButtonClick,
        )
    }
}

@Composable
fun VideoListItem(
    modifier: Modifier = Modifier,
    viewState: Task.ViewState,
    stateIndicator: @Composable (() -> Unit)? = null,
    statusLine: Int? = null,
    statusText: String? = null,
    progress: Float? = null,
    postProcessing: Boolean = false,
    liveTelemetry: TransferTelemetryUi? = null,
    footerContent: (@Composable () -> Unit)? = null,
    actionButton: (@Composable () -> Unit)? = null,
    isAudio: Boolean = false,
    isImage: Boolean = false,
    pauseMotion: Boolean = false,
    fallbackUrl: String = "",
    onStatusClick: (() -> Unit)? = null,
    onButtonClick: () -> Unit,
) {
    with(viewState) {
        VideoListItem(
            modifier = modifier,
            thumbnailModel = thumbnailUrl,
            title = title,
            uploader = uploader,
            duration = duration,
            fileSizeApprox = fileSizeApprox,
            stateIndicator = stateIndicator,
            statusLine = statusLine,
            statusText = statusText,
            progress = progress,
            postProcessing = postProcessing,
            liveTelemetry = liveTelemetry,
            footerContent = footerContent,
            actionButton = actionButton,
            isAudio = isAudio,
            isImage = isImage,
            pauseMotion = pauseMotion,
            fallbackUrl =
                fallbackUrl.ifBlank { url.takeUnless { it == "https://www.example.com" }.orEmpty() },
            onStatusClick = onStatusClick,
            onButtonClick = onButtonClick,
        )
    }
}

@Composable
fun VideoListItem(
    modifier: Modifier = Modifier,
    thumbnailModel: Any? = null,
    title: String = "",
    uploader: String = "",
    duration: Int = 0,
    fileSizeApprox: Double = .0,
    stateIndicator: @Composable (() -> Unit)? = null,
    statusLine: Int? = null,
    statusText: String? = null,
    progress: Float? = null,
    postProcessing: Boolean = false,
    liveTelemetry: TransferTelemetryUi? = null,
    footerContent: (@Composable () -> Unit)? = null,
    actionButton: (@Composable () -> Unit)? = null,
    isAudio: Boolean = false,
    isImage: Boolean = false,
    pauseMotion: Boolean = false,
    fallbackUrl: String = "",
    onStatusClick: (() -> Unit)? = null,
    onButtonClick: () -> Unit,
) {
    val displayTitle =
        remember(title, uploader, fallbackUrl) { formatDisplayTitle(title, uploader, fallbackUrl) }
    val resolvedUploader = displayTitle.subtitle.orEmpty()
    val hasThumbnail = hasVisualThumbnail(thumbnailModel)
    val staticProgress = shouldPauseContinuousMotion(rememberReducedMotion(), pauseMotion)
    val sizeText = if (!hasThumbnail && fileSizeApprox > 0) fileSizeApprox.toFileSizeText() else null
    val inlineMeta =
        remember(resolvedUploader, duration, sizeText, hasThumbnail) {
            if (hasThumbnail) {
                resolvedUploader
            } else {
                buildList {
                    resolvedUploader.takeIf { it.isNotBlank() }?.let(::add)
                    sizeText?.let(::add)
                    if (duration > 0) add(duration.toDurationText())
                }
                    .joinToString(" · ")
            }
        }

    Column(modifier = modifier) {
        Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.Top) {
            if (hasThumbnail) {
                Box(
                    modifier =
                        Modifier.width(160.dp)
                            .aspectRatio(16f / 9f, matchHeightConstraintsFirst = true)
                            .clip(MaterialTheme.shapes.medium)
                ) {
                    ListItemImage(modifier = Modifier.matchParentSize(), thumbnailModel = thumbnailModel)
                    Box(
                        modifier =
                            Modifier.matchParentSize().background(
                                brush =
                                    Brush.verticalGradient(
                                        0.55f to Color.Transparent,
                                        1f to Color.Black.copy(alpha = 0.36f),
                                    )
                            )
                    )
                    VideoInfoLabel(
                        modifier = Modifier.align(Alignment.BottomEnd),
                        duration = duration,
                        fileSizeApprox = fileSizeApprox,
                    )
                }
            } else {
                Box(
                    modifier =
                        Modifier.size(56.dp)
                            .clip(MaterialTheme.shapes.medium)
                            .background(MaterialTheme.colorScheme.surfaceContainerHigh),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        imageVector = mediaPlaceholderIcon(isAudio, isImage),
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.size(24.dp),
                    )
                }
            }
            Column(modifier = Modifier.weight(1f).padding(start = 12.dp)) {
                TitleText(
                    modifier = Modifier,
                    title = displayTitle.title,
                    uploader = inlineMeta,
                    contentPadding = PaddingValues(),
                )
                Spacer(modifier = Modifier.height(4.dp))
                stateIndicator?.invoke()
                // The same one-line status the card shows: a list row that
                // only said "Error" hid which error it was.
                if (statusText != null || statusLine != null) {
                    val statusModifier =
                        Modifier.padding(top = 2.dp).let { base ->
                            if (onStatusClick != null) {
                                base.clip(MaterialTheme.shapes.extraSmall)
                                    .clickable(onClick = onStatusClick)
                                    .padding(vertical = 2.dp)
                            } else {
                                base
                            }
                        }
                    Text(
                        text = statusText ?: stringResource(statusLine!!),
                        modifier = statusModifier,
                        style =
                            MaterialTheme.typography.bodySmall.copy(
                                fontFeatureSettings = "tnum"
                            ),
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                if (postProcessing) {
                    if (staticProgress) {
                        LinearProgressIndicator(
                            modifier = Modifier.fillMaxWidth().padding(top = 6.dp)
                        )
                    } else {
                        LinearWavyProgressIndicator(
                            modifier = Modifier.fillMaxWidth().padding(top = 6.dp)
                        )
                    }
                } else if (liveTelemetry != null) {
                    LiveTransferTelemetrySection(
                        telemetry = liveTelemetry,
                        fallbackProgress = progress,
                        compact = true,
                        pauseMotion = pauseMotion,
                        modifier = Modifier.padding(top = 6.dp),
                    )
                } else if (progress != null && progress >= 0f) {
                    if (staticProgress) {
                        LinearProgressIndicator(
                            progress = { progress },
                            modifier = Modifier.fillMaxWidth().padding(top = 6.dp),
                        )
                    } else {
                        LinearWavyProgressIndicator(
                            progress = { progress },
                            modifier = Modifier.fillMaxWidth().padding(top = 6.dp),
                        )
                    }
                }
                // Compact inline action row: primary action + overflow cleanly aligned.
                Row(
                    modifier = Modifier.fillMaxWidth().padding(top = 4.dp),
                    horizontalArrangement = Arrangement.End,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    actionButton?.invoke()
                    IconButton(onClick = onButtonClick) {
                        Icon(
                            imageVector = Icons.Outlined.MoreVert,
                            contentDescription = stringResource(R.string.show_more_actions),
                            modifier = Modifier.size(20.dp),
                        )
                    }
                }
            }
        }
        if (footerContent != null) {
            Row(modifier = Modifier.fillMaxWidth().padding(top = 6.dp)) {
                footerContent()
            }
        }
    }
}

@Preview
@Composable
@Preview(name = "Dark Mode", uiMode = Configuration.UI_MODE_NIGHT_YES)
private fun VideoListItemPreview() {
    SealTheme {
        val fakeStateList =
            listOf(
                Running(Job(), "", 0.58f),
                Error(throwable = Throwable(), RestartableAction.Download),
                FetchingInfo(Job(), ""),
                Canceled(RestartableAction.Download),
                ReadyWithInfo,
                Idle,
                Completed(null),
            )

        var downloadState: Task.DownloadState by remember { mutableStateOf(Idle) }

        LaunchedEffect(Unit) {
            fakeStateList.forEach {
                delay(2000)
                downloadState = it
            }
        }

        Surface {
            VideoListItem(
                modifier = Modifier.padding(vertical = 8.dp, horizontal = 20.dp),
                thumbnailModel = R.drawable.sample3,
                title = stringResource(R.string.video_title_sample_text),
                uploader = stringResource(R.string.video_creator_sample_text),
                stateIndicator = {
                    ListItemStateText(
                        modifier = Modifier.padding(top = 3.dp),
                        downloadState = downloadState,
                    )
                },
            ) {}
        }
    }
}

@Composable
fun VideoCardV2(
    modifier: Modifier = Modifier,
    thumbnailModel: Any? = null,
    title: String = "",
    uploader: String = "",
    duration: Int = 0,
    fileSizeApprox: Double = .0,
    stateIndicator: @Composable (BoxScope.() -> Unit)? = null,
    actionButton: @Composable (BoxScope.() -> Unit)? = null,
    progress: Float? = null,
    postProcessing: Boolean = false,
    liveTelemetry: TransferTelemetryUi? = null,
    footerContent: (@Composable () -> Unit)? = null,
    statusLine: Int? = null,
    statusText: String? = null,
    isAudio: Boolean = false,
    isImage: Boolean = false,
    pauseMotion: Boolean = false,
    fallbackUrl: String = "",
    onStatusClick: (() -> Unit)? = null,
    onButtonClick: () -> Unit,
) {
    val containerColor =
        MaterialTheme.colorScheme.run {
            if (LocalDarkTheme.current.isDarkTheme()) surfaceContainer else surfaceContainerLowest
        }
    val displayTitle =
        remember(title, uploader, fallbackUrl) { formatDisplayTitle(title, uploader, fallbackUrl) }
    val resolvedUploader = displayTitle.subtitle.orEmpty()
    val hasThumbnail = hasVisualThumbnail(thumbnailModel)
    val staticProgress = shouldPauseContinuousMotion(rememberReducedMotion(), pauseMotion)
    val denseBottom =
        (progress != null && progress >= 0f) ||
            postProcessing ||
            liveTelemetry != null ||
            footerContent != null ||
            statusLine != null ||
            statusText != null

    Card(
        modifier = modifier.fillMaxWidth(),
        shape = MaterialTheme.shapes.large,
        colors = CardDefaults.cardColors(containerColor = containerColor),
    ) {
        Column {
            if (hasThumbnail) {
                Box(Modifier.fillMaxWidth()) {
                    CardImage(modifier = Modifier, thumbnailModel = thumbnailModel)
                    Box(Modifier.matchParentSize().background(brush = ThumbnailScrim))
                    stateIndicator?.let { Box(Modifier.align(Alignment.TopStart)) { it(this) } }
                    actionButton?.let { Box(Modifier.align(Alignment.Center)) { it(this) } }
                    VideoInfoLabel(
                        modifier = Modifier.align(Alignment.BottomEnd),
                        duration = duration,
                        fileSizeApprox = fileSizeApprox,
                    )
                }
                Row(modifier = Modifier.fillMaxWidth()) {
                    TitleText(
                        modifier = Modifier.weight(1f),
                        title = displayTitle.title,
                        uploader = resolvedUploader,
                        contentPadding =
                            if (denseBottom)
                                PaddingValues(start = 16.dp, top = 12.dp, end = 8.dp, bottom = 8.dp)
                            else PaddingValues(16.dp),
                    )
                    IconButton(
                        onButtonClick,
                        modifier = Modifier.align(Alignment.CenterVertically),
                    ) {
                        Icon(
                            imageVector = Icons.Outlined.MoreVert,
                            contentDescription = stringResource(R.string.show_more_actions),
                            modifier = Modifier.size(20.dp),
                        )
                    }
                }
            } else {
                // Direct/CDN downloads have no artwork: replace the empty 16:9
                // gray slab with a compact tonal media tile + inline controls.
                val sizeText = if (fileSizeApprox > 0) fileSizeApprox.toFileSizeText() else null
                val compactSubtitle =
                    remember(resolvedUploader, sizeText, duration) {
                        buildList {
                            resolvedUploader.takeIf { it.isNotBlank() }?.let(::add)
                            sizeText?.let(::add)
                            if (duration > 0) add(duration.toDurationText())
                        }
                            .joinToString(" · ")
                    }
                Row(
                    modifier =
                        Modifier.fillMaxWidth()
                            .padding(
                                start = 16.dp,
                                top = 14.dp,
                                end = 4.dp,
                                bottom = if (denseBottom) 8.dp else 14.dp,
                            ),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Box(
                        modifier =
                            Modifier.size(48.dp)
                                .clip(MaterialTheme.shapes.medium)
                                .background(MaterialTheme.colorScheme.surfaceContainerHigh),
                        contentAlignment = Alignment.Center,
                    ) {
                        Icon(
                            imageVector = mediaPlaceholderIcon(isAudio, isImage),
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.size(24.dp),
                        )
                    }
                    Column(modifier = Modifier.weight(1f).padding(start = 12.dp, end = 4.dp)) {
                        TitleText(
                            modifier = Modifier,
                            title = displayTitle.title,
                            uploader = compactSubtitle,
                            contentPadding = PaddingValues(),
                        )
                        stateIndicator?.let { indicator ->
                            Box(modifier = Modifier.padding(top = 4.dp)) { indicator(this) }
                        }
                    }
                    actionButton?.let { action ->
                        Box(contentAlignment = Alignment.Center) { action(this) }
                    }
                    IconButton(onClick = onButtonClick) {
                        Icon(
                            imageVector = Icons.Outlined.MoreVert,
                            contentDescription = stringResource(R.string.show_more_actions),
                            modifier = Modifier.size(20.dp),
                        )
                    }
                }
            }
            if (statusText != null || statusLine != null) {
                val statusModifier =
                    Modifier.padding(
                        start = 16.dp,
                        end = 16.dp,
                        bottom = if (footerContent != null) 6.dp else 12.dp,
                    )
                        .let { base ->
                            if (onStatusClick != null) {
                                base.clip(MaterialTheme.shapes.extraSmall)
                                    .clickable(onClick = onStatusClick)
                                    .padding(vertical = 2.dp)
                            } else {
                                base
                            }
                        }
                Text(
                    text = statusText ?: stringResource(statusLine!!),
                    modifier = statusModifier,
                    style =
                        MaterialTheme.typography.bodySmall.copy(fontFeatureSettings = "tnum"),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            if (postProcessing) {
                // Bytes are all in; what is left is merging/extracting. The
                // percentage above would sit at 100% while nothing downloads,
                // so show motion and let the status line name the wait.
                if (staticProgress) {
                    LinearProgressIndicator(
                        modifier =
                            Modifier.fillMaxWidth()
                                .padding(start = 16.dp, end = 16.dp, bottom = 8.dp)
                    )
                } else {
                    LinearWavyProgressIndicator(
                        modifier =
                            Modifier.fillMaxWidth()
                                .padding(start = 16.dp, end = 16.dp, bottom = 8.dp)
                    )
                }
            } else if (liveTelemetry != null) {
                LiveTransferTelemetrySection(
                    telemetry = liveTelemetry,
                    fallbackProgress = progress,
                    compact = false,
                    pauseMotion = pauseMotion,
                    modifier =
                        Modifier.padding(
                            start = 16.dp,
                            end = 16.dp,
                            bottom = if (footerContent != null) 8.dp else 12.dp,
                        ),
                )
            } else if (progress != null && progress >= 0f) {
                Row(
                    modifier = Modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, bottom = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    if (staticProgress) {
                        LinearProgressIndicator(
                            progress = { progress },
                            modifier = Modifier.weight(1f),
                        )
                    } else {
                        val animatedProgress by
                            animateFloatAsState(
                                targetValue = progress,
                                animationSpec = ProgressIndicatorDefaults.ProgressAnimationSpec,
                                label = "cardProgress",
                            )
                        LinearWavyProgressIndicator(
                            progress = { animatedProgress },
                            modifier = Modifier.weight(1f),
                        )
                    }
                    Spacer(Modifier.width(12.dp))
                    Text(
                        text = "%.1f%%".format(progress * 100f),
                        style =
                            MaterialTheme.typography.labelLarge.copy(
                                fontFeatureSettings = "tnum",
                                fontWeight = FontWeight.SemiBold,
                            ),
                        color = MaterialTheme.colorScheme.primary,
                    )
                }
            }
            if (footerContent != null) {
                Row(
                    modifier = Modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, bottom = 14.dp),
                ) {
                    footerContent()
                }
            }
        }
    }
}

@Composable
@Preview
@Preview(name = "Dark Mode", uiMode = Configuration.UI_MODE_NIGHT_YES)
fun VideoCardV2Preview() {
    SealTheme {
        val downloadState = Error(throwable = Throwable(), action = RestartableAction.Download)
        VideoCardV2(
            thumbnailModel = R.drawable.sample3,
            title = stringResource(R.string.video_title_sample_text),
            uploader = stringResource(R.string.video_creator_sample_text),
            actionButton = { ActionButton(modifier = Modifier, downloadState = downloadState) {} },
            stateIndicator = {
                CardStateIndicator(modifier = Modifier, downloadState = downloadState)
            },
        ) {}
    }
}

@Composable
private fun CardImage(modifier: Modifier = Modifier, thumbnailModel: Any? = null) {
    if (thumbnailModel != null) {
        AsyncImageImpl(
            modifier =
                modifier
                    .padding()
                    .fillMaxWidth()
                    .aspectRatio(16f / 9f, matchHeightConstraintsFirst = true)
                    // Visible while the artwork loads, so the card never opens as a hole.
                    .background(MaterialTheme.colorScheme.surfaceContainerHighest),
            model = thumbnailModel,
            contentDescription = null,
            contentScale = ContentScale.Crop,
        )
    } else {
        Surface(
            modifier =
                modifier
                    .padding()
                    .fillMaxWidth()
                    .aspectRatio(16f / 9f, matchHeightConstraintsFirst = true),
            color = MaterialTheme.colorScheme.surfaceContainerHighest,
        ) {}
    }
}

@Composable
private fun ListItemImage(modifier: Modifier = Modifier, thumbnailModel: Any? = null) {
    if (thumbnailModel != null) {
        AsyncImageImpl(
            model = thumbnailModel,
            modifier =
                Modifier.width(160.dp)
                    .aspectRatio(16f / 9f, matchHeightConstraintsFirst = true)
                    .clip(MaterialTheme.shapes.medium)
                    .background(MaterialTheme.colorScheme.surfaceContainerHighest),
            contentScale = ContentScale.Crop,
            contentDescription = null,
        )
    } else {
        Box(
            modifier =
                modifier
                    .width(160.dp)
                    .aspectRatio(16f / 9f, matchHeightConstraintsFirst = true)
                    .clip(MaterialTheme.shapes.medium)
                    .background(MaterialTheme.colorScheme.surfaceContainerHighest)
        ) {}
    }
}

@Composable
private fun TitleText(
    modifier: Modifier = Modifier,
    title: String,
    uploader: String,
    contentPadding: PaddingValues = PaddingValues(16.dp),
) {
    Column(
        modifier = modifier.padding(contentPadding),
        horizontalAlignment = Alignment.Start,
        verticalArrangement = Arrangement.Top,
    ) {
        Text(
            text = title,
            style = MaterialTheme.typography.titleSmall,
            fontWeight = FontWeight.SemiBold,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
        )
        Text(
            modifier = Modifier.padding(top = 3.dp),
            text = uploader,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
private fun VideoInfoLabel(modifier: Modifier = Modifier, duration: Int, fileSizeApprox: Double) {
    // Direct/CDN lanes know neither size nor duration until the file lands.
    // "0.00 MB · 00:00" would be an invented value, so unknown parts are
    // dropped and a fully unknown label is not drawn at all.
    val parts =
        buildList {
            if (fileSizeApprox > 0) add(fileSizeApprox.toFileSizeText())
            if (duration > 0) add(duration.toDurationText())
        }
    if (parts.isEmpty()) return
    Surface(
        modifier = modifier.padding(10.dp),
        color = Color.Black.copy(alpha = 0.62f),
        shape = CircleShape,
    ) {
        Text(
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp),
            text = parts.joinToString(" · "),
            style = MaterialTheme.typography.labelSmall,
            color = Color.White,
        )
    }
}

/** Tonal pair for a state pill: [container, content]. */
@Composable
private fun statePillColors(downloadState: Task.DownloadState): Pair<Color, Color> {
    return when (downloadState) {
        is Error ->
            MaterialTheme.colorScheme.run { errorContainer to onErrorContainer }
        is Completed ->
            // A file that landed short is not a success: the error pair is the
            // same caution the song row and the review sheet use.
            if (downloadState.warning.isNotBlank()) {
                MaterialTheme.colorScheme.run { errorContainer to onErrorContainer }
            } else {
                val container = StatusTone.Done.container()
                val content = StatusTone.Done.onContainer()
                container to content
            }
        is Running, is FetchingInfo ->
            MaterialTheme.colorScheme.run { primaryContainer to onPrimaryContainer }
        else ->
            MaterialTheme.colorScheme.run { surfaceContainerHighest to onSurfaceVariant }
    }
}

@Composable
fun CardStateIndicator(
    modifier: Modifier = Modifier,
    downloadState: Task.DownloadState,
    match: MatchResult? = null,
    outerPadding: PaddingValues = PaddingValues(vertical = 12.dp, horizontal = 10.dp),
) {
    val matchPhase = match.phase
    val matchSkipped = match?.skipped == true
    // A held pick is stored as Canceled, but nothing was cancelled: the state
    // slot must say what the row needs, not borrow the cancel copy.
    val held = matchPhase == MatchPhase.Held
    AnimatedContent(
        targetState = downloadState to held,
        transitionSpec = {
            materialSharedAxisY(initialOffsetY = { it / 4 }, targetOffsetY = { -it / 4 })
        },
        contentKey = { (state, isHeld) -> "${state::class.simpleName}:$isHeld" },
        label = "cardStatePill",
        modifier = modifier,
    ) { (state, isHeld) ->
        val (container, content) = statePillColors(state)
        Surface(
            modifier = Modifier.padding(outerPadding),
            color = container,
            shape = CircleShape,
        ) {
            Row(
                modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                when (state) {
                    is Error -> {
                        Icon(
                            imageVector = Icons.Rounded.Error,
                            contentDescription = null,
                            tint = content,
                            modifier = Modifier.size(12.dp),
                        )
                        Spacer(Modifier.width(5.dp))
                    }
                    is Completed -> {
                        Icon(
                            imageVector =
                                if (state.warning.isNotBlank()) Icons.Rounded.Warning
                                else Icons.Filled.CheckCircle,
                            contentDescription = null,
                            tint = content,
                            modifier = Modifier.size(12.dp),
                        )
                        Spacer(Modifier.width(5.dp))
                    }
                    else -> Unit
                }
                Text(
                    text =
                        if (isHeld) stringResource(matchBadgeRes(MatchPhase.Held, matchSkipped))
                        else statePillText(state),
                    style =
                        MaterialTheme.typography.labelSmall.copy(
                            fontFeatureSettings = "tnum",
                            letterSpacing = 0.2.sp,
                        ),
                    color = content,
                    fontWeight = FontWeight.SemiBold,
                )
            }
        }
    }
}

@Composable
private fun statePillText(downloadState: Task.DownloadState): String =
    when (downloadState) {
        is Canceled ->
            stringResource(if (downloadState.paused) R.string.status_paused else R.string.status_canceled)
        is Completed ->
            if (downloadState.warning.isNotBlank()) stringResource(R.string.status_incomplete)
            else stringResource(R.string.status_downloaded)
        is Error -> stringResource(R.string.status_error)
        is FetchingInfo -> stringResource(R.string.status_fetching_video_info)
        Idle -> stringResource(R.string.status_enqueued)
        // A queued replacement waits on the metered gate, not on the pipeline.
        ReadyWithInfo ->
            if (NetworkPolicy.canStartDownloads()) stringResource(R.string.status_enqueued)
            else stringResource(R.string.download_waiting_wifi)
        is Running -> {
            val progress = downloadState.progress
            if (progress >= 0) "%.1f%%".format(progress * 100f)
            else stringResource(R.string.status_downloading)
        }
    }

@Composable
fun ListItemStateText(
    modifier: Modifier = Modifier,
    isDarkTheme: Boolean = LocalDarkTheme.current.isDarkTheme(),
    downloadState: Task.DownloadState,
    match: MatchResult? = null,
) {
    val matchPhase = match.phase
    val matchSkipped = match?.skipped == true
    val sizeModifier = Modifier.size(14.dp)
    val held = matchPhase == MatchPhase.Held

    AnimatedContent(
        downloadState to held,
        transitionSpec = {
            materialSharedAxisY(initialOffsetY = { it / 5 }, targetOffsetY = { -it / 5 })
        },
        contentKey = { (state, isHeld) -> "${state::class.simpleName}:$isHeld" },
    ) { (downloadState, isHeld) ->
        // Same wording as the card pill: the list used to say "Downloaded" for
        // a warning-completed file, "Enqueued" for a metered-parked one, and
        // "Canceled" for a held match.
        val text =
            if (isHeld) stringResource(matchBadgeRes(MatchPhase.Held, matchSkipped))
            else statePillText(downloadState)
        Row(modifier = modifier, verticalAlignment = Alignment.CenterVertically) {
            when (downloadState) {
                is Canceled -> {
                    Icon(
                        imageVector =
                            when {
                                isHeld -> Icons.Rounded.Warning
                                downloadState.paused -> Icons.Rounded.Pause
                                else -> Icons.Outlined.Cancel
                            },
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = sizeModifier,
                    )
                }
                is Completed -> {
                    if (downloadState.warning.isNotBlank()) {
                        Icon(
                            imageVector = Icons.Rounded.Warning,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.error,
                            modifier = sizeModifier,
                        )
                    } else {
                        val color = StatusTone.Done.accent()
                        Icon(
                            imageVector = Icons.Filled.CheckCircle,
                            contentDescription = null,
                            tint = color,
                            modifier = sizeModifier,
                        )
                    }
                }
                is Error -> {
                    Icon(
                        imageVector = Icons.Rounded.Error,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.error,
                        modifier = sizeModifier,
                    )
                }
                is FetchingInfo,
                Idle,
                ReadyWithInfo -> {
                    CircularProgressIndicator(modifier = sizeModifier, strokeWidth = 2.5.dp)
                }
                is Running -> {
                    val progress = downloadState.progress
                    CircularProgressIndicator(
                        progress = { progress },
                        modifier = sizeModifier,
                        strokeWidth = 2.5.dp,
                    )
                }
            }

            Spacer(Modifier.width(8.dp))

            Text(
                text = text,
                modifier = Modifier,
                style =
                    MaterialTheme.typography.labelMedium.merge(letterSpacing = 0.sp).let {
                        it.copy(fontFeatureSettings = "tnum")
                    },
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

/**
 * Inline retry action rendered on failed task cards. A login-walled failure
 * also offers the cookie route, so recovery does not require re-sharing the
 * link; a failed SD-card move offers the kept file instead, because retrying
 * the move is pointless while the chosen folder is unusable.
 */
@Composable
fun ErrorFooter(
    modifier: Modifier = Modifier,
    onRetry: () -> Unit,
    onRetryWithCookies: (() -> Unit)? = null,
    onShareKeptFile: (() -> Unit)? = null,
    showRetry: Boolean = true,
    cookiesPrimary: Boolean = false,
) {
    // No verticalScroll here: the card hosts this footer inside a Row, which
    // measures children with unbounded height, and a vertical scroller throws.
    Column(modifier = modifier) {
        // One filled control per card: the cookie route leads when the site asked for a session.
        if (cookiesPrimary) {
            onRetryWithCookies?.let {
                ErrorPrimaryButton(onClick = it, label = stringResource(R.string.retry_with_cookies))
            }
        }
        if (showRetry) {
            if (cookiesPrimary) {
                TextButton(onClick = onRetry, modifier = Modifier) {
                    Text(text = stringResource(R.string.retry))
                }
            } else {
                ErrorPrimaryButton(onClick = onRetry, label = stringResource(R.string.retry))
            }
        }
        if (!cookiesPrimary) {
            onRetryWithCookies?.let {
                TextButton(onClick = it, modifier = Modifier) {
                    Text(text = stringResource(R.string.retry_with_cookies))
                }
            }
        }
        onShareKeptFile?.let {
            TextButton(onClick = it, modifier = Modifier) {
                Text(text = stringResource(R.string.share_kept_file))
            }
        }
    }
}

@Composable
private fun ErrorPrimaryButton(onClick: () -> Unit, label: String) {
    FilledTonalButton(
        onClick = onClick,
        modifier = Modifier,
        colors =
            ButtonDefaults.filledTonalButtonColors(
                containerColor = MaterialTheme.colorScheme.errorContainer,
                contentColor = MaterialTheme.colorScheme.onErrorContainer,
            ),
    ) {
        Icon(
            imageVector = Icons.Rounded.RestartAlt,
            contentDescription = null,
            modifier = Modifier.size(18.dp),
        )
        Spacer(Modifier.width(6.dp))
        Text(text = label)
    }
}

@Composable
fun ActionButton(
    modifier: Modifier = Modifier,
    downloadState: Task.DownloadState,
    match: MatchResult? = null,
    compact: Boolean = false,
    pauseMotion: Boolean = false,
    showErrorRetry: Boolean = true,
    onActionPost: (UiAction) -> Unit,
) {
    val matchPhase = match.phase
    if (downloadState is Error && !showErrorRetry) return
    val staticMotion = shouldPauseContinuousMotion(rememberReducedMotion(), pauseMotion)
    if (compact) {
        CompactActionButton(
            modifier = modifier,
            downloadState = downloadState,
            match = match,
            showErrorRetry = showErrorRetry,
            onActionPost = onActionPost,
        )
        return
    }
    when (downloadState) {
        is Error -> {
            RestartButton(modifier = modifier) { onActionPost(UiAction.Resume) }
        }
        is Canceled -> {
            // A held book has no verified source: Resume would only earn a
            // refusal, and the pick is made in the review sheet, not here.
            ResumeButton(
                modifier = modifier,
                progress = downloadState.progress,
                enabled = matchPhase != MatchPhase.Held,
                staticMotion = staticMotion,
            ) {
                onActionPost(UiAction.Resume)
            }
        }
        is Completed -> {
            PlayVideoButton(modifier = modifier) {
                onActionPost(UiAction.OpenFile(downloadState.filePath))
            }
        }
        is FetchingInfo,
        ReadyWithInfo,
        Idle -> {
            ProgressButton(modifier = modifier, progress = -1f, staticMotion = staticMotion) {
                onActionPost(UiAction.Cancel)
            }
        }
        is Running -> {
            ProgressButton(
                modifier = modifier,
                progress = downloadState.progress,
                staticMotion = staticMotion,
            ) {
                onActionPost(UiAction.Cancel)
            }
        }
    }
}

@Composable
private fun CompactActionButton(
    modifier: Modifier = Modifier,
    downloadState: Task.DownloadState,
    match: MatchResult? = null,
    showErrorRetry: Boolean = true,
    onActionPost: (UiAction) -> Unit,
) {
    val matchPhase = match.phase
    if (downloadState is Error && !showErrorRetry) return
    val (icon, description, enabled, action) =
        when (downloadState) {
            is Error ->
                CompactActionSpec(
                    icon = Icons.Rounded.RestartAlt,
                    description = stringResource(R.string.restart),
                    enabled = true,
                    action = UiAction.Resume,
                )
            is Canceled ->
                CompactActionSpec(
                    icon = Icons.Rounded.Download,
                    description = stringResource(R.string.resume),
                    enabled = matchPhase != MatchPhase.Held,
                    action = UiAction.Resume,
                )
            is Completed ->
                CompactActionSpec(
                    icon = Icons.Rounded.PlayArrow,
                    description = stringResource(R.string.open_file),
                    enabled = true,
                    action = UiAction.OpenFile(downloadState.filePath),
                )
            is FetchingInfo,
            ReadyWithInfo,
            Idle,
            is Running ->
                CompactActionSpec(
                    icon = Icons.Rounded.Close,
                    description = stringResource(R.string.cancel),
                    enabled = true,
                    action = UiAction.Cancel,
                )
        }

    // Visual 40dp circle centered inside an explicit 48dp layout slot so its
    // 48dp touch target never overlaps an adjacent MoreVert IconButton.
    Box(modifier = modifier.size(48.dp), contentAlignment = Alignment.Center) {
        FilledTonalIconButton(
            onClick = { onActionPost(action) },
            enabled = enabled,
            modifier = Modifier.size(CompactActionVisualSize),
        ) {
            Icon(
                imageVector = icon,
                contentDescription = description,
                modifier = Modifier.size(CompactActionIconSize),
            )
        }
    }
}

private data class CompactActionSpec(
    val icon: androidx.compose.ui.graphics.vector.ImageVector,
    val description: String,
    val enabled: Boolean,
    val action: UiAction,
)

@Composable
private fun ResumeButton(
    modifier: Modifier = Modifier,
    progress: Float? = null,
    enabled: Boolean = true,
    staticMotion: Boolean = false,
    onClick: () -> Unit,
) {
    val background =
        if (enabled) ActionButtonContainerColor
        else ActionButtonContainerColor.copy(alpha = 0.32f)
    val contentColor =
        if (enabled) ActionButtonContentColor else ActionButtonContentColor.copy(alpha = 0.38f)

    Box(
        modifier =
            modifier
                .size(IconButtonSize)
                .clip(CircleShape)
                .drawBehind { drawCircle(background) }
                .clickable(
                    enabled = enabled,
                    onClickLabel = stringResource(R.string.resume),
                    onClick = onClick,
                )
    ) {
        if (progress != null) {
            if (staticMotion) {
                CircularProgressIndicator(
                    progress = { progress },
                    modifier = Modifier.size(IconButtonSize).align(Alignment.Center),
                    color = contentColor,
                    trackColor = Color.Transparent,
                )
            } else {
                CircularWavyProgressIndicator(
                    progress = { progress },
                    modifier = Modifier.size(IconButtonSize).align(Alignment.Center),
                    color = contentColor,
                    trackColor = Color.Transparent,
                )
            }
        }
        Icon(
            imageVector = Icons.Rounded.Download,
            contentDescription = stringResource(R.string.resume),
            modifier = Modifier.size(IconSize).align(Alignment.Center),
            tint = contentColor,
        )
    }
}

@Composable
fun RestartButton(modifier: Modifier = Modifier, onClick: () -> Unit) {
    val background = ActionButtonContainerColor

    Box(
        modifier =
            modifier
                .size(IconButtonSize)
                .clip(CircleShape)
                .drawBehind { drawCircle(background) }
                .clickable(onClickLabel = stringResource(R.string.restart), onClick = onClick)
    ) {
        Icon(
            imageVector = Icons.Rounded.RestartAlt,
            contentDescription = stringResource(R.string.restart),
            modifier = Modifier.size(IconSize).align(Alignment.Center),
            tint = ActionButtonContentColor,
        )
    }
}

@Composable
private fun PlayVideoButton(modifier: Modifier = Modifier, onClick: () -> Unit) {
    FilledIconButton(
        onClick = onClick,
        modifier = modifier.size(IconButtonSize),
        colors =
            IconButtonDefaults.filledIconButtonColors(
                containerColor = ActionButtonContainerColor,
                contentColor = ActionButtonContentColor,
            ),
    ) {
        Icon(
            imageVector = Icons.Rounded.PlayArrow,
            contentDescription = stringResource(R.string.open_file),
            modifier = Modifier.size(IconSize),
        )
    }
}

@Composable
private fun ProgressButton(
    modifier: Modifier = Modifier,
    progress: Float,
    staticMotion: Boolean = false,
    onClick: () -> Unit,
) {
    val background = ActionButtonContainerColor

    Box(
        modifier =
            modifier
                .size(IconButtonSize)
                .clip(CircleShape)
                .drawBehind { drawCircle(background) }
                .clickable(onClickLabel = stringResource(R.string.cancel), onClick = onClick)
    ) {
        if (staticMotion) {
            if (progress < 0) {
                CircularProgressIndicator(
                    modifier = Modifier.size(IconButtonSize).align(Alignment.Center),
                    color = ActionButtonContentColor,
                    trackColor = Color.Transparent,
                )
            } else {
                CircularProgressIndicator(
                    progress = { progress },
                    modifier = Modifier.size(IconButtonSize).align(Alignment.Center),
                    color = ActionButtonContentColor,
                    trackColor = Color.Transparent,
                )
            }
        } else if (progress < 0) {
            CircularWavyProgressIndicator(
                modifier = Modifier.size(IconButtonSize).align(Alignment.Center),
                color = ActionButtonContentColor,
                trackColor = Color.Transparent,
            )
        } else {
            val animatedProgress by
                animateFloatAsState(
                    progress,
                    animationSpec = ProgressIndicatorDefaults.ProgressAnimationSpec,
                    label = "progress",
                )
            CircularWavyProgressIndicator(
                { animatedProgress },
                modifier = Modifier.size(IconButtonSize).align(Alignment.Center),
                color = ActionButtonContentColor,
                trackColor = Color.Transparent,
            )
        }
        Icon(
            imageVector = Icons.Rounded.Close,
            contentDescription = stringResource(R.string.cancel),
            modifier = Modifier.align(Alignment.Center).size(IconSize),
            tint = ActionButtonContentColor,
        )
    }
}
