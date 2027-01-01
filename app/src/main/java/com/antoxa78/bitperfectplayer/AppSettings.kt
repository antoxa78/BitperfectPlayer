package com.antoxa78.bitperfectplayer

import android.content.Context
import android.content.SharedPreferences

/**
 * Centralized, typed access to the app's SharedPreferences.
 *
 * All preference keys live here instead of being scattered as string literals
 * across Activities, Fragments, and Services. This prevents typos from silently
 * creating new preferences and makes migrations trivial.
 *
 * Two preference files are used:
 *   - [FILE_APP_SETTINGS] ("AppSettings") — user settings + playback state
 *   - [FILE_SMB_SHARES] ("SmbShares") — SMB share credentials / configs
 *
 * Usage:
 *   val settings = context.appSettings()
 *   settings.resumePlayback = true
 *   val port = settings.mpdPort
 */
class AppSettings(private val prefs: SharedPreferences) {

    companion object {
        private const val KEY_SCREENSAVER_DELAY = "screensaver_delay"
        private const val KEY_RESUME_PLAYBACK = "resume_playback"
        private const val KEY_AUTO_SCAN = "auto_scan"
        private const val KEY_NETWORK_BUFFER = "network_buffer"
        private const val KEY_AUTO_RECONNECT = "auto_reconnect"
        private const val KEY_WAVEFORM_TYPE = "waveform_type"
        private const val KEY_COLOR_SCHEME = "color_scheme"
        private const val KEY_AUDIO_OUTPUT_MODE = "audio_output_mode"
        private const val KEY_DSD_OUTPUT = "dsd_output"
        private const val KEY_USBDEVFS_DRIVER = "usbdevfs_driver"
        private const val KEY_USB_RESET_ON_RELEASE = "usb_reset_on_release"
        private const val KEY_MPD_PORT = "mpd_port"
        private const val KEY_MPD_MDNS = "mpd_mdns"
        private const val KEY_MPD_PASSWORD_ENCRYPTED = "mpd_password_encrypted"
        private const val KEY_MPD_PASSWORD_LEGACY = "mpd_password"
        private const val KEY_USB_HOST_REBIND_ON_EXIT = "usb_host_rebind_on_exit"
        private const val KEY_RECENT_FILES = "recent_files"
        private const val KEY_LAST_PLAYED_URI = "last_played_uri"
        private const val KEY_LAST_PLAYED_QUEUE = "last_played_queue"
        private const val KEY_LAST_PLAYED_INDEX = "last_played_index"
        private const val KEY_LAST_PLAYED_POSITION = "last_played_pos"
        private const val KEY_LAST_PLAYED_TITLE = "last_played_title"
        private const val KEY_LAST_PLAYED_ARTIST = "last_played_artist"
        private const val KEY_RECENT_LIST = "recent_list"
        private const val KEY_MUSIC_FOLDERS = "music_folders"
        private const val KEY_DLNA_ENABLED = "dlna_enabled"
        private const val KEY_DLNA_PORT = "dlna_port"
        private const val KEY_NETWORK_CREDENTIALS_MIGRATED = "network_credentials_migrated"
        private const val KEY_ATTENTIVE_OVERRIDDEN = "attentive_timeout_overridden"
        private const val KEY_ATTENTIVE_SAVED = "attentive_timeout_saved"
    }

    // ──────────────────────────────────────────────────────────────────────
    // AppSettings properties
    // ──────────────────────────────────────────────────────────────────────

    var screensaverDelay: Int
        get() = prefs.getInt(KEY_SCREENSAVER_DELAY, 1)
        set(value) = prefs.edit().putInt(KEY_SCREENSAVER_DELAY, value).apply()

    var resumePlayback: Boolean
        get() = prefs.getBoolean(KEY_RESUME_PLAYBACK, true)
        set(value) = prefs.edit().putBoolean(KEY_RESUME_PLAYBACK, value).apply()

    var autoScan: Boolean
        get() = prefs.getBoolean(KEY_AUTO_SCAN, true)
        set(value) = prefs.edit().putBoolean(KEY_AUTO_SCAN, value).apply()

    var networkBuffer: Boolean
        get() = prefs.getBoolean(KEY_NETWORK_BUFFER, true)
        set(value) = prefs.edit().putBoolean(KEY_NETWORK_BUFFER, value).apply()

    var autoReconnect: Boolean
        get() = prefs.getBoolean(KEY_AUTO_RECONNECT, true)
        set(value) = prefs.edit().putBoolean(KEY_AUTO_RECONNECT, value).apply()

    var waveformType: Int
        get() = prefs.getInt(KEY_WAVEFORM_TYPE, 4)
        set(value) = prefs.edit().putInt(KEY_WAVEFORM_TYPE, value).apply()

    var colorScheme: Int
        get() = prefs.getInt(KEY_COLOR_SCHEME, 5)
        set(value) = prefs.edit().putInt(KEY_COLOR_SCHEME, value).apply()

    var audioOutputMode: Int
        get() = prefs.getInt(KEY_AUDIO_OUTPUT_MODE, AudioOutputModes.USB)
        set(value) = prefs.edit().putInt(KEY_AUDIO_OUTPUT_MODE, value).apply()

    /** Reads the mode with the one-time legacy migration, persisting the result. */
    fun effectiveAudioOutputMode(): Int {
        if (!prefs.contains(KEY_AUDIO_OUTPUT_MODE)) {
            val mapped = AudioOutputModes.fromLegacyFlag(prefs.getBoolean(KEY_USBDEVFS_DRIVER, true))
            prefs.edit().putInt(KEY_AUDIO_OUTPUT_MODE, mapped).apply()
            return mapped
        }
        val stored = prefs.getInt(KEY_AUDIO_OUTPUT_MODE, AudioOutputModes.USB)
        val mapped = AudioOutputModes.normalize(stored)
        if (mapped != stored) prefs.edit().putInt(KEY_AUDIO_OUTPUT_MODE, mapped).apply()
        return mapped
    }

    var dsdOutput: String
        get() = prefs.getString(KEY_DSD_OUTPUT, "pcm") ?: "pcm"
        set(value) = prefs.edit().putString(KEY_DSD_OUTPUT, value).apply()

    var usbResetOnRelease: Boolean
        get() = prefs.getBoolean(KEY_USB_RESET_ON_RELEASE, true)
        set(value) = prefs.edit().putBoolean(KEY_USB_RESET_ON_RELEASE, value).apply()

    var usbHostRebindOnExit: Boolean
        get() = prefs.getBoolean(KEY_USB_HOST_REBIND_ON_EXIT, false)
        set(value) = prefs.edit().putBoolean(KEY_USB_HOST_REBIND_ON_EXIT, value).apply()

    var recentFilesEnabled: Boolean
        get() = prefs.getBoolean(KEY_RECENT_FILES, true)
        set(value) = prefs.edit().putBoolean(KEY_RECENT_FILES, value).apply()

    var dlnaEnabled: Boolean
        get() = prefs.getBoolean(KEY_DLNA_ENABLED, true)
        set(value) = prefs.edit().putBoolean(KEY_DLNA_ENABLED, value).apply()

    var dlnaPort: Int
        get() = prefs.getInt(KEY_DLNA_PORT, 49494).coerceIn(1024, 65535)
        set(value) = prefs.edit().putInt(KEY_DLNA_PORT, value.coerceIn(1024, 65535)).apply()

    var mpdPort: Int
        get() = prefs.getInt(KEY_MPD_PORT, 6600).coerceIn(1024, 65535)
        set(value) = prefs.edit().putInt(KEY_MPD_PORT, value.coerceIn(1024, 65535)).apply()

    var mpdMdns: Boolean
        get() = prefs.getBoolean(KEY_MPD_MDNS, true)
        set(value) = prefs.edit().putBoolean(KEY_MPD_MDNS, value).apply()

    var mpdPasswordEncrypted: String?
        get() = prefs.getString(KEY_MPD_PASSWORD_ENCRYPTED, null)
        set(value) = prefs.edit().putString(KEY_MPD_PASSWORD_ENCRYPTED, value ?: "").apply()

    var lastPlayedUri: String?
        get() = prefs.getString(KEY_LAST_PLAYED_URI, null)
        set(value) = prefs.edit().putString(KEY_LAST_PLAYED_URI, value ?: "").apply()

    var lastPlayedQueue: String?
        get() = prefs.getString(KEY_LAST_PLAYED_QUEUE, null)
        set(value) = prefs.edit().putString(KEY_LAST_PLAYED_QUEUE, value ?: "").apply()

    var lastPlayedIndex: Int
        get() = prefs.getInt(KEY_LAST_PLAYED_INDEX, 0)
        set(value) = prefs.edit().putInt(KEY_LAST_PLAYED_INDEX, value).apply()

    var lastPlayedPosition: Long
        get() = prefs.getLong(KEY_LAST_PLAYED_POSITION, 0L)
        set(value) = prefs.edit().putLong(KEY_LAST_PLAYED_POSITION, value).apply()

    var lastPlayedTitle: String?
        get() = prefs.getString(KEY_LAST_PLAYED_TITLE, null)
        set(value) = prefs.edit().putString(KEY_LAST_PLAYED_TITLE, value).apply()

    var lastPlayedArtist: String?
        get() = prefs.getString(KEY_LAST_PLAYED_ARTIST, null)
        set(value) = prefs.edit().putString(KEY_LAST_PLAYED_ARTIST, value).apply()

    /** Atomically stores a complete queue snapshot (used only when the playlist changes). */
    fun commitQueueSnapshot(
        queueJson: String,
        uri: String?,
        title: String?,
        artist: String?,
        index: Int,
        position: Long,
    ) {
        prefs.edit()
            .putString(KEY_LAST_PLAYED_QUEUE, queueJson)
            .putString(KEY_LAST_PLAYED_URI, uri?.let(SmbUris::publicPath))
            .putString(KEY_LAST_PLAYED_TITLE, title)
            .putString(KEY_LAST_PLAYED_ARTIST, artist)
            .putInt(KEY_LAST_PLAYED_INDEX, index)
            .putLong(KEY_LAST_PLAYED_POSITION, position)
            .commit()
    }

    /** Updates only track selection/position; leaves the serialized queue untouched. */
    fun updateQueuePosition(index: Int, position: Long, sync: Boolean) {
        val editor = prefs.edit()
            .putInt(KEY_LAST_PLAYED_INDEX, index)
            .putLong(KEY_LAST_PLAYED_POSITION, position)
        if (sync) editor.commit() else editor.apply()
    }

    /** Updates the selected track fields plus position without rewriting queue JSON. */
    fun updateQueueSelection(
        index: Int,
        position: Long,
        uri: String?,
        title: String?,
        artist: String?,
    ) {
        prefs.edit()
            .putInt(KEY_LAST_PLAYED_INDEX, index)
            .putLong(KEY_LAST_PLAYED_POSITION, position)
            .putString(KEY_LAST_PLAYED_URI, uri?.let(SmbUris::publicPath))
            .putString(KEY_LAST_PLAYED_TITLE, title)
            .putString(KEY_LAST_PLAYED_ARTIST, artist)
            .apply()
    }

    var recentList: String?
        get() = prefs.getString(KEY_RECENT_LIST, null)
        set(value) = prefs.edit().putString(KEY_RECENT_LIST, value ?: "").apply()

    var musicFolders: String?
        get() = prefs.getString(KEY_MUSIC_FOLDERS, null)
        set(value) = prefs.edit().putString(KEY_MUSIC_FOLDERS, value ?: "").apply()

    var networkCredentialsMigrated: Boolean
        get() = prefs.getBoolean(KEY_NETWORK_CREDENTIALS_MIGRATED, false)
        set(value) = prefs.edit().putBoolean(KEY_NETWORK_CREDENTIALS_MIGRATED, value).apply()

    var attentiveOverridden: Boolean
        get() = prefs.getBoolean(KEY_ATTENTIVE_OVERRIDDEN, false)
        set(value) = prefs.edit().putBoolean(KEY_ATTENTIVE_OVERRIDDEN, value).apply()

    var attentiveSaved: String?
        get() = prefs.getString(KEY_ATTENTIVE_SAVED, null)
        set(value) = prefs.edit().putString(KEY_ATTENTIVE_SAVED, value ?: "").apply()

    // ──────────────────────────────────────────────────────────────────────
    // Helpers
    // ──────────────────────────────────────────────────────────────────────

    fun contains(key: String): Boolean = prefs.contains(key)

    fun clearAll() {
        prefs.edit().clear().apply()
    }
}

// ──────────────────────────────────────────────────────────────────────────
// Factory / extensions
// ──────────────────────────────────────────────────────────────────────────

private const val FILE_APP_SETTINGS = "AppSettings"
private const val FILE_SMB_SHARES = "SmbShares"
private const val KEY_SHARES = "shares"

/** Build an [AppSettings] bound to a Context's AppSettings file. */
fun Context.appSettings(): AppSettings =
    AppSettings(getSharedPreferences(FILE_APP_SETTINGS, Context.MODE_PRIVATE))

/** Read the raw SMB shares JSON from the SmbShares file. */
fun Context.getSharesJson(): String =
    getSharedPreferences(FILE_SMB_SHARES, Context.MODE_PRIVATE)
        .getString(KEY_SHARES, "[]") ?: "[]"

/** Write the raw SMB shares JSON to the SmbShares file. */
fun Context.putSharesJson(json: String) {
    getSharedPreferences(FILE_SMB_SHARES, Context.MODE_PRIVATE)
        .edit()
        .putString(KEY_SHARES, json)
        .apply()
}
