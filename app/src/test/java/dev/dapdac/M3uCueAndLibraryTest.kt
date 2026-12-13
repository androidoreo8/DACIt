package dev.dapdac

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class M3uCueAndLibraryTest {

    @Test
    fun `m3u and cue sheet parsers extract track names and 75fps timestamps`() {
        val m3u = """
            #EXTM3U
            #EXTINF:215,Artist - Intro
            /music/01_intro.flac
            #EXTINF:180,Artist - Finale
            C:\Albums\02_finale.dsf
        """.trimIndent()
        val m3uList = M3uCueParser.parseM3uEntries(m3u)
        assertEquals(listOf("01_intro.flac", "02_finale.dsf"), m3uList)

        val cue = """
            PERFORMER "Miles Davis"
            TITLE "Kind of Blue"
            FILE "01 - So What.flac" WAVE
              TRACK 01 AUDIO
                TITLE "So What"
                INDEX 01 00:00:00
              TRACK 02 AUDIO
                TITLE "Freddie Freeloader"
                PERFORMER "Miles Quartet"
                INDEX 01 09:22:37
        """.trimIndent()
        val entries = M3uCueParser.parseCueSheet(cue)
        assertEquals(2, entries.size)
        assertEquals("So What", entries[0].title)
        assertEquals("Miles Davis", entries[0].performer)
        assertEquals(0L, entries[0].startMs)

        assertEquals("Freddie Freeloader", entries[1].title)
        assertEquals("Miles Quartet", entries[1].performer)
        val expectedMs = 9 * 60_000L + 22_000L + (37L * 1000L) / 75L
        assertEquals(expectedMs, entries[1].startMs)
    }

    @Test
    fun `music library sqlite db stores tracks, album gain, and playlists cleanly`() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val db = MusicLibraryDb(ctx)
        val t1 = LocalTrack(
            uriString = "content://doc/track1",
            title = "Track One",
            artist = "Artist A",
            album = "Test Album",
            durationMs = 180_000L,
            sampleRateHz = 192000,
            bitDepth = 24,
            channelCount = 2,
            formatTag = "FLAC · 192 kHz / 24-bit",
            trackGainDb = -5.2f,
            trackPeak = 0.95f,
            albumArtist = "Artist A",
            trackNumber = 1,
            discNumber = 1,
            albumGainDb = -6.1f,
            albumPeak = 0.98f,
            isDsd = false,
            dsdRateHz = 0,
            folderName = "FLACs",
            folderUri = "content://tree/1"
        )
        val t2 = t1.copy(uriString = "content://doc/track2", title = "Track Two", trackNumber = 2, isDsd = true, dsdRateHz = 2822400)

        db.replaceFolderTracks("content://tree/1", listOf(t1, t2))
        val loaded = db.getAllTracks()
        assertEquals(2, loaded.size)
        assertEquals(192000, loaded[0].sampleRateHz)
        assertEquals(-6.1f, loaded[0].albumGainDb!!, 0.01f)
        assertTrue(loaded[1].isDsd)

        val pid = db.createOrGetPlaylist("Favorites")
        db.setPlaylistItems(pid, listOf(t2.uriString, t1.uriString))
        val playlists = db.loadAllPlaylists(loaded.associateBy { it.uriString })
        assertEquals(1, playlists.size)
        assertEquals("Favorites", playlists[0].name)
        assertEquals(listOf("Track Two", "Track One"), playlists[0].tracks.map { it.title })

        db.deletePlaylist(pid)
        assertTrue(db.loadAllPlaylists(loaded.associateBy { it.uriString }).isEmpty())
    }
}
