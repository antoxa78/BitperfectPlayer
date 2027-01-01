package com.antoxa78.bitperfectplayer

import jcifs.smb.SmbFile
import java.io.File
import java.util.Locale

/** One row shown by the local/SMB folder browsers. */
internal data class BrowserEntry(
    val name: String,
    val path: String,
    val icon: Int,
    val isDirectory: Boolean,
) {
    val sortKey: String = name.lowercase(Locale.ROOT)
}

/** Shared folder listing, classification and sorting for browser dialogs and playlists. */
internal object FileBrowser {
    fun sort(entries: List<BrowserEntry>): List<BrowserEntry> =
        entries.sortedWith(compareBy({ !it.isDirectory }, { it.sortKey }))

    fun iconForFile(name: String): Int =
        if (PlaylistParser.isPlaylistName(name)) R.drawable.ic_playlist else R.drawable.ic_audio

    /** Lists a local folder off the main thread; hidden entries are ignored. */
    fun listLocal(dir: File, includeFiles: Boolean, includeHidden: Boolean = false): List<BrowserEntry> {
        val children = try { dir.listFiles() } catch (_: Exception) { null } ?: return emptyList()
        val out = ArrayList<BrowserEntry>(children.size)
        for (file in children) {
            if (!includeHidden && file.name.startsWith(".")) continue
            if (file.isDirectory) {
                out.add(BrowserEntry(file.name, file.absolutePath, R.drawable.ic_folder, true))
            } else if (includeFiles && PlaylistParser.isPlayableName(file.name)) {
                out.add(BrowserEntry(file.name, file.absolutePath, iconForFile(file.name), false))
            }
        }
        return sort(out)
    }

    /** Lists an SMB folder; directory thumbnail helpers are hidden like the old browser. */
    fun listSmb(dir: SmbFile, includeFiles: Boolean = true): List<BrowserEntry> {
        val children = try { dir.listFiles() } catch (_: Exception) { null } ?: return emptyList()
        return classifySmb(children, includeFiles)
    }

    fun classifySmb(children: Array<out SmbFile>, includeFiles: Boolean = true): List<BrowserEntry> {
        val out = ArrayList<BrowserEntry>(children.size)
        for (file in children) {
            val directory = file.isDirectory()
            if (directory) {
                if (file.name.startsWith(".") || file.name.contains("thumbnail", ignoreCase = true)) continue
                out.add(BrowserEntry(file.name, file.path, R.drawable.ic_folder, true))
            } else if (includeFiles && PlaylistParser.isPlayableName(file.name)) {
                out.add(BrowserEntry(file.name, file.path, iconForFile(file.name), false))
            }
        }
        return sort(out)
    }
}
