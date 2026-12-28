package dev.drecorder.audio.edit

import kotlin.math.max
import kotlin.math.min

/**
 * One stretch of the preview timeline with the gain and end fades that apply to it.
 *
 * Times are absolute on the track, so a processor listening to one continuous PCM
 * stream can reproduce per-clip effects without item boundaries from ExoPlayer.
 */
data class TrackEffect(
    val startMs: Long,
    val endMs: Long,
    val gainPermille: Int = GainSpec.UNITY_PERMILLE,
    val fadeInMs: Long = 0L,
    val fadeOutMs: Long = 0L,
) {
    val active: Boolean
        get() = gainPermille != GainSpec.UNITY_PERMILLE || fadeInMs > 0L || fadeOutMs > 0L

    /** Linear fade envelope at [timeMs] of the track, 0..1. */
    fun envelopeAt(timeMs: Long): Float {
        if (timeMs !in startMs until endMs) return 1f
        val duration = endMs - startMs
        val inside = timeMs - startMs
        var envelope = 1f
        if (fadeInMs > 0L && inside < fadeInMs) {
            val len = min(fadeInMs, duration)
            envelope = min(envelope, inside.toFloat() / len.toFloat())
        }
        val fadeOutFrames = min(fadeOutMs, max(0L, duration - min(fadeInMs, duration)))
        val fadeOutStart = duration - fadeOutFrames
        if (fadeOutFrames > 0L && inside >= fadeOutStart) {
            val remaining = max(0L, duration - inside)
            envelope = min(envelope, remaining.toFloat() / fadeOutFrames.toFloat())
        }
        return envelope
    }

    /** Linear amplitude at [timeMs] of the track, combining fade envelope and gain. */
    fun amplitudeAt(timeMs: Long): Float = envelopeAt(timeMs) * GainSpec.linear(gainPermille)
}

/** Flattens the track's clips into one effect stretch per clip. */
fun List<EditClip>.trackEffects(): List<TrackEffect> {
    var cursor = 0L
    return map { clip ->
        val effect = TrackEffect(
            startMs = cursor,
            endMs = cursor + clip.durationMs,
            gainPermille = clip.gainPermille,
            fadeInMs = clip.fade.fadeInMs,
            fadeOutMs = clip.fade.fadeOutMs,
        )
        cursor += clip.durationMs
        effect
    }
}

/** Amplitude for a track time across a list of effects, 1f outside all of them. */
fun List<TrackEffect>.amplitudeAt(timeMs: Long): Float {
    return envelopeAt(timeMs) * gainAt(timeMs)
}

fun List<TrackEffect>.envelopeAt(timeMs: Long): Float {
    var index = 0
    while (index < size) {
        val effect = this[index]
        if (timeMs < effect.startMs) return 1f
        if (timeMs < effect.endMs) return effect.envelopeAt(timeMs)
        index++
    }
    return 1f
}

fun List<TrackEffect>.gainAt(timeMs: Long): Float {
    var index = 0
    while (index < size) {
        val effect = this[index]
        if (timeMs < effect.startMs) return 1f
        if (timeMs < effect.endMs) return GainSpec.linear(effect.gainPermille)
        index++
    }
    return 1f
}

/** True when any effect stretch changes the audio. */
fun List<TrackEffect>.hasActiveEffect(): Boolean = any { it.active }
