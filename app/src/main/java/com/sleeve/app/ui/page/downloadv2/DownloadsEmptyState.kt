package com.sleeve.app.ui.page.downloadv2

import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.PlaylistPlay
import androidx.compose.material.icons.outlined.ContentPaste
import androidx.compose.material.icons.outlined.DoneAll
import androidx.compose.material.icons.outlined.FileDownload
import androidx.compose.material.icons.outlined.Image
import androidx.compose.runtime.Composable
import androidx.compose.ui.res.stringResource
import com.sleeve.app.R
import com.sleeve.app.ui.component.EmptyState
import com.sleeve.app.ui.component.EmptyStateAction

/** The empty state for the open downloads tab, or nothing when [emptyState] is null. */
@Composable
internal fun DownloadsEmptyState(
    emptyState: EmptyStateKind?,
    hasPlaylists: Boolean,
    onPasteLink: () -> Unit,
    onPastePlaylist: () -> Unit,
    onPastePictures: () -> Unit,
    onShowPlaylists: () -> Unit,
) {
    val batchesNote =
        if (hasPlaylists) stringResource(R.string.batches_live_in_playlist) else null
    val pasteLink =
        EmptyStateAction(stringResource(R.string.paste_link), Icons.Outlined.ContentPaste, onPasteLink)
    when (emptyState) {
        EmptyStateKind.PLAYLIST_EMPTY ->
            EmptyState(
                icon = Icons.AutoMirrored.Outlined.PlaylistPlay,
                title = stringResource(R.string.no_playlists_yet),
                body = stringResource(R.string.no_playlists_hint),
                action =
                    EmptyStateAction(
                        stringResource(R.string.paste_playlist_link),
                        Icons.Outlined.ContentPaste,
                        onPastePlaylist,
                    ),
            )
        // An empty All must not read as "nothing is downloading" while a
        // playlist or book runs under Playlist.
        EmptyStateKind.ALL_ONLY_PLAYLISTS ->
            EmptyState(
                icon = Icons.AutoMirrored.Outlined.PlaylistPlay,
                title = stringResource(R.string.batches_live_in_playlist),
                action =
                    EmptyStateAction(stringResource(R.string.show_playlists), onClick = onShowPlaylists),
            )
        // Also the only place a first-time user can start without the FAB.
        EmptyStateKind.FIRST_TIME_EMPTY ->
            EmptyState(
                icon = Icons.Outlined.FileDownload,
                title = stringResource(R.string.you_ll_find_your_downloads_here),
                body = stringResource(R.string.download_hint),
                action = pasteLink,
            )
        EmptyStateKind.DOWNLOADING_EMPTY ->
            EmptyState(
                icon = Icons.Outlined.FileDownload,
                title = stringResource(R.string.empty_downloading_title),
                body =
                    listOfNotNull(stringResource(R.string.empty_downloading_hint), batchesNote)
                        .joinToString("\n"),
                action = pasteLink,
            )
        EmptyStateKind.FINISHED_EMPTY ->
            EmptyState(
                icon = Icons.Outlined.DoneAll,
                title = stringResource(R.string.empty_finished_title),
                body = batchesNote,
            )
        EmptyStateKind.PICTURES_EMPTY ->
            EmptyState(
                icon = Icons.Outlined.Image,
                title = stringResource(R.string.pictures_empty_title),
                body = stringResource(R.string.pictures_empty_hint),
                action =
                    EmptyStateAction(
                        stringResource(R.string.paste_image_link),
                        Icons.Outlined.ContentPaste,
                        onPastePictures,
                    ),
            )
        EmptyStateKind.CANCELED_EMPTY ->
            EmptyState(
                icon = Icons.Outlined.DoneAll,
                title = stringResource(R.string.empty_canceled_title),
                body = batchesNote,
            )
        null -> Unit
    }
}
