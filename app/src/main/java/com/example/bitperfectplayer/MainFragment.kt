package com.example.bitperfectplayer

import android.Manifest
import android.app.AlertDialog
import android.content.Context
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.widget.EditText
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.core.content.ContextCompat
import androidx.core.content.edit
import androidx.core.net.toUri
import androidx.leanback.app.BrowseSupportFragment
import androidx.leanback.app.RowsSupportFragment
import androidx.leanback.widget.*
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import jcifs.smb.SmbFile
import jcifs.smb.NtlmPasswordAuthenticator
import org.json.JSONArray
import org.json.JSONObject

class MainFragment : BrowseSupportFragment() {

    private lateinit var rowsAdapter: ArrayObjectAdapter
    private lateinit var controlsAdapter: ArrayObjectAdapter
    private lateinit var playlistAdapter: ArrayObjectAdapter
    private val PREFS_NAME = "SmbShares"
    private val KEY_SHARES = "shares"
    private val PREFS_SETTINGS = "AppSettings"
    private val KEY_SCREENSAVER = "screensaver_delay"
    private val KEY_RESUME = "resume_playback"
    private val KEY_RECENT = "recent_files"
    private val KEY_MUSIC_FOLDERS = "music_folders"
    private val KEY_AUTO_SCAN = "auto_scan"
    private val KEY_WAVEFORM_TYPE = "waveform_type"
    private val KEY_AUDIO_OUTPUT_MODE = "audio_output_mode"
    private val KEY_USBDEVFS_DRIVER  = "usbdevfs_driver"
    private val AUDIO_OUTPUT_BITPERFECT_ANDROID = 1
    private val AUDIO_OUTPUT_USBDEVFS           = 2
    private val AUDIO_OUTPUT_STANDARD_ANDROID   = 3
    private val KEY_NETWORK_BUFFER = "network_buffer"
    private val KEY_AUTO_RECONNECT = "auto_reconnect"
    private var hasAttemptedResume = false
    /** Auto-resume is queued behind the USB DAC permission dialog (see observePlaybackState). */
    private var resumeAwaitingUsbPermission = false
    private var lastSelectedRowId = -1L
    private var lastSelectedColumn = 0
    // Stored so it can be removed from the controller in onDestroyView (BUG-1).
    private var playerListener: androidx.media3.common.Player.Listener? = null
    // Incremented each time updatePlaylistRow() runs so background scan threads
    // can detect that a newer scan has superseded them and discard their results,
    // preventing stale items from leaking into a freshly-cleared adapter (BUG-3).
    @Volatile private var playlistScanGeneration = 0
    private var scannedSources: Pair<String?, String?>? = null
    private lateinit var settingsAdapter: ArrayObjectAdapter

    private val usbStateReceiver = object : android.content.BroadcastReceiver() {
        override fun onReceive(context: android.content.Context, intent: android.content.Intent) {
            // USB device attached or detached — refresh the DAC card subtitle
            updateUsbDacCard()
        }
    }

    private val externalStorageReceiver = object : android.content.BroadcastReceiver() {
        override fun onReceive(ctx: Context?, intent: android.content.Intent?) {
            if (!isAdded) return
            // Keep the card the user is on selected; refreshRows() with no target
            // clears the adapter and drops D-pad focus to the headers.
            scannedSources = null
            view?.post { refreshWithCurrentFocus() }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // jcifs-ng 2.x is configured via SmbContext (PropertyConfiguration + BaseContext).
        // System.setProperty() has no effect in jcifs-ng and has been removed.
    }

    override fun onDestroyView() {
        playlistScanGeneration++
        scannedSources = null
        // Remove the player listener to prevent callbacks firing on a detached
        // fragment (which would crash via requireContext()) and to avoid leaking
        // this fragment instance through the controller reference (BUG-1).
        playerListener?.let { l ->
            (activity as? MainActivity)?.getController()?.removeListener(l)
        }
        playerListener = null
        super.onDestroyView()
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        view.background = ColorThemes.browseBackground(ColorThemes.current(requireContext()))
        setupUIElements()
        loadRows()
        scanIfSourcesChanged()
        setupEventListeners()
        observePlaybackState()
        
        onItemViewSelectedListener = OnItemViewSelectedListener { itemViewHolder, item, rowViewHolder, row ->
            if (row is ListRow) {
                lastSelectedRowId = row.headerItem.id
            }
            if (rowViewHolder is ListRowPresenter.ViewHolder) {
                lastSelectedColumn = rowViewHolder.gridView.selectedPosition
            }
        }

        requireActivity().onBackPressedDispatcher.addCallback(
            viewLifecycleOwner,
            object : OnBackPressedCallback(true) {
                override fun handleOnBackPressed() {
                    if (!isShowingHeaders) {
                        startHeadersTransition(true)
                    } else {
                        val activity = activity as? MainActivity
                        AlertDialog.Builder(requireContext(), android.R.style.Theme_DeviceDefault_Dialog_Alert)
                            .setTitle("Exit")
                            .setMessage("Are you sure you want to exit?")
                            .setPositiveButton("Yes") { _, _ ->
                                // Persist the position synchronously before the
                                // process dies, same as the menu Exit action.
                                PlaybackService.instance?.saveCurrentPositionSync()
                                val prefsX = requireContext().getSharedPreferences(PREFS_SETTINGS, Context.MODE_PRIVATE)
                                val keepLan = prefsX.getBoolean("mpd_enabled", true) &&
                                    prefsX.getBoolean("mpd_autostart", false)
                                if (keepLan) {
                                    // Stop playback but leave PlaybackService (and its
                                    // MPD server) running in the foreground so MALP
                                    // keeps working.
                                    PlaybackService.instance?.stopPlaybackKeepLanControl()
                                    activity?.finishAffinity()
                                } else {
                                    // Request the DAC release before killing the process.
                                    // releaseUsbForIdle() only starts a USBDEVFS_RESET soft-
                                    // replug on a background thread — the kernel can take
                                    // several seconds to re-probe the USB sound card
                                    // afterward (the same window applyOutputModeAudioReset()
                                    // already waits out). A short fixed delay before
                                    // System.exit(0) was not enough for that race; wait for
                                    // the (bounded) release instead, or the usbdevfs driver's
                                    // exclusive USB claim stays in place, silencing every
                                    // other app on that DAC until it is replugged.
                                    activity?.stopService(
                                        android.content.Intent(requireContext(), PlaybackService::class.java)
                                    )
                                    activity?.finishAffinity()
                                    val service = PlaybackService.instance
                                    if (service != null) {
                                        service.prepareForProcessExit { System.exit(0) }
                                    } else {
                                        System.exit(0)
                                    }
                                }
                            }
                            .setNegativeButton("No", null)
                            .show()
                    }
                }
            }
        )
    }

    override fun onStart() {
        super.onStart()
        val filter = android.content.IntentFilter().apply {
            addAction(android.content.Intent.ACTION_MEDIA_MOUNTED)
            addAction(android.content.Intent.ACTION_MEDIA_UNMOUNTED)
            addAction(android.content.Intent.ACTION_MEDIA_EJECT)
            addAction(android.content.Intent.ACTION_MEDIA_REMOVED)
            addAction(android.content.Intent.ACTION_MEDIA_BAD_REMOVAL)
            addDataScheme("file")
        }
        try { requireContext().registerReceiver(externalStorageReceiver, filter) } catch (e: Exception) { e.printStackTrace() }

        // Listen for USB attach/detach so the DAC card refreshes in real time
        val usbFilter = android.content.IntentFilter().apply {
            addAction(android.hardware.usb.UsbManager.ACTION_USB_DEVICE_ATTACHED)
            addAction(android.hardware.usb.UsbManager.ACTION_USB_DEVICE_DETACHED)
        }
        try { requireContext().registerReceiver(usbStateReceiver, usbFilter) } catch (e: Exception) { e.printStackTrace() }

        // Also refresh immediately when the fragment becomes visible
        // (covers the case where DAC state changed while we were in another screen)
        updateUsbDacCard()
    }

    override fun onStop() {
        super.onStop()
        try { requireContext().unregisterReceiver(externalStorageReceiver) } catch (e: Exception) {}
        try { requireContext().unregisterReceiver(usbStateReceiver) } catch (e: Exception) {}
    }

    private fun setupUIElements() {
        title = "Bitperfect Player"
        headersState = HEADERS_ENABLED
        isHeadersTransitionOnBackEnabled = true
        // Sidebar brand color: a dark, accent-tinted tone of the current theme, so the
        // white header text stays readable on every scheme (see ColorThemes.sidebar).
        brandColor = getSidebarColor(requireContext())
        // Sidebar headers with a per-section icon and an accent pill on the focused one.
        setHeaderPresenterSelector(object : PresenterSelector() {
            private val presenter = IconHeaderItemPresenter()
            override fun getPresenter(item: Any?): Presenter = presenter
        })
    }

    /** Logo + "Bitperfect PLAYER" wordmark instead of Leanback's plain title text. */
    override fun onInflateTitleView(
        inflater: LayoutInflater,
        parent: android.view.ViewGroup?,
        savedInstanceState: Bundle?,
    ): View = BrandTitleView(parent?.context ?: requireContext())

    fun refreshRows(targetRowId: Long = -1L, selectedColumn: Int = -1) {
        if (::rowsAdapter.isInitialized) {
            rowsAdapter.clear()
            loadRows()
            scanIfSourcesChanged()
            
            if (targetRowId != -1L) {
                // Find current index of the row with targetRowId
                var rowIndex = -1
                for (i in 0 until rowsAdapter.size()) {
                    val row = rowsAdapter.get(i) as? ListRow
                    if (row?.headerItem?.id == targetRowId) {
                        rowIndex = i
                        break
                    }
                }

                if (rowIndex != -1) {
                    setSelectedPosition(rowIndex, true, object : ListRowPresenter.SelectItemViewHolderTask(selectedColumn) {
                        override fun run(holder: Presenter.ViewHolder?) {
                            super.run(holder)
                        }
                    })
                }
            }
        }
    }

    fun refreshWithCurrentFocus() {
        refreshRows(lastSelectedRowId, lastSelectedColumn)
    }

    private fun loadRows() {
        // Medium zoom on the focused card (as before) plus the focus dimmer, which darkens the
        // rows you are not in so the active row stands out. Cards are clipped to a softer
        // rounded rectangle than Leanback's 2dp default; CardPresenter draws its focus ring
        // with the same radius.
        val cardRadiusPx = CardPresenter.cornerRadiusPx(requireContext()).toInt()
        rowsAdapter = ArrayObjectAdapter(object : ListRowPresenter(FocusHighlight.ZOOM_FACTOR_MEDIUM, true) {
            override fun createShadowOverlayOptions(): androidx.leanback.widget.ShadowOverlayHelper.Options =
                androidx.leanback.widget.ShadowOverlayHelper.Options().roundedCornerRadius(cardRadiusPx)
        })
        val cardPresenter = CardPresenter { item ->
            if (item.mediaId.startsWith("smb://")) {
                handleSmbSelection(item.mediaId)
            } else if (item.mediaId.startsWith("content://") || item.mediaId.startsWith("file://")) {
                showFolderPlaylistOptions(item.mediaId, item.mediaMetadata.title.toString())
            }
        }

        // Section: Now Playing Controls
        controlsAdapter = ArrayObjectAdapter(cardPresenter)
        updateControlsRow()
        val controlsHeader = HeaderItem(0, "Now Playing")
        rowsAdapter.add(ListRow(controlsHeader, controlsAdapter))

        // Section: Actions
        val actionsAdapter = ArrayObjectAdapter(cardPresenter)
        actionsAdapter.add(createActionItem("Internal Storage", "Browse all internal files"))
        actionsAdapter.add(createActionItem("Music Folders", "Manage local and network folders"))
        actionsAdapter.add(createActionItem("External Drive", "Browse USB and SSD drives"))
        actionsAdapter.add(createActionItem("Add SMB Source", "Enter network share details"))
        val actionsHeader = HeaderItem(1, "Actions")
        rowsAdapter.add(ListRow(actionsHeader, actionsAdapter))

        // Section: Playlists
        if (!::playlistAdapter.isInitialized) playlistAdapter = ArrayObjectAdapter(cardPresenter)
        val playlistHeader = HeaderItem(6, "Playlists")
        rowsAdapter.add(ListRow(playlistHeader, playlistAdapter))

        // Section: Network Share
        val networkAdapter = ArrayObjectAdapter(cardPresenter)
        loadSavedSmbShares(networkAdapter)
        val networkHeader = HeaderItem(3, "Network Shares (SMB)")
        rowsAdapter.add(ListRow(networkHeader, networkAdapter))

        // Section: Local Music Library (Configured Folders)
        val localAdapter = ArrayObjectAdapter(cardPresenter)
        loadConfiguredLocalFolders(localAdapter)
        val localHeader = HeaderItem(2, "Local Music Library")
        rowsAdapter.add(ListRow(localHeader, localAdapter))

        // Section: Recent Files
        if (isRecentEnabled()) {
            val recentAdapter = ArrayObjectAdapter(cardPresenter)
            loadRecentFiles(recentAdapter)
            if (recentAdapter.size() > 0) {
                val recentHeader = HeaderItem(5, "Recently Played")
                rowsAdapter.add(ListRow(recentHeader, recentAdapter))
            }
        }

        // Section: Settings
        settingsAdapter = ArrayObjectAdapter(cardPresenter)
        settingsAdapter.add(createActionItem("Screensaver", "Delay: ${getScreensaverLabel()}"))
        settingsAdapter.add(createActionItem("Resume Playback", if (isResumeEnabled()) "Enabled" else "Disabled"))
        settingsAdapter.add(createActionItem("Recent Files", "Settings and cleanup"))
        settingsAdapter.add(createActionItem("Network Settings", "Buffer and streaming options"))
        settingsAdapter.add(createActionItem("Scan Library", "Options: ${if (isAutoScanEnabled()) "Auto" else "Manual"}"))
        settingsAdapter.add(createActionItem("Waveform Type", "Current: ${getWaveformTypeName()}"))
        settingsAdapter.add(createActionItem("Player Color Scheme", "Current: ${getColorSchemeName()}"))
        settingsAdapter.add(createActionItem("USB DAC", getUsbDacStatus()))
        settingsAdapter.add(createActionItem("Audio Output", getAudioOutputSubtitle()))
        settingsAdapter.add(createActionItem("LAN Player Control", getLanControlSubtitle()))
        settingsAdapter.add(createActionItem("DLNA Renderer", getDlnaSubtitle()))
        settingsAdapter.add(createActionItem("DSD Output", getDsdOutputSubtitle()))
        settingsAdapter.add(createActionItem("Debug Log", getDebugLogSubtitle()))
        settingsAdapter.add(createActionItem("USB Reset On Release", getUsbResetSubtitle()))
        settingsAdapter.add(createActionItem("About", "Version and build info"))
        val settingsHeader = HeaderItem(4, "Settings")
        rowsAdapter.add(ListRow(settingsHeader, settingsAdapter))

        // Section: Exit
        val exitAdapter = ArrayObjectAdapter(cardPresenter)
        exitAdapter.add(createActionItem("Exit", "Close application and stop playback"))
        val exitHeader = HeaderItem(7, "Exit")
        rowsAdapter.add(ListRow(exitHeader, exitAdapter))

        adapter = rowsAdapter
    }

    private fun loadSavedSmbShares(adapter: ArrayObjectAdapter) {
        val prefs = requireContext().getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val sharesJson = prefs.getString(KEY_SHARES, "[]")
        try {
            val jsonArray = JSONArray(sharesJson)
            val seen = mutableSetOf<Pair<String, String>>()
            for (i in 0 until jsonArray.length()) {
                val obj = jsonArray.getJSONObject(i)
                val ip = obj.getString("ip")
                val share = obj.getString("share")
                val user = obj.optString("user", "")
                
                // SmbContext resolves the first profile for a server/share at open.
                // Keep a distinct identity when the user configured an alternate account.
                val authority = if (seen.add(ip.lowercase() to share.lowercase())) ip
                    else "${Uri.encode(user)}:${Uri.encode(PrivateCredentials.sharePassword(obj))}@$ip"
                val uri = "smb://$authority/$share/"
                adapter.add(createMediaItem("$share on $ip", "Network Share", uri))
            }
        } catch (e: Exception) {
            android.util.Log.w("SMB", "Cannot read saved shares: ${e.javaClass.simpleName}")
        }
    }

    private fun saveSmbShare(ip: String, share: String, user: String, pass: String) {
        val prefs = requireContext().getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val sharesJson = prefs.getString(KEY_SHARES, "[]")
        try {
            val jsonArray = JSONArray(sharesJson)
            val newObj = JSONObject().apply {
                put("ip", ip)
                put("share", share)
                put("user", user)
                put("encryptedPass", PrivateCredentials.encrypt(pass))
            }
            jsonArray.put(newObj)
            prefs.edit { putString(KEY_SHARES, jsonArray.toString()) }
            refreshWithCurrentFocus()
        } catch (e: Exception) {
            android.util.Log.w("SMB", "Cannot save share: ${e.javaClass.simpleName}")
        }
    }

    private fun showAddSmbDialog() {
        val activity = activity ?: return
        val view = LayoutInflater.from(activity).inflate(R.layout.dialog_add_smb, null)
        val editIp = view.findViewById<EditText>(R.id.edit_ip)
        val editShare = view.findViewById<EditText>(R.id.edit_share_name)
        val editUser = view.findViewById<EditText>(R.id.edit_username)
        val editPass = view.findViewById<EditText>(R.id.edit_password)

        setupTvEditText(editIp)
        setupTvEditText(editShare)
        setupTvEditText(editUser)
        setupTvEditText(editPass)

        val dialog = AlertDialog.Builder(activity, android.R.style.Theme_DeviceDefault_Dialog_Alert)
            .setTitle("Add SMB Share")
            .setIcon(R.drawable.ic_add_network)
            .setView(view)
            .create()

        // Create a horizontal layout for buttons
        val buttonRow = android.widget.LinearLayout(activity).apply {
            orientation = android.widget.LinearLayout.HORIZONTAL
            gravity = android.view.Gravity.CENTER
            setPadding(16, 16, 16, 16)
        }

        fun createBtn(text: String, onClick: () -> Unit) = android.widget.Button(activity).apply {
            this.text = text
            setOnClickListener {
                onClick()
                dialog.dismiss()
            }
            layoutParams = android.widget.LinearLayout.LayoutParams(0, android.widget.LinearLayout.LayoutParams.WRAP_CONTENT, 1.0f)
            isFocusable = true
        }

        buttonRow.addView(createBtn("Scan Shares") {
            val ip = editIp.text.toString().trim()
            val user = editUser.text.toString().trim()
            val pass = editPass.text.toString()
            if (ip.isNotEmpty()) {
                scanSharesOnIp(ip, user, pass)
            } else {
                scanNetworkForSmb(user, pass)
            }
        })
        buttonRow.addView(createBtn("Add") {
            val ip = editIp.text.toString().trim()
            val share = editShare.text.toString().trim().removePrefix("/").removeSuffix("/")
            val user = editUser.text.toString().trim()
            val pass = editPass.text.toString()
            if (ip.isNotEmpty() && share.isNotEmpty()) {
                saveSmbShare(ip, share, user, pass)
            } else {
                Toast.makeText(activity, "IP and Share Name are required", Toast.LENGTH_SHORT).show()
            }
        })

        // Add a helper hint
        val hintView = android.widget.TextView(activity).apply {
            text = "Click 'Scan Shares' after entering IP to see all folders."
            textSize = 12f
            setPadding(16, 0, 16, 0)
            gravity = android.view.Gravity.CENTER
        }
        (view as? android.view.ViewGroup)?.addView(hintView)
        (view as? android.view.ViewGroup)?.addView(buttonRow)
        dialog.show()
    }

    private fun scanSharesOnIp(ip: String, user: String, pass: String) {
        val activity = activity ?: return
        val loadingToast = Toast.makeText(activity, "Scanning shares on $ip...", Toast.LENGTH_SHORT)
        loadingToast.show()

        Thread {
            try {
                val cleanIp = ip.removeSuffix("/")
                val uri = "smb://$cleanIp/"
                
                // Use CIFSContext with credentials instead of embedding them in the URL
                val context = if (user.isNotEmpty()) {
                    SmbContext.getWithCredentials(user = user, pass = pass)
                } else {
                    SmbContext.get()
                }

                val server = SmbFile(uri, context)
                val shares = try {
                    server.listFiles() ?: emptyArray()
                } catch (e: Exception) {
                    if (user.isNotEmpty()) {
                         // Fallback to anonymous if credentials failed
                         SmbFile(uri, SmbContext.get()).listFiles() ?: emptyArray()
                    } else throw e
                }
                
                val shareNames = shares
                    .map { it.name.removeSuffix("/") }
                    .filter { !it.endsWith("$") }
                    .toTypedArray()

                val shareItems = shareNames.map { name ->
                    BrowseItem(name, "", R.drawable.ic_network_music, true)
                }

                activity.runOnUiThread {
                    loadingToast.cancel()
                    if (shareNames.isEmpty()) {
                        Toast.makeText(activity, "No public shares found on $ip.", Toast.LENGTH_LONG).show()
                        return@runOnUiThread
                    }

                    showBrowserDialog("Select Share on $ip", BrowseAdapter(activity, shareItems), { which ->
                        saveSmbShare(ip, shareNames[which], user, pass)
                    }, onBack = { showAddSmbDialog() })
                }
            } catch (e: Exception) {
                android.util.Log.w("SMB", "Share discovery failed: ${e.javaClass.simpleName}")
                activity.runOnUiThread {
                    if (activity.isFinishing || activity.isDestroyed) return@runOnUiThread
                    loadingToast.cancel()
                    AlertDialog.Builder(activity, android.R.style.Theme_DeviceDefault_Dialog_Alert)
                        .setTitle("Scan Failed")
                        .setMessage("Could not connect to $ip.\nDetails: ${e.localizedMessage ?: "Unknown error"}\n\nNote: Many modern PCs require a Username and Password to list shares.")
                        .setPositiveButton("Enter Credentials") { _, _ ->
                            showCredentialsDialog(ip) 
                        }
                        .setNegativeButton("Back", { _, _ -> showAddSmbDialog() })
                        .show()
                }
            }
        }.start()
    }

    private fun loadConfiguredLocalFolders(adapter: ArrayObjectAdapter) {
        val settings = requireContext().getSharedPreferences(PREFS_SETTINGS, Context.MODE_PRIVATE)
        val foldersJson = settings.getString(KEY_MUSIC_FOLDERS, "[]")
        try {
            val jsonArray = JSONArray(foldersJson)
            for (i in 0 until jsonArray.length()) {
                val obj = jsonArray.getJSONObject(i)
                val rawName = obj.getString("name")
                val cleanName = if (rawName.contains(":")) rawName.substringAfterLast(":") else rawName
                adapter.add(createMediaItem(cleanName, "Local Folder", obj.getString("uri")))
            }
        } catch (e: Exception) {}
    }

    private fun updateControlsRow() {
        controlsAdapter.clear()
        val activity = activity as? MainActivity
        val controller = activity?.getController()
        
        val currentItem = controller?.currentMediaItem
        val isPlaying = controller?.isPlaying == true

        var title = "Nothing Playing"
        var subtitle = ""
        if (currentItem != null) {
            // Same track/artist resolution as the full-screen Now Playing activity.
            val info = TrackInfoResolver.resolve(controller, PlaybackService.icyInfo)
            title = info.track
            subtitle = if (DlnaPlayback.isDlna(controller)) {
                listOf(DlnaPlayback.SHORT_MESSAGE, info.artist)
                    .filter { it.isNotBlank() }
                    .joinToString(" · ")
            } else {
                info.artist
            }
        }

        val nowPlayingId = if (isPlaying) "action:NOW_PLAYING:$title" else "action:NOW_PAUSED:$title"
        controlsAdapter.add(
            MediaItem.Builder()
                .setMediaId(nowPlayingId)
                .setMediaMetadata(
                    MediaMetadata.Builder()
                        .setTitle("NOW: $title")
                        .setSubtitle(subtitle)
                        .build()
                )
                .build()
        )

        // Add Resume Last Played if enabled and nothing is actively playing.
        // Show the card both when the queue is empty (fresh session / service killed)
        // and when items exist but are not playing (paused or playlist ended).
        val resumeVisible = isResumeEnabled() && (controller == null ||
                controller.mediaItemCount == 0 ||
                (!controller.isPlaying && controller.playbackState != androidx.media3.common.Player.STATE_BUFFERING))
        if (resumeVisible) {
            val settings = requireContext().getSharedPreferences(PREFS_SETTINGS, Context.MODE_PRIVATE)
            val lastUri = settings.getString("last_played_uri", null)
            if (lastUri != null) {
                val lastTitle = settings.getString("last_played_title", "Last Played") ?: "Last Played"
                controlsAdapter.add(createActionItem("Resume Last Played", lastTitle))
            }
        }
    }

    private fun scanIfSourcesChanged() {
        if (!isAutoScanEnabled()) return
        val ctx = context ?: return
        val sources = ctx.getSharedPreferences(PREFS_SETTINGS, Context.MODE_PRIVATE).getString(KEY_MUSIC_FOLDERS, null) to
            ctx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).getString(KEY_SHARES, null)
        if (sources != scannedSources) {
            scannedSources = sources
            updatePlaylistRow()
        }
    }

    private fun updatePlaylistRow(manual: Boolean = false) {
        if (!::playlistAdapter.isInitialized) return
        playlistAdapter.clear()
        // Bump the generation so any in-flight background threads from a previous
        // call see the change and drop their results (BUG-3).
        val myGeneration = ++playlistScanGeneration

        val context = context?.applicationContext ?: return

        // Scan Local Folders for Playlists
        val settings = context.getSharedPreferences(PREFS_SETTINGS, Context.MODE_PRIVATE)
        val foldersJson = settings.getString(KEY_MUSIC_FOLDERS, "[]")
        val shares = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).getString(KEY_SHARES, "[]")
        Thread({
            val folders = ArrayDeque<String>()
            val visited = mutableSetOf<String>()
            val found = linkedMapOf<String, MediaItem>()
            var failures = 0
            try {
                val roots = JSONArray(foldersJson)
                for (i in 0 until roots.length()) folders.add(roots.getJSONObject(i).getString("uri"))
                val profiles = JSONArray(shares)
                for (i in 0 until profiles.length()) {
                    val profile = profiles.getJSONObject(i)
                    folders.add("smb://${profile.getString("ip")}/${profile.getString("share")}/")
                }
                while (folders.isNotEmpty() && myGeneration == playlistScanGeneration) {
                    val folder = folders.removeLast()
                    if (!visited.add(folder)) continue
                    try {
                        listScanChildren(context, folder) { name, path, directory ->
                            if (directory) folders.add(path)
                            else if (PlaylistParser.isPlaylistName(name)) {
                                val kind = if (SmbUris.isSmb(path)) "SMB Playlist" else "Local Playlist"
                                found[path] = createMediaItem(name, kind, path)
                            }
                        }
                    } catch (_: Exception) { failures++ }
                }
            } catch (_: Exception) { failures++ }
            activity?.runOnUiThread {
                if (myGeneration != playlistScanGeneration || view == null) return@runOnUiThread
                playlistAdapter.addAll(0, found.values)
                if (manual) {
                    val missing = if (failures > 0) "; $failures folders unavailable" else ""
                    Toast.makeText(context, "Playlist scan finished: ${found.size} found$missing", Toast.LENGTH_SHORT).show()
                }
            }
        }, "playlist-scan").start()
    }

    private fun listScanChildren(context: Context, folder: String, visit: (String, String, Boolean) -> Unit) {
        when {
            folder.startsWith("file://") -> {
                val dir = java.io.File(folder.toUri().path ?: return)
                val children = dir.listFiles() ?: throw java.io.IOException("Folder unavailable")
                for (child in children) visit(child.name, Uri.fromFile(child.canonicalFile).toString(), child.isDirectory)
            }
            SmbUris.isSmb(folder) -> {
                SmbFile(folder, SmbContext.getContextForUri(folder)).use { dir ->
                    for (child in dir.listFiles()) child.use { visit(it.name, it.path, it.isDirectory) }
                }
            }
            folder.startsWith("content://") -> {
                val root = folder.toUri()
                val id = if (root.pathSegments.size == 2) android.provider.DocumentsContract.getTreeDocumentId(root)
                    else android.provider.DocumentsContract.getDocumentId(root)
                val children = android.provider.DocumentsContract.buildChildDocumentsUriUsingTree(root, id)
                val columns = arrayOf(android.provider.DocumentsContract.Document.COLUMN_DISPLAY_NAME,
                    android.provider.DocumentsContract.Document.COLUMN_DOCUMENT_ID,
                    android.provider.DocumentsContract.Document.COLUMN_MIME_TYPE)
                val cursor = context.contentResolver.query(children, columns, null, null, null)
                    ?: throw java.io.IOException("Folder unavailable")
                cursor.use {
                    while (it.moveToNext()) {
                        val child = android.provider.DocumentsContract.buildDocumentUriUsingTree(root, it.getString(1))
                        visit(it.getString(0), child.toString(), it.getString(2) == android.provider.DocumentsContract.Document.MIME_TYPE_DIR)
                    }
                }
            }
        }
    }

    private fun observePlaybackState() {
        val activity = activity as? MainActivity
        val checkController = object : Runnable {
            override fun run() {
                val controller = activity?.getController()
                if (controller != null && controller.isConnected) {
                    // Store the listener so it can be removed in onDestroyView (BUG-1).
                    // Playlist contents do not change with playback state: an earlier
                    // version also called updatePlaylistRow() here, which cleared and
                    // re-scanned every configured music folder on every player event
                    // (play/pause/buffer/ICY update), dropping focus from the row and
                    // walking the filesystem in the background during playback.
                    val listener = object : androidx.media3.common.Player.Listener {
                        override fun onEvents(player: androidx.media3.common.Player, events: androidx.media3.common.Player.Events) {
                            updateControlsRow()
                        }
                    }
                    playerListener = listener
                    controller.addListener(listener)
                    updateControlsRow()

                    // Auto-resume if enabled and playback is not already active.
                    // Two cases:
                    //  1. No items in queue (service was killed / fresh session) → full
                    //     restore from persisted prefs.
                    //  2. Items exist but player is paused in STATE_READY (service
                    //     survived a HOME press) → just resume in-place.
                    //
                    // Both wait for the USB DAC permission dialog the service
                    // raises at start: resuming first configured the track
                    // without the usbdevfs driver (fallback path) and Now Playing
                    // opened over the still-unanswered dialog. The state is
                    // re-read when the wait ends, since it may have changed.
                    if (isResumeEnabled() && !hasAttemptedResume && !resumeAwaitingUsbPermission) {
                        resumeAwaitingUsbPermission = true
                        PlaybackService.runWhenUsbPermissionSettled {
                            resumeAwaitingUsbPermission = false
                            if (isAdded && view != null && controller.isConnected && !hasAttemptedResume) {
                                autoResume(controller)
                            }
                        }
                    }
                } else {
                    view?.postDelayed(this, 500)
                }
            }
        }
        view?.post(checkController)
    }

    private fun autoResume(controller: androidx.media3.session.MediaController) {
        when {
            controller.mediaItemCount == 0 -> {
                hasAttemptedResume = true
                resumeLastPlayed()
            }
            // Items already queued but not playing — resume in
            // place. STATE_BUFFERING is included so a stream that
            // is re-buffering after the app relaunches still gets
            // resumed instead of being left dead in the queue.
            controller.playbackState == androidx.media3.common.Player.STATE_IDLE -> {
                // Items queued but the player is idle (e.g. the
                // radio station errored and the service's
                // reconnect attempts ended there). Give it a
                // fresh prepare+play instead of leaving it dead.
                hasAttemptedResume = true
                controller.prepare()
                controller.play()
                startActivity(android.content.Intent(requireContext(), NowPlayingActivity::class.java))
            }
            !controller.isPlaying &&
            controller.playbackState != androidx.media3.common.Player.STATE_ENDED -> {
                hasAttemptedResume = true
                controller.play()
                startActivity(android.content.Intent(requireContext(), NowPlayingActivity::class.java))
            }
        }
    }

    private fun createActionItem(title: String, description: String): MediaItem {
        return MediaItem.Builder()
            .setMediaId("action:$title")
            .setMediaMetadata(
                MediaMetadata.Builder()
                    .setTitle(title)
                    .setSubtitle(description)
                    .build()
            )
            .build()
    }

    private fun createMediaItem(
        title: String,
        artist: String,
        uri: String,
        mediaId: String? = null,
        startMs: Long = 0,
        endMs: Long = androidx.media3.common.C.TIME_UNSET,
        trackNumber: Int? = null,
        discNumber: Int? = null,
        artwork: ByteArray? = null
    ): MediaItem {
        val metadataBuilder = MediaMetadata.Builder()
            .setTitle(title)
            .setTrackNumber(trackNumber)
            .setDiscNumber(discNumber)
        
        if (artist.isNotEmpty()) {
            metadataBuilder.setArtist(artist)
        }
        artwork?.let {
            metadataBuilder.setArtworkData(it, MediaMetadata.PICTURE_TYPE_FRONT_COVER)
        }

        val builder = MediaItem.Builder()
            .setMediaId(mediaId ?: uri)
            .setUri(uri.toUri())
            .setMimeType(getMimeType(uri))
            .setMediaMetadata(metadataBuilder.build())

        if (startMs > 0 || endMs != androidx.media3.common.C.TIME_UNSET) {
            val clip = MediaItem.ClippingConfiguration.Builder()
                .setStartPositionMs(startMs)
            if (endMs != androidx.media3.common.C.TIME_UNSET) {
                clip.setEndPositionMs(endMs)
            }
            builder.setClippingConfiguration(clip.build())
        }

        return builder.build()
    }

    private fun getMimeType(uri: String): String? = PlaylistParser.mimeTypeFor(uri)

    private fun setupEventListeners() {
        onItemViewClickedListener = OnItemViewClickedListener { _, item, _, row ->
            if (item is MediaItem) {
                if (item.mediaId.startsWith("action:")) {
                    handleAction(item.mediaId)
                } else if (row is ListRow && row.headerItem.id == 6L) { // Playlists
                    if (item.mediaId.startsWith("smb://")) {
                        // Use the share's own credentials: SmbContext.get() is the
                        // anonymous base context, so an authenticated share failed here.
                        val file = SmbFile(item.mediaId, SmbContext.getContextForUri(item.mediaId))
                        addSmbToPlaylist(file, replace = true)
                    } else if (item.mediaId.startsWith("content://")) {
                        addLocalToPlaylist(item.mediaId, item.mediaMetadata.title.toString(), replace = true)
                    } else if (item.mediaId.startsWith("file://")) {
                        val file = java.io.File(item.mediaId.toUri().path ?: "")
                        addFilesToPlaylist(file, replace = true)
                    }
                } else if (item.mediaId.startsWith("smb://")) {
              if (item.mediaId.endsWith("/")) {
                        browseSmbDirectory(item.mediaId)
                    } else {
                        // It's an SMB file, play it or show options
                        handleSmbSelection(item.mediaId)
                    }
                } else if (item.mediaId.startsWith("content://") || item.mediaId.startsWith("file://")) {
                    if (item.mediaId.startsWith("file://")) {
                        browseFileStorage(item.mediaId.toUri().path ?: "")
                    } else {
                        browseLocalDirectory(item.mediaId)
                    }
                } else if (row is ListRow) {
                    val activity = activity as? MainActivity
                    activity?.getController()?.let { controller ->
                        val adapter = row.adapter as ArrayObjectAdapter
                        val mediaItems = mutableListOf<MediaItem>()
                        var startIndex = 0
                        for (i in 0 until adapter.size()) {
                            val mediaItem = adapter.get(i) as MediaItem
                            if (!mediaItem.mediaId.startsWith("action:")) {
                                mediaItems.add(mediaItem)
                                if (mediaItem == item) {
                                    startIndex = mediaItems.size - 1
                                }
                            }
                        }
                        if (mediaItems.isNotEmpty()) {
                            controller.setMediaItems(mediaItems, startIndex, 0)
                            controller.prepare()
                            controller.play()
                            
                            val intent = android.content.Intent(requireContext(), NowPlayingActivity::class.java)
                            startActivity(intent)
                        }
                    }
                }
            }
        }
    }

    private fun browseSmbDirectory(uri: String) {
        val context = activity ?: return
        if (context.isFinishing || context.isDestroyed) return
        
        val loadingToast = Toast.makeText(context, "Accessing network share...", Toast.LENGTH_SHORT)
        loadingToast.show()

        Thread {
            try {
                val dir = SmbFile(uri, SmbContext.getContextForUri(uri))
                val files = try {
                    dir.listFiles() ?: emptyArray()
                } catch (e: Exception) {
                    // Surface the real error — "folder empty" was masking auth/connection failures
                    activity?.runOnUiThread {
                        loadingToast.cancel()
                        AlertDialog.Builder(context, android.R.style.Theme_DeviceDefault_Dialog_Alert)
                            .setTitle("SMB Error")
                            .setMessage("Could not list directory:\n${e.localizedMessage ?: e.javaClass.simpleName}\n\nCheck credentials and that the share is accessible.")
                            .setPositiveButton("OK", null)
                            .show()
                    }
                    return@Thread
                }

                // Sort: folders first, then files, case-insensitive
                val filteredFiles = files.filter { 
                    if (it.isDirectory()) {
                        !it.name.startsWith(".") && !it.name.contains("thumbnail", ignoreCase = true)
                    } else {
                        isPlayable(it.name)
                    }
                }
                val sortedFiles = filteredFiles.sortedWith(compareBy({ !it.isDirectory() }, { it.name.lowercase() }))
                val browseItems = sortedFiles.map { 
                    val isDir = it.isDirectory()
                    val icon = if (isDir) R.drawable.ic_folder 
                              else if (it.name.lowercase().endsWith(".m3u") || it.name.lowercase().endsWith(".m3u8") || it.name.lowercase().endsWith(".pls") || it.name.lowercase().endsWith(".cue")) R.drawable.ic_playlist
                              else R.drawable.ic_audio
                    BrowseItem(it.name, it.path, icon, isDir)
                }

                activity?.runOnUiThread {
                    if (activity?.isFinishing == true) return@runOnUiThread
                    loadingToast.cancel()
                    
                    if (browseItems.isEmpty()) {
                        Toast.makeText(context, "This folder is empty or inaccessible.", Toast.LENGTH_SHORT).show()
                        return@runOnUiThread
                    }

                    showBrowserDialog(dir.name.removeSuffix("/"), BrowseAdapter(context, browseItems), { which ->
                        val item = browseItems[which]
                        if (item.isDirectory) browseSmbDirectory(item.path) else handleSmbSelection(item.path)
                    }, { // Add All
                        addSmbToPlaylist(dir, replace = false)
                    }, { // Replace
                        addSmbToPlaylist(dir, replace = true)
                    }, { // Long click
                        which -> handleSmbSelection(browseItems[which].path)
                    }, { // onBack: up one folder; at the share root, just close
                        val depth = dir.path.removePrefix("smb://").split('/').count { it.isNotEmpty() }
                        val parent = dir.parent
                        if (depth > 2 && parent != null) {   // host + share = the share root
                            browseSmbDirectory(parent)
                        }
                    })
                }
            } catch (e: Exception) {
                android.util.Log.w("SMB", "Directory listing failed: ${e.javaClass.simpleName}")
                activity?.runOnUiThread {
                    val activity = activity ?: return@runOnUiThread
                    loadingToast.cancel()
                    AlertDialog.Builder(activity, android.R.style.Theme_DeviceDefault_Dialog_Alert)
                        .setTitle("SMB Error")
                        .setMessage("Failed to browse: ${e.localizedMessage}")
                        .setPositiveButton("OK", null)
                        .show()
                }
            }
        }.start()
    }

    /** [history] = the folders above this one, outermost first, so Back can go up (SAF has no parent URI). */
    private fun browseLocalDirectory(uriString: String, history: List<String> = emptyList()) {
        val context = activity ?: return
        val uri = uriString.toUri()
        val loadingToast = Toast.makeText(context, "Scanning folder...", Toast.LENGTH_SHORT)
        loadingToast.show()

        Thread {
            try {
                val treeId = android.provider.DocumentsContract.getTreeDocumentId(uri)
                val authority = uri.authority ?: return@Thread
                val treeUri = android.provider.DocumentsContract.buildTreeDocumentUri(authority, treeId)
                val docId = try {
                    android.provider.DocumentsContract.getDocumentId(uri)
                } catch (e: Exception) {
                    treeId
                }
                val childrenUri = android.provider.DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, docId)
                
                val projection = arrayOf(
                    android.provider.DocumentsContract.Document.COLUMN_DOCUMENT_ID,
                    android.provider.DocumentsContract.Document.COLUMN_DISPLAY_NAME,
                    android.provider.DocumentsContract.Document.COLUMN_MIME_TYPE
                )
                
                val cursor = context.contentResolver.query(childrenUri, projection, null, null, null)
                val items = mutableListOf<BrowseItem>()

                cursor?.use {
                    val idCol = it.getColumnIndexOrThrow(android.provider.DocumentsContract.Document.COLUMN_DOCUMENT_ID)
                    val nameCol = it.getColumnIndexOrThrow(android.provider.DocumentsContract.Document.COLUMN_DISPLAY_NAME)
                    val mimeCol = it.getColumnIndexOrThrow(android.provider.DocumentsContract.Document.COLUMN_MIME_TYPE)
                    
                    while (it.moveToNext()) {
                        val id = it.getString(idCol)
                        val name = it.getString(nameCol)
                        val mime = it.getString(mimeCol)
                        val isDir = mime == android.provider.DocumentsContract.Document.MIME_TYPE_DIR
                        
                        if (isDir) {
                            // Filter thumbnails and hidden folders
                            if (name.startsWith(".") || name.contains("thumbnail", ignoreCase = true)) continue
                            
                            // Only add if it contains music/playlists/cues or subfolders
                            if (hasPlayableContent(context, treeUri, id)) {
                                items.add(BrowseItem(name, android.provider.DocumentsContract.buildDocumentUriUsingTree(treeUri, id).toString(), R.drawable.ic_folder, true))
                            }
                        } else if (isPlayable(name)) {
                            val icon = if (name.lowercase().endsWith(".m3u") || name.lowercase().endsWith(".m3u8") || name.lowercase().endsWith(".pls") || name.lowercase().endsWith(".cue")) R.drawable.ic_playlist else R.drawable.ic_audio
                            items.add(BrowseItem(name, android.provider.DocumentsContract.buildDocumentUriUsingTree(treeUri, id).toString(), icon, false))
                        }
                    }
                }

                // Sort: folders first
                val sortedItems = items.sortedWith(compareBy({ !it.isDirectory }, { it.name.lowercase() }))

                activity?.runOnUiThread {
                    loadingToast.cancel()
                    if (sortedItems.isEmpty()) {
                        Toast.makeText(context, "No playable files found.", Toast.LENGTH_SHORT).show()
                        return@runOnUiThread
                    }

                    showBrowserDialog("Browse Folder", BrowseAdapter(context, sortedItems), { which ->
                        val item = sortedItems[which]
                        if (item.isDirectory) browseLocalDirectory(item.path, history + uriString) else handleLocalSelection(item.path, item.name, false)
                    }, { // Add All
                        addLocalToPlaylist(uriString, "Current Folder", replace = false)
                    }, { // Replace
                        addLocalToPlaylist(uriString, "Current Folder", replace = true)
                    }, { // Long click
                        which -> sortedItems[which].let { handleLocalSelection(it.path, it.name, it.isDirectory) }
                    }, { // onBack: up one folder; at the folder the user picked, just close
                        if (history.isNotEmpty()) browseLocalDirectory(history.last(), history.dropLast(1))
                    })
                }
            } catch (e: Exception) {
                e.printStackTrace()
                activity?.runOnUiThread {
                    loadingToast.cancel()
                    Toast.makeText(context, "Error: ${e.message}", Toast.LENGTH_SHORT).show()
                }
            }
        }.start()
    }

    private fun showBrowserDialog(title: String, adapter: android.widget.ListAdapter, onItemClick: (Int) -> Unit, onAddAll: (() -> Unit)? = null, onReplace: (() -> Unit)? = null, onLongClick: ((Int) -> Unit)? = null, onBack: (() -> Unit)? = null) {
        val activity = activity ?: return
        val builder = AlertDialog.Builder(activity, android.R.style.Theme_DeviceDefault_Dialog_Alert)
            .setTitle(title)

        val dialogView = android.widget.LinearLayout(activity).apply {
            orientation = android.widget.LinearLayout.VERTICAL
            setPadding(16, 16, 16, 16)
        }

        val listView = android.widget.ListView(activity).apply {
            this.adapter = adapter
            descendantFocusability = android.view.ViewGroup.FOCUS_BLOCK_DESCENDANTS
            layoutParams = android.widget.LinearLayout.LayoutParams(
                android.widget.LinearLayout.LayoutParams.MATCH_PARENT,
                0, 1.0f
            )
        }
        dialogView.addView(listView)

        val buttonRow = android.widget.LinearLayout(activity).apply {
            orientation = android.widget.LinearLayout.HORIZONTAL
            gravity = android.view.Gravity.CENTER
            layoutParams = android.widget.LinearLayout.LayoutParams(
                android.widget.LinearLayout.LayoutParams.MATCH_PARENT,
                android.widget.LinearLayout.LayoutParams.WRAP_CONTENT
            )
        }

        val dialog = builder.setView(dialogView).create()

        fun createBtn(text: String, onClick: () -> Unit) = android.widget.Button(activity).apply {
            this.text = text
            setOnClickListener {
                onClick()
                dialog.dismiss()
            }
            layoutParams = android.widget.LinearLayout.LayoutParams(0, android.widget.LinearLayout.LayoutParams.WRAP_CONTENT, 1.0f)
            isFocusable = true
        }

        if (onBack != null) {
            buttonRow.addView(createBtn("Back") { 
                dialog.dismiss() 
                onBack.invoke()
            })
        }
        if (onAddAll != null) buttonRow.addView(createBtn("Add All") { onAddAll() })
        if (onReplace != null) buttonRow.addView(createBtn("Replace All") { onReplace() })

        if (buttonRow.childCount > 0) {
            dialogView.addView(buttonRow)
        }

        listView.setOnItemClickListener { _, _, which, _ ->
            onItemClick(which)
            dialog.dismiss()
        }

        if (onLongClick != null) {
            listView.setOnItemLongClickListener { _, _, which, _ ->
                onLongClick(which)
                dialog.dismiss()
                true
            }
        }

        if (onBack != null) {
            // Remote/phone Back goes up one level, like the dialog's Back button. Back
            // cancels the dialog on every API level (incl. predictive back on 16+, where
            // key listeners never see KEYCODE_BACK); the buttons dismiss(), not cancel().
            dialog.setCanceledOnTouchOutside(false)
            dialog.setOnCancelListener { onBack() }
        }

        dialog.show()
    }

    private fun handleLocalSelection(uriString: String, name: String, directory: Boolean? = null) {
        val context = activity ?: return
        val items = listOf(
            DialogOptionItem("Add to current playlist", R.drawable.ic_queue_music),
            DialogOptionItem("Replace current playlist", R.drawable.ic_playlist)
        )
        val adapter = DialogOptionAdapter(context, items)
        
        AlertDialog.Builder(context, android.R.style.Theme_DeviceDefault_Dialog_Alert)
            .setTitle(name)
            .setAdapter(adapter) { _, which ->
                if (uriString.startsWith("file://")) {
                    val file = java.io.File(uriString.toUri().path ?: "")
                    addFilesToPlaylist(file, which == 1)
                } else {
                    addLocalToPlaylist(uriString, name, which == 1, directory)
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun addLocalToPlaylist(uriString: String, name: String, replace: Boolean, directory: Boolean? = null) {
        val context = activity ?: return
        val mainActivity = activity as? MainActivity
        val controller = mainActivity?.getController() ?: return
        val rootUri = uriString.toUri()

        Thread {
            val itemsToAdd = mutableListOf<MediaItem>()
            
            fun scanRecursive(uri: Uri, isDir: Boolean, displayName: String) {
                if (isDir) {
                    try {
                        val treeId = android.provider.DocumentsContract.getTreeDocumentId(uri)
                        val authority = uri.authority ?: return
                        val treeUri = android.provider.DocumentsContract.buildTreeDocumentUri(authority, treeId)
                        val docId = try {
                            android.provider.DocumentsContract.getDocumentId(uri)
                        } catch (e: Exception) {
                            treeId
                        }
                        val childrenUri = android.provider.DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, docId)
                        val projection = arrayOf(
                            android.provider.DocumentsContract.Document.COLUMN_DOCUMENT_ID,
                            android.provider.DocumentsContract.Document.COLUMN_DISPLAY_NAME,
                            android.provider.DocumentsContract.Document.COLUMN_MIME_TYPE
                        )
                        // (uri, isDir, name) — collected first so the folder is walked in
                        // file-name order; the provider's cursor order is unspecified.
                        val children = mutableListOf<Triple<Uri, Boolean, String>>()
                        context.contentResolver.query(childrenUri, projection, null, null, null)?.use { cursor ->
                            val idCol = cursor.getColumnIndexOrThrow(android.provider.DocumentsContract.Document.COLUMN_DOCUMENT_ID)
                            val nameCol = cursor.getColumnIndexOrThrow(android.provider.DocumentsContract.Document.COLUMN_DISPLAY_NAME)
                            val mimeCol = cursor.getColumnIndexOrThrow(android.provider.DocumentsContract.Document.COLUMN_MIME_TYPE)
                            while (cursor.moveToNext()) {
                                val childId = cursor.getString(idCol)
                                val childName = cursor.getString(nameCol) ?: continue
                                val childMime = cursor.getString(mimeCol)
                                val childUri = android.provider.DocumentsContract.buildDocumentUriUsingTree(treeUri, childId)
                                children.add(Triple(childUri, childMime == android.provider.DocumentsContract.Document.MIME_TYPE_DIR, childName))
                            }
                        }
                        val (dirs, files) = NaturalOrder.sortChildren(children, { it.second }, { it.third })
                            .partition { it.second }
                        val folderStart = itemsToAdd.size
                        files.forEach { (childUri, _, childName) -> scanRecursive(childUri, false, childName) }
                        if (files.none { NaturalOrder.isListFile(it.third) }) NaturalOrder.applyTagOrder(itemsToAdd, folderStart)
                        dirs.forEach { (childUri, _, childName) -> scanRecursive(childUri, true, childName) }
                    } catch (e: Exception) {
                        // Fallback if buildChildDocumentsUriUsingTree fails (might not be a tree URI)
                        if (isPlayable(displayName)) {
                            val meta = MetadataUtils.getMetadata(context, uri)
                            itemsToAdd.add(createMediaItem(meta.title ?: displayName, meta.artist ?: "", uri.toString(), artwork = meta.artwork))
                        }
                    }
                } else if (isPlayable(displayName)) {
                    val lower = displayName.lowercase()
                    if (lower.endsWith(".m3u") || lower.endsWith(".m3u8")) {
                        val basePath = uri.toString().substringBeforeLast("%2F")
                        val parsed = mainActivity.parseM3u(uri, basePath)
                        if (parsed.isNotEmpty()) {
                            itemsToAdd.addAll(parsed)
                        } else {
                            val meta = MetadataUtils.getMetadata(context, uri)
                            itemsToAdd.add(createMediaItem(meta.title ?: displayName, meta.artist ?: "", uri.toString(), artwork = meta.artwork))
                        }
                    } else if (lower.endsWith(".cue")) {
                        val basePath = uri.toString().substringBeforeLast("%2F")
                        val parsed = mainActivity.parseCue(uri) // parseCue doesn't take basePath in MainFragment currently, let's check
                        if (parsed.isNotEmpty()) {
                            itemsToAdd.addAll(parsed)
                        } else {
                            val meta = MetadataUtils.getMetadata(context, uri)
                            itemsToAdd.add(createMediaItem(meta.title ?: displayName, meta.artist ?: "", uri.toString(), artwork = meta.artwork))
                        }
                    } else if (lower.endsWith(".pls")) {
                        val basePath = uri.toString().substringBeforeLast("%2F")
                        val parsed = mainActivity.parsePls(uri, basePath)
                        if (parsed.isNotEmpty()) {
                            itemsToAdd.addAll(parsed)
                        } else {
                            val meta = MetadataUtils.getMetadata(context, uri)
                            itemsToAdd.add(createMediaItem(meta.title ?: displayName, meta.artist ?: "", uri.toString(), artwork = meta.artwork))
                        }
                    } else {
                        val meta = MetadataUtils.getMetadata(context, uri)
                        itemsToAdd.add(createMediaItem(meta.title ?: displayName, meta.artist ?: "", uri.toString(), trackNumber = meta.trackNumber, discNumber = meta.discNumber, artwork = meta.artwork))
                    }
                }
            }

            // Check if it's a directory first
            val isInitialDir = directory ?: try {
                (android.provider.DocumentsContract.isTreeUri(rootUri) && rootUri.pathSegments.size == 2) ||
                context.contentResolver.getType(rootUri) == android.provider.DocumentsContract.Document.MIME_TYPE_DIR
            } catch (e: Exception) { false }
            
            val lowerName = name.lowercase()
            if (lowerName.endsWith(".m3u") || lowerName.endsWith(".m3u8")) {
                val basePath = rootUri.toString().substringBeforeLast("%2F")
                val parsed = mainActivity.parseM3u(rootUri, basePath)
                if (parsed.isNotEmpty()) {
                    itemsToAdd.addAll(parsed)
                } else {
                    val meta = MetadataUtils.getMetadata(context, rootUri)
                    itemsToAdd.add(createMediaItem(meta.title ?: name, meta.artist ?: "", rootUri.toString(), artwork = meta.artwork))
                }
            } else if (lowerName.endsWith(".cue")) {
                val parsed = mainActivity.parseCue(rootUri)
                if (parsed.isNotEmpty()) {
                    itemsToAdd.addAll(parsed)
                } else {
                    val meta = MetadataUtils.getMetadata(context, rootUri)
                    itemsToAdd.add(createMediaItem(meta.title ?: name, meta.artist ?: "", rootUri.toString(), artwork = meta.artwork))
                }
            } else if (lowerName.endsWith(".pls")) {
                val basePath = rootUri.toString().substringBeforeLast("%2F")
                val parsed = mainActivity.parsePls(rootUri, basePath)
                if (parsed.isNotEmpty()) {
                    itemsToAdd.addAll(parsed)
                } else {
                    itemsToAdd.add(createMediaItem(name, "", rootUri.toString()))
                }
            } else if (isInitialDir) {
                scanRecursive(rootUri, true, name)
            } else {
                // A single file picked from a SAF folder: read its tags like the
                // per-file branch above, instead of queueing it with no metadata.
                val meta = MetadataUtils.getMetadata(context, rootUri)
                itemsToAdd.add(
                    createMediaItem(
                        meta.title ?: name, meta.artist ?: "", uriString,
                        trackNumber = meta.trackNumber, discNumber = meta.discNumber
                    )
                )
            }

            activity?.runOnUiThread {
                if (itemsToAdd.isNotEmpty()) {
                    // Already in play order: folders are walked in natural file-name order,
                    // and playlist / CUE / ISO entries keep their own order. Re-sorting by
                    // title here put tagged tracks ("There is More to this World", no
                    // number) in alphabetical order instead of track order.
                    val sortedItems = itemsToAdd

                    if (replace) {
                        controller.setMediaItems(sortedItems)
                        controller.prepare()
                        controller.play()
                        if (!isAdded) return@runOnUiThread   // BUG-2: guard against detached fragment
                        val intent = android.content.Intent(requireContext(), NowPlayingActivity::class.java)
                        startActivity(intent)
                    } else {
                        controller.addMediaItems(sortedItems)
                        Toast.makeText(context, "Added ${sortedItems.size} items to playlist", Toast.LENGTH_SHORT).show()
                    }
                } else {
                    Toast.makeText(context, "No playable music files found.", Toast.LENGTH_SHORT).show()
                }
            }
        }.start()
    }

    private fun handleSmbSelection(uri: String) {
        val context = activity ?: return
        if (context.isFinishing) return

        val loadingToast = Toast.makeText(context, "Checking file info...", Toast.LENGTH_SHORT)
        loadingToast.show()

        Thread {
            try {
                val file = SmbFile(uri, SmbContext.getContextForUri(uri))
                val fileName = file.name.removeSuffix("/")

                activity?.runOnUiThread {
                    loadingToast.cancel()
                    if (activity?.isFinishing == true) return@runOnUiThread

                    val items = listOf(
                        DialogOptionItem("Add to current playlist", R.drawable.ic_queue_music),
                        DialogOptionItem("Replace current playlist", R.drawable.ic_playlist)
                    )
                    val adapter = DialogOptionAdapter(context, items)

                    AlertDialog.Builder(context, android.R.style.Theme_DeviceDefault_Dialog_Alert)
                        .setTitle(fileName)
                        .setAdapter(adapter) { _, which ->
                            addSmbToPlaylist(file, replace = (which == 1))
                        }
                        .setNegativeButton("Cancel", null)
                        .show()
                }
            } catch (e: Exception) {
                android.util.Log.w("SMB", "File selection failed: ${e.javaClass.simpleName}")
                activity?.runOnUiThread {
                    loadingToast.cancel()
                    Toast.makeText(context, "Error accessing file: ${e.message}", Toast.LENGTH_SHORT).show()
                }
            }
        }.start()
    }

    private fun addSmbToPlaylist(file: SmbFile, replace: Boolean) {
        val context = activity ?: return
        val loadingToast = Toast.makeText(context, "Processing...", Toast.LENGTH_SHORT)
        loadingToast.show()

        Thread {
            try {
                val mainActivity = activity as? MainActivity
                val itemsToAdd = mutableListOf<MediaItem>()
                
                // Ensure we use a context with credentials if needed for recursion
                val credentialContext = SmbContext.getContextForUri(file.path)

                fun scanRecursive(f: SmbFile) {
                    if (f.isDirectory()) {
                        // jcifs directory names end in '/', which avoids a round trip per child
                        f.listFiles()?.let { kids ->
                            NaturalOrder.sortChildren(kids.asList(), { it.name.endsWith("/") }, { it.name })
                                .forEach { scanRecursive(it) }
                        }
                    } else if (isPlayable(f.name)) {
                        val lower = f.name.lowercase()
                        if (lower.endsWith(".iso")) {
                            try {
                                val sacdAccess = SmbSacdRandomAccess(SmbFile(f.path, credentialContext))
                                val sacdResult = SacdSupport.buildTrackMediaItems(
                                    sacdAccess, SacdSupport.AREA_STEREO, null, f.path
                                )
                                sacdAccess.close()
                                sacdResult.onSuccess { android.util.Log.i("SacdAdd", "smb iso ${f.name} -> ${it.size} items") }
                                sacdResult.onFailure { android.util.Log.w("SacdAdd", "smb iso ${f.name} failed: ${it.javaClass.simpleName}") }
                                sacdResult.getOrNull()?.let { itemsToAdd.addAll(it) }
                            } catch (e: Exception) {
                                android.util.Log.w("SacdAdd", "smb iso ${f.name} threw ${e.javaClass.simpleName}")
                            }
                        } else if (lower.endsWith(".m3u") || lower.endsWith(".m3u8")) {
                            f.getInputStream().use { 
                                val parsed = mainActivity?.parseM3uFromStream(it, f.parent) ?: emptyList()
                                if (parsed.isNotEmpty()) {
                                    itemsToAdd.addAll(parsed)
                                } else {
                                    itemsToAdd.add(createMediaItem(f.name, "", f.path))
                                }
                            }
                        } else if (lower.endsWith(".cue")) {
                            f.getInputStream().use {
                                val parsed = mainActivity?.parseCueFromStream(it, f.parent) ?: emptyList()
                                if (parsed.isNotEmpty()) {
                                    itemsToAdd.addAll(parsed)
                                } else {
                                    itemsToAdd.add(createMediaItem(f.name, "", f.path))
                                }
                            }
                        } else if (lower.endsWith(".pls")) {
                            f.getInputStream().use { 
                                val parsed = mainActivity?.parsePlsFromStream(it, f.parent) ?: emptyList()
                                if (parsed.isNotEmpty()) {
                                    itemsToAdd.addAll(parsed)
                                } else {
                                    itemsToAdd.add(createMediaItem(f.name, "", f.path))
                                }
                            }
                        } else {
                            itemsToAdd.add(createMediaItem(f.name, "", f.path))
                        }
                    }
                }

                val rootFile = SmbFile(file.path, credentialContext)
                scanRecursive(rootFile)

                activity?.runOnUiThread {
                    if (activity?.isFinishing == true) return@runOnUiThread
                    loadingToast.cancel()
                    if (itemsToAdd.isNotEmpty()) {
                        // Already in play order (natural file-name walk; playlist/CUE/ISO order kept)
                        val sortedItems = itemsToAdd

                        val controller = mainActivity?.getController()
                        if (controller != null) {
                            if (replace) {
                                controller.setMediaItems(sortedItems)
                                controller.prepare()
                                controller.play()
                                if (!isAdded) return@runOnUiThread   // BUG-2
                                val intent = android.content.Intent(requireContext(), NowPlayingActivity::class.java)
                                startActivity(intent)
                            } else {
                                controller.addMediaItems(sortedItems)
                                Toast.makeText(context, "Added ${sortedItems.size} items to playlist", Toast.LENGTH_SHORT).show()
                            }
                        }
                    } else {
                    Toast.makeText(context, "No playable music files found.", Toast.LENGTH_SHORT).show()
                    }
                }
            } catch (e: Exception) {
                android.util.Log.w("SMB", "Cannot add to playlist: ${e.javaClass.simpleName}")
                activity?.runOnUiThread {
                    if (activity?.isFinishing == true) return@runOnUiThread
                    loadingToast.cancel()
                    Toast.makeText(context, "Error: ${e.message}", Toast.LENGTH_LONG).show()
                }
            }
        }.start()
    }

    private fun checkAndBrowseInternalStorage(isSelectionMode: Boolean = false) {
        val context = requireContext()
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.R) {
            if (android.os.Environment.isExternalStorageManager()) {
                browseFileStorage(android.os.Environment.getExternalStorageDirectory().absolutePath, isSelectionMode)
            } else {
                AlertDialog.Builder(context, android.R.style.Theme_DeviceDefault_Dialog_Alert)
                    .setTitle("All Files Access Required")
                    .setMessage("To browse storage directly on Android TV 11+, please grant 'All Files Access' in the system settings.")
                    .setPositiveButton("Settings") { _, _ ->
                        try {
                            val intent = android.content.Intent(android.provider.Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION)
                            intent.data = "package:${context.packageName}".toUri()
                            startActivity(intent)
                        } catch (e: Exception) {
                            val intent = android.content.Intent(android.provider.Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION)
                            startActivity(intent)
                        }
                    }
                    .setNegativeButton("Cancel", null)
                    .show()
            }
        } else {
            browseFileStorage(android.os.Environment.getExternalStorageDirectory().absolutePath, isSelectionMode)
        }
    }

    private data class ExternalDrive(val name: String, val path: String)

    private fun detectExternalDrives(context: Context): List<ExternalDrive> {
        val drives = linkedMapOf<String, ExternalDrive>()
        val primaryRoot = android.os.Environment.getExternalStorageDirectory().absolutePath.trimEnd('/')

        // StorageManager knows the user-visible description ("USB drive", a label
        // set on the volume, …). Collect it first so the paths found by the other
        // probes below get the same friendly title instead of their volume ID.
        val volumeLabels = mutableMapOf<String, String>()
        val volumePaths = mutableListOf<String>()
        try {
            val sm = context.getSystemService(Context.STORAGE_SERVICE) as? android.os.storage.StorageManager
            sm?.storageVolumes?.forEach { volume ->
                if (volume.isPrimary) return@forEach
                val path: String? = if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.R) {
                    volume.directory?.absolutePath
                } else {
                    try { volume.javaClass.getMethod("getPath").invoke(volume) as? String } catch (e: Exception) { null }
                }
                if (path.isNullOrBlank()) return@forEach
                val normalized = path.trimEnd('/')
                val label = try { volume.getDescription(context) } catch (e: Exception) { null }
                if (!label.isNullOrBlank()) volumeLabels[normalized] = label
                volumePaths += normalized
            }
        } catch (e: Exception) { e.printStackTrace() }

        fun tryAdd(rawPath: String?, label: String?) {
            if (rawPath.isNullOrBlank()) return
            val path = rawPath.trimEnd('/')
            if (path.isEmpty() || path == primaryRoot || drives.containsKey(path)) return
            val file = java.io.File(path)
            if (!file.exists() || !file.isDirectory) return
            // canRead() is unreliable on /mnt/media_rw and some Android TV mounts; listing is the real test
            val readable = try { file.list() != null } catch (e: Exception) { false }
            if (!readable) return
            val name = StorageNavigation.driveDisplayName(label ?: volumeLabels[path], path)
            drives[path] = ExternalDrive(name, path)
        }

        // 1) StorageManager.getStorageVolumes() — gives the best human-readable label
        volumePaths.forEach { tryAdd(it, volumeLabels[it]) }

        // 2) getExternalFilesDirs() — sandbox paths reveal volume roots
        try {
            context.getExternalFilesDirs(null)?.forEach { sandbox ->
                if (sandbox == null) return@forEach
                val idx = sandbox.absolutePath.indexOf("/Android/")
                if (idx > 0) tryAdd(sandbox.absolutePath.substring(0, idx), null)
            }
        } catch (e: Exception) { e.printStackTrace() }

        // 3) Scan /storage directly — Android TV USB drives often land here with no StorageVolume entry
        try {
            java.io.File("/storage").listFiles()?.forEach { f ->
                val n = f.name
                if (n == "emulated" || n == "self" || n == "enc_emulated" || n.startsWith("private")) return@forEach
                tryAdd(f.absolutePath, null)
            }
        } catch (e: Exception) { e.printStackTrace() }

        // 4) /proc/mounts as a final sweep — catches unusual mount points like /mnt/usb/<...>
        try {
            val removableFs = setOf("vfat", "exfat", "ntfs", "ntfs3", "ext4", "ext3", "ext2", "f2fs", "sdfat", "fuse", "fuseblk")
            val skipPrefixes = listOf("/mnt/runtime", "/mnt/installer", "/mnt/androidwritable", "/mnt/user",
                "/mnt/pass_through", "/mnt/appfuse", "/mnt/asec", "/mnt/obb", "/mnt/expand", "/mnt/secure")
            java.io.BufferedReader(java.io.FileReader("/proc/mounts")).use { reader ->
                reader.lineSequence().forEach { line ->
                    val parts = line.split(" ")
                    if (parts.size < 3) return@forEach
                    val mount = parts[1]
                    val fsType = parts[2]
                    if (fsType !in removableFs) return@forEach
                    if (!mount.startsWith("/storage/") && !mount.startsWith("/mnt/")) return@forEach
                    if (skipPrefixes.any { mount.startsWith(it) }) return@forEach
                    tryAdd(mount, null)
                }
            }
        } catch (e: Exception) { e.printStackTrace() }

        return drives.values.toList()
    }

    private fun showExternalDrivesDialog() {
        val context = activity ?: return
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.R &&
            !android.os.Environment.isExternalStorageManager()) {
            AlertDialog.Builder(context, android.R.style.Theme_DeviceDefault_Dialog_Alert)
                .setTitle("All Files Access Required")
                .setMessage("To browse USB and external drives, please grant 'All Files Access' in the system settings.")
                .setPositiveButton("Settings") { _, _ ->
                    try {
                        val intent = android.content.Intent(android.provider.Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION)
                        intent.data = "package:${context.packageName}".toUri()
                        startActivity(intent)
                    } catch (e: Exception) {
                        val intent = android.content.Intent(android.provider.Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION)
                        startActivity(intent)
                    }
                }
                .setNegativeButton("Cancel", null)
                .show()
            return
        }

        val owner = view ?: return
        val generation = ++driveRequest
        Thread {
            val drives = detectExternalDrives(context.applicationContext)
            val storageContents = if (drives.isNotEmpty()) "" else try {
                java.io.File("/storage").listFiles()?.joinToString(", ") { it.name } ?: "<unreadable>"
            } catch (e: Exception) { "<error: ${e.message}>" }
            context.runOnUiThread {
                if (view === owner && isResumed && generation == driveRequest)
                    showDriveList(context, drives, storageContents)
            }
        }.start()
    }

    private var driveRequest = 0L
    private fun showDriveList(context: Context, drives: List<ExternalDrive>, storageContents: String) {
        if (drives.isEmpty()) {
            AlertDialog.Builder(context, android.R.style.Theme_DeviceDefault_Dialog_Alert)
                .setTitle("No External Drives")
                .setMessage("No USB or SSD drives were detected. Connect a drive and try again.\n\nVisible in /storage: $storageContents")
                .setPositiveButton("Retry") { _, _ -> showExternalDrivesDialog() }
                .setNegativeButton("Cancel", null)
                .show()
            return
        }

        // Two volumes can share the generic StorageVolume description ("USB drive").
        // Add the mount ID only when needed, so the selection is unambiguous.
        val nameCounts = drives.groupingBy { it.name.lowercase() }.eachCount()
        val labels = drives.map { drive ->
            if ((nameCounts[drive.name.lowercase()] ?: 0) > 1) {
                val id = java.io.File(drive.path).name
                if (drive.name.contains(id, ignoreCase = true)) drive.name else "${drive.name} ($id)"
            } else drive.name
        }

        if (drives.size == 1) {
            browseFileStorage(drives[0].path, rootLabel = labels[0])
            return
        }

        val items = drives.mapIndexed { i, drive ->
            BrowseItem(labels[i], drive.path, R.drawable.ic_usb, true)
        }
        val adapter = BrowseAdapter(context, items)
        AlertDialog.Builder(context, android.R.style.Theme_DeviceDefault_Dialog_Alert)
            .setTitle("Select External Drive")
            .setAdapter(adapter) { _, which ->
                browseFileStorage(drives[which].path, rootLabel = labels[which])
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    /**
     * [rootPath] is the folder the browser was opened at; Back stops there.
     * [rootLabel] is its friendly title (e.g. a USB volume's description); it is
     * used only at the root, and subfolders show their own names.
     */
    private fun browseFileStorage(
        path: String,
        isSelectionMode: Boolean = false,
        rootPath: String = path,
        rootLabel: String? = null,
    ) {
        val context = activity ?: return
        val currentDir = java.io.File(path)
        val loadingToast = Toast.makeText(context, "Reading folder...", Toast.LENGTH_SHORT)
        loadingToast.show()

        Thread {
            try {
                val files = currentDir.listFiles() ?: emptyArray()
                val items = mutableListOf<BrowseItem>()

                for (file in files) {
                    if (file.name.startsWith(".")) continue
                    
                    if (file.isDirectory) {
                        items.add(BrowseItem(file.name, file.absolutePath, R.drawable.ic_folder, true))
                    } else if (!isSelectionMode && isPlayable(file.name)) {
                        val icon = if (file.name.lowercase().endsWith(".m3u") || file.name.lowercase().endsWith(".m3u8") || file.name.lowercase().endsWith(".pls") || file.name.lowercase().endsWith(".cue")) R.drawable.ic_playlist else R.drawable.ic_audio
                        items.add(BrowseItem(file.name, file.absolutePath, icon, false))
                    }
                }

                val sortedItems = items.sortedWith(compareBy({ !it.isDirectory }, { it.name.lowercase() }))

                activity?.runOnUiThread {
                    loadingToast.cancel()
                    
                    val atRoot = java.io.File(currentDir.absolutePath).absolutePath ==
                        java.io.File(rootPath).absolutePath
                    val folderName = if (atRoot) {
                        rootLabel?.takeIf { it.isNotBlank() }
                            ?: StorageNavigation.displayName(
                                currentDir.absolutePath,
                                android.os.Environment.getExternalStorageDirectory().absolutePath
                            )
                    } else {
                        StorageNavigation.displayName(
                            currentDir.absolutePath,
                            android.os.Environment.getExternalStorageDirectory().absolutePath
                        )
                    }
                    val title = if (isSelectionMode) "Add Folder: $folderName" else folderName

                    val onBack: () -> Unit = {
                        StorageNavigation.parentWithinRoot(currentDir.absolutePath, rootPath)?.let {
                            browseFileStorage(it, isSelectionMode, rootPath, rootLabel)
                        }
                    }

                    if (isSelectionMode) {
                        showFolderSelectionDialog(title, BrowseAdapter(context, sortedItems), { which ->
                            val item = sortedItems[which]
                            if (item.isDirectory) browseFileStorage(item.path, true, rootPath, rootLabel)
                        }, { // Add Folder
                            saveMusicFolder(Uri.fromFile(currentDir).toString(), true)
                        }, onBack)
                    } else {
                        showBrowserDialog(title, BrowseAdapter(context, sortedItems), { which ->
                            val item = sortedItems[which]
                            if (item.isDirectory) browseFileStorage(item.path, false, rootPath, rootLabel) else handleFileSelection(item.path, item.name)
                        }, { // Add All
                            addFilesToPlaylist(currentDir, replace = false)
                        }, { // Replace
                            addFilesToPlaylist(currentDir, replace = true)
                        }, { // Long click
                            which -> handleFileSelection(sortedItems[which].path, sortedItems[which].name)
                        }, onBack)
                    }
                }
            } catch (e: Exception) {
                e.printStackTrace()
                activity?.runOnUiThread {
                    loadingToast.cancel()
                    Toast.makeText(context, "Error: ${e.message}", Toast.LENGTH_SHORT).show()
                }
            }
        }.start()
    }

    private fun showFolderSelectionDialog(title: String, adapter: android.widget.ListAdapter, onItemClick: (Int) -> Unit, onAddFolder: () -> Unit, onBack: (() -> Unit)? = null) {
        val activity = activity ?: return
        val builder = AlertDialog.Builder(activity, android.R.style.Theme_DeviceDefault_Dialog_Alert)
            .setTitle(title)

        val dialogView = android.widget.LinearLayout(activity).apply {
            orientation = android.widget.LinearLayout.VERTICAL
            setPadding(16, 16, 16, 16)
        }

        val listView = android.widget.ListView(activity).apply {
            this.adapter = adapter
            descendantFocusability = android.view.ViewGroup.FOCUS_BLOCK_DESCENDANTS
            layoutParams = android.widget.LinearLayout.LayoutParams(
                android.widget.LinearLayout.LayoutParams.MATCH_PARENT,
                0, 1.0f
            )
        }
        dialogView.addView(listView)

        val buttonRow = android.widget.LinearLayout(activity).apply {
            orientation = android.widget.LinearLayout.HORIZONTAL
            gravity = android.view.Gravity.CENTER
            layoutParams = android.widget.LinearLayout.LayoutParams(
                android.widget.LinearLayout.LayoutParams.MATCH_PARENT,
                android.widget.LinearLayout.LayoutParams.WRAP_CONTENT
            )
        }

        val dialog = builder.setView(dialogView).create()

        fun createBtn(text: String, onClick: () -> Unit) = android.widget.Button(activity).apply {
            this.text = text
            setOnClickListener {
                onClick()
                dialog.dismiss()
            }
            layoutParams = android.widget.LinearLayout.LayoutParams(0, android.widget.LinearLayout.LayoutParams.WRAP_CONTENT, 1.0f)
            isFocusable = true
        }

        buttonRow.addView(createBtn("Back") { 
            dialog.dismiss()
            onBack?.invoke()
        })
        buttonRow.addView(createBtn("Add Folder") { onAddFolder() })

        dialogView.addView(buttonRow)

        listView.setOnItemClickListener { _, _, which, _ ->
            onItemClick(which)
            dialog.dismiss()
        }

        if (onBack != null) {
            // Remote/phone Back goes up one level, like the dialog's Back button. Back
            // cancels the dialog on every API level (incl. predictive back on 16+, where
            // key listeners never see KEYCODE_BACK); the buttons dismiss(), not cancel().
            dialog.setCanceledOnTouchOutside(false)
            dialog.setOnCancelListener { onBack() }
        }

        dialog.show()
    }

    private fun handleFileSelection(path: String, name: String) {
        val context = activity ?: return
        val file = java.io.File(path)
        val isDir = file.isDirectory
        
        val items = if (isDir) {
            listOf(
                DialogOptionItem("Add to current playlist", R.drawable.ic_queue_music),
                DialogOptionItem("Replace current playlist", R.drawable.ic_playlist),
                DialogOptionItem("Add to Music Library", R.drawable.ic_folder_music)
            )
        } else {
            listOf(
                DialogOptionItem("Add to current playlist", R.drawable.ic_queue_music),
                DialogOptionItem("Replace current playlist", R.drawable.ic_playlist)
            )
        }
        val adapter = DialogOptionAdapter(context, items)
        
        AlertDialog.Builder(context, android.R.style.Theme_DeviceDefault_Dialog_Alert)
            .setTitle(name)
            .setAdapter(adapter) { _, which ->
                when (which) {
                    0 -> addFilesToPlaylist(file, false)
                    1 -> addFilesToPlaylist(file, true)
                    2 -> if (isDir) saveMusicFolder(Uri.fromFile(file).toString(), true)
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun showFolderPlaylistOptions(uriString: String, name: String) {
        val context = activity ?: return
        val items = listOf(
            DialogOptionItem("Add To Current Playlist", R.drawable.ic_queue_music),
            DialogOptionItem("Replace Current Playlist", R.drawable.ic_playlist)
        )
        val adapter = DialogOptionAdapter(context, items)

        AlertDialog.Builder(context, android.R.style.Theme_DeviceDefault_Dialog_Alert)
            .setTitle(name)
            .setAdapter(adapter) { _, which ->
                if (uriString.startsWith("file://")) {
                    val file = java.io.File(uriString.toUri().path ?: "")
                    addFilesToPlaylist(file, which == 1)
                } else {
                    addLocalToPlaylist(uriString, name, which == 1)
                }
            }
            .setNegativeButton("Back", null)
            .show()
    }

    private fun addFilesToPlaylist(root: java.io.File, replace: Boolean) {
        val context = activity ?: return
        val mainActivity = activity as? MainActivity
        val controller = mainActivity?.getController() ?: return
        val loadingToast = Toast.makeText(context, "Processing files...", Toast.LENGTH_SHORT)
        loadingToast.show()

        Thread {
            val itemsToAdd = mutableListOf<MediaItem>()
            
            fun scanRecursive(file: java.io.File) {
                if (file.isDirectory) {
                    file.listFiles()?.let { kids ->
                        val (dirs, files) = NaturalOrder.sortChildren(kids.asList(), { it.isDirectory }, { it.name })
                            .partition { it.isDirectory }
                        val folderStart = itemsToAdd.size
                        files.forEach { scanRecursive(it) }
                        if (files.none { NaturalOrder.isListFile(it.name) }) NaturalOrder.applyTagOrder(itemsToAdd, folderStart)
                        dirs.forEach { scanRecursive(it) }
                    }
                } else if (isPlayable(file.name)) {
                    val lower = file.name.lowercase()
                    if (lower.endsWith(".iso")) {
                        try {
                            val sacdAccess = LocalSacdRandomAccess(file)
                            val sacdResult = SacdSupport.buildTrackMediaItems(
                                sacdAccess, SacdSupport.AREA_STEREO, null, Uri.fromFile(file).toString()
                            )
                            sacdAccess.close()
                            sacdResult.getOrNull()?.let { itemsToAdd.addAll(it) }
                        } catch (e: Exception) {
                            e.printStackTrace()
                        }
                    } else if (lower.endsWith(".m3u") || lower.endsWith(".m3u8")) {
                        try {
                            java.io.FileInputStream(file).use { stream ->
                                val parsed = mainActivity?.parseM3uFromStream(stream, file.parent) ?: emptyList()
                                if (parsed.isNotEmpty()) {
                                    itemsToAdd.addAll(parsed)
                                } else {
                                    val uri = Uri.fromFile(file)
                                    val meta = MetadataUtils.getMetadata(context, uri)
                                    itemsToAdd.add(createMediaItem(meta.title ?: file.name, meta.artist ?: "", uri.toString(), artwork = meta.artwork))
                                }
                            }
                        } catch (e: Exception) {
                            val uri = Uri.fromFile(file)
                            val meta = MetadataUtils.getMetadata(context, uri)
                            itemsToAdd.add(createMediaItem(meta.title ?: file.name, meta.artist ?: "", uri.toString(), artwork = meta.artwork))
                        }
                    } else if (lower.endsWith(".cue")) {
                        try {
                            java.io.FileInputStream(file).use { stream ->
                                val parsed = mainActivity?.parseCueFromStream(stream, file.parent) ?: emptyList()
                                if (parsed.isNotEmpty()) {
                                    itemsToAdd.addAll(parsed)
                                } else {
                                    val uri = Uri.fromFile(file)
                                    val meta = MetadataUtils.getMetadata(context, uri)
                                    itemsToAdd.add(createMediaItem(meta.title ?: file.name, meta.artist ?: "", uri.toString(), artwork = meta.artwork))
                                }
                            }
                        } catch (e: Exception) {
                            val uri = Uri.fromFile(file)
                            val meta = MetadataUtils.getMetadata(context, uri)
                            itemsToAdd.add(createMediaItem(meta.title ?: file.name, meta.artist ?: "", uri.toString(), artwork = meta.artwork))
                        }
                    } else if (lower.endsWith(".pls")) {
                        try {
                            java.io.FileInputStream(file).use { stream ->
                                val parsed = mainActivity?.parsePlsFromStream(stream, file.parent) ?: emptyList()
                                if (parsed.isNotEmpty()) {
                                    itemsToAdd.addAll(parsed)
                                } else {
                                    val uri = Uri.fromFile(file)
                                    val meta = MetadataUtils.getMetadata(context, uri)
                                    itemsToAdd.add(createMediaItem(meta.title ?: file.name, meta.artist ?: "", uri.toString(), artwork = meta.artwork))
                                }
                            }
                        } catch (e: Exception) {
                            val uri = Uri.fromFile(file)
                            val meta = MetadataUtils.getMetadata(context, uri)
                            itemsToAdd.add(createMediaItem(meta.title ?: file.name, meta.artist ?: "", uri.toString(), artwork = meta.artwork))
                        }
                    } else {
                        val uri = Uri.fromFile(file)
                        val meta = MetadataUtils.getMetadata(context, uri)
                        itemsToAdd.add(createMediaItem(meta.title ?: file.name, meta.artist ?: "", uri.toString(), trackNumber = meta.trackNumber, discNumber = meta.discNumber, artwork = meta.artwork))
                    }
                }
            }

            scanRecursive(root)

            activity?.runOnUiThread {
                loadingToast.cancel()
                if (itemsToAdd.isNotEmpty()) {
                    // Already in play order (natural file-name walk; playlist/CUE/ISO order kept)
                    val sortedItems = itemsToAdd

                    if (replace) {
                        controller.setMediaItems(sortedItems)
                        controller.prepare()
                        controller.play()
                        if (!isAdded) return@runOnUiThread   // BUG-2
                        val intent = android.content.Intent(requireContext(), NowPlayingActivity::class.java)
                        startActivity(intent)
                    } else {
                        controller.addMediaItems(sortedItems)
                        Toast.makeText(context, "Added ${sortedItems.size} items", Toast.LENGTH_SHORT).show()
                    }
                } else {
                    Toast.makeText(context, "No music found.", Toast.LENGTH_SHORT).show()
                }
            }
        }.start()
    }

    private fun isPlayable(filename: String): Boolean {
        val extensions = listOf(".mp3", ".flac", ".wav", ".m4a", ".aac", ".ogg", ".wma", ".m3u", ".m3u8", ".pls", ".cue", ".ape", ".mac", ".apl", ".iso", ".dsf", ".dff", ".wv")
        return extensions.any { filename.lowercase().endsWith(it) }
    }

    private fun hasPlayableContent(context: Context, treeUri: Uri, docId: String): Boolean {
        val childrenUri = android.provider.DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, docId)
        val projection = arrayOf(
            android.provider.DocumentsContract.Document.COLUMN_DISPLAY_NAME,
            android.provider.DocumentsContract.Document.COLUMN_MIME_TYPE
        )
        try {
            context.contentResolver.query(childrenUri, projection, null, null, null)?.use { cursor ->
                val nameCol = cursor.getColumnIndexOrThrow(android.provider.DocumentsContract.Document.COLUMN_DISPLAY_NAME)
                val mimeCol = cursor.getColumnIndexOrThrow(android.provider.DocumentsContract.Document.COLUMN_MIME_TYPE)
                while (cursor.moveToNext()) {
                    val name = cursor.getString(nameCol)
                    val mime = cursor.getString(mimeCol)
                    if (mime == android.provider.DocumentsContract.Document.MIME_TYPE_DIR) {
                        if (!name.startsWith(".") && !name.contains("thumbnail", ignoreCase = true)) {
                            return true // Non-hidden subfolder might have content
                        }
                    } else if (isPlayable(name)) {
                        return true
                    }
                }
            }
        } catch (e: Exception) {}
        return false
    }

    private fun getUsbDacStatus(): String {
        val dac = PlaybackService.findUsbAudioDevice(requireContext())
        return if (dac != null)
            "Connected: ${dac.productName?.takeIf { it.isNotBlank() } ?: dac.deviceName}"
        else
            "No DAC detected"
    }

    /** Replaces only the USB DAC settings card subtitle without touching the rest of the row. */
    private fun updateUsbDacCard() {
        replaceSettingsCard("USB DAC", getUsbDacStatus())
    }

    /**
     * Replaces one Settings card's subtitle, finding the card by its title. The
     * cards used to be addressed by hard-coded positions, and the "Debug Log" one
     * (12) was off by one: updating it overwrote "USB Reset On Release" with a
     * second Debug Log card.
     */
    private fun replaceSettingsCard(title: String, subtitle: String) {
        if (!::settingsAdapter.isInitialized) return
        val id = "action:$title"
        for (i in 0 until settingsAdapter.size()) {
            if ((settingsAdapter.get(i) as? MediaItem)?.mediaId == id) {
                settingsAdapter.replace(i, createActionItem(title, subtitle))
                return
            }
        }
    }

    /**
     * Android 11 only offers the USB dialog's "Always open …" checkbox when the
     * app holds RECORD_AUDIO, because its UsbDescriptorParser counts the DAC's
     * USB-streaming Input Terminal as a capture path. The app never records;
     * the grant only unlocks Android's persistent USB choice. Android 12+
     * distinguishes playback-only DACs and needs no permission.
     */
    private fun hasUsbRecordPermission(context: Context): Boolean =
        Build.VERSION.SDK_INT > Build.VERSION_CODES.R ||
            ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) ==
                PackageManager.PERMISSION_GRANTED

    private fun usbNeedsRecordPermission(): Boolean =
        Build.VERSION.SDK_INT <= Build.VERSION_CODES.R

    /** Result of MainActivity.requestUsbAudioPermission(). */
    fun onUsbRecordPermissionResult(granted: Boolean) {
        if (!isAdded) return
        Toast.makeText(
            requireContext(),
            if (granted)
                "Microphone permission granted. Power-cycle the DAC, then tick " +
                    "\"Always open …\" in the USB dialog."
            else
                "Microphone permission denied — Android 11 will keep asking for USB access.",
            Toast.LENGTH_LONG
        ).show()
        showUsbDacDialog()
    }

    private fun showUsbDacDialog() {
        val context = requireContext()
        // UsbManager check = live device presence (correct after power-off)
        val usbDac = PlaybackService.findUsbAudioDevice(context)
        // AudioManager check = audio capabilities (sample rates, bit depths, channel counts)
        val am = context.getSystemService(Context.AUDIO_SERVICE) as android.media.AudioManager
        val audioDac = am.getDevices(android.media.AudioManager.GET_DEVICES_OUTPUTS).firstOrNull {
            it.type == android.media.AudioDeviceInfo.TYPE_USB_DEVICE    ||
            it.type == android.media.AudioDeviceInfo.TYPE_USB_ACCESSORY ||
            it.type == android.media.AudioDeviceInfo.TYPE_USB_HEADSET
        }

        val prefs = context.getSharedPreferences(PREFS_SETTINGS, Context.MODE_PRIVATE)
        val resetOn = prefs.getBoolean("usb_reset_on_release", true)
        val rememberOn = DacPermissionMemory.isEnabled(context)
        val hostRebindOn = prefs.getBoolean("usb_host_rebind_on_exit", false)
        val showMicOption = usbNeedsRecordPermission() && rememberOn
        val recordGranted = hasUsbRecordPermission(context)

        val msg = if (usbDac != null) {
            buildString {
                append("USB DAC connected\n\n")
                append("Product: ${usbDac.productName ?: usbDac.deviceName}\n")
                append("Vendor ID: 0x${usbDac.vendorId.toString(16).uppercase()}\n")
                val usbManager = context.getSystemService(Context.USB_SERVICE) as? android.hardware.usb.UsbManager
                append("Permission: ${if (usbManager?.hasPermission(usbDac) == true) "granted" else "not granted yet"}\n")
                if (audioDac != null) {
                    val rates = audioDac.sampleRates
                    if (rates.isNotEmpty()) append("Sample rates: ${rates.joinToString(", ")} Hz\n")
                    val encodings = audioDac.encodings
                    if (encodings.isNotEmpty()) {
                        val encNames = encodings.joinToString(", ") { enc ->
                            when (enc) {
                                android.media.AudioFormat.ENCODING_PCM_16BIT        -> "16-bit"
                                android.media.AudioFormat.ENCODING_PCM_24BIT_PACKED -> "24-bit"
                                android.media.AudioFormat.ENCODING_PCM_32BIT        -> "32-bit"
                                android.media.AudioFormat.ENCODING_PCM_FLOAT        -> "Float"
                                android.media.AudioFormat.ENCODING_DTS              -> "DTS"
                                android.media.AudioFormat.ENCODING_AC3              -> "AC3"
                                else -> "enc:$enc"
                            }
                        }
                        append("Encodings: $encNames\n")
                    }
                    val ch = audioDac.channelCounts
                    if (ch.isNotEmpty()) {
                        // channelCounts includes upmix capabilities (4,6,8…).
                        // Native output = highest value that is ≤ 2 (mono=1, stereo=2).
                        // Fall back to ch.min() only if device reports no stereo-or-below count.
                        val native = ch.filter { it <= 2 }.maxOrNull() ?: ch.min()
                        val label = when (native) {
                            1 -> "Mono"; 2 -> "Stereo"; 6 -> "5.1"; 8 -> "7.1"; else -> "$native ch"
                        }
                        append("Channels: $label")
                        if (ch.max() > native) append(" (upmix up to ${ch.max()})")
                        append("\n")
                    }
                }
                if (showMicOption && !recordGranted) {
                    append("\nAndroid 11 hides \"Always open …\" until Microphone permission is granted (see the Microphone Permission option below).")
                }
                append("\nIf the DAC outputs wrong audio after being power-cycled,\nuse 'Reset Audio Sink' to force re-negotiation.")
            }
        } else {
            "No USB DAC detected.\n\nConnect a USB DAC — it will be detected\nautomatically on startup or when plugged in.\n\nIf your DAC was just connected, try\n'Reset Audio Sink' to trigger negotiation."
        }

        val items = buildList {
            add(DialogOptionItem("Reset Audio Sink", R.drawable.ic_dac))
            add(
                DialogOptionItem(
                    if (resetOn) "USB Reset On Release: Enabled"
                    else "USB Reset On Release: Disabled",
                    R.drawable.ic_dac
                )
            )
            add(
                DialogOptionItem(
                    if (rememberOn) "Remember DAC Permission: On"
                    else "Remember DAC Permission: Off",
                    R.drawable.ic_dac
                )
            )
            if (showMicOption) {
                add(
                    DialogOptionItem(
                        if (recordGranted) "Microphone Permission: Granted"
                        else "Microphone Permission: Grant (Android 11)",
                        R.drawable.ic_dac
                    )
                )
            }
            add(
                DialogOptionItem(
                    if (hostRebindOn) "Host Rebind: On (root)"
                    else "Host Rebind: Off (root)",
                    R.drawable.ic_dac
                )
            )
        }
        val micIndex = if (showMicOption) 3 else -1
        val hostIndex = if (showMicOption) 4 else 3
        showMessageOptionsDialog("USB DAC", R.drawable.ic_dac, msg, items) { which ->
                when (which) {
                    0 -> {
                        // Start the service if Android TV killed it while the UI was
                        // closed; retry once since onCreate() lands on the main looper.
                        val s = PlaybackService.ensureRunning(context)
                        if (s != null) {
                            Toast.makeText(context, "Resetting audio sink…", Toast.LENGTH_SHORT).show()
                            s.checkAndResetUsbAudio(reason = "manual from settings")
                            refreshWithCurrentFocus()
                        } else {
                            Toast.makeText(context, "Starting playback service…", Toast.LENGTH_SHORT).show()
                            view?.postDelayed({
                                val retried = PlaybackService.instance
                                if (retried != null) {
                                    Toast.makeText(context, "Resetting audio sink…", Toast.LENGTH_SHORT).show()
                                    retried.checkAndResetUsbAudio(reason = "manual from settings")
                                    refreshWithCurrentFocus()
                                } else {
                                    Toast.makeText(context, "Playback service not running", Toast.LENGTH_SHORT).show()
                                }
                            }, 200)
                        }
                    }
                    1 -> {
                        val next = !resetOn
                        prefs.edit { putBoolean("usb_reset_on_release", next) }
                        // The flag is read when the player is built, so rebuild it for
                        // the change to take effect.
                        PlaybackService.instance?.applyOutputModeAudioReset()
                        Toast.makeText(
                            context,
                            if (next) "DAC will be soft-replugged on release"
                            else "DAC released without a USB reset — other apps keep the device",
                            Toast.LENGTH_LONG
                        ).show()
                        refreshWithCurrentFocus()
                        showUsbDacDialog()
                    }
                    2 -> {
                        val next = !rememberOn
                        DacPermissionMemory.setEnabled(context, next)
                        AlertDialog.Builder(context, android.R.style.Theme_DeviceDefault_Dialog_Alert)
                            .setTitle(if (next) "Remember DAC Permission: On" else "Remember DAC Permission: Off")
                            .setIcon(R.drawable.ic_dac)
                            .setMessage(
                                if (next)
                                    "Android can now remember this app for your DAC.\n\n" +
                                        "The next time it asks for USB permission (or offers to open " +
                                        "${getString(R.string.app_name)} when the DAC is connected), " +
                                        "tick \"Always open ${getString(R.string.app_name)} when … is " +
                                        "connected\" once. After that Android grants the DAC by itself " +
                                        "every time it is switched on, replugged or re-enumerated.\n\n" +
                                        "Only Android can store this choice — the app cannot tick it for you." +
                                        (if (usbNeedsRecordPermission())
                                            "\n\nAndroid 11 also needs Microphone permission — see " +
                                                "the Microphone Permission option."
                                         else "")
                                else
                                    "Android will no longer grant the DAC to this app automatically, " +
                                        "and will not offer to open it when the DAC is connected.\n\n" +
                                        "The USB permission will be asked for every time the DAC is " +
                                        "switched on, replugged or re-enumerated."
                            )
                            .setPositiveButton("OK") { _, _ -> showUsbDacDialog() }
                            .setOnCancelListener { showUsbDacDialog() }
                            .show()
                    }
                    micIndex -> {
                        if (recordGranted) {
                            AlertDialog.Builder(context, android.R.style.Theme_DeviceDefault_Dialog_Alert)
                                .setTitle("Microphone Permission: Granted")
                                .setIcon(R.drawable.ic_dac)
                                .setMessage(
                                    "Android 11 can now offer \"Always open " +
                                        "${getString(R.string.app_name)} when … is connected\".\n\n" +
                                        "Power-cycle the DAC once, then tick that box in the USB " +
                                        "dialog. After that Android grants the DAC by itself."
                                )
                                .setPositiveButton("OK") { _, _ -> showUsbDacDialog() }
                                .setOnCancelListener { showUsbDacDialog() }
                                .show()
                        } else {
                            AlertDialog.Builder(context, android.R.style.Theme_DeviceDefault_Dialog_Alert)
                                .setTitle("Android 11 USB Permission")
                                .setIcon(R.drawable.ic_dac)
                                .setMessage(
                                    "Android 11 hides the \"Always open " +
                                        "${getString(R.string.app_name)} when … is connected\" " +
                                        "option for USB DACs unless ${getString(R.string.app_name)} " +
                                        "has Microphone permission.\n\n" +
                                        "Android counts the DAC's USB-streaming Input Terminal as a " +
                                        "recording path, even though this DAC is output-only. " +
                                        "${getString(R.string.app_name)} never records audio — the " +
                                        "permission is used only to let Android remember the DAC and " +
                                        "stop asking after every power cycle.\n\n" +
                                        "Grant it, then power-cycle the DAC and tick \"Always open …\" once."
                                )
                                .setPositiveButton("Grant") { _, _ ->
                                    DacPermissionMemory.setEnabled(context, true)
                                    val activity = activity as? MainActivity
                                    if (activity != null) {
                                        activity.requestUsbAudioPermission()
                                    } else {
                                        Toast.makeText(
                                            context,
                                            "Open the main screen to grant the permission",
                                            Toast.LENGTH_LONG
                                        ).show()
                                    }
                                }
                                .setNegativeButton("Not now") { _, _ -> showUsbDacDialog() }
                                .setOnCancelListener { showUsbDacDialog() }
                                .show()
                        }
                    }
                    hostIndex -> {
                        val next = !hostRebindOn
                        // commit(), not apply(): the monitor runs in a separate
                        // process and reads this file immediately on start.
                        prefs.edit().putBoolean("usb_host_rebind_on_exit", next).commit()
                        // Start/stop the separate USB monitor with the setting.
                        UsbRecoveryService.sync(context)
                        Toast.makeText(
                            context,
                            if (next)
                                "The app will re-enumerate the USB host controller when a " +
                                    "USB attach leaves the DAC missing from Android audio " +
                                    "(root; drops all USB devices)"
                            else
                                "Host-controller rebind disabled",
                            Toast.LENGTH_LONG
                        ).show()
                        refreshWithCurrentFocus()
                        showUsbDacDialog()
                    }
                }
        }
    }

    // ── LAN Player Control ──────────────────────────────────────────────
    private fun isMpdEnabled(): Boolean =
        requireContext().getSharedPreferences(PREFS_SETTINGS, Context.MODE_PRIVATE)
            .getBoolean("mpd_enabled", true)

    private fun getMpdPort(): Int =
        requireContext().getSharedPreferences(PREFS_SETTINGS, Context.MODE_PRIVATE)
            .getInt("mpd_port", 6600)

    private fun getLanControlSubtitle(): String {
        val enabled = try { isMpdEnabled() } catch (_: Exception) { true }
        val port = try { getMpdPort() } catch (_: Exception) { 6600 }
        val running = PlaybackService.instance?.isMpdRunning() == true
        val clients = PlaybackService.instance?.getClientCount() ?: 0
        val pwdSet = try {
            PrivateCredentials.hasMpdPassword(requireContext().getSharedPreferences(PREFS_SETTINGS, Context.MODE_PRIVATE))
        } catch (_: Exception) { false }
        val mdns = try { MpdServer.isMdnsEnabled(requireContext()) } catch (_: Exception) { true }
        val lock = if (pwdSet) " 🔒" else ""
        return when {
            !enabled -> "Disabled"
            running -> "Enabled :$port$lock — ${getLocalIp()}:$port" +
                (if (mdns) " · mDNS" else "") + if (clients > 0) " ($clients)" else ""
            PlaybackService.instance?.mpdBindFailed() == true -> "Offline — could not bind port $port"
            else -> "Enabled :$port$lock — starting…"
        }
    }

    private fun getLocalIp(): String {
        return try {
            val ifaces = java.net.NetworkInterface.getNetworkInterfaces()
            var fallback: String? = null
            while (ifaces.hasMoreElements()) {
                val ni = ifaces.nextElement()
                if (!ni.isUp || ni.isLoopback) continue
                val addrs = ni.inetAddresses
                while (addrs.hasMoreElements()) {
                    val addr = addrs.nextElement()
                    if (addr.isLoopbackAddress) continue
                    val host = addr.hostAddress ?: continue
                    if (host.contains(":")) continue // skip IPv6
                    if (host.startsWith("192.168.") || host.startsWith("10.") || host.startsWith("172.")) return host
                    if (fallback == null) fallback = host
                }
            }
            fallback ?: "—"
        } catch (_: Exception) { "—" }
    }

    private fun updateLanControlCard() {
        // Find the card by title like every other Settings refresh: a hard-coded index
        // goes stale as soon as a card is added or removed above it.
        replaceSettingsCard("LAN Player Control", getLanControlSubtitle())
    }

    private fun showLanControlDialog() {
        val context = requireContext()
        val prefs = context.getSharedPreferences(PREFS_SETTINGS, Context.MODE_PRIVATE)
        var enabled = prefs.getBoolean("mpd_enabled", true)
        val port = prefs.getInt("mpd_port", 6600)
        var currentPassword = PrivateCredentials.mpdPassword(prefs)
        var mdnsEnabled = prefs.getBoolean(MpdServer.KEY_MDNS, true)
        val ip = getLocalIp()
        val dialogView = android.widget.LinearLayout(context).apply {
            orientation = android.widget.LinearLayout.VERTICAL
            setPadding(48, 32, 48, 16)
        }

        fun buildInfoText(pwd: String, isEnabled: Boolean, curPort: Int = port): String = buildString {
            val clients = PlaybackService.instance?.getClientCount() ?: 0
            val runText = when {
                !isEnabled -> "Disabled"
                PlaybackService.instance?.isMpdRunning() == true -> "Running ($clients client${if (clients != 1) "s" else ""})"
                PlaybackService.instance?.mpdBindFailed() == true -> "Offline — port unavailable"
                else -> "Starting…"
            }
            append("MPD server for Bitperfect Remote / MALP / YMuse / any MPD client\n\n")
            append("Status: $runText\n")
            append("Address: $ip:$curPort\n")
            if (isEnabled) {
                append("Discovery: ")
                append(if (mdnsEnabled) "mDNS (${MpdAdvertiser.SERVICE_TYPE})" else "off")
                append('\n')
            }
            if (pwd.isNotBlank()) append("Password: set (🔒)\n") else append("Password: none\n")
        }

        val infoView = android.widget.TextView(context).apply {
            text = buildInfoText(currentPassword, enabled)
            textSize = 13f
            setLineSpacing(4f, 1f)
        }
        dialogView.addView(infoView)

        val switchRow = android.widget.LinearLayout(context).apply {
            orientation = android.widget.LinearLayout.HORIZONTAL
            gravity = android.view.Gravity.CENTER_VERTICAL
            setPadding(0, 16, 0, 16)
        }
        val switchLabel = android.widget.TextView(context).apply {
            text = "Enable LAN control"
            textSize = 15f
            layoutParams = android.widget.LinearLayout.LayoutParams(0, android.widget.LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        val enableSwitch = android.widget.Switch(context).apply {
            isChecked = enabled
            isFocusable = true
        }
        switchRow.addView(switchLabel)
        switchRow.addView(enableSwitch)
        dialogView.addView(switchRow)

        // Password row
        val pwdRow = android.widget.LinearLayout(context).apply {
            orientation = android.widget.LinearLayout.VERTICAL
            setPadding(0, 8, 0, 8)
        }
        val pwdLabel = android.widget.TextView(context).apply {
            text = "Password (leave empty for none):"
            textSize = 13f
            setPadding(0, 0, 0, 8)
        }
        val pwdInput = android.widget.EditText(context).apply {
            setText(currentPassword)
            hint = "e.g. 1234"
            // Plain text inputType so show/hide toggle is reliable on TV.
            // NOTE: isSingleLine must come BEFORE transformationMethod — setSingleLine()
            // internally applies SingleLineTransformationMethod (plain text) and would
            // otherwise wipe the password masking on every dialog open.
            inputType = android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            isFocusable = true
            isFocusableInTouchMode = true
            isSingleLine = true
            transformationMethod = android.text.method.PasswordTransformationMethod.getInstance()
            setPadding(16, 12, 16, 12)
            background = android.graphics.drawable.GradientDrawable().apply {
                setColor(0xFF2A2A2A.toInt())
                cornerRadius = 8f
                setStroke(1, 0xFF555555.toInt())
            }
            setTextColor(0xFFFFFFFF.toInt())
            setHintTextColor(0xFF888888.toInt())
        }
        val showPwdRow = android.widget.LinearLayout(context).apply {
            orientation = android.widget.LinearLayout.HORIZONTAL
            gravity = android.view.Gravity.CENTER_VERTICAL
            setPadding(0, 8, 0, 0)
            isFocusable = false
            descendantFocusability = android.view.ViewGroup.FOCUS_AFTER_DESCENDANTS
        }
        val showPwdLabel = android.widget.TextView(context).apply {
            text = "Show password"
            textSize = 13f
            setTextColor(0xFFCCCCCC.toInt())
            isFocusable = false
            layoutParams = android.widget.LinearLayout.LayoutParams(0, android.widget.LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        val showPwdCheck = android.widget.Switch(context).apply {
            isFocusable = true
            isFocusableInTouchMode = true
            isChecked = false
        }
        showPwdRow.addView(showPwdLabel)
        showPwdRow.addView(showPwdCheck)
        pwdRow.addView(pwdLabel)
        pwdRow.addView(pwdInput)
        pwdRow.addView(showPwdRow)
        dialogView.addView(pwdRow)

        // Port row
        val portRow = android.widget.LinearLayout(context).apply {
            orientation = android.widget.LinearLayout.HORIZONTAL
            gravity = android.view.Gravity.CENTER_VERTICAL
            setPadding(0, 8, 0, 8)
        }
        val portLabel = android.widget.TextView(context).apply {
            text = "Port:"
            textSize = 13f
            setPadding(0, 0, 16, 0)
        }
        val portInput = android.widget.EditText(context).apply {
            setText(port.toString())
            hint = "6600"
            inputType = android.text.InputType.TYPE_CLASS_NUMBER
            isFocusable = true
            isFocusableInTouchMode = true
            isSingleLine = true
            setPadding(16, 10, 16, 10)
            layoutParams = android.widget.LinearLayout.LayoutParams(0, android.widget.LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            background = android.graphics.drawable.GradientDrawable().apply {
                setColor(0xFF2A2A2A.toInt())
                cornerRadius = 8f
                setStroke(1, 0xFF555555.toInt())
            }
            setTextColor(0xFFFFFFFF.toInt())
            setHintTextColor(0xFF888888.toInt())
        }
        portRow.addView(portLabel)
        portRow.addView(portInput)
        dialogView.addView(portRow)

        // Autostart row
        var autostartEnabled = prefs.getBoolean("mpd_autostart", false)
        val autostartRow = android.widget.LinearLayout(context).apply {
            orientation = android.widget.LinearLayout.HORIZONTAL
            gravity = android.view.Gravity.CENTER_VERTICAL
            setPadding(0, 12, 0, 4)
        }
        val autostartLabel = android.widget.TextView(context).apply {
            text = "Autostart on boot"
            textSize = 13f
            layoutParams = android.widget.LinearLayout.LayoutParams(0, android.widget.LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        val autostartSwitch = android.widget.Switch(context).apply {
            isChecked = autostartEnabled
            isFocusable = true
            isFocusableInTouchMode = true
        }
        autostartRow.addView(autostartLabel)
        autostartRow.addView(autostartSwitch)
        dialogView.addView(autostartRow)

        // mDNS discovery row
        val mdnsRow = android.widget.LinearLayout(context).apply {
            orientation = android.widget.LinearLayout.HORIZONTAL
            gravity = android.view.Gravity.CENTER_VERTICAL
            setPadding(0, 12, 0, 4)
        }
        val mdnsLabels = android.widget.LinearLayout(context).apply {
            orientation = android.widget.LinearLayout.VERTICAL
            layoutParams = android.widget.LinearLayout.LayoutParams(
                0, android.widget.LinearLayout.LayoutParams.WRAP_CONTENT, 1f
            )
        }
        val mdnsLabel = android.widget.TextView(context).apply {
            text = "Discoverable via mDNS"
            textSize = 13f
        }
        val mdnsHint = android.widget.TextView(context).apply {
            text = "Advertise as ${MpdAdvertiser.SERVICE_TYPE} so the remote app can find this player"
            textSize = 11f
            setTextColor(0xFF888888.toInt())
            setPadding(0, 2, 0, 0)
        }
        mdnsLabels.addView(mdnsLabel)
        mdnsLabels.addView(mdnsHint)
        val mdnsSwitch = android.widget.Switch(context).apply {
            isChecked = mdnsEnabled
            isFocusable = true
            isFocusableInTouchMode = true
        }
        mdnsRow.addView(mdnsLabels)
        mdnsRow.addView(mdnsSwitch)
        dialogView.addView(mdnsRow)

        // Ensure focus navigation works on TV (D-pad)
        pwdInput.isFocusable = true
        pwdInput.isFocusableInTouchMode = true
        portInput.isFocusable = true
        portInput.isFocusableInTouchMode = true
        // Make container not steal focus
        dialogView.isFocusable = false
        dialogView.descendantFocusability = android.view.ViewGroup.FOCUS_AFTER_DESCENDANTS
        // Fix focus order: pwd -> showPwd -> port -> autostart -> mDNS
        pwdInput.nextFocusDownId = showPwdCheck.id
        showPwdCheck.nextFocusDownId = portInput.id
        portInput.nextFocusDownId = autostartSwitch.id
        autostartSwitch.nextFocusDownId = mdnsSwitch.id
        // Assign IDs if needed for focus chain
        if (pwdInput.id == android.view.View.NO_ID) pwdInput.id = android.view.View.generateViewId()
        if (showPwdCheck.id == android.view.View.NO_ID) showPwdCheck.id = android.view.View.generateViewId()
        if (portInput.id == android.view.View.NO_ID) portInput.id = android.view.View.generateViewId()
        if (autostartSwitch.id == android.view.View.NO_ID) autostartSwitch.id = android.view.View.generateViewId()
        if (mdnsSwitch.id == android.view.View.NO_ID) mdnsSwitch.id = android.view.View.generateViewId()
        // Re-apply after IDs generated
        pwdInput.nextFocusDownId = showPwdCheck.id
        showPwdCheck.nextFocusDownId = portInput.id
        portInput.nextFocusDownId = autostartSwitch.id
        autostartSwitch.nextFocusDownId = mdnsSwitch.id

        val dialog = AlertDialog.Builder(context, android.R.style.Theme_DeviceDefault_Dialog_Alert)
            .setTitle("LAN Player Control")
            .setIcon(R.drawable.ic_lan_control)
            .setView(dialogView)
            .setPositiveButton("OK", null)
            .setNegativeButton("Cancel", null)
            .setNeutralButton("Restart server", null)
            .create()

        dialog.setOnShowListener {
            // Show keyboard when password field gains focus (TV + phone)
            dialog.window?.setSoftInputMode(android.view.WindowManager.LayoutParams.SOFT_INPUT_STATE_VISIBLE)
            // Defensive: ensure masking state matches the switch on every (re)open
            pwdInput.transformationMethod = if (showPwdCheck.isChecked) null
                else android.text.method.PasswordTransformationMethod.getInstance()
            pwdInput.requestFocus()
            try {
                val imm = context.getSystemService(Context.INPUT_METHOD_SERVICE) as android.view.inputmethod.InputMethodManager
                imm.showSoftInput(pwdInput, android.view.inputmethod.InputMethodManager.SHOW_IMPLICIT)
            } catch (_: Exception) {}
            pwdInput.setOnClickListener {
                try {
                    val imm2 = context.getSystemService(Context.INPUT_METHOD_SERVICE) as android.view.inputmethod.InputMethodManager
                    imm2.showSoftInput(pwdInput, android.view.inputmethod.InputMethodManager.SHOW_IMPLICIT)
                } catch (_: Exception) {}
            }
            pwdInput.setOnFocusChangeListener { v, hasFocus ->
                if (hasFocus) {
                    try {
                        val imm3 = context.getSystemService(Context.INPUT_METHOD_SERVICE) as android.view.inputmethod.InputMethodManager
                        imm3.showSoftInput(v, android.view.inputmethod.InputMethodManager.SHOW_IMPLICIT)
                    } catch (_: Exception) {}
                }
            }

            val okBtn = dialog.getButton(AlertDialog.BUTTON_POSITIVE)
            val restartBtn = dialog.getButton(AlertDialog.BUTTON_NEUTRAL)

            fun refreshInfo() {
                val curPort = portInput.text.toString().toIntOrNull() ?: port
                infoView.text = buildInfoText(pwdInput.text.toString(), enabled, curPort)
            }

            enableSwitch.setOnCheckedChangeListener { _, checked ->
                enabled = checked
                refreshInfo()
            }
            autostartSwitch.setOnCheckedChangeListener { _, checked ->
                autostartEnabled = checked
            }
            mdnsSwitch.setOnCheckedChangeListener { _, checked ->
                mdnsEnabled = checked
                refreshInfo()
            }
            showPwdCheck.setOnCheckedChangeListener { _, checked ->
                val selStart = pwdInput.selectionStart
                val selEnd = pwdInput.selectionEnd
                // Only toggle transformation — keep inputType as password to avoid keyboard reset on TV
                pwdInput.transformationMethod = if (checked) null else android.text.method.PasswordTransformationMethod.getInstance()
                // Keep cursor and ensure password stays hidden/shown
                pwdInput.setSelection(selStart.coerceAtLeast(0), selEnd.coerceAtLeast(0))
            }
            pwdInput.addTextChangedListener(object : android.text.TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
                override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
                override fun afterTextChanged(s: android.text.Editable?) { refreshInfo() }
            })
            portInput.addTextChangedListener(object : android.text.TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
                override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
                override fun afterTextChanged(s: android.text.Editable?) { refreshInfo() }
            })

            okBtn.setOnClickListener {
                val newPwd = pwdInput.text.toString().trim()
                val newPort = portInput.text.toString().toIntOrNull()
                if (newPort == null || newPort !in 1024..65535) {
                    Toast.makeText(context, "Port must be 1024-65535", Toast.LENGTH_SHORT).show()
                    return@setOnClickListener
                }
                val oldEnabled = prefs.getBoolean("mpd_enabled", true)
                val oldPwd = PrivateCredentials.mpdPassword(prefs)
                val oldPort = prefs.getInt("mpd_port", 6600)
                val oldAutostart = prefs.getBoolean("mpd_autostart", false)
                val oldMdns = prefs.getBoolean(MpdServer.KEY_MDNS, true)
                val changed = oldEnabled != enabled || oldPwd != newPwd || oldPort != newPort ||
                    oldAutostart != autostartEnabled || oldMdns != mdnsEnabled
                prefs.edit {
                    putBoolean("mpd_enabled", enabled)
                    putString("mpd_password_encrypted", PrivateCredentials.encrypt(newPwd))
                    remove("mpd_password")
                    putInt("mpd_port", newPort)
                    putBoolean("mpd_autostart", autostartEnabled)
                    putBoolean(MpdServer.KEY_MDNS, mdnsEnabled)
                }
                if (changed) {
                    PlaybackService.instance?.updateMpdServer()
                    val msg = when {
                        !enabled -> "MPD disabled"
                        newPwd.isNotBlank() -> "MPD :$newPort 🔒"
                        else -> "MPD :$newPort"
                    }
                    Toast.makeText(context, msg, Toast.LENGTH_SHORT).show()
                }
                updateLanControlCard()
                dialog.dismiss()
            }
            restartBtn.setOnClickListener {
                val newPwd = pwdInput.text.toString().trim()
                val newPort = portInput.text.toString().toIntOrNull() ?: port
                if (newPort !in 1024..65535) {
                    Toast.makeText(context, "Port must be 1024-65535", Toast.LENGTH_SHORT).show()
                    return@setOnClickListener
                }
                prefs.edit {
                    putBoolean("mpd_enabled", true)
                    putString("mpd_password_encrypted", PrivateCredentials.encrypt(newPwd))
                    remove("mpd_password")
                    putInt("mpd_port", newPort)
                    putBoolean("mpd_autostart", autostartEnabled)
                    putBoolean(MpdServer.KEY_MDNS, mdnsEnabled)
                }
                PlaybackService.instance?.updateMpdServer(forceRestart = true)
                Toast.makeText(context, "Restarting MPD :$newPort …", Toast.LENGTH_SHORT).show()
                updateLanControlCard()
                dialog.dismiss()
            }
        }
        dialog.show()
    }

    // ── DLNA Renderer ───────────────────────────────────────────────────

    private fun getDlnaSubtitle(): String {
        val context = requireContext()
        val enabled = context.getSharedPreferences(PREFS_SETTINGS, Context.MODE_PRIVATE)
            .getBoolean(DlnaServer.KEY_ENABLED, true)
        val port = DlnaServer.getConfiguredPort(context)
        val running = PlaybackService.instance?.isDlnaRunning() == true
        return when {
            !enabled -> "Disabled"
            running -> "Enabled :$port — discoverable on LAN"
            PlaybackService.instance?.dlnaBindFailed() == true -> "Offline — could not bind port $port"
            else -> "Enabled :$port — starting…"
        }
    }

    private fun updateDlnaCard() {
        replaceSettingsCard("DLNA Renderer", getDlnaSubtitle())
    }

    private fun showDlnaRendererDialog() {
        val context = requireContext()
        val prefs = context.getSharedPreferences(PREFS_SETTINGS, Context.MODE_PRIVATE)
        var enabled = prefs.getBoolean(DlnaServer.KEY_ENABLED, true)
        val initialPort = DlnaServer.getConfiguredPort(context)
        val ip = getLocalIp()
        val friendly = DlnaIdentity.friendlyName(context)

        fun buildInfo(curEnabled: Boolean, curPort: Int): String = buildString {
            val running = PlaybackService.instance?.isDlnaRunning() == true
            append("DLNA / UPnP MediaRenderer (cast target)\n\n")
            append("Status: ")
            append(when {
                !curEnabled -> "Disabled"
                running -> "Running on port $curPort"
                PlaybackService.instance?.dlnaBindFailed() == true -> "Offline — port unavailable"
                else -> "Starting…"
            })
            append('\n')
            append("Friendly name: $friendly\n")
            append("Description: http://$ip:$curPort${DlnaProtocol.DEVICE_DESCRIPTION_PATH}\n\n")
            append("Open BubbleUPnP, VLC, mconnect or Windows' cast menu and choose this renderer to play on the TV.\n")
            append("The renderer accepts http/https audio URLs. Volume is applied digitally — keep it at 100 for bit-perfect output.")
        }

        val dialogView = android.widget.LinearLayout(context).apply {
            orientation = android.widget.LinearLayout.VERTICAL
            setPadding(48, 32, 48, 16)
        }
        val infoView = android.widget.TextView(context).apply {
            text = buildInfo(enabled, initialPort)
            textSize = 13f
            setLineSpacing(4f, 1f)
        }
        dialogView.addView(infoView)

        val switchRow = android.widget.LinearLayout(context).apply {
            orientation = android.widget.LinearLayout.HORIZONTAL
            gravity = android.view.Gravity.CENTER_VERTICAL
            setPadding(0, 16, 0, 8)
        }
        val switchLabel = android.widget.TextView(context).apply {
            text = "Enable DLNA renderer"
            textSize = 15f
            layoutParams = android.widget.LinearLayout.LayoutParams(0, android.widget.LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        val enableSwitch = android.widget.Switch(context).apply {
            isChecked = enabled
            isFocusable = true
            isFocusableInTouchMode = true
        }
        switchRow.addView(switchLabel)
        switchRow.addView(enableSwitch)
        dialogView.addView(switchRow)

        val portRow = android.widget.LinearLayout(context).apply {
            orientation = android.widget.LinearLayout.HORIZONTAL
            gravity = android.view.Gravity.CENTER_VERTICAL
            setPadding(0, 8, 0, 8)
        }
        val portLabel = android.widget.TextView(context).apply {
            text = "HTTP port:"
            textSize = 13f
            setPadding(0, 0, 16, 0)
        }
        val portInput = EditText(context).apply {
            setText(initialPort.toString())
            hint = DlnaServer.DEFAULT_PORT.toString()
            inputType = android.text.InputType.TYPE_CLASS_NUMBER
            isFocusable = true
            isFocusableInTouchMode = true
            isSingleLine = true
            setPadding(16, 10, 16, 10)
            layoutParams = android.widget.LinearLayout.LayoutParams(0, android.widget.LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            background = android.graphics.drawable.GradientDrawable().apply {
                setColor(0xFF2A2A2A.toInt())
                cornerRadius = 8f
                setStroke(1, 0xFF555555.toInt())
            }
            setTextColor(0xFFFFFFFF.toInt())
            setHintTextColor(0xFF888888.toInt())
        }
        setupTvEditText(portInput)
        portRow.addView(portLabel)
        portRow.addView(portInput)
        dialogView.addView(portRow)

        enableSwitch.id = android.view.View.generateViewId()
        portInput.id = android.view.View.generateViewId()
        enableSwitch.nextFocusDownId = portInput.id
        portInput.nextFocusUpId = enableSwitch.id

        val dialog = AlertDialog.Builder(context, android.R.style.Theme_DeviceDefault_Dialog_Alert)
            .setTitle("DLNA Renderer")
            .setIcon(R.drawable.ic_network_music)
            .setView(dialogView)
            .setPositiveButton("OK", null)
            .setNegativeButton("Cancel", null)
            .create()

        dialog.setOnShowListener {
            val okBtn = dialog.getButton(AlertDialog.BUTTON_POSITIVE)
            fun refreshInfo() {
                val curPort = portInput.text.toString().trim().toIntOrNull() ?: initialPort
                infoView.text = buildInfo(enabled, curPort)
            }
            enableSwitch.setOnCheckedChangeListener { _, checked ->
                enabled = checked
                refreshInfo()
            }
            portInput.addTextChangedListener(object : android.text.TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
                override fun afterTextChanged(s: android.text.Editable?) { refreshInfo() }
            })
            okBtn.setOnClickListener {
                val newPort = portInput.text.toString().trim().toIntOrNull()
                if (newPort == null || newPort !in 1024..65535) {
                    Toast.makeText(context, "Port must be 1024-65535", Toast.LENGTH_SHORT).show()
                    return@setOnClickListener
                }
                val oldEnabled = prefs.getBoolean(DlnaServer.KEY_ENABLED, true)
                val oldPort = DlnaServer.getConfiguredPort(context)
                val changed = oldEnabled != enabled || oldPort != newPort
                prefs.edit {
                    putBoolean(DlnaServer.KEY_ENABLED, enabled)
                    putInt(DlnaServer.KEY_PORT, newPort)
                }
                if (changed) {
                    PlaybackService.instance?.updateDlnaRenderer()
                    Toast.makeText(
                        context,
                        when {
                            !enabled -> "DLNA renderer disabled"
                            PlaybackService.instance == null -> "DLNA renderer :$newPort (starts with playback)"
                            else -> "DLNA renderer :$newPort"
                        },
                        Toast.LENGTH_SHORT
                    ).show()
                }
                dialog.dismiss()
                updateDlnaCard()
                view?.postDelayed({ updateDlnaCard() }, 700)
            }
        }
        dialog.show()
    }

    private fun getDsdOutputSubtitle(): String {
        val context = requireContext()
        return when {
            !PlaybackService.isDopSelected(context) -> "Convert to PCM (any DAC)"
            PlaybackService.isDopOutputActive(context) -> "DoP — native DSD on the DAC"
            else -> "DoP (inactive: needs USB driver mode + USB DAC)"
        }
    }

    /**
     * DSD (SACD ISO, DSF, DFF) can be converted to PCM in the app — works with
     * every DAC — or sent as DoP, which a DoP-capable DAC decodes as native DSD.
     * DoP is only used in "Bit-perfect (USB driver)" mode, the one output path
     * that delivers the samples bit-exactly; elsewhere PCM conversion is used.
     */
    private fun showDsdOutputDialog() {
        val context = requireContext()
        val prefs = context.getSharedPreferences(PREFS_SETTINGS, Context.MODE_PRIVATE)
        val options = arrayOf(
            "Convert to PCM (176.4 / 192 kHz, works with any DAC)",
            "DoP — DSD over PCM (DAC must support DoP)"
        )
        val current = if (PlaybackService.isDopSelected(context)) 1 else 0
        AlertDialog.Builder(context, android.R.style.Theme_DeviceDefault_Dialog_Alert)
            .setTitle("DSD Output")
            .setSingleChoiceItems(options, current) { dialog, which ->
                prefs.edit().putString(
                    PlaybackService.KEY_DSD_OUTPUT,
                    if (which == 1) PlaybackService.DSD_OUTPUT_DOP else PlaybackService.DSD_OUTPUT_PCM
                ).apply()
                // A new choice gets a fresh chance at DoP after an earlier fallback to PCM.
                PlaybackService.clearDopSuppression()
                dialog.dismiss()
                val note = if (which == 1 && !PlaybackService.isDopOutputActive(context)) {
                    "DoP is used only in Bit-perfect (USB driver) mode with a USB DAC attached — until then DSD is converted to PCM."
                } else {
                    "Applies from the next DSD track."
                }
                Toast.makeText(context, note, Toast.LENGTH_LONG).show()
                refreshWithCurrentFocus()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun getScreensaverLabel(): String {
        val mins = requireContext().getSharedPreferences(PREFS_SETTINGS, Context.MODE_PRIVATE)
            .getInt(KEY_SCREENSAVER, 0)
        return when {
            mins == 0 -> "Never"
            mins > 0 -> "Bouncing ($mins min)"
            mins < 0 -> "Screen Off (${Math.abs(mins)} min)"
            else -> "Never"
        }
    }

    private fun isResumeEnabled() = requireContext().getSharedPreferences(PREFS_SETTINGS, Context.MODE_PRIVATE)
        .getBoolean(KEY_RESUME, true)

    private fun isRecentEnabled() = requireContext().getSharedPreferences(PREFS_SETTINGS, Context.MODE_PRIVATE)
        .getBoolean(KEY_RECENT, true)

    private fun isAutoScanEnabled() = requireContext().getSharedPreferences(PREFS_SETTINGS, Context.MODE_PRIVATE)
        .getBoolean(KEY_AUTO_SCAN, true)

    private val waveformTypeNames = arrayOf(
        "Mirrored Bars",
        "Single Bars",
        "Bars with level hold",
        "Dots bars",
        "Dots bars with level holds",
        "Disabled"
    )

    private fun getWaveformTypeName(): String {
        val index = requireContext().getSharedPreferences(PREFS_SETTINGS, Context.MODE_PRIVATE)
            .getInt(KEY_WAVEFORM_TYPE, 0)
        return if (index in waveformTypeNames.indices) waveformTypeNames[index] else waveformTypeNames[0]
    }

    private fun showWaveformTypeDialog() {
        val items = waveformTypeNames.mapIndexed { index, name ->
            DialogOptionItem(
                name,
                if (index == WaveformSettings.TYPE_DISABLED) R.drawable.ic_block else R.drawable.ic_waveform
            )
        }
        val adapter = DialogOptionAdapter(requireContext(), items)
        AlertDialog.Builder(requireContext(), android.R.style.Theme_DeviceDefault_Dialog_Alert)
            .setTitle("Select Waveform Type")
            .setAdapter(adapter) { _, which ->
                requireContext().getSharedPreferences(PREFS_SETTINGS, Context.MODE_PRIVATE)
                    .edit().putInt(KEY_WAVEFORM_TYPE, which).apply()
                refreshWithCurrentFocus()
            }
            .setNegativeButton("Back", null)
            .show()
    }

    private fun getColorSchemeName(): String = ColorThemes.current(requireContext()).name

    private fun showColorSchemeDialog() {
        val ctx = requireContext()
        val currentId = ColorThemes.currentId(ctx)
        val themes = ColorThemes.PICKER_ORDER.map { ColorThemes.byId(it) }
        val items = themes.map { theme ->
            DialogOptionItem(
                theme.name,
                R.drawable.ic_palette,
                iconDrawable = ColorThemes.swatch(ctx, theme, selected = theme.id == currentId),
            )
        }
        val adapter = DialogOptionAdapter(ctx, items)
        AlertDialog.Builder(ctx, android.R.style.Theme_DeviceDefault_Dialog_Alert)
            .setTitle("Select Player Color Scheme")
            .setAdapter(adapter) { _, which ->
                val theme = themes[which]
                if (theme.id != currentId) {
                    ColorThemes.select(ctx, theme.id)
                    applyColorTheme()
                    refreshWithCurrentFocus()
                }
            }
            .setNegativeButton("Back", null)
            .create()
            .apply {
                // Open with the active theme in view, *centred*. setSelection() put it at
                // the top, so with a Pure Black theme active (the default, near the end of
                // the list) the dialog opened scrolled to the bottom showing only the
                // seven Pure Black themes — the fourteen tinted ones were above, out of
                // view, with nothing on screen to suggest the list scrolled up.
                setOnShowListener {
                    val lv = listView ?: return@setOnShowListener
                    val index = themes.indexOfFirst { it.id == currentId }.coerceAtLeast(0)
                    lv.setSelection(index)
                    lv.post {
                        val rowHeight = lv.getChildAt(0)?.height ?: 0
                        lv.setSelectionFromTop(index, ((lv.height - rowHeight) / 2).coerceAtLeast(0))
                    }
                }
            }
            .show()
    }

    /** Re-applies the theme surfaces that are not rebuilt with the rows (sidebar, background). */
    private fun applyColorTheme() {
        val theme = ColorThemes.current(requireContext())
        brandColor = theme.sidebar
        view?.background = ColorThemes.browseBackground(theme)
        (titleView as? BrandTitleView)?.applyTheme(theme)
    }

    private val audioOutputNames = arrayOf(
        "Bit-perfect via Android",  // AUDIO_OUTPUT_BITPERFECT_ANDROID = 1
        "Bit-perfect (USB driver)", // AUDIO_OUTPUT_USBDEVFS = 2
        "Standard Android Output"  // AUDIO_OUTPUT_STANDARD_ANDROID = 3
    )
    private val audioOutputModes = intArrayOf(1, 2, 3)

    /**
     * Effective audio-output mode, mirroring PlaybackService.getAudioOutputMode():
     * migrates the legacy usbdevfs_driver boolean on first read and treats the
     * removed mode 0 ("Default (Android audio)") as bit-perfect via Android, so
     * the settings subtitle always agrees with the service.
     */
    private fun getAudioOutputMode(prefs: SharedPreferences): Int {
        if (!prefs.contains(KEY_AUDIO_OUTPUT_MODE)) {
            val mapped = if (prefs.getBoolean(KEY_USBDEVFS_DRIVER, true)) {
                AUDIO_OUTPUT_USBDEVFS
            } else {
                AUDIO_OUTPUT_BITPERFECT_ANDROID
            }
            prefs.edit().putInt(KEY_AUDIO_OUTPUT_MODE, mapped).apply()
            return mapped
        }
        val stored = prefs.getInt(KEY_AUDIO_OUTPUT_MODE, AUDIO_OUTPUT_USBDEVFS)
        val mapped = if (stored == 0) AUDIO_OUTPUT_BITPERFECT_ANDROID else stored
        if (mapped != stored) {
            prefs.edit().putInt(KEY_AUDIO_OUTPUT_MODE, mapped).apply()
        }
        return mapped
    }

    private fun getAudioOutputSubtitle(): String {
        val mode = getAudioOutputMode(
            requireContext().getSharedPreferences(PREFS_SETTINGS, Context.MODE_PRIVATE)
        )
        val index = audioOutputModes.indexOf(mode)
        return if (index >= 0) audioOutputNames[index] else audioOutputNames[1]
    }

    private fun showAudioOutputDialog() {
        val items = audioOutputNames.mapIndexed { i, name ->
            DialogOptionItem(name, PlaybackService.audioOutputIconRes(audioOutputModes[i]))
        }
        val adapter = DialogOptionAdapter(requireContext(), items)
        AlertDialog.Builder(requireContext(), android.R.style.Theme_DeviceDefault_Dialog_Alert)
            .setTitle("Select Audio Output")
            .setAdapter(adapter) { _, which ->
                val prefs = requireContext().getSharedPreferences(PREFS_SETTINGS, Context.MODE_PRIVATE)
                val selected = audioOutputModes[which]
                // Re-selecting the active mode must not tear the DAC down and rebuild
                // the player for nothing (BUG-22).
                if (selected != getAudioOutputMode(prefs)) {
                    prefs.edit().putInt(KEY_AUDIO_OUTPUT_MODE, selected).apply()
                    refreshWithCurrentFocus()
                    // Applying a new output mode means rebuilding the audio sink so the
                    // chosen path (system / Android bit-perfect / usbdevfs driver) becomes
                    // live. This also releases a still-claimed DAC from the previous mode.
                    PlaybackService.instance?.applyOutputModeAudioReset()
                }
            }
            .setNegativeButton("Back", null)
            .show()
    }

    private fun loadRecentFiles(adapter: ArrayObjectAdapter) {
        val settings = requireContext().getSharedPreferences(PREFS_SETTINGS, Context.MODE_PRIVATE)
        val recentJson = settings.getString("recent_list", "[]")
        try {
            val recentArray = JSONArray(recentJson)
            for (i in 0 until recentArray.length()) {
                val obj = recentArray.getJSONObject(i)
                adapter.add(createMediaItem(obj.getString("title"), obj.getString("artist"), PrivateCredentials.path(obj, "uri")))
            }
        } catch (e: Exception) {}
    }

    private fun showScreensaverSettings() {
        val items = listOf(
            DialogOptionItem("Screensaver On", R.drawable.ic_screensaver),
            DialogOptionItem("Turn The Screen Off", R.drawable.ic_screen_off),
            DialogOptionItem("Never", R.drawable.ic_block)
        )
        val adapter = DialogOptionAdapter(requireContext(), items)
        AlertDialog.Builder(requireContext(), android.R.style.Theme_DeviceDefault_Dialog_Alert)
            .setTitle("Screensaver Settings")
            .setAdapter(adapter) { _, which ->
                when (which) {
                    0 -> showScreensaverDelayDialog(true)
                    1 -> showScreensaverDelayDialog(false)
                    2 -> {
                        requireContext().getSharedPreferences(PREFS_SETTINGS, Context.MODE_PRIVATE)
                            .edit().putInt(KEY_SCREENSAVER, 0).apply()
                        refreshWithCurrentFocus()
                    }
                }
            }
            .show()
    }

    private fun showScreensaverDelayDialog(isBouncing: Boolean) {
        val delays = intArrayOf(1, 3, 15, 30)
        val options = delays.map { "$it Minutes" }.toTypedArray()

        AlertDialog.Builder(requireContext(), android.R.style.Theme_DeviceDefault_Dialog_Alert)
            .setTitle(if (isBouncing) "Screensaver Delay" else "Turn Off Delay")
            .setItems(options) { _, which ->
                val value = if (isBouncing) delays[which] else -delays[which]
                requireContext().getSharedPreferences(PREFS_SETTINGS, Context.MODE_PRIVATE)
                    .edit().putInt(KEY_SCREENSAVER, value).apply()
                refreshWithCurrentFocus()
            }
            .setNegativeButton("Back") { _, _ -> showScreensaverSettings() }
            .show()
    }

    private fun toggleResumePlayback() {
        val prefs = requireContext().getSharedPreferences(PREFS_SETTINGS, Context.MODE_PRIVATE)
        // Use the same default (true) as isResumeEnabled() so a missing pref is
        // treated consistently rather than toggling in the wrong direction (BUG-5).
        val current = prefs.getBoolean(KEY_RESUME, true)
        prefs.edit { putBoolean(KEY_RESUME, !current) }
        refreshWithCurrentFocus()
    }

    private fun toggleRecentFiles() {
        val prefs = requireContext().getSharedPreferences(PREFS_SETTINGS, Context.MODE_PRIVATE)
        val current = prefs.getBoolean(KEY_RECENT, true)
        prefs.edit { putBoolean(KEY_RECENT, !current) }
        refreshWithCurrentFocus()
    }

    private data class BrowseItem(val name: String, val path: String, val icon: Int, val isDirectory: Boolean)

    private class BrowseAdapter(context: Context, items: List<BrowseItem>) : 
        android.widget.ArrayAdapter<BrowseItem>(context, R.layout.list_item_browse, items) {
        override fun getView(position: Int, convertView: View?, parent: android.view.ViewGroup): View {
            val view = convertView ?: LayoutInflater.from(context).inflate(R.layout.list_item_browse, parent, false)
            val item = getItem(position) ?: return view
            view.findViewById<android.widget.TextView>(R.id.item_text).text = item.name
            val icon = view.findViewById<android.widget.ImageView>(R.id.item_icon)
            icon.setImageResource(item.icon)
            icon.drawable?.mutate()?.setTint(getThemeColor(context))
            return view
        }
    }

    /**
     * A dialog with an explanatory message *and* a list of options.
     *
     * AlertDialog cannot show both: AlertController.setupContent() only adds the
     * setAdapter() list when no message is set, so `setMessage(…).setAdapter(…)`
     * showed the text and silently dropped every option — the Debug Log dialog had
     * no "Share Over Wi-Fi" switch, and the USB DAC dialog none of its settings.
     * Here the message is a non-focusable header of the options list instead, so
     * it scrolls with them and D-pad focus starts on the first option.
     */
    private fun showMessageOptionsDialog(
        title: String,
        iconRes: Int?,
        message: CharSequence,
        items: List<DialogOptionItem>,
        onPick: (Int) -> Unit
    ) {
        val ctx = requireContext()
        val themed = android.view.ContextThemeWrapper(ctx, android.R.style.Theme_DeviceDefault_Dialog_Alert)
        val density = ctx.resources.displayMetrics.density
        val header = android.widget.TextView(themed).apply {
            text = message
            setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 14f)
            setPadding((24 * density).toInt(), (8 * density).toInt(), (24 * density).toInt(), (12 * density).toInt())
            isFocusable = false
        }
        val list = android.widget.ListView(themed).apply {
            addHeaderView(header, null, false)
            adapter = DialogOptionAdapter(ctx, items)
        }
        val builder = AlertDialog.Builder(ctx, android.R.style.Theme_DeviceDefault_Dialog_Alert)
            .setTitle(title)
            .setView(list)
            .setNegativeButton("Back", null)
        iconRes?.let { builder.setIcon(it) }
        val dialog = builder.create()
        list.setOnItemClickListener { _, _, position, _ ->
            val which = position - list.headerViewsCount
            if (which in items.indices) {
                dialog.dismiss()
                onPick(which)
            }
        }
        dialog.show()
        // Focus the first option, not the (non-focusable) message header.
        list.post { list.setSelection(list.headerViewsCount); list.requestFocus() }
    }

    data class DialogOptionItem(
        val label: String,
        val iconRes: Int,
        /** Drawn as-is instead of [iconRes] tinted with the theme colour (e.g. theme swatches). */
        val iconDrawable: android.graphics.drawable.Drawable? = null,
    )

    class DialogOptionAdapter(context: Context, items: List<DialogOptionItem>) :
        android.widget.ArrayAdapter<DialogOptionItem>(context, R.layout.list_item_browse, items) {
        override fun getView(position: Int, convertView: View?, parent: android.view.ViewGroup): View {
            val view = convertView ?: LayoutInflater.from(context).inflate(R.layout.list_item_browse, parent, false)
            val item = getItem(position) ?: return view
            view.findViewById<android.widget.TextView>(R.id.item_text).text = item.label
            val icon = view.findViewById<android.widget.ImageView>(R.id.item_icon)
            if (item.iconDrawable != null) {
                icon.setImageDrawable(item.iconDrawable)
            } else {
                icon.setImageResource(item.iconRes)
                icon.drawable?.mutate()?.setTint(getThemeColor(context))
            }
            return view
        }
    }

    private fun manageMusicFolders() {
        val items = listOf(
            DialogOptionItem("Add Local Music Folder", R.drawable.ic_storage),
            DialogOptionItem("Add SMB Network Share", R.drawable.ic_network_music),
            DialogOptionItem("View/Remove Folders", R.drawable.ic_folder)
        )
        val adapter = DialogOptionAdapter(requireContext(), items)
        AlertDialog.Builder(requireContext(), android.R.style.Theme_DeviceDefault_Dialog_Alert)
            .setTitle("Music Folders")
            .setAdapter(adapter) { _, which ->
                when (which) {
                    0 -> checkAndBrowseInternalStorage(isSelectionMode = true)
                    1 -> showAddSmbDialog()
                    2 -> viewConfiguredFolders()
                }
            }
            .show()
    }

    private fun pickLocalFolder() {
        try {
            val intent = android.content.Intent(android.content.Intent.ACTION_OPEN_DOCUMENT_TREE)
            intent.addFlags(android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION
                    or android.content.Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION
                    or android.content.Intent.FLAG_GRANT_PREFIX_URI_PERMISSION)
            folderPicker.launch(intent)
        } catch (e: Exception) {
            // Fallback for devices without DocumentUI/SAF picker
            AlertDialog.Builder(requireContext(), android.R.style.Theme_DeviceDefault_Dialog_Alert)
                .setTitle("Compatible File Manager Required")
                .setMessage("Your device does not have a standard folder picker. Please install a file manager like 'X-plore' or 'MiXplorer' that supports SAF (Storage Access Framework).")
                .setPositiveButton("OK", null)
                .show()
        }
    }

    private val folderPicker = registerForActivityResult(androidx.activity.result.contract.ActivityResultContracts.StartActivityForResult()) { result ->
        if (result.resultCode == android.app.Activity.RESULT_OK) {
            result.data?.data?.let { uri ->
                try {
                    requireContext().contentResolver.takePersistableUriPermission(uri, android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION)
                } catch (_: SecurityException) {
                    Toast.makeText(requireContext(), "Folder access was not granted", Toast.LENGTH_LONG).show()
                    return@let
                }
                saveMusicFolder(uri.toString(), true)
            }
        }
    }

    private fun saveMusicFolder(uri: String, isLocal: Boolean) {
        val prefs = requireContext().getSharedPreferences(PREFS_SETTINGS, Context.MODE_PRIVATE)
        val foldersJson = prefs.getString(KEY_MUSIC_FOLDERS, "[]")
        try {
            val jsonArray = JSONArray(foldersJson)
            // Check if already exists
            for (i in 0 until jsonArray.length()) {
                if (jsonArray.getJSONObject(i).getString("uri") == uri) return
            }
            val newObj = JSONObject().apply {
                put("uri", uri)
                put("isLocal", isLocal)
                val rawName = uri.toUri().lastPathSegment ?: uri
                val cleanName = if (rawName.contains(":")) rawName.substringAfterLast(":") else rawName
                put("name", cleanName)
            }
            jsonArray.put(newObj)
            prefs.edit { putString(KEY_MUSIC_FOLDERS, jsonArray.toString()) }
            refreshWithCurrentFocus()
            Toast.makeText(requireContext(), "Folder added", Toast.LENGTH_SHORT).show()
        } catch (e: Exception) {
            e.printStackTrace()
        }
    }

    private fun getLocalIpAddress(): String? {
        try {
            val en = java.net.NetworkInterface.getNetworkInterfaces()
            while (en.hasMoreElements()) {
                val intf = en.nextElement()
                val enumIpAddr = intf.getInetAddresses()
                while (enumIpAddr.hasMoreElements()) {
                    val inetAddress = enumIpAddr.nextElement()
                    if (!inetAddress.isLoopbackAddress && inetAddress is java.net.Inet4Address) {
                        return inetAddress.hostAddress
                    }
                }
            }
        } catch (ex: Exception) {}
        return null
    }

    private fun setupTvEditText(editText: EditText) {
        editText.setOnEditorActionListener { v, _, _ ->
            val imm = v.context.getSystemService(Context.INPUT_METHOD_SERVICE) as android.view.inputmethod.InputMethodManager
            imm.hideSoftInputFromWindow(v.windowToken, 0)
            true
        }
        
        // Keep the IME closed when the dialog opens: auto-showing it covers the
        // Scan/Add buttons and sends the first D-pad presses to the keyboard.
        editText.showSoftInputOnFocus = false

        // Show keyboard only when OK/Center button is pressed
        editText.setOnClickListener { v ->
            val imm = v.context.getSystemService(Context.INPUT_METHOD_SERVICE) as android.view.inputmethod.InputMethodManager
            imm.showSoftInput(v, android.view.inputmethod.InputMethodManager.SHOW_IMPLICIT)
        }
    }

    private fun scanNetworkForSmb(user: String, pass: String) {
        val activity = activity ?: return
        val localIp = getLocalIpAddress()
        if (localIp == null) {
            Toast.makeText(activity, "Could not determine local IP", Toast.LENGTH_SHORT).show()
            return
        }
        val prefix = localIp.substring(0, localIp.lastIndexOf(".") + 1)
        
        val foundIps = mutableListOf<String>()
        val loadingToast = Toast.makeText(activity, "Scanning local network for SMB servers...", Toast.LENGTH_LONG)
        loadingToast.show()
        
        Thread {
            val timeout = 300 // ms
            val pool = java.util.concurrent.Executors.newFixedThreadPool(30)
            val futures = mutableListOf<java.util.concurrent.Future<*>>()
            
            for (i in 1..254) {
                val testIp = prefix + i
                futures.add(pool.submit {
                    try {
                        val socket = java.net.Socket()
                        socket.connect(java.net.InetSocketAddress(testIp, 445), timeout)
                        socket.close()
                        synchronized(foundIps) { foundIps.add(testIp) }
                    } catch (e: Exception) {}
                })
            }
            
            for (f in futures) {
                try { f.get() } catch (e: Exception) {}
            }
            pool.shutdown()
            
            activity.runOnUiThread {
                loadingToast.cancel()
                if (foundIps.isEmpty()) {
                    Toast.makeText(activity, "No SMB servers found on network.", Toast.LENGTH_LONG).show()
                } else {
                    val serverItems = foundIps.map { BrowseItem(it, it, R.drawable.ic_network, true) }
                    showBrowserDialog("Select SMB Server", BrowseAdapter(activity, serverItems), { which ->
                        val selectedIp = foundIps[which]
                        // Keep the credentials the user typed for the scan: they were
                        // dropped here, so the dialog came back empty and the share
                        // could not be listed after selecting a server.
                        showCredentialsDialog(selectedIp, user, pass)
                    }, onBack = { showAddSmbDialog() })
                }
            }
        }.start()
    }

    private fun showCredentialsDialog(ip: String, user: String = "", pass: String = "") {
        val activity = activity ?: return
        val view = LayoutInflater.from(activity).inflate(R.layout.dialog_add_smb, null)
        val editIp = view.findViewById<EditText>(R.id.edit_ip)
        val editShare = view.findViewById<EditText>(R.id.edit_share_name)
        val editUser = view.findViewById<EditText>(R.id.edit_username)
        val editPass = view.findViewById<EditText>(R.id.edit_password)

        editIp.setText(ip)
        editIp.isEnabled = false // Lock IP
        // Prefill what was used for the scan, so the user does not retype it.
        if (user.isNotEmpty()) editUser.setText(user)
        if (pass.isNotEmpty()) editPass.setText(pass)

        setupTvEditText(editShare)
        setupTvEditText(editUser)
        setupTvEditText(editPass)

        val dialog = AlertDialog.Builder(activity, android.R.style.Theme_DeviceDefault_Dialog_Alert)
            .setTitle("Credentials for $ip")
            .setIcon(R.drawable.ic_network)
            .setView(view)
            .create()

        // Create a horizontal layout for buttons
        val buttonRow = android.widget.LinearLayout(activity).apply {
            orientation = android.widget.LinearLayout.HORIZONTAL
            gravity = android.view.Gravity.CENTER
            setPadding(16, 16, 16, 16)
        }

        fun createBtn(text: String, onClick: () -> Unit) = android.widget.Button(activity).apply {
            this.text = text
            setOnClickListener {
                onClick()
                dialog.dismiss()
            }
            layoutParams = android.widget.LinearLayout.LayoutParams(0, android.widget.LinearLayout.LayoutParams.WRAP_CONTENT, 1.0f)
            isFocusable = true
        }

        buttonRow.addView(createBtn("Scan Shares") {
            val user = editUser.text.toString().trim()
            val pass = editPass.text.toString()
            scanSharesOnIp(ip, user, pass)
        })
        buttonRow.addView(createBtn("Add") {
            val share = editShare.text.toString().trim().removePrefix("/").removeSuffix("/")
            val user = editUser.text.toString().trim()
            val pass = editPass.text.toString()
            if (share.isNotEmpty()) {
                saveSmbShare(ip, share, user, pass)
            } else {
                Toast.makeText(activity, "Share Name is required", Toast.LENGTH_SHORT).show()
            }
        })

        (view as? android.view.ViewGroup)?.addView(buttonRow)
        dialog.show()
    }

    private fun viewConfiguredFolders() {
        val context = requireContext()
        val prefs = context.getSharedPreferences(PREFS_SETTINGS, Context.MODE_PRIVATE)
        val foldersJson = prefs.getString(KEY_MUSIC_FOLDERS, "[]")
        val smbJson = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).getString(KEY_SHARES, "[]")
        
        val browseItems = mutableListOf<BrowseItem>()
        val folderObjects = mutableListOf<JSONObject>()
        
        try {
            val localFolders = JSONArray(foldersJson)
            for (i in 0 until localFolders.length()) {
                val obj = localFolders.getJSONObject(i)
                folderObjects.add(obj)
                browseItems.add(BrowseItem("[Local] " + obj.getString("name"), obj.getString("uri"), R.drawable.ic_folder, true))
            }
            
            val smbFolders = JSONArray(smbJson)
            for (i in 0 until smbFolders.length()) {
                val obj = smbFolders.getJSONObject(i)
                val ip = obj.getString("ip")
                val share = obj.getString("share")
                val encShare = Uri.encode(share)
                val folderObj = JSONObject().apply {
                    put("uri", "smb://$ip/$encShare/")
                    put("isLocal", false)
                    put("isSmb", true)
                    put("index", i)
                }
                folderObjects.add(folderObj)
                browseItems.add(BrowseItem("[SMB] $share on $ip", folderObj.getString("uri"), R.drawable.ic_network_music, true))
            }
        } catch (e: Exception) {}

        if (browseItems.isEmpty()) {
            Toast.makeText(context, "No folders configured", Toast.LENGTH_SHORT).show()
            return
        }

        val adapter = BrowseAdapter(context, browseItems)
        AlertDialog.Builder(context, android.R.style.Theme_DeviceDefault_Dialog_Alert)
            .setTitle("Manage Folders (Select to Remove)")
            .setAdapter(adapter) { _, which ->
                val item = browseItems[which]
                AlertDialog.Builder(context, android.R.style.Theme_DeviceDefault_Dialog_Alert)
                    .setTitle("Remove Folder")
                    .setMessage("Are you sure you want to remove '${item.name}'?")
                    .setPositiveButton("Remove") { _, _ ->
                        removeFolder(folderObjects[which])
                    }
                    .setNegativeButton("Cancel", null)
                    .show()
            }
            .setNegativeButton("Close", null)
            .show()
    }

    private fun removeFolder(obj: JSONObject) {
        if (obj.optBoolean("isSmb")) {
            val prefs = requireContext().getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            val jsonArray = JSONArray(prefs.getString(KEY_SHARES, "[]"))
            val index = obj.getInt("index")
            val newArray = JSONArray()
            for (i in 0 until jsonArray.length()) {
                if (i != index) newArray.put(jsonArray.get(i))
            }
            prefs.edit { putString(KEY_SHARES, newArray.toString()) }
        } else {
            val prefs = requireContext().getSharedPreferences(PREFS_SETTINGS, Context.MODE_PRIVATE)
            val jsonArray = JSONArray(prefs.getString(KEY_MUSIC_FOLDERS, "[]"))
            val newArray = JSONArray()
            val uriToRemove = obj.getString("uri")
            for (i in 0 until jsonArray.length()) {
                if (jsonArray.getJSONObject(i).getString("uri") != uriToRemove) {
                    newArray.put(jsonArray.get(i))
                }
            }
            prefs.edit { putString(KEY_MUSIC_FOLDERS, newArray.toString()) }
            FolderGrants.removed(requireContext(), uriToRemove, (activity as? MainActivity)?.getController())
        }
        refreshWithCurrentFocus()
        Toast.makeText(requireContext(), "Folder removed", Toast.LENGTH_SHORT).show()
    }

    private fun resumeLastPlayed() {
        val settings = requireContext().getSharedPreferences(PREFS_SETTINGS, Context.MODE_PRIVATE)
        try {
            val (items, safeIndex, pos) = ResumeQueue.load(settings) ?: return

            val activity = activity as? MainActivity
            activity?.getController()?.let { controller ->
                controller.setMediaItems(items, safeIndex, pos)
                controller.prepare()
                // Set this explicitly because restoring a playlist does not always
                // inherit the service's previous playWhenReady state.
                controller.playWhenReady = true
                controller.play()
                
                val intent = android.content.Intent(requireContext(), NowPlayingActivity::class.java)
                startActivity(intent)
            }
        } catch (e: Exception) {
            e.printStackTrace()
        }
    }

    private fun clearRecentFiles() {
        val prefs = requireContext().getSharedPreferences(PREFS_SETTINGS, Context.MODE_PRIVATE)
        prefs.edit { putString("recent_list", "[]") }
        FolderGrants.reconcile(requireContext(), (activity as? MainActivity)?.getController())
        refreshWithCurrentFocus()
        Toast.makeText(requireContext(), "Recent files cleared", Toast.LENGTH_SHORT).show()
    }

    private fun showRecentFilesMenu() {
        val prefs = requireContext().getSharedPreferences(PREFS_SETTINGS, Context.MODE_PRIVATE)
        val isEnabled = prefs.getBoolean(KEY_RECENT, true)
        val items = listOf(
            DialogOptionItem(
                if (isEnabled) "Remember Recent Files: Enabled" else "Remember Recent Files: Disabled",
                R.drawable.ic_history
            ),
            DialogOptionItem("Clear Recent List", R.drawable.ic_clear_history)
        )
        val adapter = DialogOptionAdapter(requireContext(), items)
        AlertDialog.Builder(requireContext(), android.R.style.Theme_DeviceDefault_Dialog_Alert)
            .setTitle("Recent Files Settings")
            .setAdapter(adapter) { _, which ->
                when (which) {
                    0 -> {
                        toggleRecentFiles()
                        showRecentFilesMenu() // Show again to reflect toggle
                    }
                    1 -> clearRecentFiles()
                }
            }
            .setNegativeButton("Back", null)
            .show()
    }

    private fun showScanLibraryMenu() {
        val prefs = requireContext().getSharedPreferences(PREFS_SETTINGS, Context.MODE_PRIVATE)
        val autoScan = prefs.getBoolean(KEY_AUTO_SCAN, true)
        val items = listOf(
            DialogOptionItem("Find Playlists Now", R.drawable.ic_scan_library),
            DialogOptionItem(
                if (autoScan) "Automatic Library Scan: Enabled" else "Automatic Library Scan: Disabled",
                R.drawable.ic_auto_scan
            )
        )
        val adapter = DialogOptionAdapter(requireContext(), items)
        AlertDialog.Builder(requireContext(), android.R.style.Theme_DeviceDefault_Dialog_Alert)
            .setTitle("Scan Library Settings")
            .setAdapter(adapter) { _, which ->
                when (which) {
                    0 -> showScanConfirmationDialog()
                    1 -> {
                        toggleAutoScan()
                        showScanLibraryMenu() // Show again to reflect toggle
                    }
                }
            }
            .setNegativeButton("Back", null)
            .show()
    }

    private fun showScanConfirmationDialog() {
        AlertDialog.Builder(requireContext(), android.R.style.Theme_DeviceDefault_Dialog_Alert)
            .setTitle("Perform Scan")
            .setIcon(R.drawable.ic_scan_library)
            .setMessage("Find playlists in all configured local folders and SMB shares?")
            .setPositiveButton("Yes") { _, _ -> performLibraryScan() }
            .setNegativeButton("No", null)
            .show()
    }

    private fun toggleAutoScan() {
        val prefs = requireContext().getSharedPreferences(PREFS_SETTINGS, Context.MODE_PRIVATE)
        // Same default as isAutoScanEnabled()/showScanLibraryMenu(), so the toggle
        // flips the value the card actually displays when the pref was never written.
        val current = prefs.getBoolean(KEY_AUTO_SCAN, true)
        prefs.edit { putBoolean(KEY_AUTO_SCAN, !current) }
        playlistScanGeneration++
        scannedSources = null
        refreshWithCurrentFocus()
    }

    private fun showNetworkSettingsMenu() {
        val prefs = requireContext().getSharedPreferences(PREFS_SETTINGS, Context.MODE_PRIVATE)
        val isEnabled = prefs.getBoolean(KEY_NETWORK_BUFFER, true)
        val isReconnectEnabled = prefs.getBoolean(KEY_AUTO_RECONNECT, true)
        val items = listOf(
            DialogOptionItem(
                if (isEnabled) "Enhanced Network Buffer: Enabled" else "Enhanced Network Buffer: Disabled",
                R.drawable.ic_network_buffer
            ),
            DialogOptionItem(
                if (isReconnectEnabled) "Auto Reconnect (Radio): Enabled" else "Auto Reconnect (Radio): Disabled",
                R.drawable.ic_sync
            )
        )
        val adapter = DialogOptionAdapter(requireContext(), items)
        AlertDialog.Builder(requireContext(), android.R.style.Theme_DeviceDefault_Dialog_Alert)
            .setTitle("Network Settings")
            .setAdapter(adapter) { _, which ->
                when (which) {
                    0 -> {
                        val current = prefs.getBoolean(KEY_NETWORK_BUFFER, true)
                        prefs.edit { putBoolean(KEY_NETWORK_BUFFER, !current) }
                        showNetworkSettingsMenu()
                        refreshWithCurrentFocus()
                    }
                    1 -> {
                        val current = prefs.getBoolean(KEY_AUTO_RECONNECT, true)
                        prefs.edit { putBoolean(KEY_AUTO_RECONNECT, !current) }
                        showNetworkSettingsMenu()
                        refreshWithCurrentFocus()
                    }
                }
            }
            .setNegativeButton("Back", null)
            .show()
    }

    private fun performLibraryScan() {
        Toast.makeText(requireContext(), "Finding playlists…", Toast.LENGTH_SHORT).show()
        updatePlaylistRow(manual = true)
    }

    // ---------------------------------------------------------------------------
    // USB reset on release (usbdevfs hand-back behaviour)
    // ---------------------------------------------------------------------------

    private fun getUsbResetSubtitle(): String {
        val on = requireContext().getSharedPreferences(PREFS_SETTINGS, Context.MODE_PRIVATE)
            .getBoolean("usb_reset_on_release", true)
        return if (on) "Enabled — DAC soft-replugged on hand-back"
        else "Disabled — other apps keep the DAC"
    }

    /**
     * Tap to flip whether the usbdevfs driver soft-replugs (USBDEVFS_RESET) the DAC
     * when handing it back. The reset is what makes the kernel rebind the system
     * USB-audio driver, but re-creating the ALSA card leaves some boxes unable to
     * reach the DAC from any other app until a reboot — so it is switchable.
     */
    private fun toggleUsbResetOnRelease() {
        val ctx = requireContext()
        val prefs = ctx.getSharedPreferences(PREFS_SETTINGS, Context.MODE_PRIVATE)
        val next = !prefs.getBoolean("usb_reset_on_release", true)
        prefs.edit { putBoolean("usb_reset_on_release", next) }
        // Read when the player is built, so rebuild it for the change to apply.
        PlaybackService.instance?.applyOutputModeAudioReset()
        Toast.makeText(
            ctx,
            if (next) "DAC will be soft-replugged on release"
            else "DAC released without a USB reset — other apps keep the device",
            Toast.LENGTH_LONG
        ).show()
        refreshWithCurrentFocus()
    }

    // ---------------------------------------------------------------------------
    // Debug log (adb-free diagnostics)
    // ---------------------------------------------------------------------------

    private fun getDebugLogSubtitle(): String {
        val ctx = requireContext()
        if (!DebugLog.isEnabled(ctx)) return "Off"
        if (!DebugLogServer.isEnabled(ctx)) return "On — ${DebugLog.lineCount()} lines, not shared"
        val port = DebugLogServer.getPort().takeIf { it > 0 } ?: DebugLogServer.getConfiguredPort(ctx)
        return "http://${getLocalIp()}:$port  (${DebugLog.lineCount()} lines)"
    }

    private fun updateDebugLogCard() {
        replaceSettingsCard("Debug Log", getDebugLogSubtitle())
    }

    /**
     * Diagnostics for boxes where adb cannot run while the USB DAC is connected:
     * turning on USB debugging switches the shared USB port to device mode and
     * the DAC disappears. [DebugLog] captures the app's own logcat to a file on
     * the box and [DebugLogServer] can serve it over Wi-Fi (or the file can be
     * read on the TV / copied off it later).
     */
    private fun showDebugLogDialog() {
        val ctx = requireContext()
        val enabled = DebugLogServer.isEnabled(ctx)
        val port = DebugLogServer.getPort().takeIf { it > 0 } ?: DebugLogServer.getConfiguredPort(ctx)
        val url = "http://${getLocalIp()}:$port"
        val file = DebugLog.logFile(ctx)?.absolutePath ?: "unavailable"

        val message = buildString {
            append("Captures this app's log to a file on the box, and can serve it over Wi-Fi.\n")
            append("Useful when USB debugging is off (or disconnects the DAC), so adb is unavailable.\n\n")
            append("Capturing: ${DebugLog.status()}\n")
            append("Lines in memory: ${DebugLog.lineCount()}\n")
            append("Log file: $file\n")
            if (enabled) {
                append("Sharing: ${if (DebugLogServer.isRunning()) "on" else "starting…"} — $url\n")
                append("Username: debug   Password: ${DebugLogServer.accessCode}\n")
                append("Also available: ${url}/log  ${url}/status\n")
            } else {
                append("Sharing: off\n")
            }
        }
        val captureOn = DebugLog.isEnabled(ctx)
        val items = listOf(
            DialogOptionItem(
                if (captureOn) "Debug Log: On" else "Debug Log: Off",
                R.drawable.ic_debug_log
            ),
            DialogOptionItem(
                if (enabled) "Share Over Wi-Fi: Enabled" else "Share Over Wi-Fi: Disabled",
                R.drawable.ic_network_music
            ),
            DialogOptionItem("View Last 200 Lines", R.drawable.ic_history),
            DialogOptionItem("Clear Log", R.drawable.ic_clear_history)
        )
        showMessageOptionsDialog("Debug Log", R.drawable.ic_debug_log, message, items) { which ->
                when (which) {
                    0 -> {
                        val on = !captureOn
                        DebugLog.setEnabled(ctx, on)
                        // Nothing new would reach a shared log, so stop sharing too.
                        if (!on && DebugLogServer.isEnabled(ctx)) DebugLogServer.setEnabled(ctx, false)
                        Toast.makeText(
                            ctx,
                            if (on) "Debug log on — capturing this app's log"
                            else "Debug log off — capture stopped (existing lines kept until cleared)",
                            Toast.LENGTH_LONG
                        ).show()
                        updateDebugLogCard()
                        showDebugLogDialog()
                    }
                    1 -> {
                        val on = !DebugLogServer.isEnabled(ctx)
                        // Sharing an empty, stopped log is pointless: sharing turns capture on.
                        if (on && !DebugLog.isEnabled(ctx)) DebugLog.setEnabled(ctx, true)
                        DebugLogServer.setEnabled(ctx, on)
                        Toast.makeText(
                            ctx,
                            if (on) "Log shared at $url" else "Log sharing off",
                            Toast.LENGTH_LONG
                        ).show()
                        updateDebugLogCard()
                        showDebugLogDialog()
                    }
                    2 -> showDebugLogViewer()
                    3 -> {
                        DebugLog.clear()
                        Toast.makeText(ctx, "Debug log cleared", Toast.LENGTH_SHORT).show()
                        updateDebugLogCard()
                        showDebugLogDialog()
                    }
                }
        }
    }

    private fun showDebugLogViewer() {
        val ctx = requireContext()
        val textView = android.widget.TextView(ctx).apply {
            text = DebugLog.text(200).ifBlank { "(log is empty)" }
            textSize = 10f
            typeface = android.graphics.Typeface.MONOSPACE
            setTextColor(0xFFDDDDDD.toInt())
            setTextIsSelectable(true)
            setPadding(24, 16, 24, 16)
        }
        val scroll = android.widget.ScrollView(ctx).apply { addView(textView) }
        AlertDialog.Builder(ctx, android.R.style.Theme_DeviceDefault_Dialog_Alert)
            .setTitle("Debug Log — Last 200 Lines")
            .setView(scroll)
            .setPositiveButton("Close", null)
            .show()
    }

    private fun showAboutDialog() {
        val versionName = try {
            requireContext().packageManager.getPackageInfo(requireContext().packageName, 0).versionName
        } catch (e: Exception) { "Unknown" }

        val buildDate = java.text.SimpleDateFormat("yyyy-MM-dd", java.util.Locale.getDefault())
            .format(java.util.Date(BuildConfig.BUILD_TIME))

        val buildTime = java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale.getDefault())
            .format(java.util.Date(BuildConfig.BUILD_TIME))

        val context = requireContext()
        val logoSize = (96 * context.resources.displayMetrics.density).toInt()
        val logo = android.widget.ImageView(context).apply {
            setImageResource(R.mipmap.ic_launcher)
            layoutParams = android.widget.LinearLayout.LayoutParams(logoSize, logoSize)
        }
        val textView = android.widget.TextView(context).apply {
            text = "Release: $versionName\nBuild Date: $buildDate\nBuild Time: $buildTime\n\nGitHub: https://github.com/antoxa78/BitperfectPlayer\n\nA high-fidelity music player for Android TV."
            textSize = 14f
            setPadding(16, 16, 16, 16)
        }
        val layout = android.widget.LinearLayout(context).apply {
            orientation = android.widget.LinearLayout.VERTICAL
            gravity = android.view.Gravity.CENTER
            setPadding(16, 8, 16, 8)
            addView(logo)
            addView(textView)
        }

        AlertDialog.Builder(context, android.R.style.Theme_DeviceDefault_Dialog_Alert)
            .setTitle("About Bitperfect Player")
            .setView(layout)
            .setPositiveButton("OK", null)
            .show()
    }

    private fun handleAction(actionId: String) {
        val activity = activity as? MainActivity
        when {
            actionId == "action:Internal Storage" -> {
                checkAndBrowseInternalStorage()
            }
            actionId == "action:External Drive" -> {
                showExternalDrivesDialog()
            }
            actionId == "action:Add SMB Source" -> {
                showAddSmbDialog()
            }
            actionId == "action:Player Color Scheme" -> {
                showColorSchemeDialog()
            }
            actionId == "action:Screensaver" -> {
                showScreensaverSettings()
            }
            actionId == "action:Resume Playback" -> {
                toggleResumePlayback()
            }
            actionId == "action:Recent Files" -> {
                showRecentFilesMenu()
            }
            actionId == "action:Network Settings" -> {
                showNetworkSettingsMenu()
            }
            actionId == "action:Music Folders" -> {
                manageMusicFolders()
            }
            actionId == "action:Scan Library" -> {
                showScanLibraryMenu()
            }
            actionId == "action:Waveform Type" -> {
                showWaveformTypeDialog()
            }
            actionId == "action:Resume Last Played" -> {
                resumeLastPlayed()
            }
            actionId == "action:USB DAC" -> {
                showUsbDacDialog()
            }
            actionId == "action:Audio Output" -> {
                showAudioOutputDialog()
            }
            actionId == "action:LAN Player Control" -> {
                showLanControlDialog()
            }
            actionId == "action:DLNA Renderer" -> {
                showDlnaRendererDialog()
            }
            actionId == "action:DSD Output" -> {
                showDsdOutputDialog()
            }
            actionId == "action:Debug Log" -> {
                showDebugLogDialog()
            }
            actionId == "action:USB Reset On Release" -> {
                toggleUsbResetOnRelease()
            }
            actionId == "action:About" -> {
                showAboutDialog()
            }
            actionId == "action:Exit" -> {
                AlertDialog.Builder(requireContext(), android.R.style.Theme_DeviceDefault_Dialog_Alert)
                    .setTitle("Exit")
                    .setMessage("Are you sure you want to exit?")
                    .setPositiveButton("Yes") { _, _ ->
                        // Ask the service to save its state synchronously before we
                        // kill the process, so the last playback position is not lost
                        // (BUG-6: System.exit(0) previously raced with apply()).
                        PlaybackService.instance?.saveCurrentPositionSync()
                        val prefsX = requireContext().getSharedPreferences(PREFS_SETTINGS, Context.MODE_PRIVATE)
                        val keepLan = prefsX.getBoolean("mpd_enabled", true) &&
                            prefsX.getBoolean("mpd_autostart", false)
                        if (keepLan) {
                            // Stop playback but leave PlaybackService (and its MPD
                            // server) running in the foreground so MALP keeps working.
                            PlaybackService.instance?.stopPlaybackKeepLanControl()
                            activity?.finishAffinity()
                        } else {
                            // Request the DAC release before killing the process.
                            // releaseUsbForIdle() only starts a USBDEVFS_RESET soft-replug
                            // on a background thread — the kernel can take several seconds
                            // to re-probe the USB sound card afterward (the same window
                            // applyOutputModeAudioReset() already waits out). A short fixed
                            // delay before System.exit(0) was not enough for that race;
                            // wait for the (bounded) release instead, or the usbdevfs
                            // driver's exclusive USB claim stays in place, silencing every
                            // other app on that DAC until it is replugged.
                            activity?.stopService(android.content.Intent(requireContext(), PlaybackService::class.java))
                            activity?.finishAffinity()
                            val service = PlaybackService.instance
                            if (service != null) {
                                service.prepareForProcessExit { System.exit(0) }
                            } else {
                                System.exit(0)
                            }
                        }
                    }
                    .setNegativeButton("No", null)
                    .show()
            }
            actionId.startsWith("action:NOW_") -> {
                val intent = android.content.Intent(requireContext(), NowPlayingActivity::class.java)
                startActivity(intent)
            }
        }
    }

    companion object {
        /** Leanback headers sidebar colour for the current theme (always dark, accent-tinted). */
        fun getSidebarColor(context: Context): Int = ColorThemes.current(context).sidebar

        /** Accent colour of the current theme. */
        fun getThemeColor(context: Context): Int = ColorThemes.current(context).accent
    }
}
