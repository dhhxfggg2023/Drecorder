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
import dev.drecorder.audio.edit.EditPreview
import dev.drecorder.audio.edit.PreviewFadeProcessor
import dev.drecorder.audio.edit.PreviewItem
import dev.drecorder.audio.edit.TrackEffect
import dev.drecorder.audio.edit.hasActiveEffect
import dev.drecorder.audio.edit.trackEffects
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow

/**
 * Plays the track the editor is working on.
 *
 * Without effects this is a plain [ExoPlayer] playlist that plays the original
 * AAC bytes without a decode. With effects it uses a second ExoPlayer whose audio
 * sink carries a [PreviewFadeProcessor]: media3's CompositionPlayer ignores
 * item-level audio processors, so the exporter's FadeAudioProcessor is never
 * heard otherwise. Both players share the [Player] interface and the editor
 * only calls that.
 *
 * Seeking and position are always in track time: [EditPreview.locate] and
 * [EditPreview.outputMsAt] translate between track time and (item, offset).
 * Media3's seekTo(long) seeks inside the *current* item, so passing track time
 * to it broke playback and seeking on any multi-clip track with effects.
 */
@androidx.media3.common.util.UnstableApi
@androidx.media3.common.util.ExperimentalApi
class EditPreviewPlayer(context: Context) {

    private val appContext = context.applicationContext

    private val plainPlayer: ExoPlayer = ExoPlayer.Builder(appContext).build()

    /** Populated only when effects are present; null otherwise. */
    private var effectPlayer: ExoPlayer? = null

    /** Processor installed on [effectPlayer]'s audio sink. */
    private var processor: PreviewFadeProcessor? = null

    /** Shared with the processor so it can measure effects in track time. */
    private val startOffsetMs = AtomicLong(0L)

    /** Which path the last [play] used, so every other method routes correctly. */
    private var usingEffects = false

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
        val effects = clips.trackEffects()
        val hasEffects = effects.hasActiveEffect()
        val playlist = EditPreview.build(clips)
        val seek = EditPreview.locate(playlist, fromMs)
        log("play from=" + fromMs + " clips=" + playlist.size + " seek=" + seek?.index + "@" + seek?.offsetMs + " effects=" + hasEffects)
        if (seek == null) {
            lastError = "nothing to play"
            return false
        }

        startOffsetMs.set(fromMs.coerceAtLeast(0L))
        val player: ExoPlayer
        if (hasEffects) {
            val result = runCatching {
                releaseEffectPlayer()
                startOffsetMs.set(fromMs.coerceAtLeast(0L))
                val factory = EffectRenderersFactory(appContext, startOffsetMs, effects)
                val created = ExoPlayer.Builder(appContext)
                    .setRenderersFactory(factory)
                    .build()
                created.addListener(playerListener)
                runCatching { created.setAudioAttributes(AudioAttributes.DEFAULT, true) }
                effectPlayer = created
                processor = factory.processor
                created
            }
            if (result.isFailure) {
                lastError = result.exceptionOrNull()?.let { describe(it) }
                return false
            }
            player = result.getOrThrow()
            usingEffects = true
        } else {
            releaseEffectPlayer()
            usingEffects = false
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

    /**
     * Replaces the effect snapshot on the active player without restarting it.
     * Returns false when the effect path is not active, so the caller can
     * decide whether to restart playback with the new effects.
     */
    fun updateEffects(clips: List<EditClip>): Boolean {
        val updated = clips.trackEffects()
        return processor?.let {
            it.updateEffects(updated)
            true
        } ?: false
    }

    /** Renderers factory that installs the effect processor on the audio sink. */
    private class EffectRenderersFactory(
        context: Context,
        private val startOffsetMs: AtomicLong,
        effects: List<TrackEffect>,
    ) : DefaultRenderersFactory(context) {
        val processor = PreviewFadeProcessor(startOffsetMs::get, effects)

        override fun buildAudioSink(
            context: Context,
            enableFloatOutput: Boolean,
            enableAudioOutputPlaybackParameters: Boolean,
        ): AudioSink {
            return DefaultAudioSink.Builder(context)
                // The processor only handles PCM16; float output would bypass it.
                .setEnableFloatOutput(false)
                .setAudioProcessors(arrayOf(processor))
                .build()
        }
    }

    /** Drops the effect player, if there is one. */
    private fun releaseEffectPlayer() {
        effectPlayer?.let { player ->
            runCatching { player.removeListener(playerListener) }
            runCatching { player.release() }
        }
        effectPlayer = null
        processor = null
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

    private fun activePlayer(): ExoPlayer = if (usingEffects) effectPlayer ?: plainPlayer else plainPlayer

    /** Moves playback to [outputMs] of the track. */
    fun seekTo(outputMs: Long) {
        val seek = EditPreview.locate(items, outputMs) ?: return
        startOffsetMs.set(outputMs.coerceAtLeast(0L))
        log("seek to=" + outputMs + " index=" + seek.index + " offset=" + seek.offsetMs)
        // Media3's seekTo(long) targets the current item, not the playlist.
        runCatching { activePlayer().seekTo(seek.index, seek.offsetMs) }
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
            EditPreview.outputMsAt(items, player.currentMediaItemIndex, player.currentPosition) ?: 0L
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
        releaseEffectPlayer()
    }

    private fun log(message: String) {
        Log.i(TAG, message)
    }

    private companion object {
        const val TAG = "Drecorder"
    }
}
