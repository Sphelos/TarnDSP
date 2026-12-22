/*
 * Colorless 8-line Hadamard Feedback Delay Network (FDN) reverb with a
 * deterministic velvet-noise early diffuser, Jot proportional one-pole
 * absorption filters, and output DC blockers.
 *
 * Design references:
 *   - Dal Santo, Prawda, Schlecht & Valimaki (DAFx 2023),
 *     "Optimizing Feedback Delay Networks for Colorless Reverberation"
 *   - Prawda, Schlecht & Valimaki (DAFx 2022),
 *     "Robust Selection of Clean Delay Lengths for Feedback Delay Networks"
 *   - Jot & Chaigne (AES 90th Convention, 1991),
 *     "Digital Delay Networks for Designing Artificial Reverberators"
 *   - Jarvelainen & Karjalainen (AES 122nd Convention, 2007),
 *     "Reverberation Modeling Using Velvet Noise"
 */

#include "modernReverb.h"
#include <math.h>
#include <stdint.h>
#include <string.h>

#ifndef M_PI
#define M_PI 3.14159265358979323846
#endif

#define MODERN_PRESET_HALL  (19)
#define MODERN_PRESET_ROOM  (20)
#define INV_SQRT8           (0.35355339059327379f)
#define MAX_FEEDBACK_GAIN   (0.985f)

static int mr_clampi(int v, int lo, int hi)
{
    return (v < lo) ? lo : ((v > hi) ? hi : v);
}

static float mr_clampf(float v, float lo, float hi)
{
    return (v < lo) ? lo : ((v > hi) ? hi : v);
}

static float mr_flush_denormal(float v)
{
    if (!(fabsf(v) >= 1e-20f))
        return 0.0f;
    return v;
}

static int mr_is_prime(int n)
{
    if (n < 2)
        return 0;
    if (n <= 3)
        return 1;
    if ((n % 2) == 0 || (n % 3) == 0)
        return 0;
    for (int i = 5; i * i <= n; i += 6)
    {
        if ((n % i) == 0 || (n % (i + 2)) == 0)
            return 0;
    }
    return 1;
}

static int mr_next_distinct_prime(int candidate, const int *used, int usedCount)
{
    int p = (candidate < 7) ? 7 : candidate;
    while (1)
    {
        if (mr_is_prime(p))
        {
            int dup = 0;
            for (int i = 0; i < usedCount; i++)
            {
                if (used[i] == p)
                {
                    dup = 1;
                    break;
                }
            }
            if (!dup)
                return p;
        }
        p++;
    }
}

static uint32_t mr_xorshift32(uint32_t *state)
{
    uint32_t x = *state;
    x ^= x << 13;
    x ^= x >> 17;
    x ^= x << 5;
    *state = x;
    return x;
}

static void mr_build_velvet_taps(int *delays, float *gains, int count, int totalSamples, uint32_t seed)
{
    if (totalSamples < count)
        totalSamples = count;
    if (totalSamples > MODERN_REVERB_ER_MAX - 1)
        totalSamples = MODERN_REVERB_ER_MAX - 1;

    float cell = (float)totalSamples / (float)count;
    float energy = 0.0f;
    uint32_t rng = seed;
    int minOffset = totalSamples / 18;
    if (minOffset < 1)
        minOffset = 1;

    for (int i = 0; i < count; i++)
    {
        float u1 = (float)(mr_xorshift32(&rng) & 0x00FFFFFFu) / (float)0x01000000u;
        int sign = (mr_xorshift32(&rng) & 1u) ? 1 : -1;
        int d = minOffset + (int)((i + u1) * cell * 0.94f);
        d = mr_clampi(d, 1, MODERN_REVERB_ER_MAX - 1);
        float t = (float)i / (float)count;
        float g = (float)sign * expf(-1.8f * t);
        delays[i] = d;
        gains[i] = g;
        energy += g * g;
    }

    float norm = (energy > 0.0f) ? (1.0f / sqrtf(energy)) : 0.0f;
    for (int i = 0; i < count; i++)
        gains[i] *= norm;
}

void modernReverbConfigure(ModernReverbState *st, int sampleRate, int preset)
{
    static const float hallDelaysMs[MODERN_REVERB_LINES] = {
        29.0f, 34.7f, 40.3f, 46.1f, 52.3f, 58.9f, 65.3f, 72.1f
    };
    static const float roomDelaysMs[MODERN_REVERB_LINES] = {
        11.3f, 14.9f, 18.7f, 22.9f, 27.1f, 31.7f, 36.1f, 41.3f
    };

    if (!st)
        return;

    int fs = mr_clampi(sampleRate, 8000, 192000);
    int isRoom = (preset == MODERN_PRESET_ROOM);
    const float *baseMs = isRoom ? roomDelaysMs : hallDelaysMs;
    float rt60Dc = isRoom ? 0.75f : 2.60f;
    float rt60Hf = isRoom ? 0.30f : 0.85f;
    float erLenMs = isRoom ? 22.0f : 36.0f;
    float inLpfHz = isRoom ? 14000.0f : 12000.0f;

    memset(st, 0, sizeof(*st));
    st->sampleRate = fs;
    st->preset = isRoom ? MODERN_PRESET_ROOM : MODERN_PRESET_HALL;
    st->dryGain = isRoom ? 0.84f : 0.78f;
    st->erWetGain = isRoom ? 0.22f : 0.16f;
    st->lateWetGain = isRoom ? 0.28f : 0.36f;

    /* Compute scale so delay lines always fit cleanly inside the fixed pool. */
    float sumMs = 0.0f;
    for (int i = 0; i < MODERN_REVERB_LINES; i++)
        sumMs += baseMs[i];
    float rawTotal = sumMs * 0.001f * (float)fs;
    float maxUsable = (float)(MODERN_REVERB_POOL_SIZE - 512);
    float poolScale = (rawTotal > maxUsable && rawTotal > 0.0f) ? (maxUsable / rawTotal) : 1.0f;

    int offset = 0;
    for (int i = 0; i < MODERN_REVERB_LINES; i++)
    {
        int target = (int)lroundf(baseMs[i] * 0.001f * (float)fs * poolScale);
        int len = mr_next_distinct_prime(target, st->lineLen, i);
        int remainingLines = MODERN_REVERB_LINES - i - 1;
        int maxForLine = MODERN_REVERB_POOL_SIZE - offset - (remainingLines * 8);
        if (len > maxForLine)
            len = (maxForLine > 7) ? maxForLine : 7;

        st->lineOffset[i] = offset;
        st->lineLen[i] = len;
        st->linePos[i] = 0;
        offset += len;

        /* Jot proportional absorption: exact target RT60 at DC and Nyquist. */
        float tauSec = (float)len / (float)fs;
        float gDc = powf(10.0f, -3.0f * tauSec / rt60Dc);
        float gHf = powf(10.0f, -3.0f * tauSec / rt60Hf);
        gDc = mr_clampf(gDc, 0.0f, MAX_FEEDBACK_GAIN);
        gHf = mr_clampf(gHf, 0.0f, gDc);
        float ratio = (gDc > 1e-6f) ? mr_clampf(gHf / gDc, 0.05f, 0.999f) : 0.999f;
        float pole = (1.0f - ratio) / (1.0f + ratio);

        st->dampGain[i] = gDc;
        st->dampPole[i] = pole;
        st->dampScale[i] = 1.0f - pole;
    }

    /* Deterministic stereo velvet-noise early diffuser. */
    int erSamples = mr_clampi((int)lroundf(erLenMs * 0.001f * (float)fs), MODERN_REVERB_ER_TAPS, MODERN_REVERB_ER_MAX - 1);
    st->erTapCount = MODERN_REVERB_ER_TAPS;
    mr_build_velvet_taps(st->erTapDelayL, st->erTapGainL, st->erTapCount, erSamples, isRoom ? 0x51A7C3D1u : 0x2B9E4F73u);
    mr_build_velvet_taps(st->erTapDelayR, st->erTapGainR, st->erTapCount, erSamples, isRoom ? 0x9C4E12B7u : 0x7D35A8E9u);

    /* Input gentle one-pole low-pass filter to keep transients smooth. */
    float wc = 2.0f * (float)M_PI * mr_clampf(inLpfHz, 1000.0f, 0.45f * (float)fs) / (float)fs;
    st->inLpfAlpha = mr_clampf(1.0f - expf(-wc), 0.05f, 1.0f);

    /* ~10 Hz one-pole DC blocker on reverb tail outputs. */
    st->dcCoeff = mr_clampf(1.0f - (2.0f * (float)M_PI * 10.0f / (float)fs), 0.95f, 0.9995f);
}

void modernReverbProcess(ModernReverbState *st, float inputL, float inputR, float *outputL, float *outputR)
{
    if (!isfinite(inputL)) inputL = 0.0f;
    if (!isfinite(inputR)) inputR = 0.0f;
    if (!st)
    {
        *outputL = inputL;
        *outputR = inputR;
        return;
    }

    /* Gentle input low-pass conditioning. */
    st->inLpfL = mr_flush_denormal(st->inLpfL + st->inLpfAlpha * (inputL - st->inLpfL));
    st->inLpfR = mr_flush_denormal(st->inLpfR + st->inLpfAlpha * (inputR - st->inLpfR));

    /* Stereo velvet-noise early diffuser. */
    int erPos = st->erPos;
    st->erBufL[erPos] = st->inLpfL;
    st->erBufR[erPos] = st->inLpfR;

    float erL = 0.0f;
    float erR = 0.0f;
    for (int t = 0; t < st->erTapCount; t++)
    {
        int idxL = (erPos - st->erTapDelayL[t]) & MODERN_REVERB_ER_MASK;
        int idxR = (erPos - st->erTapDelayR[t]) & MODERN_REVERB_ER_MASK;
        erL += st->erTapGainL[t] * st->erBufL[idxL];
        erR += st->erTapGainR[t] * st->erBufR[idxR];
    }
    st->erPos = (erPos + 1) & MODERN_REVERB_ER_MASK;

    /* Read the 8 delay lines and apply per-line Jot proportional damping. */
    float x[MODERN_REVERB_LINES];
    for (int i = 0; i < MODERN_REVERB_LINES; i++)
    {
        float raw = st->delayPool[st->lineOffset[i] + st->linePos[i]];
        float filt = st->dampScale[i] * raw + st->dampPole[i] * st->dampState[i];
        filt = mr_flush_denormal(filt);
        st->dampState[i] = filt;
        x[i] = filt * st->dampGain[i];
    }

    /* Exact normalized 8x8 Fast Walsh-Hadamard mixing (unitary: 1 / sqrt(8)). */
    float a0 = x[0] + x[1], a1 = x[0] - x[1];
    float a2 = x[2] + x[3], a3 = x[2] - x[3];
    float a4 = x[4] + x[5], a5 = x[4] - x[5];
    float a6 = x[6] + x[7], a7 = x[6] - x[7];

    float b0 = a0 + a2, b2 = a0 - a2;
    float b1 = a1 + a3, b3 = a1 - a3;
    float b4 = a4 + a6, b6 = a4 - a6;
    float b5 = a5 + a7, b7 = a5 - a7;

    float m[MODERN_REVERB_LINES];
    m[0] = (b0 + b4) * INV_SQRT8;
    m[4] = (b0 - b4) * INV_SQRT8;
    m[1] = (b1 + b5) * INV_SQRT8;
    m[5] = (b1 - b5) * INV_SQRT8;
    m[2] = (b2 + b6) * INV_SQRT8;
    m[6] = (b2 - b6) * INV_SQRT8;
    m[3] = (b3 + b7) * INV_SQRT8;
    m[7] = (b3 - b7) * INV_SQRT8;

    /* Feed diffused stereo input into FDN using orthogonal H8 rows (rows 1 & 2)
     * rotated by atan(1/2) so pure mono (driveL == driveR) excites all 8 lines
     * on the first bounce while keeping exact unit energy and orthogonality to output rows. */
    float driveL = 0.5f * (st->inLpfL + erL) * INV_SQRT8;
    float driveR = 0.5f * (st->inLpfR + erR) * INV_SQRT8;
    static const float inSignL[MODERN_REVERB_LINES] = {
         1.34164079f, -0.44721360f,  0.44721360f, -1.34164079f,
         1.34164079f, -0.44721360f,  0.44721360f, -1.34164079f
    };
    static const float inSignR[MODERN_REVERB_LINES] = {
         0.44721360f,  1.34164079f, -1.34164079f, -0.44721360f,
         0.44721360f,  1.34164079f, -1.34164079f, -0.44721360f
    };

    for (int i = 0; i < MODERN_REVERB_LINES; i++)
    {
        int pos = st->linePos[i];
        st->delayPool[st->lineOffset[i] + pos] = mr_flush_denormal(m[i] + inSignL[i] * driveL + inSignR[i] * driveR);
        pos++;
        if (pos >= st->lineLen[i])
            pos = 0;
        st->linePos[i] = pos;
    }

    /* Extract decorrelated stereo tail using orthogonal H8 rows (rows 3 & 4). */
    float lateL = ((x[0] - x[1] - x[2] + x[3]) + (x[4] - x[5] - x[6] + x[7])) * INV_SQRT8;
    float lateR = ((x[0] + x[1] + x[2] + x[3]) - (x[4] + x[5] + x[6] + x[7])) * INV_SQRT8;

    float tailL = st->erWetGain * erL + st->lateWetGain * lateL;
    float tailR = st->erWetGain * erR + st->lateWetGain * lateR;

    /* One-pole DC blocker on wet reverb tail only (dry signal stays pristine). */
    float dcL = mr_flush_denormal((tailL - st->dcPrevInL) + st->dcCoeff * st->dcPrevOutL);
    float dcR = mr_flush_denormal((tailR - st->dcPrevInR) + st->dcCoeff * st->dcPrevOutR);
    st->dcPrevInL = tailL;
    st->dcPrevOutL = dcL;
    st->dcPrevInR = tailR;
    st->dcPrevOutR = dcR;

    *outputL = st->dryGain * inputL + dcL;
    *outputR = st->dryGain * inputR + dcR;
}
