package dev.drecorder.audio.edit

/**
 * Optional linear fade at the two ends of one clip, in milliseconds.
 *
 * A zero duration means no fade: the export keeps media3's transmux path and
 * the audio is copied byte for byte. A positive duration makes that end of the
 * clip ramp linearly between silence and full volume, which requires decoding
 * and re-encoding that clip.
 *
 * [FadeSpec] travels on [EditClip] rather than in the export UI state so the
 * preview player and the exporter cannot disagree about which ends fade.
 */
data class FadeSpec(
    val fadeInMs: Long = 0L,
    val fadeOutMs: Long = 0L,
) {

    init {
        require(fadeInMs >= 0L) { "fadeInMs ($fadeInMs) must not be negative" }
        require(fadeOutMs >= 0L) { "fadeOutMs ($fadeOutMs) must not be negative" }
    }

    /** True when at least one end has a fade, i.e. the clip needs processing. */
    val active: Boolean get() = fadeInMs > 0L || fadeOutMs > 0L

    companion object {
        val NONE = FadeSpec()
    }
}

/**
 * Space still available for one end of the fade on a clip of [durationMs].
 *
 * The two ends must not overlap: a fade-in of 800 ms and a fade-out of 800 ms
 * on a one-second clip would never reach full volume, it would sit in a
 * permanent volume dip. The other end's duration is therefore subtracted.
 */
internal fun FadeSpec.availableFor(fadeIn: Boolean, durationMs: Long): Long {
    val other = if (fadeIn) fadeOutMs else fadeInMs
    return (durationMs - other).coerceAtLeast(0L)
}

/** Clamps one requested duration into the space that is actually free. */
internal fun FadeSpec.clampEnd(ms: Long, fadeIn: Boolean, durationMs: Long): Long =
    ms.coerceIn(0L, availableFor(fadeIn, durationMs))

/**
 * Clamps a fade to a clip: neither end may exceed the clip, and the two ends
 * may not overlap. When the sum is too large both are scaled down together so
 * they meet exactly, which keeps both fades audible instead of dropping one.
 */
internal fun FadeSpec.clampedTo(durationMs: Long): FadeSpec {
    val limit = durationMs.coerceAtLeast(0L)
    // Fade-in is the first end, fade-out the second: the second one may only
    // take what is left after the first. The first is never shrunk to make
    // room for the second.
    val inMs = fadeInMs.coerceIn(0L, limit)
    val outMs = fadeOutMs.coerceIn(0L, limit - inMs)
    return FadeSpec(inMs, outMs)
}