#include <android/log.h>

#define TAG "JamesDspWrapper_JNI"
#include <Log.h>

#include <string>
#include <jni.h>

#include "JamesDspWrapper.h"
#include "JArrayList.h"
#include "EelVmVariable.h"

extern "C" {
#include "../EELStdOutExtension.h"
#include <jdsp_header.h>
}

// C interop
inline JamesDSPLib* cast(void* raw){
    if(raw == nullptr)
    {
        LOGE("JamesDspWrapper::cast: JamesDSPLib pointer is NULL")
    }
    return static_cast<JamesDSPLib*>(raw);
}

inline JamesDspWrapper* castWrapper(jlong raw){
    if(raw == 0)
    {
        LOGE("JamesDspWrapper::castWrapper: JamesDspWrapper pointer is NULL")
    }
    return reinterpret_cast<JamesDspWrapper*>(raw);
}

#define RETURN_IF_NULL(name, retval) \
    if(name == nullptr)      \
        return retval;

#define DECLARE_WRAPPER(retval) \
     if(self == 0L) \
        return retval; \
     auto* wrapper = castWrapper(self); \
     RETURN_IF_NULL(wrapper, retval)

#define DECLARE_DSP(retval) \
    DECLARE_WRAPPER(retval) \
    auto* dsp = cast(wrapper->dsp); \
    RETURN_IF_NULL(dsp, retval)

#define DECLARE_WRAPPER_V DECLARE_WRAPPER()
#define DECLARE_DSP_V DECLARE_DSP()
#define DECLARE_WRAPPER_B DECLARE_WRAPPER(false)
#define DECLARE_DSP_B DECLARE_DSP(false)

inline int32_t arySearch(int32_t *array, int32_t N, int32_t x)
{
    for (int32_t i = 0; i < N; i++)
    {
        if (array[i] == x)
            return i;
    }
    return -1;
}

#define FLOIDX 20000
/*inline void* GetStringForIndex(eel_string_context_state *st, float val, int32_t write)
{
    auto castedValue = (int32_t)(val + 0.5f);
    if (castedValue < FLOIDX)
        return nullptr;
    int32_t idx = arySearch(st->map, st->slot, castedValue);
    if (idx < 0)
        return nullptr;
    if (!write)
    {
        s_str *tmp = &st->m_literal_strings[idx];
        const char *s = s_str_c_str(tmp);
        return (void*)s;
    }
    else
        return (void*)&st->m_literal_strings[idx];
}*/

extern "C" JNIEXPORT jlong JNICALL
Java_me_timschneeberger_rootlessjamesdsp_interop_JamesDspWrapper_alloc(JNIEnv *env, jobject obj, jobject callback)
{
    auto* self = new JamesDspWrapper();
    self->dsp = nullptr;
    self->jvm = nullptr;
    env->GetJavaVM(&self->jvm);
    self->callbackInterface = env->NewGlobalRef(callback);
    self->env = env;

    jclass callbackClass = env->GetObjectClass(callback);
    if (callbackClass == nullptr)
    {
        LOGE("JamesDspWrapper::ctor: Cannot find callback class");
        env->DeleteGlobalRef(self->callbackInterface);
        delete self;
        return 0;
    }
    else
    {
        self->callbackOnLiveprogOutput = env->GetMethodID(callbackClass, "onLiveprogOutput",
                                                      "(Ljava/lang/String;)V");
        self->callbackOnLiveprogExec = env->GetMethodID(callbackClass, "onLiveprogExec",
                                                    "(Ljava/lang/String;)V");
        self->callbackOnLiveprogResult = env->GetMethodID(callbackClass, "onLiveprogResult",
                                                          "(ILjava/lang/String;Ljava/lang/String;)V");
        self->callbackOnVdcParseError = env->GetMethodID(callbackClass, "onVdcParseError",
                                                          "()V");
        env->DeleteLocalRef(callbackClass);
        if (self->callbackOnLiveprogOutput == nullptr || self->callbackOnLiveprogExec == nullptr ||
            self->callbackOnLiveprogResult == nullptr || self->callbackOnVdcParseError == nullptr)
        {
            LOGE("JamesDspWrapper::ctor: Cannot find callback method");
            env->DeleteGlobalRef(self->callbackInterface);
            delete self;
            return 0;
        }
    }

    auto* _dsp = (JamesDSPLib*)calloc(1, sizeof(JamesDSPLib));
    if(!_dsp)
    {
        LOGE("JamesDspWrapper::ctor: Failed to allocate memory for libjamesdsp class object");
        env->DeleteGlobalRef(self->callbackInterface);
        delete self;
        return 0;
    }

    JamesDSPGlobalMemoryAllocation();
    JamesDSPInit(_dsp, 128, 48000);

    if(!JamesDSPGetMutexStatus(_dsp))
    {
        LOGE("JamesDspWrapper::ctor: JamesDSPGetMutexStatus returned false. "
                    "Cannot run safely in multi-threaded environment.");
        JamesDSPFree(_dsp);
        free(_dsp);
        JamesDSPGlobalMemoryDeallocation();
        env->DeleteGlobalRef(self->callbackInterface);
        delete self;
        return 0;
    }

    self->dsp = _dsp;

    LOGD("JamesDspWrapper::ctor: memory allocated at %lx", (long)self);
    return (long)self;
}

extern "C" JNIEXPORT void JNICALL
Java_me_timschneeberger_rootlessjamesdsp_interop_JamesDspWrapper_free(JNIEnv *env, jobject obj, jlong self)
{
    DECLARE_DSP_V

    LOGD("JamesDspWrapper::dtor: freeing memory allocated at %lx", (long)self);

    setStdOutHandler(nullptr, nullptr);

    JamesDSPFree(dsp);
    free(dsp);
    wrapper->dsp = nullptr;

    JamesDSPGlobalMemoryDeallocation();

    env->DeleteGlobalRef(wrapper->callbackInterface);
    delete wrapper;

    LOGD("JamesDspWrapper::dtor: memory freed");
}

extern "C" JNIEXPORT jint JNICALL
Java_me_timschneeberger_rootlessjamesdsp_interop_JamesDspWrapper_getBenchmarkSize(JNIEnv *env, jobject obj) {
    return MAX_BENCHMARK;
}

extern "C" JNIEXPORT void JNICALL
Java_me_timschneeberger_rootlessjamesdsp_interop_JamesDspWrapper_runBenchmark(JNIEnv *env, jobject obj, jdoubleArray jc0, jdoubleArray jc1)
{
    LOGD("JamesDspWrapper::runBenchmark: started");

    if (jc0 == nullptr || jc1 == nullptr ||
        env->GetArrayLength(jc0) < MAX_BENCHMARK ||
        env->GetArrayLength(jc1) < MAX_BENCHMARK)
        return;

    auto c0 = env->GetDoubleArrayElements(jc0, nullptr);
    auto c1 = env->GetDoubleArrayElements(jc1, nullptr);
    if (c0 == nullptr || c1 == nullptr)
    {
        if (c0 != nullptr) env->ReleaseDoubleArrayElements(jc0, c0, JNI_ABORT);
        if (c1 != nullptr) env->ReleaseDoubleArrayElements(jc1, c1, JNI_ABORT);
        return;
    }

    JamesDSP_Start_benchmark();
    JamesDSP_Save_benchmark(c0, c1);

    env->ReleaseDoubleArrayElements(jc0, c0, 0);
    env->ReleaseDoubleArrayElements(jc1, c1, 0);
}

extern "C" JNIEXPORT void JNICALL
Java_me_timschneeberger_rootlessjamesdsp_interop_JamesDspWrapper_loadBenchmark(JNIEnv *env, jobject obj, jdoubleArray jc0, jdoubleArray jc1)
{
    LOGD("JamesDspWrapper::loadBenchmark: loading data");

    if (jc0 == nullptr || jc1 == nullptr ||
        env->GetArrayLength(jc0) < MAX_BENCHMARK ||
        env->GetArrayLength(jc1) < MAX_BENCHMARK)
        return;

    auto c0 = env->GetDoubleArrayElements(jc0, nullptr);
    auto c1 = env->GetDoubleArrayElements(jc1, nullptr);
    if (c0 == nullptr || c1 == nullptr)
    {
        if (c0 != nullptr) env->ReleaseDoubleArrayElements(jc0, c0, JNI_ABORT);
        if (c1 != nullptr) env->ReleaseDoubleArrayElements(jc1, c1, JNI_ABORT);
        return;
    }

    JamesDSP_Load_benchmark(c0, c1);

    env->ReleaseDoubleArrayElements(jc0, c0, JNI_ABORT);
    env->ReleaseDoubleArrayElements(jc1, c1, JNI_ABORT);
}

extern "C"
JNIEXPORT void JNICALL
Java_me_timschneeberger_rootlessjamesdsp_interop_JamesDspWrapper_setSamplingRate(JNIEnv *env,
                                                                                 jobject obj,
                                                                                 jlong self,
                                                                                 jfloat sample_rate,
                                                                                 jboolean force_refresh)
{
    DECLARE_DSP_V
    JamesDSPSetSampleRate(dsp, sample_rate, force_refresh);
}


extern "C" JNIEXPORT jboolean JNICALL
Java_me_timschneeberger_rootlessjamesdsp_interop_JamesDspWrapper_isHandleValid(JNIEnv *env, jobject obj, jlong self)
{
    DECLARE_DSP_B // This macro returns false if the DSP object can't be accessed
    return true;
}

extern "C"
JNIEXPORT void JNICALL
Java_me_timschneeberger_rootlessjamesdsp_interop_JamesDspWrapper_processInt16(JNIEnv *env, jobject obj, jlong self, jshortArray inputObj, jshortArray outputObj, jint offset, jint size)
{
    DECLARE_DSP_V

    if (inputObj == nullptr || outputObj == nullptr || offset < 0)
        return;

    const jsize inputArrayLen = env->GetArrayLength(inputObj);
    const jsize outputArrayLen = env->GetArrayLength(outputObj);
    if (offset > inputArrayLen)
        return;

    const jsize inputLength = (size < 0) ? (inputArrayLen - offset) : size;
    if (inputLength <= 0 || inputLength > inputArrayLen - offset || inputLength > outputArrayLen)
        return;

    auto input = env->GetShortArrayElements(inputObj, nullptr);
    auto output = env->GetShortArrayElements(outputObj, nullptr);
    if (input == nullptr || output == nullptr)
    {
        if (input != nullptr) env->ReleaseShortArrayElements(inputObj, input, JNI_ABORT);
        if (output != nullptr) env->ReleaseShortArrayElements(outputObj, output, JNI_ABORT);
        return;
    }

    dsp->processInt16Multiplexd(dsp, input + offset, output, static_cast<size_t>(inputLength / 2));
    env->ReleaseShortArrayElements(inputObj, input, JNI_ABORT);
    env->ReleaseShortArrayElements(outputObj, output, 0);
}

extern "C"
JNIEXPORT void JNICALL
Java_me_timschneeberger_rootlessjamesdsp_interop_JamesDspWrapper_processInt32(JNIEnv *env, jobject obj, jlong self, jintArray inputObj, jintArray outputObj, jint offset, jint size)
{
    DECLARE_DSP_V

    if (inputObj == nullptr || outputObj == nullptr || offset < 0)
        return;

    const jsize inputArrayLen = env->GetArrayLength(inputObj);
    const jsize outputArrayLen = env->GetArrayLength(outputObj);
    if (offset > inputArrayLen)
        return;

    const jsize inputLength = (size < 0) ? (inputArrayLen - offset) : size;
    if (inputLength <= 0 || inputLength > inputArrayLen - offset || inputLength > outputArrayLen)
        return;

    auto input = env->GetIntArrayElements(inputObj, nullptr);
    auto output = env->GetIntArrayElements(outputObj, nullptr);
    if (input == nullptr || output == nullptr)
    {
        if (input != nullptr) env->ReleaseIntArrayElements(inputObj, input, JNI_ABORT);
        if (output != nullptr) env->ReleaseIntArrayElements(outputObj, output, JNI_ABORT);
        return;
    }

    dsp->processInt32Multiplexd(dsp, input + offset, output, static_cast<size_t>(inputLength / 2));
    env->ReleaseIntArrayElements(inputObj, input, JNI_ABORT);
    env->ReleaseIntArrayElements(outputObj, output, 0);
}

extern "C"
JNIEXPORT jbooleanArray JNICALL
Java_me_timschneeberger_rootlessjamesdsp_interop_JamesDspWrapper_processInt24Packed(JNIEnv *env, jobject obj, jlong self, jbooleanArray inputObj)
{
    /* We need to use jbooleanArray (= unsigned 8-bit) instead of jbyteArray (= signed 8-bit) here! */

    // Return inputObj if DECLARE failed
    DECLARE_DSP(inputObj)
    if (inputObj == nullptr)
        return nullptr;

    auto inputLength = env->GetArrayLength(inputObj);
    auto outputObj = env->NewBooleanArray(inputLength);
    if (outputObj == nullptr)
        return inputObj;

    auto input = env->GetBooleanArrayElements(inputObj, nullptr);
    auto output = env->GetBooleanArrayElements(outputObj, nullptr);
    if (input == nullptr || output == nullptr)
    {
        if (input != nullptr) env->ReleaseBooleanArrayElements(inputObj, input, JNI_ABORT);
        if (output != nullptr) env->ReleaseBooleanArrayElements(outputObj, output, JNI_ABORT);
        env->DeleteLocalRef(outputObj);
        return inputObj;
    }

    dsp->processInt24PackedMultiplexd(dsp, input, output, static_cast<size_t>(inputLength / 6));
    env->ReleaseBooleanArrayElements(inputObj, input, JNI_ABORT);
    env->ReleaseBooleanArrayElements(outputObj, output, 0);
    return outputObj;
}

extern "C"
JNIEXPORT jintArray JNICALL
Java_me_timschneeberger_rootlessjamesdsp_interop_JamesDspWrapper_processInt8U24(JNIEnv *env, jobject obj, jlong self, jintArray inputObj)
{
    // Return inputObj if DECLARE failed
    DECLARE_DSP(inputObj)
    if (inputObj == nullptr)
        return nullptr;

    auto inputLength = env->GetArrayLength(inputObj);
    auto outputObj = env->NewIntArray(inputLength);
    if (outputObj == nullptr)
        return inputObj;

    auto input = env->GetIntArrayElements(inputObj, nullptr);
    auto output = env->GetIntArrayElements(outputObj, nullptr);
    if (input == nullptr || output == nullptr)
    {
        if (input != nullptr) env->ReleaseIntArrayElements(inputObj, input, JNI_ABORT);
        if (output != nullptr) env->ReleaseIntArrayElements(outputObj, output, JNI_ABORT);
        env->DeleteLocalRef(outputObj);
        return inputObj;
    }

    dsp->processInt8_24Multiplexd(dsp, input, output, static_cast<size_t>(inputLength / 2));
    env->ReleaseIntArrayElements(inputObj, input, JNI_ABORT);
    env->ReleaseIntArrayElements(outputObj, output, 0);
    return outputObj;
}

extern "C"
JNIEXPORT void JNICALL
Java_me_timschneeberger_rootlessjamesdsp_interop_JamesDspWrapper_processFloat(JNIEnv *env, jobject obj, jlong self, jfloatArray inputObj, jfloatArray outputObj, jint offset, jint size)
{
    DECLARE_DSP_V

    if (inputObj == nullptr || outputObj == nullptr || offset < 0)
        return;

    const jsize inputArrayLen = env->GetArrayLength(inputObj);
    const jsize outputArrayLen = env->GetArrayLength(outputObj);
    if (offset > inputArrayLen)
        return;

    const jsize inputLength = (size < 0) ? (inputArrayLen - offset) : size;
    if (inputLength <= 0 || inputLength > inputArrayLen - offset || inputLength > outputArrayLen)
        return;

    auto input = env->GetFloatArrayElements(inputObj, nullptr);
    auto output = env->GetFloatArrayElements(outputObj, nullptr);
    if (input == nullptr || output == nullptr)
    {
        if (input != nullptr) env->ReleaseFloatArrayElements(inputObj, input, JNI_ABORT);
        if (output != nullptr) env->ReleaseFloatArrayElements(outputObj, output, JNI_ABORT);
        return;
    }

    dsp->processFloatMultiplexd(dsp, input + offset, output, static_cast<size_t>(inputLength / 2));

    env->ReleaseFloatArrayElements(inputObj, input, JNI_ABORT);
    env->ReleaseFloatArrayElements(outputObj, output, 0);
}

extern "C"
JNIEXPORT void JNICALL
Java_me_timschneeberger_rootlessjamesdsp_interop_JamesDspWrapper_processFloatDirect(
        JNIEnv *env, jobject obj, jlong self, jobject inputBuf, jobject outputBuf, jint frames)
{
    DECLARE_DSP_V
    if (frames <= 0 || inputBuf == nullptr || outputBuf == nullptr)
        return;

    auto* input = static_cast<float*>(env->GetDirectBufferAddress(inputBuf));
    auto* output = static_cast<float*>(env->GetDirectBufferAddress(outputBuf));
    if (input == nullptr || output == nullptr)
        return;

    const jlong requiredBytes = static_cast<jlong>(frames) * 2 * static_cast<jlong>(sizeof(float));
    if (env->GetDirectBufferCapacity(inputBuf) < requiredBytes ||
        env->GetDirectBufferCapacity(outputBuf) < requiredBytes)
        return;

    dsp->processFloatMultiplexd(dsp, input, output, static_cast<size_t>(frames));
}

extern "C"
JNIEXPORT void JNICALL
Java_me_timschneeberger_rootlessjamesdsp_interop_JamesDspWrapper_processInt16Direct(
        JNIEnv *env, jobject obj, jlong self, jobject inputBuf, jobject outputBuf, jint frames)
{
    DECLARE_DSP_V
    if (frames <= 0 || inputBuf == nullptr || outputBuf == nullptr)
        return;

    auto* input = static_cast<int16_t*>(env->GetDirectBufferAddress(inputBuf));
    auto* output = static_cast<int16_t*>(env->GetDirectBufferAddress(outputBuf));
    if (input == nullptr || output == nullptr)
        return;

    const jlong requiredBytes = static_cast<jlong>(frames) * 2 * static_cast<jlong>(sizeof(int16_t));
    if (env->GetDirectBufferCapacity(inputBuf) < requiredBytes ||
        env->GetDirectBufferCapacity(outputBuf) < requiredBytes)
        return;

    dsp->processInt16Multiplexd(dsp, input, output, static_cast<size_t>(frames));
}

extern "C" JNIEXPORT jfloat JNICALL
Java_me_timschneeberger_rootlessjamesdsp_interop_JamesDspWrapper_getLimiterGainReductionDb(JNIEnv *env, jobject obj, jlong self)
{
    DECLARE_DSP(0.0f)
    float envVal = dsp->limiter.envOverThreshold;
    float thresh = dsp->limiter.threshold;
    if (envVal <= thresh || thresh <= 1e-9f)
        return 0.0f;
    float gr = thresh / envVal;
    if (gr >= 0.9999f)
        return 0.0f;
    return 20.0f * log10f(gr);
}

extern "C" JNIEXPORT jboolean JNICALL
Java_me_timschneeberger_rootlessjamesdsp_interop_JamesDspWrapper_setLimiter(JNIEnv *env, jobject obj, jlong self, jfloat threshold, jfloat release)
{
    DECLARE_DSP_B
    JLimiterSetCoefficients(dsp, threshold, release);
    return true;
}

extern "C" JNIEXPORT jboolean JNICALL
Java_me_timschneeberger_rootlessjamesdsp_interop_JamesDspWrapper_setLimiterTruePeak(JNIEnv *env, jobject obj, jlong self, jboolean enable)
{
    DECLARE_DSP_B
    JLimiterSetTruePeak(dsp, enable ? 1 : 0);
    return true;
}

extern "C" JNIEXPORT jboolean JNICALL
Java_me_timschneeberger_rootlessjamesdsp_interop_JamesDspWrapper_setDynamicLoudness(JNIEnv *env, jobject obj, jlong self, jboolean enable, jdouble referenceSpl, jdouble strength)
{
    DECLARE_DSP_B
    DynamicLoudnessSetParams(dsp, referenceSpl, strength);
    if (enable)
        DynamicLoudnessEnable(dsp);
    else
        DynamicLoudnessDisable(dsp);
    return true;
}

extern "C" JNIEXPORT void JNICALL
Java_me_timschneeberger_rootlessjamesdsp_interop_JamesDspWrapper_setDynamicLoudnessVolumeAttenuation(JNIEnv *env, jobject obj, jlong self, jdouble attenuationDb)
{
    DECLARE_DSP_V
    DynamicLoudnessSetVolumeAttenuation(dsp, attenuationDb);
}

extern "C" JNIEXPORT jboolean JNICALL
Java_me_timschneeberger_rootlessjamesdsp_interop_JamesDspWrapper_setEarSafety(
        JNIEnv *env, jobject obj, jlong self,
        jboolean enable, jboolean autoGuard, jboolean spikeGuard,
        jdouble maxSplDb, jdouble ceilingDba)
{
    DECLARE_DSP_B
    EarSafetySetParams(dsp, autoGuard ? 1 : 0, spikeGuard ? 1 : 0, maxSplDb, ceilingDba);
    if (enable)
    {
        if (!dsp->earSafetyEnabled)
            EarSafetyEnable(dsp);
    }
    else
    {
        EarSafetyDisable(dsp);
    }
    return true;
}

extern "C" JNIEXPORT void JNICALL
Java_me_timschneeberger_rootlessjamesdsp_interop_JamesDspWrapper_setEarSafetyVolume(JNIEnv *env, jobject obj, jlong self, jdouble volumeDb)
{
    DECLARE_DSP_V
    EarSafetySetVolume(dsp, volumeDb);
}

extern "C" JNIEXPORT void JNICALL
Java_me_timschneeberger_rootlessjamesdsp_interop_JamesDspWrapper_setEarSafetySpeakerPaused(JNIEnv *env, jobject obj, jlong self, jboolean paused)
{
    DECLARE_DSP_V
    EarSafetySetSpeakerPaused(dsp, paused ? 1 : 0);
}

extern "C" JNIEXPORT jfloat JNICALL
Java_me_timschneeberger_rootlessjamesdsp_interop_JamesDspWrapper_getEarSafetyEstimatedDba(JNIEnv *env, jobject obj, jlong self)
{
    if (self == 0) return 0.0f;
    auto *wrapper = reinterpret_cast<JamesDspWrapper *>(self);
    if (wrapper == nullptr || wrapper->dsp == nullptr) return 0.0f;
    return static_cast<JamesDSPLib *>(wrapper->dsp)->earSafety.currentEstimatedDba;
}

extern "C" JNIEXPORT jfloat JNICALL
Java_me_timschneeberger_rootlessjamesdsp_interop_JamesDspWrapper_getEarSafetyReductionDb(JNIEnv *env, jobject obj, jlong self)
{
    if (self == 0) return 0.0f;
    auto *wrapper = reinterpret_cast<JamesDspWrapper *>(self);
    if (wrapper == nullptr || wrapper->dsp == nullptr) return 0.0f;
    return static_cast<JamesDSPLib *>(wrapper->dsp)->earSafety.currentReductionDb;
}

extern "C" JNIEXPORT jboolean JNICALL
Java_me_timschneeberger_rootlessjamesdsp_interop_JamesDspWrapper_setPostGain(JNIEnv *env, jobject obj, jlong self, jfloat gain)
{
    DECLARE_DSP_B
    JamesDSPSetPostGain(dsp, gain);
    return true;
}

extern "C" JNIEXPORT jboolean JNICALL
Java_me_timschneeberger_rootlessjamesdsp_interop_JamesDspWrapper_setMultiEqualizer(JNIEnv *env, jobject obj, jlong self,
                                                                                   jboolean enable, jint filterType, jint interpolationMode,
                                                                                   jdoubleArray bands)
{
    DECLARE_DSP_B

    if(bands == nullptr)
    {
        LOGW("JamesDspWrapper::setMultiEqualizer: EQ band pointer is NULL. Disabling EQ");
        MultimodalEqualizerDisable(dsp);
        return true;
    }

    const jsize bandsLen = env->GetArrayLength(bands);
    if(bandsLen < 15 || bandsLen != 30)
    {
        LOGE("JamesDspWrapper::setMultiEqualizer: Invalid EQ data. 30 semicolon-separated fields expected, "
                      "found %d fields instead.", bandsLen);
        return false;
    }

    if(enable)
    {
        auto* nativeBands = env->GetDoubleArrayElements(bands, nullptr);
        if(nativeBands == nullptr)
            return false;
        MultimodalEqualizerAxisInterpolation(dsp, interpolationMode, filterType, nativeBands, nativeBands + 15);
        env->ReleaseDoubleArrayElements(bands, nativeBands, JNI_ABORT);
        MultimodalEqualizerEnable(dsp, 1);
    }
    else
    {
        MultimodalEqualizerDisable(dsp);
    }
    return true;
}

extern "C" JNIEXPORT jboolean JNICALL
Java_me_timschneeberger_rootlessjamesdsp_interop_JamesDspWrapper_setVdc(JNIEnv *env, jobject obj, jlong self,
                                                                       jboolean enable, jstring vdcContents)
{
    DECLARE_DSP_B
    if(enable)
    {
        const char *nativeString = env->GetStringUTFChars(vdcContents, nullptr);
        DDCStringParser(dsp, (char*)nativeString);
        env->ReleaseStringUTFChars(vdcContents, nativeString);

        int ret = DDCEnable(dsp, 1);
        if (ret <= 0)
        {
            LOGE("JamesDspWrapper::setVdc: Call to DDCEnable(wrapper->dsp) failed. Invalid DDC parameter?");
            LOGE("JamesDspWrapper::setVdc: Disabling DDC engine");
            env->CallVoidMethod(wrapper->callbackInterface, wrapper->callbackOnVdcParseError);

            DDCDisable(dsp);
            return false;
        }
    }
    else
    {
        DDCDisable(dsp);
    }
    return true;
}

extern "C" JNIEXPORT jboolean JNICALL
Java_me_timschneeberger_rootlessjamesdsp_interop_JamesDspWrapper_setCompander(JNIEnv *env, jobject obj, jlong self,
                                                                              jboolean enable, jfloat timeConstant, jint granularity, jint tfresolution, jdoubleArray bands)
{
    DECLARE_DSP_B

    if(bands == nullptr)
    {
        LOGW("JamesDspWrapper::setCompander: Compander band pointer is NULL. Disabling compander");
        CompressorDisable(dsp);
        return true;
    }

    if(env->GetArrayLength(bands) != 14)
    {
        LOGE("JamesDspWrapper::setCompander: Invalid compander data. 14 semicolon-separated fields expected, "
             "found %d fields instead.", env->GetArrayLength(bands));
        return false;
    }

    if(enable)
    {
        auto* nativeBands = env->GetDoubleArrayElements(bands, nullptr);
        if(nativeBands == nullptr)
            return false;
        CompressorSetParam(dsp, timeConstant, granularity, tfresolution, 0);
        CompressorSetGain(dsp, nativeBands, nativeBands + 7, 1);
        env->ReleaseDoubleArrayElements(bands, nativeBands, JNI_ABORT);
        CompressorEnable(dsp, 1);
    }
    else
    {
        CompressorDisable(dsp);
    }
    return true;
}

extern "C" JNIEXPORT jboolean JNICALL
Java_me_timschneeberger_rootlessjamesdsp_interop_JamesDspWrapper_setReverb(JNIEnv *env, jobject obj, jlong self,
                                                                          jboolean enable, jint preset)
{
    DECLARE_DSP_B
    if(enable)
    {
        Reverb_SetParam(dsp, preset);
        ReverbEnable(dsp);
    }
    else
    {
        ReverbDisable(dsp);
    }
    return true;
}

extern "C" JNIEXPORT jboolean JNICALL
Java_me_timschneeberger_rootlessjamesdsp_interop_JamesDspWrapper_setConvolver(JNIEnv *env, jobject obj, jlong self,
                                                                             jboolean enable, jfloatArray impulseResponse,
                                                                             jint irChannels, jint irFrames)
{
    DECLARE_DSP_B

    int success = 1;
    const jsize irArrayLen = (impulseResponse != nullptr) ? env->GetArrayLength(impulseResponse) : 0;
    if(irArrayLen <= 0)
    {
        LOGW("JamesDspWrapper::setConvolver: Impulse response array is empty. Disabling convolver");
        enable = false;
    }

    if(enable)
    {
        if(irFrames <= 0 || irChannels <= 0 ||
           static_cast<jlong>(irFrames) * static_cast<jlong>(irChannels) > irArrayLen)
        {
            LOGW("JamesDspWrapper::setConvolver: Invalid impulse response dimensions (channels=%d, frames=%d, len=%d)",
                 irChannels, irFrames, irArrayLen);
            Convolver1DDisable(dsp);
            return false;
        }

        LOGD("JamesDspWrapper::setConvolver: Impulse response loaded: channels=%d, frames=%d", irChannels, irFrames);

        Convolver1DDisable(dsp);

        auto* nativeImpulse = env->GetFloatArrayElements(impulseResponse, nullptr);
        if(nativeImpulse == nullptr)
            return false;
        success = Convolver1DLoadImpulseResponse(dsp, nativeImpulse, irChannels, irFrames, 1);
        env->ReleaseFloatArrayElements(impulseResponse, nativeImpulse, JNI_ABORT);
    }

    if(enable)
        Convolver1DEnable(dsp);
    else
        Convolver1DDisable(dsp);

    if(success <= 0)
    {
        LOGD("JamesDspWrapper::setConvolver: Failed to update convolver. Convolver1DLoadImpulseResponse returned an error.");
        return false;
    }

    return true;
}

extern "C" JNIEXPORT jboolean JNICALL
Java_me_timschneeberger_rootlessjamesdsp_interop_JamesDspWrapper_setGraphicEq(JNIEnv *env, jobject obj, jlong self,
                                                                             jboolean enable, jstring graphicEq)
{
    DECLARE_DSP_B
    if(graphicEq == nullptr || env->GetStringUTFLength(graphicEq) <= 0)
    {
        LOGE("JamesDspWrapper::setGraphicEq: graphicEq is empty or NULL. Disabling graphic eq.");
        enable = false;
    }

    if(enable)
    {
        const char *nativeString = env->GetStringUTFChars(graphicEq, nullptr);
        ArbitraryResponseEqualizerStringParser(dsp, (char*)nativeString);
        env->ReleaseStringUTFChars(graphicEq, nativeString);

        ArbitraryResponseEqualizerEnable(dsp, 1);
    }
    else
        ArbitraryResponseEqualizerDisable(dsp);

    return true;
}

extern "C" JNIEXPORT jboolean JNICALL
Java_me_timschneeberger_rootlessjamesdsp_interop_JamesDspWrapper_setParametricEq(
        JNIEnv *env, jobject obj, jlong self,
        jboolean enable, jdouble preampDb,
        jdoubleArray jfreqs, jdoubleArray jgains, jdoubleArray jqs, jintArray jtypes)
{
    DECLARE_DSP_B

    if (!enable || jfreqs == nullptr || jgains == nullptr || jqs == nullptr || jtypes == nullptr)
    {
        ParametricEqDisable(dsp);
        return true;
    }

    const jsize count = env->GetArrayLength(jfreqs);
    if (count <= 0 ||
        env->GetArrayLength(jgains) != count ||
        env->GetArrayLength(jqs) != count ||
        env->GetArrayLength(jtypes) != count)
    {
        ParametricEqDisable(dsp);
        return true;
    }

    auto* freqs = env->GetDoubleArrayElements(jfreqs, nullptr);
    auto* gains = env->GetDoubleArrayElements(jgains, nullptr);
    auto* qs = env->GetDoubleArrayElements(jqs, nullptr);
    auto* types = env->GetIntArrayElements(jtypes, nullptr);

    if (freqs && gains && qs && types)
    {
        ParametricEqSetBands(dsp, preampDb, count, freqs, gains, qs, types);
        ParametricEqEnable(dsp);
    }
    else
    {
        ParametricEqDisable(dsp);
    }

    if (freqs) env->ReleaseDoubleArrayElements(jfreqs, freqs, JNI_ABORT);
    if (gains) env->ReleaseDoubleArrayElements(jgains, gains, JNI_ABORT);
    if (qs) env->ReleaseDoubleArrayElements(jqs, qs, JNI_ABORT);
    if (types) env->ReleaseIntArrayElements(jtypes, types, JNI_ABORT);
    return true;
}

extern "C" JNIEXPORT jboolean JNICALL
Java_me_timschneeberger_rootlessjamesdsp_interop_JamesDspWrapper_loadHrtfBlobs(JNIEnv *env, jobject obj,
                                                                               jbyteArray shortFlac, jbyteArray longFlac)
{
    if (!shortFlac || !longFlac) return false;
    jsize shortLen = env->GetArrayLength(shortFlac);
    jsize longLen = env->GetArrayLength(longFlac);
    if (shortLen <= 0 || longLen <= 0) return false;
    jbyte *shortBytes = env->GetByteArrayElements(shortFlac, nullptr);
    jbyte *longBytes = env->GetByteArrayElements(longFlac, nullptr);
    if (shortBytes && longBytes) {
        JamesDSPSetBlobData(
            reinterpret_cast<const unsigned char *>(shortBytes), static_cast<size_t>(shortLen),
            reinterpret_cast<const unsigned char *>(longBytes), static_cast<size_t>(longLen)
        );
    }
    if (shortBytes) env->ReleaseByteArrayElements(shortFlac, shortBytes, JNI_ABORT);
    if (longBytes) env->ReleaseByteArrayElements(longFlac, longBytes, JNI_ABORT);
    return (shortBytes != nullptr && longBytes != nullptr);
}

extern "C" JNIEXPORT jboolean JNICALL
Java_me_timschneeberger_rootlessjamesdsp_interop_JamesDspWrapper_setCrossfeed(JNIEnv *env, jobject obj, jlong self,
                                                                             jboolean enable, jint mode, jint customFcut, jint customFeed)
{
    DECLARE_DSP_B
    jdsp_lock(dsp);
    if(mode == 99)
    {
        memset(&dsp->advXF.bs2b, 0, sizeof(dsp->advXF.bs2b));
        BS2BInit(&dsp->advXF.bs2b[1], (unsigned int)dsp->fs, ((unsigned int)customFcut | ((unsigned int)customFeed << 16)));
        dsp->advXF.mode = 1;
        dsp->advXF.customBs2b = 1;
    }
    else
    {
        CrossfeedChangeMode(dsp, mode);
    }

    if(enable)
        CrossfeedEnable(dsp, 1);
    else
        CrossfeedDisable(dsp);
    jdsp_unlock(dsp);

    return true;
}

extern "C" JNIEXPORT jboolean JNICALL
Java_me_timschneeberger_rootlessjamesdsp_interop_JamesDspWrapper_setBassBoost(JNIEnv *env, jobject obj, jlong self,
                                                                             jboolean enable, jfloat maxGain)
{
    DECLARE_DSP_B
    if(enable)
    {
        BassBoostSetParam(dsp, maxGain);
        BassBoostEnable(dsp);
    }
    else
    {
        BassBoostDisable(dsp);
    }
    return true;
}

extern "C" JNIEXPORT jboolean JNICALL
Java_me_timschneeberger_rootlessjamesdsp_interop_JamesDspWrapper_setVirtualBass(
        JNIEnv *env, jobject obj, jlong self,
        jboolean enable, jfloat strength, jfloat cutoffHz)
{
    DECLARE_DSP_B
    VirtualBassSetParams(dsp, strength, cutoffHz);
    if (enable && strength > 0.001f)
        VirtualBassEnable(dsp);
    else
        VirtualBassDisable(dsp);
    return true;
}

extern "C" JNIEXPORT jboolean JNICALL
Java_me_timschneeberger_rootlessjamesdsp_interop_JamesDspWrapper_setHearingMatch(
        JNIEnv *env, jobject obj, jlong self,
        jboolean enable, jfloat strength,
        jfloatArray jleftDb, jfloatArray jrightDb)
{
    DECLARE_DSP_B
    if (!enable || jleftDb == nullptr || jrightDb == nullptr ||
        env->GetArrayLength(jleftDb) < HEARING_MATCH_BANDS ||
        env->GetArrayLength(jrightDb) < HEARING_MATCH_BANDS)
    {
        HearingMatchDisable(dsp);
        return true;
    }

    auto* leftPtr = env->GetFloatArrayElements(jleftDb, nullptr);
    auto* rightPtr = env->GetFloatArrayElements(jrightDb, nullptr);
    if (leftPtr && rightPtr)
    {
        HearingMatchSetParams(dsp, strength, leftPtr, rightPtr);
        HearingMatchEnable(dsp);
    }
    else
    {
        HearingMatchDisable(dsp);
    }
    if (leftPtr) env->ReleaseFloatArrayElements(jleftDb, leftPtr, JNI_ABORT);
    if (rightPtr) env->ReleaseFloatArrayElements(jrightDb, rightPtr, JNI_ABORT);
    return true;
}

extern "C" JNIEXPORT jboolean JNICALL
Java_me_timschneeberger_rootlessjamesdsp_interop_JamesDspWrapper_setStereoEnhancement(JNIEnv *env, jobject obj, jlong self,
                                                                                     jboolean enable, jfloat level)
{
    DECLARE_DSP_B
    StereoEnhancementDisable(dsp);
    StereoEnhancementSetParam(dsp, level / 100.0f);
    if(enable)
    {
        StereoEnhancementEnable(dsp);
    }
    return true;
}

extern "C" JNIEXPORT jboolean JNICALL
Java_me_timschneeberger_rootlessjamesdsp_interop_JamesDspWrapper_setVacuumTube(JNIEnv *env, jobject obj, jlong self,
                                                                              jboolean enable, jfloat level)
{
    DECLARE_DSP_B
    if(enable)
    {
        VacuumTubeSetGain(dsp, level / 100.0f);
        VacuumTubeEnable(dsp);
    }
    else
    {
        VacuumTubeDisable(dsp);
    }
    return true;
}

extern "C" JNIEXPORT jboolean JNICALL
Java_me_timschneeberger_rootlessjamesdsp_interop_JamesDspWrapper_setLiveprog(JNIEnv *env, jobject obj, jlong self,
                                                                            jboolean enable, jstring id, jstring liveprogContent)
{
    DECLARE_DSP_B

    // Attach log listener
    setStdOutHandler(receiveLiveprogStdOut, wrapper);

    LiveProgDisable(dsp);

    if (!enable)
    {
        // Free the 64 MiB EEL2 VM when Liveprog is disabled
        jdsp_lock(dsp);
        LiveProgDestructor(dsp);
        jdsp_unlock(dsp);
        return true;
    }

    if (liveprogContent == nullptr)
        return true;

    const char *nativeString = env->GetStringUTFChars(liveprogContent, nullptr);
    if(strlen(nativeString) < 1) {
        LOGD("JamesDspWrapper::setLiveprog: empty file")
        env->ReleaseStringUTFChars(liveprogContent, nativeString);
        return true;
    }

    env->CallVoidMethod(wrapper->callbackInterface, wrapper->callbackOnLiveprogExec, id);

    int ret = LiveProgStringParser(dsp, (char*)nativeString); // Ignore constness, libjamesdsp does not modify it
    env->ReleaseStringUTFChars(liveprogContent, nativeString);

    const char* errorString = dsp->eel.vm ? NSEEL_code_getcodeerror(dsp->eel.vm) : nullptr;
    if(errorString != nullptr)
    {
        LOGW("JamesDspWrapper::setLiveprog: NSEEL_code_getcodeerror: Syntax error in script file, cannot load. Reason: %s", errorString);
    }
    if(ret <= 0)
    {
        LOGW("JamesDspWrapper::setLiveprog: %s", checkErrorCode(ret));
    }

    jstring errorStringJni = errorString ? env->NewStringUTF(errorString) : nullptr;
    env->CallVoidMethod(wrapper->callbackInterface, wrapper->callbackOnLiveprogResult, ret, id, errorStringJni);
    if (errorStringJni)
        env->DeleteLocalRef(errorStringJni);

    if(enable)
        LiveProgEnable(dsp);
    else
        LiveProgDisable(dsp);
    return true;
}


extern "C" JNIEXPORT jobject JNICALL
Java_me_timschneeberger_rootlessjamesdsp_interop_JamesDspWrapper_enumerateEelVariables(JNIEnv *env, jobject obj, jlong self)
{
    auto array = JArrayList(env);

    // Return empty array if DECLARE failed
    DECLARE_DSP(array.getJavaReference())

    auto *ctx = (compileContext*)dsp->eel.vm;
    if (ctx == nullptr)
        return array.getJavaReference();

    for (int i = 0; i < ctx->varTable_numBlocks; i++)
    {
        for (int j = 0; j < NSEEL_VARS_PER_BLOCK; j++)
        {
            const char *valid = nullptr;
            bool isString = valid != nullptr;

            if (ctx->varTable_Names[i][j])
            {
                const char* name = ctx->varTable_Names[i][j];
                std::string valueBuf;
                const char* value;

                if(isString)
                    value = valid;
                else
                {
                    valueBuf = std::to_string(ctx->varTable_Values[i][j]);
                    value = valueBuf.c_str();
                }

                auto var = EelVmVariable(env, name, value, isString);
                jobject ref = var.getJavaReference();
                array.add(ref);
                env->DeleteLocalRef(ref);
            }
        }
    }

    return array.getJavaReference();
}

extern "C" JNIEXPORT jboolean JNICALL
Java_me_timschneeberger_rootlessjamesdsp_interop_JamesDspWrapper_manipulateEelVariable(JNIEnv *env, jobject obj, jlong self,
                                                                                      jstring name, jfloat value)
{
    DECLARE_DSP_B
    auto* ctx = (compileContext*)dsp->eel.vm;
    if (ctx == nullptr || name == nullptr)
        return false;

    const char *nativeName = env->GetStringUTFChars(name, nullptr);
    if (nativeName == nullptr)
        return false;

    for (int i = 0; i < ctx->varTable_numBlocks; i++)
    {
        for (int j = 0; j < NSEEL_VARS_PER_BLOCK; j++)
        {
            if(!ctx->varTable_Names[i][j] || std::strcmp(ctx->varTable_Names[i][j], nativeName) != 0)
                continue;

            const char *valid = nullptr;
            if(valid)
            {
                LOGE("JamesDspWrapper::manipulateEelVariable: variable '%s' is a string; currently only numerical variables can be manipulated", nativeName);
                env->ReleaseStringUTFChars(name, nativeName);
                return false;
            }

            ctx->varTable_Values[i][j] = value;
            env->ReleaseStringUTFChars(name, nativeName);
            return true;
        }
    }

    LOGE("JamesDspWrapper::manipulateEelVariable: variable '%s' not found", nativeName);
    env->ReleaseStringUTFChars(name, nativeName);
    return false;
}

extern "C" JNIEXPORT void JNICALL
Java_me_timschneeberger_rootlessjamesdsp_interop_JamesDspWrapper_freezeLiveprogExecution(JNIEnv *env, jobject obj, jlong self,
                                                                                        jboolean freeze)
{
    DECLARE_DSP_V
    dsp->eel.active = !freeze;
    LOGD("JamesDspWrapper::freezeLiveprogExecution: Liveprog execution has been %s", (freeze ? "frozen" : "resumed"));
}

extern "C" JNIEXPORT jstring JNICALL
Java_me_timschneeberger_rootlessjamesdsp_interop_JamesDspWrapper_eelErrorCodeToString(JNIEnv *env,
                                                                                     jobject obj,
                                                                                     jint error_code)
{
    return env->NewStringUTF(checkErrorCode(error_code));
}

void receiveLiveprogStdOut(const char *buffer, void* userData)
{
    auto* self = static_cast<JamesDspWrapper*>(userData);
    if(self == nullptr || self->jvm == nullptr || buffer == nullptr)
    {
        LOGE("JamesDspWrapper::receiveLiveprogStdOut: Self reference is NULL");
        if (buffer)
            LOGE("JamesDspWrapper::receiveLiveprogStdOut: Unhandled output: %s", buffer);
        return;
    }

    JNIEnv* curEnv = nullptr;
    bool didAttach = false;
    jint envStat = self->jvm->GetEnv(reinterpret_cast<void**>(&curEnv), JNI_VERSION_1_6);
    if (envStat == JNI_EDETACHED)
    {
        if (self->jvm->AttachCurrentThread(&curEnv, nullptr) != JNI_OK || curEnv == nullptr)
            return;
        didAttach = true;
    }
    else if (envStat != JNI_OK || curEnv == nullptr)
    {
        return;
    }

    jstring msg = curEnv->NewStringUTF(buffer);
    if (msg != nullptr)
    {
        curEnv->CallVoidMethod(self->callbackInterface, self->callbackOnLiveprogOutput, msg);
        curEnv->DeleteLocalRef(msg);
    }

    if (didAttach)
        self->jvm->DetachCurrentThread();
}

extern "C" JNIEXPORT jint JNICALL JNI_OnLoad(JavaVM *, void *)
{
    LOGD("JNI_OnLoad called")
    return JNI_VERSION_1_6;
}
