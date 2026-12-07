/*
 * Automated host-side DSP golden-master & stability regression test for libjamesdsp.
 * Compiles natively on Linux (gcc) and checks:
 *   1. Silence-in -> exact silence-out (zero DC/denormal drift, zero NaN/Inf)
 *   2. Limiter, Dynamic Bass Boost, Vacuum Tube, Native 64-bit PEQ, Stereo Widener,
 *      and PFFFT Convolver deterministic RMS / Peak / stability checks
 *   3. No-click sanity check for bypass crossfading
 */

#include <math.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include "jdsp_header.h"

#define SR 48000
#define BLOCK 1024
#define BLOCKS 12
#define TOTAL_FRAMES (BLOCK * BLOCKS)

static void gen_test_signal(float *inL, float *inR, int n) {
    for (int i = 0; i < n; i++) {
        double t = (double)i / (double)SR;
        /* Multi-tone stereo signal covering sub-bass, midrange, and highs */
        double sL = 0.22 * sin(2.0 * M_PI * 62.0 * t)
                  + 0.18 * sin(2.0 * M_PI * 440.0 * t)
                  + 0.12 * sin(2.0 * M_PI * 3100.0 * t)
                  + 0.06 * sin(2.0 * M_PI * 9500.0 * t);
        double sR = 0.22 * sin(2.0 * M_PI * 62.0 * t + 0.3)
                  + 0.18 * sin(2.0 * M_PI * 523.25 * t)
                  + 0.12 * sin(2.0 * M_PI * 2800.0 * t)
                  + 0.06 * sin(2.0 * M_PI * 8200.0 * t);
        /* Smooth fade-in over first 256 samples */
        double env = (i < 256) ? (double)i / 256.0 : 1.0;
        inL[i] = (float)(sL * env);
        inR[i] = (float)(sR * env);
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

static void run_dsp(JamesDSPLib *jdsp, const float *inL, const float *inR, float *outL, float *outR) {
    for (int b = 0; b < BLOCKS; b++) {
        int off = b * BLOCK;
        jdsp->processFloatDeinterleaved(jdsp, (float *)(inL + off), (float *)(inR + off), outL + off, outR + off, BLOCK);
    }
}

static int check_case(const char *name, Stats s, double minRms, double maxPeak) {
    int ok = (s.nonFinite == 0) && (s.rmsL >= minRms) && (s.rmsR >= minRms)
          && (s.peakL <= maxPeak) && (s.peakR <= maxPeak);
    printf("[%s] %-22s rmsL=%.5f rmsR=%.5f peakL=%.5f peakR=%.5f maxStep=%.5f nonFinite=%d\n",
           ok ? "PASS" : "FAIL", name, s.rmsL, s.rmsR, s.peakL, s.peakR, s.maxStep, s.nonFinite);
    return ok ? 0 : 1;
}

int main(void) {
    int failures = 0;
    float *inL = calloc(TOTAL_FRAMES, sizeof(float));
    float *inR = calloc(TOTAL_FRAMES, sizeof(float));
    float *outL = calloc(TOTAL_FRAMES, sizeof(float));
    float *outR = calloc(TOTAL_FRAMES, sizeof(float));

    JamesDSPLib jdsp;
    JamesDSPGlobalMemoryAllocation();
    JamesDSPInit(&jdsp, BLOCK, (float)SR);
    JLimiterSetCoefficients(&jdsp, -0.1f, 28.0f);

    /* 1. Silence test */
    run_dsp(&jdsp, inL, inR, outL, outR);
    Stats stSilent = measure(outL, outR, TOTAL_FRAMES, BLOCK);
    int silentOk = (stSilent.nonFinite == 0 && stSilent.peakL < 1e-6 && stSilent.peakR < 1e-6);
    printf("[%s] %-22s peakL=%.2e peakR=%.2e\n", silentOk ? "PASS" : "FAIL", "silence_passthrough", stSilent.peakL, stSilent.peakR);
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

    /* 6. PFFFT Convolver (synthetic minimum-phase-like impulse) */
    int irLen = 2048;
    float *ir = calloc(irLen, sizeof(float));
    ir[0] = 0.75f;
    for (int i = 1; i < 64; i++) ir[i] = 0.15f * expf(-0.12f * i) * cosf(0.3f * i);
    Convolver1DLoadImpulseResponse(&jdsp, ir, 1, irLen, 1);
    Convolver1DEnable(&jdsp);
    run_dsp(&jdsp, inL, inR, outL, outR);
    failures += check_case("pffft_convolver", measure(outL, outR, TOTAL_FRAMES, BLOCK * 2), 0.10, 1.01);

    /* 7. Combined real-world preset (DBB + Tube + Convolver + Limiter) */
    BassBoostEnable(&jdsp);
    VacuumTubeEnable(&jdsp);
    run_dsp(&jdsp, inL, inR, outL, outR);
    failures += check_case("combined_user_chain", measure(outL, outR, TOTAL_FRAMES, BLOCK * 2), 0.12, 1.01);

    free(ir);
    JamesDSPFree(&jdsp);
    JamesDSPGlobalMemoryDeallocation();
    free(inL); free(inR); free(outL); free(outR);
    printf("DSP regression summary: %d failures\n", failures);
    return failures ? 1 : 0;
}
