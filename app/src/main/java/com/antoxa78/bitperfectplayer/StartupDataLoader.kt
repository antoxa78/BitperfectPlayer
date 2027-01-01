package com.antoxa78.bitperfectplayer

import org.json.JSONArray
import java.util.concurrent.Executors

/**
 * Off-main-thread parsing for small launcher sections whose JSON may still be
 * large (recent history, saved SMB shares, local folder registrations).
 */
internal object StartupDataLoader {
    data class ShareEntry(val title: String, val uri: String)
    data class FolderEntry(val name: String, val uri: String)
    data class RecentEntry(val title: String, val artist: String, val uri: String)

    private val executor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "startup-data-loader").apply { isDaemon = true }
    }

    fun loadShares(json: String, onMain: (List<ShareEntry>) -> Unit) =
        load({ parseShares(json) }, onMain)

    fun loadFolders(json: String, onMain: (List<FolderEntry>) -> Unit) =
        load({ parseFolders(json) }, onMain)

    fun loadRecent(json: String, onMain: (List<RecentEntry>) -> Unit) =
        load({ parseRecent(json) }, onMain)

    private fun <T> load(block: () -> T, onMain: (T) -> Unit) {
        executor.execute {
            runCatching(block).getOrNull()?.let(onMain)
        }
    }

    internal fun parseShares(json: String): List<ShareEntry> {
        val out = mutableListOf<ShareEntry>()
        try {
            val array = JSONArray(json)
            val seen = mutableSetOf<Pair<String, String>>()
            for (i in 0 until array.length()) {
                val obj = array.getJSONObject(i)
                val ip = obj.getString("ip")
                val share = obj.getString("share")
                val user = obj.optString("user", "")
                // SmbContext resolves the first profile for a server/share; keep
                // an alternate account distinct via encoded credentials.
                val authority = if (seen.add(ip.lowercase() to share.lowercase())) ip
                else {
                    val password = PrivateCredentials.sharePassword(obj)
                    "${android.net.Uri.encode(user)}:${android.net.Uri.encode(password)}@$ip"
                }
                out += ShareEntry("$share on $ip", "smb://$authority/$share/")
            }
        } catch (_: Exception) {
        }
        return out
    }

    internal fun parseFolders(json: String): List<FolderEntry> {
        val out = mutableListOf<FolderEntry>()
        try {
            val array = JSONArray(json)
            for (i in 0 until array.length()) {
                val obj = array.getJSONObject(i)
                val rawName = obj.getString("name")
                val cleanName = if (rawName.contains(":")) rawName.substringAfterLast(":") else rawName
                out += FolderEntry(cleanName, obj.getString("uri"))
            }
        } catch (_: Exception) {
        }
        return out
    }

    internal fun parseRecent(json: String): List<RecentEntry> {
        val out = mutableListOf<RecentEntry>()
        try {
            val array = JSONArray(json)
            for (i in 0 until array.length()) {
                val obj = array.optJSONObject(i) ?: continue
                val uri = PrivateCredentials.path(obj, "uri")
                if (uri.isBlank()) continue
                out += RecentEntry(
                    title = obj.optString("title").ifBlank { "Unknown" },
                    artist = obj.optString("artist"),
                    uri = uri,
                )
            }
        } catch (_: Exception) {
        }
        return out
    }
}
