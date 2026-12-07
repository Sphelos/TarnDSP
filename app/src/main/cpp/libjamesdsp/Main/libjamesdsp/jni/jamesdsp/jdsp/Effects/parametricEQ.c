#include <math.h>
#include <string.h>
#include "../jdsp_header.h"

#ifndef M_PI
#define M_PI 3.14159265358979323846
#endif

static void computePeqBiquad(
	double fs,
	double freq,
	double gainDb,
	double q,
	int type,
	PeqBiquad *out
)
{
	const double A = pow(10.0, gainDb / 40.0);
	const double omega = 2.0 * M_PI * freq / fs;
	const double sinW = sin(omega);
	const double cosW = cos(omega);
	const double alpha = sinW / (2.0 * q);
	double b0, b1, b2, a0, a1, a2;

	switch (type)
	{
	case 1: // LOW_SHELF
	{
		const double twoSqrtAAlpha = 2.0 * sqrt(A) * alpha;
		b0 = A * ((A + 1.0) - (A - 1.0) * cosW + twoSqrtAAlpha);
		b1 = 2.0 * A * ((A - 1.0) - (A + 1.0) * cosW);
		b2 = A * ((A + 1.0) - (A - 1.0) * cosW - twoSqrtAAlpha);
		a0 = (A + 1.0) + (A - 1.0) * cosW + twoSqrtAAlpha;
		a1 = -2.0 * ((A - 1.0) + (A + 1.0) * cosW);
		a2 = (A + 1.0) + (A - 1.0) * cosW - twoSqrtAAlpha;
		break;
	}
	case 2: // HIGH_SHELF
	{
		const double twoSqrtAAlpha = 2.0 * sqrt(A) * alpha;
		b0 = A * ((A + 1.0) + (A - 1.0) * cosW + twoSqrtAAlpha);
		b1 = -2.0 * A * ((A - 1.0) + (A + 1.0) * cosW);
		b2 = A * ((A + 1.0) + (A - 1.0) * cosW - twoSqrtAAlpha);
		a0 = (A + 1.0) - (A - 1.0) * cosW + twoSqrtAAlpha;
		a1 = 2.0 * ((A - 1.0) - (A + 1.0) * cosW);
		a2 = (A + 1.0) - (A - 1.0) * cosW - twoSqrtAAlpha;
		break;
	}
	case 0: // PEAKING
	default:
		b0 = 1.0 + alpha * A;
		b1 = -2.0 * cosW;
		b2 = 1.0 - alpha * A;
		a0 = 1.0 + alpha / A;
		a1 = -2.0 * cosW;
		a2 = 1.0 - alpha / A;
		break;
	}

	const double invA0 = 1.0 / a0;
	out->b0 = b0 * invA0;
	out->b1 = b1 * invA0;
	out->b2 = b2 * invA0;
	out->a1 = a1 * invA0;
	out->a2 = a2 * invA0;
}

void ParametricEqConstructor(JamesDSPLib *jdsp)
{
	memset(&jdsp->peq, 0, sizeof(jdsp->peq));
	jdsp->peq.preampGain = 1.0;
	jdsp->peqEnabled = 0;
}

void ParametricEqRefresh(JamesDSPLib *jdsp)
{
	ParametricEQ *peq = &jdsp->peq;
	const double fs = (double)jdsp->fs;
	const double nyquistLimit = fs * 0.498;
	peq->preampGain = pow(10.0, peq->preampDb / 20.0);

	int active = 0;
	for (int i = 0; i < peq->storedCount && active < MAX_PEQ_BANDS; ++i)
	{
		const double freq = peq->freq[i];
		const double gain = peq->gain[i];
		const double q = peq->q[i];
		if (freq <= 0.0 || freq >= nyquistLimit || q <= 1e-4 || fabs(gain) < 1e-6)
			continue;
		computePeqBiquad(fs, freq, gain, q, peq->type[i], &peq->sections[active]);
		active++;
	}
	if (active != peq->numActive)
	{
		for (int i = 0; i < MAX_PEQ_BANDS; ++i)
		{
			peq->sections[i].z1L = 0.0;
			peq->sections[i].z2L = 0.0;
			peq->sections[i].z1R = 0.0;
			peq->sections[i].z2R = 0.0;
		}
	}
	peq->numActive = active;
}

void ParametricEqSetBands(
	JamesDSPLib *jdsp,
	double preampDb,
	int numBands,
	const double *freq,
	const double *gain,
	const double *q,
	const int *type
)
{
	jdsp_lock(jdsp);
	ParametricEQ *peq = &jdsp->peq;
	if (preampDb < -30.0) preampDb = -30.0;
	if (preampDb > 12.0) preampDb = 12.0;
	peq->preampDb = preampDb;

	if (numBands < 0) numBands = 0;
	if (numBands > MAX_PEQ_BANDS) numBands = MAX_PEQ_BANDS;
	peq->storedCount = numBands;
	for (int i = 0; i < numBands; ++i)
	{
		peq->freq[i] = freq[i];
		peq->gain[i] = gain[i];
		peq->q[i] = q[i];
		peq->type[i] = type[i];
	}
	ParametricEqRefresh(jdsp);
	jdsp_unlock(jdsp);
}

void ParametricEqEnable(JamesDSPLib *jdsp)
{
	jdsp->peqEnabled = 1;
}

void ParametricEqDisable(JamesDSPLib *jdsp)
{
	jdsp->peqEnabled = 0;
}

void ParametricEqProcess(JamesDSPLib *jdsp, size_t n)
{
	ParametricEQ *peq = &jdsp->peq;
	const int numActive = peq->numActive;
	const double preamp = peq->preampGain;
	float *bufL = jdsp->tmpBuffer[0];
	float *bufR = jdsp->tmpBuffer[1];

	if (numActive == 0 && fabs(preamp - 1.0) < 1e-7)
		return;

	if (fabs(preamp - 1.0) >= 1e-7)
	{
		const float pf = (float)preamp;
		for (size_t i = 0; i < n; ++i)
		{
			bufL[i] *= pf;
			bufR[i] *= pf;
		}
	}

	// Process section-outer / sample-inner for register-resident DF2-Transposed states
	for (int s = 0; s < numActive; ++s)
	{
		PeqBiquad *sec = &peq->sections[s];
		const double b0 = sec->b0;
		const double b1 = sec->b1;
		const double b2 = sec->b2;
		const double a1 = sec->a1;
		const double a2 = sec->a2;
		double z1L = sec->z1L, z2L = sec->z2L;
		double z1R = sec->z1R, z2R = sec->z2R;

		for (size_t i = 0; i < n; ++i)
		{
			const double xL = (double)bufL[i];
			const double yL = b0 * xL + z1L;
			z1L = b1 * xL - a1 * yL + z2L;
			z2L = b2 * xL - a2 * yL;
			bufL[i] = (float)yL;

			const double xR = (double)bufR[i];
			const double yR = b0 * xR + z1R;
			z1R = b1 * xR - a1 * yR + z2R;
			z2R = b2 * xR - a2 * yR;
			bufR[i] = (float)yR;
		}

		sec->z1L = z1L;
		sec->z2L = z2L;
		sec->z1R = z1R;
		sec->z2R = z2R;
	}
}
