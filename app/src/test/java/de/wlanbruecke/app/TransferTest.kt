package de.wlanbruecke.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream

class TransferTest {
    @Test
    fun `percent counts all files together`() {
        assertEquals(0, TransferProgress.percentOf(index = 0, total = 4, done = 0, size = 100))
        assertEquals(37, TransferProgress.percentOf(index = 1, total = 4, done = 50, size = 100))
        assertEquals(100, TransferProgress.percentOf(index = 3, total = 4, done = 999, size = 100))
        assertNull(TransferProgress.percentOf(index = 0, total = 1, done = 5, size = -1))
    }

    @Test
    fun `folder from the pc cannot leave the download folder`() {
        assertEquals("", MediaSaver.subfolder(""))
        assertEquals("/Urlaub 2026/Tag 1", MediaSaver.subfolder("Urlaub 2026/Tag 1"))
        assertEquals("/a/b", MediaSaver.subfolder("../a/./..\\b//"))
    }

    @Test
    fun `progress stream counts every byte`() {
        val seen = mutableListOf<Long>()
        ProgressStream(ByteArrayInputStream(ByteArray(100_000))) { seen += it }.use { it.readBytes() }
        assertEquals(100_000L, seen.last())
        assertTrue(seen == seen.sorted())
    }

    @Test
    fun `new file with an old name is a new version`() {
        val item = OutboxItem("f_1", "file", "a.txt", "text/plain", 5, "2026-01-01T00:00:00", null)
        assertTrue(item.version != item.copy(createdAt = "2026-01-02T00:00:00").version)
        assertEquals(item.version, item.copy(folder = "x").version)
    }
}
