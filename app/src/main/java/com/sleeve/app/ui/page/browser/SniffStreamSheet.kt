package com.sleeve.app.ui.page.browser

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Download
import androidx.compose.material.icons.rounded.ExpandLess
import androidx.compose.material.icons.rounded.ExpandMore
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.sleeve.app.R
import com.sleeve.app.download.engine.RankedStreamBuckets
import com.sleeve.app.download.engine.StreamCapture
import com.sleeve.app.download.engine.StreamCaptureRanker
import com.sleeve.app.download.engine.StreamMediaKind
import com.sleeve.app.download.engine.showsDrmNote
import com.sleeve.app.util.toFileSizeText

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SniffStreamSheet(
    buckets: RankedStreamBuckets,
    onGrabStream: (StreamCapture) -> Unit,
    onDismissRequest: () -> Unit,
    drmDetected: Boolean = false,
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val onlyOther = buckets.primary.isEmpty() && buckets.embedded.isEmpty()
    var showOtherFiles by remember(onlyOther) { mutableStateOf(onlyOther) }
    // "Best" only means something when there is a choice.
    val markBest = buckets.primary.size > 1

    ModalBottomSheet(
        onDismissRequest = onDismissRequest,
        sheetState = sheetState,
    ) {
        Column(modifier = Modifier.fillMaxWidth().navigationBarsPadding()) {
            Row(
                modifier = Modifier.fillMaxWidth().padding(start = 20.dp, end = 8.dp, bottom = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = stringResource(R.string.browser_detected_streams),
                        style = MaterialTheme.typography.titleLarge,
                        color = MaterialTheme.colorScheme.onSurface,
                    )
                    Text(
                        text =
                            stringResource(
                                if (showsDrmNote(drmDetected, buckets)) R.string.card_error_drm_unsupported
                                else R.string.browser_non_drm_note
                            ),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(top = 2.dp),
                    )
                }
                IconButton(onClick = onDismissRequest) {
                    Icon(
                        imageVector = Icons.Rounded.Close,
                        contentDescription = stringResource(R.string.close),
                    )
                }
            }

            HorizontalDivider(modifier = Modifier.padding(top = 8.dp))

            LazyColumn(
                modifier = Modifier.fillMaxWidth(),
                contentPadding = PaddingValues(horizontal = 16.dp, vertical = 12.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                itemsIndexed(
                    items = buckets.primary,
                    key = { index, capture -> "primary:$index:${capture.url}" },
                ) { index, capture ->
                    StreamCaptureRow(
                        capture = capture,
                        best = markBest && index == 0,
                        onClick = { onGrabStream(capture) },
                    )
                }

                if (buckets.embedded.isNotEmpty()) {
                    item(key = "embedded_header") {
                        Column(
                            modifier =
                                Modifier.fillMaxWidth()
                                    .padding(horizontal = 8.dp, vertical = 10.dp),
                            verticalArrangement = Arrangement.spacedBy(2.dp),
                        ) {
                            Text(
                                text = stringResource(R.string.browser_embedded_videos),
                                style = MaterialTheme.typography.labelLarge,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            if (buckets.primary.isEmpty()) {
                                Text(
                                    text = stringResource(R.string.browser_press_play_hint),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        }
                    }
                    itemsIndexed(
                        items = buckets.embedded,
                        key = { index, capture -> "embedded:$index:${capture.url}" },
                    ) { _, capture ->
                        StreamCaptureRow(
                            capture = capture,
                            onClick = { onGrabStream(capture) },
                        )
                    }
                }

                if (buckets.other.isNotEmpty()) {
                    item(key = "other_header") {
                        Row(
                            modifier =
                                Modifier.fillMaxWidth()
                                    .clip(MaterialTheme.shapes.medium)
                                    .clickable { showOtherFiles = !showOtherFiles }
                                    .padding(horizontal = 8.dp, vertical = 10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(
                                text =
                                    stringResource(
                                        R.string.browser_other_detected_files,
                                        buckets.other.size,
                                    ),
                                style = MaterialTheme.typography.labelLarge,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.weight(1f),
                            )
                            Icon(
                                imageVector =
                                    if (showOtherFiles) Icons.Rounded.ExpandLess
                                    else Icons.Rounded.ExpandMore,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }

                    if (showOtherFiles) {
                        itemsIndexed(
                            items = buckets.other,
                            key = { index, capture -> "other:$index:${capture.url}" },
                        ) { _, capture ->
                            StreamCaptureRow(
                                capture = capture,
                                onClick = { onGrabStream(capture) },
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun StreamCaptureRow(
    capture: StreamCapture,
    onClick: () -> Unit,
    best: Boolean = false,
) {
    val title =
        capture.suggestedTitle().ifBlank { capture.label.ifBlank { capture.hostDisplay() } }
    val host = capture.hostDisplay()
    val sizeText =
        if (capture.estimatedSizeBytes > 0L) capture.estimatedSizeBytes.toFileSizeText() else null
    val details =
        listOfNotNull(
                StreamCaptureRanker.resolutionLabel(capture)?.takeIf { it != title },
                sizeText,
                host.takeIf { it.isNotBlank() },
            )
            .joinToString(" · ")
    val bestText = stringResource(R.string.browser_best)
    val bestColor = MaterialTheme.colorScheme.primary
    val drmText = stringResource(R.string.browser_drm_protected)
    val drmColor = MaterialTheme.colorScheme.error
    val metadata =
        buildAnnotatedString {
            val tag = if (capture.drm) drmText else if (best) bestText else null
            if (tag != null) {
                withStyle(
                    SpanStyle(color = if (capture.drm) drmColor else bestColor, fontWeight = FontWeight.SemiBold),
                ) {
                    append(tag)
                }
                if (details.isNotEmpty()) append(" · ")
            }
            append(details)
        }

    // A DRM row says why it is listed and offers nothing to tap.
    Surface(
        onClick = onClick,
        enabled = !capture.drm,
        shape = MaterialTheme.shapes.large,
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            StreamKindBadge(kind = capture.mediaKind)

            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                Text(
                    text = title,
                    style =
                        MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold),
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
                if (metadata.isNotBlank()) {
                    Text(
                        text = metadata,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }

            if (!capture.drm) {
                Icon(
                    imageVector = Icons.Rounded.Download,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.primary,
                )
            }
        }
    }
}

@Composable
private fun StreamKindBadge(kind: StreamMediaKind) {
    val (label, containerColor, contentColor) = streamKindStyle(kind)
    Surface(
        shape = CircleShape,
        color = containerColor,
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.SemiBold),
            color = contentColor,
            maxLines = 1,
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
        )
    }
}

@Composable
private fun streamKindStyle(kind: StreamMediaKind): Triple<String, Color, Color> =
    when (kind) {
        StreamMediaKind.PAGE ->
            Triple(
                stringResource(R.string.browser_badge_page),
                MaterialTheme.colorScheme.primaryContainer,
                MaterialTheme.colorScheme.onPrimaryContainer,
            )
        StreamMediaKind.HLS ->
            Triple(
                stringResource(R.string.browser_badge_hls),
                MaterialTheme.colorScheme.primaryContainer,
                MaterialTheme.colorScheme.onPrimaryContainer,
            )
        StreamMediaKind.DASH ->
            Triple(
                stringResource(R.string.browser_badge_dash),
                MaterialTheme.colorScheme.tertiaryContainer,
                MaterialTheme.colorScheme.onTertiaryContainer,
            )
        StreamMediaKind.MP4 ->
            Triple(
                stringResource(R.string.browser_badge_mp4),
                MaterialTheme.colorScheme.secondaryContainer,
                MaterialTheme.colorScheme.onSecondaryContainer,
            )
        StreamMediaKind.AUDIO ->
            Triple(
                stringResource(R.string.audio),
                MaterialTheme.colorScheme.secondaryContainer,
                MaterialTheme.colorScheme.onSecondaryContainer,
            )
        StreamMediaKind.OTHER ->
            Triple(
                stringResource(R.string.browser_badge_stream),
                MaterialTheme.colorScheme.surfaceContainerHighest,
                MaterialTheme.colorScheme.onSurfaceVariant,
            )
    }
