package com.sleeve.app

import com.sleeve.app.download.BatchSummary
import com.sleeve.app.download.Task
import com.sleeve.app.ui.page.downloadv2.BatchPrimaryAction
import com.sleeve.app.ui.page.downloadv2.batchFolder
import com.sleeve.app.ui.page.downloadv2.batchPrimaryAction
import com.sleeve.app.util.DownloadUtil
import com.sleeve.app.util.FileUtil
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class BatchPrimaryActionTest {
    @Test
    fun `a running batch can only pause`() {
        val s = BatchSummary(total = 5, completed = 2, failed = 1, unfinished = 2)
        assertEquals(BatchPrimaryAction.Pause, batchPrimaryAction(s, canResume = true, onlyFailuresLeft = true, hasFolder = true))
    }

    @Test
    fun `after it stops, failures get retried and stopped songs resumed`() {
        val s = BatchSummary(total = 5, completed = 4, failed = 1)
        assertEquals(BatchPrimaryAction.RetryFailed, batchPrimaryAction(s, true, true, true))
        assertEquals(BatchPrimaryAction.Resume, batchPrimaryAction(s, true, false, true))
    }

    @Test
    fun `a finished batch opens its folder`() {
        val s = BatchSummary(total = 3, completed = 3)
        assertEquals(BatchPrimaryAction.OpenFolder, batchPrimaryAction(s, false, false, true))
        assertEquals(BatchPrimaryAction.None, batchPrimaryAction(s, false, false, false))
    }

    @Test
    fun `the folder is where most songs landed`() {
        fun done(path: String?) =
            Task(url = "https://x/" + path, preferences = DownloadUtil.DownloadPreferences.EMPTY) to
                Task.State(Task.DownloadState.Completed(path), null, Task.ViewState())
        val entries =
            listOf(
                done("/storage/emulated/0/Download/Sleeve/Mix/01 a.mp3"),
                done("/storage/emulated/0/Download/Sleeve/Mix/02 b.mp3"),
                done("/storage/emulated/0/Download/Other/c.mp3"),
                done(null),
            )
        assertEquals("/storage/emulated/0/Download/Sleeve/Mix", batchFolder(entries))
        assertNull(batchFolder(emptyList()))
    }

    @Test
    fun `only shared storage folders get a document id`() {
        assertEquals("primary:Download/Sleeve", FileUtil.folderDocumentId("/storage/emulated/0/Download/Sleeve/"))
        assertNull(FileUtil.folderDocumentId("/data/user/0/app/files"))
    }
}
