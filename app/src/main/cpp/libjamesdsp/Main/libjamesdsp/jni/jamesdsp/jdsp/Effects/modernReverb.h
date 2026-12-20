#ifndef MODERN_REVERB_H
#define MODERN_REVERB_H

#include <stddef.h>

#ifdef __cplusplus
extern "C" {
#endif

#define MODERN_REVERB_LINES       (8)
#define MODERN_REVERB_ER_MAX      (4096)
#define MODERN_REVERB_ER_MASK     (MODERN_REVERB_ER_MAX - 1)
#define MODERN_REVERB_ER_TAPS     (20)
#define MODERN_REVERB_POOL_SIZE   (44000)

typedef struct ModernReverbState
{
    int sampleRate;
    int preset;

    /* Packed delay pool for the 8 mutually-prime Hadamard FDN lines (~172 KiB). */
    float delayPool[MODERN_REVERB_POOL_SIZE];
    int lineOffset[MODERN_REVERB_LINES];
    int lineLen[MODERN_REVERB_LINES];
    int linePos[MODERN_REVERB_LINES];

    /* Per-line Jot proportional damping (one-pole low-pass) state & coefficients. */
    float dampGain[MODERN_REVERB_LINES];
    float dampPole[MODERN_REVERB_LINES];
    float dampScale[MODERN_REVERB_LINES];
    float dampState[MODERN_REVERB_LINES];

    /* Velvet-noise early diffuser delay lines (stereo, power-of-2 ring buffers, ~32 KiB). */
    float erBufL[MODERN_REVERB_ER_MAX];
    float erBufR[MODERN_REVERB_ER_MAX];
    int erPos;
    int erTapCount;
    int erTapDelayL[MODERN_REVERB_ER_TAPS];
    int erTapDelayR[MODERN_REVERB_ER_TAPS];
    float erTapGainL[MODERN_REVERB_ER_TAPS];
    float erTapGainR[MODERN_REVERB_ER_TAPS];

    /* Input gentle one-pole low-pass filters (stereo). */
    float inLpfAlpha;
    float inLpfL;
    float inLpfR;

    /* Output one-pole DC blockers (stereo). */
    float dcCoeff;
    float dcPrevInL;
    float dcPrevOutL;
    float dcPrevInR;
    float dcPrevOutR;

    /* Dry / early / late mix gains. */
    float dryGain;
    float erWetGain;
    float lateWetGain;
} ModernReverbState;

/*
 * Configures (and resets) an already-allocated ModernReverbState for the given
 * sample rate and preset (19 = Modern Hall, 20 = Modern Room).
 * Performs zero heap allocations.
 */
void modernReverbConfigure(ModernReverbState *st, int sampleRate, int preset);

/* Processes a single stereo frame through the Modern FDN Reverb. */
void modernReverbProcess(ModernReverbState *st, float inputL, float inputR, float *outputL, float *outputR);

#ifdef __cplusplus
}
#endif

#endif /* MODERN_REVERB_H */
