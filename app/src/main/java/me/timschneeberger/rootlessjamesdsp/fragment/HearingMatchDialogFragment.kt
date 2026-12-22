package me.timschneeberger.rootlessjamesdsp.fragment

import android.app.Dialog
import android.content.Context
import android.content.DialogInterface
import android.content.Intent
import android.graphics.Typeface
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.view.Gravity
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import androidx.core.os.bundleOf
import androidx.fragment.app.DialogFragment
import com.google.android.material.button.MaterialButton
import com.google.android.material.color.MaterialColors
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import kotlin.math.roundToInt
import me.timschneeberger.rootlessjamesdsp.R
import me.timschneeberger.rootlessjamesdsp.utils.Constants
import me.timschneeberger.rootlessjamesdsp.utils.CustomFontManager
import me.timschneeberger.rootlessjamesdsp.utils.extensions.ContextExtensions.dpToPx
import me.timschneeberger.rootlessjamesdsp.utils.extensions.ContextExtensions.sendLocalBroadcast
import me.timschneeberger.rootlessjamesdsp.utils.extensions.ContextExtensions.toast
import me.timschneeberger.rootlessjamesdsp.utils.preferences.Preferences
import org.koin.android.ext.android.inject
import timber.log.Timber
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sin

/**
 * Calm, 2-minute interactive L/R listening comfort match.
 *
 * Synthesizes smooth, pulsing, 100%-panned pure sine tones (20 ms raised-cosine
 * fade-in/out) starting ultra-quiet (-72 dBFS) and strictly capped at -18 dBFS.
 * Computes relative per-ear offsets (clamped 0..+8 dB) for the 5-band native
 * Vicanek Hearing Match filter bank without touching the user's own PEQ bands.
 */
class HearingMatchDialogFragment : DialogFragment() {
    private val prefsApp: Preferences.App by inject()
    private var step = -1 // -1 = intro, 0..9 = 5 L + 5 R tones, 10 = summary
    private val thresholdsDb = arrayOfNulls<Float>(TOTAL_STEPS)
    private var currentDb = MIN_DB

    private lateinit var contentContainer: LinearLayout
    private var toneThread: Thread? = null
    @Volatile
    private var toneRunningToken: AtomicBoolean? = null
    @Volatile
    private var activeTrack: AudioTrack? = null
    private var hasPaused = false
    @Volatile
    private var activeFreqHz = BAND_FREQS_HZ[0]
    @Volatile
    private var activeIsRightEar = false
    @Volatile
    private var activeTargetAmp = dbToAmp(MIN_DB)

    override fun onCreateDialog(savedInstanceState: Bundle?): Dialog {
        if (savedInstanceState != null) {
            step = savedInstanceState.getInt(STATE_STEP, -1).coerceIn(-1, TOTAL_STEPS)
            currentDb = savedInstanceState.getFloat(STATE_CURRENT_DB, MIN_DB).coerceIn(MIN_DB, MAX_DB)
            val vals = savedInstanceState.getFloatArray(STATE_THRESHOLDS_VAL)
            val set = savedInstanceState.getBooleanArray(STATE_THRESHOLDS_SET)
            if (vals != null && set != null && vals.size == TOTAL_STEPS && set.size == TOTAL_STEPS) {
                for (i in 0 until TOTAL_STEPS) {
                    thresholdsDb[i] = if (set[i]) vals[i].coerceIn(MIN_DB, MAX_DB) else null
                }
            }
        }
        val ctx = requireContext()
        contentContainer = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(18.dpToPx, 8.dpToPx, 18.dpToPx, 8.dpToPx)
        }
        val scroll = ScrollView(ctx).apply {
            isVerticalScrollBarEnabled = false
            overScrollMode = android.view.View.OVER_SCROLL_IF_CONTENT_SCROLLS
            addView(contentContainer)
        }
        renderStep()

        return MaterialAlertDialogBuilder(ctx)
            .setTitle(R.string.hearing_match_dialog_title)
            .setView(scroll)
            .setNegativeButton(android.R.string.cancel) { _, _ -> stopToneEngine() }
            .create()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putInt(STATE_STEP, step)
        outState.putFloat(STATE_CURRENT_DB, currentDb)
        outState.putFloatArray(STATE_THRESHOLDS_VAL, FloatArray(TOTAL_STEPS) { thresholdsDb[it] ?: 0f })
        outState.putBooleanArray(STATE_THRESHOLDS_SET, BooleanArray(TOTAL_STEPS) { thresholdsDb[it] != null })
    }

    override fun onStart() {
        super.onStart()
        dialog?.let { CustomFontManager.applyToDialog(it, prefsApp) }
    }

    override fun onResume() {
        super.onResume()
        if (hasPaused) {
            hasPaused = false
            if (step < 0 && ::contentContainer.isInitialized) {
                renderStep()
            }
        }
    }

    override fun onPause() {
        hasPaused = true
        stopToneEngine()
        super.onPause()
    }

    override fun onDismiss(dialog: DialogInterface) {
        stopToneEngine()
        super.onDismiss(dialog)
    }

    override fun onDestroyView() {
        stopToneEngine()
        super.onDestroyView()
    }

    private fun renderStep() {
        val ctx = context ?: return
        contentContainer.removeAllViews()

        when {
            step < 0 -> renderIntro(ctx)
            step < TOTAL_STEPS -> renderToneStep(ctx)
            else -> renderSummary(ctx)
        }
        CustomFontManager.getTypeface(ctx, prefsApp)?.let { tf ->
            CustomFontManager.applyToViewTree(contentContainer, tf)
        }
    }

    private fun renderIntro(ctx: Context) {
        stopToneEngine()
        val body = TextView(ctx).apply {
            text = getString(R.string.hearing_match_intro_body)
            textSize = 14f
            setLineSpacing(2f, 1.15f)
            setPadding(0, 0, 0, 12.dpToPx)
        }
        contentContainer.addView(body)

        val audioManager = ctx.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
        if (audioManager != null) {
            val maxVol = audioManager.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
            val curVol = audioManager.getStreamVolume(AudioManager.STREAM_MUSIC)
            val pct = if (maxVol > 0) ((curVol * 100f) / maxVol).roundToInt().coerceIn(0, 100) else 0

            when {
                curVol == 0 -> {
                    val containerColor = MaterialColors.getColor(
                        ctx,
                        com.google.android.material.R.attr.colorSecondaryContainer,
                        android.graphics.Color.DKGRAY,
                    )
                    val onContainerColor = MaterialColors.getColor(
                        ctx,
                        com.google.android.material.R.attr.colorOnSecondaryContainer,
                        android.graphics.Color.WHITE,
                    )
                    val noteBox = LinearLayout(ctx).apply {
                        orientation = LinearLayout.VERTICAL
                        background = GradientDrawable().apply {
                            cornerRadius = 6.dpToPx.toFloat()
                            setColor(containerColor)
                        }
                        setPadding(12.dpToPx, 10.dpToPx, 12.dpToPx, 10.dpToPx)
                        layoutParams = LinearLayout.LayoutParams(
                            LinearLayout.LayoutParams.MATCH_PARENT,
                            LinearLayout.LayoutParams.WRAP_CONTENT,
                        ).apply { bottomMargin = 12.dpToPx }
                    }
                    noteBox.addView(TextView(ctx).apply {
                        text = getString(R.string.hearing_match_volume_muted)
                        textSize = 13f
                        setTextColor(onContainerColor)
                        setLineSpacing(1f, 1.12f)
                    })
                    contentContainer.addView(noteBox)
                }
                pct > 70 -> {
                    val errContainer = MaterialColors.getColor(
                        ctx,
                        com.google.android.material.R.attr.colorErrorContainer,
                        android.graphics.Color.RED,
                    )
                    val onErrContainer = MaterialColors.getColor(
                        ctx,
                        com.google.android.material.R.attr.colorOnErrorContainer,
                        android.graphics.Color.WHITE,
                    )
                    val warnBox = LinearLayout(ctx).apply {
                        orientation = LinearLayout.VERTICAL
                        background = GradientDrawable().apply {
                            cornerRadius = 6.dpToPx.toFloat()
                            setColor(errContainer)
                        }
                        setPadding(12.dpToPx, 10.dpToPx, 12.dpToPx, 10.dpToPx)
                        layoutParams = LinearLayout.LayoutParams(
                            LinearLayout.LayoutParams.MATCH_PARENT,
                            LinearLayout.LayoutParams.WRAP_CONTENT,
                        ).apply { bottomMargin = 12.dpToPx }
                    }
                    warnBox.addView(TextView(ctx).apply {
                        text = getString(R.string.hearing_match_volume_high, pct)
                        textSize = 13f
                        setTextColor(onErrContainer)
                        setLineSpacing(1f, 1.12f)
                        setPadding(0, 0, 0, 8.dpToPx)
                    })
                    warnBox.addView(
                        MaterialButton(
                            ctx,
                            null,
                            com.google.android.material.R.attr.materialButtonOutlinedStyle,
                        ).apply {
                            text = getString(R.string.hearing_match_volume_lower_50)
                            setTextColor(onErrContainer)
                            strokeColor = android.content.res.ColorStateList.valueOf(onErrContainer)
                            cornerRadius = 4.dpToPx
                            insetTop = 0
                            insetBottom = 0
                            minHeight = 36.dpToPx
                            layoutParams = LinearLayout.LayoutParams(
                                LinearLayout.LayoutParams.WRAP_CONTENT,
                                LinearLayout.LayoutParams.WRAP_CONTENT,
                            )
                            setOnClickListener {
                                val targetVol = (maxVol / 2).coerceAtLeast(1)
                                audioManager.setStreamVolume(AudioManager.STREAM_MUSIC, targetVol, 0)
                                renderStep()
                            }
                        }
                    )
                    contentContainer.addView(warnBox)
                }
            }
        }

        val startBtn = MaterialButton(ctx).apply {
            text = getString(R.string.hearing_match_start)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            )
            setOnClickListener {
                thresholdsDb.fill(null)
                step = 0
                currentDb = MIN_DB
                renderStep()
                startToneEngine()
            }
        }
        contentContainer.addView(startBtn)
    }

    private fun renderToneStep(ctx: Context) {
        val isRight = step >= BAND_FREQS_HZ.size
        val bandIdx = step % BAND_FREQS_HZ.size
        val earLabel = getString(if (isRight) R.string.hearing_match_ear_right else R.string.hearing_match_ear_left)
        val freqLabel = BAND_LABELS[bandIdx]

        activeIsRightEar = isRight
        activeFreqHz = BAND_FREQS_HZ[bandIdx]
        activeTargetAmp = dbToAmp(currentDb)

        val progress = ProgressBar(ctx, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = TOTAL_STEPS
            this.progress = step + 1
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { bottomMargin = 10.dpToPx }
        }
        contentContainer.addView(progress)

        val header = TextView(ctx).apply {
            text = getString(R.string.hearing_match_step_header, earLabel, step + 1, TOTAL_STEPS, freqLabel)
            textSize = 16f
            setTypeface(typeface, Typeface.BOLD)
            setPadding(0, 0, 0, 6.dpToPx)
        }
        contentContainer.addView(header)

        val hint = TextView(ctx).apply {
            text = getString(R.string.hearing_match_step_hint)
            textSize = 13f
            setPadding(0, 0, 0, 14.dpToPx)
        }
        contentContainer.addView(hint)

        val levelTv = TextView(ctx).apply {
            text = formatDbfs(currentDb)
            textSize = 26f
            typeface = Typeface.MONOSPACE
            fontFeatureSettings = "tnum"
            gravity = Gravity.CENTER
            setPadding(0, 8.dpToPx, 0, 16.dpToPx)
        }
        contentContainer.addView(levelTv)

        val row = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { bottomMargin = 12.dpToPx }
        }

        lateinit var softerBtn: MaterialButton
        lateinit var louderBtn: MaterialButton

        fun refreshLevelUi() {
            levelTv.text = formatDbfs(currentDb)
            activeTargetAmp = dbToAmp(currentDb)
            softerBtn.isEnabled = currentDb > MIN_DB + 0.01f
            louderBtn.isEnabled = currentDb < MAX_DB - 0.01f
        }

        softerBtn = MaterialButton(ctx, null, com.google.android.material.R.attr.materialButtonOutlinedStyle).apply {
            text = getString(R.string.hearing_match_softer)
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = 6.dpToPx
            }
            setOnClickListener {
                currentDb = (currentDb - STEP_DB).coerceIn(MIN_DB, MAX_DB)
                refreshLevelUi()
            }
        }
        louderBtn = MaterialButton(ctx, null, com.google.android.material.R.attr.materialButtonOutlinedStyle).apply {
            text = getString(R.string.hearing_match_louder)
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginStart = 6.dpToPx
            }
            setOnClickListener {
                currentDb = (currentDb + STEP_DB).coerceIn(MIN_DB, MAX_DB)
                refreshLevelUi()
            }
        }
        row.addView(softerBtn)
        row.addView(louderBtn)
        contentContainer.addView(row)
        refreshLevelUi()

        val heardBtn = MaterialButton(ctx).apply {
            text = getString(R.string.hearing_match_heard)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { bottomMargin = 6.dpToPx }
            setOnClickListener {
                thresholdsDb[step] = currentDb
                advanceStep()
            }
        }
        contentContainer.addView(heardBtn)

        val skipBtn = MaterialButton(ctx, null, com.google.android.material.R.attr.borderlessButtonStyle).apply {
            text = getString(R.string.hearing_match_skip)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            )
            setOnClickListener {
                thresholdsDb[step] = null
                advanceStep()
            }
        }
        contentContainer.addView(skipBtn)
    }

    private fun advanceStep() {
        step++
        currentDb = MIN_DB
        if (step >= TOTAL_STEPS) {
            stopToneEngine()
        }
        renderStep()
    }

    private fun renderSummary(ctx: Context) {
        stopToneEngine()
        val recorded = thresholdsDb.filterNotNull()
        if (recorded.isEmpty()) {
            val emptyTv = TextView(ctx).apply {
                text = getString(R.string.hearing_match_result_empty)
                textSize = 14f
                setPadding(0, 0, 0, 16.dpToPx)
            }
            contentContainer.addView(emptyTv)
            contentContainer.addView(MaterialButton(ctx).apply {
                text = getString(R.string.hearing_match_retry)
                setOnClickListener {
                    step = -1
                    renderStep()
                }
            })
            return
        }

        val refDb = recorded.minOrNull() ?: MIN_DB
        val leftOffsets = FloatArray(BAND_FREQS_HZ.size) { i ->
            thresholdsDb[i]?.let { (it - refDb).coerceIn(0f, MAX_OFFSET_DB) } ?: 0f
        }
        val rightOffsets = FloatArray(BAND_FREQS_HZ.size) { i ->
            thresholdsDb[i + BAND_FREQS_HZ.size]?.let { (it - refDb).coerceIn(0f, MAX_OFFSET_DB) } ?: 0f
        }

        val titleTv = TextView(ctx).apply {
            text = getString(R.string.hearing_match_result_title)
            textSize = 16f
            setTypeface(typeface, Typeface.BOLD)
            setPadding(0, 0, 0, 6.dpToPx)
        }
        contentContainer.addView(titleTv)

        val hintTv = TextView(ctx).apply {
            text = getString(R.string.hearing_match_result_hint)
            textSize = 13f
            setPadding(0, 0, 0, 12.dpToPx)
        }
        contentContainer.addView(hintTv)

        val table = buildString {
            for (i in BAND_FREQS_HZ.indices) {
                append(
                    String.format(
                        Locale.ENGLISH,
                        "%-7s  L %+4.1f dB   R %+4.1f dB\n",
                        BAND_LABELS[i],
                        leftOffsets[i],
                        rightOffsets[i],
                    )
                )
            }
        }.trimEnd()

        val tableTv = TextView(ctx).apply {
            text = table
            textSize = 14f
            typeface = Typeface.MONOSPACE
            fontFeatureSettings = "tnum"
            setLineSpacing(4f, 1.15f)
            setPadding(0, 0, 0, 16.dpToPx)
        }
        contentContainer.addView(tableTv)

        val saveBtn = MaterialButton(ctx).apply {
            text = getString(R.string.hearing_match_save_apply)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { bottomMargin = 6.dpToPx }
            setOnClickListener {
                val appCtx = context?.applicationContext ?: return@setOnClickListener
                val leftStr = encodeOffsets(leftOffsets)
                val rightStr = encodeOffsets(rightOffsets)
                appCtx.getSharedPreferences(Constants.PREF_PEQ, Context.MODE_PRIVATE).edit()
                    .putString(appCtx.getString(R.string.key_hearing_match_left_db), leftStr)
                    .putString(appCtx.getString(R.string.key_hearing_match_right_db), rightStr)
                    .putBoolean(appCtx.getString(R.string.key_hearing_match_enable), true)
                    .apply()
                appCtx.sendLocalBroadcast(Intent(Constants.ACTION_PREFERENCES_UPDATED))
                parentFragmentManager.setFragmentResult(
                    REQUEST_KEY,
                    bundleOf(
                        EXTRA_LEFT_DB to leftStr,
                        EXTRA_RIGHT_DB to rightStr,
                    ),
                )
                appCtx.toast(R.string.hearing_match_applied, false)
                dismiss()
            }
        }
        contentContainer.addView(saveBtn)

        val retryBtn = MaterialButton(ctx, null, com.google.android.material.R.attr.borderlessButtonStyle).apply {
            text = getString(R.string.hearing_match_retry)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            )
            setOnClickListener {
                step = -1
                renderStep()
            }
        }
        contentContainer.addView(retryBtn)
    }

    private fun startToneEngine() {
        stopToneEngine()
        val running = AtomicBoolean(true)
        toneRunningToken = running
        val thread = Thread({
            var track: AudioTrack? = null
            try {
                val minBufBytes = AudioTrack.getMinBufferSize(
                    SAMPLE_RATE,
                    AudioFormat.CHANNEL_OUT_STEREO,
                    AudioFormat.ENCODING_PCM_FLOAT,
                ).coerceAtLeast(CHUNK_FRAMES * 2 * 4)

                track = AudioTrack.Builder()
                    .setAudioAttributes(
                        AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_MEDIA)
                            .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                            .build()
                    )
                    .setAudioFormat(
                        AudioFormat.Builder()
                            .setEncoding(AudioFormat.ENCODING_PCM_FLOAT)
                            .setSampleRate(SAMPLE_RATE)
                            .setChannelMask(AudioFormat.CHANNEL_OUT_STEREO)
                            .build()
                    )
                    .setBufferSizeInBytes(minBufBytes * 2)
                    .setTransferMode(AudioTrack.MODE_STREAM)
                    .build()

                activeTrack = track
                if (!running.get()) return@Thread
                track.play()

                val pcm = FloatArray(CHUNK_FRAMES * 2)
                var phase = 0.0
                var cycleSample = 0
                var curAmp = 0.0f
                val maxSafeAmp = dbToAmp(MAX_DB)

                while (running.get()) {
                    val freq = activeFreqHz.toDouble()
                    val isRight = activeIsRightEar
                    val targetAmp = activeTargetAmp.coerceIn(0f, maxSafeAmp)
                    val phaseInc = 2.0 * PI * freq / SAMPLE_RATE

                    for (i in 0 until CHUNK_FRAMES) {
                        val env = when {
                            cycleSample < FADE_SAMPLES -> {
                                val t = cycleSample.toDouble() / FADE_SAMPLES
                                (0.5 * (1.0 - cos(PI * t))).toFloat()
                            }
                            cycleSample < PULSE_ON_SAMPLES - FADE_SAMPLES -> 1.0f
                            cycleSample < PULSE_ON_SAMPLES -> {
                                val t = (PULSE_ON_SAMPLES - cycleSample).toDouble() / FADE_SAMPLES
                                (0.5 * (1.0 - cos(PI * t))).toFloat()
                            }
                            else -> 0.0f
                        }

                        curAmp += (targetAmp - curAmp) * 0.002f
                        val sample = (sin(phase) * (curAmp * env).coerceIn(0f, maxSafeAmp)).toFloat()

                        pcm[i * 2] = if (isRight) 0f else sample
                        pcm[i * 2 + 1] = if (isRight) sample else 0f

                        phase += phaseInc
                        if (phase >= 2.0 * PI) phase -= 2.0 * PI
                        cycleSample++
                        if (cycleSample >= PULSE_CYCLE_SAMPLES) cycleSample = 0
                    }

                    if (!running.get()) break
                    track.write(pcm, 0, pcm.size, AudioTrack.WRITE_BLOCKING)
                }
            } catch (ex: Throwable) {
                if (running.get()) {
                    Timber.w(ex, "HearingMatch tone playback stopped/unavailable")
                    activity?.runOnUiThread {
                        context?.toast(R.string.hearing_match_audio_unavailable, false)
                    }
                }
            } finally {
                if (activeTrack === track) {
                    activeTrack = null
                }
                runCatching {
                    track?.pause()
                    track?.flush()
                    track?.stop()
                }
                runCatching {
                    track?.release()
                }
            }
        }, "HearingMatchTone")
        toneThread = thread
        thread.start()
    }

    private fun stopToneEngine() {
        toneRunningToken?.set(false)
        toneRunningToken = null
        val trackToStop = activeTrack
        runCatching {
            trackToStop?.pause()
            trackToStop?.flush()
            trackToStop?.stop()
        }
        val t = toneThread
        toneThread = null
        if (t != null && t.isAlive) {
            try {
                t.join(300L)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
            }
        }
    }

    companion object {
        const val REQUEST_KEY = "hearing_match_result"
        const val EXTRA_LEFT_DB = "left_db"
        const val EXTRA_RIGHT_DB = "right_db"
        private const val STATE_STEP = "hm_step"
        private const val STATE_CURRENT_DB = "hm_current_db"
        private const val STATE_THRESHOLDS_VAL = "hm_thresholds_val"
        private const val STATE_THRESHOLDS_SET = "hm_thresholds_set"

        val BAND_FREQS_HZ = floatArrayOf(250f, 1000f, 2000f, 4000f, 8000f)
        val BAND_LABELS = arrayOf("250 Hz", "1 kHz", "2 kHz", "4 kHz", "8 kHz")
        private val TOTAL_STEPS = BAND_FREQS_HZ.size * 2

        private const val SAMPLE_RATE = 48000
        private const val CHUNK_FRAMES = 512
        private const val PULSE_ON_SAMPLES = 19200     // 400 ms on
        private const val PULSE_CYCLE_SAMPLES = 33600  // 400 ms on + 300 ms off
        private const val FADE_SAMPLES = 960           // 20 ms raised-cosine ramp

        private const val MIN_DB = -72f
        private const val MAX_DB = -18f
        private const val STEP_DB = 3f
        private const val MAX_OFFSET_DB = 8f

        private fun dbToAmp(db: Float): Float = (10.0).pow(db.coerceIn(MIN_DB, MAX_DB) / 20.0).toFloat()

        private fun formatDbfs(db: Float): String = String.format(Locale.ENGLISH, "%.0f dBFS", db)

        fun encodeOffsets(values: FloatArray): String =
            values.joinToString(",") { String.format(Locale.ENGLISH, "%.1f", it.coerceIn(0f, MAX_OFFSET_DB)) }

        fun formatShortSummary(values: FloatArray): String =
            values.joinToString(" ") { String.format(Locale.ENGLISH, "%+.0f", it.coerceIn(0f, MAX_OFFSET_DB)) } + " dB"

        fun newInstance(): HearingMatchDialogFragment = HearingMatchDialogFragment()
    }
}
