#include <math.h>
#include <string.h>
#include "jdsp_header.h"

/*
 * IEC 61672-1:2013 A-Weighting + ITU-T H.870 / WHO Ear Safety DSP Module.
 *
 * Signal flow (runs just before JLimiterProcess when jdsp->earSafetyEnabled != 0):
 *   1. Stereo IEC 61672-1 A-weighting filter (3 cascaded bilinear biquads with
 *      exact pre-warped poles and exact 1 kHz digital magnitude normalization).
 *   2. Dual-time-constant RMS power detectors:
 *        - Fast (125 ms, IEC Fast) for live ~dBA readout and Instant Spike Guard.
 *        - Slow (1000 ms, IEC Slow) for musical Smart Auto-Guard sustained ceiling.
 *   3. Smooth zipper-free gain reduction (optional Spike Guard and/or Auto-Guard).
 *      In Monitor-Only mode (both guards off), audio passes through untouched.
 */

static inline double aWeightBiquadTick(AWeightBiquad *b, double x, int ch)
{
	double y;
	if (ch == 0)
	{
		y = b->b0 * x + b->z1L;
		b->z1L = b->b1 * x - b->a1 * y + b->z2L;
		b->z2L = b->b2 * x - b->a2 * y;
	}
	else
	{
		y = b->b0 * x + b->z1R;
		b->z1R = b->b1 * x - b->a1 * y + b->z2R;
		b->z2R = b->b2 * x - b->a2 * y;
	}
	return y;
}

static void evalBiquadMagSq(const AWeightBiquad *b, double w, double *outMagSq)
{
	const double cw = cos(w);
	const double sw = sin(w);
	const double c2w = cos(2.0 * w);
	const double s2w = sin(2.0 * w);

	const double nr = b->b0 + b->b1 * cw + b->b2 * c2w;
	const double ni = -(b->b1 * sw + b->b2 * s2w);
	const double dr = 1.0 + b->a1 * cw + b->a2 * c2w;
	const double di = -(b->a1 * sw + b->a2 * s2w);

	const double num = nr * nr + ni * ni;
	const double den = dr * dr + di * di;
	*outMagSq = (den > 1e-24) ? (num / den) : 1.0;
}

void EarSafetyRefresh(JamesDSPLib *jdsp)
{
	EarSafety *es = &jdsp->earSafety;
	double fs = (double)jdsp->fs;
	if (fs < 8000.0)
		fs = 48000.0;

	/* IEC 61672-1 analog pole frequencies (Hz) */
	const double f1 = 20.598997;
	const double f2 = 107.65265;
	const double f3 = 737.86223;
	const double f4 = 12194.217;
	const double maxF = fs * 0.48;

	const double c = 2.0 * fs;
	const double w1 = c * tan(M_PI * fmin(f1, maxF) / fs);
	const double w2 = c * tan(M_PI * fmin(f2, maxF) / fs);
	const double w3 = c * tan(M_PI * fmin(f3, maxF) / fs);
	const double w4 = c * tan(M_PI * fmin(f4, maxF) / fs);

	const double p1 = (c - w1) / (c + w1);
	const double p2 = (c - w2) / (c + w2);
	const double p3 = (c - w3) / (c + w3);
	const double p4 = (c - w4) / (c + w4);

	/* Stage 0: HPF2 double pole at f1, double zero at DC */
	es->aWeight[0].b0 = 1.0;
	es->aWeight[0].b1 = -2.0;
	es->aWeight[0].b2 = 1.0;
	es->aWeight[0].a1 = -2.0 * p1;
	es->aWeight[0].a2 = p1 * p1;

	/* Stage 1: HPF2 poles at f2 and f3, double zero at DC */
	es->aWeight[1].b0 = 1.0;
	es->aWeight[1].b1 = -2.0;
	es->aWeight[1].b2 = 1.0;
	es->aWeight[1].a1 = -(p2 + p3);
	es->aWeight[1].a2 = p2 * p3;

	/* Stage 2: LPF2 double pole at f4 */
	es->aWeight[2].b0 = 1.0;
	es->aWeight[2].b1 = 2.0;
	es->aWeight[2].b2 = 1.0;
	es->aWeight[2].a1 = -2.0 * p4;
	es->aWeight[2].a2 = p4 * p4;

	/* Exact 0.000 dB digital normalization at 1000 Hz */
	const double w1k = 2.0 * M_PI * 1000.0 / fs;
	double m0 = 1.0, m1 = 1.0, m2 = 1.0;
	evalBiquadMagSq(&es->aWeight[0], w1k, &m0);
	evalBiquadMagSq(&es->aWeight[1], w1k, &m1);
	evalBiquadMagSq(&es->aWeight[2], w1k, &m2);
	const double totalMag = sqrt(fmax(m0 * m1 * m2, 1e-24));
	const double invGain = 1.0 / totalMag;
	es->aWeight[2].b0 *= invGain;
	es->aWeight[2].b1 *= invGain;
	es->aWeight[2].b2 *= invGain;

	/* Time-weighting & gain-smoothing coefficients */
	es->fastAlpha = 1.0 - exp(-1.0 / (fs * 0.125));
	es->slowAlpha = 1.0 - exp(-1.0 / (fs * 1.000));
	es->spikeAttackAlpha = 1.0 - exp(-1.0 / (fs * 0.025));
	es->spikeReleaseAlpha = 1.0 - exp(-1.0 / (fs * 0.600));
	es->guardAttackAlpha = 1.0 - exp(-1.0 / (fs * 0.250));
	es->guardReleaseAlpha = 1.0 - exp(-1.0 / (fs * 1.800));
}

void EarSafetyConstructor(JamesDSPLib *jdsp)
{
	memset(&jdsp->earSafety, 0, sizeof(EarSafety));
	jdsp->earSafetyEnabled = 0;
	jdsp->earSafety.autoGuardEnabled = 0;
	jdsp->earSafety.spikeGuardEnabled = 1;
	jdsp->earSafety.speakerPaused = 0;
	jdsp->earSafety.maxSplDb = 100.0;
	jdsp->earSafety.ceilingDba = 82.0;
	jdsp->earSafety.volumeDb = 0.0;
	jdsp->earSafety.spikeGain = 1.0;
	jdsp->earSafety.guardGain = 1.0;
	jdsp->earSafety.currentEstimatedDba = 0.0f;
	jdsp->earSafety.currentReductionDb = 0.0f;
	jdsp->earSafety.currentAWeightedDbfs = -96.0f;
	EarSafetyRefresh(jdsp);
}

void EarSafetySetParams(JamesDSPLib *jdsp, int autoGuard, int spikeGuard, double maxSplDb, double ceilingDba)
{
	jdsp_lock(jdsp);
	EarSafety *es = &jdsp->earSafety;
	if (maxSplDb < 75.0) maxSplDb = 75.0;
	if (maxSplDb > 130.0) maxSplDb = 130.0;
	if (ceilingDba < 65.0) ceilingDba = 65.0;
	if (ceilingDba > 100.0) ceilingDba = 100.0;

	es->autoGuardEnabled = autoGuard ? 1 : 0;
	es->spikeGuardEnabled = spikeGuard ? 1 : 0;
	es->maxSplDb = maxSplDb;
	es->ceilingDba = ceilingDba;
	jdsp_unlock(jdsp);
}

void EarSafetySetVolume(JamesDSPLib *jdsp, double volumeDb)
{
	jdsp_lock(jdsp);
	if (volumeDb > 0.0) volumeDb = 0.0;
	if (volumeDb < -90.0) volumeDb = -90.0;
	jdsp->earSafety.volumeDb = volumeDb;
	jdsp_unlock(jdsp);
}

void EarSafetySetSpeakerPaused(JamesDSPLib *jdsp, int paused)
{
	jdsp_lock(jdsp);
	jdsp->earSafety.speakerPaused = paused ? 1 : 0;
	jdsp_unlock(jdsp);
}

void EarSafetyEnable(JamesDSPLib *jdsp)
{
	jdsp_lock(jdsp);
	EarSafety *es = &jdsp->earSafety;
	for (int s = 0; s < 3; s++)
	{
		es->aWeight[s].z1L = es->aWeight[s].z2L = 0.0;
		es->aWeight[s].z1R = es->aWeight[s].z2R = 0.0;
	}
	es->fastPower = 0.0;
	es->slowPower = 0.0;
	es->spikeGain = 1.0;
	es->guardGain = 1.0;
	es->currentEstimatedDba = 0.0f;
	es->currentReductionDb = 0.0f;
	es->currentAWeightedDbfs = -96.0f;
	EarSafetyRefresh(jdsp);
	jdsp->earSafetyEnabled = 1;
	jdsp_unlock(jdsp);
}

void EarSafetyDisable(JamesDSPLib *jdsp)
{
	jdsp_lock(jdsp);
	jdsp->earSafetyEnabled = 0;
	jdsp->earSafety.spikeGain = 1.0;
	jdsp->earSafety.guardGain = 1.0;
	jdsp->earSafety.currentEstimatedDba = 0.0f;
	jdsp->earSafety.currentReductionDb = 0.0f;
	jdsp->earSafety.currentAWeightedDbfs = -96.0f;
	jdsp_unlock(jdsp);
}

void EarSafetyProcess(JamesDSPLib *jdsp, size_t n)
{
	EarSafety *es = &jdsp->earSafety;
	float *x1 = jdsp->tmpBuffer[0];
	float *x2 = jdsp->tmpBuffer[1];

	const int paused = es->speakerPaused;
	const int spikeOn = !paused && es->spikeGuardEnabled;
	const int guardOn = !paused && es->autoGuardEnabled;
	const double splOffset = es->maxSplDb + es->volumeDb;
	const double ceilingDba = es->ceilingDba;
	const double spikeCeilingDba = ceilingDba + 3.0;
	const double fastAlpha = es->fastAlpha;
	const double slowAlpha = es->slowAlpha;
	const double spikeAtk = es->spikeAttackAlpha;
	const double spikeRel = paused ? es->fastAlpha : es->spikeReleaseAlpha;
	const double guardAtk = es->guardAttackAlpha;
	const double guardRel = paused ? es->fastAlpha : es->guardReleaseAlpha;

	double fastP = es->fastPower;
	double slowP = es->slowPower;
	double spikeG = es->spikeGain;
	double guardG = es->guardGain;
	if (!isfinite(fastP)) fastP = 0.0;
	if (!isfinite(slowP)) slowP = 0.0;
	if (!isfinite(spikeG)) spikeG = 1.0;
	if (!isfinite(guardG)) guardG = 1.0;

	AWeightBiquad *b0 = &es->aWeight[0];
	AWeightBiquad *b1 = &es->aWeight[1];
	AWeightBiquad *b2 = &es->aWeight[2];

	/* Compute power thresholds once per block to avoid per-sample log10/pow */
	const double spikeThreshDb = fmin(spikeCeilingDba - splOffset, -6.0);
	const double spikeThreshP = pow(10.0, spikeThreshDb * 0.1);
	const double guardThreshDb = ceilingDba - splOffset;
	const double guardThreshP = pow(10.0, guardThreshDb * 0.1);
	const double minGain = 0.06309573444801933; /* -24 dB floor */

	for (size_t i = 0; i < n; i++)
	{
		double inL = (double)x1[i];
		double inR = (double)x2[i];
		if (!isfinite(inL)) { inL = 0.0; x1[i] = 0.0f; }
		if (!isfinite(inR)) { inR = 0.0; x2[i] = 0.0f; }

		if (!paused)
		{
			double yL = aWeightBiquadTick(b0, inL, 0);
			yL = aWeightBiquadTick(b1, yL, 0);
			yL = aWeightBiquadTick(b2, yL, 0);

			double yR = aWeightBiquadTick(b0, inR, 1);
			yR = aWeightBiquadTick(b1, yR, 1);
			yR = aWeightBiquadTick(b2, yR, 1);

			if (!isfinite(yL) || !isfinite(yR))
			{
				for (int s = 0; s < 3; s++)
				{
					es->aWeight[s].z1L = es->aWeight[s].z2L = 0.0;
					es->aWeight[s].z1R = es->aWeight[s].z2R = 0.0;
				}
				yL = 0.0;
				yR = 0.0;
			}

			/* Worst-ear sine-referenced power: full-scale 1 kHz stereo or hard-panned sine -> p = 1.0 (0 dBFS) */
			const double p = 2.0 * fmax(yL * yL, yR * yR);
			fastP += fastAlpha * (p - fastP);
			slowP += slowAlpha * (p - slowP);
		}
		else
		{
			fastP *= (1.0 - fastAlpha);
			slowP *= (1.0 - slowAlpha);
		}
		if (!isfinite(fastP)) fastP = 0.0;
		if (!isfinite(slowP)) slowP = 0.0;

		double spikeTarget = 1.0;
		if (spikeOn && fastP > spikeThreshP)
		{
			spikeTarget = sqrt(spikeThreshP / fastP);
			if (spikeTarget < minGain) spikeTarget = minGain;
		}
		const double sAlpha = (spikeTarget < spikeG) ? spikeAtk : spikeRel;
		spikeG += sAlpha * (spikeTarget - spikeG);
		if (!isfinite(spikeG)) spikeG = 1.0;

		double guardTarget = 1.0;
		if (guardOn && slowP > guardThreshP)
		{
			guardTarget = sqrt(guardThreshP / slowP);
			if (guardTarget < minGain) guardTarget = minGain;
		}
		const double gAlpha = (guardTarget < guardG) ? guardAtk : guardRel;
		guardG += gAlpha * (guardTarget - guardG);
		if (!isfinite(guardG)) guardG = 1.0;

		const double g = (spikeG < guardG) ? spikeG : guardG;
		if (g < 0.99999)
		{
			x1[i] = (float)(inL * g);
			x2[i] = (float)(inR * g);
		}
	}

	/* Flush tiny subnormals */
	if (fastP < 1e-18) fastP = 0.0;
	if (slowP < 1e-18) slowP = 0.0;
	es->fastPower = fastP;
	es->slowPower = slowP;
	es->spikeGain = spikeG;
	es->guardGain = guardG;

	const double appliedG = (spikeG < guardG) ? spikeG : guardG;
	const double redDb = (appliedG < 0.99999) ? (20.0 * log10(fmax(appliedG, 1e-4))) : 0.0;
	es->currentReductionDb = (float)redDb;

	if (paused || fastP <= 1e-10)
	{
		es->currentAWeightedDbfs = -96.0f;
		es->currentEstimatedDba = 0.0f;
	}
	else
	{
		const double fastDbfs = 10.0 * log10(fastP) + redDb;
		const double estDba = fastDbfs + splOffset;
		es->currentAWeightedDbfs = (float)fastDbfs;
		es->currentEstimatedDba = (estDba > 0.0) ? (float)estDba : 0.0f;
	}
}
