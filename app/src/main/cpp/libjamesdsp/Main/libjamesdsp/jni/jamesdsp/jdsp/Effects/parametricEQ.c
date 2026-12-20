#include <math.h>
#include <string.h>
#if defined(__aarch64__)
#include <arm_neon.h>
#endif
#include "../jdsp_header.h"

#ifndef M_PI
#define M_PI 3.14159265358979323846
#endif

static void computePeqBiquadRbjFallback(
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

/*
 * De-cramped Matched Second-Order Digital Filters
 * Based on:
 *   - Martin Vicanek, "Matched Second Order Digital Filters" (2016)
 *   - Sophocles J. Orfanidis, "Digital Parametric Equalizer Design with
 *     Prescribed Nyquist-Frequency Gain", J. Audio Eng. Soc. (1997)
 *
 * Eliminates bilinear-transform Nyquist frequency cramping above ~8 kHz while
 * running in the exact same 5-coefficient DF2T biquad loop (0% extra CPU).
 */
static int solveMatchedNumerator(
	double a1,
	double a2,
	double omega0,
	double dcMagSq,
	double nyqMagSq,
	double w0MagSq,
	PeqBiquad *out
)
{
	const double s = sin(0.5 * omega0);
	const double phi1 = s * s;
	const double phi0 = 1.0 - phi1;
	const double phi2 = 4.0 * phi0 * phi1;
	if (phi2 < 1e-12)
		return 0;

	const double A0 = (1.0 + a1 + a2) * (1.0 + a1 + a2);
	const double A1 = (1.0 - a1 + a2) * (1.0 - a1 + a2);
	const double A2 = -4.0 * a2;

	const double B0 = A0 * dcMagSq;
	const double B1 = A1 * nyqMagSq;
	const double denomAtW0 = A0 * phi0 + A1 * phi1 + A2 * phi2;
	const double B2 = (w0MagSq * denomAtW0 - B0 * phi0 - B1 * phi1) / phi2;

	if (B0 < 0.0 || B1 < 0.0)
		return 0;
	const double sqrtB0 = sqrt(B0);
	const double sqrtB1 = sqrt(B1);
	const double W = 0.5 * (sqrtB0 + sqrtB1);
	const double disc = W * W + B2;
	if (disc < 0.0)
		return 0;

	const double b0 = 0.5 * (W + sqrt(disc));
	const double b1 = 0.5 * (sqrtB0 - sqrtB1);
	const double b2 = W - b0;
	if (!isfinite(b0) || !isfinite(b1) || !isfinite(b2) || !isfinite(a1) || !isfinite(a2))
		return 0;

	out->b0 = b0;
	out->b1 = b1;
	out->b2 = b2;
	out->a1 = a1;
	out->a2 = a2;
	return 1;
}

static void mapImpulseInvariantPoles(double omegaP, double damping, double *a1Out, double *a2Out)
{
	const double decay = exp(-damping * omegaP);
	double a1;
	if (damping <= 1.0)
		a1 = -2.0 * decay * cos(sqrt(1.0 - damping * damping) * omegaP);
	else
		a1 = -2.0 * decay * cosh(sqrt(damping * damping - 1.0) * omegaP);
	*a1Out = a1;
	*a2Out = decay * decay;
}

static void computePeqBiquad(
	double fs,
	double freq,
	double gainDb,
	double q,
	int type,
	PeqBiquad *out
)
{
	const double omega0 = 2.0 * M_PI * freq / fs;
	const double G = pow(10.0, gainDb / 20.0);
	const double A = sqrt(G); // 10^(gainDb/40)
	const double uNyq = M_PI / omega0; // analog normalized Nyquist frequency
	const double u2 = uNyq * uNyq;
	double a1, a2;

	if (type == 0) // PEAKING (Vicanek 2016 matched peaking EQ)
	{
		// Symmetric RBJ analog prototype:
		// H(s) = (s^2 + (A/Q)s + 1) / (s^2 + (1/(A*Q))s + 1)
		const double qPole = q * A;
		const double qZero = q / A;
		const double dampP = 1.0 / (2.0 * qPole);
		mapImpulseInvariantPoles(omega0, dampP, &a1, &a2);

		const double t = 1.0 - u2;
		const double numNyq = t * t + (uNyq / qZero) * (uNyq / qZero);
		const double denNyq = t * t + (uNyq / qPole) * (uNyq / qPole);
		const double nyqMagSq = numNyq / denNyq;

		if (solveMatchedNumerator(a1, a2, omega0, 1.0, nyqMagSq, G * G, out))
			return;
	}
	else if (type == 1) // LOW_SHELF (matched 2nd-order low shelf)
	{
		// Analog prototype: H(s) = A * (s^2 + (sqrt(A)/Q)s + A) / (A*s^2 + (sqrt(A)/Q)s + 1)
		// Poles at omega_p = omega0 / sqrt(A), damping = 1 / (2*Q)
		const double omegaP = omega0 / sqrt(A);
		const double dampP = 1.0 / (2.0 * q);
		mapImpulseInvariantPoles(omegaP, dampP, &a1, &a2);

		const double numRe = A - u2;
		const double denRe = 1.0 - A * u2;
		const double imSq = A * (uNyq / q) * (uNyq / q);
		const double nyqMagSq = (G * (numRe * numRe + imSq)) / (denRe * denRe + imSq);

		if (solveMatchedNumerator(a1, a2, omega0, G * G, nyqMagSq, G, out))
			return;
	}
	else if (type == 2) // HIGH_SHELF (matched 2nd-order high shelf)
	{
		// Analog prototype: H(s) = A * (A*s^2 + (sqrt(A)/Q)s + 1) / (s^2 + (sqrt(A)/Q)s + A)
		// Poles at omega_p = omega0 * sqrt(A), damping = 1 / (2*Q)
		const double omegaP = omega0 * sqrt(A);
		const double dampP = 1.0 / (2.0 * q);
		mapImpulseInvariantPoles(omegaP, dampP, &a1, &a2);

		const double numRe = 1.0 - A * u2;
		const double denRe = A - u2;
		const double imSq = A * (uNyq / q) * (uNyq / q);
		const double nyqMagSq = (G * (numRe * numRe + imSq)) / (denRe * denRe + imSq);

		if (solveMatchedNumerator(a1, a2, omega0, 1.0, nyqMagSq, G, out))
			return;
	}

	computePeqBiquadRbjFallback(fs, freq, gainDb, q, type, out);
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
	jdsp_lock(jdsp);
	jdsp->peqEnabled = 1;
	jdsp_unlock(jdsp);
}

void ParametricEqDisable(JamesDSPLib *jdsp)
{
	jdsp_lock(jdsp);
	jdsp->peqEnabled = 0;
	jdsp_unlock(jdsp);
}

void ParametricEqProcess(JamesDSPLib *jdsp, size_t n)
{
	ParametricEQ *peq = &jdsp->peq;
	const int numActive = peq->numActive;
	const double preamp = peq->preampGain;
	float *bufL = jdsp->tmpBuffer[0];
	float *bufR = jdsp->tmpBuffer[1];

	if (numActive == 0)
	{
		if (fabs(preamp - 1.0) >= 1e-7)
		{
			const float pf = (float)preamp;
			for (size_t i = 0; i < n; ++i)
			{
				bufL[i] *= pf;
				bufR[i] *= pf;
			}
		}
		return;
	}

	// Process section-outer / sample-inner for register-resident DF2-Transposed states.
	// Fold linear preamp gain into band 0's feedforward taps to avoid a separate buffer pass.
	for (int s = 0; s < numActive; ++s)
	{
		PeqBiquad *sec = &peq->sections[s];
		const double gain = (s == 0) ? preamp : 1.0;
		const double b0 = sec->b0 * gain;
		const double b1 = sec->b1 * gain;
		const double b2 = sec->b2 * gain;
		const double a1 = sec->a1;
		const double a2 = sec->a2;

#if defined(__aarch64__)
		const float64x2_t vb0 = vdupq_n_f64(b0);
		const float64x2_t vb1 = vdupq_n_f64(b1);
		const float64x2_t vb2 = vdupq_n_f64(b2);
		const float64x2_t va1 = vdupq_n_f64(a1);
		const float64x2_t va2 = vdupq_n_f64(a2);
		float64x2_t z1 = { sec->z1L, sec->z1R };
		float64x2_t z2 = { sec->z2L, sec->z2R };

		for (size_t i = 0; i < n; ++i)
		{
			const float64x2_t x = { (double)bufL[i], (double)bufR[i] };
			const float64x2_t y = vfmaq_f64(z1, vb0, x);
			z1 = vfmsq_f64(vfmaq_f64(z2, vb1, x), va1, y);
			z2 = vfmsq_f64(vmulq_f64(vb2, x), va2, y);
			bufL[i] = (float)vgetq_lane_f64(y, 0);
			bufR[i] = (float)vgetq_lane_f64(y, 1);
		}

		sec->z1L = vgetq_lane_f64(z1, 0);
		sec->z2L = vgetq_lane_f64(z2, 0);
		sec->z1R = vgetq_lane_f64(z1, 1);
		sec->z2R = vgetq_lane_f64(z2, 1);
#else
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
#endif
	}
}
