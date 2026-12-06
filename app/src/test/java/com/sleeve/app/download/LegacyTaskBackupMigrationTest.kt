package com.sleeve.app.download

import com.sleeve.app.util.DownloadUtil
import com.sleeve.app.util.decodeTaskListBackupJson
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class LegacyTaskBackupMigrationTest {

    private val serializerJson = Json {
        ignoreUnknownKeys = true
        allowStructuredMapKeys = true
    }

    @Test
    fun `task list backup written before package rename decodes with state intact`() {
        val t1 =
            Task(
                url = "https://example.com/video.mp4",
                type = Task.TypeInfo.URL,
                preferences = DownloadUtil.DownloadPreferences.EMPTY,
                id = "t1",
            )
        val t2 =
            Task(
                url = "https://example.com/done.mp4",
                type = Task.TypeInfo.Playlist(index = 2),
                preferences = DownloadUtil.DownloadPreferences.EMPTY.copy(extractAudio = true),
                id = "t2",
            )
        val original =
            mapOf(
                t1 to
                    Task.State(
                        downloadState =
                            Task.DownloadState.Canceled(
                                action = Task.RestartableAction.Download,
                                progress = 0.4f,
                            ),
                        videoInfo = null,
                        viewState = Task.ViewState(url = t1.url, title = "Example Video"),
                    ),
                t2 to
                    Task.State(
                        downloadState =
                            Task.DownloadState.Completed(
                                filePath = "/sdcard/Download/Sleeve/done.mp4"
                            ),
                        videoInfo = null,
                        viewState = Task.ViewState(url = t2.url, title = "Track 2"),
                    ),
            )

        val preRenamePkg = listOf("com", "junkfood", "seal").joinToString(".")
        val legacyJson =
            serializerJson
                .encodeToString<Map<Task, Task.State>>(original)
                .replace("com.sleeve.app.", "$preRenamePkg.")
        assertTrue(legacyJson.contains("\"$preRenamePkg."))

        val restored = decodeTaskListBackupJson(legacyJson)

        assertEquals(2, restored.size)
        val canceledEntry = restored.entries.first { it.key.id == "t1" }
        assertTrue(canceledEntry.key.type is Task.TypeInfo.URL)
        val canceledState = canceledEntry.value.downloadState as Task.DownloadState.Canceled
        assertTrue(canceledState.action is Task.RestartableAction.Download)
        assertEquals(0.4f, canceledState.progress ?: -1f, 0.001f)

        val completedEntry = restored.entries.first { it.key.id == "t2" }
        assertEquals(Task.TypeInfo.Playlist(index = 2), completedEntry.key.type)
        val completedState = completedEntry.value.downloadState as Task.DownloadState.Completed
        assertEquals("/sdcard/Download/Sleeve/done.mp4", completedState.filePath)
    }
}
