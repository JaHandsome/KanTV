package com.kantv.app.playback

/**
 * Single-kernel playback engine: every external session runs through Media3 while retaining one
 * stable session identifier for the coordinator. Each open receives a fresh private session id,
 * which prevents late callbacks from a stopped session from changing the visible session.
 */
class AdaptivePlaybackEngine(
    private val media3Factory: PlaybackEngineFactory,
    private val onKernelChanged: (PlaybackKernel) -> Unit = {},
) : PlaybackEngine {
    private var listener: (PlaybackEvent) -> Unit = {}
    private var active: ActiveSession? = null
    private var nextInternalSessionId = 1L
    private var media3Engine: PlaybackEngine? = null
    private var pictureMode = PictureMode.FILL
    private var released = false

    override fun setEventListener(listener: (PlaybackEvent) -> Unit) {
        this.listener = listener
    }

    override fun setHasBackupSource(available: Boolean) {
        ensureMedia3Engine().setHasBackupSource(available)
    }

    override fun play(sessionId: Long, request: PlaybackRequest) {
        check(!released) { "Playback engine has been released" }
        val reason = if (request.preferredKernel == PlaybackKernel.MEDIA3) {
            KernelSelectionReason.SOURCE_COMPATIBILITY
        } else {
            KernelSelectionReason.DEFAULT
        }
        start(sessionId, request, reason)
    }

    override fun reopen(sessionId: Long) {
        active?.takeIf { it.externalSessionId == sessionId }?.let(::restart)
    }

    override fun recoverToLive(sessionId: Long) {
        val session = active?.takeIf { it.externalSessionId == sessionId } ?: return
        media3Engine?.recoverToLive(session.internalSessionId)
    }

    override fun selectTrack(sessionId: Long, kind: PlaybackTrackKind, selectionId: String?): Boolean {
        val session = active?.takeIf { it.externalSessionId == sessionId } ?: return false
        return media3Engine?.selectTrack(session.internalSessionId, kind, selectionId) == true
    }

    override fun setPictureMode(mode: PictureMode) {
        pictureMode = mode
        media3Engine?.setPictureMode(mode)
    }

    override fun pause() {
        if (active != null) media3Engine?.pause()
    }

    override fun resume() {
        if (active != null) media3Engine?.resume()
    }

    override fun stop() {
        active = null
        media3Engine?.stop()
    }

    override fun stopForSelectionChange() {
        // 会话作废即可;保留下来的引擎不在换台时拆除管线。
        active = null
        media3Engine?.stopForSelectionChange()
    }

    override fun release() {
        if (released) return
        released = true
        active = null
        val engine = media3Engine ?: return
        media3Engine = null
        try {
            engine.stop()
        } finally {
            engine.release()
        }
    }

    private fun start(
        sessionId: Long,
        request: PlaybackRequest,
        reason: KernelSelectionReason,
    ) {
        val internalSessionId = nextInternalSessionId++
        active = ActiveSession(sessionId, internalSessionId, request)
        val kernel = PlaybackKernel.MEDIA3
        onKernelChanged(kernel)
        listener(
            PlaybackEvent.Technical(
                sessionId,
                PlaybackTechnicalUpdate.KernelSelected(kernel, reason),
            ),
        )
        listener(PlaybackEvent.Technical(
            sessionId,
            PlaybackTechnicalUpdate.RuntimeGeneration(internalSessionId),
        ))
        listener(PlaybackEvent.Loading(sessionId))
        ensureMedia3Engine().play(internalSessionId, request)
    }

    private fun handleKernelEvent(event: PlaybackEvent) {
        val session = active ?: return
        if (event.sessionId != session.internalSessionId) return
        listener(event.forExternalSession(session.externalSessionId))
    }

    private fun restart(session: ActiveSession) {
        start(session.externalSessionId, session.request, KernelSelectionReason.MANUAL_REOPEN)
    }

    private fun PlaybackEvent.forExternalSession(externalSessionId: Long): PlaybackEvent = when (this) {
        is PlaybackEvent.Loading -> PlaybackEvent.Loading(externalSessionId)
        is PlaybackEvent.Ready -> PlaybackEvent.Ready(externalSessionId)
        is PlaybackEvent.FirstFrame -> PlaybackEvent.FirstFrame(externalSessionId)
        is PlaybackEvent.VideoProgress -> PlaybackEvent.VideoProgress(externalSessionId, presentationTimeUs)
        is PlaybackEvent.Technical -> PlaybackEvent.Technical(externalSessionId, update)
        is PlaybackEvent.Ended -> PlaybackEvent.Ended(externalSessionId)
        is PlaybackEvent.Error -> PlaybackEvent.Error(externalSessionId, kind, errorCode)
    }

    private fun ensureMedia3Engine(): PlaybackEngine = media3Engine ?: media3Factory.create().also { engine ->
        engine.setPictureMode(pictureMode)
        engine.setEventListener(::handleKernelEvent)
        media3Engine = engine
    }

    internal fun retainedEngineCountForTest(): Int = if (media3Engine == null) 0 else 1

    private data class ActiveSession(
        val externalSessionId: Long,
        val internalSessionId: Long,
        val request: PlaybackRequest,
    )
}
