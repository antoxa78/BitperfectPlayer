package com.antoxa78.bitperfectplayer

import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import jcifs.smb.SmbFile
import java.io.File
import java.io.FileInputStream
import java.util.Locale

/**
 * Builds playable queues from local files, SAF trees and SMB folders. Runs on
 * caller-supplied background threads; UI code only renders the returned list.
 */
internal object LibraryScanner {

    fun scanLocal(root: File, context: Context): List<MediaItem> {
        val items = mutableListOf<MediaItem>()
        fun scanRecursive(file: File) {
            if (file.isDirectory) {
                file.listFiles()?.let { kids ->
                    val (dirs, files) = NaturalOrder.sortChildren(kids.asList(), { it.isDirectory }, { it.name })
                        .partition { it.isDirectory }
                    val folderStart = items.size
                    files.forEach { scanRecursive(it) }
                    if (files.none { NaturalOrder.isListFile(it.name) }) NaturalOrder.applyTagOrder(items, folderStart)
                    dirs.forEach { scanRecursive(it) }
                }
                return
            }
            if (!PlaylistParser.isPlayableName(file.name)) return
            val uri = Uri.fromFile(file)
            when (file.name.substringAfterLast('.', "").lowercase(Locale.ROOT)) {
                "iso" -> runCatching {
                    val access = LocalSacdRandomAccess(file)
                    val result = SacdSupport.buildTrackMediaItems(
                        access, SacdSupport.AREA_STEREO, null, uri.toString()
                    )
                    access.close()
                    items.addAll(result.getOrDefault(emptyList()))
                }
                "m3u", "m3u8" -> {
                    val parsed = runCatching {
                        FileInputStream(file).use { PlaylistParser.parseM3uFromStream(it, file.parent) }
                    }.getOrDefault(emptyList())
                    if (parsed.isNotEmpty()) items.addAll(parsed) else items.add(metadataItem(context, file.name, uri))
                }
                "cue" -> {
                    val parsed = runCatching {
                        FileInputStream(file).use { PlaylistParser.parseCueFromStream(it, file.parent) }
                    }.getOrDefault(emptyList()).let { ApeMetadata.attachArtwork(context, it) }
                    if (parsed.isNotEmpty()) items.addAll(parsed) else items.add(metadataItem(context, file.name, uri))
                }
                "pls" -> {
                    val parsed = runCatching {
                        FileInputStream(file).use { PlaylistParser.parsePlsFromStream(it, file.parent) }
                    }.getOrDefault(emptyList())
                    if (parsed.isNotEmpty()) items.addAll(parsed) else items.add(metadataItem(context, file.name, uri))
                }
                else -> items.add(metadataItem(context, file.name, uri))
            }
        }
        scanRecursive(root)
        return items
    }

    fun scanSmb(root: SmbFile, context: Context): List<MediaItem> {
        val items = mutableListOf<MediaItem>()
        val credentialContext = SmbContext.getContextForUri(root.path)
        fun scanRecursive(file: SmbFile) {
            if (file.isDirectory()) {
                file.listFiles()?.let { kids ->
                    NaturalOrder.sortChildren(kids.asList(), { it.name.endsWith("/") }, { it.name })
                        .forEach { scanRecursive(it) }
                }
                return
            }
            if (!PlaylistParser.isPlayableName(file.name)) return
            when (file.name.substringAfterLast('.', "").lowercase(Locale.ROOT)) {
                "iso" -> runCatching {
                    val access = SmbSacdRandomAccess(SmbFile(file.path, credentialContext))
                    val result = SacdSupport.buildTrackMediaItems(
                        access, SacdSupport.AREA_STEREO, null, file.path
                    )
                    access.close()
                    items.addAll(result.getOrDefault(emptyList()))
                }
                "m3u", "m3u8" -> {
                    val parsed = runCatching {
                        file.getInputStream().use { PlaylistParser.parseM3uFromStream(it, file.parent) }
                    }.getOrDefault(emptyList())
                    if (parsed.isNotEmpty()) items.addAll(parsed) else items.add(smbItem(file))
                }
                "cue" -> {
                    val parsed = runCatching {
                        file.getInputStream().use { PlaylistParser.parseCueFromStream(it, file.parent) }
                    }.getOrDefault(emptyList()).let { ApeMetadata.attachArtwork(context, it) }
                    if (parsed.isNotEmpty()) items.addAll(parsed) else items.add(smbItem(file))
                }
                "pls" -> {
                    val parsed = runCatching {
                        file.getInputStream().use { PlaylistParser.parsePlsFromStream(it, file.parent) }
                    }.getOrDefault(emptyList())
                    if (parsed.isNotEmpty()) items.addAll(parsed) else items.add(smbItem(file))
                }
                else -> items.add(smbItem(file))
            }
        }
        scanRecursive(SmbFile(root.path, credentialContext))
        return items
    }

    fun scanSaf(context: Context, rootUri: Uri, name: String, directory: Boolean?): List<MediaItem> {
        val items = mutableListOf<MediaItem>()
        fun addFallback(uri: Uri, displayName: String) {
            items.add(metadataItem(context, displayName, uri))
        }

        fun scanRecursive(uri: Uri, isDir: Boolean, displayName: String) {
            if (isDir) {
                try {
                    val treeId = DocumentsContract.getTreeDocumentId(uri)
                    val authority = uri.authority ?: return
                    val treeUri = DocumentsContract.buildTreeDocumentUri(authority, treeId)
                    val docId = try { DocumentsContract.getDocumentId(uri) } catch (_: Exception) { treeId }
                    val childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, docId)
                    val projection = arrayOf(
                        DocumentsContract.Document.COLUMN_DOCUMENT_ID,
                        DocumentsContract.Document.COLUMN_DISPLAY_NAME,
                        DocumentsContract.Document.COLUMN_MIME_TYPE,
                    )
                    val children = mutableListOf<Triple<Uri, Boolean, String>>()
                    context.contentResolver.query(childrenUri, projection, null, null, null)?.use { cursor ->
                        val idCol = cursor.getColumnIndexOrThrow(DocumentsContract.Document.COLUMN_DOCUMENT_ID)
                        val nameCol = cursor.getColumnIndexOrThrow(DocumentsContract.Document.COLUMN_DISPLAY_NAME)
                        val mimeCol = cursor.getColumnIndexOrThrow(DocumentsContract.Document.COLUMN_MIME_TYPE)
                        while (cursor.moveToNext()) {
                            val childId = cursor.getString(idCol)
                            val childName = cursor.getString(nameCol) ?: continue
                            val isDirectory = cursor.getString(mimeCol) == DocumentsContract.Document.MIME_TYPE_DIR
                            children.add(Triple(DocumentsContract.buildDocumentUriUsingTree(treeUri, childId), isDirectory, childName))
                        }
                    }
                    val (dirs, files) = NaturalOrder.sortChildren(children, { it.second }, { it.third })
                        .partition { it.second }
                    val folderStart = items.size
                    files.forEach { (childUri, _, childName) -> scanRecursive(childUri, false, childName) }
                    if (files.none { NaturalOrder.isListFile(it.third) }) NaturalOrder.applyTagOrder(items, folderStart)
                    dirs.forEach { (childUri, _, childName) -> scanRecursive(childUri, true, childName) }
                } catch (_: Exception) {
                    if (PlaylistParser.isPlayableName(displayName)) addFallback(uri, displayName)
                }
            } else if (PlaylistParser.isPlayableName(displayName)) {
                val basePath = uri.toString().substringBeforeLast("%2F")
                when (displayName.substringAfterLast('.', "").lowercase(Locale.ROOT)) {
                    "m3u", "m3u8" -> {
                        val parsed = runCatching {
                            context.contentResolver.openInputStream(uri)?.use {
                                PlaylistParser.parseM3uFromStream(it, basePath)
                            } ?: emptyList()
                        }.getOrDefault(emptyList())
                        if (parsed.isNotEmpty()) items.addAll(parsed) else addFallback(uri, displayName)
                    }
                    "cue" -> {
                        val parsed = runCatching {
                            context.contentResolver.openInputStream(uri)?.use {
                                PlaylistParser.parseCueFromStream(it, basePath)
                            } ?: emptyList()
                        }.getOrDefault(emptyList()).let { ApeMetadata.attachArtwork(context, it) }
                        if (parsed.isNotEmpty()) items.addAll(parsed) else addFallback(uri, displayName)
                    }
                    "pls" -> {
                        val parsed = runCatching {
                            context.contentResolver.openInputStream(uri)?.use {
                                PlaylistParser.parsePlsFromStream(it, basePath)
                            } ?: emptyList()
                        }.getOrDefault(emptyList())
                        if (parsed.isNotEmpty()) items.addAll(parsed) else addFallback(uri, displayName)
                    }
                    else -> addFallback(uri, displayName)
                }
            }
        }

        val isInitialDir = directory ?: try {
            (DocumentsContract.isTreeUri(rootUri) && rootUri.pathSegments.size == 2) ||
                context.contentResolver.getType(rootUri) == DocumentsContract.Document.MIME_TYPE_DIR
        } catch (_: Exception) { false }
        val lowerExt = name.substringAfterLast('.', "").lowercase(Locale.ROOT)
        when {
            lowerExt == "m3u" || lowerExt == "m3u8" -> {
                val basePath = rootUri.toString().substringBeforeLast("%2F")
                val parsed = runCatching {
                    context.contentResolver.openInputStream(rootUri)?.use {
                        PlaylistParser.parseM3uFromStream(it, basePath)
                    } ?: emptyList()
                }.getOrDefault(emptyList())
                if (parsed.isNotEmpty()) items.addAll(parsed) else addFallback(rootUri, name)
            }
            lowerExt == "cue" -> {
                val basePath = rootUri.toString().substringBeforeLast("%2F")
                val parsed = runCatching {
                    context.contentResolver.openInputStream(rootUri)?.use {
                        PlaylistParser.parseCueFromStream(it, basePath)
                    } ?: emptyList()
                }.getOrDefault(emptyList()).let { ApeMetadata.attachArtwork(context, it) }
                if (parsed.isNotEmpty()) items.addAll(parsed) else addFallback(rootUri, name)
            }
            lowerExt == "pls" -> {
                val basePath = rootUri.toString().substringBeforeLast("%2F")
                val parsed = runCatching {
                    context.contentResolver.openInputStream(rootUri)?.use {
                        PlaylistParser.parsePlsFromStream(it, basePath)
                    } ?: emptyList()
                }.getOrDefault(emptyList())
                if (parsed.isNotEmpty()) items.addAll(parsed) else items.add(
                    buildMediaItem(name, "", rootUri.toString())
                )
            }
            isInitialDir -> scanRecursive(rootUri, true, name)
            else -> addFallback(rootUri, name)
        }
        return items
    }

    private fun metadataItem(context: Context, displayName: String, uri: Uri): MediaItem {
        val meta = MetadataUtils.getMetadata(context, uri)
        return buildMediaItem(
            title = meta.title ?: displayName,
            artist = meta.artist ?: "",
            uri = uri.toString(),
            trackNumber = meta.trackNumber,
            discNumber = meta.discNumber,
            artwork = meta.artwork,
        )
    }

    private fun smbItem(file: SmbFile): MediaItem =
        buildMediaItem(file.name, "", file.path)

    private fun buildMediaItem(
        title: String,
        artist: String,
        uri: String,
        trackNumber: Int? = null,
        discNumber: Int? = null,
        artwork: ByteArray? = null,
    ): MediaItem {
        val metadata = MediaMetadata.Builder()
            .setTitle(title)
            .setTrackNumber(trackNumber)
            .setDiscNumber(discNumber)
            .apply {
                if (artist.isNotEmpty()) setArtist(artist)
                artwork?.let { setArtworkData(it, MediaMetadata.PICTURE_TYPE_FRONT_COVER) }
            }
            .build()
        return MediaItem.Builder()
            .setMediaId(uri)
            .setUri(uri)
            .setMimeType(PlaylistParser.mimeTypeFor(uri))
            .setMediaMetadata(metadata)
            .build()
    }
}
