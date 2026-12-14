package com.sleeve.app.download

import com.sleeve.app.download.Task.TypeInfo
import com.sleeve.app.pythonbridge.SpotifyBridge
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit

/**
 * Looks up album art once for queued Spotify songs that have none, a few at a time. Art
 * already on the row is never replaced.
 */
internal class CatalogCoverFill(
    private val store: TaskStore,
    private val scope: CoroutineScope,
    private val lookup: (String) -> String = SpotifyBridge::coverFor,
    parallel: Int = 3,
    private val lookupDispatcher: CoroutineDispatcher = Dispatchers.IO,
) {
    private val slots = Semaphore(parallel)
    private val asked = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()

    fun fill(task: Task) {
        if (!needsCover(task, store.get(task) ?: return)) return
        if (!asked.add(task.id)) return
        scope.launch(lookupDispatcher) {
            val track = task.type as TypeInfo.MetadataTrack
            val cover = slots.withPermit { runCatching { lookup(track.trackId) }.getOrDefault("") }
            if (cover.isBlank() || !store.contains(task)) return@launch
            store.updateState(task) { state ->
                if (state.viewState.thumbnailUrl.isNullOrBlank()) {
                    state.copy(viewState = state.viewState.copy(thumbnailUrl = cover))
                } else {
                    state
                }
            }
        }
    }

    fun fillAll(tasks: Collection<Task>) = tasks.forEach(::fill)

    companion object {
        internal fun needsCover(task: Task, state: Task.State): Boolean {
            val track = task.type as? TypeInfo.MetadataTrack ?: return false
            return track.provider.equals("Spotify", ignoreCase = true) &&
                track.trackId.isNotBlank() &&
                track.cover.isBlank() &&
                state.viewState.thumbnailUrl.isNullOrBlank()
        }
    }
}
