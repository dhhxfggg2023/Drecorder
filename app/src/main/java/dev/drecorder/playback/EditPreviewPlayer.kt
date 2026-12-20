package dev.drecorder.playback

import android.content.Context
import android.net.Uri
import android.util.Log
import androidx.media3.common.AudioAttributes
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.audio.DefaultAudioSink
import dev.drecorder.audio.edit.EditClip
import dev.drecorder.audio.edit.PreviewFadeProcessor
import dev.drecorder.audio.edit.EditPreview
import dev.drecorder.audio.edit.PreviewItem
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow

/**
 * Plays the track the editor is working on.
 *
 * Without fades this is a plain [ExoPlayer] playlist that plays the original
 * AAC bytes without a decode. With fades it uses a second ExoPlayer whose audio
 * sink carries a [PreviewFadeProcessor]: media3's CompositionPlayer ignores
 * item-level audio processors, so the exporter's FadeAudioProcessor is never
 * heard otherwise. Both players share the [Player] interface and the editor
 * only calls that.
 *
 * Seeking is by track time in both paths; [EditPreview.locate] translates a
 * moment into (playlist index, offset inside the clip).
 */
@androidx.media3.common.util.UnstableApi
@androidx.media3.common.util.ExperimentalApi
class EditPreviewPlayer(context: Context) {

    private val appContext = context.applicationContext

    private val plainPlayer: ExoPlayer = ExoPlayer.Builder(appContext).build()

    /** Populated only when a fade is present; null otherwise. */
    private var fadePlayer: ExoPlayer? = null

    /** Shared with the fade processor so it can measure the ramp in track time. */
    private val startOffsetMs = AtomicLong(0L)

    /** Which path the last [play] used, so every other method routes correctly. */
    private var usingFade = false

    /** The playlist the current player loaded, kept to translate positions both ways. */
    private var items: List<PreviewItem> = emptyList()

    private var trackMs: Long = 0L

    private val _finished = MutableSharedFlow<Unit>(extraBufferCapacity = 4)
    val finished: SharedFlow<Unit> = _finished

    private val _failed = MutableSharedFlow<Throwable>(extraBufferCapacity = 4)
    val failed: SharedFlow<Throwable> = _failed

    private val playerListener = object : Player.Listener {
        override fun onPlaybackStateChanged(playbackState: Int) {
            log("playback state=" + stateWord(playbackState) + " position=" + positionMs + " of " + trackMs)
            if (playbackState == Player.STATE_ENDED) _finished.tryEmit(Unit)
        }

        override fun onIsPlayingChanged(isPlaying: Boolean) {
            log("isPlaying=" + isPlaying + " state=" + stateLabel + " position=" + positionMs)
        }

        override fun onPlayerError(error: PlaybackException) {
            log("error=" + describe(error))
            _failed.tryEmit(error)
        }
    }

    init {
        runCatching { plainPlayer.setAudioAttributes(AudioAttributes.DEFAULT, true) }
        plainPlayer.addListener(playerListener)
    }

    /**
     * Loads [clips] and starts at [fromMs] of the track.
     *
     * 'durationOf' is unused now (the exporter probes source lengths itself),
     * but kept in the signature so the editor does not need to know which
     * player path is active.
     */
    fun play(
        clips: List<EditClip>,
        fromMs: Long = 0L,
        durationOf: (java.io.File) -> Long = { 0L },
    ): Boolean {
        val hasFade = clips.any { it.fade.active }
        val playlist = EditPreview.build(clips)
        val seek = EditPreview.locate(playlist, fromMs)
        log("play from=" + fromMs + " clips=" + playlist.size + " seek=" + seek?.index + "@" + seek?.offsetMs + " fade=" + hasFade)
        if (seek == null) {
            lastError = "nothing to play"
            return false
        }

        startOffsetMs.set(fromMs.coerceAtLeast(0L))
        val player: ExoPlayer
        if (hasFade) {
            // Only the outermost fades are previewable: the sink sees one
            // continuous stream with no reliable per-item boundary.
            val fadeIn = clips.firstOrNull()?.fade?.fadeInMs ?: 0L
            val fadeOut = clips.lastOrNull()?.fade?.fadeOutMs ?: 0L
            val total = EditPreview.totalMs(playlist)
            val result = runCatching {
                releaseFadePlayer()
                startOffsetMs.set(fromMs.coerceAtLeast(0L))
                val factory = FadeRenderersFactory(appContext, fadeIn, fadeOut, total, startOffsetMs)
                val created = ExoPlayer.Builder(appContext)
                    .setRenderersFactory(factory)
                    .build()
                created.addListener(playerListener)
                runCatching { created.setAudioAttributes(AudioAttributes.DEFAULT, true) }
                fadePlayer = created
                created
            }
            if (result.isFailure) {
                lastError = result.exceptionOrNull()?.let { describe(it) }
                return false
            }
            player = result.getOrThrow()
            usingFade = true
        } else {
            releaseFadePlayer()
            usingFade = false
            player = plainPlayer
        }

        val result = runCatching {
            items = playlist
            trackMs = EditPreview.totalMs(playlist)
            player.setMediaItems(
                playlist.map { item -> mediaItemFor(item) },
                seek.index,
                seek.offsetMs,
            )
            player.prepare()
            player.playWhenReady = true
        }
        lastError = result.exceptionOrNull()?.let { describe(it) }
        log("play returned success=" + result.isSuccess + " error=" + (lastError ?: "none"))
        return result.isSuccess
    }

    /** Renderers factory that installs the fade processor on the audio sink. */
    private class FadeRenderersFactory(
        context: Context,
        private val fadeInMs: Long,
        private val fadeOutMs: Long,
        private val trackMs: Long,
        private val startOffsetMs: AtomicLong,
    ) : DefaultRenderersFactory(context) {
        override fun buildAudioSink(
            context: Context,
            enableFloatOutput: Boolean,
            enableAudioOutputPlaybackParameters: Boolean,
        ): AudioSink {
            val processor = PreviewFadeProcessor(fadeInMs, fadeOutMs, trackMs, startOffsetMs::get)
            return DefaultAudioSink.Builder(context)
                // The processor only handles PCM16; float output would bypass it.
                .setEnableFloatOutput(false)
                .setAudioProcessors(arrayOf(processor))
                .build()
        }
    }

    /** Drops the fade player, if there is one. */
    private fun releaseFadePlayer() {
        fadePlayer?.let { player ->
            runCatching { player.removeListener(playerListener) }
            runCatching { player.release() }
        }
        fadePlayer = null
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

    private fun activePlayer(): ExoPlayer = if (usingFade) fadePlayer ?: plainPlayer else plainPlayer

    /** Moves playback to [outputMs] of the track. */
    fun seekTo(outputMs: Long) {
        startOffsetMs.set(outputMs.coerceAtLeast(0L))
        if (usingFade) {
            fadePlayer?.let { runCatching { it.seekTo(outputMs) } }
            return
        }
        val seek = EditPreview.locate(items, outputMs) ?: return
        log("seek to=" + outputMs + " index=" + seek.index + " offset=" + seek.offsetMs)
        runCatching { plainPlayer.seekTo(seek.index, seek.offsetMs) }
    }

    /** Pauses without dropping the playlist, so pressing play again resumes. */
    fun pause() {
        runCatching { activePlayer().pause() }
    }

    fun stop() {
        runCatching { activePlayer().stop() }
    }

    var lastError: String? = null
        private set

    val positionMs: Long
        get() = runCatching {
            val player = activePlayer()
            if (usingFade) {
                player.currentPosition
            } else {
                EditPreview.outputMsAt(items, player.currentMediaItemIndex, player.currentPosition) ?: 0L
            }
        }.getOrDefault(0L)

    val durationMs: Long
        get() = if (trackMs > 0L) trackMs else runCatching {
            activePlayer().duration.coerceAtLeast(0L)
        }.getOrDefault(0L)

    val isPlaying: Boolean
        get() = runCatching { activePlayer().isPlaying }.getOrDefault(false)

    val isBuffering: Boolean
        get() = runCatching {
            activePlayer().playbackState == Player.STATE_BUFFERING
        }.getOrDefault(false)

    val stateLabel: String
        get() = stateWord(runCatching { activePlayer().playbackState }.getOrDefault(Player.STATE_IDLE))

    private fun stateWord(state: Int): String = when (state) {
        Player.STATE_IDLE -> "idle"
        Player.STATE_BUFFERING -> "buffering"
        Player.STATE_READY -> "ready"
        Player.STATE_ENDED -> "ended"
        else -> "state=" + state
    }

    fun describe(error: Throwable): String {
        val playback = error as? PlaybackException
            ?: return error.message?.takeIf { it.isNotBlank() } ?: error.javaClass.simpleName
        val cause = playback.cause?.message?.takeIf { it.isNotBlank() }
        return cause?.let { playback.errorCodeName + "：" + it } ?: playback.errorCodeName
    }

    fun release() {
        runCatching {
            plainPlayer.removeListener(playerListener)
            plainPlayer.release()
        }
        releaseFadePlayer()
    }

    private fun log(message: String) {
        Log.i(TAG, message)
    }

    private companion object {
        const val TAG = "Drecorder"
    }
}
