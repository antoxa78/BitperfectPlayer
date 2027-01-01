package com.antoxa78.bitperfectplayer

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.drawable.Animatable
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.Drawable
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.ProgressBar
import android.widget.TextView
import java.lang.ref.WeakReference
import androidx.appcompat.content.res.AppCompatResources
import androidx.leanback.widget.ImageCardView
import androidx.leanback.widget.Presenter
import androidx.media3.common.MediaItem

/**
 * Menu cards. [progressProvider] supplies the current track's progress as a 0..1
 * fraction (null when unknown, e.g. radio) for the Now Playing card's progress bar;
 * it is polled once a second only while that card is bound.
 */
class CardPresenter(
    private val onLongClickListener: ((MediaItem) -> Unit)? = null,
    private val progressProvider: (() -> Float?)? = null,
) : Presenter() {

    companion object {
        private val EXIT_TINT = 0xFFFF5252.toInt()

        /** Draw card icons on a soft circle in the tint colour (false = bare glyph). */
        private const val ICON_BACKDROP = true

        fun themeColorFor(context: Context): Int = ColorThemes.current(context).accent

        /** Corner radius of the cards: the row presenter's clip and the focus ring share it. */
        fun cornerRadiusPx(context: Context): Float = 8f * context.resources.displayMetrics.density

        private const val PROGRESS_TICK_MS = 1_000L

        /**
         * Last decoded Now Playing cover, keyed by the artwork byte array's identity:
         * the controls row is rebuilt on every player event, and re-decoding the same
         * cover on each rebind would churn the main thread for nothing.
         */
        private var cachedArtKey: Int = 0
        private var cachedArt: Bitmap? = null

        private fun decodeArtwork(bytes: ByteArray): Bitmap? {
            val key = System.identityHashCode(bytes) * 31 + bytes.size
            if (key == cachedArtKey) return cachedArt
            val bitmap = Artwork.decode(bytes)
            cachedArtKey = key
            cachedArt = bitmap
            return bitmap
        }
    }

    private val progressHandler = Handler(Looper.getMainLooper())
    private var progressBarRef: WeakReference<ProgressBar>? = null
    private val progressTicker = object : Runnable {
        override fun run() {
            val bar = progressBarRef?.get() ?: return
            // Home screen covered (Now Playing open): idle at a slow tick
            // instead of polling the controller every second off-screen.
            if (bar.isShown) updateProgress(bar)
            progressHandler.postDelayed(this, if (bar.isShown) PROGRESS_TICK_MS else PROGRESS_TICK_MS * 5)
        }
    }

    private fun updateProgress(bar: ProgressBar) {
        val fraction = progressProvider?.invoke()
        if (fraction == null) {
            bar.visibility = View.GONE
        } else {
            bar.visibility = View.VISIBLE
            bar.progress = (fraction.coerceIn(0f, 1f) * bar.max).toInt()
        }
    }

    private fun startProgressTicker(bar: ProgressBar) {
        progressBarRef = WeakReference(bar)
        progressHandler.removeCallbacks(progressTicker)
        updateProgress(bar)
        progressHandler.postDelayed(progressTicker, PROGRESS_TICK_MS)
    }

    private fun stopProgressTicker(bar: ProgressBar?) {
        if (bar == null || progressBarRef?.get() === bar) {
            progressHandler.removeCallbacks(progressTicker)
            progressBarRef = null
        }
    }

    override fun onCreateViewHolder(parent: ViewGroup): ViewHolder {
        val cardView = object : ImageCardView(parent.context) {
            // Leanback marks the focused card selected: brighten its title area in the theme tint.
            override fun setSelected(selected: Boolean) {
                super.setSelected(selected)
                applyInfoAreaColor(this, selected)
            }
        }.apply {
            isFocusable         = true
            isFocusableInTouchMode = true
        }
        // Track progress along the card's bottom edge; only the Now Playing card
        // shows it (see onBindViewHolder), every other card keeps it GONE.
        val density = parent.context.resources.displayMetrics.density
        cardView.addView(ProgressBar(parent.context, null, android.R.attr.progressBarStyleHorizontal).apply {
            id = R.id.card_progress
            max = 1000
            visibility = View.GONE
            isFocusable = false
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, (4f * density).toInt(), Gravity.BOTTOM
            )
        })
        return ViewHolder(cardView)
    }

    override fun onBindViewHolder(viewHolder: ViewHolder, item: Any?) {
        val mediaItem = item as? MediaItem ?: return
        val cardView  = viewHolder.view as? ImageCardView ?: return
        val context   = cardView.context
        val theme      = ColorThemes.current(context)
        val themeColor = theme.accent
        cardView.setTag(R.id.card_theme_tag, theme)
        applyInfoAreaColor(cardView, cardView.isSelected)

        cardView.titleText   = mediaItem.mediaMetadata.title
        cardView.contentText = mediaItem.mediaMetadata.artist ?: mediaItem.mediaMetadata.subtitle
        cardView.setMainImageDimensions(313, 176)
        cardView.mainImageView?.apply {
            scaleType = ImageView.ScaleType.FIT_CENTER
            setPadding(24, 24, 24, 24)
            // A soft theme-tinted tile behind the icon, so the card reads as one surface
            // with its title area instead of an icon floating over the page.
            background = ColorThemes.cardImageBackground(theme)
        }
        cardView.findViewById<TextView>(androidx.leanback.R.id.title_text)?.setTextColor(Color.WHITE)
        cardView.findViewById<TextView>(androidx.leanback.R.id.content_text)?.setTextColor(theme.cardSubtitle)

        val iconRes = resolveIconRes(context, mediaItem)
        val isNowPlaying = mediaItem.mediaId.startsWith("action:NOW_")
        // Real cover art on the Now Playing card when the track carries it (the
        // fragment puts the embedded artwork bytes into the card's metadata);
        // otherwise the animated equalizer stays as the placeholder.
        val artwork = if (isNowPlaying) {
            mediaItem.mediaMetadata.artworkData?.let { decodeArtwork(it) }
        } else null
        cardView.mainImageView?.apply {
            if (artwork != null) {
                // Whole cover, full height of the image area; the theme wash
                // fills the sides instead of cropping the art to a band.
                scaleType = ImageView.ScaleType.FIT_CENTER
                setPadding(0, 0, 0, 0)
                background = ColorThemes.cardImageBackground(theme)
            } else {
                scaleType = ImageView.ScaleType.FIT_CENTER
                setPadding(24, 24, 24, 24)
                background = ColorThemes.cardImageBackground(theme)
            }
        }
        // Path-drawn icons stay sharp when Leanback zooms the focused card; fall back to the
        // plain resource if a drawable can't be parsed as a single-colour vector.
        val drawable: Drawable? = when {
            artwork != null -> BitmapDrawable(context.resources, artwork)
            isNowPlaying -> EqualizerDrawable(ICON_BACKDROP)
            else -> MenuIcons.glyph(context, iconRes)?.let { MenuIconDrawable(it, ICON_BACKDROP) }
                ?: AppCompatResources.getDrawable(context, iconRes)?.mutate()
        }

        // Exit button is always red; everything else uses the current theme colour.
        // Cover art is never tinted.
        if (artwork == null) {
            drawable?.setTint(if (iconRes == R.drawable.ic_exit) EXIT_TINT else themeColor)
        }

        cardView.mainImage = drawable

        if (drawable is Animatable) {
            if (mediaItem.mediaId.startsWith("action:NOW_PAUSED:")) drawable.stop() else drawable.start()
        }

        val progressBar = cardView.findViewById<ProgressBar>(R.id.card_progress)
        if (progressBar != null) {
            progressBar.progressTintList =
                android.content.res.ColorStateList.valueOf(themeColor)
            progressBar.progressBackgroundTintList =
                android.content.res.ColorStateList.valueOf(0x33FFFFFF)
            if (isNowPlaying && progressProvider != null) {
                startProgressTicker(progressBar)
            } else {
                stopProgressTicker(progressBar)
                progressBar.visibility = View.GONE
            }
        }

        cardView.setOnLongClickListener {
            onLongClickListener?.invoke(mediaItem)
            true
        }
    }

    override fun onUnbindViewHolder(viewHolder: ViewHolder) {
        val cardView = viewHolder.view as? ImageCardView
        // The progress ticker must not outlive the bound card (it holds the bar
        // weakly, but a ticking handler would keep waking the main thread).
        stopProgressTicker(cardView?.findViewById(R.id.card_progress))
        cardView?.mainImage = null
        cardView?.setOnLongClickListener(null)
    }

    // ---------------------------------------------------------------------------
    // Private helpers
    // ---------------------------------------------------------------------------

    private fun applyInfoAreaColor(cardView: ImageCardView, selected: Boolean) {
        val theme = cardView.getTag(R.id.card_theme_tag) as? ColorThemes.Theme
            ?: ColorThemes.current(cardView.context)
        cardView.setInfoAreaBackgroundColor(if (selected) theme.cardInfoFocused else theme.cardInfo)
        // Accent ring around the focused card, on top of Leanback's zoom and dimmer.
        cardView.foreground = if (selected)
            ColorThemes.cardFocusRing(cardView.context, theme, cornerRadiusPx(cardView.context))
        else null
    }

    private fun resolveIconRes(context: Context, mediaItem: MediaItem): Int {
        val id = mediaItem.mediaId
        return when {
            id.startsWith("action:USB DAC")              -> R.drawable.ic_dac
            id.startsWith("action:Audio Output")         -> PlaybackService.currentAudioOutputIconRes(context)
            id.startsWith("action:Add Local")            -> R.drawable.ic_add
            id.startsWith("action:External Drive")       -> R.drawable.ic_usb
            id.startsWith("action:Add SMB")              -> R.drawable.ic_add_network
            id.startsWith("action:Screensaver")          -> R.drawable.ic_screensaver
            id.startsWith("action:DSD Output")           -> R.drawable.ic_dsd
            id.startsWith("action:Resume Last")          -> R.drawable.ic_resume_last
            id.startsWith("action:Resume")               -> R.drawable.ic_resume_playback
            id.startsWith("action:Recent")               -> R.drawable.ic_history
            id.startsWith("action:Network Settings")     -> R.drawable.ic_network_settings
            id.startsWith("action:Scan Library")         -> R.drawable.ic_scan_library
            id.startsWith("action:About")                -> R.drawable.ic_info
            id.startsWith("action:Music Folders")        -> R.drawable.ic_folder_music
            id.startsWith("action:Internal Storage")     -> R.drawable.ic_storage
            id.startsWith("action:NOW_")                 -> R.drawable.anim_playing
            id.startsWith("action:Exit")                 -> R.drawable.ic_exit
            id.startsWith("action:Player Color Scheme")  -> R.drawable.ic_palette
            id.startsWith("action:Waveform Type")        -> R.drawable.ic_waveform
            id.startsWith("action:LAN Player Control")   -> R.drawable.ic_lan_control
            id.startsWith("action:Debug Log")            -> R.drawable.ic_debug_log
            id.startsWith("action:USB Reset On Release") -> R.drawable.ic_usb
            id.startsWith("smb://")                   -> R.drawable.ic_network_music
            PlaylistParser.isPlaylistName(id) -> {
                if (id.startsWith("content://")) R.drawable.ic_playlist_local else R.drawable.ic_playlist
            }
            mediaItem.mediaMetadata.artist?.contains("Playlist") == true -> {
                if (id.startsWith("content://")) R.drawable.ic_playlist_local else R.drawable.ic_playlist
            }
            id.startsWith("content://")               -> R.drawable.ic_folder_music
            else                                      -> R.drawable.ic_audio
        }
    }
}
