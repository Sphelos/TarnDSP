/*
 * ISO 226:2023 Dynamic Equal-Loudness Compensation
 *
 * References:
 *   - ISO 226:2023, "Acoustics — Normal equal-loudness-level contours"
 *   - L. Fierro, J. Rämö, V. Välimäki, "Adaptive Loudness Compensation in Music
 *     Listening", Proc. SMC 2019 (Aalto University)
 *   - P. Prasad, "A Low Complexity Approach for Loudness Compensation",
 *     AES 129th Convention (2010)
 *   - V. Zavalishin, "The Art of VA Filter Design" (TPT/ZDF State-Variable
 *     Shelving Filters for zipper-free real-time gain modulation)
 *
 * Human hearing loses bass and subtle upper-treble sensitivity as playback volume
 * drops below mastering levels (~80 dB SPL). This module tracks Android's live
 * volume attenuation and applies smooth, click-free TPT/ZDF low- and high-shelf
 * contours so music stays warm and balanced even during quiet night listening.
 */

#include <math.h>
#include <string.h>
#include "../jdsp_header.h"

#ifndef M_PI
#define M_PI 3.14159265358979323846
#endif

static double clampD(double v, double lo, double hi)
{
	if (v < lo) return lo;
	if (v > hi) return hi;
	return v;
}

/*
 * Computes target bass (85 Hz) and air (9.5 kHz) compensation in dB from
 * ISO 226:2023 equal-loudness slope deltas between referenceSpl and currentSpl.
 * At referenceSpl (attenuation = 0 dB), both gains are exactly 0.0 dB (flat).
 */
static void updateLoudnessTargets(DynamicLoudness *ld)
{
	const double att = clampD(ld->attenuationDb, 0.0, 45.0);
	const double strength = clampD(ld->strength, 0.0, 1.0);
	if (att <= 0.05 || strength <= 1e-4)
	{
		ld->targetBassDb = 0.0;
		ld->targetTrebleDb = 0.0;
		return;
	}

	// ISO 226:2023 loudness contour slope approximation relative to 1 kHz:
	// - Low shelf (~85 Hz): human sensitivity drops ~0.34 dB/dB in the first 20 dB
	//   of attenuation and steepens slightly at very quiet levels (< 55 phon), capped at +12 dB.
	// - High shelf (~9.5 kHz): subtle air compensation (~0.085 dB/dB), capped at +3.5 dB.
	const double curPhon = clampD(ld->referenceSpl - att, 25.0, ld->referenceSpl);
	const double deltaPhon = ld->referenceSpl - curPhon;
	const double extraQuiet = (curPhon < 55.0) ? (55.0 - curPhon) * 0.08 : 0.0;

	const double rawBass = clampD(deltaPhon * 0.34 + extraQuiet, 0.0, 12.0);
	const double rawTreble = clampD(deltaPhon * 0.085, 0.0, 3.5);

	ld->targetBassDb = rawBass * strength;
	ld->targetTrebleDb = rawTreble * strength;
}

void DynamicLoudnessConstructor(JamesDSPLib *jdsp)
{
	memset(&jdsp->loudness, 0, sizeof(jdsp->loudness));
	jdsp->loudness.referenceSpl = 80.0;
	jdsp->loudness.strength = 0.75;
	jdsp->loudness.attenuationDb = 0.0;
	jdsp->loudnessEnabled = 0;
	DynamicLoudnessRefresh(jdsp);
}

void DynamicLoudnessRefresh(JamesDSPLib *jdsp)
{
	DynamicLoudness *ld = &jdsp->loudness;
	const double fs = (jdsp->fs > 1000.0f) ? (double)jdsp->fs : 48000.0;
	// Smooth 25 ms per-block/per-sample slewing time constant (1-pole exponential)
	ld->slewAlpha = 1.0 - exp(-1.0 / (0.025 * fs));
	ld->gLowBase = tan(M_PI * 85.0 / fs);
	ld->gHighBase = tan(M_PI * 9500.0 / fs);
	ld->blockAlpha = 1.0 - pow(1.0 - ld->slewAlpha, 32.0);
	ld->coeffsValid = 0;
	updateLoudnessTargets(ld);
}

void DynamicLoudnessSetParams(JamesDSPLib *jdsp, double referenceSpl, double strength)
{
	jdsp_lock(jdsp);
	DynamicLoudness *ld = &jdsp->loudness;
	ld->referenceSpl = clampD(referenceSpl, 65.0, 95.0);
	ld->strength = clampD(strength, 0.0, 1.0);
	updateLoudnessTargets(ld);
	jdsp_unlock(jdsp);
}

void DynamicLoudnessSetVolumeAttenuation(JamesDSPLib *jdsp, double attenuationDb)
{
	jdsp_lock(jdsp);
	DynamicLoudness *ld = &jdsp->loudness;
	ld->attenuationDb = clampD(attenuationDb, 0.0, 45.0);
	updateLoudnessTargets(ld);
	jdsp_unlock(jdsp);
}

void DynamicLoudnessEnable(JamesDSPLib *jdsp)
{
	jdsp_lock(jdsp);
	DynamicLoudness *ld = &jdsp->loudness;
	ld->lowIc1L = ld->lowIc2L = ld->lowIc1R = ld->lowIc2R = 0.0;
	ld->highIc1L = ld->highIc2L = ld->highIc1R = ld->highIc2R = 0.0;
	ld->curBassDb = 0.0;
	ld->curTrebleDb = 0.0;
	DynamicLoudnessRefresh(jdsp);
	jdsp->loudnessEnabled = 1;
	jdsp_unlock(jdsp);
}

void DynamicLoudnessDisable(JamesDSPLib *jdsp)
{
	jdsp_lock(jdsp);
	jdsp->loudnessEnabled = 0;
	jdsp_unlock(jdsp);
}

/*
 * Zavalishin TPT/ZDF 2nd-order SVF shelving tick (Cytomic / Simper formulation):
 * Guaranteed unconditionally stable & click-free even under rapid real-time modulation.
 */
static inline double svfShelfTick(
	double v0,
	double a1,
	double a2,
	double a3,
	double m0,
	double m1,
	double m2,
	double *ic1,
	double *ic2
)
{
	const double v3 = v0 - *ic2;
	const double v1 = a1 * (*ic1) + a2 * v3;
	const double v2 = (*ic2) + a2 * (*ic1) + a3 * v3;
	*ic1 = 2.0 * v1 - (*ic1);
	*ic2 = 2.0 * v2 - (*ic2);
	return m0 * v0 + m1 * v1 + m2 * v2;
}

void DynamicLoudnessProcess(JamesDSPLib *jdsp, size_t n)
{
	DynamicLoudness *ld = &jdsp->loudness;
	const double tgtBass = ld->targetBassDb;
	const double tgtTreb = ld->targetTrebleDb;

	// Fast bypass when completely flat & already settled
	if (fabs(tgtBass) < 1e-3 && fabs(tgtTreb) < 1e-3 &&
	    fabs(ld->curBassDb) < 1e-3 && fabs(ld->curTrebleDb) < 1e-3)
	{
		return;
	}

	float *bufL = jdsp->tmpBuffer[0];
	float *bufR = jdsp->tmpBuffer[1];

	// Sub-block coefficient update every 32 samples (~0.67 ms @ 48 kHz):
	// reuse cached SVF coefficients once curBassDb/curTrebleDb settle within 1e-3 dB.
	const double gLowBase = ld->gLowBase;
	const double gHighBase = ld->gHighBase;
	const double blockAlpha = ld->blockAlpha;
	const double kLow = 1.0 / 0.65;
	const double kHigh = 1.0 / 0.70;

	size_t i = 0;
	while (i < n)
	{
		size_t chunk = n - i;
		if (chunk > 32) chunk = 32;

		if (!ld->coeffsValid ||
		    fabs(tgtBass - ld->curBassDb) > 1e-3 ||
		    fabs(tgtTreb - ld->curTrebleDb) > 1e-3)
		{
			ld->curBassDb += blockAlpha * (tgtBass - ld->curBassDb);
			ld->curTrebleDb += blockAlpha * (tgtTreb - ld->curTrebleDb);

			const double AL = pow(10.0, ld->curBassDb / 40.0);
			const double gL = gLowBase / sqrt(AL);
			ld->a1L = 1.0 / (1.0 + gL * (gL + kLow));
			ld->a2L = gL * ld->a1L;
			ld->a3L = gL * ld->a2L;
			ld->m0L = 1.0;
			ld->m1L = kLow * (AL - 1.0);
			ld->m2L = (AL * AL) - 1.0;

			const double AH = pow(10.0, ld->curTrebleDb / 40.0);
			const double gH = gHighBase * sqrt(AH);
			ld->a1H = 1.0 / (1.0 + gH * (gH + kHigh));
			ld->a2H = gH * ld->a1H;
			ld->a3H = gH * ld->a2H;
			ld->m0H = AH * AH;
			ld->m1H = kHigh * (1.0 - AH) * AH;
			ld->m2H = 1.0 - (AH * AH);
			ld->coeffsValid = 1;
		}

		const double a1L = ld->a1L, a2L = ld->a2L, a3L = ld->a3L;
		const double m0L = ld->m0L, m1L = ld->m1L, m2L = ld->m2L;
		const double a1H = ld->a1H, a2H = ld->a2H, a3H = ld->a3H;
		const double m0H = ld->m0H, m1H = ld->m1H, m2H = ld->m2H;

		// Keep 1 kHz midrange at exact 0 dB reference per ISO 226:2023;
		// downstream 3 ms Lookahead True-Peak Limiter guards digital headroom cleanly.
		for (size_t k = 0; k < chunk; k++)
		{
			double xL = (double)bufL[i + k];
			double xR = (double)bufR[i + k];
			xL = svfShelfTick(xL, a1L, a2L, a3L, m0L, m1L, m2L, &ld->lowIc1L, &ld->lowIc2L);
			xR = svfShelfTick(xR, a1L, a2L, a3L, m0L, m1L, m2L, &ld->lowIc1R, &ld->lowIc2R);
			xL = svfShelfTick(xL, a1H, a2H, a3H, m0H, m1H, m2H, &ld->highIc1L, &ld->highIc2L);
			xR = svfShelfTick(xR, a1H, a2H, a3H, m0H, m1H, m2H, &ld->highIc1R, &ld->highIc2R);
			bufL[i + k] = (float)xL;
			bufR[i + k] = (float)xR;
		}
		i += chunk;
	}
}
