package com.ssc.transmitter

/** Portable M3U/M3U8 codec; paths are relative to the selected music-folder root. */
internal object M3uPlaylist {
    data class Item(
        val uri: String,
        val name: String,
        val title: String,
        val durationMs: Long,
        val folderPath: String
    ) {
        companion object {
            fun from(track: Track) = Item(track.uri.toString(), track.name, track.title,
                track.durationMs, track.folderPath)
        }
    }

    data class Entry(val path: String, val title: String? = null, val durationMs: Long? = null)

    fun parse(text: String): List<Entry> {
        val entries = mutableListOf<Entry>()
        var pendingTitle: String? = null
        var pendingDuration: Long? = null
        text.lineSequence().forEach { raw ->
            val line = raw.removePrefix("\uFEFF").trim()
            if (line.isEmpty()) return@forEach
            if (line.startsWith("#EXTINF:", ignoreCase = true)) {
                val payload = line.substringAfter(':')
                val comma = payload.indexOf(',')
                val duration = (if (comma >= 0) payload.substring(0, comma) else payload)
                    .trim().toDoubleOrNull()
                pendingDuration = duration?.takeIf { it >= 0.0 }?.let { (it * 1000.0).toLong() }
                pendingTitle = if (comma >= 0) payload.substring(comma + 1).trim()
                    .takeIf { it.isNotEmpty() } else null
                return@forEach
            }
            if (line.startsWith("#")) return@forEach
            entries += Entry(line, pendingTitle, pendingDuration)
            pendingTitle = null
            pendingDuration = null
        }
        return entries
    }

    fun encode(items: List<Item>): String = buildString {
        appendLine("#EXTM3U")
        items.forEach { item ->
            val durationSeconds = if (item.durationMs > 0L) item.durationMs / 1000L else -1L
            append("#EXTINF:")
            append(durationSeconds)
            append(',')
            appendLine(item.title.ifBlank { item.name })
            appendLine(listOf(item.folderPath, item.name)
                .filter { it.isNotBlank() }.joinToString("/"))
        }
    }

    fun resolve(entries: List<Entry>, items: List<Item>): List<Item> {
        val byUri = items.associateBy { it.uri }
        val byPath = items.associateBy { normalizePath(it.folderPath, it.name) }
        val resolved = mutableListOf<Item>()
        val seen = HashSet<String>()
        entries.forEach { entry ->
            val path = entry.path.trim()
            val item = byUri[path] ?: byPath[normalizePath(path)]
            if (item != null && seen.add(item.uri)) resolved += item
        }
        return resolved
    }

    private fun normalizePath(path: String): String =
        path.replace('\\', '/')
            .trim()
            .removePrefix("./")
            .trimStart('/')
            .split('/')
            .filter { it.isNotBlank() && it != "." }
            .joinToString("/") { it.lowercase() }

    private fun normalizePath(folder: String, name: String): String =
        normalizePath(if (folder.isBlank()) name else "$folder/$name")
}
