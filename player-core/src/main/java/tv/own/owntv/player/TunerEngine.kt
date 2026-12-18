package tv.own.owntv.player

import android.content.Context
import android.media.tv.TvContentRating
import android.media.tv.TvTrackInfo
import android.media.tv.TvView
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.util.Log
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import tv.own.owntv.core.R

/**
 * The TV's built-in tuner (satellite on the Philips 50PUS9005) as a [PlaybackEngine], over
 * [android.media.tv.TvView].
 *
 * The TV input decodes and draws the picture itself, on its own video layer; this engine only says
 * what to tune and reports what the input says back. There is no stream URL, no buffer and no seeking:
 * [tune] takes the TV input id and a channel's `content://android.media.tv/channel/<_id>` address.
 *
 * The [TvView] lives in the player box ([attach] / [detach]); a tune asked for before the view exists
 * is applied when it arrives. Everything is main-thread, like the other engines.
 */
class TunerEngine(private val context: Context) : PlaybackEngine {

    private var view: TvView? = null
    private var inputId: String? = null
    private var channelUri: String? = null

    /** The address of the channel the input last called encrypted, once per tune (see [LiveTuneController]). */
    private val _encrypted = MutableStateFlow<String?>(null)
    val encrypted: StateFlow<String?> = _encrypted.asStateFlow()

    private val _isPlaying = MutableStateFlow(false)
    override val isPlaying: StateFlow<Boolean> = _isPlaying.asStateFlow()
    private val _buffering = MutableStateFlow(false)
    override val buffering: StateFlow<Boolean> = _buffering.asStateFlow()
    private val _error = MutableStateFlow<PlaybackFailure?>(null)
    override val error: StateFlow<PlaybackFailure?> = _error.asStateFlow()
    private val _videoRes = MutableStateFlow<String?>(null)
    override val videoRes: StateFlow<String?> = _videoRes.asStateFlow()
    private val _volume = MutableStateFlow(100)
    override val volume: StateFlow<Int> = _volume.asStateFlow()
    private val _zoom = MutableStateFlow(ZoomMode.FIT)
    override val zoomMode: StateFlow<ZoomMode> = _zoom.asStateFlow()
    private val _audioCount = MutableStateFlow(0)
    override val audioCount: StateFlow<Int> = _audioCount.asStateFlow()
    private val _subCount = MutableStateFlow(0)
    override val subCount: StateFlow<Int> = _subCount.asStateFlow()
    private val _meta = MutableStateFlow(MediaMeta())
    override val currentMeta: StateFlow<MediaMeta> = _meta.asStateFlow()
    private val _audioOnlyMedia = MutableStateFlow(false)
    override val audioOnlyMedia: StateFlow<Boolean> = _audioOnlyMedia.asStateFlow()
    override val engineChip: StateFlow<String?> = MutableStateFlow(context.getString(R.string.fork_tuner_engine_chip))
    override val isLiveContent: Boolean get() = channelUri != null

    /** The picture's shape, for picture-in-picture; satellite channels are 16:9 or letterboxed into it. */
    val videoAspect: StateFlow<Float?> = MutableStateFlow(16f / 9f)

    private var muted = false

    /** The subtitle language the user chose (null = off), applied again on every channel and track change:
     *  the TV input does not keep the choice, and does not report it back reliably. */
    private var chosenSubLang: String? = null
    private var chosenSubId: String? = null

    /** Until when [note] writes: five minutes after each satellite tune. */
    private var noteUntilMs = 0L

    /** The last track list noted, so repeats of it are skipped. */
    private var lastTracksNote: String? = null

    private val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
    private val _diagnostics = MutableStateFlow(prefs.getBoolean(KEY_DIAG, false))

    /** The on-screen satellite diagnostics: off unless switched on (the Satellite playlist's menu). */
    val diagnostics: StateFlow<Boolean> = _diagnostics.asStateFlow()

    fun setDiagnostics(on: Boolean) {
        prefs.edit().putBoolean(KEY_DIAG, on).apply()
        _diagnostics.value = on
        if (!on) { main.removeCallbacks(clearDiag); _diagLines.value = emptyList() }
        else channelUri?.let { armNotes(); readChannelRow(it) }
    }

    /**
     * A line for the app's Error log (Settings › Error log), so what the TV input and the app did around
     * a satellite channel can be read off the screen: no adb on this TV. Only within five minutes of a
     * satellite tune, and only for rare events (tunes, the input's reports, the app leaving and returning).
     */
    fun note(line: String) {
        if (!_diagnostics.value || android.os.SystemClock.elapsedRealtime() > noteUntilMs) return
        Log.i(TAG, line)
        val stamp = java.text.SimpleDateFormat(DIAG_TIME, java.util.Locale.UK).format(java.util.Date())
        main.post { _diagLines.value = (listOf("$stamp  $line") + _diagLines.value).take(DIAG_LINES) }
    }

    /** Turn the diagnostics on for [NOTE_WINDOW_MS] — at every app start, as well as at a satellite tune. */
    fun armNotes() {
        noteUntilMs = android.os.SystemClock.elapsedRealtime() + NOTE_WINDOW_MS
        main.removeCallbacks(clearDiag)
        main.postDelayed(clearDiag, NOTE_WINDOW_MS)
    }

    private val _diagLines = MutableStateFlow<List<String>>(emptyList())

    /**
     * The newest diagnostics lines, newest first, for a temporary on-screen panel (the Error log showed
     * one line per photo). Empty again once the five-minute window after a satellite tune has passed.
     */
    val diagLines: StateFlow<List<String>> = _diagLines.asStateFlow()
    private val clearDiag = Runnable { _diagLines.value = emptyList() }

    /** The input's last reason for having no picture, for the "no picture" message; -1 = none yet. */
    private var lastReason = -1
    private val main = Handler(Looper.getMainLooper())

    /** No picture and no word from the input after [NO_PICTURE_MS]: say so, with the input's last reason. */
    private val noPicture = Runnable {
        if (channelUri != null && !_isPlaying.value && _error.value == null) {
            note("no picture after ${NO_PICTURE_MS}ms, last reason=$lastReason")
            fail(context.getString(R.string.fork_tuner_err_no_picture, lastReason))
        }
    }

    // --- What the app and the controller call ------------------------------------------------

    /** Tune [inputId] to [channelUri] now, or as soon as the player box gives a view. */
    fun tune(inputId: String, channelUri: String, meta: MediaMeta = MediaMeta()) {
        this.inputId = inputId
        this.channelUri = channelUri
        _meta.value = meta
        _error.value = null
        _isPlaying.value = false
        _buffering.value = true
        _audioOnlyMedia.value = false
        _videoRes.value = null
        _encrypted.value = null
        _audioCount.value = 0
        _subCount.value = 0
        lastReason = -1
        chosenSubId = null
        noteUntilMs = android.os.SystemClock.elapsedRealtime() + NOTE_WINDOW_MS
        main.removeCallbacks(clearDiag)
        main.postDelayed(clearDiag, NOTE_WINDOW_MS)
        lastTracksNote = null
        note("tune $channelUri (view ${if (view != null) "ready" else "not yet"})")
        if (_diagnostics.value) readChannelRow(channelUri)
        armNoPicture()
        view?.let { tuneView(it) }
    }

    /**
     * The TV's own row for the channel, read off the screen: the provider's hidden fields are where an
     * input marks a pay (scrambled) channel when it says nothing about it while playing.
     */
    private fun readChannelRow(uri: String) {
        Thread {
            runCatching {
                context.contentResolver.query(Uri.parse(uri), null, null, null, null)?.use { c ->
                    if (!c.moveToFirst()) { note("row: none"); return@use }
                    fun col(name: String): String? {
                        val i = c.getColumnIndex(name)
                        if (i < 0) return null
                        return when (c.getType(i)) {
                            android.database.Cursor.FIELD_TYPE_NULL -> "null"
                            android.database.Cursor.FIELD_TYPE_BLOB -> c.getBlob(i).let { b -> "${b.size}b:" + b.take(24).joinToString("") { "%02x".format(it) } }
                            else -> c.getString(i)
                        }
                    }
                    note("row ${col("display_number")} ${col("display_name")} type=${col("type")} service=${col("service_type")} fmt=${col("video_format")}")
                    note("row flags=${(1..4).joinToString(",") { col("internal_provider_flag$it").toString() }} scrambled=${col("scrambled")} locked=${col("locked")} browsable=${col("browsable")}")
                    note("row data=${col("internal_provider_data")}")
                    note("row ids=${col("internal_provider_id")} pkg=${col("package_name")} app=${col("app_link_intent_uri")}")
                    // Anything else this TV's provider adds (its own CA or service columns).
                    val known = setOf(
                        "_id", "display_number", "display_name", "type", "service_type", "video_format",
                        "internal_provider_flag1", "internal_provider_flag2", "internal_provider_flag3",
                        "internal_provider_flag4", "internal_provider_data", "internal_provider_id",
                        "scrambled", "locked", "browsable", "package_name", "app_link_intent_uri",
                    )
                    val extra = c.columnNames.filter { it !in known }
                        .mapNotNull { n -> col(n)?.takeIf { it != "null" && it.isNotEmpty() }?.let { "$n=${it.take(24)}" } }
                    extra.chunked(4).take(4).forEach { note("row+ " + it.joinToString(" ")) }
                } ?: note("row: query gave nothing")
            }.onFailure { note("row: ${it.javaClass.simpleName} ${it.message}") }
        }.start()
    }

    private fun armNoPicture() {
        main.removeCallbacks(noPicture)
        main.postDelayed(noPicture, NO_PICTURE_MS)
    }

    /** Stop and let the TV input go (the decoder and the tuner are freed for IPTV or the Philips app). */
    fun reset() {
        if (channelUri != null) note("reset (input released)")
        main.removeCallbacks(noPicture)
        inputId = null
        channelUri = null
        _isPlaying.value = false
        _buffering.value = false
        _error.value = null
        _audioOnlyMedia.value = false
        _videoRes.value = null
        runCatching { view?.reset() }
    }

    /** The player box's [TvView] arrived: it gets the callback, and the tune waiting for it. */
    fun attach(tvView: TvView) {
        if (view === tvView) return
        view?.let { old -> runCatching { old.setCallback(null); old.reset() } }
        view = tvView
        tvView.setCallback(callback)
        applyVolume(tvView)
        tuneView(tvView)
    }

    /** The player box left the screen: release the input with it. */
    fun detach(tvView: TvView) {
        if (view !== tvView) return
        runCatching { tvView.setCallback(null); tvView.reset() }
        view = null
        _isPlaying.value = false
    }

    private fun tuneView(tvView: TvView) {
        val input = inputId ?: return
        val uri = channelUri ?: return
        Log.i(TAG, "tune $input $uri")
        runCatching { tvView.tune(input, Uri.parse(uri)) }
            .onFailure {
                Log.w(TAG, "tune failed: ${it.message}")
                fail(context.getString(R.string.fork_tuner_err_connect))
            }
    }

    private fun fail(message: String) {
        _buffering.value = false
        _isPlaying.value = false
        _error.value = PlaybackFailure.Raw(message)
    }

    // --- What the TV input says -------------------------------------------------------------

    private val callback = object : TvView.TvInputCallback() {
        override fun onVideoAvailable(inputId: String) {
            note("video available")
            main.removeCallbacks(noPicture)
            _buffering.value = false
            _error.value = null
            _isPlaying.value = true
            _audioOnlyMedia.value = false
        }

        override fun onVideoUnavailable(inputId: String, reason: Int) {
            note("video unavailable reason=$reason")
            lastReason = reason
            when (reason) {
                REASON_TUNING, REASON_BUFFERING -> {
                    _buffering.value = true
                    _isPlaying.value = false
                }
                REASON_AUDIO_ONLY -> {
                    // A radio channel: playing, with sound only.
                    main.removeCallbacks(noPicture)
                    _buffering.value = false
                    _isPlaying.value = true
                    _audioOnlyMedia.value = true
                }
                REASON_WEAK_SIGNAL -> fail(context.getString(R.string.fork_tuner_err_weak_signal))
                REASON_NOT_CONNECTED, REASON_INSUFFICIENT_RESOURCE -> fail(context.getString(R.string.fork_tuner_err_taken))
                in REASON_CAS_FIRST..REASON_CAS_LAST -> {
                    fail(context.getString(R.string.fork_tuner_err_encrypted))
                    _encrypted.value = channelUri
                }
                else -> fail(context.getString(R.string.fork_tuner_err_no_picture, reason))
            }
        }

        override fun onConnectionFailed(inputId: String) {
            note("connection failed")
            fail(context.getString(R.string.fork_tuner_err_connect))
        }

        override fun onDisconnected(inputId: String) {
            // The Philips TV app (or another) took the tuner back.
            note("disconnected")
            fail(context.getString(R.string.fork_tuner_err_taken))
        }

        override fun onChannelRetuned(inputId: String, channelUri: Uri) {
            // The input moved to another channel by itself (its own key handling, for one).
            note("input retuned itself to $channelUri (asked ${this@TunerEngine.channelUri})")
        }

        override fun onContentBlocked(inputId: String, rating: TvContentRating) {
            note("content blocked")
            fail(context.getString(R.string.fork_tuner_err_blocked))
        }

        override fun onContentAllowed(inputId: String) {
            if (_error.value != null) _error.value = null
        }

        override fun onTracksChanged(inputId: String, tracks: MutableList<TvTrackInfo>) {
            _audioCount.value = tracks.count { it.type == TvTrackInfo.TYPE_AUDIO }
            _subCount.value = tracks.count { it.type == TvTrackInfo.TYPE_SUBTITLE }
            val video = tracks.firstOrNull { it.type == TvTrackInfo.TYPE_VIDEO }
            // The TV repeats the same track list several times a second: note it only when it changes.
            val summary = "tracks video=${video?.let { "${it.videoWidth}x${it.videoHeight}" } ?: "none"} " +
                "audio=${_audioCount.value} subs=${_subCount.value} " +
                tracks.filter { it.type == TvTrackInfo.TYPE_SUBTITLE }.take(4)
                    .joinToString(" ") { "[${it.id}:${it.language.orEmpty()}]" }
            if (summary != lastTracksNote) {
                lastTracksNote = summary
                note(summary)
            }
            tracks.firstOrNull { it.type == TvTrackInfo.TYPE_VIDEO }?.let { video ->
                _videoRes.value = classifyResolution(video.videoWidth, video.videoHeight)
            }
            // The chosen subtitle language again, on this channel's tracks.
            val lang = chosenSubLang ?: return
            val subs = tracks.filter { it.type == TvTrackInfo.TYPE_SUBTITLE }
            val pick = subs.firstOrNull { it.id == chosenSubId } ?: subs.firstOrNull { it.language.orEmpty() == lang }
            if (pick != null && pick.id != chosenSubId) applySubtitle(pick)
        }

        override fun onTrackSelected(inputId: String, type: Int, trackId: String?) {
            val kind = when (type) {
                TvTrackInfo.TYPE_AUDIO -> "audio"
                TvTrackInfo.TYPE_VIDEO -> "video"
                TvTrackInfo.TYPE_SUBTITLE -> "subs"
                else -> "type$type"
            }
            note("input selected $kind=$trackId")
        }

        override fun onVideoSizeChanged(inputId: String, width: Int, height: Int) {
            note("video size ${width}x$height")
            _videoRes.value = classifyResolution(width, height)
        }
    }

    // --- PlaybackEngine ---------------------------------------------------------------------

    /** Live from an aerial-style tuner: there is no pause. */
    override fun togglePlayPause() {}

    /** The input scales the picture itself; zoom is not offered. */
    override fun setZoomMode(mode: ZoomMode) {}

    override fun adjustVolume(delta: Int) {
        _volume.value = (_volume.value + delta).coerceIn(0, 100)
        muted = false
        view?.let(::applyVolume)
    }

    override fun toggleMute() {
        muted = !muted
        view?.let(::applyVolume)
    }

    private fun applyVolume(tvView: TvView) {
        runCatching { tvView.setStreamVolume(if (muted || previewMuted) 0f else _volume.value / 100f) }
    }

    /** The guide's preview pane: silent unless "preview audio" is on. Full screen clears it. */
    private var previewMuted = false

    fun setPreviewMuted(on: Boolean) {
        previewMuted = on
        view?.let(::applyVolume)
    }

    /** The channel the input is tuned (or tuning) to; null when it holds nothing. */
    val tunedUri: String? get() = channelUri

    /** Tune the same channel again — after the Philips app took the tuner back, or a failed tune. */
    override fun retry() {
        val v = view ?: return
        _error.value = null
        _buffering.value = true
        tuneView(v)
    }

    private fun tracksOf(type: Int): List<TvTrackInfo> = runCatching { view?.getTracks(type) }.getOrNull().orEmpty()

    private fun optionsOf(type: Int, kind: TrackLabelKind): List<TrackOption> {
        val selected = runCatching { view?.getSelectedTrack(type) }.getOrNull()
        return tracksOf(type).mapIndexed { i, t ->
            val lang = t.language?.takeIf { it.isNotBlank() }
            TrackOption(
                label = t.description?.toString()?.takeIf { it.isNotBlank() }
                    ?: lang
                    ?: context.getString(R.string.fork_tuner_track, i + 1),
                mpvId = i,
                selected = t.id == selected,
                lang = lang,
                typeIndex = i,
                labelKind = kind,
            )
        }
    }

    override fun audioTracks(): List<TrackOption> = optionsOf(TvTrackInfo.TYPE_AUDIO, TrackLabelKind.AUDIO)

    /** Subtitles: the one shown as selected is the one the user chose, not what the input reports. */
    override fun textTracks(): List<TrackOption> =
        optionsOf(TvTrackInfo.TYPE_SUBTITLE, TrackLabelKind.SUBTITLE).let { list ->
            val tracks = tracksOf(TvTrackInfo.TYPE_SUBTITLE)
            list.mapIndexed { i, o -> o.copy(selected = chosenSubId != null && tracks.getOrNull(i)?.id == chosenSubId) }
        }

    private fun applySubtitle(track: TvTrackInfo) {
        chosenSubId = track.id
        note("subs: ask id=${track.id} lang=${track.language} desc=${track.description} view=${view != null}")
        runCatching {
            view?.setCaptionEnabled(true)
            view?.selectTrack(TvTrackInfo.TYPE_SUBTITLE, track.id)
        }.onFailure { note("subs: select failed ${it.javaClass.simpleName} ${it.message}") }
        note("subs: now selected=${runCatching { view?.getSelectedTrack(TvTrackInfo.TYPE_SUBTITLE) }.getOrNull()}")
    }

    override fun selectAudio(id: Int) {
        val track = tracksOf(TvTrackInfo.TYPE_AUDIO).getOrNull(id) ?: return
        runCatching { view?.selectTrack(TvTrackInfo.TYPE_AUDIO, track.id) }
    }

    override fun selectSubtitle(id: Int) {
        val track = tracksOf(TvTrackInfo.TYPE_SUBTITLE).getOrNull(id) ?: return
        chosenSubLang = track.language.orEmpty()
        applySubtitle(track)
    }

    override fun disableSubtitles() {
        note("subs: off")
        chosenSubLang = null
        chosenSubId = null
        runCatching {
            view?.selectTrack(TvTrackInfo.TYPE_SUBTITLE, null)
            view?.setCaptionEnabled(false)
        }
    }

    private companion object {
        const val TAG = "TunerEngine"
        const val NO_PICTURE_MS = 10_000L
        const val NOTE_WINDOW_MS = 5 * 60_000L
        const val DIAG_TIME = "HH:mm:ss"
        const val DIAG_LINES = 24
        const val PREFS = "fork_tuner"
        const val KEY_DIAG = "diagnostics"

        // TvInputManager.VIDEO_UNAVAILABLE_REASON_*, by value: several are newer than this module's minSdk.
        const val REASON_TUNING = 1
        const val REASON_WEAK_SIGNAL = 2
        const val REASON_BUFFERING = 3
        const val REASON_AUDIO_ONLY = 4
        const val REASON_NOT_CONNECTED = 5
        const val REASON_INSUFFICIENT_RESOURCE = 6
        // CAS_UNKNOWN (18) and CAS_NO_LICENSE … CAS_REBOOTING (7–17): the channel is scrambled.
        const val REASON_CAS_FIRST = 7
        const val REASON_CAS_LAST = 18
    }
}
