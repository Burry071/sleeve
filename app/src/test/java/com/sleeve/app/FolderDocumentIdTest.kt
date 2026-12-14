package com.sleeve.app

import com.sleeve.app.util.FileUtil
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class FolderDocumentIdTest {
    @Test
    fun `a folder under another user's shared storage maps to that user's root`() {
        val root = "/storage/emulated/10"
        assertEquals("primary:Download/Sleeve", FileUtil.folderDocumentId("$root/Download/Sleeve", root = root))
        assertNull(FileUtil.folderDocumentId("/storage/emulated/0/Download", root = root))
        assertEquals("primary:", FileUtil.folderDocumentId("$root/", root = "$root/"))
    }
}
