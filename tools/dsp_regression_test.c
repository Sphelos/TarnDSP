/*
 * Automated host-side DSP golden-master & stability regression test for TarnDSP (libjamesdsp).
 * Compiles natively on Linux (gcc) and verifies 18 mathematical & stability guarantees:
 *   1-7. Core chain stability (silence, limiter, DBB, Vacuum Tube, PEQ, PFFFT Convolver, combined)
 *   8.   Vicanek (2016) Matched PEQ high-frequency accuracy at 12 kHz & 16 kHz (de-cramped)
 *   9.   Lookahead True-Peak Limiter (ITU-R BS.1770 ISP suppression on Fs/4 45-deg worst-case)
 *  10.   ADAA-1 Vacuum Tube (DAFx-16) runs at 1x >= 40 kHz with clean 2nd-harmonic warmth
 *  11.   ISO 226:2023 Dynamic Loudness contour (flat at 0 dB att, bass+air boost at -25 dB)
 *  12.   Zavalishin TPT/ZDF shelving zipper-free stability under rapid volume sweeps
 * 13-15. IEC 61672-1 Ear Safety A-weighting, Smart Auto-Guard & Spike Guard
 *  16.   Long 2-stage stereo PFFFT Convolver (65,536 taps, head+tail zero-crash / zero-leak)
 *  17.   All 12 effects stacked + Crossfeed modes 0-5 across odd/even block sizes & 44.1/96/48 kHz SR switches
 *  18.   Multithreaded audio + UI parameter torture test (Crossfeed / Reverb / Compander / EQ / Soundstage)
 */

#include <math.h>
#include <pthread.h>
#include <stdatomic.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include "jdsp_header.h"

#define SR 48000
#define BLOCK 1024
#define BLOCKS 12
#define TOTAL_FRAMES (BLOCK * BLOCKS)

#ifndef M_PI
#define M_PI 3.14159265358979323846
#endif

static void gen_test_signal(float *inL, float *inR, int n) {
    for (int i = 0; i < n; i++) {
        double t = (double)i / (double)SR;
        double sL = 0.22 * sin(2.0 * M_PI * 62.0 * t)
                  + 0.18 * sin(2.0 * M_PI * 440.0 * t)
                  + 0.12 * sin(2.0 * M_PI * 3100.0 * t)
                  + 0.06 * sin(2.0 * M_PI * 9500.0 * t);
        double sR = 0.22 * sin(2.0 * M_PI * 62.0 * t + 0.3)
                  + 0.18 * sin(2.0 * M_PI * 523.25 * t)
                  + 0.12 * sin(2.0 * M_PI * 2800.0 * t)
                  + 0.06 * sin(2.0 * M_PI * 8200.0 * t);
        double env = (i < 256) ? (double)i / 256.0 : 1.0;
        inL[i] = (float)(sL * env);
        inR[i] = (float)(sR * env);
    }
}

static void gen_sine(float *inL, float *inR, int n, double freq, double amp) {
    for (int i = 0; i < n; i++) {
        double s = amp * sin(2.0 * M_PI * freq * (double)i / (double)SR);
        inL[i] = (float)s;
        inR[i] = (float)s;
    }
}

typedef struct {
    double rmsL, rmsR;
    double peakL, peakR;
    double maxStep;
    int nonFinite;
} Stats;

static Stats measure(const float *L, const float *R, int n, int skip) {
    Stats s = {0};
    double sumL = 0.0, sumR = 0.0;
    int cnt = 0;
    for (int i = skip; i < n; i++) {
        float l = L[i], r = R[i];
        if (!isfinite(l) || !isfinite(r)) {
            s.nonFinite++;
            continue;
        }
        double al = fabs((double)l), ar = fabs((double)r);
        if (al > s.peakL) s.peakL = al;
        if (ar > s.peakR) s.peakR = ar;
        sumL += (double)l * (double)l;
        sumR += (double)r * (double)r;
        if (i > skip) {
            double dl = fabs((double)l - (double)L[i - 1]);
            double dr = fabs((double)r - (double)R[i - 1]);
            if (dl > s.maxStep) s.maxStep = dl;
            if (dr > s.maxStep) s.maxStep = dr;
        }
        cnt++;
    }
    if (cnt > 0) {
        s.rmsL = sqrt(sumL / cnt);
        s.rmsR = sqrt(sumR / cnt);
    }
    return s;
}

static double goertzel_mag(const float *x, int start, int len, double targetFreq) {
    double omega = 2.0 * M_PI * targetFreq / (double)SR;
    double coeff = 2.0 * cos(omega);
    double q0 = 0.0, q1 = 0.0, q2 = 0.0;
    for (int i = 0; i < len; i++) {
        double w = 0.5 * (1.0 - cos(2.0 * M_PI * i / (double)(len - 1)));
        q0 = coeff * q1 - q2 + (double)x[start + i] * w;
        q2 = q1;
        q1 = q0;
    }
    double magSq = q1 * q1 + q2 * q2 - q1 * q2 * coeff;
    return (magSq > 0.0) ? sqrt(magSq) / (len * 0.25) : 0.0;
}

static double measure_true_peak_4x(const float *x, int n, int skip) {
    double pk = 0.0;
    for (int i = skip + 3; i < n; i++) {
        double y0 = x[i - 3], y1 = x[i - 2], y2 = x[i - 1], y3 = x[i];
        double a = fabs(y1);
        if (a > pk) pk = a;
        double p25 = fabs(-0.0703125 * y0 + 0.8671875 * y1 + 0.2265625 * y2 - 0.0234375 * y3);
        double p50 = fabs(-0.0625    * y0 + 0.5625    * y1 + 0.5625    * y2 - 0.0625    * y3);
        double p75 = fabs(-0.0234375 * y0 + 0.2265625 * y1 + 0.8671875 * y2 - 0.0703125 * y3);
        if (p25 > pk) pk = p25;
        if (p50 > pk) pk = p50;
        if (p75 > pk) pk = p75;
    }
    return pk;
}

static void run_dsp(JamesDSPLib *jdsp, const float *inL, const float *inR, float *outL, float *outR) {
    for (int b = 0; b < BLOCKS; b++) {
        int off = b * BLOCK;
        jdsp->processFloatDeinterleaved(jdsp, (float *)(inL + off), (float *)(inR + off), outL + off, outR + off, BLOCK);
    }
}

static int check_case(const char *name, Stats s, double minRms, double maxPeak) {
    int ok = (s.nonFinite == 0) && (s.rmsL >= minRms) && (s.rmsR >= minRms)
          && (s.peakL <= maxPeak) && (s.peakR <= maxPeak);
    printf("[%s] %-24s rmsL=%.5f rmsR=%.5f peakL=%.5f peakR=%.5f maxStep=%.5f nonFinite=%d\n",
           ok ? "PASS" : "FAIL", name, s.rmsL, s.rmsR, s.peakL, s.peakR, s.maxStep, s.nonFinite);
    return ok ? 0 : 1;
}

typedef struct {
    JamesDSPLib *jdsp;
    atomic_int stop;
    atomic_int badSamples;
} TortureCtx;

static void *torture_audio_worker(void *arg) {
    TortureCtx *ctx = (TortureCtx *)arg;
    float inL[960], inR[960], outL[960], outR[960];
    for (int i = 0; i < 960; i++) {
        inL[i] = 0.25f * sinf(2.0f * (float)M_PI * 440.0f * i / 48000.0f);
        inR[i] = 0.25f * cosf(2.0f * (float)M_PI * 660.0f * i / 48000.0f);
    }
    int bad = 0;
    while (!atomic_load(&ctx->stop)) {
        ctx->jdsp->processFloatDeinterleaved(ctx->jdsp, inL, inR, outL, outR, 960);
        for (int i = 0; i < 960; i++) {
            if (!isfinite(outL[i]) || !isfinite(outR[i])) bad++;
        }
    }
    atomic_store(&ctx->badSamples, bad);
    return NULL;
}

static unsigned char *read_file_bytes(const char *path, size_t *outLen) {
    FILE *f = fopen(path, "rb");
    if (!f) return NULL;
    fseek(f, 0, SEEK_END);
    long sz = ftell(f);
    fseek(f, 0, SEEK_SET);
    if (sz <= 0) { fclose(f); return NULL; }
    unsigned char *buf = (unsigned char *)malloc((size_t)sz);
    if (!buf) { fclose(f); return NULL; }
    size_t n = fread(buf, 1, (size_t)sz, f);
    fclose(f);
    *outLen = n;
    return buf;
}

int main(void) {
    int failures = 0;
    float *inL = calloc(TOTAL_FRAMES, sizeof(float));
    float *inR = calloc(TOTAL_FRAMES, sizeof(float));
    float *outL = calloc(TOTAL_FRAMES, sizeof(float));
    float *outR = calloc(TOTAL_FRAMES, sizeof(float));

    JamesDSPLib jdsp;
    JamesDSPGlobalMemoryAllocation();
    {
        size_t sLen = 0, lLen = 0;
        unsigned char *sBuf = read_file_bytes("app/src/main/assets/hrtf_short.flac", &sLen);
        unsigned char *lBuf = read_file_bytes("app/src/main/assets/hrtf_long.flac", &lLen);
        if (!sBuf || !lBuf) {
            fprintf(stderr, "FATAL: failed to load app/src/main/assets/hrtf_*.flac\n");
            free(sBuf); free(lBuf);
            return 1;
        }
        JamesDSPSetBlobData(sBuf, sLen, lBuf, lLen);
        free(sBuf);
        free(lBuf);
    }
    JamesDSPInit(&jdsp, BLOCK, (float)SR);
    JLimiterSetCoefficients(&jdsp, -0.1, 28.0);

    /* 1. Silence test */
    run_dsp(&jdsp, inL, inR, outL, outR);
    Stats stSilent = measure(outL, outR, TOTAL_FRAMES, BLOCK);
    int silentOk = (stSilent.nonFinite == 0 && stSilent.peakL < 1e-6 && stSilent.peakR < 1e-6);
    printf("[%s] %-24s peakL=%.2e peakR=%.2e\n", silentOk ? "PASS" : "FAIL", "silence_passthrough", stSilent.peakL, stSilent.peakR);
    if (!silentOk) failures++;

    /* Generate deterministic stereo tone */
    gen_test_signal(inL, inR, TOTAL_FRAMES);

    /* 2. Limiter passthrough */
    run_dsp(&jdsp, inL, inR, outL, outR);
    failures += check_case("limiter_only", measure(outL, outR, TOTAL_FRAMES, BLOCK), 0.15, 0.999);

    /* 3. Dynamic Bass Boost */
    BassBoostSetParam(&jdsp, 5.2f);
    BassBoostEnable(&jdsp);
    run_dsp(&jdsp, inL, inR, outL, outR);
    failures += check_case("dbb_5.2dB", measure(outL, outR, TOTAL_FRAMES, BLOCK), 0.18, 1.01);
    BassBoostDisable(&jdsp);

    /* 4. Vacuum Tube */
    VacuumTubeSetGain(&jdsp, 0.25f);
    VacuumTubeEnable(&jdsp);
    run_dsp(&jdsp, inL, inR, outL, outR);
    failures += check_case("vacuum_tube", measure(outL, outR, TOTAL_FRAMES, BLOCK), 0.15, 1.01);
    VacuumTubeDisable(&jdsp);

    /* 5. Native 64-bit Parametric EQ */
    double freqs[3] = {80.0, 1000.0, 8000.0};
    double gains[3] = {3.5, -2.0, 2.5};
    double qs[3] = {0.71, 1.4, 0.71};
    int types[3] = {1, 0, 2};
    ParametricEqSetBands(&jdsp, -3.5, 3, freqs, gains, qs, types);
    ParametricEqEnable(&jdsp);
    run_dsp(&jdsp, inL, inR, outL, outR);
    failures += check_case("native_biquad_peq", measure(outL, outR, TOTAL_FRAMES, BLOCK), 0.10, 1.01);
    ParametricEqDisable(&jdsp);

    /* 6. PFFFT Convolver */
    int irLen = 2048;
    float *ir = calloc(irLen, sizeof(float));
    ir[0] = 0.75f;
    for (int i = 1; i < 64; i++) ir[i] = 0.15f * expf(-0.12f * i) * cosf(0.3f * i);
    Convolver1DLoadImpulseResponse(&jdsp, ir, 1, irLen, 1);
    Convolver1DEnable(&jdsp);
    run_dsp(&jdsp, inL, inR, outL, outR);
    failures += check_case("pffft_convolver", measure(outL, outR, TOTAL_FRAMES, BLOCK * 2), 0.10, 1.01);

    /* 7. Combined real-world preset */
    BassBoostEnable(&jdsp);
    VacuumTubeEnable(&jdsp);
    run_dsp(&jdsp, inL, inR, outL, outR);
    failures += check_case("combined_user_chain", measure(outL, outR, TOTAL_FRAMES, BLOCK * 2), 0.12, 1.01);
    BassBoostDisable(&jdsp);
    VacuumTubeDisable(&jdsp);
    Convolver1DDisable(&jdsp);

    /* 8. Vicanek (2016) Matched PEQ HF de-cramp accuracy at 12 kHz peaking +6 dB & 10 kHz high shelf +6 dB */
    {
        double fPk[1] = {12000.0}, gPk[1] = {6.0}, qPk[1] = {1.4}; int tPk[1] = {0};
        ParametricEqSetBands(&jdsp, -6.0, 1, fPk, gPk, qPk, tPk);
        ParametricEqEnable(&jdsp);
        gen_sine(inL, inR, TOTAL_FRAMES, 12000.0, 0.25);
        run_dsp(&jdsp, inL, inR, outL, outR);
        // With -6 dB preamp + 6 dB peak at 12 kHz, net gain at 12 kHz must be ~0.0 dB
        double rmsIn = 0.25 / sqrt(2.0);
        Stats stPk = measure(outL, outR, TOTAL_FRAMES, BLOCK * 2);
        double pkDb = 20.0 * log10(stPk.rmsL / rmsIn);

        // Also verify off-center 16 kHz high-shelf +6 dB matches analog response (not cramped to 0 dB)
        double fHs[1] = {10000.0}, gHs[1] = {6.0}, qHs[1] = {0.71}; int tHs[1] = {2};
        ParametricEqSetBands(&jdsp, -6.0, 1, fHs, gHs, qHs, tHs);
        gen_sine(inL, inR, TOTAL_FRAMES, 16000.0, 0.25);
        run_dsp(&jdsp, inL, inR, outL, outR);
        Stats stHs = measure(outL, outR, TOTAL_FRAMES, BLOCK * 2);
        double hsDb = 20.0 * log10(stHs.rmsL / rmsIn); // analog prototype at 16 kHz is ~-0.6 dB (i.e. +5.4 dB boost - 6 dB preamp)
        int ok = (stPk.nonFinite == 0 && stHs.nonFinite == 0 && fabs(pkDb) < 0.20 && hsDb > -1.3 && hsDb < 0.2);
        printf("[%s] %-24s peak12kErr=%+.3fdB hs16kNet=%+.3fdB\n", ok ? "PASS" : "FAIL", "vicanek_peq_hf_decramp", pkDb, hsDb);
        if (!ok) failures++;
        ParametricEqDisable(&jdsp);
    }

    /* 9. Lookahead True-Peak Limiter ISP suppression (worst-case Fs/4 45-deg signal = +2.56 dBTP inter-sample peak) */
    {
        JLimiterSetTruePeak(&jdsp, 1);
        JLimiterSetCoefficients(&jdsp, -1.0, 40.0); // -1.0 dBTP ceiling = 0.8913
        for (int i = 0; i < TOTAL_FRAMES; i++) {
            // Fs/4 sine at 45 deg: sample values are +-0.95 (-0.45 dBFS), true peak is 0.95*sqrt(2) = 1.3435 (+2.56 dBTP!)
            float s = (float)(1.3435 * sin(2.0 * M_PI * (SR / 4.0) * (double)i / (double)SR + M_PI / 4.0));
            inL[i] = s;
            inR[i] = s;
        }
        run_dsp(&jdsp, inL, inR, outL, outR);
        Stats stLim = measure(outL, outR, TOTAL_FRAMES, BLOCK * 2);
        double outTp = measure_true_peak_4x(outL, TOTAL_FRAMES, BLOCK * 2);
        int ok = (stLim.nonFinite == 0 && stLim.peakL <= 0.905 && outTp <= 0.915);
        printf("[%s] %-24s samplePeak=%.4f truePeak4x=%.4f (ceiling=0.891)\n",
               ok ? "PASS" : "FAIL", "true_peak_lookahead_isp", stLim.peakL, outTp);
        if (!ok) failures++;
        JLimiterSetCoefficients(&jdsp, -0.1, 28.0);
    }

    /* 10. ADAA-1 Vacuum Tube: runs 1x at 48 kHz + produces clean 2nd-harmonic warmth */
    {
        VacuumTubeSetGain(&jdsp, 3.0);
        VacuumTubeEnable(&jdsp);
        gen_sine(inL, inR, TOTAL_FRAMES, 1000.0, 0.35);
        run_dsp(&jdsp, inL, inR, outL, outR);
        double h1 = goertzel_mag(outL, BLOCK * 3, 4096, 1000.0);
        double h2 = goertzel_mag(outL, BLOCK * 3, 4096, 2000.0);
        double h2RatioDb = 20.0 * log10((h2 + 1e-12) / (h1 + 1e-12));
        int ok = (jdsp.tube.needOversample == 0 && h1 > 0.25 && h2RatioDb > -45.0 && h2RatioDb < -10.0);
        printf("[%s] %-24s oversample=%d h1=%.4f h2=%.4f (H2/H1=%.1fdB)\n",
               ok ? "PASS" : "FAIL", "adaa1_vacuum_tube_warmth", jdsp.tube.needOversample, h1, h2, h2RatioDb);
        if (!ok) failures++;
        VacuumTubeDisable(&jdsp);
    }

    /* 11. ISO 226:2023 Dynamic Loudness contour (flat at 0 dB att; warm bass + subtle air at -25 dB) */
    {
        DynamicLoudnessSetParams(&jdsp, 80.0, 1.0);
        DynamicLoudnessEnable(&jdsp);
        double rmsRef = 0.18 / sqrt(2.0);

        // At 0 dB attenuation -> flat (measure over exact integer 60 Hz cycles: 800 samples/cycle)
        DynamicLoudnessSetVolumeAttenuation(&jdsp, 0.0);
        gen_sine(inL, inR, TOTAL_FRAMES, 60.0, 0.18);
        run_dsp(&jdsp, inL, inR, outL, outR);
        double flat60Db = 20.0 * log10(measure(outL, outR, 4096 + 8000, 4096).rmsL / rmsRef);

        // At 25 dB attenuation (quiet night listening) -> clear 60 Hz boost + subtle 12 kHz air
        DynamicLoudnessSetVolumeAttenuation(&jdsp, 25.0);
        gen_sine(inL, inR, TOTAL_FRAMES, 60.0, 0.18);
        run_dsp(&jdsp, inL, inR, outL, outR);
        double quiet60Db = 20.0 * log10(measure(outL, outR, 4096 + 8000, 4096).rmsL / rmsRef);

        gen_sine(inL, inR, TOTAL_FRAMES, 12000.0, 0.18);
        run_dsp(&jdsp, inL, inR, outL, outR);
        double quiet12kDb = 20.0 * log10(measure(outL, outR, 4096 + 8000, 4096).rmsL / rmsRef);

        int ok = (fabs(flat60Db) < 0.02 && quiet60Db > 5.0 && quiet60Db < 11.5 && quiet12kDb > 1.0 && quiet12kDb < 3.5);
        printf("[%s] %-24s flat60=%+.2fdB quiet60=%+.2fdB quiet12k=%+.2fdB\n",
               ok ? "PASS" : "FAIL", "iso226_loudness_contour", flat60Db, quiet60Db, quiet12kDb);
        if (!ok) failures++;
    }

    /* 12. Zavalishin TPT/ZDF shelving zipper-free stability under rapid volume sweeps */
    {
        gen_test_signal(inL, inR, TOTAL_FRAMES);
        int pos = 0;
        double sweep[4] = {0.0, 35.0, 5.0, 30.0};
        int stepIdx = 0;
        while (pos < TOTAL_FRAMES) {
            int chunk = 128;
            if (pos + chunk > TOTAL_FRAMES) chunk = TOTAL_FRAMES - pos;
            DynamicLoudnessSetVolumeAttenuation(&jdsp, sweep[stepIdx++ & 3]);
            jdsp.processFloatDeinterleaved(&jdsp, inL + pos, inR + pos, outL + pos, outR + pos, chunk);
            pos += chunk;
        }
        Stats stSw = measure(outL, outR, TOTAL_FRAMES, BLOCK);
        int ok = (stSw.nonFinite == 0 && stSw.peakL < 1.05 && stSw.maxStep < 0.45);
        printf("[%s] %-24s peakL=%.4f maxStep=%.4f nonFinite=%d\n",
               ok ? "PASS" : "FAIL", "iso226_zdf_zipper_free", stSw.peakL, stSw.maxStep, stSw.nonFinite);
        if (!ok) failures++;
        DynamicLoudnessDisable(&jdsp);
    }

    /* 13. IEC 61672-1 A-weighting accuracy & monitor-only zero-alteration check */
    {
        EarSafetySetParams(&jdsp, 0, 0, 100.0, 82.0);
        EarSafetySetVolume(&jdsp, 0.0);
        EarSafetySetSpeakerPaused(&jdsp, 0);
        EarSafetyEnable(&jdsp);
        double amp = pow(10.0, -10.0 / 20.0); // -10 dBFS sine -> 90.0 dBA at 1 kHz

        gen_sine(inL, inR, TOTAL_FRAMES, 1000.0, amp);
        for (int r = 0; r < 3; r++) run_dsp(&jdsp, inL, inR, outL, outR);
        double dba1k = jdsp.earSafety.currentEstimatedDba;
        double redMon = jdsp.earSafety.currentReductionDb;

        gen_sine(inL, inR, TOTAL_FRAMES, 100.0, amp);
        for (int r = 0; r < 4; r++) run_dsp(&jdsp, inL, inR, outL, outR);
        double dba100 = jdsp.earSafety.currentEstimatedDba;

        gen_sine(inL, inR, TOTAL_FRAMES, 4000.0, amp);
        for (int r = 0; r < 4; r++) run_dsp(&jdsp, inL, inR, outL, outR);
        double dba4k = jdsp.earSafety.currentEstimatedDba;

        double diff100 = dba100 - dba1k; // IEC 61672-1 target: -19.1 dB
        double diff4k = dba4k - dba1k;   // IEC 61672-1 target: +1.0 dB
        int ok = (fabs(dba1k - 90.0) < 0.25 && fabs(redMon) < 0.01 &&
                  fabs(diff100 - (-19.1)) < 0.6 && fabs(diff4k - 1.0) < 0.5);
        printf("[%s] %-24s 1k=%.2fdBA 100Hz=%+.2fdB 4kHz=%+.2fdB red=%.2fdB\n",
               ok ? "PASS" : "FAIL", "ear_safety_a_weighting", dba1k, diff100, diff4k, redMon);
        if (!ok) failures++;
    }

    /* 14. Ear Safety Smart Auto-Guard holds sustained listening near safe ceiling */
    {
        EarSafetySetParams(&jdsp, 1, 0, 100.0, 82.0);
        EarSafetySetVolume(&jdsp, 0.0);
        EarSafetyEnable(&jdsp);
        double amp = pow(10.0, -3.0 / 20.0); // 97 dBA raw -> expect ~-15 dB guard to ~82 dBA
        gen_sine(inL, inR, TOTAL_FRAMES, 1000.0, amp);
        for (int r = 0; r < 14; r++) run_dsp(&jdsp, inL, inR, outL, outR);
        Stats stGuard = measure(outL, outR, TOTAL_FRAMES, BLOCK);
        double estDba = jdsp.earSafety.currentEstimatedDba;
        double redDb = jdsp.earSafety.currentReductionDb;
        int ok = (stGuard.nonFinite == 0 && fabs(estDba - 82.0) < 1.0 && redDb < -13.0 && redDb > -17.0);
        printf("[%s] %-24s est=%.2fdBA red=%.2fdB nonFinite=%d\n",
               ok ? "PASS" : "FAIL", "ear_safety_auto_guard", estDba, redDb, stGuard.nonFinite);
        if (!ok) failures++;
    }

    /* 15. Ear Safety Spike Guard catches sudden bursts & speaker pause / disable bypasses cleanly */
    {
        EarSafetySetParams(&jdsp, 0, 1, 100.0, 82.0);
        EarSafetySetVolume(&jdsp, 0.0);
        EarSafetyEnable(&jdsp);
        gen_sine(inL, inR, TOTAL_FRAMES, 1000.0, 0.95); // loud 0 dBFS sudden scream
        run_dsp(&jdsp, inL, inR, outL, outR);
        double spikeRed = jdsp.earSafety.currentReductionDb;

        // Speaker pause must release cleanly to 0 dB reduction
        EarSafetySetSpeakerPaused(&jdsp, 1);
        for (int r = 0; r < 8; r++) run_dsp(&jdsp, inL, inR, outL, outR);
        double pausedRed = jdsp.earSafety.currentReductionDb;

        EarSafetyDisable(&jdsp);
        int ok = (spikeRed < -10.0 && fabs(pausedRed) < 0.05 && jdsp.earSafetyEnabled == 0);
        printf("[%s] %-24s spikeRed=%.2fdB pausedRed=%.2fdB\n",
               ok ? "PASS" : "FAIL", "ear_safety_spike_pause", spikeRed, pausedRed);
        if (!ok) failures++;
    }

    /* 16. Long 2-stage stereo PFFFT Convolver (65536 taps -> exercises head + tail PFFFT path) */
    {
        const size_t longIrLen = 65536;
        float *longIr = (float *)calloc(longIrLen * 2, sizeof(float));
        longIr[0] = 0.85f; longIr[1] = 0.85f;
        longIr[4096 * 2] = 0.08f; longIr[4096 * 2 + 1] = 0.08f;
        longIr[32000 * 2] = 0.03f; longIr[32000 * 2 + 1] = 0.03f;
        int loaded = Convolver1DLoadImpulseResponse(&jdsp, longIr, 2, longIrLen, 1);
        Convolver1DEnable(&jdsp);
        gen_test_signal(inL, inR, TOTAL_FRAMES);
        run_dsp(&jdsp, inL, inR, outL, outR);
        Stats st = measure(outL, outR, TOTAL_FRAMES, BLOCK);
        int ok = (loaded == 1 && st.nonFinite == 0 && st.rmsL > 0.05 && st.peakL <= 1.05);
        printf("[%s] %-24s loaded=%d rms=%.4f peak=%.4f nonFinite=%d\n",
               ok ? "PASS" : "FAIL", "convolver_2stage_65k", loaded, st.rmsL, st.peakL, st.nonFinite);
        if (!ok) failures++;
        Convolver1DDisable(&jdsp);
        free(longIr);
    }

    /* 17. All 12 effects stacked + Crossfeed modes 0-5 + odd block sizes + 44.1/96/48 kHz SR switches */
    {
        JamesDSPLib sjdsp;
        JamesDSPInit(&sjdsp, 128, 48000.0f);
        float *sir = (float *)calloc(4096 * 2, sizeof(float));
        sir[0] = 0.8f; sir[1] = 0.8f; sir[200] = 0.08f; sir[201] = -0.08f;
        Convolver1DLoadImpulseResponse(&sjdsp, sir, 2, 4096, 1);
        Convolver1DEnable(&sjdsp);
        VacuumTubeSetGain(&sjdsp, 2.0);
        VacuumTubeEnable(&sjdsp);
        BassBoostSetParam(&sjdsp, 5.0f);
        BassBoostEnable(&sjdsp);
        double eqF[15] = {25,40,63,100,160,250,400,630,1000,1600,2500,4000,6300,10000,16000};
        double eqG[15] = {1.5,1,0,0,0,0,0,0,0,0,0,0,1,1.5,1};
        MultimodalEqualizerAxisInterpolation(&sjdsp, 0, 0, eqF, eqG);
        MultimodalEqualizerEnable(&sjdsp, 1);
        ArbitraryResponseEqualizerStringParser(&sjdsp, "GraphicEQ: 20 1; 1000 0; 16000 1;");
        ArbitraryResponseEqualizerEnable(&sjdsp, 1);
        double pf[2] = {100.0, 12000.0}, pg[2] = {1.5, 1.5}, pq[2] = {1.0, 1.0};
        int pt[2] = {0, 0};
        ParametricEqSetBands(&sjdsp, -2.0, 2, pf, pg, pq, pt);
        ParametricEqEnable(&sjdsp);
        CompressorSetParam(&sjdsp, 0.22f, 2, 0, 1);
        CompressorEnable(&sjdsp, 1);
        StereoEnhancementSetParam(&sjdsp, 0.8f);
        StereoEnhancementEnable(&sjdsp);
        Reverb_SetParam(&sjdsp, 0);
        ReverbEnable(&sjdsp);
        DynamicLoudnessSetParams(&sjdsp, 80.0, 0.75);
        DynamicLoudnessSetVolumeAttenuation(&sjdsp, 15.0);
        DynamicLoudnessEnable(&sjdsp);
        EarSafetySetParams(&sjdsp, 1, 1, 100.0, 82.0);
        EarSafetyEnable(&sjdsp);
        JLimiterSetCoefficients(&sjdsp, -0.1, 60.0);
        JLimiterSetTruePeak(&sjdsp, 1);

        const size_t sizes[] = {240, 480, 960, 1024, 1920, 513};
        int bad = 0;
        float maxPk = 0.0f;
        gen_test_signal(inL, inR, TOTAL_FRAMES);
        for (int mode = 0; mode <= 5; mode++) {
            CrossfeedChangeMode(&sjdsp, mode);
            CrossfeedEnable(&sjdsp, 1);
            for (size_t s = 0; s < sizeof(sizes) / sizeof(sizes[0]); s++) {
                size_t n = sizes[s];
                sjdsp.processFloatDeinterleaved(&sjdsp, inL, inR, outL, outR, n);
                for (size_t i = 0; i < n; i++) {
                    if (!isfinite(outL[i]) || !isfinite(outR[i])) bad++;
                    if (fabsf(outL[i]) > maxPk) maxPk = fabsf(outL[i]);
                    if (fabsf(outR[i]) > maxPk) maxPk = fabsf(outR[i]);
                }
            }
        }
        float rates[] = {44100.0f, 96000.0f, 48000.0f};
        for (int r = 0; r < 3; r++) {
            JamesDSPSetSampleRate(&sjdsp, rates[r], 1);
            sjdsp.processFloatDeinterleaved(&sjdsp, inL, inR, outL, outR, 960);
            for (size_t i = 0; i < 960; i++) {
                if (!isfinite(outL[i]) || !isfinite(outR[i])) bad++;
            }
        }
        int ok = (bad == 0 && maxPk <= 1.25f);
        printf("[%s] %-24s bad=%d maxPk=%.4f (all 12 FX + 6 XF modes + 3 SRs)\n",
               ok ? "PASS" : "FAIL", "stacked_all_fx_sr_switch", bad, maxPk);
        if (!ok) failures++;
        free(sir);
        JamesDSPFree(&sjdsp);
    }

    /* 18. Multithreaded concurrency torture test (audio thread vs rapid UI toggles) */
    {
        JamesDSPLib tjdsp;
        JamesDSPInit(&tjdsp, 1024, 48000.0f);
        JLimiterSetCoefficients(&tjdsp, -0.1, 60.0);
        JLimiterSetTruePeak(&tjdsp, 1);
        TortureCtx ctx = { .jdsp = &tjdsp, .stop = 0, .badSamples = 0 };
        pthread_t th;
        pthread_create(&th, NULL, torture_audio_worker, &ctx);

        double pf[2] = {120.0, 8000.0}, pg[2] = {2.0, -1.5}, pq[2] = {1.0, 1.0};
        int pt[2] = {0, 0};
        for (int iter = 0; iter < 24; iter++) {
            int m = iter % 6;
            CrossfeedChangeMode(&tjdsp, m);
            CrossfeedEnable(&tjdsp, 1);
            if (iter % 2 == 0) {
                StereoEnhancementSetParam(&tjdsp, 0.75f);
                StereoEnhancementEnable(&tjdsp);
                Reverb_SetParam(&tjdsp, iter % 5);
                ReverbEnable(&tjdsp);
                BassBoostSetParam(&tjdsp, 4.0f);
                BassBoostEnable(&tjdsp);
                VacuumTubeSetGain(&tjdsp, 2.0);
                VacuumTubeEnable(&tjdsp);
                ParametricEqSetBands(&tjdsp, -1.0, 2, pf, pg, pq, pt);
                ParametricEqEnable(&tjdsp);
                DynamicLoudnessSetVolumeAttenuation(&tjdsp, 10.0);
                DynamicLoudnessEnable(&tjdsp);
                EarSafetyEnable(&tjdsp);
            } else {
                CrossfeedDisable(&tjdsp);
                StereoEnhancementDisable(&tjdsp);
                ReverbDisable(&tjdsp);
                BassBoostDisable(&tjdsp);
                VacuumTubeDisable(&tjdsp);
                ParametricEqDisable(&tjdsp);
                DynamicLoudnessDisable(&tjdsp);
                EarSafetyDisable(&tjdsp);
            }
        }
        atomic_store(&ctx.stop, 1);
        pthread_join(th, NULL);
        int bad = atomic_load(&ctx.badSamples);
        int ok = (bad == 0);
        printf("[%s] %-24s bad=%d (24 concurrent multi-FX toggle cycles)\n",
               ok ? "PASS" : "FAIL", "multithread_fx_torture", bad);
        if (!ok) failures++;
        JamesDSPFree(&tjdsp);
    }

    free(ir);
    JamesDSPFree(&jdsp);
    JamesDSPGlobalMemoryDeallocation();
    free(inL); free(inR); free(outL); free(outR);
    printf("DSP regression summary: %d failures (18 tests)\n", failures);
    return failures ? 1 : 0;
}
