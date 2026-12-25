package com.ssc.transmitter

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class M3uPlaylistTest {
    private val items = listOf(
        M3uPlaylist.Item("content://music/a", "A.flac", "Track A", 125_000L, "Album One"),
        M3uPlaylist.Item("content://music/b", "B.mp3", "Track B", 0L, "")
    )

    @Test fun parsesExtendedM3uAndIgnoresComments() {
        val parsed = M3uPlaylist.parse("#EXTM3U\n#EXTINF:125,Track A\nAlbum One/A.flac\n# comment\nB.mp3")
        assertEquals(2, parsed.size)
        assertEquals("Track A", parsed[0].title)
        assertEquals(125_000L, parsed[0].durationMs)
        assertEquals("B.mp3", parsed[1].path)
    }

    @Test fun resolvesRelativePathsCaseInsensitivelyAndDeduplicates() {
        val parsed = M3uPlaylist.parse("#EXTM3U\n./album one/a.flac\nAlbum One/A.flac\nB.mp3")
        val resolved = M3uPlaylist.resolve(parsed, items)
        assertEquals(listOf("content://music/a", "content://music/b"),
            resolved.map { it.uri })
    }

    @Test fun exportUsesPortableRelativePaths() {
        val text = M3uPlaylist.encode(items)
        assertTrue(text.contains("#EXTM3U"))
        assertTrue(text.contains("#EXTINF:125,Track A"))
        assertTrue(text.contains("Album One/A.flac"))
        assertTrue(text.contains("#EXTINF:-1,Track B"))
    }
}
