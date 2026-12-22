/*
 * Psychoacoustic "Sub-Bass Illusion" (Missing-Fundamental Virtual Bass)
 *
 * Zero-allocation, RTSan-clean C module synthesizing clean anti-aliased
 * 2nd and 3rd harmonics from deep sub-bass content (28 Hz .. cutoffHz)
 * so small headphones and speakers convey convincing low-end weight
 * without over-excursion or muddy boom.
 *
 * References:
 *   - E. Larsen & R. M. Aarts, "Audio Bandwidth Extension: Application of
 *     Psychoacoustics, Signal Processing and Loudspeaker Design" (Wiley, 2004)
 *   - J. D. Parker, V. Zavalishin & E. Le Bivic, "Reducing the Aliasing of
 *     Nonlinear Waveshaping Using Continuous-Time Convolution" (DAFx-16, ADAA-1)
 *   - V. Zavalishin, "The Art of VA Filter Design" (TPT/ZDF SVF filters)
 */

#include <math.h>
#include <string.h>
#include "../jdsp_header.h"

#ifndef M_PI
#define M_PI 3.14159265358979323846
#endif

static inline float vbFlushDenormF(float v)
{
	if (!isfinite(v) || !(fabsf(v) >= 1e-20f))
		return 0.0f;
	return v;
}

static inline double vbFlushDenormD(double v)
{
	if (!isfinite(v) || !(fabs(v) >= 1e-20))
		return 0.0;
	return v;
}

static void vbMakeSvf(VbSvfCoeffs *c, double fs, double fc, double q)
{
	if (fc < 10.0) fc = 10.0;
	if (fc > fs * 0.45) fc = fs * 0.45;
	if (q < 0.25) q = 0.25;
	const double g = tan(M_PI * fc / fs);
	const double k = 1.0 / q;
	const double a1 = 1.0 / (1.0 + g * (g + k));
	const double a2 = g * a1;
	const double a3 = g * a2;
	c->g = g;
	c->k = k;
	c->a1 = a1;
	c->a2 = a2;
	c->a3 = a3;
}

static inline double vbTickHp(const VbSvfCoeffs *c, VbSvfState *s, double x)
{
	const double v3 = x - s->z2;
	const double v1 = c->a1 * s->z1 + c->a2 * v3;
	const double v2 = s->z2 + c->a2 * s->z1 + c->a3 * v3;
	s->z1 = vbFlushDenormD(2.0 * v1 - s->z1);
	s->z2 = vbFlushDenormD(2.0 * v2 - s->z2);
	return vbFlushDenormD(x - c->k * v1 - v2);
}

static inline double vbTickLp(const VbSvfCoeffs *c, VbSvfState *s, double x)
{
	const double v3 = x - s->z2;
	const double v1 = c->a1 * s->z1 + c->a2 * v3;
	const double v2 = s->z2 + c->a2 * s->z1 + c->a3 * v3;
	s->z1 = vbFlushDenormD(2.0 * v1 - s->z1);
	s->z2 = vbFlushDenormD(2.0 * v2 - s->z2);
	return vbFlushDenormD(v2);
}

/*
 * Exact ADAA-1 antiderivative waveshaper for combined 2nd + 3rd harmonics:
 *   f(x)  = w2 * x^2 + w3 * x^3
 *   F1(x) = w2 * (x^3 / 3) + w3 * (x^4 / 4)
 */
static inline double vbShapeAntideriv(double x, double w2, double w3)
{
	const double x2 = x * x;
	return w2 * (x2 * x * (1.0 / 3.0)) + w3 * (x2 * x2 * 0.25);
}

static inline double vbShapeAdaa1(double x, double prevX, double w2, double w3)
{
	const double dx = x - prevX;
	if (fabs(dx) > 1e-4)
	{
		return (vbShapeAntideriv(x, w2, w3) - vbShapeAntideriv(prevX, w2, w3)) / dx;
	}
	const double xm = 0.5 * (x + prevX);
	const double xm2 = xm * xm;
	return w2 * xm2 + w3 * (xm2 * xm);
}

static void vbRefreshInternal(VirtualBass *vb, double fs)
{
	if (!isfinite(fs) || fs < 8000.0)
		fs = 48000.0;
	vb->fs = (float)fs;

	double cut = (double)vb->cutoffHz;
	if (!isfinite(cut)) cut = 85.0;
	if (cut < 60.0) cut = 60.0;
	if (cut > 110.0) cut = 110.0;
	vb->cutoffHz = (float)cut;

	const double butterworthQ = 0.7071067811865476;
	vbMakeSvf(&vb->hp28, fs, 28.0, butterworthQ);
	vbMakeSvf(&vb->lpCut, fs, cut, butterworthQ);
	vbMakeSvf(&vb->harmHp55, fs, 55.0, butterworthQ);
	vbMakeSvf(&vb->harmLp280, fs, 280.0, butterworthQ);

	vb->dcR = exp(-2.0 * M_PI * 22.0 / fs);
	vb->envAtt = 1.0 - exp(-1.0 / (0.015 * fs));
	vb->envRel = 1.0 - exp(-1.0 / (0.120 * fs));
}

void VirtualBassConstructor(JamesDSPLib *jdsp)
{
	memset(&jdsp->virtualBass, 0, sizeof(jdsp->virtualBass));
	jdsp->virtualBass.strength = 0.25f;
	jdsp->virtualBass.cutoffHz = 85.0f;
	jdsp->virtualBassEnabled = 0;
	vbRefreshInternal(&jdsp->virtualBass, (double)jdsp->fs);
}

void VirtualBassRefresh(JamesDSPLib *jdsp)
{
	vbRefreshInternal(&jdsp->virtualBass, (double)jdsp->fs);
}

void VirtualBassSetParams(JamesDSPLib *jdsp, float strength, float cutoffHz)
{
	jdsp_lock(jdsp);
	VirtualBass *vb = &jdsp->virtualBass;
	if (!isfinite(strength)) strength = 0.0f;
	if (strength < 0.0f) strength = 0.0f;
	if (strength > 1.0f) strength = 1.0f;
	if (!isfinite(cutoffHz)) cutoffHz = 85.0f;
	if (cutoffHz < 60.0f) cutoffHz = 60.0f;
	if (cutoffHz > 110.0f) cutoffHz = 110.0f;

	const int cutoffChanged = (fabsf(cutoffHz - vb->cutoffHz) > 0.01f);
	vb->strength = strength;
	vb->cutoffHz = cutoffHz;
	if (cutoffChanged)
	{
		const double fs = (vb->fs >= 8000.0f) ? (double)vb->fs : 48000.0;
		vbMakeSvf(&vb->lpCut, fs, (double)cutoffHz, 0.7071067811865476);
	}
	jdsp_unlock(jdsp);
}

void VirtualBassEnable(JamesDSPLib *jdsp)
{
	jdsp_lock(jdsp);
	jdsp->virtualBassEnabled = 1;
	jdsp_unlock(jdsp);
}

void VirtualBassDisable(JamesDSPLib *jdsp)
{
	jdsp_lock(jdsp);
	jdsp->virtualBassEnabled = 0;
	jdsp_unlock(jdsp);
}

void VirtualBassProcess(JamesDSPLib *jdsp, size_t n)
{
	VirtualBass *vb = &jdsp->virtualBass;
	const float strength = vb->strength;
	if (!jdsp->virtualBassEnabled || strength <= 0.001f || n == 0)
		return;

	float *bufL = jdsp->tmpBuffer[0];
	float *bufR = jdsp->tmpBuffer[1];
	if (!bufL || !bufR)
		return;

	// Gentle musical blend curve: subtle & natural at 25%, controlled & punchy at 100%.
	const double wetGain = 1.15 * (double)strength * (0.45 + 0.55 * (double)strength);
	// Warm 2nd-harmonic emphasis with clean 3rd-harmonic definition
	const double w2 = 0.65;
	const double w3 = 0.35;
	// Noise gate floor at -55 dBFS so silent passages never hiss
	const double gateFloor = 0.0017782794100389228; // 10^(-55/20)
	const double gateSpanInv = 1.0 / (3.0 * gateFloor);

	const VbSvfCoeffs hp28 = vb->hp28;
	const VbSvfCoeffs lpCut = vb->lpCut;
	const VbSvfCoeffs harmHp55 = vb->harmHp55;
	const VbSvfCoeffs harmLp280 = vb->harmLp280;
	VbSvfState hp28S = vb->hp28State;
	VbSvfState lpCutS = vb->lpCutState;
	VbSvfState harmHp55S = vb->harmHp55State;
	VbSvfState harmLp280S = vb->harmLp280State;

	double env = vb->env;
	const double envAtt = vb->envAtt;
	const double envRel = vb->envRel;
	double dcX1 = vb->dcX1;
	double dcY1 = vb->dcY1;
	const double dcR = vb->dcR;
	double prevX = vb->prevX;

	for (size_t i = 0; i < n; ++i)
	{
		float inL = bufL[i];
		float inR = bufR[i];
		if (!isfinite(inL)) inL = 0.0f;
		if (!isfinite(inR)) inR = 0.0f;

		const double mono = 0.5 * ((double)inL + (double)inR);

		// Extract true sub-bass fundamental (28 Hz .. cutoffHz)
		const double subHp = vbTickHp(&hp28, &hp28S, mono);
		const double sub = vbTickLp(&lpCut, &lpCutS, subHp);

		// Smooth peak-tracking envelope follower (15 ms attack, 120 ms release)
		const double absSub = fabs(sub);
		const double alpha = (absSub > env) ? envAtt : envRel;
		env = vbFlushDenormD(env + alpha * (absSub - env));

		// Smooth noise gate ramp above -55 dBFS
		double gate = 0.0;
		if (env > gateFloor)
		{
			const double ratio = (env - gateFloor) * gateSpanInv;
			gate = (ratio >= 1.0) ? 1.0 : ratio;
		}

		// Level-invariant normalized drive into ADAA-1 harmonic shaper
		double norm = (gate > 0.0) ? (sub / (env + 1e-6)) : 0.0;
		if (!isfinite(norm)) norm = 0.0;
		if (norm > 1.5) norm = 1.5;
		if (norm < -1.5) norm = -1.5;

		const double shaped = vbShapeAdaa1(norm, prevX, w2, w3);
		prevX = norm;

		// 1-pole DC blocker
		const double dcOut = vbFlushDenormD(shaped - dcX1 + dcR * dcY1);
		dcX1 = vbFlushDenormD(shaped);
		dcY1 = dcOut;

		// Clean harmonic bandpass (55 Hz .. 280 Hz)
		const double hHp = vbTickHp(&harmHp55, &harmHp55S, dcOut);
		const double hBp = vbTickLp(&harmLp280, &harmLp280S, hHp);

		// Scale back by envelope and musical wet curve
		const float harm = vbFlushDenormF((float)(hBp * env * gate * wetGain));

		bufL[i] = vbFlushDenormF(inL + harm);
		bufR[i] = vbFlushDenormF(inR + harm);
	}

	vb->hp28State = hp28S;
	vb->lpCutState = lpCutS;
	vb->harmHp55State = harmHp55S;
	vb->harmLp280State = harmLp280S;
	vb->env = env;
	vb->dcX1 = dcX1;
	vb->dcY1 = dcY1;
	vb->prevX = prevX;
}
