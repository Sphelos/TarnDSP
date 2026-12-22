package me.timschneeberger.rootlessjamesdsp.fragment

import android.app.Activity
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.SharedPreferences
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.XmlRes
import androidx.lifecycle.lifecycleScope
import com.google.android.material.chip.Chip
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.materialswitch.MaterialSwitch
import com.google.android.material.slider.Slider
import me.timschneeberger.rootlessjamesdsp.utils.extensions.ContextExtensions.dpToPx
import java.util.Locale
import androidx.preference.ListPreference
import androidx.preference.Preference
import androidx.preference.Preference.SummaryProvider
import androidx.preference.PreferenceFragmentCompat
import androidx.preference.PreferenceScreen
import androidx.recyclerview.widget.RecyclerView
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import me.timschneeberger.rootlessjamesdsp.MainApplication
import me.timschneeberger.rootlessjamesdsp.R
import me.timschneeberger.rootlessjamesdsp.activity.AeqSelectorActivity
import me.timschneeberger.rootlessjamesdsp.activity.GraphicEqualizerActivity
import me.timschneeberger.rootlessjamesdsp.activity.LiveprogEditorActivity
import me.timschneeberger.rootlessjamesdsp.activity.ParametricEqualizerActivity
import me.timschneeberger.rootlessjamesdsp.activity.LiveprogParamsActivity
import me.timschneeberger.rootlessjamesdsp.adapter.RoundedRipplePreferenceGroupAdapter
import me.timschneeberger.rootlessjamesdsp.contract.AutoEqSelectorContract
import me.timschneeberger.rootlessjamesdsp.liveprog.EelParser
import me.timschneeberger.rootlessjamesdsp.preference.CompanderPreference
import me.timschneeberger.rootlessjamesdsp.preference.EqualizerPreference
import me.timschneeberger.rootlessjamesdsp.preference.FileLibraryPreference
import me.timschneeberger.rootlessjamesdsp.preference.MaterialSeekbarPreference
import me.timschneeberger.rootlessjamesdsp.preference.SwitchPreferenceGroup
import me.timschneeberger.rootlessjamesdsp.service.BaseAudioProcessorService
import me.timschneeberger.rootlessjamesdsp.service.RootlessAudioProcessorService
import me.timschneeberger.rootlessjamesdsp.utils.AudioSampleRateDetector
import me.timschneeberger.rootlessjamesdsp.utils.AutoEqImpulseGenerator
import me.timschneeberger.rootlessjamesdsp.utils.ConvolverSampleRateFiles
import me.timschneeberger.rootlessjamesdsp.utils.Constants
import me.timschneeberger.rootlessjamesdsp.utils.CustomFontManager
import me.timschneeberger.rootlessjamesdsp.utils.EarSafetyManager
import me.timschneeberger.rootlessjamesdsp.utils.isRootless
import me.timschneeberger.rootlessjamesdsp.utils.extensions.ContextExtensions.registerLocalReceiver
import me.timschneeberger.rootlessjamesdsp.utils.extensions.ContextExtensions.sendLocalBroadcast
import me.timschneeberger.rootlessjamesdsp.utils.extensions.ContextExtensions.toast
import me.timschneeberger.rootlessjamesdsp.utils.extensions.ContextExtensions.unregisterLocalReceiver
import me.timschneeberger.rootlessjamesdsp.utils.preferences.Preferences
import org.koin.core.component.KoinComponent
import org.koin.core.component.inject
import timber.log.Timber
import java.io.File
import kotlin.math.roundToInt


class PreferenceGroupFragment : PreferenceFragmentCompat(), KoinComponent {
    private val prefsApp: Preferences.App by inject()
    private val eelParser by lazy { EelParser() }
    private var recyclerView: RecyclerView? = null
    private var reportedProcessingSampleRate: Int? = null
    private var convolverStatusUpdater: (() -> Unit)? = null
    private var convolverAutoEqTuneUpdater: (() -> Unit)? = null
    private var hearingMatchUpdater: (() -> Unit)? = null
    private var earSafetyStatusUpdater: (() -> Unit)? = null
    private var earSafetyStatusPref: Preference? = null
    private var earSafetyEnabledKey: String? = null
    private var earSafetyResumed = false
    private var earSafetySnapshotJob: Job? = null
    private val earSafetyHandler = Handler(Looper.getMainLooper())
    private val earSafetyTick = object : Runnable {
        override fun run() {
            if (!isEarSafetyPollingAllowed()) return
            earSafetyStatusUpdater?.invoke()
            earSafetyHandler.postDelayed(this, 1000L)
        }
    }

    private fun isEarSafetyPollingAllowed(): Boolean {
        if (!isAdded || !earSafetyResumed || earSafetyStatusUpdater == null) return false
        if (BaseAudioProcessorService.activeServices <= 0 || RootlessAudioProcessorService.liveIdleGated) {
            return false
        }
        val key = earSafetyEnabledKey ?: return false
        val enabled = preferenceManager.sharedPreferences?.getBoolean(key, false) == true
        val expanded = earSafetyStatusPref?.isVisible == true
        return enabled && expanded
    }

    private fun updateEarSafetyPolling() {
        earSafetyHandler.removeCallbacks(earSafetyTick)
        if (isEarSafetyPollingAllowed()) {
            earSafetyHandler.postDelayed(earSafetyTick, 1000L)
        }
    }

    private val convolverAutoEqLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode != Activity.RESULT_OK) return@registerForActivityResult
        val data = result.data ?: return@registerForActivityResult
        val profile = data.getStringExtra(AutoEqSelectorContract.EXTRA_RESULT).orEmpty()
        val name = data.getStringExtra(AutoEqSelectorContract.EXTRA_NAME).orEmpty()
        val source = data.getStringExtra(AutoEqSelectorContract.EXTRA_SOURCE)
        if (profile.isBlank()) return@registerForActivityResult

        val prefs = preferenceManager.sharedPreferences
        prefs?.edit()
            ?.putString(getString(R.string.key_convolver_autoeq_last_profile), profile)
            ?.putString(getString(R.string.key_convolver_autoeq_last_name), name)
            ?.putString(getString(R.string.key_convolver_autoeq_last_source), source.orEmpty())
            ?.apply()
        convolverAutoEqTuneUpdater?.invoke()

        showAutoEqTuneDialog(
            profile = profile,
            name = name,
            source = source,
            initialTilt = prefs?.getFloat(getString(R.string.key_convolver_autoeq_tilt), 0f) ?: 0f,
            initialBass = prefs?.getFloat(getString(R.string.key_convolver_autoeq_bass), 0f) ?: 0f,
            initialTreble = prefs?.getFloat(getString(R.string.key_convolver_autoeq_treble), 0f) ?: 0f,
            initialSmoothPct = prefs?.getFloat(getString(R.string.key_convolver_autoeq_smooth), 0f) ?: 0f,
            initialLoudnessMatch = prefs?.getBoolean(getString(R.string.key_convolver_autoeq_loudness_match), true) ?: true,
        )
    }

    private fun showAutoEqTuneDialog(
        profile: String,
        name: String,
        source: String?,
        initialTilt: Float,
        initialBass: Float,
        initialTreble: Float,
        initialSmoothPct: Float,
        initialLoudnessMatch: Boolean,
    ) {
        val ctx = context ?: return
        val externalRoot = ctx.getExternalFilesDir(null) ?: return
        val convolverDir = File(externalRoot, "Convolver")
        val targetRate = (reportedProcessingSampleRate
            ?: (ctx.applicationContext as MainApplication).engineSampleRate.roundToInt())
            .takeIf { it in 44100..48000 } ?: 48000

        fun applyAutoEq(
            tilt: Float,
            bassDb: Float,
            trebleDb: Float,
            smoothPct: Float,
            loudnessMatch: Boolean,
        ) {
            preferenceManager.sharedPreferences?.edit()
                ?.putString(getString(R.string.key_convolver_autoeq_last_profile), profile)
                ?.putString(getString(R.string.key_convolver_autoeq_last_name), name)
                ?.putString(getString(R.string.key_convolver_autoeq_last_source), source.orEmpty())
                ?.putFloat(getString(R.string.key_convolver_autoeq_tilt), tilt)
                ?.putFloat(getString(R.string.key_convolver_autoeq_bass), bassDb)
                ?.putFloat(getString(R.string.key_convolver_autoeq_treble), trebleDb)
                ?.putFloat(getString(R.string.key_convolver_autoeq_smooth), smoothPct)
                ?.putBoolean(getString(R.string.key_convolver_autoeq_loudness_match), loudnessMatch)
                ?.apply()

            ctx.toast(getString(R.string.convolver_autoeq_generating), false)
            lifecycleScope.launch {
                val savedFile = withContext(Dispatchers.Default) {
                    AutoEqImpulseGenerator.generateAndSaveWav(
                        convolverDir = convolverDir,
                        profileName = name,
                        profileSource = source,
                        graphicEqString = profile,
                        sampleRate = targetRate,
                        bassShelfDb = bassDb.toDouble(),
                        trebleShelfDb = trebleDb.toDouble(),
                        tiltDbPerOct = tilt.toDouble(),
                        trebleSmoothOct = (smoothPct / 100.0).coerceIn(0.0, 0.5),
                        loudnessMatch = loudnessMatch,
                    )
                }
                if (!isAdded) return@launch
                if (savedFile == null) {
                    requireContext().toast(R.string.convolver_autoeq_failed, false)
                    return@launch
                }
                val relPath = savedFile.toRelativeString(externalRoot)
                val filePref = findPreference<FileLibraryPreference>(getString(R.string.key_convolver_file))
                filePref?.refresh()
                filePref?.value = relPath
                findPreference<SwitchPreferenceGroup>(getString(R.string.key_convolver_enable))?.setValue(true)
                preferenceManager.sharedPreferences?.edit()
                    ?.putString(getString(R.string.key_convolver_file), relPath)
                    ?.putBoolean(getString(R.string.key_convolver_enable), true)
                    ?.apply()
                requireContext().sendLocalBroadcast(Intent(Constants.ACTION_PREFERENCES_UPDATED))
                convolverStatusUpdater?.invoke()
                convolverAutoEqTuneUpdater?.invoke()
                requireContext().toast(
                    getString(R.string.convolver_autoeq_applied, savedFile.nameWithoutExtension),
                    false
                )
            }
        }

        val box = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(16.dpToPx, 2.dpToPx, 16.dpToPx, 0)
        }
        val subtitle = TextView(ctx).apply {
            text = getString(R.string.convolver_autoeq_tune_subtitle)
            textSize = 12f
            alpha = 0.78f
            setLineSpacing(0f, 1.06f)
            setPadding(0, 0, 0, 4.dpToPx)
        }
        box.addView(subtitle)

        val presetGrid = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            )
            setPadding(0, 0, 0, 4.dpToPx)
        }
        box.addView(presetGrid)

        fun snapToStep(raw: Float, minVal: Float, maxVal: Float, step: Float): Float {
            val clamped = raw.coerceIn(minVal, maxVal)
            val bdMin = java.math.BigDecimal(minVal.toString())
            val bdStep = java.math.BigDecimal(step.toString())
            val bdVal = java.math.BigDecimal(clamped.toString())
            val steps = bdVal.subtract(bdMin)
                .divide(bdStep, 0, java.math.RoundingMode.HALF_UP)
            return bdMin.add(steps.multiply(bdStep)).toFloat().coerceIn(minVal, maxVal)
        }

        fun addTuneSlider(
            labelRes: Int,
            minVal: Float,
            maxVal: Float,
            step: Float,
            startVal: Float,
            formatter: (Float) -> String,
        ): Slider {
            val clamped = snapToStep(startVal, minVal, maxVal, step)
            val header = LinearLayout(ctx).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            val titleTv = TextView(ctx).apply {
                text = getString(labelRes)
                textSize = 13f
                setTypeface(typeface, android.graphics.Typeface.BOLD)
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            }
            val valTv = TextView(ctx).apply {
                text = formatter(clamped)
                textSize = 12f
                typeface = android.graphics.Typeface.MONOSPACE
                fontFeatureSettings = "tnum"
            }
            header.addView(titleTv)
            header.addView(valTv)
            box.addView(header)

            val hasCustomFont = CustomFontManager.getTypeface(ctx, prefsApp) != null
            val sliderTopMargin = if (hasCustomFont) (-4).dpToPx else (-10).dpToPx
            val sliderBottomMargin = if (hasCustomFont) (-4).dpToPx else (-6).dpToPx
            val slider = Slider(ctx).apply {
                valueFrom = minVal
                valueTo = maxVal
                stepSize = step
                value = clamped
                labelBehavior = com.google.android.material.slider.LabelFormatter.LABEL_GONE
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                ).apply {
                    topMargin = sliderTopMargin
                    bottomMargin = sliderBottomMargin
                }
                addOnChangeListener { _, v, _ ->
                    valTv.text = formatter(v)
                }
            }
            box.addView(slider)
            return slider
        }

        val tiltFmt: (Float) -> String = { String.format(Locale.ENGLISH, "%+.2f dB/oct", it) }
        val dbFmt: (Float) -> String = { String.format(Locale.ENGLISH, "%+.1f dB", it) }
        val pctFmt: (Float) -> String = { String.format(Locale.ENGLISH, "%d%%", it.roundToInt()) }

        val tiltSlider = addTuneSlider(R.string.convolver_autoeq_tune_tilt, -1.0f, 1.0f, 0.05f, initialTilt, tiltFmt)
        val bassSlider = addTuneSlider(R.string.convolver_autoeq_tune_warmth, -6f, 6f, 0.5f, initialBass, dbFmt)
        val trebleSlider = addTuneSlider(R.string.convolver_autoeq_tune_air, -4f, 4f, 0.5f, initialTreble, dbFmt)
        val smoothSlider = addTuneSlider(R.string.convolver_autoeq_tune_smooth, 0f, 50f, 5f, initialSmoothPct, pctFmt)

        val loudnessSwitch = MaterialSwitch(ctx).apply {
            text = getString(R.string.convolver_autoeq_tune_loudness_match)
            textSize = 13f
            isChecked = initialLoudnessMatch
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            )
            setPadding(0, 2.dpToPx, 0, 0)
        }
        box.addView(loudnessSwitch)

        val presetButtons = mutableListOf<com.google.android.material.button.MaterialButton>()
        val selectedBg = com.google.android.material.color.MaterialColors.getColor(
            ctx,
            com.google.android.material.R.attr.colorSecondaryContainer,
            android.graphics.Color.DKGRAY,
        )
        val selectedStroke = com.google.android.material.color.MaterialColors.getColor(
            ctx,
            com.google.android.material.R.attr.colorPrimary,
            android.graphics.Color.WHITE,
        )
        val idleStroke = com.google.android.material.color.MaterialColors.getColor(
            ctx,
            com.google.android.material.R.attr.colorOutlineVariant,
            android.graphics.Color.GRAY,
        )
        val selectedText = com.google.android.material.color.MaterialColors.getColor(
            ctx,
            com.google.android.material.R.attr.colorOnSecondaryContainer,
            android.graphics.Color.WHITE,
        )
        val idleText = com.google.android.material.color.MaterialColors.getColor(
            ctx,
            com.google.android.material.R.attr.colorOnSurface,
            android.graphics.Color.WHITE,
        )

        fun stylePresetButton(btn: com.google.android.material.button.MaterialButton, selected: Boolean) {
            btn.isChecked = selected
            btn.backgroundTintList = android.content.res.ColorStateList.valueOf(
                if (selected) selectedBg else android.graphics.Color.TRANSPARENT,
            )
            btn.strokeColor = android.content.res.ColorStateList.valueOf(
                if (selected) selectedStroke else idleStroke,
            )
            btn.setTextColor(if (selected) selectedText else idleText)
        }

        fun createPresetChip(
            labelRes: Int,
            tilt: Float,
            bass: Float,
            treble: Float,
            smoothPct: Float,
            isLeft: Boolean,
        ): com.google.android.material.button.MaterialButton {
            return com.google.android.material.button.MaterialButton(
                ctx,
                null,
                com.google.android.material.R.attr.materialButtonOutlinedStyle,
            ).apply {
                text = getString(labelRes)
                isCheckable = true
                isSingleLine = false
                maxLines = 2
                ellipsize = null
                textSize = 12f
                isAllCaps = false
                cornerRadius = 4.dpToPx
                strokeWidth = 1.dpToPx
                insetTop = 0
                insetBottom = 0
                minHeight = 32.dpToPx
                minimumHeight = 32.dpToPx
                setPadding(6.dpToPx, 2.dpToPx, 6.dpToPx, 2.dpToPx)
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                    if (isLeft) marginEnd = 4.dpToPx else marginStart = 4.dpToPx
                }
                stylePresetButton(this, selected = false)
                setOnClickListener {
                    presetButtons.forEach { btn -> stylePresetButton(btn, btn === this) }
                    tiltSlider.value = tilt
                    bassSlider.value = bass
                    trebleSlider.value = treble
                    smoothSlider.value = smoothPct
                }
            }.also { presetButtons.add(it) }
        }

        val topRow = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { bottomMargin = 4.dpToPx }
        }
        topRow.addView(createPresetChip(R.string.convolver_autoeq_tune_preset_harman, 0.0f, 0.0f, 0.0f, 0f, isLeft = true))
        topRow.addView(createPresetChip(R.string.convolver_autoeq_tune_preset_warm, -0.6f, 0.0f, 0.0f, 25f, isLeft = false))

        val bottomRow = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            )
        }
        bottomRow.addView(createPresetChip(R.string.convolver_autoeq_tune_preset_studio, 0.15f, -2.0f, 0.0f, 10f, isLeft = true))
        bottomRow.addView(createPresetChip(R.string.convolver_autoeq_tune_preset_silky, -0.25f, 0.0f, 0.0f, 35f, isLeft = false))

        presetGrid.addView(topRow)
        presetGrid.addView(bottomRow)

        val scroll = ScrollView(ctx).apply {
            isVerticalScrollBarEnabled = false
            overScrollMode = View.OVER_SCROLL_IF_CONTENT_SCROLLS
            addView(box)
        }

        val dialog = MaterialAlertDialogBuilder(ctx)
            .setTitle(getString(R.string.convolver_autoeq_tune_title, name.ifBlank { "AutoEQ" }))
            .setView(scroll)
            .setPositiveButton(R.string.convolver_autoeq_tune_apply) { _, _ ->
                applyAutoEq(
                    tilt = tiltSlider.value,
                    bassDb = bassSlider.value,
                    trebleDb = trebleSlider.value,
                    smoothPct = smoothSlider.value,
                    loudnessMatch = loudnessSwitch.isChecked,
                )
            }
            .setNeutralButton(R.string.convolver_autoeq_tune_flat) { _, _ ->
                applyAutoEq(0f, 0f, 0f, 0f, loudnessSwitch.isChecked)
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
        CustomFontManager.applyToDialog(dialog, prefsApp)
    }

    private val listener =
        SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
            requireContext().sendLocalBroadcast(Intent(Constants.ACTION_PREFERENCES_UPDATED))
            convolverStatusUpdater?.invoke()
            if (earSafetyStatusUpdater != null) {
                if (key == earSafetyEnabledKey) {
                    earSafetyStatusUpdater?.invoke()
                }
                updateEarSafetyPolling()
            }
        }

    private val listenerApp =
        SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
            when(key) {
                context?.resources?.getString(R.string.key_appearance_show_icons) -> updateIconState()
            }
        }

    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (!isAdded) return
            when(intent?.action) {
                Constants.ACTION_PRESET_LOADED -> {
                    val id = this@PreferenceGroupFragment.id
                    Timber.d("Reloading group fragment for ${this@PreferenceGroupFragment.preferenceManager.sharedPreferencesName}")
                    (parentFragment as? DspFragment)?.restartFragment(id, cloneInstance(this@PreferenceGroupFragment))
                }
                Constants.ACTION_REPORT_SAMPLE_RATE -> {
                    reportedProcessingSampleRate = intent
                        .getFloatExtra(Constants.EXTRA_SAMPLE_RATE, 0f)
                        .roundToInt()
                    convolverStatusUpdater?.invoke()
                }
                Constants.ACTION_IDLE_STATE_CHANGED -> {
                    if (earSafetyStatusUpdater != null && earSafetyResumed) {
                        earSafetyStatusUpdater?.invoke()
                        updateEarSafetyPolling()
                    }
                }
            }
        }
    }

    private fun updateIconState() {
        if(preferenceScreen.preferenceCount > 0) {
            (preferenceScreen.getPreference(0) as? SwitchPreferenceGroup?)
                ?.setIsIconVisible(prefsApp.get<Boolean>(R.string.key_appearance_show_icons))
        }
    }

    override fun onCreatePreferences(savedInstanceState: Bundle?, rootKey: String?) {
        val args = requireArguments()
        preferenceManager.sharedPreferencesName = args.getString(BUNDLE_PREF_NAME)
        @Suppress("DEPRECATION")
        preferenceManager.sharedPreferencesMode = if (isRootless()) Context.MODE_PRIVATE else Context.MODE_MULTI_PROCESS
        addPreferencesFromResource(args.getInt(BUNDLE_XML_RES))

        requireContext().registerLocalReceiver(receiver, IntentFilter().apply {
            addAction(Constants.ACTION_PRESET_LOADED)
            addAction(Constants.ACTION_REPORT_SAMPLE_RATE)
            addAction(Constants.ACTION_IDLE_STATE_CHANGED)
        })

        when(args.getInt(BUNDLE_XML_RES)) {
            R.xml.dsp_convolver_preferences -> {
                setupConvolverSampleRateFiles()
                findPreference<Preference>(getString(R.string.key_convolver_autoeq))?.setOnPreferenceClickListener {
                    convolverAutoEqLauncher.launch(Intent(requireContext(), AeqSelectorActivity::class.java))
                    true
                }
                val tunePref = findPreference<Preference>(getString(R.string.key_convolver_autoeq_tune))
                val prefs = preferenceManager.sharedPreferences
                fun updateAutoEqTuneSummary() {
                    if (!isAdded || tunePref == null) return
                    val lastProfile = prefs?.getString(getString(R.string.key_convolver_autoeq_last_profile), "").orEmpty()
                    if (lastProfile.isBlank()) {
                        tunePref.summary = getString(R.string.convolver_autoeq_tune_pref_empty)
                    } else {
                        val lastName = prefs?.getString(getString(R.string.key_convolver_autoeq_last_name), "").orEmpty().ifBlank { "AutoEQ" }
                        val tilt = prefs?.getFloat(getString(R.string.key_convolver_autoeq_tilt), 0f) ?: 0f
                        val bass = prefs?.getFloat(getString(R.string.key_convolver_autoeq_bass), 0f) ?: 0f
                        val smoothPct = (prefs?.getFloat(getString(R.string.key_convolver_autoeq_smooth), 0f) ?: 0f).roundToInt()
                        tunePref.summary = getString(R.string.convolver_autoeq_tune_pref_summary, lastName, tilt, bass, smoothPct)
                    }
                }
                convolverAutoEqTuneUpdater = ::updateAutoEqTuneSummary
                updateAutoEqTuneSummary()
                tunePref?.setOnPreferenceClickListener {
                    val lastProfile = prefs?.getString(getString(R.string.key_convolver_autoeq_last_profile), "").orEmpty()
                    if (lastProfile.isBlank()) {
                        requireContext().toast(R.string.convolver_autoeq_tune_pref_empty, false)
                        convolverAutoEqLauncher.launch(Intent(requireContext(), AeqSelectorActivity::class.java))
                    } else {
                        showAutoEqTuneDialog(
                            profile = lastProfile,
                            name = prefs?.getString(getString(R.string.key_convolver_autoeq_last_name), "").orEmpty(),
                            source = prefs?.getString(getString(R.string.key_convolver_autoeq_last_source), null)?.takeIf { it.isNotBlank() },
                            initialTilt = prefs?.getFloat(getString(R.string.key_convolver_autoeq_tilt), 0f) ?: 0f,
                            initialBass = prefs?.getFloat(getString(R.string.key_convolver_autoeq_bass), 0f) ?: 0f,
                            initialTreble = prefs?.getFloat(getString(R.string.key_convolver_autoeq_treble), 0f) ?: 0f,
                            initialSmoothPct = prefs?.getFloat(getString(R.string.key_convolver_autoeq_smooth), 0f) ?: 0f,
                            initialLoudnessMatch = prefs?.getBoolean(getString(R.string.key_convolver_autoeq_loudness_match), true) ?: true,
                        )
                    }
                    true
                }
            }
            R.xml.dsp_compander_preferences -> {
                findPreference<MaterialSeekbarPreference>(getString(R.string.key_compander_granularity))?.valueLabelOverride =
                    fun(it: Float): String {
                        return when(it.roundToInt()) {
                            0 -> getString(R.string.compander_granularity_very_low)
                            1 -> getString(R.string.compander_granularity_low)
                            2 -> getString(R.string.compander_granularity_medium)
                            3 -> getString(R.string.compander_granularity_high)
                            4 -> getString(R.string.compander_granularity_extreme)
                            else -> it.roundToInt().toString()
                        }
                    }
            }
            R.xml.dsp_stereowide_preferences -> {
                findPreference<MaterialSeekbarPreference>(getString(R.string.key_stereowide_mode))?.valueLabelOverride =
                    fun(it: Float): String {
                        return if (it in 49.0..51.0)
                            getString(R.string.stereowide_level_none)
                        else if(it >= 60)
                            getString(R.string.stereowide_level_very_wide)
                        else if(it >= 51)
                            getString(R.string.stereowide_level_wide)
                        else if(it <= 40)
                            getString(R.string.stereowide_level_very_narrow)
                        else if(it <= 49)
                            getString(R.string.stereowide_level_narrow)
                        else
                            it.toString()
                    }
            }
            R.xml.dsp_liveprog_preferences -> {
                val liveprogParams = findPreference<Preference>(getString(R.string.key_liveprog_params))
                val liveprogEdit = findPreference<Preference>(getString(R.string.key_liveprog_edit))
                val liveprogFile = findPreference<FileLibraryPreference>(getString(R.string.key_liveprog_file))

                fun updateLiveprog(newValue: String) {
                    eelParser.load(FileLibraryPreference.createFullPathCompat(requireContext(), newValue))
                    val count = eelParser.properties.size
                    val filePresent = eelParser.contents != null
                    val uiUpdate = {
                        liveprogEdit?.isEnabled = filePresent

                        liveprogParams?.isEnabled = count > 0

                        try {
                            liveprogParams?.summary = if (count > 0)
                                resources.getQuantityString(R.plurals.custom_parameters, count, count)
                            else
                                getString(R.string.liveprog_additional_params_not_supported)
                        }
                        catch(ex: IllegalStateException) {
                            /* Because this lambda is executed async, it is possible that it is called
                               while the fragment is destroyed, leading to accessing a detached context */
                            Timber.d(ex)
                        }
                    }

                    if (recyclerView == null)
                        // Recycler view doesn't exist yet, directly setup the preference
                        uiUpdate()
                    else
                        // Recycler view does exist, queue on UI thread
                        recyclerView!!.post(uiUpdate)
                }

                liveprogFile?.summaryProvider = SummaryProvider<FileLibraryPreference> {
                    updateLiveprog(it.value)
                    if(it.value == null || it.value.isBlank() || !eelParser.isFileLoaded) {
                        getString(R.string.liveprog_no_script_selected)
                    }
                    else
                        eelParser.description
                }

                FileLibraryPreference.createFullPathNullCompat(requireContext(), liveprogFile?.value)?.let {
                    updateLiveprog(it)
                }

                liveprogFile?.setOnPreferenceChangeListener { _, newValue ->
                    updateLiveprog(newValue as String)
                    true
                }

                liveprogParams?.setOnPreferenceClickListener {
                    val intent = Intent(requireContext(), LiveprogParamsActivity::class.java)
                    intent.putExtra(LiveprogParamsActivity.EXTRA_TARGET_FILE, FileLibraryPreference.createFullPathNullCompat(requireContext(), liveprogFile?.value))
                    startActivity(intent)
                    true
                }

                liveprogEdit?.setOnPreferenceClickListener {
                    val intent = Intent(requireContext(), LiveprogEditorActivity::class.java)
                    intent.putExtra(LiveprogEditorActivity.EXTRA_TARGET_FILE, FileLibraryPreference.createFullPathNullCompat(requireContext(), liveprogFile?.value))
                    startActivity(intent)
                    true
                }
            }
            R.xml.dsp_graphiceq_preferences -> {
                findPreference<Preference>(getString(R.string.key_geq_nodes))?.setOnPreferenceClickListener {
                    val intent = Intent(requireContext(), GraphicEqualizerActivity::class.java)
                    startActivity(intent)
                    true
                }
            }
            R.xml.dsp_parametriceq_preferences -> {
                findPreference<Preference>(getString(R.string.key_peq_bands))?.setOnPreferenceClickListener {
                    val intent = Intent(requireContext(), ParametricEqualizerActivity::class.java)
                    startActivity(intent)
                    true
                }
                val calibratePref = findPreference<Preference>(getString(R.string.key_hearing_match_calibrate))
                val hmEnablePref = findPreference<androidx.preference.SwitchPreferenceCompat>(getString(R.string.key_hearing_match_enable))
                val prefs = preferenceManager.sharedPreferences
                fun updateHearingMatchSummary() {
                    if (!isAdded || calibratePref == null) return
                    val leftRaw = prefs?.getString(getString(R.string.key_hearing_match_left_db), "").orEmpty()
                    val rightRaw = prefs?.getString(getString(R.string.key_hearing_match_right_db), "").orEmpty()
                    if (leftRaw.isBlank() && rightRaw.isBlank()) {
                        calibratePref.summary = getString(R.string.hearing_match_not_calibrated)
                    } else {
                        val left = me.timschneeberger.rootlessjamesdsp.interop.JamesDspBaseEngine.parseHearingMatchOffsets(leftRaw)
                        val right = me.timschneeberger.rootlessjamesdsp.interop.JamesDspBaseEngine.parseHearingMatchOffsets(rightRaw)
                        calibratePref.summary = getString(
                            R.string.hearing_match_summary_calibrated,
                            HearingMatchDialogFragment.formatShortSummary(left),
                            HearingMatchDialogFragment.formatShortSummary(right),
                        )
                    }
                }
                hearingMatchUpdater = ::updateHearingMatchSummary
                updateHearingMatchSummary()

                parentFragmentManager.setFragmentResultListener(
                    HearingMatchDialogFragment.REQUEST_KEY,
                    this,
                ) { _, _ ->
                    hmEnablePref?.isChecked = true
                    updateHearingMatchSummary()
                }

                calibratePref?.setOnPreferenceClickListener {
                    HearingMatchDialogFragment.newInstance()
                        .show(parentFragmentManager, "HearingMatchDialog")
                    true
                }
            }
            R.xml.dsp_ear_safety_preferences -> {
                setupEarSafetyPreferences()
            }
        }

        updateIconState()

        preferenceManager.sharedPreferences?.registerOnSharedPreferenceChangeListener(listener)
        prefsApp.registerOnSharedPreferenceChangeListener(listenerApp)
    }

    private fun setupConvolverSampleRateFiles() {
        val assignmentPreference = findPreference<Preference>(
            getString(R.string.key_convolver_sample_rate_files)
        ) ?: return
        val filePreference = findPreference<FileLibraryPreference>(
            getString(R.string.key_convolver_file)
        ) ?: return
        val sharedPreferences = preferenceManager.sharedPreferences ?: return
        val assignmentKey = getString(R.string.key_convolver_sample_rate_files)

        // Compact wand button inside the Impulse response row to open advanced waveform editing in 1 tap
        filePreference.trailingActionIconRes = R.drawable.ic_twotone_auto_fix_high_24
        filePreference.trailingActionContentDescription = getString(R.string.convolver_advanced_editing)
        filePreference.onTrailingActionClick = {
            showConvolverAdvImpDialog(sharedPreferences)
        }

        fun assignments() = ConvolverSampleRateFiles.decode(
            sharedPreferences.getString(assignmentKey, "").orEmpty()
        )

        fun updateSummary() {
            val count = assignments().size
            val assignmentsSummary = if (count == 0)
                getString(R.string.convolver_sample_rate_files_summary)
            else
                getString(R.string.convolver_sample_rate_files_count, count)
            assignmentPreference.summary = assignmentsSummary
        }

        convolverStatusUpdater = ::updateSummary

        assignmentPreference.setOnPreferenceClickListener {
            filePreference.refresh()
            val assignedFiles = assignments()
            val detectedRates = AudioSampleRateDetector.getOutputSampleRates(
                requireContext(),
            )
            val sampleRates = (detectedRates + assignedFiles.keys)
                .filter(ConvolverSampleRateFiles::isSupportedSampleRate)
                .distinct()
                .sorted()
            val rateLabels = sampleRates.map { rate ->
                val fileName = assignedFiles[rate]
                    ?.let { File(it).nameWithoutExtension }
                    ?: getString(R.string.convolver_sample_rate_unassigned)
                getString(
                    R.string.convolver_sample_rate_label,
                    ConvolverSampleRateFiles.formatKilohertz(rate),
                    fileName,
                )
            }.toTypedArray()

            MaterialAlertDialogBuilder(requireContext())
                .setTitle(R.string.convolver_sample_rate_files)
                .setItems(rateLabels) { _, rateIndex ->
                    val rate = sampleRates[rateIndex]
                    val choices = arrayOf(getString(R.string.convolver_sample_rate_use_default)) +
                        filePreference.entries.map(CharSequence::toString)

                    MaterialAlertDialogBuilder(requireContext())
                        .setTitle(
                            getString(
                                R.string.convolver_sample_rate_select_file,
                                ConvolverSampleRateFiles.formatKilohertz(rate),
                            )
                        )
                        .setItems(choices) { _, fileIndex ->
                            val updatedAssignments = assignments().toMutableMap()
                            if (fileIndex == 0) {
                                updatedAssignments.remove(rate)
                            } else {
                                updatedAssignments[rate] =
                                    filePreference.entryValues[fileIndex - 1].toString()
                            }
                            sharedPreferences.edit()
                                .putString(
                                    assignmentKey,
                                    ConvolverSampleRateFiles.encode(updatedAssignments),
                                )
                                .apply()
                            updateSummary()
                        }
                        .setNegativeButton(android.R.string.cancel, null)
                        .show()
                }
                .setNegativeButton(android.R.string.cancel, null)
                .show()
            true
        }

        updateSummary()
    }

    private fun showConvolverAdvImpDialog(sharedPreferences: SharedPreferences) {
        val ctx = context ?: return
        val advImpKey = getString(R.string.key_convolver_adv_imp)
        val currentVal = sharedPreferences.getString(advImpKey, Constants.DEFAULT_CONVOLVER_ADVIMP)
            ?: Constants.DEFAULT_CONVOLVER_ADVIMP

        val input = android.widget.EditText(ctx).apply {
            setText(currentVal)
            setSelection(text?.length ?: 0)
            inputType = android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_FLAG_MULTI_LINE
            minLines = 1
            maxLines = 4
            typeface = android.graphics.Typeface.MONOSPACE
            textSize = 14f
        }
        val container = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(20.dpToPx, 8.dpToPx, 20.dpToPx, 0)
            addView(
                input,
                LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                ),
            )
        }

        val dialog = MaterialAlertDialogBuilder(ctx)
            .setTitle(R.string.convolver_advanced_editing)
            .setView(container)
            .setPositiveButton(android.R.string.ok) { _, _ ->
                val updated = input.text?.toString()?.trim().orEmpty()
                    .ifEmpty { Constants.DEFAULT_CONVOLVER_ADVIMP }
                sharedPreferences.edit().putString(advImpKey, updated).apply()
            }
            .setNeutralButton(R.string.peq_reset) { _, _ ->
                sharedPreferences.edit().putString(advImpKey, Constants.DEFAULT_CONVOLVER_ADVIMP).apply()
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
        CustomFontManager.applyToDialog(dialog, prefsApp)
    }

    private fun setupEarSafetyPreferences() {
        val statusPref = findPreference<Preference>(getString(R.string.key_earsafety_status))
        val presetPref = findPreference<ListPreference>(getString(R.string.key_earsafety_headphone_preset))
        val maxSplPref = findPreference<MaterialSeekbarPreference>(getString(R.string.key_earsafety_max_spl))
        val resetPref = findPreference<Preference>(getString(R.string.key_earsafety_reset_dose))
        earSafetyEnabledKey = getString(R.string.key_earsafety_enable)
        earSafetyStatusPref = statusPref

        fun refreshStatus() {
            if (!isAdded || statusPref == null) return
            val key = earSafetyEnabledKey ?: return
            val enabled = preferenceManager.sharedPreferences?.getBoolean(key, false) == true
            if (!enabled || !statusPref.isVisible) return
            val appCtx = context?.applicationContext ?: return
            earSafetySnapshotJob?.cancel()
            earSafetySnapshotJob = lifecycleScope.launch {
                val snap = withContext(Dispatchers.IO) {
                    EarSafetyManager.getSnapshot(appCtx)
                }
                if (!isAdded || view == null) return@launch
                val weekPct = snap.weeklyDosePercent.roundToInt()
                val liveDba = RootlessAudioProcessorService.liveEarSafetyDba
                val liveRed = RootlessAudioProcessorService.liveEarSafetyReductionDb
                val active = RootlessAudioProcessorService.liveEarSafetyActive && !RootlessAudioProcessorService.liveIdleGated
                val speakerPaused = RootlessAudioProcessorService.liveEarSafetySpeakerPaused

                statusPref.summary = when {
                    speakerPaused && active -> getString(R.string.earsafety_status_speaker, weekPct)
                    active && liveDba >= 30f && liveRed <= -0.5f -> getString(
                        R.string.earsafety_status_live_guard,
                        liveDba.roundToInt(),
                        liveRed,
                        weekPct,
                    )
                    active && liveDba >= 30f -> getString(
                        R.string.earsafety_status_live,
                        liveDba.roundToInt(),
                        weekPct,
                        snap.todayMinutes,
                    )
                    else -> getString(R.string.earsafety_status_idle, weekPct, snap.todayMinutes)
                }
            }
        }

        earSafetyStatusUpdater = ::refreshStatus

        presetPref?.setOnPreferenceChangeListener { _, newValue ->
            val spl = (newValue as? String)?.toFloatOrNull()
            if (spl != null) {
                maxSplPref?.setValue(spl)
                EarSafetyManager.saveDeviceMaxSpl(requireContext(), RootlessAudioProcessorService.liveOutputDeviceName, spl)
            }
            true
        }

        maxSplPref?.setOnPreferenceChangeListener { _, newValue ->
            val spl = (newValue as? Float) ?: (newValue as? Number)?.toFloat()
            if (spl != null) {
                EarSafetyManager.saveDeviceMaxSpl(requireContext(), RootlessAudioProcessorService.liveOutputDeviceName, spl)
            }
            true
        }

        resetPref?.setOnPreferenceClickListener {
            MaterialAlertDialogBuilder(requireContext())
                .setTitle(R.string.earsafety_reset_confirm_title)
                .setMessage(R.string.earsafety_reset_confirm_body)
                .setPositiveButton(android.R.string.ok) { _, _ ->
                    EarSafetyManager.resetHistory(requireContext())
                    RootlessAudioProcessorService.liveEarSafetyTodayDosePct = 0f
                    RootlessAudioProcessorService.liveEarSafetyWeeklyDosePct = 0f
                    refreshStatus()
                    requireContext().toast(R.string.earsafety_reset_done, false)
                }
                .setNegativeButton(android.R.string.cancel, null)
                .show()
            true
        }
    }

    override fun onResume() {
        super.onResume()
        earSafetyResumed = true
        earSafetyStatusUpdater?.invoke()
        updateEarSafetyPolling()
    }

    override fun onPause() {
        earSafetyResumed = false
        earSafetyHandler.removeCallbacks(earSafetyTick)
        super.onPause()
    }

    override fun onCreateRecyclerView(
        inflater: LayoutInflater,
        parent: ViewGroup,
        savedInstanceState: Bundle?,
    ): RecyclerView {
        return super.onCreateRecyclerView(inflater, parent, savedInstanceState).apply {
            itemAnimator = null // Fix to prevent RecyclerView crash if group is toggled rapidly
            isNestedScrollingEnabled = false

            this@PreferenceGroupFragment.recyclerView = this
        }
    }

    override fun onCreateAdapter(preferenceScreen: PreferenceScreen): RecyclerView.Adapter<*> {
        return RoundedRipplePreferenceGroupAdapter(preferenceScreen)
    }

    override fun onDestroy() {
        convolverStatusUpdater = null
        convolverAutoEqTuneUpdater = null
        hearingMatchUpdater = null
        earSafetyStatusUpdater = null
        earSafetyStatusPref = null
        earSafetySnapshotJob?.cancel()
        earSafetySnapshotJob = null
        earSafetyHandler.removeCallbacks(earSafetyTick)
        super.onDestroy()
        requireContext().unregisterLocalReceiver(receiver)
        prefsApp.unregisterOnSharedPreferenceChangeListener(listenerApp)
        preferenceManager.sharedPreferences?.unregisterOnSharedPreferenceChangeListener(listener)
    }

    @Suppress("DEPRECATION")
    override fun onDisplayPreferenceDialog(preference: Preference) {
        when (preference) {
            is EqualizerPreference -> {
                val dialogFragment = EqualizerDialogFragment.newInstance(preference.key)
                dialogFragment.setTargetFragment(this, 0)
                dialogFragment.show(parentFragmentManager, null)
            }
            is CompanderPreference -> {
                val dialogFragment = CompanderDialogFragment.newInstance(preference.key)
                dialogFragment.setTargetFragment(this, 0)
                dialogFragment.show(parentFragmentManager, null)
            }
            is FileLibraryPreference -> {
                val dialogFragment = FileLibraryDialogFragment.newInstance(preference.key)
                dialogFragment.setTargetFragment(this, 0)
                dialogFragment.show(parentFragmentManager, null)
            }
            else -> super.onDisplayPreferenceDialog(preference)
        }
    }

    companion object {
        private const val BUNDLE_PREF_NAME = "preferencesName"
        private const val BUNDLE_XML_RES = "preferencesXmlRes"

        fun newInstance(preferencesName: String?, @XmlRes preferencesXmlRes: Int): PreferenceGroupFragment {
            return PreferenceGroupFragment().apply {
                arguments = Bundle().apply {
                    putString(BUNDLE_PREF_NAME, preferencesName)
                    putInt(BUNDLE_XML_RES, preferencesXmlRes)
                }
            }
        }

        fun cloneInstance(fragment: PreferenceGroupFragment): PreferenceGroupFragment {
            return fragment.requireArguments().let { args ->
                 newInstance(args.getString(BUNDLE_PREF_NAME), args.getInt(BUNDLE_XML_RES))
            }
        }
    }
}
