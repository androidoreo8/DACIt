package dev.dapdac

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.provider.DocumentsContract
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlin.concurrent.thread

data class LibraryAlbum(
    val album: String,
    val artist: String,
    val tracks: List<LocalTrack>
)

data class LibraryArtist(
    val artist: String,
    val albumCount: Int,
    val tracks: List<LocalTrack>
)

data class LibraryFolder(
    val folderUri: String,
    val folderName: String,
    val tracks: List<LocalTrack>
)

data class LibraryPlaylist(
    val id: Long,
    val name: String,
    val tracks: List<LocalTrack>
)

data class CueTrackEntry(
    val fileName: String,
    val trackNum: Int,
    val title: String,
    val performer: String,
    val startMs: Long
)

object M3uCueParser {
    fun parseM3uEntries(text: String): List<String> {
        val out = ArrayList<String>()
        for (rawLine in text.lineSequence()) {
            val line = rawLine.trim()
            if (line.isBlank() || line.startsWith("#")) continue
            out.add(line.substringAfterLast('/').substringAfterLast('\\'))
        }
        return out
    }

    fun parseCueSheet(text: String): List<CueTrackEntry> {
        val entries = ArrayList<CueTrackEntry>()
        var currentFile = ""
        var albumPerformer = ""
        var curTrack = 0
        var curTitle = ""
        var curPerf = ""

        fun flushTrack(startMs: Long) {
            if (curTrack > 0) {
                entries.add(
                    CueTrackEntry(
                        fileName = currentFile.substringAfterLast('/').substringAfterLast('\\'),
                        trackNum = curTrack,
                        title = curTitle.ifBlank { "Track $curTrack" },
                        performer = curPerf.ifBlank { albumPerformer },
                        startMs = startMs
                    )
                )
            }
        }

        for (rawLine in text.lineSequence()) {
            val line = rawLine.trim()
            val upper = line.uppercase()
            when {
                upper.startsWith("FILE ") -> {
                    currentFile = extractQuoted(line) ?: line.removePrefix("FILE ").substringBefore(" ").trim()
                }
                upper.startsWith("PERFORMER ") -> {
                    val p = extractQuoted(line) ?: line.substringAfter(' ').trim()
                    if (curTrack == 0) albumPerformer = p else curPerf = p
                }
                upper.startsWith("TRACK ") -> {
                    curTrack = line.removePrefix("TRACK ").trim().substringBefore(' ').toIntOrNull() ?: (entries.size + 1)
                    curTitle = ""
                    curPerf = ""
                }
                upper.startsWith("TITLE ") -> {
                    if (curTrack > 0) curTitle = extractQuoted(line) ?: line.substringAfter(' ').trim()
                }
                upper.startsWith("INDEX 01 ") -> {
                    val tc = line.substringAfter("01 ").trim()
                    val ms = parseCueTimeToMs(tc)
                    flushTrack(ms)
                    curTrack = 0
                }
            }
        }
        return entries
    }

    private fun extractQuoted(line: String): String? {
        val first = line.indexOf('"')
        val last = line.lastIndexOf('"')
        return if (first >= 0 && last > first) line.substring(first + 1, last) else null
    }

    private fun parseCueTimeToMs(mmSsFf: String): Long {
        val parts = mmSsFf.split(':')
        if (parts.size < 3) return 0L
        val mm = parts[0].toLongOrNull() ?: 0L
        val ss = parts[1].toLongOrNull() ?: 0L
        val ff = parts[2].toLongOrNull() ?: 0L
        return mm * 60_000L + ss * 1000L + (ff * 1000L) / 75L
    }
}

object LibraryRepository {
    private val mainHandler = Handler(Looper.getMainLooper())
    @Volatile private var db: MusicLibraryDb? = null

    private val _tracks = MutableStateFlow<List<LocalTrack>>(emptyList())
    val tracks: StateFlow<List<LocalTrack>> = _tracks.asStateFlow()

    private val _albums = MutableStateFlow<List<LibraryAlbum>>(emptyList())
    val albums: StateFlow<List<LibraryAlbum>> = _albums.asStateFlow()

    private val _artists = MutableStateFlow<List<LibraryArtist>>(emptyList())
    val artists: StateFlow<List<LibraryArtist>> = _artists.asStateFlow()

    private val _folders = MutableStateFlow<List<LibraryFolder>>(emptyList())
    val folders: StateFlow<List<LibraryFolder>> = _folders.asStateFlow()

    private val _playlists = MutableStateFlow<List<LibraryPlaylist>>(emptyList())
    val playlists: StateFlow<List<LibraryPlaylist>> = _playlists.asStateFlow()

    private val _scanning = MutableStateFlow(false)
    val scanning: StateFlow<Boolean> = _scanning.asStateFlow()

    private fun db(ctx: Context): MusicLibraryDb {
        return db ?: synchronized(this) {
            db ?: MusicLibraryDb(ctx).also { db = it }
        }
    }

    fun init(ctx: Context) {
        thread(name = "lib-init", isDaemon = true) {
            reloadFromDb(ctx)
        }
    }

    fun reloadFromDb(ctx: Context) {
        val database = db(ctx)
        val all = database.getAllTracks()
        val byUri = all.associateBy { it.uriString }
        val albumList = all.groupBy { it.album.ifBlank { "Single / Unknown Album" } }
            .map { (alb, list) ->
                val primaryArtist = list.firstOrNull { it.albumArtist.isNotBlank() }?.albumArtist
                    ?: list.firstOrNull { it.artist.isNotBlank() }?.artist.orEmpty()
                LibraryAlbum(alb, primaryArtist, list.sortedWith(compareBy({ it.discNumber }, { it.trackNumber }, { it.title })))
            }
            .sortedBy { it.album.lowercase() }

        val artistList = all.groupBy { (it.albumArtist.ifBlank { it.artist }).ifBlank { "Unknown Artist" } }
            .map { (art, list) ->
                val albCount = list.map { it.album.ifBlank { "Unknown" } }.distinct().size
                LibraryArtist(art, albCount, list.sortedBy { it.album.lowercase() })
            }
            .sortedBy { it.artist.lowercase() }

        val folderList = all.groupBy { it.folderUri }
            .filter { it.key.isNotBlank() }
            .map { (fUri, list) ->
                LibraryFolder(fUri, list.firstOrNull()?.folderName?.ifBlank { "Music Folder" } ?: "Music Folder", list)
            }
            .sortedBy { it.folderName.lowercase() }

        val plList = database.loadAllPlaylists(byUri)

        _tracks.value = all
        _albums.value = albumList
        _artists.value = artistList
        _folders.value = folderList
        _playlists.value = plList
        mainHandler.post {
            Bus.libraryTrackCount = all.size
        }
    }

    fun addLibraryFolder(ctx: Context, treeUri: Uri) {
        try {
            ctx.contentResolver.takePersistableUriPermission(treeUri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
        } catch (_: Throwable) {}
        val uStr = treeUri.toString()
        mainHandler.post {
            if (!Bus.libraryFolderUris.contains(uStr)) {
                Bus.libraryFolderUris.add(uStr)
                Prefs.scheduleSave(ctx)
            }
        }
        scanFolder(ctx, treeUri)
    }

    fun removeLibraryFolder(ctx: Context, folderUri: String) {
        mainHandler.post {
            Bus.libraryFolderUris.removeAll { it == folderUri }
            Prefs.scheduleSave(ctx)
        }
        thread(name = "lib-del-folder", isDaemon = true) {
            db(ctx).deleteFolderTracks(folderUri)
            reloadFromDb(ctx)
        }
    }

    fun rescanAllFolders(ctx: Context) {
        val uris = Bus.libraryFolderUris.toList()
        if (uris.isEmpty()) return
        thread(name = "lib-rescan-all", isDaemon = true) {
            _scanning.value = true
            try {
                for (uStr in uris) {
                    scanFolderInternal(ctx, Uri.parse(uStr))
                }
                reloadFromDb(ctx)
            } finally {
                _scanning.value = false
            }
        }
    }

    fun scanFolder(ctx: Context, treeUri: Uri) {
        thread(name = "lib-scan", isDaemon = true) {
            _scanning.value = true
            try {
                scanFolderInternal(ctx, treeUri)
                reloadFromDb(ctx)
            } finally {
                _scanning.value = false
            }
        }
    }

    private fun scanFolderInternal(ctx: Context, treeUri: Uri) {
        val docId = runCatching { DocumentsContract.getTreeDocumentId(treeUri) }.getOrNull() ?: return
        val folderName = queryTreeName(ctx, treeUri, docId).ifBlank { "Music Folder" }
        val uris = ArrayList<Uri>()
        collectAudioUris(ctx, treeUri, docId, uris, 0)
        val indexed = ArrayList<LocalTrack>(uris.size)
        for (u in uris) {
            LocalPlayerEngine.inspectTrack(ctx, u, folderName = folderName, folderUri = treeUri.toString())?.let(indexed::add)
        }
        db(ctx).replaceFolderTracks(treeUri.toString(), indexed)
    }

    private fun queryTreeName(ctx: Context, treeUri: Uri, docId: String): String {
        val docUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, docId)
        return try {
            ctx.contentResolver.query(docUri, arrayOf(DocumentsContract.Document.COLUMN_DISPLAY_NAME), null, null, null)?.use { c ->
                if (c.moveToFirst()) c.getString(0).orEmpty() else ""
            }.orEmpty()
        } catch (_: Throwable) {
            ""
        }
    }

    private fun collectAudioUris(ctx: Context, treeUri: Uri, docId: String, out: MutableList<Uri>, depth: Int) {
        if (depth > 5 || out.size >= 1500) return
        val childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, docId)
        val proj = arrayOf(
            DocumentsContract.Document.COLUMN_DOCUMENT_ID,
            DocumentsContract.Document.COLUMN_DISPLAY_NAME,
            DocumentsContract.Document.COLUMN_MIME_TYPE
        )
        val entries = ArrayList<Triple<String, String, String>>()
        try {
            ctx.contentResolver.query(childrenUri, proj, null, null, null)?.use { c ->
                while (c.moveToNext()) {
                    val cid = c.getString(0) ?: continue
                    val cname = c.getString(1).orEmpty()
                    val cmime = c.getString(2).orEmpty()
                    entries.add(Triple(cid, cname, cmime))
                }
            }
        } catch (_: Throwable) {
            return
        }
        entries.sortBy { it.second.lowercase() }
        for ((cid, cname, cmime) in entries) {
            if (cmime == DocumentsContract.Document.MIME_TYPE_DIR) {
                collectAudioUris(ctx, treeUri, cid, out, depth + 1)
            } else if (LocalPlayerEngine.isSupportedAudioFile(cname, cmime)) {
                out.add(DocumentsContract.buildDocumentUriUsingTree(treeUri, cid))
            }
        }
    }

    fun createPlaylist(ctx: Context, name: String, tracks: List<LocalTrack> = emptyList()) {
        thread(name = "lib-pl-create", isDaemon = true) {
            val id = db(ctx).createOrGetPlaylist(name)
            if (tracks.isNotEmpty()) {
                db(ctx).setPlaylistItems(id, tracks.map { it.uriString })
            }
            reloadFromDb(ctx)
        }
    }

    fun addTrackToPlaylist(ctx: Context, playlistId: Long, track: LocalTrack) {
        thread(name = "lib-pl-add", isDaemon = true) {
            db(ctx).appendPlaylistItem(playlistId, track.uriString)
            reloadFromDb(ctx)
        }
    }

    fun deletePlaylist(ctx: Context, playlistId: Long) {
        thread(name = "lib-pl-del", isDaemon = true) {
            db(ctx).deletePlaylist(playlistId)
            reloadFromDb(ctx)
        }
    }

    fun importM3uOrCue(ctx: Context, uri: Uri, playlistName: String = "Imported Playlist", onDone: (Int) -> Unit) {
        thread(name = "lib-import-pl", isDaemon = true) {
            var matchedCount = 0
            try {
                val text = ctx.contentResolver.openInputStream(uri)?.use { it.bufferedReader().readText() }.orEmpty()
                val fileNames = if (text.contains("TRACK ", ignoreCase = true) && text.contains("INDEX 01", ignoreCase = true)) {
                    M3uCueParser.parseCueSheet(text).map { it.fileName }.distinct()
                } else {
                    M3uCueParser.parseM3uEntries(text)
                }
                val indexed = _tracks.value
                val matchedUris = ArrayList<String>()
                for (fn in fileNames) {
                    val base = fn.substringBeforeLast('.').lowercase()
                    val hit = indexed.firstOrNull { t ->
                        t.title.equals(base, ignoreCase = true) ||
                            Uri.parse(t.uriString).lastPathSegment?.contains(fn, ignoreCase = true) == true
                    }
                    if (hit != null) {
                        matchedUris.add(hit.uriString)
                    }
                }
                if (matchedUris.isNotEmpty()) {
                    val id = db(ctx).createOrGetPlaylist(playlistName)
                    db(ctx).setPlaylistItems(id, matchedUris)
                    matchedCount = matchedUris.size
                    reloadFromDb(ctx)
                }
            } catch (_: Throwable) {}
            mainHandler.post { onDone(matchedCount) }
        }
    }
}
