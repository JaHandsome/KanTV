package com.kantv.app.playback

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Build
import android.os.SystemClock
import android.os.Handler
import android.os.Looper
import android.util.Log
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.Timeline
import androidx.media3.common.TrackSelectionParameters
import androidx.media3.common.Tracks
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.datasource.HttpDataSource
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.analytics.AnalyticsListener
import androidx.media3.decoder.ffmpeg.FfmpegLibrary
import androidx.media3.exoplayer.drm.DefaultDrmSessionManager
import androidx.media3.exoplayer.drm.DrmSessionManager
import androidx.media3.exoplayer.drm.FrameworkMediaDrm
import androidx.media3.exoplayer.drm.LocalMediaDrmCallback
import androidx.media3.exoplayer.hls.DefaultHlsExtractorFactory
import androidx.media3.exoplayer.hls.HlsDataSourceFactory
import androidx.media3.exoplayer.hls.HlsMediaSource
import androidx.media3.exoplayer.mediacodec.MediaCodecSelector
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.exoplayer.source.UnrecognizedInputFormatException
import androidx.media3.exoplayer.upstream.DefaultLoadErrorHandlingPolicy
import androidx.media3.exoplayer.upstream.LoadErrorHandlingPolicy
import androidx.media3.extractor.ts.DefaultTsPayloadReaderFactory
import androidx.media3.ui.PlayerView
import com.kantv.app.BuildConfig
import java.util.concurrent.atomic.AtomicLong

@OptIn(UnstableApi::class)
class Media3PlaybackEngine(
    context: Context,
    private val playerView: PlayerView,
    bufferProfile: BufferProfile = BufferProfile.UPSTREAM_BASELINE,
) : PlaybackEngine {
    private val appContext = context.applicationContext
    private val mainHandler = Handler(Looper.getMainLooper())
    private var listener: (PlaybackEvent) -> Unit = {}
    private var activeRequest: PlaybackRequest? = null
    // Reopen and live recovery must preserve an explicit pause.
    private var playbackRequested = false
    @Volatile private var activeSessionId: Long = 0L
    private var forceHlsForActiveSession = false
    @Volatile private var progress = MediaProgressSignals()
    @Volatile private var openGeneration = 0L
    private val firstFrameSessionGate = RenderedFirstFrameSessionGate()
    private val loadErrorPolicy = StartupLoadErrorPolicy()

    private val httpFactoryCache = RequestHttpFactoryCache()
    private val rangeWorker = HlsRangeWorker()
    private var httpSession: PlaybackHttpSession? = null
    private var rebuffered = false

    /**
     * 玩家自己的 MediaSourceFactory，掛了 DrmSessionManagerProvider。
     *
     * 契约 §3.1 两个已知源码级坑：
     * 1. ClearKey 必须显式 `setUuidAndExoMediaDrmProvider(C.CLEARKEY_UUID, …)`，
     *    否则 `DefaultDrmSessionManager.Builder()` 的默认 uuid 是 Widevine → 黑屏；
     * 2. 必须经 player 的 MediaSourceFactory（即 `setMediaItem`）进入，`setMediaSource` 会绕过 provider。
     */
    @Volatile private var activeDrmSessionManager: DrmSessionManager? = null

    private val hubMediaSourceFactory: DefaultMediaSourceFactory =
        DefaultMediaSourceFactory(appContext)
            .setLoadErrorHandlingPolicy(loadErrorPolicy)
            .setDrmSessionManagerProvider { activeDrmSessionManager ?: DrmSessionManager.DRM_UNSUPPORTED }

    private val player = ExoPlayer.Builder(appContext, hubMediaSourceFactory)
        .setRenderersFactory(
            AudioOnlyExtensionRenderersFactory(appContext)
                .setEnableDecoderFallback(true)
                .setExtensionRendererMode(DefaultRenderersFactory.EXTENSION_RENDERER_MODE_ON)
                .apply {
                    // Some emulator hardware codecs accept interlaced input without rendering.
                    // Prefer platform software codecs only on emulators; physical TVs retain
                    // their normal hardware decoder and fallback order.
                    if (isEmulator()) setMediaCodecSelector(MediaCodecSelector.PREFER_SOFTWARE)
                },
        )
        .setLoadControl(
            DefaultLoadControl.Builder()
                .setBufferDurationsMs(
                    bufferProfile.minBufferMs,
                    bufferProfile.maxBufferMs,
                    bufferProfile.playbackBufferMs,
                    bufferProfile.rebufferMs,
                )
                .build(),
        )
        .build()

    init {
        debugLog(
            "ffmpeg_available=${FfmpegLibrary.isAvailable()} " +
                "version=${FfmpegLibrary.getVersion() ?: "unavailable"}",
        )
        playerView.player = player
        playerView.useController = false
        playerView.subtitleView?.apply {
            // Live captions stay readable without an opaque box obscuring the programme.
            setApplyEmbeddedStyles(false)
            setStyle(androidx.media3.ui.CaptionStyleCompat(
                android.graphics.Color.WHITE,
                android.graphics.Color.TRANSPARENT,
                android.graphics.Color.TRANSPARENT,
                androidx.media3.ui.CaptionStyleCompat.EDGE_TYPE_OUTLINE,
                android.graphics.Color.BLACK,
                null,
            ))
        }
        player.setVideoFrameMetadataListener { presentationTimeUs, _, _, _ ->
            val signals = progress
            val observedSessionId = activeSessionId
            val observedGeneration = openGeneration
            val now = SystemClock.elapsedRealtime()
            if (now - signals.lastProgressSignalMs.get() < PROGRESS_SIGNAL_INTERVAL_MS) {
                return@setVideoFrameMetadataListener
            }
            mainHandler.post {
                if (observedSessionId == 0L || observedSessionId != activeSessionId) return@post
                // A metadata callback from a superseded open must not look like picture progress.
                if (observedGeneration != openGeneration || signals !== progress) return@post
                signals.lastProgressSignalMs.set(now)
                listener(PlaybackEvent.VideoProgress(observedSessionId, presentationTimeUs))
            }
        }
        player.addAnalyticsListener(object : AnalyticsListener {
            override fun onTimelineChanged(
                eventTime: AnalyticsListener.EventTime,
                reason: Int,
            ) {
                recordTimelinePeriods(eventTime.timeline)
            }

            override fun onPlaybackStateChanged(eventTime: AnalyticsListener.EventTime, state: Int) {
                val sessionId = sessionIdFor(eventTime) ?: return
                when (state) {
                    Player.STATE_BUFFERING -> {
                        if (playbackRequested && loadErrorPolicy.renderedFirstFrame) rebuffered = true
                        listener(PlaybackEvent.Loading(sessionId))
                    }
                    Player.STATE_READY -> listener(PlaybackEvent.Ready(sessionId))
                    Player.STATE_ENDED -> listener(PlaybackEvent.Ended(sessionId))
                }
            }

            override fun onRenderedFirstFrame(
                eventTime: AnalyticsListener.EventTime,
                output: Any,
                renderTimeMs: Long,
            ) {
                val sessionId = firstFrameSessionId(eventTime) ?: return
                if (httpSession?.firstFrame(renderTimeMs) != true) return
                loadErrorPolicy.renderedFirstFrame = true
                debugLog("first_frame session=$sessionId")
                listener(PlaybackEvent.FirstFrame(sessionId))
            }

            override fun onLoadCompleted(
                eventTime: AnalyticsListener.EventTime,
                loadEventInfo: androidx.media3.exoplayer.source.LoadEventInfo,
                mediaLoadData: androidx.media3.exoplayer.source.MediaLoadData,
            ) {
                val sessionId = sessionIdFor(eventTime) ?: return
                val attempt = httpSession ?: return
                if (mediaLoadData.dataType == C.DATA_TYPE_MEDIA && loadEventInfo.bytesLoaded > 0 &&
                    loadEventInfo.elapsedRealtimeMs - loadEventInfo.loadDurationMs >= attempt.startedAtMs
                ) {
                    listener(PlaybackEvent.Technical(sessionId, PlaybackTechnicalUpdate.PreparingPlayback))
                }
            }

            override fun onTracksChanged(eventTime: AnalyticsListener.EventTime, tracks: Tracks) {
                val sessionId = sessionIdFor(eventTime) ?: return
                val groups = tracks.groups
                val trackInfo = groups.flatMapIndexed { groupIndex, group ->
                    (0 until group.length).map { index ->
                        group.getTrackFormat(index).toTrackInfo(
                            kind = group.type.toTrackKind(),
                            selected = group.isTrackSelected(index),
                            supported = group.isTrackSupported(index),
                        ).copy(selectionId = "m3:$sessionId:$groupIndex:$index", label = group.getTrackFormat(index).label)
                    }
                }
                listener(PlaybackEvent.Technical(sessionId, PlaybackTechnicalUpdate.TracksDetected(trackInfo)))
            }

            override fun onVideoDecoderInitialized(
                eventTime: AnalyticsListener.EventTime,
                decoderName: String,
                initializedTimestampMs: Long,
                initializationDurationMs: Long,
            ) {
                val sessionId = sessionIdFor(eventTime) ?: return
                if (initializedTimestampMs < (httpSession?.startedAtMs ?: return)) return
                debugLog("video_decoder session=$sessionId name=$decoderName")
                listener(PlaybackEvent.Technical(sessionId, PlaybackTechnicalUpdate.PreparingPlayback))
            }

            override fun onAudioDecoderInitialized(
                eventTime: AnalyticsListener.EventTime,
                decoderName: String,
                initializedTimestampMs: Long,
                initializationDurationMs: Long,
            ) {
                val sessionId = sessionIdFor(eventTime) ?: return
                debugLog("audio_decoder session=$sessionId name=$decoderName")
            }

            // These callbacks also establish period ownership for first frames with an empty timeline.
            override fun onAudioInputFormatChanged(
                eventTime: AnalyticsListener.EventTime,
                format: Format,
                decoderReuseEvaluation: androidx.media3.exoplayer.DecoderReuseEvaluation?,
            ) {
                sessionIdFor(eventTime)
            }

            override fun onDroppedVideoFrames(
                eventTime: AnalyticsListener.EventTime,
                droppedFrames: Int,
                elapsedMs: Long,
            ) {
                val sessionId = sessionIdFor(eventTime) ?: return
                val attempt = httpSession ?: return
                // A live seek retains the MediaItem. Reject batches spanning that boundary.
                if (eventTime.realtimeMs - elapsedMs >= attempt.startedAtMs) {
                    attempt.metrics?.onDroppedFrames(sessionId, openGeneration, droppedFrames)
                }
            }

            override fun onVideoFrameProcessingOffset(
                eventTime: AnalyticsListener.EventTime,
                totalProcessingOffsetUs: Long,
                frameCount: Int,
            ) {
                sessionIdFor(eventTime)
            }

            override fun onPlayerError(eventTime: AnalyticsListener.EventTime, error: PlaybackException) {
                // An error that names the candidate we already replaced is not evidence about the
                // current one; forwarding it would let the old candidate drive recovery.
                if (isFromAnotherMediaItem(eventTime)) {
                    debugLog("player_error_stale code=${error.errorCode}")
                    return
                }
                // Without a timeline owner we cannot safely assign this error to a candidate.
                val sessionId = sessionIdFor(eventTime) ?: run {
                    debugLog("player_error_unowned code=${error.errorCode}")
                    return
                }
                val httpCause = generateSequence(error.cause) { it.cause }
                    .filterIsInstance<androidx.media3.datasource.HttpDataSource.InvalidResponseCodeException>()
                    .firstOrNull()
                debugLog(
                    "player_error session=$sessionId code=${error.errorCode} " +
                        "http=${httpCause?.responseCode ?: -1} " +
                        "forceHls=$forceHlsForActiveSession",
                )
                if (
                    sessionId == activeSessionId &&
                    !forceHlsForActiveSession &&
                    activeRequest?.let { it.mimeType == null && !it.isFlv() && !it.isHls() } == true &&
                    error.hasCause<UnrecognizedInputFormatException>()
                ) {
                    forceHlsForActiveSession = true
                    debugLog("retry_original_hls session=$sessionId")
                    activeRequest?.let { open(it, reopened = true) }
                    return
                }
                listener(PlaybackEvent.Error(sessionId, classify(error), error.errorCode))
            }
        })
    }

    override fun setEventListener(listener: (PlaybackEvent) -> Unit) {
        this.listener = listener
    }

    override fun setHasBackupSource(available: Boolean) {
        loadErrorPolicy.hasBackupSource = available
    }

    override fun play(sessionId: Long, request: PlaybackRequest) {
        // AdaptivePlaybackEngine gives a retry a fresh private id and the same request object.
        val recovery = recoveryLiveConfiguration(request)
        playbackRequested = true
        activeSessionId = sessionId
        firstFrameSessionGate.begin(sessionId, SystemClock.elapsedRealtime())
        activeRequest = request
        player.trackSelectionParameters = player.trackSelectionParameters.buildUpon()
            .clearOverrides()
            .setTrackTypeDisabled(C.TRACK_TYPE_AUDIO, false)
            .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, false)
            // Keep audio on the standard playback path. Video tunneling stays off for frame progress.
            .setAudioOffloadPreferences(
                TrackSelectionParameters.AudioOffloadPreferences.Builder()
                    .setAudioOffloadMode(
                        TrackSelectionParameters.AudioOffloadPreferences.AUDIO_OFFLOAD_MODE_DISABLED,
                    )
                    .build(),
            )
            .build()
        forceHlsForActiveSession = recovery != null && forceHlsForActiveSession
        open(request, liveConfiguration = recovery)
    }

    override fun reopen(sessionId: Long) {
        if (sessionId != activeSessionId) return
        activeRequest?.let { open(it, reopened = true, liveConfiguration = recoveryLiveConfiguration(it)) }
    }

    override fun recoverToLive(sessionId: Long) {
        val request = activeRequest ?: return
        if (sessionId != activeSessionId || request.isFlv()) return
        val recovery = recoveryLiveConfiguration(request)
        if (recovery != null && player.currentMediaItem?.liveConfiguration != recovery) {
            // HlsMediaSource cannot update liveConfiguration in place. Rebuild only when
            // the previous window supports a safer target. Otherwise keep the normal seek.
            open(request, reopened = true, liveConfiguration = recovery)
            return
        }
        val metrics = httpSession?.metrics?.let {
            PlaybackAttemptMetrics(sessionId, openGeneration, it.weakLiveOffsetMs)
        }
        httpSession?.reset(metrics)
        metrics?.let { reportAttempt(sessionId, it) }
        rebuffered = false
        progress = MediaProgressSignals()
        loadErrorPolicy.renderedFirstFrame = false
        player.seekToDefaultPosition()
        player.prepare()
        player.playWhenReady = playbackRequested
    }

    override fun setPictureMode(mode: PictureMode) {
        playerView.resizeMode = when (mode) {
            PictureMode.FIT -> androidx.media3.ui.AspectRatioFrameLayout.RESIZE_MODE_FIT
            PictureMode.ZOOM -> androidx.media3.ui.AspectRatioFrameLayout.RESIZE_MODE_ZOOM
            PictureMode.FILL -> androidx.media3.ui.AspectRatioFrameLayout.RESIZE_MODE_FILL
        }
    }

    override fun selectTrack(sessionId: Long, kind: PlaybackTrackKind, selectionId: String?): Boolean {
        if (sessionId != activeSessionId || sessionId == 0L) return false
        val type = when (kind) {
            PlaybackTrackKind.AUDIO -> C.TRACK_TYPE_AUDIO
            PlaybackTrackKind.SUBTITLE -> C.TRACK_TYPE_TEXT
            else -> return false
        }
        val parameters = player.trackSelectionParameters.buildUpon().clearOverridesOfType(type)
        if (selectionId == null && kind == PlaybackTrackKind.SUBTITLE) {
            player.trackSelectionParameters = parameters.setTrackTypeDisabled(type, true).build()
            return true
        }
        val parts = selectionId?.split(":") ?: return false
        if (parts.size != 4 || parts[0] != "m3" || parts[1].toLongOrNull() != sessionId) return false
        val group = player.currentTracks.groups.getOrNull(parts[2].toIntOrNull() ?: return false) ?: return false
        val index = parts[3].toIntOrNull() ?: return false
        if (group.type != type || index !in 0 until group.length || !group.isTrackSupported(index)) return false
        player.trackSelectionParameters = parameters.setTrackTypeDisabled(type, false)
            .setOverrideForType(androidx.media3.common.TrackSelectionOverride(group.mediaTrackGroup, index)).build()
        return true
    }

    override fun pause() {
        playbackRequested = false
        player.pause()
    }

    override fun resume() {
        if (activeRequest != null) {
            playbackRequested = true
            player.play()
        }
    }

    override fun stop() {
        stopForSelectionChange()
        httpFactoryCache.clear()
        player.stop()
        player.clearMediaItems()
    }

    override fun stopForSelectionChange() {
        playbackRequested = false
        firstFrameSessionGate.end()
        openGeneration++
        httpSession?.close()
        httpSession = null
        activeRequest = null
        activeSessionId = 0L
        forceHlsForActiveSession = false
        activeDrmSessionManager = null
        loadErrorPolicy.renderedFirstFrame = false
        // Silence the old channel during catalogue I/O without tearing down its renderer.
        player.playWhenReady = false
    }

    override fun release() {
        openGeneration++
        firstFrameSessionGate.end()
        httpSession?.close()
        httpSession = null
        rangeWorker.release()
        httpFactoryCache.clear()
        activeRequest = null
        activeDrmSessionManager = null
        playerView.player = null
        player.release()
    }

    private fun reportAttempt(sessionId: Long, metrics: PlaybackAttemptMetrics) {
        if (sessionId != activeSessionId || httpSession?.metrics !== metrics) return
        listener(PlaybackEvent.Technical(sessionId, PlaybackTechnicalUpdate.AttemptStarted(metrics)))
    }

    private fun recoveryLiveConfiguration(request: PlaybackRequest): MediaItem.LiveConfiguration? {
        val session = httpSession ?: return null
        if (activeRequest !== request || request.isFlv() || request.drm != null ||
            (!forceHlsForActiveSession && !request.isHls())
        ) return null
        val range = session.policy ?: return null
        if (!rebuffered) {
            val mode = range.modeAt(session.nowMs())
            if (mode != HlsRangePolicy.Mode.PROBING && mode != HlsRangePolicy.Mode.DUAL) return null
        }
        val timeline = player.currentTimeline
        if (timeline.windowCount != 1) return null
        val window = timeline.getWindow(0, Timeline.Window())
        if (window.mediaItem.mediaId != "$activeSessionId:$openGeneration" || !window.isDynamic || !window.isLive) {
            return null
        }
        return weakHlsLiveConfiguration(window.durationMs, window.liveConfiguration?.targetOffsetMs ?: C.TIME_UNSET)
    }

    private fun open(
        request: PlaybackRequest,
        reopened: Boolean = false,
        liveConfiguration: MediaItem.LiveConfiguration? = null,
    ) {
        rebuffered = false
        httpSession?.close()
        httpSession = null
        // Every explicit open (including a format retry) owns exactly one original MediaItem.
        val observedGeneration = ++openGeneration
        val observedSessionId = activeSessionId
        firstFrameSessionGate.forgetPeriods()
        loadErrorPolicy.renderedFirstFrame = false
        progress = MediaProgressSignals()
        listener(PlaybackEvent.Technical(
            observedSessionId,
            PlaybackTechnicalUpdate.StreamDeliverySelected(StreamDeliveryStrategy.DIRECT, StreamDeliveryReason.DEFAULT),
        ))
        listener(PlaybackEvent.Technical(observedSessionId, PlaybackTechnicalUpdate.RuntimeGeneration(observedGeneration, reopened)))
        val useHls = !request.isFlv() && (forceHlsForActiveSession || request.isHls())
        val metrics = request.hubUrlKey?.let {
            PlaybackAttemptMetrics(observedSessionId, observedGeneration, liveConfiguration?.targetOffsetMs)
        }
        val session = PlaybackHttpSession(
            request.requestHeaders, rangeWorker,
            { headers, timeouts -> httpFactoryCache.forHeaders(headers, timeouts).createDataSource() },
            metrics = metrics,
            rangeApplicable = metrics != null && useHls && request.drm == null &&
                (request.uri.startsWith("https://", true) || request.uri.startsWith("http://", true)),
        )
        httpSession = session
        metrics?.let { reportAttempt(observedSessionId, it) }
        val httpFactory = session.factory()
        val dataSourceFactory = DefaultDataSource.Factory(appContext, httpFactory)
        val mediaItem = MediaItem.Builder()
            // The external session remains stable while the coordinator tries another candidate.
            // Include the open generation so a late Loading/Ready/Error from the replaced MediaItem
            // is rejected by Media3EventOwnership instead of contaminating the new candidate.
            .setMediaId("$observedSessionId:$observedGeneration")
            .setUri(request.uri)
            .apply { request.mimeType?.let(::setMimeType) }
            .apply { liveConfiguration?.let(::setLiveConfiguration) }
            .build()
        debugLog(
            "prepare session=$activeSessionId " +
                "useHls=$useHls mime=${request.mimeType ?: "none"} drm=${request.drm != null}",
        )
        if (request.drm != null) {
            // DRM 路径必须让 player 自己的 MediaSourceFactory（含 DrmSessionManagerProvider）生效，
            // 因此使用 setMediaItem 而不是 setMediaSource。
            activeDrmSessionManager = clearKeySessionManager(request.drm)
            if (activeDrmSessionManager == null) {
                listener(PlaybackEvent.Error(
                    observedSessionId,
                    PlaybackErrorKind.UNSUPPORTED_FORMAT,
                    PlaybackException.ERROR_CODE_DRM_SCHEME_UNSUPPORTED,
                ))
                return
            }
            // 不先 stop():setMediaItem 替换媒体项时渲染器链保持热备,同编码流可复用解码器。
            hubMediaSourceFactory.setDataSourceFactory(dataSourceFactory)
            player.setMediaItem(mediaItem, true)
        } else {
            activeDrmSessionManager = null
            val mediaSource = if (useHls) {
                // A live segment can start mid-GOP without the reference pictures for non-IDR slices.
                val tsFlags = DefaultTsPayloadReaderFactory.FLAG_DETECT_ACCESS_UNITS
                val hlsFactory = HlsDataSourceFactory { type ->
                    DefaultDataSource(appContext, session.factory(type).createDataSource())
                }
                HlsMediaSource.Factory(hlsFactory)
                    .setPlaylistParserFactory(RegisteringHlsParserFactory(session.segments))
                    .setLoadErrorHandlingPolicy(loadErrorPolicy)
                    .setExtractorFactory(DefaultHlsExtractorFactory(tsFlags, true))
                    .createMediaSource(mediaItem)
            } else {
                DefaultMediaSourceFactory(dataSourceFactory)
                    .setLoadErrorHandlingPolicy(loadErrorPolicy)
                    .createMediaSource(mediaItem)
            }
            player.setMediaSource(mediaSource, true)
        }
        player.prepare()
        player.playWhenReady = playbackRequested
    }

    private fun clearKeySessionManager(drm: DrmRequest): DrmSessionManager? {
        val uuid = ClearKeyPlaybackSupport.providerUuid(drm.uuid) ?: return null
        return try {
            DefaultDrmSessionManager.Builder()
                .setUuidAndExoMediaDrmProvider(uuid, FrameworkMediaDrm.DEFAULT_PROVIDER)
                .build(LocalMediaDrmCallback(drm.keyResponseJson.toByteArray(Charsets.UTF_8)))
        } catch (_: Exception) {
            debugLog("clearkey_manager_failed")
            null
        }
    }

    /**
     * True when a callback's timeline names a *different* MediaItem than the one playing. That is a
     * previous open generation and its errors must not be attributed to the current candidate.
     *
     * Only a genuine mismatch is reported: an empty timeline means "no information", which callers
     * may resolve through the session-identity fallback instead of dropping.
     */
    private fun isFromAnotherMediaItem(eventTime: AnalyticsListener.EventTime): Boolean {
        if (eventTime.timeline.isEmpty) return false
        val index = eventTime.windowIndex
        if (index !in 0 until eventTime.timeline.windowCount) return false
        return Media3EventOwnership.isFromAnotherMediaItem(
            eventTimelineMediaId = eventTime.timeline.getWindow(index, Timeline.Window()).mediaItem.mediaId,
            currentMediaItemMediaId = player.currentMediaItem?.mediaId,
        )
    }

    /**
     * Every Media3 callback is attributed to the MediaItem that is actually playing. A callback for
     * any other item belongs to a previous open generation — for example the candidate that was
     * replaced during a same-session source switch — and must never be able to move the current
     * candidate's state machine. The decision itself lives in [Media3EventOwnership] so it is
     * unit-testable without a player.
     */
    private fun owningSessionId(eventTime: AnalyticsListener.EventTime): Long? {
        if (eventTime.timeline.isEmpty) return null
        val index = eventTime.windowIndex
        if (index !in 0 until eventTime.timeline.windowCount) return null
        val mediaId = eventTime.timeline.getWindow(index, Timeline.Window()).mediaItem.mediaId
        if (mediaId != "$activeSessionId:$openGeneration") return null
        return Media3EventOwnership.owningSessionId(
            eventTimelineMediaId = mediaId,
            currentMediaItemMediaId = player.currentMediaItem?.mediaId,
            activeSessionId = activeSessionId,
        )
    }

    /**
     * Owner of an ordinary callback (playback state, tracks, decoders, metrics).
     *
     * The MediaPeriod fallback is deliberately *not* used here: it exists for the documented
     * first-frame-with-empty-timeline case only. During a source switch the timeline can transiently
     * be empty while the previous candidate's period is still recorded, and accepting a state change
     * from that period would let the replaced candidate move the new candidate's state machine.
     */
    private fun sessionIdFor(eventTime: AnalyticsListener.EventTime): Long? {
        val directSessionId = owningSessionId(eventTime) ?: return null
        firstFrameSessionGate.record(eventTime.mediaPeriodId?.periodUid, directSessionId)
        return directSessionId
    }

    /**
     * Register immutable period ownership as soon as Media3 publishes a non-empty timeline.
     *
     * A period is only ever recorded for the session that currently owns the player, so a period
     * created by a previous open can never credit the candidate that replaced it.
     */
    private fun recordTimelinePeriods(timeline: Timeline) {
        if (timeline.isEmpty || activeSessionId == 0L) return
        val period = Timeline.Period()
        val window = Timeline.Window()
        for (periodIndex in 0 until timeline.periodCount) {
            timeline.getPeriod(periodIndex, period, true)
            val windowIndex = period.windowIndex
            if (windowIndex !in 0 until timeline.windowCount) continue
            firstFrameSessionGate.recordTimelinePeriod(
                period.uid, timeline.getWindow(windowIndex, window).mediaItem.mediaId, openGeneration,
            )
        }
    }

    /**
     * Media3 can report a genuine rendered-first-frame with an empty analytics timeline while a
     * format retry is replacing the MediaSource. Resolve it from the
     * previously observed MediaPeriod mapping; never infer ownership from the mutable current item.
     * A callback that names a *different* MediaItem than the one playing is a previous open
     * generation and is dropped.
     */
    private fun firstFrameSessionId(eventTime: AnalyticsListener.EventTime): Long? {
        if (isFromAnotherMediaItem(eventTime)) return null
        return Media3EventOwnership.firstFrameSessionId(
            owningSessionId = owningSessionId(eventTime),
            periodUid = eventTime.mediaPeriodId?.periodUid,
            eventRealtimeMs = eventTime.realtimeMs,
            gate = firstFrameSessionGate,
        )
    }

    private fun Format.toTrackInfo(
        kind: PlaybackTrackKind,
        selected: Boolean,
        supported: Boolean,
    ) = PlaybackTrackInfo(
        kind = kind,
        codec = codecs,
        mimeType = sampleMimeType,
        language = language,
        width = width.takeIf { it != Format.NO_VALUE },
        height = height.takeIf { it != Format.NO_VALUE },
        frameRate = frameRate.takeIf { it != Format.NO_VALUE.toFloat() && it > 0f },
        channelCount = channelCount.takeIf { it != Format.NO_VALUE },
        sampleRate = sampleRate.takeIf { it != Format.NO_VALUE },
        selected = selected,
        supported = supported,
    )

    private fun Int.toTrackKind(): PlaybackTrackKind = when (this) {
        C.TRACK_TYPE_VIDEO -> PlaybackTrackKind.VIDEO
        C.TRACK_TYPE_AUDIO -> PlaybackTrackKind.AUDIO
        C.TRACK_TYPE_TEXT -> PlaybackTrackKind.SUBTITLE
        else -> PlaybackTrackKind.OTHER
    }

    private fun classify(error: PlaybackException): PlaybackErrorKind {
        if (!appContext.hasPlaybackNetwork()) return PlaybackErrorKind.OFFLINE
        if (error.errorCode == PlaybackException.ERROR_CODE_BEHIND_LIVE_WINDOW) {
            return PlaybackErrorKind.BEHIND_LIVE_WINDOW
        }
        findHttpStatus(error)?.let { status ->
            if (status == 401 || status == 403) return PlaybackErrorKind.AUTHORIZATION
        }
        return when (error.errorCode) {
            PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED,
            PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT,
            PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS,
            PlaybackException.ERROR_CODE_IO_UNSPECIFIED,
            -> PlaybackErrorKind.TEMPORARY_NETWORK
            PlaybackException.ERROR_CODE_PARSING_CONTAINER_UNSUPPORTED,
            PlaybackException.ERROR_CODE_PARSING_MANIFEST_UNSUPPORTED,
            PlaybackException.ERROR_CODE_DECODING_FORMAT_UNSUPPORTED,
            -> PlaybackErrorKind.UNSUPPORTED_FORMAT
            PlaybackException.ERROR_CODE_DECODER_INIT_FAILED,
            PlaybackException.ERROR_CODE_DECODER_QUERY_FAILED,
            PlaybackException.ERROR_CODE_DECODING_FAILED,
            -> PlaybackErrorKind.DECODER
            else -> PlaybackErrorKind.UNKNOWN
        }
    }

    private fun findHttpStatus(error: Throwable): Int? {
        var cause: Throwable? = error
        while (cause != null) {
            if (cause is HttpDataSource.InvalidResponseCodeException) return cause.responseCode
            cause = cause.cause
        }
        return null
    }

    private inline fun <reified T : Throwable> Throwable.hasCause(): Boolean {
        var current: Throwable? = this
        while (current != null) {
            if (current is T) return true
            current = current.cause
        }
        return false
    }

    private fun debugLog(message: String) {
        if (BuildConfig.DEBUG) Log.d(DEBUG_TAG, message)
    }

    private fun isEmulator(): Boolean =
        Build.FINGERPRINT.startsWith("generic") ||
            Build.FINGERPRINT.contains("emulator", ignoreCase = true) ||
            Build.MODEL.contains("sdk_gphone", ignoreCase = true) ||
            Build.MODEL.contains("sdk_google_atv", ignoreCase = true)

    private companion object {
        const val DEBUG_TAG = "KanTvMedia3"
        const val PROGRESS_SIGNAL_INTERVAL_MS = 1_000L
    }
}

/** One throttle per MediaItem, so a late renderer write cannot change the new item's baseline. */
internal class MediaProgressSignals {
    val lastProgressSignalMs = AtomicLong()
}

internal fun Context.hasPlaybackNetwork(): Boolean {
    val manager = getSystemService(ConnectivityManager::class.java) ?: return true
    val network = manager.activeNetwork ?: return false
    val capabilities = manager.getNetworkCapabilities(network) ?: return false
    return capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
}

internal fun PlaybackRequest.isHls(): Boolean =
    mimeType?.contains("mpegurl", ignoreCase = true)
        ?: uri.substringBefore('?').substringBefore('#').endsWith(".m3u8", ignoreCase = true)

/** Leave the oldest part of the sliding playlist unused and respect larger server hold-backs. */
internal fun weakHlsLiveConfiguration(windowMs: Long, currentTargetMs: Long): MediaItem.LiveConfiguration? {
    if (windowMs < 20_000L) return null
    val targetMs = minOf(15_000L, windowMs - 8_000L)
    if (currentTargetMs !in 0L..targetMs) return null
    return MediaItem.LiveConfiguration.Builder()
        .setTargetOffsetMs(targetMs)
        .setMinOffsetMs(10_000L)
        .setMaxOffsetMs(minOf(30_000L, windowMs - 6_000L))
        .build()
}

/** Media3 asks for a retry count when starting a load and for a delay when that load fails. */
@OptIn(UnstableApi::class)
internal class StartupLoadErrorPolicy : DefaultLoadErrorHandlingPolicy(DEFAULT_MIN_LOADABLE_RETRY_COUNT) {
    @Volatile var hasBackupSource = false
    @Volatile var renderedFirstFrame = false

    private val failFast: Boolean get() = hasBackupSource && !renderedFirstFrame

    override fun getMinimumLoadableRetryCount(dataType: Int): Int =
        if (failFast) 0 else super.getMinimumLoadableRetryCount(dataType)

    override fun getRetryDelayMsFor(loadErrorInfo: LoadErrorHandlingPolicy.LoadErrorInfo): Long =
        if (failFast) C.TIME_UNSET else super.getRetryDelayMsFor(loadErrorInfo)
}

/** Loader threads share immutable factories, never mutable request properties. */
@OptIn(UnstableApi::class)
internal class RequestHttpFactoryCache {
    private data class Key(val headers: Map<String, String>, val timeouts: HttpTimeouts)

    private val factories = LinkedHashMap<Key, DefaultHttpDataSource.Factory>(8, 0.75f, true)

    @Synchronized
    fun forHeaders(
        headers: Map<String, String>,
        timeouts: HttpTimeouts = HttpTimeouts.STARTUP,
    ): DefaultHttpDataSource.Factory {
        val key = Key(headers.toMap(), timeouts)
        factories[key]?.let { return it }
        if (factories.size >= 8) factories.remove(factories.keys.first())
        return DefaultHttpDataSource.Factory()
            .setConnectTimeoutMs(timeouts.connectMs)
            .setReadTimeoutMs(timeouts.readMs)
            .setAllowCrossProtocolRedirects(true)
            .setDefaultRequestProperties(key.headers)
            .also { factories[key] = it }
    }

    @Synchronized
    fun clear() = factories.clear()
}
