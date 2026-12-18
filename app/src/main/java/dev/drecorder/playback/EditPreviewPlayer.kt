package dev.drecorder.playback

import android.content.Context
import android.net.Uri
import android.util.Log
import androidx.media3.common.AudioAttributes
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.ExperimentalApi
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.transformer.Composition
import androidx.media3.transformer.CompositionPlayer
import dev.drecorder.audio.edit.EditClip
import dev.drecorder.audio.edit.EditComposition
import dev.drecorder.audio.edit.EditPlan
import dev.drecorder.audio.edit.EditPreview
import dev.drecorder.audio.edit.PreviewItem
import dev.drecorder.audio.edit.SourceSpan
import dev.drecorder.audio.edit.KeepRange
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow

/**
 * Plays the track the editor is working on.
 *
 * Without fades this is a plain [ExoPlayer] playlist: that is the path that
 * works on every device here, and it plays the original AAC bytes without a
 * decode. With fades it switches to media3's [CompositionPlayer] fed by the
 * *same* [Composition] the exporter uses, because a fade is an audio processor
 * and only that player runs the processors per media item at the right time.
 * The two players share the [Player] interface and the editor only calls that.
 *
 * Seeking is by track time in both paths; [EditPreview.locate] translates a
 * moment into (playlist index, offset inside the clip) for the plain player,
 * and the composition player seeks on its own timeline.
 */
@UnstableApi
@ExperimentalApi
class EditPreviewPlayer(context: Context) {

    private val appContext = context.applicationContext

    private val plainPlayer: ExoPlayer = ExoPlayer.Builder(appContext).build()

    private var compositionPlayer: CompositionPlayer? = null

    /** Which path the last [play] used, so every other method routes correctly. */
    private var usingComposition = false

    /** The playlist the plain player loaded, kept to translate positions both ways. */
    private var items: List<PreviewItem> = emptyList()

    private var trackMs: Long = 0L

    private val _finished = MutableSharedFlow<Unit>(extraBufferCapacity = 4)
    val finished: SharedFlow<Unit> = _finished

    private val _failed = MutableSharedFlow<Throwable>(extraBufferCapacity = 4)
    val failed: SharedFlow<Throwable> = _failed

    private val plainListener = object : Player.Listener {
        override fun onPlaybackStateChanged(playbackState: Int) {
            log("state=${stateWord(playbackState)} position=$positionMs of $trackMs")
            if (!usingComposition && playbackState == Player.STATE_ENDED) _finished.tryEmit(Unit)
        }

        override fun onIsPlayingChanged(isPlaying: Boolean) {
            log("isPlaying=$isPlaying state=$stateLabel position=$positionMs")
        }

        override fun onPlayerError(error: PlaybackException) {
            log("error=${describe(error)}")
            _failed.tryEmit(error)
        }
    }

    private val compositionListener = object : Player.Listener {
        override fun onPlaybackStateChanged(playbackState: Int) {
            log("composition state=${stateWord(playbackState)} position=$positionMs of $trackMs")
            if (usingComposition && playbackState == Player.STATE_ENDED) _finished.tryEmit(Unit)
        }

        override fun onPlayerError(error: PlaybackException) {
            log("composition error=${describe(error)}")
            _failed.tryEmit(error)
        }
    }

    init {
        runCatching { plainPlayer.setAudioAttributes(AudioAttributes.DEFAULT, true) }
        plainPlayer.addListener(plainListener)
    }
    /**
     * Loads [clips] and starts at [fromMs] of the track.
     *
     * `durationOf` gives a clip's source length when a composition is needed;
     * the editor already has it from the waveform decode.
     */
    fun play(
        clips: List<EditClip>,
        fromMs: Long = 0L,
        durationOf: (java.io.File) -> Long = { 0L },
    ): Boolean {
        val hasFade = clips.any { it.fade.active }
        if (hasFade) {
            return playComposition(clips, fromMs, durationOf)
        }
        usingComposition = false
        releaseComposition()
        val playlist = EditPreview.build(clips)
        val seek = EditPreview.locate(playlist, fromMs)
        log("play from=$fromMs clips=${playlist.size} seek=${seek?.index}@${seek?.offsetMs}")
        if (seek == null) {
            lastError = "nothing to play"
            return false
        }
        val result = runCatching {
            items = playlist
            trackMs = EditPreview.totalMs(playlist)
            plainPlayer.setMediaItems(
                playlist.map { item -> mediaItemFor(item) },
                seek.index,
                seek.offsetMs,
            )
            plainPlayer.prepare()
            plainPlayer.playWhenReady = true
        }
        lastError = result.exceptionOrNull()?.let { describe(it) }
        log("play returned success=${result.isSuccess} error=${lastError ?: "none"}")
        return result.isSuccess
    }

    /**
     * The faded path: one composition for the whole track, built from the
     * exact same [EditPlan] the exporter takes, so the preview and the export
     * apply the same fades to the same clips.
     */
    private fun playComposition(
        clips: List<EditClip>,
        fromMs: Long,
        durationOf: (java.io.File) -> Long,
    ): Boolean {
        val plan = EditPlan(
            clips.map { clip ->
                SourceSpan(
                    file = clip.file,
                    durationMs = durationOf(clip.file).takeIf { it > 0L } ?: clip.endMs,
                    keep = listOf(KeepRange(clip.startMs, clip.endMs, clip.fade)),
                )
            },
        )
        // Building the composition is part of playing it: `build` trims clips
        // and throws when nothing is left ("no audio left to export"). It used
        // to sit outside this `runCatching`, so that throw escaped a function
        // the editor calls from a button — the press either crashed the app or
        // left the transport claiming to play silence. Whatever it throws is a
        // reason the preview did not start, which is what lastError reports.
        val result = runCatching {
            val composition = EditComposition.build(plan)
            releaseComposition()
            val player = CompositionPlayer.Builder(appContext).build()
            player.addListener(compositionListener)
            runCatching { player.setAudioAttributes(AudioAttributes.DEFAULT, true) }
            player.setComposition(composition, fromMs)
            trackMs = plan.fittedDurationMs
            usingComposition = true
            compositionPlayer = player
            player.prepare()
            player.playWhenReady = true
        }
        lastError = result.exceptionOrNull()?.let { describe(it) }
        result.exceptionOrNull()?.let { log("composition stack=" + it.stackTraceToString().take(2000)) }
        log("composition play success=${result.isSuccess} error=${lastError ?: "none"}")
        return result.isSuccess
    }

    /**
     * Drops the composition player, if there is one.
     *
     * Releasing is the one thing that must not be skipped when a new player is
     * built: the old one holds an audio session and a decoder, and a device
     * with a few of those left behind starts refusing to open another. Both
     * paths that replace it go through here so neither can forget.
     */
    private fun releaseComposition() {
        compositionPlayer?.let { player ->
            runCatching { player.removeListener(compositionListener) }
            runCatching { player.release() }
        }
        compositionPlayer = null
    }

    private fun mediaItemFor(item: PreviewItem): MediaItem {
        val clip = item.clip
        return MediaItem.Builder()
            .setUri(Uri.fromFile(clip.file))
            .setClippingConfiguration(
                MediaItem.ClippingConfiguration.Builder()
                    .setStartPositionMs(clip.startMs)
                    .setEndPositionMs(clip.endMs)
                    .build(),
            )
            .build()
    }

    /** Moves playback to [outputMs] of the track. */
    fun seekTo(outputMs: Long) {
        if (usingComposition) {
            compositionPlayer?.let { runCatching { it.seekTo(outputMs) } }
            return
        }
        val seek = EditPreview.locate(items, outputMs) ?: return
        log("seek to=$outputMs index=${seek.index} offset=${seek.offsetMs}")
        runCatching { plainPlayer.seekTo(seek.index, seek.offsetMs) }
    }

    /** Pauses without dropping the playlist, so pressing play again resumes. */
    fun pause() {
        if (usingComposition) compositionPlayer?.let { runCatching { it.pause() } }
        else runCatching { plainPlayer.pause() }
    }

    fun stop() {
        if (usingComposition) compositionPlayer?.let { runCatching { it.stop() } }
        else runCatching { plainPlayer.stop() }
    }

    var lastError: String? = null
        private set

    val positionMs: Long
        get() = if (usingComposition) {
            compositionPlayer?.currentPosition ?: 0L
        } else {
            runCatching {
                val index = plainPlayer.currentMediaItemIndex
                EditPreview.outputMsAt(items, index, plainPlayer.currentPosition) ?: 0L
            }.getOrDefault(0L)
        }

    val durationMs: Long
        get() = if (usingComposition) trackMs else runCatching {
            if (trackMs > 0L) trackMs else plainPlayer.duration.coerceAtLeast(0L)
        }.getOrDefault(0L)

    val isPlaying: Boolean
        get() = runCatching {
            if (usingComposition) compositionPlayer?.isPlaying == true else plainPlayer.isPlaying
        }.getOrDefault(false)

    val isBuffering: Boolean
        get() = runCatching {
            val state = if (usingComposition) {
                compositionPlayer?.playbackState ?: Player.STATE_IDLE
            } else plainPlayer.playbackState
            state == Player.STATE_BUFFERING
        }.getOrDefault(false)

    val stateLabel: String
        get() = stateWord(
            if (usingComposition) compositionPlayer?.playbackState ?: Player.STATE_IDLE
            else runCatching { plainPlayer.playbackState }.getOrDefault(Player.STATE_IDLE),
        )

    private fun stateWord(state: Int): String = when (state) {
        Player.STATE_IDLE -> "idle"
        Player.STATE_BUFFERING -> "buffering"
        Player.STATE_READY -> "ready"
        Player.STATE_ENDED -> "ended"
        else -> "state=$state"
    }

    fun describe(error: Throwable): String {
        val playback = error as? PlaybackException
            ?: return error.message?.takeIf { it.isNotBlank() } ?: error.javaClass.simpleName
        val cause = playback.cause?.message?.takeIf { it.isNotBlank() }
        return cause?.let { "${playback.errorCodeName}：$it" } ?: playback.errorCodeName
    }

    fun release() {
        runCatching {
            plainPlayer.removeListener(plainListener)
            plainPlayer.release()
        }
        releaseComposition()
    }

    private fun log(message: String) {
        Log.i(TAG, message)
    }

    private companion object {
        const val TAG = "Drecorder"
    }
}
