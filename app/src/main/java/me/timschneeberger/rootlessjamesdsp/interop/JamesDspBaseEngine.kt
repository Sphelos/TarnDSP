package me.timschneeberger.rootlessjamesdsp.interop

import android.content.Context
import android.content.Intent
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import me.timschneeberger.rootlessjamesdsp.R
import me.timschneeberger.rootlessjamesdsp.interop.structure.EelVmVariable
import me.timschneeberger.rootlessjamesdsp.model.ParametricEqBandList
import me.timschneeberger.rootlessjamesdsp.model.ProcessorMessage
import me.timschneeberger.rootlessjamesdsp.preference.FileLibraryPreference
import me.timschneeberger.rootlessjamesdsp.utils.BiquadUtils
import me.timschneeberger.rootlessjamesdsp.utils.ConvolverSampleRateFiles
import me.timschneeberger.rootlessjamesdsp.utils.Constants
import me.timschneeberger.rootlessjamesdsp.utils.extensions.ContextExtensions.sendLocalBroadcast
import timber.log.Timber
import java.io.File
import java.io.FileNotFoundException
import java.io.FileReader

abstract class JamesDspBaseEngine(val context: Context, val callbacks: JamesDspWrapper.JamesDspCallbacks? = null) : AutoCloseable {
    abstract var enabled: Boolean
    open var sampleRate: Float = 0.0f
        set(value) {
            field = value
            reportSampleRate(value)
        }

    private val syncScope = CoroutineScope(Dispatchers.IO)
    private val syncMutex = Mutex()
    protected val cache = PreferenceCache(context)

    override fun close() {
        Timber.d("Closing engine")
        reportSampleRate(0f)
        syncScope.cancel()
    }

    open fun syncWithPreferences(forceUpdateNamespaces: Array<String>? = null) {
        syncScope.launch {
            syncWithPreferencesAsync(forceUpdateNamespaces)
        }
    }

    fun clearCache() {
        cache.clear()
    }

    private fun reportSampleRate(value: Float) {
        context.sendLocalBroadcast(Intent(Constants.ACTION_REPORT_SAMPLE_RATE).apply {
            putExtra(Constants.EXTRA_SAMPLE_RATE, value)
        })
    }

    private suspend fun syncWithPreferencesAsync(forceUpdateNamespaces: Array<String>? = null) {
        Timber.d("Synchronizing with preferences... (forced: %s)", forceUpdateNamespaces?.joinToString(";") { it })

        syncMutex.withLock {
            cache.select(Constants.PREF_OUTPUT)
            val outputPostGain = cache.get(R.string.key_output_postgain, 0f)
            val limiterThreshold = cache.get(R.string.key_limiter_threshold, -0.1f)
            val limiterRelease = cache.get(R.string.key_limiter_release, 60f)
            val limiterTruePeak = cache.get(R.string.key_limiter_true_peak, true)

            cache.select(Constants.PREF_LOUDNESS)
            val loudnessEnabled = cache.get(R.string.key_loudness_enable, false)
            val loudnessStrength = cache.get(R.string.key_loudness_strength, 75f) / 100.0
            val loudnessRefSpl = cache.get(R.string.key_loudness_reference_spl, 80f).toDouble()

            cache.select(Constants.PREF_EAR_SAFETY)
            val earSafetyEnabled = cache.get(R.string.key_earsafety_enable, false)
            val earSafetyMode = cache.get(R.string.key_earsafety_mode, "1").toIntOrNull() ?: 1
            val earSafetyAutoGuard = earSafetyMode == 2
            val earSafetySpikeGuard = cache.get(R.string.key_earsafety_spike_guard, true)
            val earSafetyMaxSpl = cache.get(R.string.key_earsafety_max_spl, 100f).toDouble()
            val earSafetyCeilingDba = cache.get(R.string.key_earsafety_ceiling_dba, 82f).toDouble()

            cache.select(Constants.PREF_COMPANDER)
            val compEnabled = cache.get(R.string.key_compander_enable, false)
            val compTimeConst = cache.get(R.string.key_compander_timeconstant, 0.22f)
            val compGranularity = cache.get(R.string.key_compander_granularity, 2f).toInt()
            val compTfTransforms = cache.get(R.string.key_compander_tftransforms, "0").toInt()
            val compResponse = cache.get(R.string.key_compander_response, "95.0;200.0;400.0;800.0;1600.0;3400.0;7500.0;0;0;0;0;0;0;0")

            cache.select(Constants.PREF_BASS)
            val bassEnabled = cache.get(R.string.key_bass_enable, false)
            val bassMaxGain = cache.get(R.string.key_bass_max_gain, 5f)
            val virtualBassEnabled = cache.get(R.string.key_bass_virtual_enable, false)
            val virtualBassStrength = cache.get(R.string.key_bass_virtual_strength, 25f)
            val virtualBassCutoff = cache.get(R.string.key_bass_virtual_cutoff, 85f)

            cache.select(Constants.PREF_EQ)
            val eqEnabled = cache.get(R.string.key_eq_enable, false)
            val eqFilterType = cache.get(R.string.key_eq_filter_type, "0").toInt()
            val eqInterpolationMode = cache.get(R.string.key_eq_interpolation, "0").toInt()
            val eqBands = cache.get(R.string.key_eq_bands, Constants.DEFAULT_EQ)

            cache.select(Constants.PREF_GEQ)
            val geqEnabled = cache.get(R.string.key_geq_enable, false)
            val geqBands = cache.get(R.string.key_geq_nodes, Constants.DEFAULT_GEQ_INTERNAL)

            cache.select(Constants.PREF_PEQ)
            val peqEnabled = cache.get(R.string.key_peq_enable, false)
            val peqBandsStr = cache.get(R.string.key_peq_bands, Constants.DEFAULT_PEQ)
            val peqPreamp = cache.get(R.string.key_peq_preamp, 0f)
            val hmEnabled = cache.get(R.string.key_hearing_match_enable, false)
            val hmStrength = cache.get(R.string.key_hearing_match_strength, 50f)
            val hmLeftStr = cache.get(R.string.key_hearing_match_left_db, "0,0,0,0,0")
            val hmRightStr = cache.get(R.string.key_hearing_match_right_db, "0,0,0,0,0")

            cache.select(Constants.PREF_REVERB)
            val reverbEnabled = cache.get(R.string.key_reverb_enable, false)
            val reverbPreset = cache.get(R.string.key_reverb_preset, "0").toInt()

            cache.select(Constants.PREF_STEREOWIDE)
            val swEnabled = cache.get(R.string.key_stereowide_enable, false)
            val swMode = cache.get(R.string.key_stereowide_mode, 60f)

            cache.select(Constants.PREF_CROSSFEED)
            val crossfeedEnabled = cache.get(R.string.key_crossfeed_enable, false)
            val crossfeedMode = cache.get(R.string.key_crossfeed_mode, "0").toInt()

            cache.select(Constants.PREF_TUBE)
            val tubeEnabled = cache.get(R.string.key_tube_enable, false)
            val tubeDrive = cache.get(R.string.key_tube_drive, 2f)

            cache.select(Constants.PREF_DDC)
            val ddcEnabled = cache.get(R.string.key_ddc_enable, false)
            val ddcFile = cache.get(R.string.key_ddc_file, "")

            cache.select(Constants.PREF_LIVEPROG)
            val liveProgEnabled = cache.get(R.string.key_liveprog_enable, false)
            val liveprogFile = cache.get(R.string.key_liveprog_file, "")

            cache.select(Constants.PREF_CONVOLVER)
            val convolverEnabled = cache.get(R.string.key_convolver_enable, false)
            val convolverFile = cache.get(R.string.key_convolver_file, "")
            val convolverSampleRateFiles = cache.get(R.string.key_convolver_sample_rate_files, "")
            val convolverAdvImp = cache.get(R.string.key_convolver_adv_imp, Constants.DEFAULT_CONVOLVER_ADVIMP)
            val convolverMode = cache.get(R.string.key_convolver_mode, "0").toInt()

            val targets = cache.changedNamespaces.toTypedArray() + (forceUpdateNamespaces ?: arrayOf())
            targets.forEach {
                Timber.i("Committing new changes in namespace '$it'")

                val result = when (it) {
                    Constants.PREF_OUTPUT -> setOutputControl(limiterThreshold, limiterRelease, outputPostGain) and setLimiterTruePeak(limiterTruePeak)
                    Constants.PREF_LOUDNESS -> setDynamicLoudness(loudnessEnabled, loudnessRefSpl, loudnessStrength)
                    Constants.PREF_EAR_SAFETY -> setEarSafety(
                        earSafetyEnabled,
                        earSafetyAutoGuard,
                        earSafetySpikeGuard,
                        earSafetyMaxSpl,
                        earSafetyCeilingDba,
                    )
                    Constants.PREF_COMPANDER -> setCompander(compEnabled, compTimeConst, compGranularity, compTfTransforms, compResponse)
                    Constants.PREF_BASS -> {
                        val classicOk = setBassBoost(bassEnabled && bassMaxGain > 0.05f, bassMaxGain)
                        val vbOk = setVirtualBass(
                            bassEnabled && virtualBassEnabled,
                            (virtualBassStrength / 100f).coerceIn(0f, 1f),
                            virtualBassCutoff.coerceIn(60f, 110f),
                        )
                        classicOk and vbOk
                    }
                    Constants.PREF_EQ -> setMultiEqualizer(eqEnabled, eqFilterType, eqInterpolationMode, eqBands)
                    Constants.PREF_GEQ -> if (supportsNativeParametricEq()) {
                        setGraphicEq(geqEnabled, geqBands)
                    } else {
                        setGraphicEqCombined(geqEnabled, geqBands, peqEnabled, peqBandsStr, peqPreamp)
                    }
                    Constants.PREF_PEQ -> {
                        val peqOk = if (supportsNativeParametricEq()) {
                            setParametricEq(peqEnabled, peqBandsStr, peqPreamp)
                        } else {
                            setGraphicEqCombined(geqEnabled, geqBands, peqEnabled, peqBandsStr, peqPreamp)
                        }
                        val hmOk = setHearingMatch(
                            peqEnabled && hmEnabled,
                            (hmStrength / 100f).coerceIn(0f, 1f),
                            parseHearingMatchOffsets(hmLeftStr),
                            parseHearingMatchOffsets(hmRightStr),
                        )
                        peqOk and hmOk
                    }
                    Constants.PREF_REVERB -> setReverb(reverbEnabled, reverbPreset)
                    Constants.PREF_STEREOWIDE -> setStereoEnhancement(swEnabled, swMode)
                    Constants.PREF_CROSSFEED -> setCrossfeed(crossfeedEnabled, crossfeedMode)
                    Constants.PREF_TUBE -> setVacuumTube(tubeEnabled, tubeDrive)
                    Constants.PREF_DDC -> setVdc(ddcEnabled, ddcFile)
                    Constants.PREF_LIVEPROG -> setLiveprog(liveProgEnabled, liveprogFile)
                    Constants.PREF_CONVOLVER -> {
                        val mappedFile = ConvolverSampleRateFiles.resolve(
                            convolverSampleRateFiles,
                            sampleRate.toInt(),
                            convolverFile,
                        )
                        val selectedFile = mappedFile.takeIf {
                            File(FileLibraryPreference.createFullPathCompat(context, it)).isFile
                        } ?: convolverFile
                        setConvolver(convolverEnabled, selectedFile, convolverMode, convolverAdvImp)
                    }
                    else -> true
                }

                if(!result) {
                    Timber.e("Failed to apply $it")
                }
            }

            cache.markChangesAsCommitted()
            Timber.i("Preferences synchronized")
        }
    }

    fun setMultiEqualizer(enable: Boolean, filterType: Int, interpolationMode: Int, bands: String): Boolean
    {
        val doubleArray = DoubleArray(30)
        val array = bands.split(";")
        for((i, str) in array.withIndex())
        {
            val number = str.toDoubleOrNull()
            if(number == null) {
                Timber.e("setFirEqualizer: malformed EQ string")
                return false
            }
            doubleArray[i] = number
        }

        return setMultiEqualizerInternal(enable, filterType, interpolationMode, doubleArray)
    }

    fun setCompander(enable: Boolean, timeConstant: Float, granularity: Int, tfTransforms: Int, bands: String): Boolean
    {
        val doubleArray = DoubleArray(14)
        val array = bands.split(";")
        for((i, str) in array.withIndex())
        {
            val number = str.toDoubleOrNull()
            if(number == null) {
                Timber.e("setCompander: malformed string")
                return false
            }
            doubleArray[i] = number
        }

        return setCompanderInternal(enable, timeConstant, granularity, tfTransforms, doubleArray)
    }

    fun setVdc(enable: Boolean, vdcPath: String): Boolean
    {
        if (!enable) {
            return setVdcInternal(false, "")
        }
        val fullPath = FileLibraryPreference.createFullPathCompat(context, vdcPath)

        if(!File(fullPath).exists() || File(fullPath).isDirectory) {
            Timber.w("setVdc: file does not exist")
            setVdcInternal(false, "")
            return true /* non-critical */
        }

        return safeFileReader(fullPath)?.use {
            setVdcInternal(enable, it.readText())
        } ?: false
    }

    fun setConvolver(enable: Boolean, impulseResponsePath: String, optimizationMode: Int, waveEditStr: String): Boolean
    {
        if (!enable) {
            return setConvolverInternal(false, FloatArray(0), 0, 0, 0, sampleRate.toInt())
        }
        val path = FileLibraryPreference.createFullPathCompat(context, impulseResponsePath)
        val targetSampleRate = sampleRate.toInt()

        // Handle disabled state before everything else
        if(!enable || !File(path).exists() || File(path).isDirectory) {
            setConvolverInternal(false, FloatArray(0), 0, 0, 0, targetSampleRate)
            return true
        }

        val advConv = waveEditStr.split(";")
        val advSetting = IntArray(6)
        advSetting.fill(0)
        advSetting[0] = -80
        advSetting[1] = -100
        try
        {
            if (advConv.size == 6)
            {
                for (i in advConv.indices) advSetting[i] = Integer.valueOf(advConv[i])
            }
            else {
                Timber.w("setConvolver: AdvImp setting has the wrong size (${advConv.size})")
                callbacks?.onConvolverParseError(ProcessorMessage.ConvolverErrorCode.AdvParamsInvalid)
            }
        }
        catch(ex: NumberFormatException) {
            Timber.e("setConvolver: NumberFormatException while parsing AdvImp setting. Using defaults.")
            callbacks?.onConvolverParseError(ProcessorMessage.ConvolverErrorCode.AdvParamsInvalid)
        }

        val info = IntArray(4)
        val imp = JdspImpResToolbox.ReadImpulseResponseToFloat(
            path,
            targetSampleRate,
            info,
            optimizationMode,
            advSetting
        )

        if(imp == null) {
            Timber.e("setConvolver: Failed to read IR")
            setConvolverInternal(false, FloatArray(0), 0, 0, 0, targetSampleRate)
            callbacks?.onConvolverParseError(ProcessorMessage.ConvolverErrorCode.Corrupted)
            return false
        }

        // check frame count
        if(info[1] == 0) {
            Timber.e("setConvolver: IR has no frames")
            setConvolverInternal(false, FloatArray(0), 0, 0, 0, targetSampleRate)
            callbacks?.onConvolverParseError(ProcessorMessage.ConvolverErrorCode.NoFrames)
            return false
        }

        // check if advSetting was invalid
        if(info[3] == 0) {
            Timber.w("setConvolver: advSetting was invalid")
            callbacks?.onConvolverParseError(ProcessorMessage.ConvolverErrorCode.AdvParamsInvalid)
        }

        return setConvolverInternal(true, imp, info[0], info[1], info[2], targetSampleRate)
    }

    fun setGraphicEq(enable: Boolean, bands: String): Boolean
    {
        // Sanity check
        if(!bands.contains("GraphicEQ:", true)) {
            Timber.e("setGraphicEq: malformed string")
            setGraphicEqInternal(false, "")
            return false
        }

        return setGraphicEqInternal(enable, bands)
    }

    fun setParametricEq(enable: Boolean, peqBandsStr: String, preampDb: Float = 0f): Boolean {
        val peqBands = ParametricEqBandList()
        peqBands.deserialize(peqBandsStr)
        if (!enable || peqBands.isEmpty()) {
            return setParametricEqInternal(false, 0.0, DoubleArray(0), DoubleArray(0), DoubleArray(0), IntArray(0))
        }
        val n = peqBands.size
        val freqs = DoubleArray(n) { peqBands[it].frequency }
        val gains = DoubleArray(n) { peqBands[it].gain }
        val qs = DoubleArray(n) { peqBands[it].q }
        val types = IntArray(n) { peqBands[it].filterType.code }
        return setParametricEqInternal(true, preampDb.toDouble(), freqs, gains, qs, types)
    }

    fun setGraphicEqCombined(
        geqEnabled: Boolean, geqBands: String,
        peqEnabled: Boolean, peqBandsStr: String,
        peqPreamp: Float = 0f
    ): Boolean {
        // Parse PEQ bands and compute biquad magnitude response at 512 points
        val peqBands = ParametricEqBandList()
        peqBands.deserialize(peqBandsStr)
        val hasPeqBands = peqEnabled && peqBands.isNotEmpty()
        val sr = if (sampleRate > 0f) sampleRate.toDouble() else 48000.0
        val peqResponse = if (hasPeqBands) {
            BiquadUtils.computeCombinedResponse(peqBands, numPoints = 512, sampleRate = sr)
        } else null

        val anyEnabled = geqEnabled || hasPeqBands
        if (!anyEnabled) {
            return setGraphicEqInternal(false, "")
        }

        // Apply preamp offset to PEQ response
        val preampOffset = if (hasPeqBands) peqPreamp.toDouble() else 0.0

        if (peqResponse != null && geqEnabled && geqBands.contains("GraphicEQ:", true)) {
            // Both PEQ and GEQ enabled: merge magnitudes
            val combined = mergeGeqWithPeq(geqBands, peqResponse, preampOffset)
            return setGraphicEqInternal(true, combined)
        } else if (peqResponse != null) {
            // Only PEQ enabled
            val peqString = BiquadUtils.toGraphicEqString(peqResponse, preampOffset)
            return setGraphicEqInternal(true, peqString)
        } else if (geqEnabled) {
            // Only GEQ enabled
            return setGraphicEq(geqEnabled, geqBands)
        }

        return setGraphicEqInternal(false, "")
    }

    private fun mergeGeqWithPeq(
        geqBands: String,
        peqResponse: List<Pair<Double, Double>>,
        preampOffset: Double = 0.0
    ): String {
        // Parse GEQ nodes from "GraphicEQ: f1 g1; f2 g2; ..." string
        val geqNodes = mutableListOf<Pair<Double, Double>>()
        val content = geqBands.replace("GraphicEQ:", "").trim()
        content.split(";").map { it.trim() }.filter { it.isNotBlank() }.forEach { s ->
            val parts = s.split(" ").filter { it.isNotBlank() }
            val freq = parts.getOrNull(0)?.toDoubleOrNull()
            val gain = parts.getOrNull(1)?.toDoubleOrNull()
            if (freq != null && gain != null) {
                geqNodes.add(Pair(freq, gain))
            }
        }
        geqNodes.sortBy { it.first }

        // For each PEQ sample point, interpolate GEQ gain (log-linear) and sum
        val sb = StringBuilder("GraphicEQ: ")
        for ((peqFreq, peqGain) in peqResponse) {
            val geqGain = interpolateGeq(geqNodes, peqFreq)
            sb.append("${dfMergeFreq.format(peqFreq)} ${dfMergeGain.format(peqGain + geqGain + preampOffset)}; ")
        }

        return sb.toString()
    }

    private fun interpolateGeq(nodes: List<Pair<Double, Double>>, freq: Double): Double {
        if (nodes.isEmpty()) return 0.0
        if (freq <= nodes.first().first) return nodes.first().second
        if (freq >= nodes.last().first) return nodes.last().second

        // Find surrounding nodes and do log-linear interpolation
        for (i in 0 until nodes.size - 1) {
            val (f0, g0) = nodes[i]
            val (f1, g1) = nodes[i + 1]
            if (freq in f0..f1) {
                if (f1 <= f0) return g0
                val logF = kotlin.math.ln(freq)
                val logF0 = kotlin.math.ln(f0)
                val logF1 = kotlin.math.ln(f1)
                val t = (logF - logF0) / (logF1 - logF0)
                return g0 + t * (g1 - g0)
            }
        }
        return 0.0
    }

    fun setLiveprog(enable: Boolean, path: String): Boolean
    {
        if (!enable) {
            return setLiveprogInternal(false, "", "")
        }
        val fullPath = FileLibraryPreference.createFullPathCompat(context, path)

        if(!File(fullPath).exists() || File(fullPath).isDirectory) {
            Timber.w("setLiveprog: file does not exist")
            return setLiveprogInternal(false, "", "")
        }

        return safeFileReader(fullPath)?.use {
            val name = File(fullPath).name
            setLiveprogInternal(enable, name, it.readText())
        } ?: false
    }

    private fun safeFileReader(path: String) =
        try { FileReader(path) }
        catch (ex: FileNotFoundException) {
            /* Exception may occur when old presets created with version <1.4.3 are swapped
               between root, rootless, debug, or release builds due to path name differences. */
            Timber.w(ex)
            null
        }

    // Effect config
    abstract fun setOutputControl(threshold: Float, release: Float, postGain: Float): Boolean
    open fun setLimiterTruePeak(enable: Boolean): Boolean = true
    open fun setDynamicLoudness(enable: Boolean, referenceSpl: Double, strength: Double): Boolean = true
    open fun setDynamicLoudnessVolumeAttenuation(attenuationDb: Double) {}
    open fun setEarSafety(
        enable: Boolean,
        autoGuard: Boolean,
        spikeGuard: Boolean,
        maxSplDb: Double,
        ceilingDba: Double,
    ): Boolean = true
    open fun setEarSafetyVolume(volumeDb: Double) {}
    open fun setEarSafetySpeakerPaused(paused: Boolean) {}
    open fun getEarSafetyEstimatedDba(): Float = 0f
    open fun getEarSafetyReductionDb(): Float = 0f
    abstract fun setReverb(enable: Boolean, preset: Int): Boolean
    abstract fun setCrossfeed(enable: Boolean, mode: Int): Boolean
    abstract fun setCrossfeedCustom(enable: Boolean, fcut: Int, feed: Int): Boolean
    abstract fun setBassBoost(enable: Boolean, maxGain: Float): Boolean
    open fun setVirtualBass(enable: Boolean, strength: Float, cutoffHz: Float): Boolean = true
    open fun setHearingMatch(enable: Boolean, strength: Float, leftDb: FloatArray, rightDb: FloatArray): Boolean = true
    abstract fun setStereoEnhancement(enable: Boolean, level: Float): Boolean
    abstract fun setVacuumTube(enable: Boolean, level: Float): Boolean

    protected abstract fun setMultiEqualizerInternal(enable: Boolean, filterType: Int, interpolationMode: Int, bands: DoubleArray): Boolean
    protected abstract fun setCompanderInternal(enable: Boolean, timeConstant: Float, granularity: Int, tfTransforms: Int, bands: DoubleArray): Boolean
    protected abstract fun setVdcInternal(enable: Boolean, vdc: String): Boolean
    protected abstract fun setConvolverInternal(
        enable: Boolean,
        impulseResponse: FloatArray,
        irChannels: Int,
        irFrames: Int,
        irCrc: Int,
        irSampleRate: Int,
    ): Boolean
    protected abstract fun setGraphicEqInternal(enable: Boolean, bands: String): Boolean
    protected open fun setParametricEqInternal(
        enable: Boolean,
        preampDb: Double,
        freqs: DoubleArray,
        gains: DoubleArray,
        qs: DoubleArray,
        types: IntArray
    ): Boolean = false
    protected abstract fun setLiveprogInternal(enable: Boolean, name: String, script: String): Boolean

    // Feature support
    abstract fun supportsEelVmAccess(): Boolean
    abstract fun supportsCustomCrossfeed(): Boolean
    open fun supportsNativeParametricEq(): Boolean = false

    // EEL VM utilities
    abstract fun enumerateEelVariables(): ArrayList<EelVmVariable>
    abstract fun manipulateEelVariable(name: String, value: Float): Boolean
    abstract fun freezeLiveprogExecution(freeze: Boolean)

    protected inner class DummyCallbacks : JamesDspWrapper.JamesDspCallbacks
    {
        override fun onLiveprogOutput(message: String) {}
        override fun onLiveprogExec(id: String) {}
        override fun onLiveprogResult(resultCode: Int, id: String, errorMessage: String?) {}
        override fun onVdcParseError() {}
        override fun onConvolverParseError(errorCode: ProcessorMessage.ConvolverErrorCode) {}
    }

    companion object {
        private val dfMergeFreq = java.text.DecimalFormat("0.00", java.text.DecimalFormatSymbols.getInstance(java.util.Locale.ENGLISH))
        private val dfMergeGain = java.text.DecimalFormat("0.000000", java.text.DecimalFormatSymbols.getInstance(java.util.Locale.ENGLISH))

        fun parseHearingMatchOffsets(raw: String?): FloatArray {
            val out = FloatArray(5)
            if (raw.isNullOrBlank()) return out
            raw.split(',').forEachIndexed { idx, token ->
                if (idx < out.size) {
                    val v = token.trim().toFloatOrNull() ?: 0f
                    out[idx] = if (v.isFinite()) v.coerceIn(0f, 8f) else 0f
                }
            }
            return out
        }
    }
}
