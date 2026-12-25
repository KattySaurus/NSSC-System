package com.ssc.transmitter

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.provider.DocumentsContract
import android.util.LruCache

/** One scanned audio file with its metadata. */
data class Track(
    val uri: Uri,
    val name: String,
    val title: String,
    val artist: String,
    val album: String,
    val durationMs: Long,
    var thumbnailArt: Bitmap? = null,
    var largeArt: Bitmap? = null,
    @Volatile var thumbnailArtLoaded: Boolean = false,
    @Volatile var largeArtLoaded: Boolean = false,
    val folderPath: String = "",
    val replayGainDb: Float? = null,
    val replayGainPeak: Float? = null
)

/**
 * Folder scanner: walks a SAF tree URI, collects audio files and reads
 * tags with MediaMetadataRetriever. Runs on a background thread.
 *
 * Note: API 36 quirks - MediaExtractor lost its 2-arg setDataSource(Context,Uri)
 * (use the 3-arg Map variant), while MediaMetadataRetriever keeps the 2-arg one.
 */
object Library {

    const val ART_PX = 96 // list-row thumbnails
    const val PLAYER_ART_PX = 768 // separate high-resolution now-playing artwork

    private val artworkCache = object : LruCache<String, Bitmap>(24 * 1024 * 1024) {
        override fun sizeOf(key: String, value: Bitmap): Int = value.byteCount
    }


    private val AUDIO_EXTS = setOf(
        "mp3", "flac", "m4a", "m4b", "aac", "ogg", "oga", "opus",
        "wav", "mka", "alac", "aiff", "aif", "wma", "mp4", "3gp", "amr", "awb"
    )

    @Volatile var cancelled = false

    fun isAudio(name: String, mime: String?): Boolean {
        if (mime != null && mime.startsWith("audio/")) return true
        val ext = name.substringAfterLast('.', "").lowercase()
        return ext in AUDIO_EXTS
    }

    /** Recursive scan. [onProgress] receives the track count so far;
     *  [onSkip] is called (never fatal) for files that fail; [onInfo] carries
     *  human-readable scan progress (folder enters, unreadable dirs). */
    fun scan(context: Context, treeUri: Uri,
             onProgress: (Int) -> Unit,
             onSkip: ((String, Throwable) -> Unit)? = null,
             onInfo: ((String) -> Unit)? = null,
             onFolder: ((String, Int) -> Unit)? = null,
             onArtworkProgress: ((Int, Int) -> Unit)? = null): List<Track> {
        // Cancellation is owned by MainActivity and reset before each scan starts.
        // Do not clear it here: a fast Stop tap can arrive before this worker begins.
        val out = mutableListOf<Track>()
        val stack = ArrayDeque<Pair<Uri, String>>()
        stack.addLast(treeUri to "")
        var dirsVisited = 0
        var depthGuard = 0
        while (stack.isNotEmpty()) {
            if (cancelled) break
            val (dir, path) = stack.removeLast()
            depthGuard++
            if (depthGuard > 5000) break // safety
            val children = try {
                // Resolve every child against the original tree URI, using the
                // current directory's document ID. getTreeDocumentId(dir) always
                // returns the root ID and made nested scans revisit the root.
                val parentId = if (dir == treeUri)
                    DocumentsContract.getTreeDocumentId(treeUri)
                else
                    DocumentsContract.getDocumentId(dir)
                DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, parentId)
            } catch (_: Exception) { continue }
            try {
                context.contentResolver.query(
                    children,
                    arrayOf(
                        DocumentsContract.Document.COLUMN_DOCUMENT_ID,
                        DocumentsContract.Document.COLUMN_DISPLAY_NAME,
                        DocumentsContract.Document.COLUMN_MIME_TYPE
                    ), null, null, null
                )?.use { c ->
                    val idIdx = c.getColumnIndex(DocumentsContract.Document.COLUMN_DOCUMENT_ID)
                    val nameIdx = c.getColumnIndex(DocumentsContract.Document.COLUMN_DISPLAY_NAME)
                    val mimeIdx = c.getColumnIndex(DocumentsContract.Document.COLUMN_MIME_TYPE)
                    while (c.moveToNext() && !cancelled) {
                        val id = c.getString(idIdx) ?: continue
                        val name = c.getString(nameIdx) ?: continue
                        val mime = if (mimeIdx >= 0) c.getString(mimeIdx) else null
                        val childPath = if (path.isEmpty()) name else "$path/$name"
                        val childUri = try {
                            DocumentsContract.buildDocumentUriUsingTree(treeUri, id)
                        } catch (_: Exception) { continue }
                        // Directory detection must not rely on MIME alone: some
                        // SAF providers report null (or odd) MIME types for
                        // folders, which used to make subfolders silently
                        // disappear from the scan.
                        val isDir = mime == DocumentsContract.Document.MIME_TYPE_DIR ||
                            mime == "vnd.android.document/directory" ||
                            (mime == null && !isAudio(name, null))
                        when {
                            isDir -> if (!name.startsWith(".")) {
                                dirsVisited++
                                onInfo?.invoke("entering $childPath")
                                stack.addLast(childUri to childPath)
                            }
                            isAudio(name, mime) -> {
                                // One bad file must never kill the scan: catch
                                // Throwable (native OOM, etc.) and skip it.
                                try {
                                    out.add(readMeta(context, childUri, name, path))
                                    onProgress(out.size)
                                } catch (e: Throwable) {
                                    onSkip?.invoke(childPath, e)
                                }
                            }
                        }
                    }
                }
            } catch (e: Throwable) {
                onInfo?.invoke("cannot read dir '$path': ${e.javaClass.simpleName}")
            }
            // One folder at a time: report progress per folder so the UI can
            // show where the scan is and the caller can see it working.
            onFolder?.invoke(if (path.isEmpty()) "/" else path, out.size)
        }
        out.sortBy { it.artist.lowercase() + "/" + it.title.lowercase() }

        // Extract every track's thumbnail after metadata scanning. Keep this
        // sequential: parallel retrievers caused excessive native memory use.
        val artworkTotal = out.size
        var artworkCompleted = 0
        for (track in out) {
            if (cancelled) break
            try {
                track.thumbnailArt = loadArtwork(context, track.uri, ART_PX)
            } catch (_: Throwable) {
                track.thumbnailArt = null
            } finally {
                track.thumbnailArtLoaded = true
                artworkCompleted++
                onArtworkProgress?.invoke(artworkCompleted, artworkTotal)
            }
        }
        onInfo?.invoke("scan complete: %d tracks in %d subfolders; artwork checked for %d"
            .format(out.size, dirsVisited, artworkCompleted))
        return out
    }

    private fun readMeta(context: Context, uri: Uri, name: String, folderPath: String): Track {
        var title = name.substringBeforeLast('.', name)
        var artist = "Unknown artist"
        var album = ""
        var duration = 0L
        val mmr = MediaMetadataRetriever()
        try {
            mmr.setDataSource(context, uri)
            mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_TITLE)
                ?.takeIf { it.isNotBlank() }?.let { title = it }
            mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_ARTIST)
                ?.takeIf { it.isNotBlank() }?.let { artist = it }
            mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_ALBUM)
                ?.let { album = it }
            mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)
                ?.toLongOrNull()?.let { duration = it }
            // No embedded-art extraction during the scan: decoding a bitmap
            // per track piled up bitmaps + retriever buffers until the app
            // died on big libraries. Art is loaded lazily by the list instead
            // (see TrackAdapter.artLoader).
        } catch (_: Exception) {
            // keep filename-derived defaults
        } finally {
            try { mmr.release() } catch (_: Exception) {}
        }
        val replayGain = ReplayGainReader.read(context, uri, name)
        return Track(uri, name, title, artist, album, duration,
            folderPath = folderPath,
            replayGainDb = replayGain?.gainDb,
            replayGainPeak = replayGain?.peak)
    }

    /** Size-specific artwork loader. Call from a worker thread. */
    fun loadArtwork(context: Context, uri: Uri, px: Int): Bitmap? {
        val target = px.coerceAtLeast(1)
        val key = "$uri@$target"
        synchronized(artworkCache) { artworkCache.get(key) }?.let { return it }
        val mmr = MediaMetadataRetriever()
        try {
            mmr.setDataSource(context.applicationContext, uri)
            val pic = try { mmr.embeddedPicture } catch (_: Throwable) { null } ?: return null
            val bitmap = decodeScaled(pic, target) ?: return null
            synchronized(artworkCache) { artworkCache.put(key, bitmap) }
            return bitmap
        } catch (_: Throwable) {
            return null
        } finally {
            try { mmr.release() } catch (_: Exception) {}
        }
    }

    fun loadLargeArt(context: Context, uri: Uri, px: Int = PLAYER_ART_PX): Bitmap? =
        loadArtwork(context, uri, px)

    private fun decodeScaled(bytes: ByteArray, px: Int): Bitmap? {
        return try {
            val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)
            var sample = 1
            val biggest = maxOf(opts.outWidth, opts.outHeight)
            while (biggest / sample > px * 2) sample *= 2
            val opts2 = BitmapFactory.Options().apply { inSampleSize = sample }
            val bmp = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts2) ?: return null
            if (bmp.width > px || bmp.height > px) {
                val scale = px.toFloat() / maxOf(bmp.width, bmp.height)
                Bitmap.createScaledBitmap(
                    bmp,
                    (bmp.width * scale).toInt().coerceAtLeast(1),
                    (bmp.height * scale).toInt().coerceAtLeast(1),
                    true
                ).also { if (it != bmp) bmp.recycle() }
            } else bmp
        } catch (_: Throwable) { null }
    }
}