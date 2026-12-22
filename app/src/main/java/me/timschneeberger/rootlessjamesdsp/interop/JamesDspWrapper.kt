package me.timschneeberger.rootlessjamesdsp.interop

import me.timschneeberger.rootlessjamesdsp.interop.structure.EelVmVariable
import me.timschneeberger.rootlessjamesdsp.model.ProcessorMessage
import java.nio.ByteBuffer

typealias JamesDspHandle = Long

object JamesDspWrapper {
    // Memory management
    external fun alloc(callbacks: JamesDspCallbacks): JamesDspHandle
    external fun free(self: JamesDspHandle)
    external fun isHandleValid(self: JamesDspHandle): Boolean

    // Benchmarking
    external fun getBenchmarkSize(): Int
    external fun runBenchmark(c0: DoubleArray, c1: DoubleArray)
    external fun loadBenchmark(c0: DoubleArray, c1: DoubleArray)

    // Processing (interleaved)
    external fun processInt16(self: JamesDspHandle, input: ShortArray, output: ShortArray, offset: Int = -1, length: Int = -1)
    external fun processInt8U24(self: JamesDspHandle, input: IntArray): IntArray
    external fun processInt24Packed(self: JamesDspHandle, input: BooleanArray): BooleanArray
    external fun processInt32(self: JamesDspHandle, input: IntArray, output: IntArray, offset: Int = -1, length: Int = -1)
    external fun processFloat(self: JamesDspHandle, input: FloatArray, output: FloatArray, offset: Int = -1, length: Int = -1)
    external fun processFloatDirect(self: JamesDspHandle, input: ByteBuffer, output: ByteBuffer, frames: Int)
    external fun processInt16Direct(self: JamesDspHandle, input: ByteBuffer, output: ByteBuffer, frames: Int)
    external fun getLimiterGainReductionDb(self: JamesDspHandle): Float

    // Engine config
    external fun setSamplingRate(self: JamesDspHandle, sampleRate: Float, forceRefresh: Boolean)

    // Effect config
    external fun setLimiter(self: JamesDspHandle, threshold: Float, release: Float): Boolean
    external fun setLimiterTruePeak(self: JamesDspHandle, enable: Boolean): Boolean
    external fun setPostGain(self: JamesDspHandle, postGain: Float): Boolean
    external fun setDynamicLoudness(self: JamesDspHandle, enable: Boolean, referenceSpl: Double, strength: Double): Boolean
    external fun setDynamicLoudnessVolumeAttenuation(self: JamesDspHandle, attenuationDb: Double)
    external fun setEarSafety(
        self: JamesDspHandle,
        enable: Boolean,
        autoGuard: Boolean,
        spikeGuard: Boolean,
        maxSplDb: Double,
        ceilingDba: Double,
    ): Boolean
    external fun setEarSafetyVolume(self: JamesDspHandle, volumeDb: Double)
    external fun setEarSafetySpeakerPaused(self: JamesDspHandle, paused: Boolean)
    external fun getEarSafetyEstimatedDba(self: JamesDspHandle): Float
    external fun getEarSafetyReductionDb(self: JamesDspHandle): Float
    external fun setMultiEqualizer(self: JamesDspHandle, enable: Boolean, filterType: Int, interpolationMode: Int, bands: DoubleArray): Boolean
    external fun setVdc(self: JamesDspHandle, enable: Boolean, vdcContents: String): Boolean
    external fun setCompander(self: JamesDspHandle, enable: Boolean, timeConstant: Float, granularity: Int, tfResolution: Int, bands: DoubleArray): Boolean
    external fun setReverb(self: JamesDspHandle, enable: Boolean, preset: Int): Boolean
    external fun setConvolver(self: JamesDspHandle, enable: Boolean, impulseResponse: FloatArray, irChannels: Int, irFrames: Int): Boolean
    external fun setGraphicEq(self: JamesDspHandle, enable: Boolean, graphicEq: String): Boolean
    external fun setParametricEq(
        self: JamesDspHandle,
        enable: Boolean,
        preampDb: Double,
        freqs: DoubleArray,
        gains: DoubleArray,
        qs: DoubleArray,
        types: IntArray
    ): Boolean
    external fun loadHrtfBlobs(shortFlac: ByteArray, longFlac: ByteArray): Boolean
    external fun setCrossfeed(self: JamesDspHandle, enable: Boolean, mode: Int, customFcut: Int, customFeed: Int): Boolean
    external fun setBassBoost(self: JamesDspHandle, enable: Boolean, maxGain: Float): Boolean
    external fun setVirtualBass(self: JamesDspHandle, enable: Boolean, strength: Float, cutoffHz: Float): Boolean
    external fun setHearingMatch(self: JamesDspHandle, enable: Boolean, strength: Float, leftDb: FloatArray, rightDb: FloatArray): Boolean
    external fun setStereoEnhancement(self: JamesDspHandle, enable: Boolean, level: Float): Boolean
    external fun setVacuumTube(self: JamesDspHandle, enable: Boolean, level: Float): Boolean
    external fun setLiveprog(self: JamesDspHandle, enable: Boolean, id: String, liveprogContent: String): Boolean

    // EEL VM utilities
    external fun enumerateEelVariables(self: JamesDspHandle): ArrayList<EelVmVariable>
    external fun manipulateEelVariable(self: JamesDspHandle, name: String, value: Float): Boolean
    external fun freezeLiveprogExecution(self: JamesDspHandle, freeze: Boolean)
    external fun eelErrorCodeToString(errorCode: Int): String

    // Callbacks
    interface JamesDspCallbacks
    {
        fun onLiveprogOutput(message: String)
        fun onLiveprogExec(id: String)
        fun onLiveprogResult(resultCode: Int, id: String, errorMessage: String?)
        fun onVdcParseError()
        fun onConvolverParseError(errorCode: ProcessorMessage.ConvolverErrorCode)
    }

    init
    {
        System.loadLibrary("jamesdsp-wrapper")
    }
}