package me.timschneeberger.rootlessjamesdsp.interop

import android.content.Context
import android.content.Intent
import me.timschneeberger.rootlessjamesdsp.interop.structure.EelVmVariable
import me.timschneeberger.rootlessjamesdsp.utils.Constants
import me.timschneeberger.rootlessjamesdsp.utils.extensions.ContextExtensions.sendLocalBroadcast
import timber.log.Timber
import java.nio.ByteBuffer

class JamesDspLocalEngine(context: Context, callbacks: JamesDspWrapper.JamesDspCallbacks? = null) : JamesDspBaseEngine(context, callbacks) {
    var handle: JamesDspHandle = JamesDspWrapper.alloc(callbacks ?: DummyCallbacks())

    override var sampleRate: Float
        set(value) {
            super.sampleRate = value
            JamesDspWrapper.setSamplingRate(handle, value, false)
            context.sendLocalBroadcast(Intent(Constants.ACTION_SAMPLE_RATE_UPDATED))
        }
        get() = super.sampleRate
    @Volatile
    override var enabled: Boolean = true

    init {
        if(BenchmarkManager.hasBenchmarksCached())
            BenchmarkManager.loadBenchmarksFromCache()
    }

    override fun close() {
        super.close()
        val oldHandle = handle
        handle = 0

        if (oldHandle != 0L) {
            JamesDspWrapper.free(oldHandle)
            Timber.d("Handle $oldHandle has been freed")
        }
    }

    // Zero-copy direct ByteBuffer processing
    fun processFloatDirect(input: ByteBuffer, output: ByteBuffer, frames: Int, forceProcess: Boolean = false): Boolean {
        val h = handle
        if ((!enabled && !forceProcess) || h == 0L || frames <= 0) {
            return false
        }
        JamesDspWrapper.processFloatDirect(h, input, output, frames)
        return true
    }

    fun processInt16Direct(input: ByteBuffer, output: ByteBuffer, frames: Int, forceProcess: Boolean = false): Boolean {
        val h = handle
        if ((!enabled && !forceProcess) || h == 0L || frames <= 0) {
            return false
        }
        JamesDspWrapper.processInt16Direct(h, input, output, frames)
        return true
    }

    fun getLimiterGainReductionDb(): Float {
        val h = handle
        if (!enabled || h == 0L) return 0f
        return JamesDspWrapper.getLimiterGainReductionDb(h)
    }

    // Processing
    fun processInt16(input: ShortArray, output: ShortArray, offset: Int = -1, length: Int = -1)
    {
        if(!enabled || handle == 0L)
        {
            if(offset < 0 && length < 0) {
                input.copyInto(output)
            }
            else {
                input.copyInto(output, 0, offset, offset + length)
            }
        }
        else {
            JamesDspWrapper.processInt16(handle, input, output, offset, length)
        }
    }

    fun processInt32(input: IntArray, output: IntArray, offset: Int = -1, length: Int = -1)
    {
        if(!enabled || handle == 0L)
        {
            if(offset < 0 && length < 0) {
                input.copyInto(output)
            }
            else {
                input.copyInto(output, 0, offset, offset + length)
            }
        }
        else {
            JamesDspWrapper.processInt32(handle, input, output, offset, length)
        }
    }

    fun processFloat(input: FloatArray, output: FloatArray, offset: Int = -1, length: Int = -1)
    {
        if(!enabled || handle == 0L)
        {
            if(offset < 0 && length < 0) {
                input.copyInto(output)
            }
            else {
                input.copyInto(output, 0, offset, offset + length)
            }
        }
        else {
            JamesDspWrapper.processFloat(handle, input, output, offset, length)
        }
    }

    // Effect config
    override fun setOutputControl(threshold: Float, release: Float, postGain: Float): Boolean {
        return JamesDspWrapper.setLimiter(handle, threshold, release) and JamesDspWrapper.setPostGain(handle, postGain)
    }

    override fun setLimiterTruePeak(enable: Boolean): Boolean {
        return JamesDspWrapper.setLimiterTruePeak(handle, enable)
    }

    override fun setDynamicLoudness(enable: Boolean, referenceSpl: Double, strength: Double): Boolean {
        return JamesDspWrapper.setDynamicLoudness(handle, enable, referenceSpl, strength)
    }

    override fun setDynamicLoudnessVolumeAttenuation(attenuationDb: Double) {
        val h = handle
        if (h != 0L) {
            JamesDspWrapper.setDynamicLoudnessVolumeAttenuation(h, attenuationDb)
        }
    }

    override fun setEarSafety(
        enable: Boolean,
        autoGuard: Boolean,
        spikeGuard: Boolean,
        maxSplDb: Double,
        ceilingDba: Double,
    ): Boolean {
        val h = handle
        if (h == 0L) return false
        return JamesDspWrapper.setEarSafety(h, enable, autoGuard, spikeGuard, maxSplDb, ceilingDba)
    }

    override fun setEarSafetyVolume(volumeDb: Double) {
        val h = handle
        if (h != 0L) {
            JamesDspWrapper.setEarSafetyVolume(h, volumeDb)
        }
    }

    override fun setEarSafetySpeakerPaused(paused: Boolean) {
        val h = handle
        if (h != 0L) {
            JamesDspWrapper.setEarSafetySpeakerPaused(h, paused)
        }
    }

    override fun getEarSafetyEstimatedDba(): Float {
        val h = handle
        if (!enabled || h == 0L) return 0f
        return JamesDspWrapper.getEarSafetyEstimatedDba(h)
    }

    override fun getEarSafetyReductionDb(): Float {
        val h = handle
        if (!enabled || h == 0L) return 0f
        return JamesDspWrapper.getEarSafetyReductionDb(h)
    }

    override fun setReverb(enable: Boolean, preset: Int): Boolean
    {
        return JamesDspWrapper.setReverb(handle, enable, preset)
    }

    override fun setCrossfeed(enable: Boolean, mode: Int): Boolean
    {
        if (enable && mode >= 2 && !hrtfBlobsLoaded) {
            synchronized(hrtfBlobLock) {
                if (!hrtfBlobsLoaded) {
                    try {
                        val shortBytes = context.assets.open("hrtf_short.flac").use { it.readBytes() }
                        val longBytes = context.assets.open("hrtf_long.flac").use { it.readBytes() }
                        if (JamesDspWrapper.loadHrtfBlobs(shortBytes, longBytes)) {
                            hrtfBlobsLoaded = true
                            Timber.i("Lazily loaded Crossfeed HRTF assets (${shortBytes.size + longBytes.size} B)")
                        }
                    } catch (ex: Exception) {
                        Timber.e(ex, "Failed to load Crossfeed HRTF assets")
                    }
                }
            }
        }
        return JamesDspWrapper.setCrossfeed(handle, enable, mode, 0, 0)
    }

    override fun setCrossfeedCustom(enable: Boolean, fcut: Int, feed: Int): Boolean
    {
        return JamesDspWrapper.setCrossfeed(handle, enable, 99, fcut, feed)
    }

    override fun setBassBoost(enable: Boolean, maxGain: Float): Boolean
    {
        return JamesDspWrapper.setBassBoost(handle, enable, maxGain)
    }

    override fun setVirtualBass(enable: Boolean, strength: Float, cutoffHz: Float): Boolean
    {
        val h = handle
        if (h == 0L) return false
        return JamesDspWrapper.setVirtualBass(h, enable, strength, cutoffHz)
    }

    override fun setHearingMatch(enable: Boolean, strength: Float, leftDb: FloatArray, rightDb: FloatArray): Boolean
    {
        val h = handle
        if (h == 0L) return false
        return JamesDspWrapper.setHearingMatch(h, enable, strength, leftDb, rightDb)
    }

    override fun setStereoEnhancement(enable: Boolean, level: Float): Boolean
    {
        return JamesDspWrapper.setStereoEnhancement(handle, enable, level)
    }

    override fun setVacuumTube(enable: Boolean, level: Float): Boolean
    {
        return JamesDspWrapper.setVacuumTube(handle, enable, level)
    }

    override fun setMultiEqualizerInternal(
        enable: Boolean,
        filterType: Int,
        interpolationMode: Int,
        bands: DoubleArray
    ): Boolean {
        return JamesDspWrapper.setMultiEqualizer(handle, enable, filterType, interpolationMode, bands)
    }

    override fun setCompanderInternal(
        enable: Boolean,
        timeConstant: Float,
        granularity: Int,
        tfTransforms: Int,
        bands: DoubleArray
    ): Boolean {
        return JamesDspWrapper.setCompander(handle, enable, timeConstant, granularity, tfTransforms, bands)
    }

    override fun setVdcInternal(enable: Boolean, vdc: String): Boolean {
        return JamesDspWrapper.setVdc(handle, enable, vdc)
    }

    override fun setConvolverInternal(
        enable: Boolean,
        impulseResponse: FloatArray,
        irChannels: Int,
        irFrames: Int,
        irCrc: Int,
        irSampleRate: Int,
    ): Boolean {
        return JamesDspWrapper.setConvolver(handle, enable, impulseResponse, irChannels, irFrames)
    }

    override fun setGraphicEqInternal(enable: Boolean, bands: String): Boolean {
        return JamesDspWrapper.setGraphicEq(handle, enable, bands)
    }

    override fun setParametricEqInternal(
        enable: Boolean,
        preampDb: Double,
        freqs: DoubleArray,
        gains: DoubleArray,
        qs: DoubleArray,
        types: IntArray
    ): Boolean {
        return JamesDspWrapper.setParametricEq(handle, enable, preampDb, freqs, gains, qs, types)
    }

    override fun setLiveprogInternal(enable: Boolean, name: String, script: String): Boolean {
        return JamesDspWrapper.setLiveprog(handle, enable, name, script)
    }

    // Feature support
    override fun supportsEelVmAccess(): Boolean { return true }
    override fun supportsCustomCrossfeed(): Boolean { return true }
    override fun supportsNativeParametricEq(): Boolean { return true }

    // EEL VM utilities
    override fun enumerateEelVariables(): ArrayList<EelVmVariable>
    {
        return JamesDspWrapper.enumerateEelVariables(handle)
    }

    override fun manipulateEelVariable(name: String, value: Float): Boolean
    {
        return JamesDspWrapper.manipulateEelVariable(handle, name, value)
    }

    override fun freezeLiveprogExecution(freeze: Boolean)
    {
        JamesDspWrapper.freezeLiveprogExecution(handle, freeze)
    }

    companion object {
        private val hrtfBlobLock = Any()
        @Volatile
        private var hrtfBlobsLoaded = false
    }
}
