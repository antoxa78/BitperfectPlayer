package com.example.bitperfectplayer

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.util.UnstableApi
import androidx.media3.common.util.Util
import androidx.media3.datasource.BaseDataSource
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.exoplayer.drm.DrmSessionManagerProvider
import androidx.media3.exoplayer.source.ClippingMediaSource
import androidx.media3.exoplayer.source.MediaSource
import androidx.media3.exoplayer.source.ProgressiveMediaExtractor
import androidx.media3.exoplayer.source.ProgressiveMediaSource
import androidx.media3.exoplayer.upstream.LoadErrorHandlingPolicy
import androidx.media3.extractor.Extractor
import androidx.media3.extractor.ExtractorsFactory

/**
 * Routes DSD items to dedicated sources; everything else is delegated to the
 * wrapped [MediaSource.Factory] unchanged:
 *  - SACD track items ("sacd:..." mediaIds) -> [SacdMediaExtractor]
 *  - .dsf / .dff files -> [DsdFileExtractor], read through [dataSourceFactory]
 *    (local, content:// and SMB alike).
 * Whether DSD is sent as DoP or converted to PCM is decided from
 * [PlaybackService.isDopOutputActive] each time a track starts loading.
 *
 * WavPack (.wv) files are routed here too, to [WavPackExtractor], because Media3 has no
 * WavPack extractor. Monkey's Audio (.ape/.mac) is routed to [ApeExtractor] for the same
 * reason. Like the DSD check these are filename tests, so content:// URIs are resolved
 * through the provider first; an explicitly supplied audio/x-ape MIME is also honored.
 */
@OptIn(UnstableApi::class)
class SacdMediaSourceFactory(
    private val delegate: MediaSource.Factory,
    private val context: Context? = null,
    private val dataSourceFactory: DataSource.Factory? = null,
) : MediaSource.Factory {

    private var loadErrorHandlingPolicy: LoadErrorHandlingPolicy? = null

    override fun setDrmSessionManagerProvider(
        drmSessionManagerProvider: DrmSessionManagerProvider
    ): MediaSource.Factory {
        delegate.setDrmSessionManagerProvider(drmSessionManagerProvider)
        return this
    }

    override fun setLoadErrorHandlingPolicy(
        loadErrorHandlingPolicy: LoadErrorHandlingPolicy
    ): MediaSource.Factory {
        delegate.setLoadErrorHandlingPolicy(loadErrorHandlingPolicy)
        this.loadErrorHandlingPolicy = loadErrorHandlingPolicy
        return this
    }

    override fun getSupportedTypes(): IntArray = delegate.getSupportedTypes()

    override fun createMediaSource(mediaItem: MediaItem): MediaSource {
        // Route on the "sacd:" mediaId prefix we stamp in buildTrackMediaItems.
        // localConfiguration/mimeType is not reliable here: media3 strips the
        // local configuration for sources created via the session, so gate on
        // the machine-readable mediaId alone.
        val info = SacdSupport.parseTrackInfo(mediaItem.mediaId)
        if (info != null) return maybeClip(mediaItem, createSacdSource(info, mediaItem))

        val dsf = dataSourceFactory
        val uri = mediaItem.localConfiguration?.uri?.toString() ?: mediaItem.mediaId
        if (dsf != null && DsdFileExtractor.isDsdFileUri(uri)) {
            return maybeClip(mediaItem, createDsdFileSource(mediaItem, dsf))
        }
        if (dsf != null && WavPackSupport.canOpen(uri, context) &&
            WavPackExtractor.isWavPackUri(uri)) {
            return createWavPackSource(mediaItem, uri)
        }
        val mimeType = mediaItem.localConfiguration?.mimeType
        if (ApeSupport.canOpen(uri, context) &&
            (ApeSupport.isApeUri(uri) || ApeSupport.isApeMime(mimeType))) {
            return createApeSource(mediaItem, uri)
        }
        if (dsf != null && context != null && uri.startsWith("content://") &&
            Util.inferContentTypeForUriAndMimeType(Uri.parse(uri), mediaItem.localConfiguration?.mimeType) == C.CONTENT_TYPE_OTHER &&
            mediaItem.localConfiguration?.drmConfiguration == null) {
            return maybeClip(mediaItem, createDocumentSource(mediaItem, uri, dsf))
        }
        // DefaultMediaSourceFactory applies the item's ClippingConfiguration itself.
        return delegate.createMediaSource(mediaItem)
    }

    /**
     * ProgressiveMediaSource.Factory ignores [MediaItem.clippingConfiguration];
     * only DefaultMediaSourceFactory wraps sources in a [ClippingMediaSource].
     * Sources built here must do it themselves, or a CUE track over a .wv/.dsf/.dff
     * file plays the whole file instead of its slice. Same arguments as Media3
     * 1.5.1's DefaultMediaSourceFactory.maybeClipMediaSource. Both extractors expose
     * a seekable SeekMap, which ClippingMediaSource requires for a non-zero start.
     */
    private fun maybeClip(mediaItem: MediaItem, source: MediaSource): MediaSource {
        val c = mediaItem.clippingConfiguration
        if (c == MediaItem.ClippingConfiguration.UNSET) return source
        return ClippingMediaSource(
            source,
            Util.msToUs(c.startPositionMs),
            Util.msToUs(c.endPositionMs),
            /* enableInitialDiscontinuity= */ !c.startsAtKeyFrame,
            /* allowDynamicClippingUpdates= */ c.relativeToLiveWindow,
            /* relativeToDefaultPosition= */ c.relativeToDefaultPosition,
        )
    }

    /**
     * content:// URIs often carry no file name (MediaStore ids, some document
     * providers), so the extension check alone would send a DSF/DFF to the
     * default extractors, which cannot play it: ask the provider for the
     * display name instead.
     */
    private fun createDocumentSource(item: MediaItem, uri: String, dsf: DataSource.Factory): MediaSource {
        // DataSource.open and Extractor.init both run on the loader. Neither creating a
        // source nor creating a period should need to contact the document provider.
        val name by lazy {
            runCatching {
                context?.contentResolver?.query(Uri.parse(uri), arrayOf(OpenableColumns.DISPLAY_NAME),
                    null, null, null)?.use { if (it.moveToFirst()) it.getString(0) else null }
            }.getOrNull().orEmpty()
        }
        val factory = ProgressiveMediaSource.Factory(DataSource.Factory {
            object : DataSource {
                private var active: DataSource? = null
                private val listeners = mutableListOf<androidx.media3.datasource.TransferListener>()
                override fun addTransferListener(listener: androidx.media3.datasource.TransferListener) {
                    listeners.add(listener)
                    active?.addTransferListener(listener)
                }
                override fun open(dataSpec: DataSpec): Long {
                    val source = if (WavPackExtractor.isWavPackUri(name) || ApeSupport.isApeUri(name)) {
                        PassthroughDataSource()
                    } else {
                        dsf.createDataSource()
                    }
                    active = source
                    listeners.forEach(source::addTransferListener)
                    return source.open(dataSpec)
                }
                override fun read(buffer: ByteArray, offset: Int, length: Int) = active!!.read(buffer, offset, length)
                override fun getUri(): Uri = active?.uri ?: Uri.parse(uri)
                override fun close() { try { active?.close() } finally { active = null } }
            }
        }, ProgressiveMediaExtractor.Factory {
            object : ProgressiveMediaExtractor {
                private var extractor: ProgressiveMediaExtractor? = null
                override fun init(dataReader: androidx.media3.common.DataReader, resource: Uri, headers: Map<String, List<String>>,
                                  position: Long, length: Long, output: androidx.media3.extractor.ExtractorOutput) {
                    val selected = extractor ?: when {
                        WavPackExtractor.isWavPackUri(name) -> WavPackProgressiveMediaExtractor { WavPackSupport.openAccess(uri, context) }
                        ApeSupport.isApeUri(name) -> ApeProgressiveMediaExtractor { ApeSupport.openAccess(uri, context) }
                        else -> androidx.media3.exoplayer.source.BundledExtractorsAdapter(
                            if (DsdFileExtractor.isDsdFileUri(name)) ExtractorsFactory { arrayOf(DsdFileExtractor(dopActive())) }
                            else androidx.media3.extractor.DefaultExtractorsFactory().setConstantBitrateSeekingEnabled(true))
                    }.also { extractor = it }
                    selected.init(dataReader, resource, headers, position, length, output)
                }
                override fun release() { extractor?.release() }
                override fun disableSeekingOnMp3Streams() { extractor?.disableSeekingOnMp3Streams() }
                override fun getCurrentInputPosition() = extractor?.currentInputPosition ?: -1L
                override fun seek(position: Long, seekTimeUs: Long) { extractor?.seek(position, seekTimeUs) }
                override fun read(positionHolder: androidx.media3.extractor.PositionHolder) = extractor!!.read(positionHolder)
            }
        })
        loadErrorHandlingPolicy?.let(factory::setLoadErrorHandlingPolicy)
        return factory.createMediaSource(item)
    }

    private fun dopActive(): Boolean = context?.let { PlaybackService.isDopOutputActive(it) } == true

    private fun createDsdFileSource(mediaItem: MediaItem, dsf: DataSource.Factory): MediaSource {
        // Decided when the track starts loading (not when it was queued), so a
        // change in Settings applies to every DSD track that hasn't loaded yet.
        val extractors = ExtractorsFactory { arrayOf<Extractor>(DsdFileExtractor(dopActive())) }
        val factory = ProgressiveMediaSource.Factory(dsf, extractors)
        loadErrorHandlingPolicy?.let { factory.setLoadErrorHandlingPolicy(it) }
        return factory.createMediaSource(mediaItem)
    }

    /**
     * Media3 cannot seek an [ExtractorInput], and WavPack seeking needs to land on an
     * arbitrary block, so the extractor owns its I/O through a [SacdRandomAccess] and the
     * DataSource is only a pass-through — the same shape as the SACD source above.
     *
     * Opening belongs to extractor init on the loader thread. A queued source may
     * never have a period, and two periods must not share a file handle.
     */
    private fun createWavPackSource(mediaItem: MediaItem, uri: String): MediaSource {
        val factory = ProgressiveMediaSource.Factory(
            DataSource.Factory { WavPackPassthroughDataSource() },
            ProgressiveMediaExtractor.Factory {
                WavPackProgressiveMediaExtractor { WavPackSupport.openAccess(uri, context) }
            }
        )
        loadErrorHandlingPolicy?.let { factory.setLoadErrorHandlingPolicy(it) }
        return maybeClip(mediaItem, factory.createMediaSource(mediaItem))
    }

    /**
     * Monkey's Audio has the same ownership shape as WavPack: the SDK reads
     * through its own [SacdRandomAccess], so the DataSource is a pass-through
     * and the extractor wrapper advances Media3's load-control position.
     */
    private fun createApeSource(mediaItem: MediaItem, uri: String): MediaSource {
        val factory = ProgressiveMediaSource.Factory(
            DataSource.Factory { PassthroughDataSource() },
            ProgressiveMediaExtractor.Factory {
                ApeProgressiveMediaExtractor { ApeSupport.openAccess(uri, context) }
            }
        )
        loadErrorHandlingPolicy?.let { factory.setLoadErrorHandlingPolicy(it) }
        return maybeClip(mediaItem, factory.createMediaSource(mediaItem))
    }

    private fun createSacdSource(info: SacdSupport.TrackInfo, mediaItem: MediaItem): MediaSource {
        // Each extractor instance owns its own reader (and closes it in release()),
        // so two periods of the same source never share an SMB connection.
        val progressiveExtractorFactory = ProgressiveMediaExtractor.Factory {
            SacdProgressiveMediaExtractor(
                SacdSupport.buildRandomAccess(info.srcUri),
                info.area,
                info.track,
                info.outHz,
                dopActive()  // evaluated when the track starts loading
            )
        }
        val dataSourceFactory = DataSource.Factory { SacdPassthroughDataSource() }
        val factory = ProgressiveMediaSource.Factory(dataSourceFactory, progressiveExtractorFactory)
        // Same retry policy as every other source (SMB read errors are IOExceptions).
        loadErrorHandlingPolicy?.let { factory.setLoadErrorHandlingPolicy(it) }
        return factory.createMediaSource(mediaItem)
    }
}

/**
 * DataSource for formats whose extractor drives all file I/O itself through a
 * [SacdRandomAccess] (WavPack, Monkey's Audio). The extractor has to own the
 * reads to seek, so this only has to expose a valid stream without reading.
 */
@OptIn(UnstableApi::class)
open class PassthroughDataSource : BaseDataSource(false) {
    private var opened = false

    override fun open(dataSpec: DataSpec): Long {
        transferInitializing(dataSpec)
        opened = true
        transferStarted(dataSpec)
        return C.LENGTH_UNSET.toLong()
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int =
        C.RESULT_END_OF_INPUT

    override fun getUri(): Uri? = null

    override fun close() {
        if (opened) {
            opened = false
            transferEnded()
        }
    }
}

/** Kept as a named type for the existing WavPack tests and call sites. */
@OptIn(UnstableApi::class)
class WavPackPassthroughDataSource : PassthroughDataSource()

/**
 * DataSource for SACD playback. The extractor drives all ISO I/O itself through
 * [SacdRandomAccess], so this only has to expose a valid stream without reading.
 */
@OptIn(UnstableApi::class)
class SacdPassthroughDataSource : BaseDataSource(false) {
    private var opened = false

    override fun open(dataSpec: DataSpec): Long {
        transferInitializing(dataSpec)
        opened = true
        transferStarted(dataSpec)
        return C.LENGTH_UNSET.toLong()
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int =
        C.RESULT_END_OF_INPUT

    override fun getUri(): Uri? = null

    override fun close() {
        if (opened) {
            opened = false
            transferEnded()
        }
    }
}
