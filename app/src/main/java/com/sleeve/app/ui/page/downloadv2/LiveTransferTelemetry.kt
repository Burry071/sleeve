@file:OptIn(ExperimentalMaterial3ExpressiveApi::class)

package com.sleeve.app.ui.page.downloadv2

import android.app.ActivityManager
import android.content.Context
import android.provider.Settings
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Bolt
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.LinearWavyProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ProgressIndicatorDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.sleeve.app.ghostengine.GhostEngine
import java.util.Locale

/** Visual tone family for the active transfer engine pill on download cards. */
enum class EngineBadgeKind {
    GHOST,
    NM3U8,
    YTDLP,
    ARIA2,
}

/** One chunk slot in the live multi-segment visualizer bar. */
data class SegmentBarSlot(
    val index: Int,
    val fraction: Float,
    val active: Boolean,
    val completed: Boolean,
)

/** Pure UI model rendered by [LiveTransferTelemetrySection] on active cards. */
data class TransferTelemetryUi(
    val engineLabel: String,
    val badgeKind: EngineBadgeKind,
    val segments: List<SegmentBarSlot> = emptyList(),
    val speedText: String? = null,
    val etaText: String? = null,
    val bytesText: String? = null,
    val failoverNotice: String? = null,
    val overallFraction: Float? = null,
) {
    /** Compact tabular-numeral speed + ETA line shown opposite the engine pill. */
    val metricsLine: String?
        get() =
            buildList {
                    speedText?.let { add(it) }
                    etaText?.let { add("ETA $it") }
                }
                .takeIf { it.isNotEmpty() }
                ?.joinToString(" · ")
}

private const val MAX_DISPLAY_ETA_SECONDS = 99L * 3600L

/**
 * Pure policy for disabling continuous wave / spring animations on reduced-motion
 * settings (`ANIMATOR_DURATION_SCALE <= 0`) or low-RAM Android Go devices.
 */
internal fun shouldReduceMotion(animatorDurationScale: Float, isLowRamDevice: Boolean): Boolean =
    animatorDurationScale <= 0f || isLowRamDevice

/**
 * Pause continuous wave / spring progress animations when either reduced-motion
 * is active or the parent list is actively scrolling so scroll frames stay under 16.6ms.
 */
internal fun shouldPauseContinuousMotion(reducedMotion: Boolean, isScrolling: Boolean): Boolean =
    reducedMotion || isScrolling

/** Progress percentage with one decimal, locale-independent so de/fr keep `59.0%`. */
internal fun formatProgressPercent(progress: Float): String =
    String.format(Locale.US, "%.1f%%", progress * 100f)

/** Format transfer throughput in bytes/sec with tabular-friendly units. */
internal fun formatTransferSpeed(speedBps: Long): String? {
    if (speedBps <= 0L) return null
    return when {
        speedBps < 1_024L -> "$speedBps B/s"
        speedBps < 1_048_576L -> String.format(Locale.US, "%.0f KB/s", speedBps / 1_024.0)
        else -> String.format(Locale.US, "%.1f MB/s", speedBps / 1_048_576.0)
    }
}

/** Estimate remaining time from bytes downloaded, total size, and current speed. */
internal fun formatTransferEta(
    downloadedBytes: Long,
    totalBytes: Long,
    speedBps: Long,
): String? {
    if (totalBytes <= 0L || speedBps <= 0L || downloadedBytes >= totalBytes) return null
    val remainingBytes = (totalBytes - downloadedBytes).coerceAtLeast(0L)
    val seconds = (remainingBytes / speedBps).coerceAtLeast(1L)
    if (seconds > MAX_DISPLAY_ETA_SECONDS) return null
    return when {
        seconds < 60L -> "${seconds}s"
        seconds < 3_600L -> String.format(Locale.US, "%dm %02ds", seconds / 60L, seconds % 60L)
        else -> String.format(Locale.US, "%dh %02dm", seconds / 3_600L, (seconds % 3_600L) / 60L)
    }
}

private fun formatCompactBytes(bytes: Long): String {
    val safe = bytes.coerceAtLeast(0L)
    return when {
        safe < 1_024L -> "$safe B"
        safe < 1_048_576L -> String.format(Locale.US, "%.0f KB", safe / 1_024.0)
        safe < 1_073_741_824L -> String.format(Locale.US, "%.1f MB", safe / 1_048_576.0)
        else -> String.format(Locale.US, "%.2f GB", safe / 1_073_741_824.0)
    }
}

/** Format transferred/total bytes cleanly, omitting unknown totals. */
internal fun formatTransferBytes(downloadedBytes: Long, totalBytes: Long): String? {
    if (downloadedBytes <= 0L && totalBytes <= 0L) return null
    val done = formatCompactBytes(downloadedBytes)
    return if (totalBytes > 0L) "$done / ${formatCompactBytes(totalBytes)}" else done
}

/** Map a wire engine label into a canonical display badge and color family. */
internal fun classifyEngineBadge(engineName: String): Pair<String, EngineBadgeKind>? {
    val trimmed = engineName.trim()
    if (trimmed.isEmpty()) return null
    return when {
        trimmed.startsWith("ghost", ignoreCase = true) -> trimmed to EngineBadgeKind.GHOST
        trimmed.startsWith("n_m3u8", ignoreCase = true) -> "N_m3u8DL-RE" to EngineBadgeKind.NM3U8
        trimmed.equals("aria2c", ignoreCase = true) -> "aria2c" to EngineBadgeKind.ARIA2
        trimmed.equals("yt-dlp", ignoreCase = true) -> "yt-dlp" to EngineBadgeKind.YTDLP
        else -> trimmed to EngineBadgeKind.YTDLP
    }
}

private fun inferEngineFromProgressText(progressText: String): Pair<String, EngineBadgeKind>? {
    val line = progressText.lineSequence().lastOrNull { it.isNotBlank() }?.trim() ?: return null
    return when {
        line.startsWith("Ghost:", ignoreCase = true) -> "Ghost" to EngineBadgeKind.GHOST
        line.startsWith("N_m3u8DL-RE:", ignoreCase = true) ->
            "N_m3u8DL-RE" to EngineBadgeKind.NM3U8
        line.startsWith("[#") -> "aria2c" to EngineBadgeKind.ARIA2
        line.startsWith("[download]", ignoreCase = true) -> "yt-dlp" to EngineBadgeKind.YTDLP
        else -> null
    }
}

/**
 * Derive the active-card telemetry state from [GhostEngine.EngineProgress] (backed by
 * `TaskProgressRegistry.progressFlowFor(taskId)`), falling back gracefully to engine
 * badge detection from [fallbackProgressText] before the first structured tick arrives.
 */
internal fun buildTransferTelemetryUi(
    progress: GhostEngine.EngineProgress?,
    fallbackProgressText: String = "",
    fallbackProgress: Float? = null,
): TransferTelemetryUi? {
    val clampedFallback = fallbackProgress?.takeIf { it >= 0f }?.coerceIn(0f, 1f)
    if (progress != null) {
        val (label, kind) =
            classifyEngineBadge(progress.engineName)
                ?: if (progress.segments.size > 1) {
                    "Ghost ${progress.segments.size}x" to EngineBadgeKind.GHOST
                } else {
                    inferEngineFromProgressText(fallbackProgressText) ?: return null
                }
        val segmentSlots =
            if (progress.segments.size > 1) {
                progress.segments
                    .sortedBy { it.index }
                    .map { seg ->
                        SegmentBarSlot(
                            index = seg.index,
                            fraction = seg.fraction,
                            active = seg.active,
                            completed = seg.isCompleted,
                        )
                    }
            } else {
                emptyList()
            }
        val overallFraction =
            when {
                progress.totalBytes > 0L ->
                    (progress.downloadedBytes.toFloat() / progress.totalBytes).coerceIn(0f, 1f)
                clampedFallback != null -> clampedFallback
                else -> null
            }
        val failoverNotice =
            progress.failoverReason
                .trim()
                .takeIf { it.isNotEmpty() }
                ?.let { "Switched from Ghost ($it)" }
        return TransferTelemetryUi(
            engineLabel = label,
            badgeKind = kind,
            segments = segmentSlots,
            speedText = formatTransferSpeed(progress.speedBps),
            etaText =
                formatTransferEta(progress.downloadedBytes, progress.totalBytes, progress.speedBps),
            bytesText = formatTransferBytes(progress.downloadedBytes, progress.totalBytes),
            failoverNotice = failoverNotice,
            overallFraction = overallFraction,
        )
    }

    val (fallbackLabel, fallbackKind) = inferEngineFromProgressText(fallbackProgressText) ?: return null
    return TransferTelemetryUi(
        engineLabel = fallbackLabel,
        badgeKind = fallbackKind,
        segments = emptyList(),
        overallFraction = clampedFallback,
    )
}

@Composable
internal fun rememberReducedMotion(): Boolean {
    val context = LocalContext.current
    return remember(context) {
        val scale =
            runCatching {
                    Settings.Global.getFloat(
                        context.contentResolver,
                        Settings.Global.ANIMATOR_DURATION_SCALE,
                        1f,
                    )
                }
                .getOrDefault(1f)
        val lowRam =
            runCatching {
                    val am = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
                    am?.isLowRamDevice == true
                }
                .getOrDefault(false)
        shouldReduceMotion(animatorDurationScale = scale, isLowRamDevice = lowRam)
    }
}

@Composable
private fun engineBadgeColors(kind: EngineBadgeKind): Pair<Color, Color> =
    when (kind) {
        EngineBadgeKind.GHOST ->
            MaterialTheme.colorScheme.run { primaryContainer to onPrimaryContainer }
        EngineBadgeKind.NM3U8 ->
            MaterialTheme.colorScheme.run { tertiaryContainer to onTertiaryContainer }
        EngineBadgeKind.YTDLP,
        EngineBadgeKind.ARIA2 ->
            MaterialTheme.colorScheme.run { secondaryContainer to onSecondaryContainer }
    }

/**
 * M3 Expressive Engine Badge pill (`Ghost 8x` / `N_m3u8DL-RE` / `yt-dlp` / `aria2c`)
 * paired with tabular-numeral Speed/ETA and either the live N-segment chunk bar
 * (single Canvas pass) or a reduced-motion-aware continuous progress indicator.
 */
@Composable
internal fun LiveTransferTelemetrySection(
    telemetry: TransferTelemetryUi,
    fallbackProgress: Float? = null,
    compact: Boolean = false,
    pauseMotion: Boolean = false,
    modifier: Modifier = Modifier,
) {
    val reducedMotion = shouldPauseContinuousMotion(rememberReducedMotion(), pauseMotion)
    val effectiveProgress =
        telemetry.overallFraction ?: fallbackProgress?.takeIf { it >= 0f }?.coerceIn(0f, 1f)
    val (badgeContainer, badgeContent) = engineBadgeColors(telemetry.badgeKind)

    Column(
        modifier = modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(if (compact) 4.dp else 6.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Surface(color = badgeContainer, shape = CircleShape) {
                Row(
                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 2.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    if (telemetry.badgeKind == EngineBadgeKind.GHOST) {
                        Icon(
                            imageVector = Icons.Rounded.Bolt,
                            contentDescription = null,
                            tint = badgeContent,
                            modifier = Modifier.size(12.dp),
                        )
                        Spacer(Modifier.width(3.dp))
                    }
                    Text(
                        text = telemetry.engineLabel,
                        style =
                            MaterialTheme.typography.labelSmall.copy(
                                fontFeatureSettings = "tnum",
                                fontWeight = FontWeight.SemiBold,
                                letterSpacing = 0.2.sp,
                            ),
                        color = badgeContent,
                        maxLines = 1,
                    )
                }
            }
            val rightText = telemetry.metricsLine ?: telemetry.bytesText
            if (rightText != null) {
                Spacer(Modifier.width(8.dp))
                Text(
                    text = rightText,
                    style =
                        (if (compact) MaterialTheme.typography.labelSmall
                            else MaterialTheme.typography.labelMedium)
                            .copy(fontFeatureSettings = "tnum"),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }

        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (telemetry.segments.size > 1) {
                LiveSegmentChunkBar(
                    segments = telemetry.segments,
                    modifier = Modifier.weight(1f).height(if (compact) 5.dp else 7.dp),
                )
            } else if (effectiveProgress != null) {
                if (reducedMotion) {
                    LinearProgressIndicator(
                        progress = { effectiveProgress },
                        modifier = Modifier.weight(1f),
                        trackColor = MaterialTheme.colorScheme.surfaceContainerHighest,
                    )
                } else {
                    val animatedProgress by
                        animateFloatAsState(
                            targetValue = effectiveProgress,
                            animationSpec = ProgressIndicatorDefaults.ProgressAnimationSpec,
                            label = "telemetryProgress",
                        )
                    LinearWavyProgressIndicator(
                        progress = { animatedProgress },
                        modifier = Modifier.weight(1f),
                    )
                }
            } else {
                if (reducedMotion) {
                    LinearProgressIndicator(
                        modifier = Modifier.weight(1f),
                        trackColor = MaterialTheme.colorScheme.surfaceContainerHighest,
                    )
                } else {
                    LinearWavyProgressIndicator(modifier = Modifier.weight(1f))
                }
            }

            if (!compact && effectiveProgress != null) {
                Spacer(Modifier.width(12.dp))
                Text(
                    text = formatProgressPercent(effectiveProgress),
                    style =
                        MaterialTheme.typography.labelLarge.copy(
                            fontFeatureSettings = "tnum",
                            fontWeight = FontWeight.SemiBold,
                        ),
                    color = MaterialTheme.colorScheme.primary,
                )
            }
        }

        val caption =
            if (compact) {
                telemetry.failoverNotice
            } else {
                when {
                    telemetry.failoverNotice != null && telemetry.bytesText != null ->
                        "${telemetry.failoverNotice} · ${telemetry.bytesText}"
                    telemetry.failoverNotice != null -> telemetry.failoverNotice
                    telemetry.metricsLine != null -> telemetry.bytesText
                    else -> null
                }
            }
        if (caption != null) {
            Text(
                text = caption,
                style =
                    (if (compact) MaterialTheme.typography.labelSmall
                        else MaterialTheme.typography.bodySmall)
                        .copy(fontFeatureSettings = "tnum"),
                color =
                    if (telemetry.failoverNotice != null) MaterialTheme.colorScheme.tertiary
                    else MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

/**
 * Single-pass Canvas rendering N live chunk bars (typically 8 on standard devices,
 * 4 on low-RAM devices) with zero per-segment composable or animation allocations.
 */
@Composable
internal fun LiveSegmentChunkBar(
    segments: List<SegmentBarSlot>,
    modifier: Modifier = Modifier,
) {
    val trackColor = MaterialTheme.colorScheme.surfaceContainerHighest
    val activeColor = MaterialTheme.colorScheme.primary
    val completedColor = MaterialTheme.colorScheme.primary.copy(alpha = 0.82f)
    val idleColor = MaterialTheme.colorScheme.secondary.copy(alpha = 0.72f)
    val activeCount = segments.count { it.active }
    val doneCount = segments.count { it.completed }
    val description =
        "${segments.size} segments, $activeCount active, $doneCount completed"

    Canvas(
        modifier = modifier.fillMaxWidth().semantics { contentDescription = description },
    ) {
        val count = segments.size
        if (count <= 0 || size.width <= 0f || size.height <= 0f) return@Canvas
        val gapPx = 3.dp.toPx()
        val totalGap = gapPx * (count - 1)
        val segWidth = ((size.width - totalGap) / count).coerceAtLeast(2f)
        val radius = CornerRadius(size.height / 2f, size.height / 2f)

        segments.forEachIndexed { i, seg ->
            val left = i * (segWidth + gapPx)
            drawRoundRect(
                color = trackColor,
                topLeft = Offset(left, 0f),
                size = Size(segWidth, size.height),
                cornerRadius = radius,
            )
            val fillWidth = (segWidth * seg.fraction.coerceIn(0f, 1f))
            if (fillWidth > 0.5f) {
                val fillColor =
                    when {
                        seg.active -> activeColor
                        seg.completed -> completedColor
                        else -> idleColor
                    }
                drawRoundRect(
                    color = fillColor,
                    topLeft = Offset(left, 0f),
                    size = Size(fillWidth, size.height),
                    cornerRadius = radius,
                )
            }
        }
    }
}
