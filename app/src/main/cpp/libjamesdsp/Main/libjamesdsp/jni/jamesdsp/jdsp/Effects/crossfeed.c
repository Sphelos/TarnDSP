#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <math.h>
#include <float.h>
#include "../jdsp_header.h"

#ifndef M_PI
#define M_PI 3.14159265358979323846
#endif

/*
 * Jot, Lukin & Landschoot (AES 153rd Convention, 2022) 2x2 quasi-allpass
 * diffuse-tail binaural externalization stage, paired with frontal HRTF
 * convolution (or a lightweight Woodworth ITD/ILD fallback when assets are
 * absent).
 */
#define BINAURAL_EXT_DIFF_MAX   (1024)
#define BINAURAL_EXT_ITD_MAX    (128)
#define BINAURAL_EXT_MEAN_MS    (2.943f)
#define BINAURAL_EXT_DIFF_FRAC  (0.2874f)   /* 28.74% L/R delay spread */
#define BINAURAL_EXT_FB_GAIN    (0.7214f)   /* ~50 ms natural diffuse tail */
#define BINAURAL_EXT_ROT_CS     (0.7071067811865475f) /* cos(pi/4) = sin(pi/4) */
#define BINAURAL_EXT_DRY_MIX    (0.92f)
#define BINAURAL_EXT_WET_MIX    (0.22f)

typedef struct BinauralExtState
{
	int sampleRate;

	/* Analytical frontal ITD/ILD fallback (used only when hrtf_short is unloaded). */
	float itdBufL[BINAURAL_EXT_ITD_MAX];
	float itdBufR[BINAURAL_EXT_ITD_MAX];
	int itdPos;
	int itdDelay;
	float ildAlpha;
	float ildStateL;
	float ildStateR;

	/* 2x2 quasi-allpass diffuse-tail externalizer. */
	float diffBufL[BINAURAL_EXT_DIFF_MAX];
	float diffBufR[BINAURAL_EXT_DIFF_MAX];
	int diffPosL;
	int diffPosR;
	int diffLenL;
	int diffLenR;
	float diffOutGain;
	float dampAlpha;
	float dampStateL;
	float dampStateR;

	/* Output DC blocker on the wet diffuse tail (~15 Hz). */
	float dcCoeff;
	float dcPrevInL;
	float dcPrevOutL;
	float dcPrevInR;
	float dcPrevOutR;
} BinauralExtState;

static inline float bx_flush_denormal(float v)
{
	if (!(fabsf(v) >= 1e-20f))
		return 0.0f;
	return v;
}

static int bx_gcd(int a, int b)
{
	while (b != 0)
	{
		int t = a % b;
		a = b;
		b = t;
	}
	return a;
}

static inline int bx_clampi(int v, int lo, int hi)
{
	return (v < lo) ? lo : ((v > hi) ? hi : v);
}

static void BinauralExtConfigure(BinauralExtState *st, int sampleRate)
{
	if (!st)
		return;
	int fs = bx_clampi(sampleRate, 8000, 192000);
	memset(st, 0, sizeof(*st));
	st->sampleRate = fs;

	/* Analytical frontal stereo speaker (+/-30 deg) ITD (~0.25 ms) + head-shadow ILD (~1.8 kHz). */
	st->itdDelay = bx_clampi((int)lroundf(0.00025f * (float)fs), 1, BINAURAL_EXT_ITD_MAX - 1);
	float ildWc = 2.0f * (float)M_PI * 1800.0f / (float)fs;
	st->ildAlpha = 1.0f - expf(-ildWc);

	/* 2x2 quasi-allpass delays: mean 2.943 ms, 28.74% L/R difference. */
	float halfSpread = 0.5f * BINAURAL_EXT_DIFF_FRAC;
	float delayMsL = BINAURAL_EXT_MEAN_MS * (1.0f - halfSpread);
	float delayMsR = BINAURAL_EXT_MEAN_MS * (1.0f + halfSpread);
	st->diffLenL = bx_clampi((int)lroundf(delayMsL * 0.001f * (float)fs), 4, BINAURAL_EXT_DIFF_MAX);
	st->diffLenR = bx_clampi((int)lroundf(delayMsR * 0.001f * (float)fs), 4, BINAURAL_EXT_DIFF_MAX);
	if (st->diffLenR == st->diffLenL && st->diffLenR < BINAURAL_EXT_DIFF_MAX)
		st->diffLenR++;
	while (bx_gcd(st->diffLenL, st->diffLenR) > 1 && st->diffLenR < BINAURAL_EXT_DIFF_MAX)
		st->diffLenR++;
	if (bx_gcd(st->diffLenL, st->diffLenR) > 1)
	{
		int r = st->diffLenR - 1;
		while (r >= 4 && bx_gcd(st->diffLenL, r) > 1)
			r--;
		if (r >= 4)
			st->diffLenR = r;
	}

	/* Exact unit-energy tap scaling for delayed feedback output: sqrt(1 - g^2). */
	st->diffOutGain = sqrtf(1.0f - BINAURAL_EXT_FB_GAIN * BINAURAL_EXT_FB_GAIN);

	/* Gentle ~9 kHz one-pole air absorption inside the feedback loop (~50 ms tail). */
	float dampHz = 9000.0f;
	if (dampHz > 0.42f * (float)fs)
		dampHz = 0.42f * (float)fs;
	st->dampAlpha = 1.0f - expf(-2.0f * (float)M_PI * dampHz / (float)fs);

	/* ~15 Hz DC blocker on the diffuse wet tail. */
	float dc = 1.0f - (2.0f * (float)M_PI * 15.0f / (float)fs);
	if (dc < 0.95f) dc = 0.95f;
	if (dc > 0.9995f) dc = 0.9995f;
	st->dcCoeff = dc;
}

static void BinauralExtFree(JamesDSPLib *jdsp)
{
	if (jdsp->advXF.binauralExt)
	{
		free(jdsp->advXF.binauralExt);
		jdsp->advXF.binauralExt = 0;
	}
}

static void BinauralExtProcessFallback(BinauralExtState *st, float *bufL, float *bufR, size_t n)
{
	const float ipsiGain = 0.70f;
	const float contraGain = 0.30f;
	for (size_t i = 0; i < n; i++)
	{
		float inL = bufL[i];
		float inR = bufR[i];
		if (!isfinite(inL)) inL = 0.0f;
		if (!isfinite(inR)) inR = 0.0f;
		int pos = st->itdPos;
		st->itdBufL[pos] = inL;
		st->itdBufR[pos] = inR;

		int rpos = pos - st->itdDelay;
		if (rpos < 0)
			rpos += BINAURAL_EXT_ITD_MAX;
		float delL = st->itdBufL[rpos];
		float delR = st->itdBufR[rpos];
		pos++;
		if (pos >= BINAURAL_EXT_ITD_MAX)
			pos = 0;
		st->itdPos = pos;

		st->ildStateL = bx_flush_denormal(st->ildStateL + st->ildAlpha * (delL - st->ildStateL));
		st->ildStateR = bx_flush_denormal(st->ildStateR + st->ildAlpha * (delR - st->ildStateR));

		bufL[i] = ipsiGain * inL + contraGain * st->ildStateR;
		bufR[i] = ipsiGain * inR + contraGain * st->ildStateL;
	}
}

static void BinauralExtProcessDiffuse(BinauralExtState *st, float *bufL, float *bufR, size_t n)
{
	for (size_t i = 0; i < n; i++)
	{
		float dryL = bufL[i];
		float dryR = bufR[i];
		if (!isfinite(dryL)) dryL = 0.0f;
		if (!isfinite(dryR)) dryR = 0.0f;

		/* Read delayed lines & apply gentle one-pole damping (quasi-allpass loop). */
		float vL = st->diffBufL[st->diffPosL];
		float vR = st->diffBufR[st->diffPosR];
		st->dampStateL = bx_flush_denormal(st->dampStateL + st->dampAlpha * (vL - st->dampStateL));
		st->dampStateR = bx_flush_denormal(st->dampStateR + st->dampAlpha * (vR - st->dampStateR));

		/* Orthogonal pi/4 crossfeed rotation matrix. */
		float rL = BINAURAL_EXT_ROT_CS * (st->dampStateL - st->dampStateR);
		float rR = BINAURAL_EXT_ROT_CS * (st->dampStateL + st->dampStateR);

		/* Feedback write into delay lines. */
		st->diffBufL[st->diffPosL] = bx_flush_denormal(dryL + BINAURAL_EXT_FB_GAIN * rL);
		st->diffBufR[st->diffPosR] = bx_flush_denormal(dryR + BINAURAL_EXT_FB_GAIN * rR);

		st->diffPosL++;
		if (st->diffPosL >= st->diffLenL)
			st->diffPosL = 0;
		st->diffPosR++;
		if (st->diffPosR >= st->diffLenR)
			st->diffPosR = 0;

		/* Delayed diffuse tap avoids instant t=0 comb cancellation with direct sound. */
		float rawWetL = st->diffOutGain * rL;
		float rawWetR = st->diffOutGain * rR;

		float wetL = bx_flush_denormal((rawWetL - st->dcPrevInL) + st->dcCoeff * st->dcPrevOutL);
		float wetR = bx_flush_denormal((rawWetR - st->dcPrevInR) + st->dcCoeff * st->dcPrevOutR);
		st->dcPrevInL = rawWetL;
		st->dcPrevOutL = wetL;
		st->dcPrevInR = rawWetR;
		st->dcPrevOutR = wetR;

		bufL[i] = BINAURAL_EXT_DRY_MIX * dryL + BINAURAL_EXT_WET_MIX * wetL;
		bufR[i] = BINAURAL_EXT_DRY_MIX * dryR + BINAURAL_EXT_WET_MIX * wetR;
	}
}

void CrossfeedConstructor(JamesDSPLib *jdsp)
{
	memset(&jdsp->advXF, 0, sizeof(jdsp->advXF));
}

void CrossfeedDestructor(JamesDSPLib *jdsp)
{
	for (int i = 0; i < 3; i++)
	{
		if (jdsp->advXF.conv[i])
		{
			FFTConvolver2x4x2Free(jdsp->advXF.conv[i]);
			free(jdsp->advXF.conv[i]);
			jdsp->advXF.conv[i] = 0;
		}
	}
	if (jdsp->advXF.convLong_T_S)
	{
		TwoStageFFTConvolver2x4x2Free(jdsp->advXF.convLong_T_S);
		free(jdsp->advXF.convLong_T_S);
		jdsp->advXF.convLong_T_S = 0;
	}
	if (jdsp->advXF.convLong_S_S)
	{
		FFTConvolver2x4x2Free(jdsp->advXF.convLong_S_S);
		free(jdsp->advXF.convLong_S_S);
		jdsp->advXF.convLong_S_S = 0;
	}
	BinauralExtFree(jdsp);
	jdsp->advXF.process = 0;
}

void CrossfeedProcessFFTConvolver2x4x2(JamesDSPLib *jdsp, size_t n)
{
	if (jdsp->advXF.convLong_S_S)
		FFTConvolver2x4x2Process(jdsp->advXF.convLong_S_S, jdsp->tmpBuffer[0], jdsp->tmpBuffer[1], jdsp->tmpBuffer[0], jdsp->tmpBuffer[1], (unsigned int)n);
}

void CrossfeedProcessTwoStageFFTConvolver2x4x2(JamesDSPLib *jdsp, size_t n)
{
	if (jdsp->advXF.convLong_T_S)
		TwoStageFFTConvolver2x4x2Process(jdsp->advXF.convLong_T_S, jdsp->tmpBuffer[0], jdsp->tmpBuffer[1], jdsp->tmpBuffer[0], jdsp->tmpBuffer[1], (unsigned int)n);
}

void CrossfeedEnable(JamesDSPLib *jdsp, char enable)
{
	jdsp_lock(jdsp);
	if (enable && jdsp->advXF.mode >= 2)
	{
		if (!jdsp->blobsLoaded || jdsp->blobsFs != jdsp->fs)
			JamesDSPRefreshBlob(jdsp, (double)jdsp->fs);

		if (jdsp->crossfeedForceRefresh)
		{
			CrossfeedDestructor(jdsp);
			jdsp->crossfeedForceRefresh = 0;
		}

		/* Lazily allocate ONLY the single convolver required for the active preset,
		 * freeing any other preset's convolver so switching modes never balloons RAM. */
		if (jdsp->advXF.mode < 5 || jdsp->advXF.mode == 6)
		{
			int idx = (jdsp->advXF.mode == 6) ? 0 : (jdsp->advXF.mode - 2);
			for (int i = 0; i < 3; i++)
			{
				if (i != idx && jdsp->advXF.conv[i])
				{
					FFTConvolver2x4x2Free(jdsp->advXF.conv[i]);
					free(jdsp->advXF.conv[i]);
					jdsp->advXF.conv[i] = 0;
				}
			}
			if (jdsp->advXF.convLong_T_S)
			{
				TwoStageFFTConvolver2x4x2Free(jdsp->advXF.convLong_T_S);
				free(jdsp->advXF.convLong_T_S);
				jdsp->advXF.convLong_T_S = 0;
				jdsp->advXF.process = 0;
			}
			if (jdsp->advXF.convLong_S_S)
			{
				FFTConvolver2x4x2Free(jdsp->advXF.convLong_S_S);
				free(jdsp->advXF.convLong_S_S);
				jdsp->advXF.convLong_S_S = 0;
				jdsp->advXF.process = 0;
			}
			if (!jdsp->advXF.conv[idx] && jdsp->blobsCh1[idx] && jdsp->blobsResampledLen > 0)
			{
				jdsp->advXF.conv[idx] = (FFTConvolver2x4x2 *)malloc(sizeof(FFTConvolver2x4x2));
				if (jdsp->advXF.conv[idx])
				{
					FFTConvolver2x4x2Init(jdsp->advXF.conv[idx]);
					FFTConvolver2x4x2LoadImpulseResponse(
						jdsp->advXF.conv[idx],
						(unsigned int)jdsp->blockSize,
						jdsp->blobsCh1[idx], jdsp->blobsCh2[idx], jdsp->blobsCh3[idx], jdsp->blobsCh4[idx],
						jdsp->blobsResampledLen
					);
				}
			}
			if (jdsp->advXF.mode == 6)
			{
				if (!jdsp->advXF.binauralExt)
				{
					jdsp->advXF.binauralExt = (BinauralExtState *)calloc(1, sizeof(BinauralExtState));
					if (jdsp->advXF.binauralExt)
						BinauralExtConfigure(jdsp->advXF.binauralExt, (int)jdsp->fs);
				}
				else if (jdsp->advXF.binauralExt->sampleRate != (int)jdsp->fs)
				{
					BinauralExtConfigure(jdsp->advXF.binauralExt, (int)jdsp->fs);
				}
			}
			else
			{
				BinauralExtFree(jdsp);
			}
		}
		else
		{
			BinauralExtFree(jdsp);
			for (int i = 0; i < 3; i++)
			{
				if (jdsp->advXF.conv[i])
				{
					FFTConvolver2x4x2Free(jdsp->advXF.conv[i]);
					free(jdsp->advXF.conv[i]);
					jdsp->advXF.conv[i] = 0;
				}
			}
			int hasLongConv = (jdsp->advXF.convLong_S_S != 0 || jdsp->advXF.convLong_T_S != 0);
			if (!hasLongConv && jdsp->hrtfblobsResampled[0] && jdsp->frameLenSVirResampled > 0)
			{
				unsigned int seg2Len = 0;
				if (selectConvPartitions(jdsp, jdsp->frameLenSVirResampled, &seg2Len) == 1)
				{
					jdsp->advXF.convLong_S_S = (FFTConvolver2x4x2 *)malloc(sizeof(FFTConvolver2x4x2));
					if (jdsp->advXF.convLong_S_S)
					{
						FFTConvolver2x4x2Init(jdsp->advXF.convLong_S_S);
						FFTConvolver2x4x2LoadImpulseResponse(
							jdsp->advXF.convLong_S_S,
							(unsigned int)jdsp->blockSize,
							jdsp->hrtfblobsResampled[0], jdsp->hrtfblobsResampled[1],
							jdsp->hrtfblobsResampled[2], jdsp->hrtfblobsResampled[3],
							jdsp->frameLenSVirResampled
						);
						jdsp->advXF.process = CrossfeedProcessFFTConvolver2x4x2;
					}
				}
				else
				{
					jdsp->advXF.convLong_T_S = (TwoStageFFTConvolver2x4x2 *)malloc(sizeof(TwoStageFFTConvolver2x4x2));
					if (jdsp->advXF.convLong_T_S)
					{
						TwoStageFFTConvolver2x4x2Init(jdsp->advXF.convLong_T_S);
						TwoStageFFTConvolver2x4x2LoadImpulseResponse(
							jdsp->advXF.convLong_T_S,
							(unsigned int)jdsp->blockSize,
							seg2Len,
							jdsp->hrtfblobsResampled[0], jdsp->hrtfblobsResampled[1],
							jdsp->hrtfblobsResampled[2], jdsp->hrtfblobsResampled[3],
							jdsp->frameLenSVirResampled
						);
						jdsp->advXF.process = CrossfeedProcessTwoStageFFTConvolver2x4x2;
					}
				}
			}
		}
	}
	if (jdsp->advXF.mode < 2 && !jdsp->advXF.customBs2b)
	{
		BinauralExtFree(jdsp);
		memset(&jdsp->advXF.bs2b, 0, sizeof(jdsp->advXF.bs2b));
		BS2BInit(&jdsp->advXF.bs2b[0], (unsigned int)jdsp->fs, BS2B_CMOY_CLEVEL);
		BS2BInit(&jdsp->advXF.bs2b[1], (unsigned int)jdsp->fs, BS2B_JMEIER_CLEVEL);
	}
	if (enable)
		jdsp->crossfeedEnabled = 1;
	jdsp_unlock(jdsp);
}

void CrossfeedDisable(JamesDSPLib *jdsp)
{
	jdsp_lock(jdsp);
	jdsp->crossfeedEnabled = 0;
	jdsp_unlock(jdsp);
}

void CrossfeedChangeMode(JamesDSPLib *jdsp, int nMode)
{
	jdsp_lock(jdsp);
	if (nMode < 0)
		nMode = 0;
	if (nMode > 6)
		nMode = 6;
	jdsp->advXF.customBs2b = 0;
	if (nMode < 2)
	{
		memset(&jdsp->advXF.bs2b, 0, sizeof(jdsp->advXF.bs2b));
		if (!nMode)
			BS2BInit(&jdsp->advXF.bs2b[0], (unsigned int)jdsp->fs, BS2B_CMOY_CLEVEL);
		else
			BS2BInit(&jdsp->advXF.bs2b[1], (unsigned int)jdsp->fs, BS2B_JMEIER_CLEVEL);
	}
	jdsp->advXF.mode = nMode;
	jdsp_unlock(jdsp);
}

void CrossfeedProcess(JamesDSPLib *jdsp, size_t n)
{
	if (jdsp->advXF.mode < 2)
	{
		double tmpL, tmpR;
		for (size_t i = 0; i < n; i++)
		{
			tmpL = (double)jdsp->tmpBuffer[0][i];
			tmpR = (double)jdsp->tmpBuffer[1][i];
			BS2BProcess(&jdsp->advXF.bs2b[jdsp->advXF.mode], &tmpL, &tmpR);
			jdsp->tmpBuffer[0][i] = (float)tmpL;
			jdsp->tmpBuffer[1][i] = (float)tmpR;
		}
	}
	else if (jdsp->advXF.mode < 5)
	{
		int idx = jdsp->advXF.mode - 2;
		if (jdsp->advXF.conv[idx])
			FFTConvolver2x4x2Process(jdsp->advXF.conv[idx], jdsp->tmpBuffer[0], jdsp->tmpBuffer[1], jdsp->tmpBuffer[0], jdsp->tmpBuffer[1], (unsigned int)n);
	}
	else if (jdsp->advXF.mode == 6)
	{
		BinauralExtState *st = jdsp->advXF.binauralExt;
		if (st && st->sampleRate != (int)jdsp->fs)
			BinauralExtConfigure(st, (int)jdsp->fs);
		if (jdsp->advXF.conv[0])
			FFTConvolver2x4x2Process(jdsp->advXF.conv[0], jdsp->tmpBuffer[0], jdsp->tmpBuffer[1], jdsp->tmpBuffer[0], jdsp->tmpBuffer[1], (unsigned int)n);
		else if (st)
			BinauralExtProcessFallback(st, jdsp->tmpBuffer[0], jdsp->tmpBuffer[1], n);
		if (st)
			BinauralExtProcessDiffuse(st, jdsp->tmpBuffer[0], jdsp->tmpBuffer[1], n);
	}
	else if (jdsp->advXF.process)
	{
		jdsp->advXF.process(jdsp, (unsigned int)n);
	}
}
