package com.sleeve.app.ui.page.downloadv2

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.AnimatedVisibilityScope
import androidx.compose.animation.ExperimentalSharedTransitionApi
import androidx.compose.animation.SharedTransitionScope
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.spring
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import com.sleeve.app.download.BatchGroup
import com.sleeve.app.download.Task

/**
 * The open playlist's detail page. It grows out of its compact card; opened from the Playlist
 * tab menu there is no card, so it fades and scales.
 */
@Composable
internal fun PlaylistDetailOverlay(
    openGroup: BatchGroup?,
    botCheckPaused: Boolean = false,
    reducedMotion: Boolean,
    onBack: () -> Unit,
    onStop: (String) -> Unit,
    onResume: (String) -> Unit,
    onOpenCookies: () -> Unit = {},
    onSongClick: (Task) -> Unit,
    onSongAction: (Task, UiAction) -> Unit,
) {
    AnimatedVisibility(
        visible = openGroup != null,
        enter =
            if (reducedMotion) fadeIn()
            else
                fadeIn() +
                    scaleIn(
                        initialScale = 0.92f,
                        animationSpec = spring(stiffness = Spring.StiffnessMediumLow),
                    ),
        exit = if (reducedMotion) fadeOut() else fadeOut() + scaleOut(targetScale = 0.96f),
    ) {
        // Keeps the last group on screen while the exit animation runs.
        var shown by remember { mutableStateOf(openGroup) }
        if (openGroup != null) shown = openGroup
        shown?.let { group ->
            Surface(
                modifier =
                    Modifier.fillMaxSize()
                        .playlistBounds(group.batch.id, reducedMotion, this@AnimatedVisibility)
            ) {
                PlaylistDetailPage(
                    group = group,
                    botCheckPaused = botCheckPaused,
                    onBack = onBack,
                    onStop = { onStop(group.batch.id) },
                    onResume = { onResume(group.batch.id) },
                    onOpenCookies = onOpenCookies,
                    onSongClick = onSongClick,
                    onSongAction = onSongAction,
                )
            }
        }
    }
}

/** Shared bounds between a compact playlist card and its detail; off with reduced motion. */
@OptIn(ExperimentalSharedTransitionApi::class)
@Composable
internal fun Modifier.playlistBounds(
    batchId: String,
    reducedMotion: Boolean,
    visibilityScope: AnimatedVisibilityScope,
): Modifier {
    val scope = LocalPlaylistTransition.current
    if (reducedMotion || scope == null) return this
    return with(scope) {
        this@playlistBounds.sharedBounds(
            rememberSharedContentState(key = "playlist:" + batchId),
            animatedVisibilityScope = visibilityScope,
            resizeMode = SharedTransitionScope.ResizeMode.RemeasureToBounds,
        )
    }
}

@OptIn(ExperimentalSharedTransitionApi::class)
internal val LocalPlaylistTransition = staticCompositionLocalOf<SharedTransitionScope?> { null }
