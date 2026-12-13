package dev.dapdac

import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper

/**
 * Pure SQLite index for the SAF-backed Music Library Browser (Albums, Artists,
 * Tracks, Folders, Playlists) — requires zero broad storage permissions.
 */
class MusicLibraryDb(ctx: Context) : SQLiteOpenHelper(ctx.applicationContext, "dacit_library.db", null, 1) {
    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS tracks (
                uri TEXT PRIMARY KEY,
                folderUri TEXT NOT NULL,
                folderName TEXT NOT NULL,
                title TEXT NOT NULL,
                artist TEXT NOT NULL,
                album TEXT NOT NULL,
                albumArtist TEXT NOT NULL,
                trackNum INTEGER NOT NULL,
                discNum INTEGER NOT NULL,
                durationMs INTEGER NOT NULL,
                sampleRateHz INTEGER NOT NULL,
                bitDepth INTEGER NOT NULL,
                channelCount INTEGER NOT NULL,
                formatTag TEXT NOT NULL,
                trackGainDb REAL,
                trackPeak REAL,
                albumGainDb REAL,
                albumPeak REAL,
                isDsd INTEGER NOT NULL,
                dsdRateHz INTEGER NOT NULL
            )
            """.trimIndent()
        )
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_tracks_album ON tracks(album)")
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_tracks_artist ON tracks(artist)")
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_tracks_folder ON tracks(folderUri)")
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS playlists (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                name TEXT UNIQUE NOT NULL,
                createdAtMs INTEGER NOT NULL
            )
            """.trimIndent()
        )
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS playlist_items (
                playlistId INTEGER NOT NULL,
                position INTEGER NOT NULL,
                trackUri TEXT NOT NULL,
                PRIMARY KEY(playlistId, position)
            )
            """.trimIndent()
        )
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) = Unit

    fun replaceFolderTracks(folderUri: String, tracks: List<LocalTrack>) {
        val db = writableDatabase
        db.beginTransaction()
        try {
            db.delete("tracks", "folderUri = ?", arrayOf(folderUri))
            for (t in tracks) {
                db.insertWithOnConflict("tracks", null, toContentValues(folderUri, t), SQLiteDatabase.CONFLICT_REPLACE)
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    fun upsertTrack(folderUri: String, track: LocalTrack) {
        writableDatabase.insertWithOnConflict("tracks", null, toContentValues(folderUri, track), SQLiteDatabase.CONFLICT_REPLACE)
    }

    fun deleteFolderTracks(folderUri: String) {
        writableDatabase.delete("tracks", "folderUri = ?", arrayOf(folderUri))
    }

    fun getAllTracks(): List<LocalTrack> {
        val out = ArrayList<LocalTrack>()
        readableDatabase.rawQuery(
            "SELECT * FROM tracks ORDER BY album COLLATE NOCASE, discNum, trackNum, title COLLATE NOCASE",
            null
        ).use { c ->
            while (c.moveToNext()) out.add(fromCursor(c))
        }
        return out
    }

    fun createOrGetPlaylist(name: String): Long {
        val clean = name.trim().ifBlank { "Playlist" }
        val db = writableDatabase
        db.rawQuery("SELECT id FROM playlists WHERE name = ?", arrayOf(clean)).use { c ->
            if (c.moveToFirst()) return c.getLong(0)
        }
        val cv = ContentValues().apply {
            put("name", clean)
            put("createdAtMs", System.currentTimeMillis())
        }
        return db.insert("playlists", null, cv)
    }

    fun deletePlaylist(playlistId: Long) {
        val db = writableDatabase
        db.beginTransaction()
        try {
            db.delete("playlist_items", "playlistId = ?", arrayOf(playlistId.toString()))
            db.delete("playlists", "id = ?", arrayOf(playlistId.toString()))
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    fun setPlaylistItems(playlistId: Long, trackUris: List<String>) {
        val db = writableDatabase
        db.beginTransaction()
        try {
            db.delete("playlist_items", "playlistId = ?", arrayOf(playlistId.toString()))
            trackUris.forEachIndexed { idx, uri ->
                val cv = ContentValues().apply {
                    put("playlistId", playlistId)
                    put("position", idx)
                    put("trackUri", uri)
                }
                db.insert("playlist_items", null, cv)
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    fun appendPlaylistItem(playlistId: Long, trackUri: String) {
        val db = writableDatabase
        val nextPos = db.rawQuery(
            "SELECT COALESCE(MAX(position), -1) + 1 FROM playlist_items WHERE playlistId = ?",
            arrayOf(playlistId.toString())
        ).use { c -> if (c.moveToFirst()) c.getInt(0) else 0 }
        val cv = ContentValues().apply {
            put("playlistId", playlistId)
            put("position", nextPos)
            put("trackUri", trackUri)
        }
        db.insertWithOnConflict("playlist_items", null, cv, SQLiteDatabase.CONFLICT_REPLACE)
    }

    fun loadAllPlaylists(trackByUri: Map<String, LocalTrack>): List<LibraryPlaylist> {
        val out = ArrayList<LibraryPlaylist>()
        val db = readableDatabase
        db.rawQuery("SELECT id, name FROM playlists ORDER BY name COLLATE NOCASE", null).use { pc ->
            while (pc.moveToNext()) {
                val id = pc.getLong(0)
                val name = pc.getString(1)
                val items = ArrayList<LocalTrack>()
                db.rawQuery(
                    "SELECT trackUri FROM playlist_items WHERE playlistId = ? ORDER BY position ASC",
                    arrayOf(id.toString())
                ).use { ic ->
                    while (ic.moveToNext()) {
                        trackByUri[ic.getString(0)]?.let(items::add)
                    }
                }
                out.add(LibraryPlaylist(id = id, name = name, tracks = items))
            }
        }
        return out
    }

    private fun toContentValues(folderUri: String, t: LocalTrack) = ContentValues().apply {
        put("uri", t.uriString)
        put("folderUri", folderUri)
        put("folderName", t.folderName)
        put("title", t.title)
        put("artist", t.artist)
        put("album", t.album)
        put("albumArtist", t.albumArtist)
        put("trackNum", t.trackNumber)
        put("discNum", t.discNumber)
        put("durationMs", t.durationMs)
        put("sampleRateHz", t.sampleRateHz)
        put("bitDepth", t.bitDepth)
        put("channelCount", t.channelCount)
        put("formatTag", t.formatTag)
        if (t.trackGainDb != null) put("trackGainDb", t.trackGainDb) else putNull("trackGainDb")
        if (t.trackPeak != null) put("trackPeak", t.trackPeak) else putNull("trackPeak")
        if (t.albumGainDb != null) put("albumGainDb", t.albumGainDb) else putNull("albumGainDb")
        if (t.albumPeak != null) put("albumPeak", t.albumPeak) else putNull("albumPeak")
        put("isDsd", if (t.isDsd) 1 else 0)
        put("dsdRateHz", t.dsdRateHz)
    }

    private fun fromCursor(c: Cursor): LocalTrack {
        fun nullableFloat(col: String): Float? {
            val idx = c.getColumnIndexOrThrow(col)
            return if (c.isNull(idx)) null else c.getFloat(idx)
        }
        return LocalTrack(
            uriString = c.getString(c.getColumnIndexOrThrow("uri")),
            title = c.getString(c.getColumnIndexOrThrow("title")),
            artist = c.getString(c.getColumnIndexOrThrow("artist")),
            album = c.getString(c.getColumnIndexOrThrow("album")),
            durationMs = c.getLong(c.getColumnIndexOrThrow("durationMs")),
            sampleRateHz = c.getInt(c.getColumnIndexOrThrow("sampleRateHz")),
            bitDepth = c.getInt(c.getColumnIndexOrThrow("bitDepth")),
            channelCount = c.getInt(c.getColumnIndexOrThrow("channelCount")),
            formatTag = c.getString(c.getColumnIndexOrThrow("formatTag")),
            trackGainDb = nullableFloat("trackGainDb"),
            trackPeak = nullableFloat("trackPeak"),
            albumArtist = c.getString(c.getColumnIndexOrThrow("albumArtist")),
            trackNumber = c.getInt(c.getColumnIndexOrThrow("trackNum")),
            discNumber = c.getInt(c.getColumnIndexOrThrow("discNum")),
            albumGainDb = nullableFloat("albumGainDb"),
            albumPeak = nullableFloat("albumPeak"),
            isDsd = c.getInt(c.getColumnIndexOrThrow("isDsd")) != 0,
            dsdRateHz = c.getInt(c.getColumnIndexOrThrow("dsdRateHz")),
            folderName = c.getString(c.getColumnIndexOrThrow("folderName")),
            folderUri = c.getString(c.getColumnIndexOrThrow("folderUri"))
        )
    }
}
