package com.ogh.app

import com.ogh.shared.domain.LocalRecordingItem
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class LocalRecordingLibraryTest {

    @Test
    fun listRecordings_customSafFolder_usesSafOnAllApiLevels() {
        val bridge = FakeLibraryBridge()
        val api24 = LocalRecordingLibrary.listRecordings(bridge, "content://tree/custom", sdkInt = 24)
        val api34 = LocalRecordingLibrary.listRecordings(bridge, "content://tree/custom", sdkInt = 34)
        assertEquals(listOf("saf.mp4"), api24.map(LocalRecordingItem::displayName))
        assertEquals(listOf("saf.mp4"), api34.map(LocalRecordingItem::displayName))
    }

    @Test
    fun listRecordings_defaultFolder_routesBySdkVersion() {
        val bridge = FakeLibraryBridge()
        val api28 = LocalRecordingLibrary.listRecordings(bridge, folderUri = null, sdkInt = 28)
        val api29 = LocalRecordingLibrary.listRecordings(bridge, folderUri = null, sdkInt = 29)
        assertEquals(listOf("legacy.mp4"), api28.map(LocalRecordingItem::displayName))
        assertEquals(listOf("mediastore.mp4"), api29.map(LocalRecordingItem::displayName))
    }

    @Test
    fun deleteRecording_routesSafMediaStoreAndLegacyCorrectly() {
        val bridge = FakeLibraryBridge()
        val safItem = LocalRecordingItem("doc-1", "saf.mp4", 10, 1, "content://saf/1")
        val mediaItem = LocalRecordingItem("content://media/1", "ms.mp4", 10, 1, "content://media/1")
        val legacyItem = LocalRecordingItem("/sdcard/Movies/Ogh/a.mp4", "a.mp4", 10, 1, "content://fp/a.mp4")

        assertTrue(LocalRecordingLibrary.deleteRecording(bridge, safItem, "content://tree/custom", sdkInt = 34))
        assertTrue(LocalRecordingLibrary.deleteRecording(bridge, mediaItem, null, sdkInt = 29))
        assertTrue(LocalRecordingLibrary.deleteRecording(bridge, legacyItem, null, sdkInt = 28))

        assertEquals(listOf("content://saf/1"), bridge.deletedSaf)
        assertEquals(listOf("content://media/1"), bridge.deletedMediaStore)
        assertEquals(listOf("/sdcard/Movies/Ogh/a.mp4"), bridge.deletedLegacy)
    }
}

private class FakeLibraryBridge : RecordingLibraryBridge {
    val deletedSaf = mutableListOf<String>()
    val deletedMediaStore = mutableListOf<String>()
    val deletedLegacy = mutableListOf<String>()

    override fun listSafRecordings(folderUri: String) = listOf(
        LocalRecordingItem("saf-1", "saf.mp4", 100L, 1000L, "content://saf/1"),
    )

    override fun listMediaStoreRecordings() = listOf(
        LocalRecordingItem("ms-1", "mediastore.mp4", 200L, 2000L, "content://media/1"),
    )

    override fun listLegacyRecordings() = listOf(
        LocalRecordingItem("/sdcard/Movies/Ogh/legacy.mp4", "legacy.mp4", 300L, 3000L, "content://fp/legacy.mp4"),
    )

    override fun deleteSafRecording(contentUri: String): Boolean {
        deletedSaf += contentUri
        return true
    }

    override fun deleteMediaStoreRecording(contentUri: String): Boolean {
        deletedMediaStore += contentUri
        return true
    }

    override fun deleteLegacyRecording(contentUri: String): Boolean {
        deletedLegacy += contentUri
        return true
    }
}
