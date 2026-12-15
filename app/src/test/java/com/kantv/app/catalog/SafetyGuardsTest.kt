package com.kantv.app.catalog

import com.kantv.app.data.M3uPlaylistImporter
import com.kantv.app.data.ReadyPlaylistImport
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SafetyGuardsTest {
    private fun prepare(name: String, tail: String = "") = M3uPlaylistImporter().prepare(
        "#EXTM3U\n#EXTINF:-1,$name\nhttps://fixture.invalid/channel\n$tail",
    ) as ReadyPlaylistImport

    @Test fun partialSnapshotCannotReplaceExistingChannels() {
        val partial = prepare("Test", "#EXTINF:-1,Missing")
        assertEquals(1, partial.summary.rejectedLines)
        assertTrue(partial.importableChannels().isEmpty())
        assertEquals(1, prepare("Test").importableChannels().size)
    }

    @Test fun whollySuppressedSnapshotCannotRemoveOwners() {
        assertTrue(prepare("南方购物").importableChannels().isEmpty())
    }
}
