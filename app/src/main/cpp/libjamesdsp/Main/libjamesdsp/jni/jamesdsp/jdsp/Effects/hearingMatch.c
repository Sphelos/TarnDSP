/*
 * Per-Ear Hearing Match — Independent Asymmetric 5-Band Vicanek Peaking EQ
 *
 * Applies gentle, broad (Q = 1.1) per-ear comfort compensation at
 * 250 Hz, 1 kHz, 2 kHz, 4 kHz, and 8 kHz without ever overwriting the
 * listener's own Parametric EQ bands. Effective gains are strictly clamped
 * to [0.0, 8.0] dB with automatic negative makeup headroom (-max(maxL, maxR))
 * so output can never clip or boost dangerously.
 *
 * Reference:
 *   - Martin Vicanek, "Matched Second Order Digital Filters" (2016)
 */

#include <math.h>
#include <string.h>
#include "../jdsp_header.h"

#ifndef M_PI
#define M_PI 3.14159265358979323846
#endif

static const double kHmFreqs[HEARING_MATCH_BANDS] = {
	250.0, 1000.0, 2000.0, 4000.0, 8000.0
};
static const double kHmQ = 1.1;

static inline double hmFlushDenormD(double v)
{
	if (!isfinite(v) || !(fabs(v) >= 1e-20))
		return 0.0;
	return v;
}

static inline float hmFlushDenormF(float v)
{
	if (!isfinite(v) || !(fabsf(v) >= 1e-20f))
		return 0.0f;
	return v;
}

static void hmComputePeakingVicanek(double fs, double freq, double gainDb, double q, HmBiquad *out)
{
	const double omega0 = 2.0 * M_PI * freq / fs;
	const double G = pow(10.0, gainDb / 20.0);
	const double A = sqrt(G);
	const double uNyq = M_PI / omega0;
	const double u2 = uNyq * uNyq;

	const double qPole = q * A;
	const double qZero = q / A;
	const double dampP = 1.0 / (2.0 * qPole);
	const double decay = exp(-dampP * omega0);
	const double a1 = (dampP <= 1.0)
		? -2.0 * decay * cos(sqrt(1.0 - dampP * dampP) * omega0)
		: -2.0 * decay * cosh(sqrt(dampP * dampP - 1.0) * omega0);
	const double a2 = decay * decay;

	const double t = 1.0 - u2;
	const double numNyq = t * t + (uNyq / qZero) * (uNyq / qZero);
	const double denNyq = t * t + (uNyq / qPole) * (uNyq / qPole);
	const double nyqMagSq = numNyq / denNyq;

	const double s = sin(0.5 * omega0);
	const double phi1 = s * s;
	const double phi0 = 1.0 - phi1;
	const double phi2 = 4.0 * phi0 * phi1;

	if (phi2 >= 1e-12)
	{
		const double A0 = (1.0 + a1 + a2) * (1.0 + a1 + a2);
		const double A1 = (1.0 - a1 + a2) * (1.0 - a1 + a2);
		const double A2 = -4.0 * a2;
		const double B0 = A0; // DC gain = 1.0
		const double B1 = A1 * nyqMagSq;
		const double denomAtW0 = A0 * phi0 + A1 * phi1 + A2 * phi2;
		const double B2 = ((G * G) * denomAtW0 - B0 * phi0 - B1 * phi1) / phi2;
		if (B0 >= 0.0 && B1 >= 0.0)
		{
			const double sqrtB0 = sqrt(B0);
			const double sqrtB1 = sqrt(B1);
			const double W = 0.5 * (sqrtB0 + sqrtB1);
			const double disc = W * W + B2;
			if (disc >= 0.0)
			{
				const double b0 = 0.5 * (W + sqrt(disc));
				const double b1 = 0.5 * (sqrtB0 - sqrtB1);
				const double b2 = W - b0;
				if (isfinite(b0) && isfinite(b1) && isfinite(b2) && isfinite(a1) && isfinite(a2))
				{
					out->b0 = b0;
					out->b1 = b1;
					out->b2 = b2;
					out->a1 = a1;
					out->a2 = a2;
					return;
				}
			}
		}
	}

	// RBJ peaking fallback
	const double sinW = sin(omega0);
	const double cosW = cos(omega0);
	const double alpha = sinW / (2.0 * q);
	const double invA0 = 1.0 / (1.0 + alpha / A);
	out->b0 = (1.0 + alpha * A) * invA0;
	out->b1 = (-2.0 * cosW) * invA0;
	out->b2 = (1.0 - alpha * A) * invA0;
	out->a1 = (-2.0 * cosW) * invA0;
	out->a2 = (1.0 - alpha / A) * invA0;
}

static double hmClampDb(double v)
{
	if (!isfinite(v) || v < 0.0) return 0.0;
	if (v > 8.0) return 8.0;
	return v;
}

void HearingMatchConstructor(JamesDSPLib *jdsp)
{
	memset(&jdsp->hearingMatch, 0, sizeof(jdsp->hearingMatch));
	jdsp->hearingMatch.strength = 0.5;
	jdsp->hearingMatch.makeupGain = 1.0;
	jdsp->hearingMatchEnabled = 0;
}

void HearingMatchRefresh(JamesDSPLib *jdsp)
{
	HearingMatch *hm = &jdsp->hearingMatch;
	const double fs = (isfinite(jdsp->fs) && jdsp->fs >= 8000.0f) ? (double)jdsp->fs : 48000.0;
	const double nyquistLimit = fs * 0.48;
	double strength = hm->strength;
	if (!isfinite(strength) || strength < 0.0) strength = 0.0;
	if (strength > 1.0) strength = 1.0;

	int activeL = 0;
	int activeR = 0;
	double maxEffectiveDb = 0.0;

	for (int i = 0; i < HEARING_MATCH_BANDS; ++i)
	{
		const double freq = kHmFreqs[i];
		if (freq >= nyquistLimit) continue;

		const double effL = hmClampDb(hmClampDb(hm->leftGainsDb[i]) * strength);
		if (effL > maxEffectiveDb) maxEffectiveDb = effL;
		if (effL >= 0.05)
		{
			hmComputePeakingVicanek(fs, freq, effL, kHmQ, &hm->leftSec[activeL]);
			activeL++;
		}

		const double effR = hmClampDb(hmClampDb(hm->rightGainsDb[i]) * strength);
		if (effR > maxEffectiveDb) maxEffectiveDb = effR;
		if (effR >= 0.05)
		{
			hmComputePeakingVicanek(fs, freq, effR, kHmQ, &hm->rightSec[activeR]);
			activeR++;
		}
	}

	if (activeL != hm->numActiveL)
	{
		for (int i = 0; i < HEARING_MATCH_BANDS; ++i)
		{
			hm->leftSec[i].z1 = 0.0;
			hm->leftSec[i].z2 = 0.0;
		}
	}
	if (activeR != hm->numActiveR)
	{
		for (int i = 0; i < HEARING_MATCH_BANDS; ++i)
		{
			hm->rightSec[i].z1 = 0.0;
			hm->rightSec[i].z2 = 0.0;
		}
	}

	hm->numActiveL = activeL;
	hm->numActiveR = activeR;
	hm->makeupGain = (maxEffectiveDb >= 0.05) ? pow(10.0, -maxEffectiveDb / 20.0) : 1.0;
}

void HearingMatchSetParams(
	JamesDSPLib *jdsp,
	float strength,
	const float leftDb[HEARING_MATCH_BANDS],
	const float rightDb[HEARING_MATCH_BANDS]
)
{
	jdsp_lock(jdsp);
	HearingMatch *hm = &jdsp->hearingMatch;
	double s = isfinite(strength) ? (double)strength : 0.0;
	if (s < 0.0) s = 0.0;
	if (s > 1.0) s = 1.0;
	hm->strength = s;

	for (int i = 0; i < HEARING_MATCH_BANDS; ++i)
	{
		hm->leftGainsDb[i] = leftDb ? hmClampDb((double)leftDb[i]) : 0.0;
		hm->rightGainsDb[i] = rightDb ? hmClampDb((double)rightDb[i]) : 0.0;
	}
	HearingMatchRefresh(jdsp);
	jdsp_unlock(jdsp);
}

void HearingMatchEnable(JamesDSPLib *jdsp)
{
	jdsp_lock(jdsp);
	jdsp->hearingMatchEnabled = 1;
	jdsp_unlock(jdsp);
}

void HearingMatchDisable(JamesDSPLib *jdsp)
{
	jdsp_lock(jdsp);
	jdsp->hearingMatchEnabled = 0;
	jdsp_unlock(jdsp);
}

static void hmProcessChannel(HmBiquad *sections, int numActive, double makeup, float *buf, size_t n)
{
	if (numActive == 0)
	{
		if (fabs(makeup - 1.0) >= 1e-7)
		{
			const float mf = (float)makeup;
			for (size_t i = 0; i < n; ++i)
			{
				const float x = isfinite(buf[i]) ? buf[i] : 0.0f;
				buf[i] = hmFlushDenormF(x * mf);
			}
		}
		return;
	}

	for (int s = 0; s < numActive; ++s)
	{
		HmBiquad *sec = &sections[s];
		const double gain = (s == 0) ? makeup : 1.0;
		const double b0 = sec->b0 * gain;
		const double b1 = sec->b1 * gain;
		const double b2 = sec->b2 * gain;
		const double a1 = sec->a1;
		const double a2 = sec->a2;
		double z1 = sec->z1;
		double z2 = sec->z2;

		for (size_t i = 0; i < n; ++i)
		{
			const double x = isfinite(buf[i]) ? (double)buf[i] : 0.0;
			const double y = b0 * x + z1;
			z1 = hmFlushDenormD(b1 * x - a1 * y + z2);
			z2 = hmFlushDenormD(b2 * x - a2 * y);
			buf[i] = hmFlushDenormF((float)y);
		}

		sec->z1 = z1;
		sec->z2 = z2;
	}
}

void HearingMatchProcess(JamesDSPLib *jdsp, size_t n)
{
	HearingMatch *hm = &jdsp->hearingMatch;
	if (!jdsp->hearingMatchEnabled || n == 0)
		return;
	if (hm->numActiveL == 0 && hm->numActiveR == 0)
		return;

	float *bufL = jdsp->tmpBuffer[0];
	float *bufR = jdsp->tmpBuffer[1];
	if (!bufL || !bufR)
		return;

	hmProcessChannel(hm->leftSec, hm->numActiveL, hm->makeupGain, bufL, n);
	hmProcessChannel(hm->rightSec, hm->numActiveR, hm->makeupGain, bufR, n);
}
