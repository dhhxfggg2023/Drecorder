package dev.drecorder.ui.editor

import android.os.Handler
import android.os.Looper
import android.util.Log
import android.widget.Toast
import androidx.compose.animation.core.FloatExponentialDecaySpec
import androidx.compose.animation.core.animateDecay
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.horizontalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowBack
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.AssistChip
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledIconButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Slider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameMillis
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import dev.drecorder.R
import dev.drecorder.ui.UiPreferences
import dev.drecorder.ui.design.OutlinedActionButton
import dev.drecorder.ui.design.ChoicePill
import dev.drecorder.ui.design.TextActionButton
import dev.drecorder.ui.design.TonalActionButton
import dev.drecorder.ui.recordingTitle
import dev.drecorder.audio.edit.AudioFormatProbe
import dev.drecorder.audio.edit.AudioFormatSpec
import dev.drecorder.audio.edit.EditFormats
import dev.drecorder.audio.edit.EditClip
import dev.drecorder.audio.edit.EditDraft
import dev.drecorder.audio.edit.EditDraftStore
import dev.drecorder.audio.edit.FadeSpec
import dev.drecorder.audio.edit.EditCursor
import dev.drecorder.audio.edit.EditExportResult
import dev.drecorder.audio.edit.EditExporter
import dev.drecorder.audio.edit.EditFollow
import dev.drecorder.audio.edit.EditHistory
import dev.drecorder.audio.edit.EditMarkerPlan
import dev.drecorder.audio.edit.EditMarkers
import dev.drecorder.audio.edit.EditSegment
import dev.drecorder.audio.edit.EditTrack
import dev.drecorder.audio.edit.GainSpec
import dev.drecorder.audio.edit.PeakData
import dev.drecorder.audio.edit.PeakDecoder
import dev.drecorder.audio.edit.PeakLod
import dev.drecorder.audio.edit.PlayheadClock
import dev.drecorder.audio.edit.PeaksCache
import dev.drecorder.audio.edit.TrackPeaks
import dev.drecorder.audio.edit.WaveformGain
import dev.drecorder.data.DerivedMarker
import dev.drecorder.data.Recording
import dev.drecorder.data.formatDuration
import dev.drecorder.playback.EditPreviewPlayer
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.math.abs
import kotlin.math.roundToLong

/**
 * What the editor knows about one recording's waveform.
 *
 * The track draws one waveform built from the clips, but the *source* waveforms
 * are per file: a recording is decoded once however many times it appears.
 */
private data class Waveform(
    val displayName: String,
    val durationMs: Long,
    val peaks: PeakData? = null,
    val loading: Boolean = false,
    val error: String? = null,
)

/** Fraction of WaveformGain's display scale used in the editor, leaving room for +6 dB. */
private const val DISPLAY_HEADROOM_SCALE = 0.55f

/** How a stored gain permille is displayed under the unit chosen in settings. */
private fun formatGain(permille: Int, unit: UiPreferences.GainUnit): String =
    if (unit == UiPreferences.GainUnit.Decibels) {
        GainSpec.formatDb(permille)
    } else {
        GainSpec.formatMultiplier(permille) + "×"
    }

/** Compact gain caption for the narrow toolbar button. */
private fun formatGainCaption(permille: Int, unit: UiPreferences.GainUnit): String =
    if (unit == UiPreferences.GainUnit.Decibels) {
        GainSpec.formatDbCompact(permille)
    } else {
        GainSpec.formatMultiplier(permille) + "×"
    }

/**
 * Something the user asked for that changes the recording without a way back.
 *
 * Every one of these throws audio away or replaces a file on disk and cannot be
 * undone from inside the editor, so each one is held until the user says yes.
 */
private sealed interface PendingEdit {
    data class DeleteSegment(val segment: EditSegment) : PendingEdit

    data class KeepOnly(val segment: EditSegment) : PendingEdit

    data class Repeat(val segment: EditSegment) : PendingEdit

    /**
     * Replace one recording on disk with the result.
     *
     * [file] is the recording that gets replaced — always the file the user was
     * shown in the dialog. It is *not* "the first clip" any more: overwriting the
     * first source of a merge wrote the whole merged track over one of its own
     * inputs, which silently destroyed that recording and left the result
     * pointing at itself.
     */
    data class Overwrite(val name: String, val file: File) : PendingEdit
}

/**
 * The editor: one track, one playhead, one waveform — the shape every mobile
 * editor has, and the one the user asked for twice.
 *
 * Top to bottom: the toolbar, the waveform (which takes the space it needs, not
 * a strip at the top), the merge strip *only* when more than one recording is in
 * play, the actions for the picked stretch, and a transport bar at the bottom
 * where a thumb reaches it. Cut points live on the waveform; the only list is
 * the list of recordings being merged, because that is the one order the user
 * has to be able to change.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun EditorScreen(
    recordings: List<Recording>,
    onBack: () -> Unit,
    onExported: (File) -> Unit = {},
    /** Lists the recordings that can be appended to this session. */
    loadLibrary: suspend () -> List<Recording> = { emptyList() },
    /**
     * When true and a draft exists for [draftMainSource], the editor starts from
     * the saved clips (trims, cuts, inserts, merges, fades, deletes, repeats) and
     * loads every clip's waveform. False starts from [recordings] as-is.
     */
    autoRestoreDraft: Boolean = false,
    /** Persists the draft after every edit. Null disables draft saving. */
    draftStore: EditDraftStore? = null,
    /** The recording this draft is anchored to; required when [draftStore] is set. */
    draftMainSource: File? = null,
    /** Called after a draft is saved or cleared, so the library list can refresh. */
    onDraftChanged: () -> Unit = {},
    /**
     * Show the recording for listening only: the waveform and the transport stay,
     * every editing control goes away and the top bar offers "edit" instead. The
     * player is this screen minus its tools — not a second player with its own
     * drawing.
     */
    playerMode: Boolean = false,
    /** Invoked from the player's top bar to open the editing tools. */
    onEdit: () -> Unit = {},
    /** Which unit the gain dialog offers, chosen in settings. */
    gainUnit: UiPreferences.GainUnit = UiPreferences.GainUnit.Decibels,
) {
    // Text comes from `LocalResources`, not from the context: a string read
    // through the context is cached against the configuration it was created
    // with, so after a language change the screen kept the old language
    // (Lint's LocalContextGetResourceValueCall, 17 hits across the app).
    val context = LocalContext.current
    val resources = LocalResources.current
    val scope = rememberCoroutineScope()

    var clips by remember { mutableStateOf(emptyList<EditClip>()) }
    val latestClips = rememberUpdatedState(clips)

    /**
     * Every edit made in this session, newest last, so "撤销" can walk back
     * through them one at a time without limit.
     *
     * A snapshot is just the previous immutable clip list: no audio is copied
     * and no pixels are kept, so the stack costs a few hundred bytes per edit.
     * It starts empty even when the editor opens a restored draft: undo goes
     * back through what was done in this session, not before it.
     */
    var history by remember { mutableStateOf(EditHistory.EMPTY) }
    // Set the moment an export commits, so leaving the editor does not re-save a
    // draft whose edits have already been written to a real recording.
    var draftCommitted by remember { mutableStateOf(false) }

    /**
     * The track exactly as the main recording was recorded: one full-length
     * clip, no cuts, no fades. Null until the recordings have been resolved.
     *
     * A draft only means "there is an edit to come back to". Opening the
     * editor and backing out without touching anything leaves this track
     * unchanged, so there is nothing to resume and no draft is written — a
     * draft row for an untouched recording was a phantom in the library.
     */
    var pristineClips by remember { mutableStateOf<List<EditClip>?>(null) }
    val latestPristine = rememberUpdatedState(pristineClips)
    var waveforms by remember { mutableStateOf(emptyMap<String, Waveform>()) }

    /**
     * How far each whole-recording decode has got, 0..100.
     *
     * Kept apart from [waveforms] on purpose: [waveforms] is what the track
     * envelope is built from, and writing a progress tick into it rebuilt that
     * envelope — a fresh multi-hundred-kilobyte array per percent, per
     * recording — which is what made a first open of a long recording feel
     * like wading through mud while the bar crawled.
     */
    var decodeProgress by remember { mutableStateOf(emptyMap<String, Int>()) }

    /**
     * Where the playhead is, in track time — and, with [viewportSpanMs], the
     * whole state of the timeline.
     *
     * The red line is drawn in the middle of the screen, always, so the window
     * is not state at all: the waveform derives it from these two numbers. That
     * is what makes the line unable to move — there is no second owner of the
     * viewport left for it to drift with (2026-10-23「红色光标固定在屏幕中间，不要动」).
     *
     * Nothing in *this* function body reads it, deliberately: while the player
     * runs, the value changes every frame, and reading it here would recompose
     * the whole page — chips, buttons, ruler and all — sixty times a second.
     * The waveform reads it inside its own draw block (a draw, not a
     * recomposition), and the clock below reads it once a second (「波形移动的帧率
     * 太低，看起来卡卡的」, 2026-10-23).
     */
    var playheadMs by remember { mutableLongStateOf(0L) }

    /** How much of the recording is on screen: the zoom. */
    var viewportSpanMs by remember { mutableStateOf(0L) }

    /**
     * The playhead at whole seconds, for the clock under the waveform.
     *
     * Derived, so the label recomposes once a second instead of once a frame.
     */
    val playheadSecond by remember {
        derivedStateOf { playheadMs / 1_000L * 1_000L }
    }

    /**
     * The stretch the user picked, in track time.
     *
     * Only ever what the user tapped, and tapping the same stretch again clears
     * it: a selection that can only be replaced is a selection the user cannot
     * get rid of.
     */
    var pickedSegment by remember { mutableStateOf<EditSegment?>(null) }

    /** The cut point the user tapped, so it can be joined back. */
    var pickedCutMs by remember { mutableStateOf<Long?>(null) }

    var previewPlaying by remember { mutableStateOf(false) }
    var buffering by remember { mutableStateOf(false) }
    /** The moment playback was asked to start at, so the follow loop can wait for it. */
    var startedAtMs by remember { mutableLongStateOf(0L) }
    var dragging by remember { mutableStateOf(false) }
    /** The fling still scrolling the timeline, so a new touch can stop it. */
    var flingJob by remember { mutableStateOf<Job?>(null) }

    var exporting by remember { mutableStateOf(false) }
    var exportProgress by remember { mutableLongStateOf(0L) }
    var notice by remember { mutableStateOf<String?>(null) }
    var mismatch by remember { mutableStateOf<String?>(null) }

    var showExportDialog by remember { mutableStateOf(false) }
    var showOrder by remember { mutableStateOf(false) }
    var pendingEdit by remember { mutableStateOf<PendingEdit?>(null) }
    var fadePickerFor by remember { mutableStateOf<Pair<EditSegment, Boolean>?>(null) }
    var fadeCustomText by remember { mutableStateOf("") }
    /** Stretch whose volume gain is being edited; holds the dialog's live draft. */
    var gainDialogFor by remember { mutableStateOf<EditSegment?>(null) }
    var gainDraftPermille by remember { mutableIntStateOf(GainSpec.UNITY_PERMILLE) }
    var insertCandidates by remember { mutableStateOf<List<Recording>?>(null) }

    val decodeCancelled = remember { AtomicBoolean(false) }
    /**
     * Scope for work that must die with the screen.
     *
     * [rememberCoroutineScope] is cancelled on dispose as well, but the decode
     * path also needs to be cancelled from [DisposableEffect] before the player
     * is released, so it gets a scope of its own.
     */
    val waveformScope = rememberCoroutineScope()
    val previewPlayer = remember { EditPreviewPlayer(context) }
    val exporter = remember { EditExporter(context) }

    val totalMs = EditTrack.totalMs(clips)
    /**
     * The clips the waveform and preview player use while the gain dialog is open.
     * Only this derived value changes as the slider moves; [clips], history and
     * the draft stay untouched until the user presses Apply.
     */
    val activeClips = remember(clips, gainDialogFor, gainDraftPermille) {
        val segment = gainDialogFor
        if (segment == null) clips
        else EditTrack.setGain(clips, segment.startMs, segment.endMs, gainDraftPermille)
    }
    val activeTotalMs = EditTrack.totalMs(activeClips)
    val cutPoints = EditTrack.cutPoints(clips)

    /**
     * The stretches the track is built from, in play order.
     *
     * Consecutive clips of one recording are one stretch; the same recording in
     * two places is two stretches. Grouping by file instead made the copy the
     * user inserted inseparable from the recording they inserted it into
     * (「实际上两个音频是可以不一样的」, m00001).
     */
    val runs = remember(clips) { EditTrack.runs(clips) }

    /** The track's waveform, built from the clips; null until they exist. */
    val trackPeaks: PeakData? = remember(clips, waveforms) {
        TrackPeaks.build(clips = clips, peaksOf = { file -> waveforms[file.path]?.peaks })
    }
    /** Waveform with the live gain draft applied, for the picture while dragging. */
    val activePeaks: PeakData? = remember(activeClips, waveforms) {
        TrackPeaks.build(clips = activeClips, peaksOf = { file -> waveforms[file.path]?.peaks })
    }
    /** Fixed display scale from un-gained peaks, leaving room for +6 dB (2x). */
    val displayScale = remember(clips, waveforms) {
        WaveformGain.gainFor(
            TrackPeaks.build(
                clips = clips.map { it.copy(gainPermille = GainSpec.UNITY_PERMILLE) },
                peaksOf = { file -> waveforms[file.path]?.peaks },
            ),
        ) * DISPLAY_HEADROOM_SCALE
    }

    /** The plan the exporter and the preview player take: one clip, one source. */
    val plan = remember(clips, waveforms) {
        EditTrack.toPlan(clips) { file -> waveforms[file.path]?.durationMs ?: 0L }
    }

    // --- waveforms -------------------------------------------------------------

    /**
     * Decodes one recording's waveform, cache first.
     *
     * A recording is decoded once however many clips point at it, so repeating a
     * stretch costs nothing.
     */
    suspend fun ensureWaveform(recording: Recording) {
        val key = recording.file.path
        if (waveforms[key]?.peaks != null || waveforms[key]?.loading == true) return
        val startedAt = android.os.SystemClock.elapsedRealtime()
        waveforms = waveforms + (
            key to Waveform(
                displayName = recording.displayName,
                durationMs = recording.durationMs,
                loading = true,
            )
            )

        val cacheFile = PeaksCache.fileFor(recording.file, context.filesDir)
        val cached = withContext(Dispatchers.IO) {
            // Old-format caches (v2 after a format bump) are refused on every
            // open. Delete them once so this decode is a one-time migration,
            // not a permanent full decode each time an old recording is opened.
            PeaksCache.discardIfInvalid(cacheFile, recording.file)
            val read = PeaksCache.read(cacheFile, recording.file)
            // A cache that reads cleanly but is mostly a flat line is not a
            // quiet recording: it is the damage earlier bucketing left behind, and
            // drawing it shows gaps where the audio has sound
            // (「每次开启 app 都要自己核对缓存对不对，不对就清除重建」). Rebuilt here
            // rather than trusted, because only a decoder can tell the two apart.
            if (read != null && PeaksCache.silentFraction(read)) {
                Log.w(
                    "DrecorderWaveform",
                    "cache mostly silent, rebuilding: " + recording.file.name,
                )
                runCatching { cacheFile.delete() }
                null
            } else {
                read
            }
        }
        // Says which of the four ways a cache can miss happened — no file, a
        // version mismatch, a size mismatch or an mtime mismatch — and how long
        // the lookup took either way. Without this the editor silently decodes
        // whole recordings and there is no way to find out why: a release build
        // cannot be inspected with adb and has no debugger.
        Log.i(
            "DrecorderWaveform",
            "open " + recording.file.name +
                " cache=" + (cached != null) +
                " in " + (android.os.SystemClock.elapsedRealtime() - startedAt) + "ms" +
                (if (cached == null) " because " + PeaksCache.diagnoseMiss(cacheFile, recording.file) else ""),
        )
        if (cached != null) {
            waveforms = waveforms + (
                key to Waveform(
                    displayName = recording.displayName,
                    durationMs = recording.durationMs,
                    peaks = cached.data,
                )
                )
            return
        }

        val decoded = withContext(Dispatchers.IO) {
            PeakDecoder().decode(
                file = recording.file,
                onProgress = { percent ->
                    scope.launch { decodeProgress = decodeProgress + (key to percent) }
                },
                // A long recording is decoded in segments, and the waveform of
                // the part already done is handed over after every segment: the
                // timeline fills in while the rest is still being decoded.
                onPartial = { partial ->
                    scope.launch {
                        val known = waveforms[key]
                            ?: Waveform(recording.displayName, recording.durationMs)
                        waveforms = waveforms + (key to known.copy(peaks = partial))
                    }
                },
                cancelled = decodeCancelled,
            )
        }

        Log.i(
            "DrecorderWaveform",
            "decoded " + recording.file.name + " in " +
                (android.os.SystemClock.elapsedRealtime() - startedAt) + "ms",
        )
        waveforms = when (decoded) {
            is PeakDecoder.Result.Success -> {
                withContext(Dispatchers.IO) {
                    runCatching { PeaksCache.write(cacheFile, decoded.data, recording.file) }
                }
                waveforms + (
                    key to Waveform(
                        displayName = recording.displayName,
                        durationMs = recording.durationMs,
                        peaks = decoded.data,
                    )
                    )
            }

            is PeakDecoder.Result.Failure -> waveforms + (
                key to Waveform(
                    displayName = recording.displayName,
                    durationMs = recording.durationMs,
                    error = when (decoded.reason) {
                        PeakDecoder.Reason.Cancelled -> resources.getString(
                            R.string.editor_waveform_cancelled,
                        )
                        PeakDecoder.Reason.Stalled -> resources.getString(
                            R.string.editor_waveform_stalled,
                        )
                        PeakDecoder.Reason.Unknown -> decoded.message
                    },
                )
                )
        }
    }

    /**
     * Writes the current track as a draft, or removes the draft when the track
     * is back to the untouched recording.
     *
     * A draft is a promise that there is something to come back to. Opening the
     * editor and backing out without touching anything leaves the track equal
     * to the pristine one, so nothing is written and any earlier draft is
     * removed — an untouched recording must not grow a phantom draft row.
     *
     * Runs off the UI thread; a failed write is logged and swallowed — losing a
     * draft is bad, but crashing the editor over a full disk is worse.
     */
    fun saveDraft(track: List<EditClip>) {
        val store = draftStore ?: return
        val main = draftMainSource ?: return
        val pristine = pristineClips
        // While the baseline is unknown (the recordings are still resolving)
        // writing nothing is the safe answer: the editor was just opened.
        if (pristine == null) return
        val edited = track != pristine
        scope.launch(Dispatchers.IO) {
            runCatching {
                if (edited) {
                    store.save(EditDraft(main.absolutePath, track))
                } else {
                    store.remove(main.absolutePath)
                }
                onDraftChanged()
            }.onFailure { Log.w("DrecorderDraft", "save draft failed", it) }
        }
    }

    /** Removes the draft once its edits have been exported. */
    fun clearDraft() {
        val store = draftStore ?: return
        val main = draftMainSource ?: return
        draftCommitted = true
        scope.launch(Dispatchers.IO) {
            runCatching {
                store.remove(main.absolutePath)
                onDraftChanged()
            }.onFailure { Log.w("DrecorderDraft", "clear draft failed", it) }
        }
    }

    /** Fills the track from the recordings this session opened with. */
    LaunchedEffect(recordings) {
        if (clips.isNotEmpty()) return@LaunchedEffect
        val restored = if (autoRestoreDraft && draftStore != null && draftMainSource != null) {
            draftStore.load(draftMainSource)
        } else {
            null
        }
        val untouched = recordings.map { recording ->
            EditClip(file = recording.file, startMs = 0L, endMs = recording.durationMs)
        }
        pristineClips = untouched
        clips = restored?.clips ?: untouched
        waveforms = recordings.associate { recording ->
            recording.file.path to Waveform(
                displayName = recording.displayName,
                durationMs = recording.durationMs,
            )
        }
        val length = EditTrack.totalMs(clips)
        viewportSpanMs = EditMarkerPlan.initialSpanMs(length)
        playheadMs = 0L
        // A restored draft is kept as-is; a fresh open writes nothing until the
        // user actually edits. Saving on open is what left a draft row behind
        // for a recording nobody had touched.
    }

    DisposableEffect(Unit) {
        onDispose {
            // Closing the editor has to stop the work it started: a full decode
            // of a long recording is minutes of MediaCodec, and leaving it
            // running kept the CPU busy and the file open after the screen was
            // gone. Cancelling the scope is what actually awaits the decoder;
            // the flag alone is only checked between reads.
            decodeCancelled.set(true)
            waveformScope.coroutineContext.cancelChildren(CancellationException("editor closed"))
            previewPlayer.release()
            // Flush the latest track synchronously. Backing out is exactly when a
            // draft matters most, and an async write launched here could be
            // cancelled along with the screen before it lands. Same rule as
            // saveDraft: only an edited track is worth a draft; backing out of
            // an untouched recording removes any stale draft instead of writing
            // one for an edit that never happened.
            val store = draftStore
            val main = draftMainSource
            val pristine = latestPristine.value
            if (!draftCommitted && store != null && main != null && pristine != null) {
                runCatching {
                    if (latestClips.value != pristine) {
                        store.save(EditDraft(main.absolutePath, latestClips.value))
                    } else {
                        store.remove(main.absolutePath)
                    }
                }.onFailure { Log.w("DrecorderDraft", "flush draft on exit failed", it) }
            }
        }
    }

    // --- the detail waveform ---------------------------------------------------

    /** How wide the waveform is, in pixels: this is what the resolution depends on. */
    var waveformWidthPx by remember { mutableIntStateOf(0) }

    /**
     * The resolution the stretch on screen needs.
     *
     * The cached waveform is one bucket per 10 ms, and at two seconds across a
     * phone that is a five-pixel block per bucket — the sound becomes a row of
     * wide steps instead of a wave (「放大了就像一个个很宽的东西挤在一起」,
     * m00001). [PeakLod] answers with the resolution that gives two buckets per
     * pixel, which is what keeps the shape the same at every zoom.
     */
    val detailBuckets = PeakLod.bucketsPerSecondFor(viewportSpanMs, waveformWidthPx)
    // Only when the cache is *materially* short of what the screen could show.
    // Asking for "any more than the cache" would start a window decode for a
    // picture a tenth finer than the one already on screen — a seek, a codec
    // start and a cache write for something nobody can see.
    val wantsDetail = viewportSpanMs > 0L &&
        PeakLod.needsFinerWaveform(viewportSpanMs, waveformWidthPx, PeakLod.COARSE)

    /**
     * The page the detail is decoded for, in track time.
     *
     * Quantised on purpose: the playhead moves every frame, and a decode keyed on
     * it would restart the codec continuously (2026-10-21, 「播放一两秒就停」). A
     * page is half a screen, so a decode buys the window a whole screen of
     * scrolling.
     */
    val detailPageMs = (viewportSpanMs / 2).coerceAtLeast(1L)
    val detailStartMs by remember(detailPageMs) {
        derivedStateOf {
            Math.floorDiv(playheadMs - detailPageMs, detailPageMs) * detailPageMs
        }
    }

    /** The detail waveforms decoded for [detailStartMs], per recording. */
    // Keyed on the track and the resolution as well as being plain state: data
    // decoded for the previous track, or at the previous rung of the zoom ladder,
    // must not be mistaken for coverage of the current request.
    var detailPeaks by remember(clips, detailBuckets) {
        mutableStateOf(emptyMap<String, PeakData>())
    }

    /**
     * The stretch the current [detailPeaks] actually covers, in track time.
     *
     * A decode is only skipped when the data on hand covers the whole requested
     * window: drawing from a window that ends mid-screen would punch a hole, so
     * coverage has to be exact, not "close enough".
     */
    var decodedFromMs by remember(clips, detailBuckets) { mutableStateOf(Long.MIN_VALUE) }
    var decodedUntilMs by remember(clips, detailBuckets) { mutableStateOf(Long.MIN_VALUE) }

    /**
     * The whole-recording decode runs only when the overview is what is on
     * screen.
     *
     * Zoomed in, what the eye needs is the visible stretch, and that comes from
     * the detail path below — decoding the entire recording up front made
     * opening one wait for all of it, which is the exact opposite of what a
     * person opening a recording wants (「波形加载不应该一次性全部加载，应该先加载
     * 我正在看的」). Zoomed out past the detail ladder, the 10 ms overview buckets
     * are the picture, so that is when the whole file is decoded — progressively,
     * with what is done showing up as it goes.
     *
     * It runs in [waveformScope] rather than this effect's scope, so a zoom
     * change does not kill a decode half-way and restart it from nothing.
     */
    LaunchedEffect(clips, wantsDetail, recordings, viewportSpanMs) {
        if (viewportSpanMs <= 0L) return@LaunchedEffect
        if (wantsDetail) return@LaunchedEffect
        recordings.forEach { recording ->
            waveformScope.launch { ensureWaveform(recording) }
        }
    }

    LaunchedEffect(clips, wantsDetail, detailBuckets, detailStartMs) {
        if (!wantsDetail) {
            detailPeaks = emptyMap()
            decodedFromMs = Long.MIN_VALUE
            decodedUntilMs = Long.MIN_VALUE
            return@LaunchedEffect
        }
        val fromMs = detailStartMs
        // Six pages, not the three the screen needs: the window is wide enough
        // that the playhead takes several pages to walk out of it, so a decode
        // serves several page changes before the next one is due.
        val toMs = fromMs + detailPageMs * 6
        // The screen is what has to be covered, not the requested window: the
        // request advances with the playhead, so asking "is my request inside
        // the data" re-decoded on every page change even when nothing on screen
        // needed it. Asking "is the screen inside the data" decodes only when
        // the playhead has actually walked to the edge of what is decoded.
        if (playheadMs - detailPageMs >= decodedFromMs &&
            playheadMs + detailPageMs <= decodedUntilMs
        ) {
            return@LaunchedEffect
        }
        // One bucket of the requested resolution is the unit the window is
        // rounded to, so the same page always decodes the same audio and the
        // cache hits when the user comes back to it.
        val bucketMs = (1_000L / detailBuckets).coerceAtLeast(1L)
        val decoded = mutableMapOf<String, PeakData>()
        for ((file, range) in sourceRanges(clips, fromMs, toMs)) {
            if (range.isEmpty()) continue
            val startMs = Math.floorDiv(range.first, bucketMs) * bucketMs
            val endMs = ((range.last + bucketMs) / bucketMs) * bucketMs
            if (endMs <= startMs) continue
            val cacheFile = PeaksCache.windowFileFor(
                recording = file,
                cacheDirectory = context.filesDir,
                bucketsPerSecond = detailBuckets,
                startMs = startMs,
                spanMs = endMs - startMs,
            )
            val cached = withContext(Dispatchers.IO) { PeaksCache.readWindow(cacheFile, file) }
            if (cached != null) {
                decoded[file.path] = cached.data
                continue
            }
            val result = withContext(Dispatchers.IO) {
                PeakDecoder(bucketsPerSecond = detailBuckets).decodeWindow(
                    file = file,
                    startMs = startMs,
                    endMs = endMs,
                )
            }
            if (result is PeakDecoder.Result.Success) {
                decoded[file.path] = result.data
                withContext(Dispatchers.IO) {
                    runCatching { PeaksCache.writeWindow(cacheFile, result.data, file) }
                }
            }
        }
        detailPeaks = decoded
        decodedFromMs = fromMs
        decodedUntilMs = toMs
        withContext(Dispatchers.IO) { runCatching { PeaksCache.pruneWindows(context.filesDir) } }
    }

    /**
     * What the waveform draws: the overview, or the detail where it has arrived.
     *
     * Mixed per recording rather than all-or-nothing: a file that has not been
     * decoded in detail yet keeps the overview for its stretch, so scrolling
     * never punches a hole in the waveform while the decoder works.
     */
    val displayPeaks: PeakData? = remember(
        activeClips,
        waveforms,
        detailPeaks,
        detailBuckets,
        wantsDetail,
        detailStartMs,
        detailPageMs,
        activePeaks,
    ) {
        if (!wantsDetail || detailPeaks.isEmpty() || activePeaks == null) {
            activePeaks
        } else {
            TrackPeaks.build(
                clips = activeClips,
                peaksOf = { file -> detailPeaks[file.path] ?: waveforms[file.path]?.peaks },
                bucketsPerSecond = detailBuckets,
                fromMs = detailStartMs,
                toMs = detailStartMs + detailPageMs * 3,
            ) ?: activePeaks
        }
    }

    /**
     * Pushes the live gain draft to the playing audio sink without restarting
     * playback. When the effect path was not active before the dialog, restarts
     * at the current position so the first gain change is audible too.
     */
    LaunchedEffect(activeClips, previewPlaying) {
        if (!previewPlaying || gainDialogFor == null) return@LaunchedEffect
        if (!previewPlayer.updateEffects(activeClips)) {
            val at = playheadMs.coerceIn(0L, (activeTotalMs - 1L).coerceAtLeast(0L))
            playheadMs = at
            startedAtMs = at
            previewPlayer.play(
                activeClips,
                fromMs = at,
                durationOf = { file -> waveforms[file.path]?.durationMs ?: 0L },
            )
        }
    }


    /**
     * Says why the preview died when it dies *after* the press.
     *
     * `play()` can only report what throws while the composition is handed over;
     * a file that fails to load, decode or route reports through the player's
     * error callback instead, and nothing was listening to it. The result was the
     * worst of both: no sound, no reason, and a button stuck on Pause claiming to
     * be playing — every report of "试听还是失败" arrived with nothing to read.
     */
    LaunchedEffect(previewPlayer) {
        previewPlayer.failed.collect { error ->
            previewPlaying = false
            buffering = false
            notice = resources.getString(R.string.editor_preview_failed) +
                "：" + previewPlayer.describe(error)
        }
    }

    /**
     * Puts the button back to Play when the composition reaches its end.
     *
     * Without this the transport kept showing Pause over a player that had
     * nothing left to play, so the next press paused instead of playing.
     */
    LaunchedEffect(previewPlayer) {
        previewPlayer.finished.collect {
            previewPlaying = false
            buffering = false
        }
    }

    // --- playback --------------------------------------------------------------

    /**
     * Starts playing where the playhead is.
     *
     * The seek happens before the first frame is shown, so playback begins at the
     * playhead instead of at the beginning of the track and then jumping.
     */
    fun togglePlay() {
        // Playback owns the playhead from this moment. A fling still coasting
        // from the last drag would keep writing the same value from its own
        // coroutine, and two owners of one state is the bug this whole screen
        // was rebuilt to remove (m03765).
        flingJob?.cancel()
        flingJob = null
        if (previewPlaying) {
            previewPlayer.pause()
            // The follow loop glides a few tens of milliseconds behind the audio
            // while it plays; on pause that lag has to close immediately or the
            // line keeps sliding for a moment after the sound stopped.
            playheadMs = previewPlayer.positionMs.coerceIn(0L, totalMs)
            previewPlaying = false
            return
        }
        if (clips.isEmpty() || totalMs <= 0L) return
        // Standing on the end means "from the beginning". A seek to the end of
        // the composition lands on silence and ends immediately, and the user
        // reads that as the second press failing (m00376).
        val from = if (playheadMs >= totalMs - END_TOLERANCE_MS) {
            0L
        } else {
            playheadMs.coerceIn(0L, (totalMs - 1L).coerceAtLeast(0L))
        }
        playheadMs = from
        startedAtMs = from
        buffering = true
        // A playlist of clipped media items, on the same player the library
        // uses. The composition the exporter needs is not on this path any
        // more: a composition exists to be muxed into one file, and asking its
        // player for the sound of an edit is what answered with silence for
        // three releases (m00678).
        val started = previewPlayer.play(
            clips,
            fromMs = from,
            durationOf = { file -> waveforms[file.path]?.durationMs ?: 0L },
        )
        previewPlaying = started
        if (!started) {
            buffering = false
            notice = resources.getString(R.string.editor_preview_failed) +
                (previewPlayer.lastError?.let { error -> "：$error" } ?: "")
        }
    }

    /**
     * The editor is the player: opening a recording starts it.
     *
     * The library no longer has a play button of its own — tapping a recording
     * opens it here, and the thing the user wanted to hear starts playing
     * (m00678). It waits for the clips the first frame fills in, and does it
     * once: an edit that pauses playback must not be restarted by a recompose.
     */
    var autoStarted by remember { mutableStateOf(false) }
    LaunchedEffect(clips.isNotEmpty(), totalMs) {
        if (!autoStarted && clips.isNotEmpty() && totalMs > 0L) {
            autoStarted = true
            togglePlay()
        }
    }

    /**
     * Follows the player while it plays.
     *
     * The playhead is the player's position and the window is pinned to it, so
     * the waveform slides past a red line that never moves. Driven by the frame
     * clock rather than a timer: a tenth of a second is visible at this size.
     *
     * The position is ignored until the player has actually arrived at
     * [startedAtMs]: a player that has not finished seeking reports zero, and
     * zero is a position like any other — reading it would drag the playhead to
     * the start and turn "play from here" into "play from the beginning".
     */
    /**
     * Follows playback with the frame clock and nothing else.
     *
     * The player is never asked where it is while playing. An audio sink
     * reports its position in coarse steps — tens of milliseconds — and every
     * attempt to smooth, extrapolate, clamp or servo those steps reintroduced
     * them as a visible jump. Five rounds of tuning the old loop did not fix
     * it; the loop itself was wrong. [PlayheadClock] is uniform by
     * construction and unit-tested at every phone refresh rate.
     *
     * The player is consulted only at real discontinuities — press play, seek,
     * pause — where [alignTo] is called explicitly rather than polled.
     */
    LaunchedEffect(previewPlaying, totalMs, startedAtMs) {
        if (!previewPlaying) return@LaunchedEffect
        val clock = PlayheadClock(startMs = startedAtMs, totalMs = totalMs)
        var waitingToStart = true
        while (previewPlaying) {
            withFrameMillis { frameMs ->
                buffering = previewPlayer.isBuffering
                if (buffering || dragging) {
                    // A drag or a buffer is a pause in real-time motion: reset
                    // the clock to the audio and re-anchor when it resumes.
                    clock.alignTo(previewPlayer.positionMs.coerceIn(0L, totalMs))
                    return@withFrameMillis
                }
                // Wait until the player has actually arrived at the seek, but
                // only once — after that, no poll of its position at all.
                if (waitingToStart) {
                    if (previewPlayer.positionMs < startedAtMs - START_TOLERANCE_MS) {
                        return@withFrameMillis
                    }
                    waitingToStart = false
                    clock.advance(frameMs) // the anchor frame
                    return@withFrameMillis
                }
                val running = clock.advance(frameMs)
                playheadMs = clock.valueMs
                if (!running) {
                    previewPlayer.pause()
                    previewPlaying = false
                }
            }
        }
    }
    /**
     * Reports the failure the player cannot report itself: loaded, no error, no
     * sound.
     *
     * A composition that neither plays nor errors left the screen saying it was
     * playing while the speaker stayed silent — and it is that state, not a
     * crash, that "试听还是失败" kept describing. The watchdog only reads the
     * player (state word and duration); it never moves the playhead, so it cannot
     * undo the "play from here" seek the way the follow loop once did.
     */
    LaunchedEffect(previewPlaying) {
        if (!previewPlaying) return@LaunchedEffect
        val deadline = System.currentTimeMillis() + PREVIEW_STALL_MS
        while (previewPlaying && !previewPlayer.isPlaying) {
            if (System.currentTimeMillis() >= deadline) {
                val state = previewPlayer.stateLabel
                val duration = previewPlayer.durationMs
                previewPlayer.stop()
                previewPlaying = false
                buffering = false
                notice = resources.getString(
                    R.string.editor_preview_stalled,
                    state,
                    PREVIEW_STALL_MS / 1000L,
                    duration,
                )
                return@LaunchedEffect
            }
            delay(250L)
        }
    }

    /**
     * Scrolls the timeline under the finger.
     *
     * The line keeps its pixel, so scrolling the content is what changes the
     * moment: the waveform moves with the finger and the audio under the line
     * changes by the same amount of time. That is the only thing a drag can do
     * now — with the window derived from the playhead there is no window for it
     * to move instead, and no follow rule to undo it (m03765).
     */
    fun panBy(deltaMs: Long) {
        if (deltaMs == 0L || viewportSpanMs <= 0L || totalMs <= 0L) return
        // A finger that is already moving the timeline owns it: whatever the
        // last flick was still doing is over (m03765).
        flingJob?.cancel()
        playheadMs = EditFollow.scrubbed(
            cursor = EditCursor(playheadMs, viewportSpanMs),
            deltaMs = deltaMs,
            totalMs = totalMs,
        ).playheadMs
        pickedCutMs = null
    }

    /**
     * Keeps the timeline moving after the finger lifts.
     *
     * A drag that stops dead when the finger leaves reads as a heavy picture
     * rather than as a timeline (「滑动性和灵动性太差」, 2026-10-23): the content
     * has weight, so it coasts and slows down. The velocity comes from the
     * waveform view in milliseconds per second, already converted from pixels.
     *
     * It is not run while the player is playing: the player owns the moment
     * then, and two owners of one value is the bug this screen has had twice
     * (m03765).
     */
    fun flingBy(velocityMsPerSecond: Float) {
        flingJob?.cancel()
        if (previewPlaying || totalMs <= 0L) return
        if (velocityMsPerSecond.isNaN() || abs(velocityMsPerSecond) < 1f) return
        flingJob = scope.launch {
            animateDecay(
                initialValue = playheadMs.toFloat(),
                initialVelocity = velocityMsPerSecond,
                // A friction that stops a hard fling in about a second: a long
                // coast on a phone reads as the app lagging behind the finger.
                animationSpec = FloatExponentialDecaySpec(frictionMultiplier = 1.6f),
            ) { value, _ ->
                playheadMs = value.roundToLong().coerceIn(0L, totalMs)
            }
        }
    }

    /**
     * Moves the playhead to [toMs]; used by a tap on the waveform and by the
     * merge strip.
     *
     * The moment is put under the line, so the waveform scrolls to it: the line
     * cannot land under the finger, because it does not move at all.
     */
    fun seekTo(toMs: Long) {
        if (totalMs <= 0L) return
        // A tap says which moment to be at; a flick still coasting says an
        // older one, and it would win the frame race.
        flingJob?.cancel()
        val at = toMs.coerceIn(0L, totalMs)
        playheadMs = at
        // Playing already and asked to hear from somewhere else: the playlist
        // is seeked, which is what "listen from the cursor" means.
        if (previewPlaying) {
            previewPlayer.seekTo(at)
        }
    }

    /** Pauses, replaces the track and lands the playhead back on it. */
    fun afterEdit(updated: List<EditClip>) {
        if (previewPlaying) {
            previewPlayer.pause()
            previewPlaying = false
        }
        // The one gate every edit goes through, so this is the only place a
        // snapshot has to be taken. An operation that could not change the
        // track hands back an equal list and EditHistory ignores it.
        history = history.record(clips, updated)
        clips = updated
        pickedSegment = null
        pickedCutMs = null
        val length = EditTrack.totalMs(updated)
        playheadMs = playheadMs.coerceIn(0L, length)
        if (length <= 0L) return
        // The line keeps standing in the middle; only the length of the
        // recording changed, so only the zoom has to be brought back in range.
        viewportSpanMs = viewportSpanMs.coerceIn(
            EditFollow.MIN_SPAN_MS.coerceAtMost(length),
            length,
        )
        saveDraft(updated)
    }

    /**
     * Takes the track back to how it was before the last edit.
     *
     * Repeated presses walk further back until the session's starting state;
     * there is no limit. Everything derived from the clips — waveform, cut
     * markers, fades, total length, draft — is recomputed from the restored
     * list, so this one state change brings the whole screen back with it.
     */
    fun undoLastEdit() {
        if (exporting) return
        val step = history.undo() ?: return
        if (previewPlaying) {
            previewPlayer.pause()
            previewPlaying = false
        }
        history = step.history
        clips = step.clips
        pickedSegment = null
        pickedCutMs = null
        // The export marker said "this edit is already on disk"; after going
        // back it no longer is, so leaving must save the draft again.
        draftCommitted = false
        val length = EditTrack.totalMs(step.clips)
        playheadMs = playheadMs.coerceIn(0L, length)
        if (length > 0L) {
            viewportSpanMs = viewportSpanMs.coerceIn(
                EditFollow.MIN_SPAN_MS.coerceAtMost(length),
                length,
            )
        }
        saveDraft(step.clips)
        notice = resources.getString(R.string.editor_undo_done)
    }

    /** Splits the track where the playhead stands. */
    fun addCut() {
        val updated = EditTrack.cutAt(clips, playheadMs)
        if (updated.size == clips.size) {
            notice = resources.getString(R.string.editor_cut_needs_room)
            return
        }
        pickedCutMs = null
        afterEdit(updated)
    }

    /** Applies or clears one end of a fade; the other end is left untouched. */
    fun applyFade(segment: EditSegment, fadeIn: Boolean, durationMs: Long) {
        val updated = EditTrack.setFade(
            clips,
            segment.startMs,
            segment.endMs,
            // -1 means "leave this end as it is", so fade-in and fade-out
            // can coexist on the same stretch.
            if (fadeIn) durationMs else -1L,
            if (fadeIn) -1L else durationMs,
        )
        // The model caps the duration so the two ends cannot overlap. Read back
        // what actually stuck and say so instead of claiming the full value.
        val overlapped = EditTrack.keepOnly(updated, segment.startMs, segment.endMs)
        val effective = if (fadeIn) {
            overlapped.firstOrNull()?.fade?.fadeInMs ?: 0L
        } else {
            overlapped.lastOrNull()?.fade?.fadeOutMs ?: 0L
        }
        afterEdit(updated)
        notice = when {
            // Asked for a fade and got none: the other end fills the clip. The
            // "removed" wording would claim the user deleted something they
            // never had.
            durationMs > 0L && effective <= 0L -> resources.getString(R.string.editor_fade_no_room)
            durationMs > 0L && effective < durationMs -> resources.getString(
                R.string.editor_fade_limited,
                "${effective / 1000f}s",
            )

            fadeIn && durationMs > 0L -> resources.getString(R.string.editor_fade_applied_in)
            fadeIn -> resources.getString(R.string.editor_fade_removed_in)
            durationMs > 0L -> resources.getString(R.string.editor_fade_applied_out)
            else -> resources.getString(R.string.editor_fade_removed_out)
        }
    }

    /** Opens the gain dialog without changing playback state. */
    fun openGainDialog(segment: EditSegment, implicitAll: Boolean) {
        val values = EditTrack.gainsInRange(clips, segment.startMs, segment.endMs)
        gainDraftPermille = values.firstOrNull() ?: GainSpec.UNITY_PERMILLE
        gainDialogFor = segment
    }

    /** Commits the dialog's gain draft as one undoable edit. */
    fun applyGain(segment: EditSegment, gainPermille: Int) {
        gainDialogFor = null
        val updated = EditTrack.setGain(clips, segment.startMs, segment.endMs, gainPermille)
        val label = formatGain(gainPermille, gainUnit)
        history = history.record(clips, updated)
        clips = updated
        pickedSegment = null
        pickedCutMs = null
        playheadMs = playheadMs.coerceIn(0L, EditTrack.totalMs(updated))
        saveDraft(updated)
        notice = resources.getString(R.string.editor_gain_applied, label)
        // Only an already-playing track gets the new effect snapshot; a paused
        // editor stays paused and picks up the gain on the next play.
        if (previewPlaying) previewPlayer.updateEffects(updated)
    }

    /** Discards the draft without changing playback state. */
    fun cancelGainDialog() {
        gainDialogFor = null
        gainDraftPermille = GainSpec.UNITY_PERMILLE
        if (previewPlaying) previewPlayer.updateEffects(clips)
    }

    // --- export ----------------------------------------------------------------

    /**
     * Exports the track, and reports why when it cannot.
     *
     * This used to be a flag that a `LaunchedEffect` watched — and the effect's
     * first act was to clear that same flag, which cancelled the export it had
     * just started. The cancellation reached the transformer from the wrong
     * thread and the app died: 「合并结果另存为新录音会闪退」 (m00001). A coroutine
     * launched from the request itself has no such self-cancelling owner, and
     * anything that still throws becomes a message instead of a crash.
     */
    fun startExport(destination: File?) {
        if (exporting || clips.isEmpty() || totalMs <= 0L) return
        val mainHandler = Handler(Looper.getMainLooper())
        exporting = true
        exportProgress = 0L
        val requestedPlan = plan
        val requestedClips = clips
        scope.launch {
            val result = try {
                exporter.export(
                    plan = requestedPlan,
                    destination = destination,
                    // Called on the exporter's own looper. Writing Compose state
                    // from there mutates the snapshot from a thread it does not
                    // own, and the bar then never repainted. Posted to the main
                    // looper instead.
                    onProgress = { percent ->
                        mainHandler.post { exportProgress = percent.toLong() }
                    },
                )
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Throwable) {
                EditExportResult.Failure(
                    message = failure.message ?: failure.javaClass.simpleName,
                    cause = failure,
                )
            }
            exporting = false
            when (result) {
                is EditExportResult.Success -> {
                    // The badge in the library is driven by this sidecar, and the
                    // screen used to rely on `onExported`, which the host does not
                    // pass: every export therefore looked original. The marker is
                    // written here so it happens whether or not a host listens.
                    runCatching { DerivedMarker(context).markDerived(result.file.name) }
                    // A derived recording is a NEW file, so its cache name is new
                    // too — opening it used to start a full decode from the audio,
                    // even though the very waveform the user just edited is already
                    // in memory. Aggregate the already-decoded source waveforms into
                    // the derived file's cache: no codec, no re-read of the audio,
                    // and the edited recording opens instantly like the original.
                    val derivedPlan = requestedPlan
                    val derivedClips = requestedClips
                    scope.launch {
                        withContext(Dispatchers.IO) {
                            runCatching {
                                val track = TrackPeaks.build(
                                    clips = derivedClips,
                                    peaksOf = { file ->
                                        waveforms[file.path]?.peaks
                                            ?: PeaksCache.read(
                                                PeaksCache.fileFor(file, context.filesDir),
                                                file,
                                            )?.data
                                    },
                                )
                                if (track != null) {
                                    PeaksCache.write(
                                        PeaksCache.fileFor(result.file, context.filesDir),
                                        track,
                                        result.file,
                                    )
                                }
                            }
                        }
                    }
                    Toast.makeText(
                        context,
                        resources.getString(R.string.editor_exported, result.file.name),
                        Toast.LENGTH_LONG,
                    ).show()
                    onExported(result.file)
                    // The edit is committed now; the draft has served its purpose.
                    clearDraft()
                }

                is EditExportResult.Failure -> {
                    // The reason is a value, so this screen picks the language:
                    // the exporter lives in a module that has no resources. The
                    // raw detail is appended only when it says something the
                    // phrase does not.
                    notice = resources.getString(
                        when (result.reason) {
                            EditExportResult.Failure.Reason.NothingToExport ->
                                R.string.editor_export_nothing_to_export

                            EditExportResult.Failure.Reason.SourceMissing ->
                                R.string.editor_export_source_missing

                            EditExportResult.Failure.Reason.RenameFailed ->
                                R.string.editor_export_rename_failed

                            EditExportResult.Failure.Reason.TransformFailed,
                            EditExportResult.Failure.Reason.Unknown,
                            -> R.string.editor_export_failed
                        },
                        result.message,
                    )
                }
            }
        }
    }



    // --- the screen ------------------------------------------------------------

    // No explicit selection means the whole track: the action row (including
    // fade in / fade out) stays usable without having to tap the waveform first.
    // The waveform highlight stays with the explicit selection so an untouched
    // recording is not tinted from end to end.
    val picked = pickedSegment ?: if (activeTotalMs > 0L) EditSegment(0L, activeTotalMs) else null
    val pickedHasAudio = picked != null && EditTrack.totalMs(
        EditTrack.keepOnly(clips, picked.startMs, picked.endMs),
    ) > 0L
    /** The fade on the two ends of the picked stretch, for button captions. */
    val pickedFade = remember(clips, picked) {
        val segment = picked ?: return@remember FadeSpec.NONE
        val overlapped = EditTrack.keepOnly(clips, segment.startMs, segment.endMs)
        FadeSpec(
            fadeInMs = overlapped.firstOrNull()?.fade?.fadeInMs ?: 0L,
            fadeOutMs = overlapped.lastOrNull()?.fade?.fadeOutMs ?: 0L,
        )
    }

    /** Where each clip's fade sits on the track timeline, for the waveform overlay. */
    val trackFades = remember(clips) {
        var cursor = 0L
        clips.mapNotNull { clip ->
            val start = cursor
            val end = start + clip.durationMs
            cursor = end
            if (clip.fade.active) Triple(start, end, clip.fade) else null
        }
    }

    /** Where each clip's gain sits on the track timeline, for the waveform overlay. */
    val trackGainBands = remember(activeClips, gainUnit) {
        var cursor = 0L
        activeClips.mapNotNull { clip ->
            val start = cursor
            val end = start + clip.durationMs
            cursor = end
            if (clip.gainPermille == GainSpec.UNITY_PERMILLE) null
            else GainBand(start, end, clip.gainPermille, formatGainCaption(clip.gainPermille, gainUnit))
        }
    }
    val pickedGainCaption = remember(clips, picked, gainUnit) {
        val segment = picked ?: return@remember null
        val values = EditTrack.gainsInRange(clips, segment.startMs, segment.endMs)
        val representative = values.firstOrNull { it != GainSpec.UNITY_PERMILLE }
            ?: GainSpec.UNITY_PERMILLE
        if (representative == GainSpec.UNITY_PERMILLE) null
        else formatGainCaption(representative, gainUnit)
    }

    /** Every seam the picked cut point closes: a cut point may hide several seams. */
    val cutSeams = remember(clips, pickedCutMs) {
        val at = pickedCutMs ?: return@remember emptyList<Int>()
        var cursor = 0L
        clips.indices.drop(1).filter { index ->
            cursor += clips[index - 1].durationMs
            cursor == at
        }
    }
    /** A cut point the user wants gone: every seam under it is removed. */
    val cutRemovable = cutSeams.isNotEmpty()

    Scaffold(
        topBar = {
            TopAppBar(
                title = {
                    Text(
                        text = if (playerMode) {
                            recordings.firstOrNull()?.let { recordingTitle(it) }
                                ?: stringResource(R.string.editor_title)
                        } else if (runs.size > 1) {
                            stringResource(R.string.editor_title_merged, runs.size)
                        } else {
                            stringResource(R.string.editor_title)
                        },
                        fontWeight = FontWeight.Bold,
                    )
                },
                colors = androidx.compose.material3.TopAppBarDefaults.topAppBarColors(
                    containerColor = MaterialTheme.colorScheme.surface,
                    titleContentColor = MaterialTheme.colorScheme.onSurface,
                ),
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.Filled.ArrowBack, contentDescription = null)
                    }
                },
                actions = {
                    if (playerMode) {
                        TextActionButton(
                            text = stringResource(R.string.library_edit),
                            onClick = onEdit,
                        )
                    } else {
                        // Which recording goes first is a decision only the user
                        // can make, and it has to be visible without scrolling
                        // anything (「怎么决定先后顺序呢，你也没做」 → 「没看到」,
                        // 2026-10-23). It is shown even while there is only one
                        // recording: a button that appears only in the state the
                        // user is not in is a button that does not exist.
                        // Undo sits in the top bar next to the other
                        // session-wide actions, not among the tools above the
                        // transport: it acts on whatever the last edit was, and
                        // the bar is the one place that never scrolls away.
                        TextActionButton(
                            text = stringResource(R.string.editor_undo),
                            enabled = history.canUndo && !exporting,
                            onClick = { undoLastEdit() },
                        )
                        TextActionButton(
                            text = stringResource(R.string.editor_order),
                            onClick = { showOrder = true },
                        )
                        TextActionButton(
                            text = stringResource(R.string.editor_export),
                            enabled = !exporting && clips.isNotEmpty() && totalMs > 0L,
                            onClick = { showExportDialog = true },
                        )
                    }
                },
            )
        },
    ) { padding ->
        Column(
            modifier = Modifier
                .padding(padding)
                .fillMaxSize(),
        ) {
            if (clips.isEmpty()) {
                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    Text(stringResource(R.string.editor_empty))
                }
                return@Scaffold
            }

            // The merge strip: the only list in the editor, and it names the
            // recordings being laid end to end — never the cut points, which are
            // already drawn on the waveform and are not something to reorder.
            if (runs.size > 1 && !playerMode) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState())
                        .padding(horizontal = 8.dp, vertical = 4.dp),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    runs.forEachIndexed { index, run ->
                        val name = waveforms[run.file.path]?.displayName ?: run.file.name
                        AssistChip(
                            onClick = {
                                // Tapping a stretch on the strip jumps the
                                // playhead to where it starts.
                                seekTo(run.startMs)
                            },
                            label = {
                                Text(
                                    "${index + 1} ${name.take(8)} · ${formatDuration(run.durationMs)}",
                                    style = MaterialTheme.typography.labelSmall,
                                )
                            },
                        )
                    }
                }
            }

            // The timeline takes whatever height is left. This is the thing the
            // user works on, so it gets the space, not the toolbar — and **all**
            // of it is touchable, not only the band the picture occupies.
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f),
                contentAlignment = Alignment.Center,
            ) {
                val peaks = displayPeaks
                if (peaks == null) {
                    WaveformPlaceholder(
                        loading = waveforms.values.any { it.loading },
                        progress = decodeProgress.values.firstOrNull() ?: 0,
                        error = waveforms.values.firstOrNull { it.error != null }?.error,
                    )
                } else {
                    WaveformView(
                        peaks = peaks,
                        spanMs = viewportSpanMs,
                        // The width is what decides how fine the waveform can
                        // be: at a fixed 100 buckets a second, the same 10 ms of
                        // audio is two pixels wide zoomed out and five zoomed in,
                        // which is why it stopped looking like sound (m00001).
                        onWidthPxChanged = { waveformWidthPx = it },
                        // A getter, not the value: this is what keeps the page
                        // from recomposing on every frame of playback.
                        playhead = { playheadMs },
                        markers = if (playerMode) emptyList() else cutPoints,
                        onTimelineDrag = { delta -> panBy(delta) },
                        onMarkerSelect = { ms ->
                            pickedCutMs = if (pickedCutMs == ms) null else ms
                            pickedSegment = null
                        },
                        onSegmentTap = { timeMs ->
                            // A tap picks the stretch under the finger. Even a
                            // tiny stretch is reachable: a cut point's 40 px hit
                            // radius wins before this callback, so what reaches
                            // here is genuinely inside a stretch.
                            val at = EditMarkers.segmentContaining(cutPoints, timeMs, totalMs)
                            pickedSegment = if (pickedSegment == at) null else at
                            pickedCutMs = null
                            // …and the tap is also "listen from here": the
                            // editor is the player now, so a tap on the audio is
                            // a seek, not just a selection (m00678).
                            seekTo(timeMs)
                        },
                        onViewportGesture = { zoom, pan ->
                            val next = EditFollow.zoomed(
                                cursor = EditCursor(playheadMs, viewportSpanMs),
                                totalMs = totalMs,
                                zoomFactor = zoom,
                                panFraction = pan,
                            )
                            viewportSpanMs = next.spanMs
                            playheadMs = next.playheadMs
                        },
                        onFling = { velocityMsPerSecond -> flingBy(velocityMsPerSecond) },
                        onDraggingChanged = { isDragging ->
                            dragging = isDragging
                            // The finger owns the moment while it is down; when
                            // it lifts, the sound has to catch up with what the
                            // screen shows, or the editor would be playing one
                            // moment and displaying another.
                            if (!isDragging && previewPlaying) {
                                previewPlayer.seekTo(playheadMs)
                            }
                        },
                        // Fills the whole area between the merge strip and the
                        // transport bar: that is the **touch area**, so a pinch or
                        // a drag works anywhere on the timeline and not only on
                        // the 264 dp strip the picture occupies (「我想用上下更大
                        // 的区域缩放」). The picture itself stays one band on the
                        // page, not the page: filling every pixel made the bars a
                        // wall (「波形不要整个界面都挤满了」, 2026-10-23).
                        modifier = Modifier.fillMaxSize(),
                        bandHeight = WAVEFORM_HEIGHT,
                        // Only an explicit pick tints the waveform; when no cut
                        // points exist there is nothing meaningful to highlight.
                        selectedRange = if (!playerMode) pickedSegment else null,
                        fades = if (playerMode) emptyList() else trackFades,
                        gainBands = if (playerMode) emptyList() else trackGainBands,
                        displayScale = displayScale,
                    )
                }

                // Everything below floats *over* the timeline instead of
                // taking height from it. A row that appears and disappears —
                // a notice, the actions for a picked stretch, the export bar —
                // used to shrink the timeline's `weight(1f)` box, and because
                // the waveform band is centred in that box, the picture jumped
                // up and down whenever a message showed up. The blank space
                // around the band is large; spending some of it on a floating
                // row costs nothing and leaves the picture exactly where it was.
                if (!playerMode) Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .fillMaxHeight(),
                    contentAlignment = Alignment.BottomCenter,
                ) {
                    Column(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalAlignment = Alignment.CenterHorizontally,
                    ) {
                        if (exporting) {
                            LinearProgressIndicator(
                                progress = { exportProgress / 100f },
                                modifier = Modifier.fillMaxWidth(),
                            )
                        }

                        notice?.let { message ->
                            Text(
                                text = message,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.secondary,
                                modifier = Modifier.padding(horizontal = 16.dp, vertical = 2.dp),
                            )
                        }

                        // What can be done to the picked stretch, floating at
                        // the bottom of the timeline: the thumb travels between
                        // it and the transport, and nothing moves under it.
                        if (pickedCutMs != null || picked != null) {
                            Box(Modifier.padding(horizontal = 16.dp)) {
                                if (pickedCutMs != null) {
                                    CutActionsRow(
                                        cutMs = pickedCutMs!!,
                                        joinable = cutRemovable,
                                        onDelete = {
                                            val at = pickedCutMs
                                            pickedCutMs = null
                                            if (at == null) return@CutActionsRow
                                            var updated = clips
                                            // Several seams can land on the same
                                            // marker after a stretch was deleted:
                                            // remove them all, or the marker draws
                                            // once but always refuses to go away.
                                            while (true) {
                                                val next = EditTrack.removeCutAt(updated, at)
                                                if (next === updated || next == updated) break
                                                updated = next
                                            }
                                            afterEdit(updated)
                                            notice = resources.getString(R.string.editor_marker_deleted)
                                        },
                                    )
                                } else {
                                    val segment = picked ?: return@Box
                                    SegmentActionsRow(
                                        segment = segment,
                                        enabled = pickedHasAudio,
                                        repeatEnabled = true,
                                        implicitAll = pickedSegment == null,
                                        onDelete = { pendingEdit = PendingEdit.DeleteSegment(segment) },
                                        onKeepOnly = { pendingEdit = PendingEdit.KeepOnly(segment) },
                                        onRepeat = { pendingEdit = PendingEdit.Repeat(segment) },
                                        onFadeIn = { fadePickerFor = segment to true },
                                        onFadeOut = { fadePickerFor = segment to false },
                                        onGain = { openGainDialog(segment, pickedSegment == null) },
                                        fadeInCaption = if (pickedFade.fadeInMs > 0L)
                                            "${stringResource(R.string.editor_fade_in)} ${pickedFade.fadeInMs / 1000f}s" else null,
                                        fadeOutCaption = if (pickedFade.fadeOutMs > 0L)
                                            "${stringResource(R.string.editor_fade_out)} ${pickedFade.fadeOutMs / 1000f}s" else null,
                                        gainCaption = pickedGainCaption,
                                    )
                                }
                            }
                        }

                        Spacer(Modifier.height(8.dp))
                    }
                }
            }

            // The things a thumb does mid-edit, in one labeled row just above
            // the transport. These were a music note in the toolbar and a bare
            // plus floating next to the clock; neither looked like something to
            // press, and neither was where the thumb already is (m00376).
            if (!playerMode) Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                TextActionButton(
                    text = stringResource(R.string.editor_marker_add),
                    onClick = { addCut() },
                )
                TextActionButton(
                    text = stringResource(R.string.editor_select_at_playhead),
                    enabled = totalMs > 0L,
                    onClick = {
                        val at = EditMarkers.segmentContaining(cutPoints, playheadMs, totalMs)
                        pickedSegment = at
                        pickedCutMs = null
                        notice = resources.getString(
                            R.string.editor_segment_picked,
                            formatDuration(at.startMs),
                            formatDuration(at.endMs),
                            formatDuration(at.durationMs),
                        )
                    },
                )
                TextActionButton(
                    text = stringResource(R.string.editor_insert_audio),
                    onClick = {
                        insertCandidates = null
                        scope.launch {
                            insertCandidates = withContext(Dispatchers.IO) {
                                runCatching { loadLibrary() }.getOrDefault(emptyList())
                            }
                        }
                    },
                )
            }

            // The transport: what a thumb reaches first.
            Surface(tonalElevation = 3.dp) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 12.dp, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        formatDuration(playheadSecond),
                        style = MaterialTheme.typography.labelLarge,
                        fontWeight = FontWeight.Medium,
                        modifier = Modifier.width(56.dp),
                    )
                    Spacer(Modifier.weight(1f))
                    FilledIconButton(
                        onClick = { togglePlay() },
                        modifier = Modifier.size(56.dp),
                    ) {
                        Icon(
                            imageVector = if (previewPlaying) {
                                Icons.Filled.Pause
                            } else {
                                Icons.Filled.PlayArrow
                            },
                            contentDescription = stringResource(R.string.editor_preview),
                            modifier = Modifier.size(30.dp),
                        )
                    }
                    Spacer(Modifier.weight(1f))
                    Text(
                        formatDuration(totalMs),
                        style = MaterialTheme.typography.labelLarge,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.width(56.dp),
                        textAlign = androidx.compose.ui.text.style.TextAlign.End,
                    )
                }
            }
        }
    }

    // --- dialogs ---------------------------------------------------------------

    if (showExportDialog) {
        AlertDialog(
            onDismissRequest = { showExportDialog = false },
            title = { Text(stringResource(R.string.editor_export_title)) },
            text = {
                Column {
                    Text(stringResource(R.string.editor_export_body_new))
                    Spacer(Modifier.height(12.dp))
                    // Overwriting is only offered when there is exactly one
                    // recording behind the track. With several, "the original"
                    // is ambiguous: picking one of them silently replaced a
                    // source of its own merge.
                    val single = clips.map { it.file }.distinct().singleOrNull()
                    if (single != null) {
                        Text(
                            stringResource(
                                R.string.editor_export_body_overwrite,
                                waveforms[single.path]?.displayName ?: single.name,
                            ),
                        )
                    }
                }
            },
            confirmButton = {
                TonalActionButton(
                    text = stringResource(R.string.editor_export_save_as),
                    onClick = {
                        showExportDialog = false
                        startExport(null)
                    },
                )
            },
            dismissButton = {
                val single = clips.map { it.file }.distinct().singleOrNull()
                OutlinedActionButton(
                    text = stringResource(R.string.editor_export_overwrite),
                    enabled = single != null,
                    onClick = {
                        showExportDialog = false
                        if (single == null) return@OutlinedActionButton
                        pendingEdit = PendingEdit.Overwrite(
                            waveforms[single.path]?.displayName ?: single.name,
                            single,
                        )
                    },
                )
            },
        )
    }

    // Volume gain: one stored amplitude ratio, shown in the unit chosen in settings.
    gainDialogFor?.let { segment ->
        val isDb = gainUnit == UiPreferences.GainUnit.Decibels
        val values = EditTrack.gainsInRange(clips, segment.startMs, segment.endMs)
        val mixedGain = values.size > 1
        val unity = GainSpec.UNITY_PERMILLE
        val sliderValue = if (isDb) GainSpec.dbForPermille(gainDraftPermille)
        else GainSpec.multiplierForPermille(gainDraftPermille)
        val presets = if (isDb) {
            listOf(-12, -6, -3, 0, 3, 6, 12).map { GainSpec.permilleForDb(it.toFloat()) }
        } else {
            listOf(250, 500, 1000, 1500, 2000, 3000, 4000)
        }
        AlertDialog(
            onDismissRequest = { cancelGainDialog() },
            title = { Text(stringResource(R.string.editor_gain_title)) },
            text = {
                Column {
                    Text(
                        text = if (segment.startMs == 0L && segment.endMs >= totalMs) {
                            stringResource(R.string.editor_gain_whole_track)
                        } else {
                            stringResource(
                                R.string.editor_segment_picked,
                                formatDuration(segment.startMs),
                                formatDuration(segment.endMs),
                                formatDuration(segment.durationMs),
                            )
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    if (mixedGain) {
                        Spacer(Modifier.height(4.dp))
                        Text(
                            text = stringResource(R.string.editor_gain_mixed_hint),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    Spacer(Modifier.height(12.dp))
                    Text(
                        text = if (gainDraftPermille == unity) {
                            stringResource(
                                if (isDb) R.string.editor_gain_original
                                else R.string.editor_gain_original_mult,
                            )
                        } else {
                            formatGain(gainDraftPermille, gainUnit)
                        },
                        style = MaterialTheme.typography.headlineSmall,
                        fontWeight = FontWeight.Bold,
                        modifier = Modifier.fillMaxWidth(),
                        textAlign = TextAlign.Center,
                    )
                    Spacer(Modifier.height(10.dp))
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        val canDown = if (isDb) GainSpec.canStepDb(gainDraftPermille, false)
                        else GainSpec.canStepMultiplier(gainDraftPermille, false)
                        val canUp = if (isDb) GainSpec.canStepDb(gainDraftPermille, true)
                        else GainSpec.canStepMultiplier(gainDraftPermille, true)
                        TextButton(
                            enabled = canDown,
                            onClick = {
                                gainDraftPermille = if (isDb) {
                                    GainSpec.stepDb(gainDraftPermille, false)
                                } else {
                                    GainSpec.stepMultiplier(gainDraftPermille, false)
                                }
                            },
                            modifier = Modifier.widthIn(min = 40.dp),
                        ) { Text("−") }
                        Slider(
                            value = sliderValue,
                            onValueChange = { next ->
                                gainDraftPermille = if (isDb) {
                                    GainSpec.permilleForDbStepped(next)
                                } else {
                                    GainSpec.permilleForMultiplierStepped(next)
                                }
                            },
                            valueRange = if (isDb) GainSpec.MIN_DB..GainSpec.MAX_DB
                            else GainSpec.MULT_MIN..GainSpec.MULT_MAX,
                            steps = if (isDb) 240 else 375,
                            modifier = Modifier.weight(1f),
                        )
                        TextButton(
                            enabled = canUp,
                            onClick = {
                                gainDraftPermille = if (isDb) {
                                    GainSpec.stepDb(gainDraftPermille, true)
                                } else {
                                    GainSpec.stepMultiplier(gainDraftPermille, true)
                                }
                            },
                            modifier = Modifier.widthIn(min = 40.dp),
                        ) { Text("+") }
                    }
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Text(
                            text = if (isDb) "-12 dB" else "0.25×",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        Text(
                            text = if (isDb) "0 dB" else "1.00×",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        Text(
                            text = if (isDb) "+12 dB" else "4.00×",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    Spacer(Modifier.height(10.dp))
                    Text(
                        text = stringResource(R.string.editor_gain_presets),
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Spacer(Modifier.height(6.dp))
                    androidx.compose.foundation.layout.FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        presets.forEach { preset ->
                            ChoicePill(
                                text = formatGain(preset, gainUnit),
                                selected = gainDraftPermille == preset,
                                onClick = { gainDraftPermille = preset },
                            )
                        }
                    }
                    Spacer(Modifier.height(8.dp))
                    TextButton(onClick = { gainDraftPermille = unity }) {
                        Text(stringResource(R.string.editor_gain_reset))
                    }
                    if (gainDraftPermille > 1995) {
                        Spacer(Modifier.height(4.dp))
                        Text(
                            text = stringResource(R.string.editor_gain_clipping_hint),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.error,
                        )
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { applyGain(segment, gainDraftPermille) }) {
                    Text(stringResource(R.string.editor_gain_apply))
                }
            },
            dismissButton = {
                TextButton(onClick = { cancelGainDialog() }) {
                    Text(stringResource(android.R.string.cancel))
                }
            },
        )
    }

    // Fade duration picker: presets cover the common cases in one tap; a custom
    // field covers the rest. A zero duration removes the fade from that end.
    fadePickerFor?.let { pair ->
        val (segment, isIn) = pair
        // What this end may actually take, not the length of the stretch: the
        // other end of the same clip may already hold a fade, and the two may
        // not overlap. Offering the stretch's own length there promised a
        // fade-out of the whole clip and then delivered zero, silently.
        val maxMs = EditTrack.fadeRoomMs(clips, segment.startMs, segment.endMs, isIn)
        val presets = listOf(200L, 500L, 1_000L, 2_000L)
        AlertDialog(
            onDismissRequest = { fadePickerFor = null },
            title = { Text(stringResource(
                if (isIn) R.string.editor_fade_in_title else R.string.editor_fade_out_title,
            )) },
            text = {
                Column {
                    Text(stringResource(
                        if (isIn) R.string.editor_fade_pick_body_in else R.string.editor_fade_pick_body_out,
                    ))
                    // No room left means the other end already fills the clip.
                    // The durations would all land on zero, which reads as
                    // "removed" rather than "cannot": say so and keep only the
                    // ways out.
                    if (maxMs <= 0L) {
                        Spacer(Modifier.height(12.dp))
                        Text(stringResource(R.string.editor_fade_no_room))
                    }
                    Spacer(Modifier.height(12.dp))
                    // Presets in one row of compact text buttons: a vertical
                    // stack of full-width buttons made the dialog very tall.
                    if (maxMs > 0L) Row(horizontalArrangement = Arrangement.spacedBy(2.dp)) {
                        // Every preset stays visible: a value longer than this
                        // stretch simply becomes the whole stretch, which is what
                        // the user meant and what they cannot compute by hand.
                        presets.forEach { ms ->
                            TextButton(onClick = {
                                fadePickerFor = null
                                applyFade(segment, isIn, ms.coerceAtMost(maxMs))
                            }) { Text("${ms / 1000f}s") }
                        }
                    }
                    // The room this end actually has, in one tap. Choosing "whole"
                    // used to be impossible without knowing the exact duration:
                    // the presets hid anything longer and the custom field
                    // refused it.
                    if (maxMs > 0L) {
                        TextButton(
                            onClick = {
                                fadePickerFor = null
                                applyFade(segment, isIn, maxMs)
                            },
                        ) {
                            Text(
                                stringResource(
                                    R.string.editor_fade_whole,
                                    formatDuration(maxMs),
                                ),
                            )
                        }
                        OutlinedTextField(
                            value = fadeCustomText,
                            onValueChange = { fadeCustomText = it },
                            label = { Text(stringResource(R.string.editor_fade_custom)) },
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth(),
                        )
                        val custom = fadeCustomText.toFloatOrNull()
                        TextButton(
                            // Only "no number yet" disables this. A number that is
                            // too long means "all the room there is", so it is
                            // clamped on the way in rather than refused at the
                            // button.
                            enabled = custom != null && custom > 0f,
                            onClick = {
                                if (custom == null) return@TextButton
                                fadePickerFor = null
                                fadeCustomText = ""
                                applyFade(
                                    segment,
                                    isIn,
                                    (custom * 1000L).toLong().coerceIn(0L, maxMs),
                                )
                            },
                        ) { Text(stringResource(android.R.string.ok)) }
                    }
                    TextButton(onClick = {
                        fadePickerFor = null
                        fadeCustomText = ""
                        applyFade(segment, isIn, 0L)
                    }) {
                        Text(stringResource(
                            if (isIn) R.string.editor_fade_clear_in else R.string.editor_fade_clear_out,
                        ))
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { fadePickerFor = null }) {
                    Text(stringResource(android.R.string.cancel))
                }
            },
        )
    }

    pendingEdit?.let { edit ->
        val (title, body) = when (edit) {
            is PendingEdit.DeleteSegment -> R.string.editor_delete_confirm_title to
                resources.getString(
                    R.string.editor_delete_confirm_body,
                    formatDuration(edit.segment.startMs),
                    formatDuration(edit.segment.endMs),
                    formatDuration(edit.segment.durationMs),
                )

            is PendingEdit.KeepOnly -> R.string.editor_keep_only_confirm_title to
                resources.getString(
                    R.string.editor_keep_only_confirm_body,
                    formatDuration(edit.segment.startMs),
                    formatDuration(edit.segment.endMs),
                    formatDuration(edit.segment.durationMs),
                )

            is PendingEdit.Repeat -> R.string.editor_repeat_confirm_title to
                resources.getString(
                    R.string.editor_repeat_confirm_body,
                    formatDuration(edit.segment.startMs),
                    formatDuration(edit.segment.endMs),
                    formatDuration(edit.segment.durationMs),
                )

            is PendingEdit.Overwrite -> R.string.editor_overwrite_confirm_title to
                resources.getString(R.string.editor_overwrite_confirm_body, edit.name)
        }
        AlertDialog(
            onDismissRequest = { pendingEdit = null },
            title = { Text(stringResource(title)) },
            text = { Text(body) },
            dismissButton = {
                TextButton(onClick = { pendingEdit = null }) {
                    Text(stringResource(android.R.string.cancel))
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    val confirmed = edit
                    pendingEdit = null
                    when (confirmed) {
                        is PendingEdit.DeleteSegment -> {
                            afterEdit(
                                EditTrack.removeRange(
                                    clips,
                                    confirmed.segment.startMs,
                                    confirmed.segment.endMs,
                                ),
                            )
                            notice = resources.getString(R.string.editor_segment_deleted)
                        }

                        is PendingEdit.KeepOnly -> {
                            afterEdit(
                                EditTrack.keepOnly(
                                    clips,
                                    confirmed.segment.startMs,
                                    confirmed.segment.endMs,
                                ),
                            )
                            notice = resources.getString(R.string.editor_segment_kept)
                        }

                        is PendingEdit.Repeat -> {
                            afterEdit(
                                EditTrack.duplicateRange(
                                    clips,
                                    confirmed.segment.startMs,
                                    confirmed.segment.endMs,
                                ),
                            )
                        }


                        is PendingEdit.Overwrite -> startExport(confirmed.file)
                    }
                }) {
                    Text(
                        stringResource(
                            when (edit) {
                                is PendingEdit.DeleteSegment -> R.string.editor_segment_delete
                                is PendingEdit.KeepOnly -> R.string.editor_segment_keep
                                is PendingEdit.Repeat -> R.string.editor_segment_repeat
                                is PendingEdit.Overwrite -> R.string.editor_export_overwrite
                            },
                        ),
                    )
                }
            },
        )
    }

    insertCandidates?.let { candidates ->
        val reference = clips.firstOrNull()?.file
        // Probing reads the container through MediaExtractor: that is disk I/O and
        // must not run inside composition, where it would block every frame the
        // dialog is open. The map is filled off the main thread for the whole
        // candidate list at once, and composition only reads it.
        val formats = remember(reference, candidates) {
            androidx.compose.runtime.mutableStateMapOf<String, AudioFormatSpec>()
        }
        LaunchedEffect(reference, candidates) {
            val files = withContext(Dispatchers.IO) {
                (listOfNotNull(reference) + candidates.map { it.file })
                    .distinct()
                    .mapNotNull { file -> AudioFormatProbe.probe(file)?.let { file.path to it } }
            }
            formats.clear()
            formats.putAll(files)
        }
        val referenceFormat = reference?.let { formats[it.path] }
        AlertDialog(
            onDismissRequest = { insertCandidates = null },
            title = { Text(stringResource(R.string.editor_insert_audio)) },
            text = {
                if (candidates.isEmpty()) {
                    Text(stringResource(R.string.editor_insert_none))
                } else {
                    Column(Modifier.verticalScroll(rememberScrollState())) {
                        candidates.forEach { candidate ->
                            val format = formats[candidate.file.path]
                            val problem = if (referenceFormat != null && format != null) {
                                EditFormats.mismatch(referenceFormat, format)
                            } else {
                                null
                            }
                            val compatible = referenceFormat != null &&
                                format != null && problem == null
                            val mismatchNotice = resources.getString(
                                R.string.editor_format_mismatch,
                                candidate.displayName,
                                describeMismatch(problem),
                            )
                            TextButton(
                                onClick = {
                                    insertCandidates = null
                                    if (!compatible) {
                                        notice = mismatchNotice
                                        return@TextButton
                                    }
                                    scope.launch { ensureWaveform(candidate) }
                                    afterEdit(
                                        EditTrack.insertAt(
                                            clips = clips,
                                            outputMs = playheadMs,
                                            added = listOf(
                                                EditClip(
                                                    file = candidate.file,
                                                    startMs = 0L,
                                                    endMs = candidate.durationMs,
                                                ),
                                            ),
                                        ),
                                    )
                                },
                            ) {
                                Text(
                                    stringResource(
                                        R.string.editor_insert_entry,
                                        candidate.displayName,
                                        formatDuration(candidate.durationMs),
                                    ),
                                )
                            }
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { insertCandidates = null }) {
                    Text(stringResource(android.R.string.cancel))
                }
            },
        )
    }

    if (showOrder) {
        AlertDialog(
            onDismissRequest = { showOrder = false },
            title = { Text(stringResource(R.string.editor_merge_order)) },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    if (runs.size < 2) {
                        // Nothing to order yet, and saying so is the honest
                        // answer: 「只有一条」 is not a missing feature, it is the
                        // state the user is in. The button that changes that
                        // state is offered right here.
                        Text(
                            stringResource(R.string.editor_order_single),
                            style = MaterialTheme.typography.bodyMedium,
                        )
                        TextButton(
                            onClick = {
                                showOrder = false
                                scope.launch {
                            insertCandidates = withContext(Dispatchers.IO) {
                                runCatching { loadLibrary() }.getOrDefault(emptyList())
                            }
                        }
                            },
                        ) {
                            Text(stringResource(R.string.editor_insert_audio))
                        }
                    }
                    // Two stretches of one recording read the same, so when a
                    // recording is in the track twice the row says which part of
                    // it the stretch is (m00001).
                    val repeated = runs.groupBy { it.file }.any { (_, group) -> group.size > 1 }
                    runs.forEachIndexed { index, run ->
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(
                                text = buildString {
                                    append("${index + 1}. ")
                                    append(waveforms[run.file.path]?.displayName ?: run.file.name)
                                    append("  ${formatDuration(run.durationMs)}")
                                    if (repeated) {
                                        append("  ")
                                        append(
                                            resources.getString(
                                                R.string.editor_order_source_from,
                                                formatDuration(run.sourceStartMs),
                                            ),
                                        )
                                    }
                                },
                                style = MaterialTheme.typography.bodyMedium,
                                modifier = Modifier.weight(1f),
                            )
                            TextButton(
                                enabled = index > 0,
                                onClick = {
                                    afterEdit(EditTrack.moveRun(clips, index, index - 1))
                                },
                            ) {
                                Text(stringResource(R.string.editor_order_earlier))
                            }
                            TextButton(
                                enabled = index < runs.lastIndex,
                                onClick = {
                                    afterEdit(EditTrack.moveRun(clips, index, index + 1))
                                },
                            ) {
                                Text(stringResource(R.string.editor_order_later))
                            }
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { showOrder = false }) {
                    Text(stringResource(android.R.string.ok))
                }
            },
        )
    }

    mismatch?.let { message ->
        AlertDialog(
            onDismissRequest = { mismatch = null },
            title = { Text(stringResource(R.string.editor_insert_audio)) },
            text = { Text(message) },
            confirmButton = {
                TextButton(onClick = { mismatch = null }) {
                    Text(stringResource(android.R.string.ok))
                }
            },
        )
    }
}

/**
 * Which stretch of each recording the track plays during a window of the track.
 *
 * The window is stated in track time, but a detail decode works one recording at
 * a time: a window that crosses a join has to be cut into the part of each
 * recording it covers. A recording that is in the track twice contributes both
 * of its stretches, and they are merged into one range because a single decode
 * of that file covers whatever the window reads from it.
 */
private fun sourceRanges(
    clips: List<EditClip>,
    fromMs: Long,
    toMs: Long,
): Map<File, LongRange> {
    val ranges = linkedMapOf<File, LongRange>()
    for ((index, clip) in clips.withIndex()) {
        val outputStart = EditTrack.outputStartOf(clips, index)
        val outputEnd = outputStart + clip.durationMs
        val overlapStart = maxOf(outputStart, fromMs)
        val overlapEnd = minOf(outputEnd, toMs)
        if (overlapEnd <= overlapStart) continue
        val sourceStart = clip.startMs + (overlapStart - outputStart)
        val sourceEnd = clip.startMs + (overlapEnd - outputStart) - 1
        val known = ranges[clip.file]
        ranges[clip.file] = if (known == null) {
            sourceStart..sourceEnd
        } else {
            minOf(known.first, sourceStart)..maxOf(known.last, sourceEnd)
        }
    }
    return ranges
}
/**
 * The concrete property that makes a merge impossible, in the user's language.
 *
 * The rule itself lives in `EditFormats` (pure, unit-tested, Android-free); this
 * only turns its answer into text, because a core module has no resources.
 */
@Composable
private fun describeMismatch(problem: EditFormats.Mismatch?): String = when (problem) {
    is EditFormats.Mismatch.Codec -> stringResource(
        R.string.editor_mismatch_codec,
        problem.base,
        problem.other,
    )

    is EditFormats.Mismatch.SampleRate -> stringResource(
        R.string.editor_mismatch_sample_rate,
        problem.base,
        problem.other,
    )

    is EditFormats.Mismatch.Channels -> stringResource(
        R.string.editor_mismatch_channels,
        problem.base,
        problem.other,
    )

    null -> ""
}

/** What the waveform area shows while there is nothing to draw yet. */
@Composable
private fun WaveformPlaceholder(loading: Boolean, progress: Int, error: String?) {
    Column(horizontalAlignment = Alignment.CenterHorizontally) {
        when {
            error != null -> Text(error)
            loading -> {
                CircularProgressIndicator(
                    progress = { progress / 100f },
                    modifier = Modifier.size(32.dp),
                )
                Spacer(Modifier.height(8.dp))
                Text(stringResource(R.string.editor_waveform_loading, progress))
            }

            else -> Text(stringResource(R.string.editor_waveform_failed))
        }
    }
}

/**
 * How close to the end of the track counts as "the end", in ms.
 *
 * The player reports a position that lands on the frame it reached, not on the
 * millisecond asked for, so playback has to be allowed to finish a frame short.
 */
private const val END_TOLERANCE_MS = 60L

/**
 * How close the player's position must be to the moment play was pressed before
 * the editor starts following it, in ms.
 *
 * A seek lands on the frame it lands on, and a player that has not been seeked
 * yet reports zero — so the comparison needs enough slack to accept the landing
 * and nowhere near enough to accept the zero it is meant to reject.
 */
private const val START_TOLERANCE_MS = 250L

/**
 * How long the preview may stay silent before the screen says so, in ms.
 *
 * Long enough for a long recording to prepare — buffering a 30-minute file takes
 * a noticeable moment — and far short of the "I pressed play and nothing
 * happened" the user had to report from memory.
 */
private const val PREVIEW_STALL_MS = 8_000L

/**
 * The height of the waveform band.
 *
 * One band on the page, not the page: the waveform used to be given every pixel
 * of height the controls left over, which made it a wall of bars that pushed
 * everything else to the bottom (「波形不要整个界面都挤满了」, 2026-10-23).
 * Tall enough to read the shape of a syllable (「波形可以再上下宽度长一点」,
 * 2026-10-23) and short enough to leave the page looking like a page.
 */
private val WAVEFORM_HEIGHT = 320.dp

/**
 * What can be done to the cut point the user picked.
 *
 * A composable of its own because it floats inside the timeline now, and the
 * timeline's overlay column has to be able to call it without dragging the whole
 * branch into that lambda.
 *
 * A cut that cannot be removed says so instead of the button announcing a
 * deletion that never happened: "切点删除失败" was the screen lying about work it
 * had not done (m00376).
 */
@Composable
private fun CutActionsRow(
    cutMs: Long,
    joinable: Boolean,
    onDelete: () -> Unit,
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = if (joinable) {
                stringResource(R.string.editor_marker_picked, formatDuration(cutMs))
            } else {
                stringResource(R.string.editor_marker_not_joinable)
            },
            style = MaterialTheme.typography.bodySmall,
            modifier = Modifier.weight(1f),
        )
        TextButton(enabled = joinable, onClick = onDelete) {
            Text(stringResource(R.string.editor_marker_delete, formatDuration(cutMs)))
        }
    }
}
