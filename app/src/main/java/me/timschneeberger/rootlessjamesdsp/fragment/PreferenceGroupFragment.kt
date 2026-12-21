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
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.XmlRes
import androidx.appcompat.app.AlertDialog
import androidx.lifecycle.lifecycleScope
import com.google.android.material.dialog.MaterialAlertDialogBuilder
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
import me.timschneeberger.rootlessjamesdsp.service.RootlessAudioProcessorService
import me.timschneeberger.rootlessjamesdsp.utils.AudioSampleRateDetector
import me.timschneeberger.rootlessjamesdsp.utils.AutoEqImpulseGenerator
import me.timschneeberger.rootlessjamesdsp.utils.ConvolverSampleRateFiles
import me.timschneeberger.rootlessjamesdsp.utils.Constants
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

        val ctx = context ?: return@registerForActivityResult
        val externalRoot = ctx.getExternalFilesDir(null) ?: return@registerForActivityResult
        val convolverDir = File(externalRoot, "Convolver")
        val targetRate = (reportedProcessingSampleRate
            ?: (ctx.applicationContext as MainApplication).engineSampleRate.roundToInt())
            .takeIf { it in 44100..48000 } ?: 48000

        fun applyAutoEq(bassDb: Double, trebleDb: Double) {
            ctx.toast(getString(R.string.convolver_autoeq_generating), false)
            lifecycleScope.launch {
                val savedFile = withContext(Dispatchers.IO) {
                    AutoEqImpulseGenerator.generateAndSaveWav(
                        convolverDir = convolverDir,
                        profileName = name,
                        profileSource = source,
                        graphicEqString = profile,
                        sampleRate = targetRate,
                        bassShelfDb = bassDb,
                        trebleShelfDb = trebleDb,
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
                requireContext().toast(
                    getString(R.string.convolver_autoeq_applied, savedFile.nameWithoutExtension),
                    false
                )
            }
        }

        // Offer optional Warmth (bass shelf) & Air (treble shelf) baked directly into the synthesized IR
        val box = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(22.dpToPx, 10.dpToPx, 22.dpToPx, 4.dpToPx)
        }
        val subtitle = TextView(ctx).apply {
            text = getString(R.string.convolver_autoeq_tune_subtitle)
            textSize = 13f
            setPadding(0, 0, 0, 12.dpToPx)
        }
        box.addView(subtitle)

        fun addShelfSlider(labelRes: Int, minVal: Float, maxVal: Float): Slider {
            val header = LinearLayout(ctx).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            val titleTv = TextView(ctx).apply {
                text = getString(labelRes)
                textSize = 14f
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            }
            val valTv = TextView(ctx).apply {
                text = "0.0 dB"
                textSize = 13f
                typeface = android.graphics.Typeface.MONOSPACE
            }
            header.addView(titleTv)
            header.addView(valTv)
            box.addView(header)

            val slider = Slider(ctx).apply {
                valueFrom = minVal
                valueTo = maxVal
                stepSize = 0.5f
                value = 0f
                addOnChangeListener { _, v, _ ->
                    valTv.text = String.format(Locale.ENGLISH, "%+.1f dB", v)
                }
            }
            box.addView(slider)
            return slider
        }

        val bassSlider = addShelfSlider(R.string.convolver_autoeq_tune_warmth, -6f, 6f)
        val trebleSlider = addShelfSlider(R.string.convolver_autoeq_tune_air, -4f, 4f)

        MaterialAlertDialogBuilder(ctx)
            .setTitle(getString(R.string.convolver_autoeq_tune_title, name.ifBlank { "AutoEQ" }))
            .setView(box)
            .setPositiveButton(R.string.convolver_autoeq_tune_apply) { _, _ ->
                applyAutoEq(bassSlider.value.toDouble(), trebleSlider.value.toDouble())
            }
            .setNeutralButton(R.string.convolver_autoeq_tune_flat) { _, _ ->
                applyAutoEq(0.0, 0.0)
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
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
            when(intent?.action) {
                Constants.ACTION_PRESET_LOADED -> {
                    val id = this@PreferenceGroupFragment.id
                    Timber.d("Reloading group fragment for ${this@PreferenceGroupFragment.preferenceManager.sharedPreferencesName}")
                    (requireParentFragment() as DspFragment).restartFragment(id, cloneInstance(this@PreferenceGroupFragment))
                }
                Constants.ACTION_REPORT_SAMPLE_RATE -> {
                    reportedProcessingSampleRate = intent
                        .getFloatExtra(Constants.EXTRA_SAMPLE_RATE, 0f)
                        .roundToInt()
                    convolverStatusUpdater?.invoke()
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
        })

        when(args.getInt(BUNDLE_XML_RES)) {
            R.xml.dsp_convolver_preferences -> {
                setupConvolverSampleRateFiles()
                findPreference<Preference>(getString(R.string.key_convolver_autoeq))?.setOnPreferenceClickListener {
                    convolverAutoEqLauncher.launch(Intent(requireContext(), AeqSelectorActivity::class.java))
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
        val processingPreference = findPreference<Preference>(
            getString(R.string.key_convolver_processing_rate)
        ) ?: return
        val sharedPreferences = preferenceManager.sharedPreferences ?: return
        val assignmentKey = getString(R.string.key_convolver_sample_rate_files)

        fun assignments() = ConvolverSampleRateFiles.decode(
            sharedPreferences.getString(assignmentKey, "").orEmpty()
        )

        fun processingRate(): Int = reportedProcessingSampleRate
            ?: (requireActivity().application as MainApplication).engineSampleRate.roundToInt()

        fun selectedImpulseResponse(rate: Int): String {
            if (!sharedPreferences.getBoolean(getString(R.string.key_convolver_enable), false)) {
                return getString(R.string.convolver_sample_rate_disabled)
            }

            val fallbackFile = filePreference.value.orEmpty()
            val mappedFile = ConvolverSampleRateFiles.resolve(
                sharedPreferences.getString(assignmentKey, "").orEmpty(),
                rate,
                fallbackFile,
            )
            val selectedFile = mappedFile.takeIf {
                File(FileLibraryPreference.createFullPathCompat(requireContext(), it)).isFile
            } ?: fallbackFile
            return selectedFile.takeIf(String::isNotBlank)
                ?.let { File(it).nameWithoutExtension }
                ?: getString(R.string.convolver_sample_rate_no_file)
        }

        fun updateSummary() {
            val count = assignments().size
            val rate = processingRate()
            processingPreference.summary = if (rate > 0) {
                getString(
                    R.string.convolver_processing_rate_status,
                    ConvolverSampleRateFiles.formatKilohertz(rate),
                    selectedImpulseResponse(rate),
                )
            } else {
                getString(R.string.convolver_sample_rate_processing_inactive)
            }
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

            AlertDialog.Builder(requireContext())
                .setTitle(R.string.convolver_sample_rate_files)
                .setItems(rateLabels) { _, rateIndex ->
                    val rate = sampleRates[rateIndex]
                    val choices = arrayOf(getString(R.string.convolver_sample_rate_use_default)) +
                        filePreference.entries.map(CharSequence::toString)

                    AlertDialog.Builder(requireContext())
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
        if (isEarSafetyPollingAllowed()) {
            earSafetyStatusUpdater?.invoke()
            updateEarSafetyPolling()
        }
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
