#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <math.h>
#include <float.h>
#if defined(__aarch64__)
#include <arm_neon.h>
#endif
#include "../jdsp_header.h"

#if defined(__aarch64__)
typedef struct {
	float64x2_t lp_xm0, lp_xm1, hp_xm0, hp_xm1;
} LR2StereoState;

static inline void lwzr_stereo_split_vec(const LinkwitzRileyCrossover *c, LR2StereoState *s,
                                         float64x2_t in, float64x2_t *low, float64x2_t *high)
{
	const float64x2_t lo = vfmaq_n_f64(s->lp_xm0, in, c->a2_lp);
	s->lp_xm0 = vfmsq_n_f64(vfmaq_n_f64(s->lp_xm1, in, c->a1_lp), lo, c->b1);
	s->lp_xm1 = vfmsq_n_f64(vmulq_n_f64(in, c->a2_lp), lo, c->b2);

	const float64x2_t hi = vfmaq_n_f64(s->hp_xm0, in, c->a2_hp);
	s->hp_xm0 = vfmsq_n_f64(vfmaq_n_f64(s->hp_xm1, in, c->a1_hp), hi, c->b1);
	s->hp_xm1 = vfmsq_n_f64(vmulq_n_f64(in, c->a2_hp), hi, c->b2);

	*low = lo;
	*high = hi;
}

static inline float64x2_t lwzr_stereo_apf_vec(const LinkwitzRileyCrossover *c, LR2StereoState *s,
                                              float64x2_t in)
{
	const float64x2_t y = vfmaq_n_f64(s->lp_xm0, in, c->a2_lp);
	s->lp_xm0 = vfmsq_n_f64(vfmaq_n_f64(s->lp_xm1, in, c->a1_lp), y, c->b1);
	s->lp_xm1 = vfmsq_n_f64(vmulq_n_f64(in, c->a2_lp), y, c->b2);
	return y;
}

static inline float64x2_t adaa1_square_vec(float64x2_t x, float64x2_t *prev)
{
	/*
	 * First-order Antiderivative Antialiasing (ADAA-1) for f(x) = x^2:
	 *   Parker, Zavalishin & Le Bivic, DAFx-16 (2016)
	 *   F1(x) = x^3 / 3  =>  (F1(x) - F1(p)) / (x - p) = (x^2 + x*p + p^2) / 3
	 * Exact algebraic cancellation: zero division, zero singularity, no oversampling needed at >= 40 kHz.
	 */
	const float64x2_t p = *prev;
	*prev = x;
	const float64x2_t num = vfmaq_f64(vfmaq_f64(vmulq_f64(x, x), x, p), p, p);
	return vmulq_n_f64(num, 1.0 / 3.0);
}

static inline float64x2_t vt_process_6band_stereo_neon(const LinkwitzRileyCrossover *c,
                                                       LR2StereoState *s,
                                                       float64x2_t adaaPrev[4],
                                                       float64x2_t x,
                                                       double harmScale)
{
	float64x2_t band0, band1, band2, band3, band4, apf;
	float64x2_t b0, b1, b2, b3, b4, b5;

	lwzr_stereo_split_vec(&c[0], &s[0], x, &band0, &band1);
	apf = lwzr_stereo_apf_vec(&c[1], &s[1], band0);
	apf = lwzr_stereo_apf_vec(&c[5], &s[5], apf);
	apf = lwzr_stereo_apf_vec(&c[7], &s[7], apf);
	b0 = lwzr_stereo_apf_vec(&c[10], &s[10], apf);

	lwzr_stereo_split_vec(&c[2], &s[2], band1, &apf, &band2);
	apf = lwzr_stereo_apf_vec(&c[3], &s[3], apf);
	apf = lwzr_stereo_apf_vec(&c[8], &s[8], apf);
	b1 = vnegq_f64(lwzr_stereo_apf_vec(&c[12], &s[12], apf));

	lwzr_stereo_split_vec(&c[4], &s[4], band2, &apf, &band3);
	apf = lwzr_stereo_apf_vec(&c[9], &s[9], apf);
	b2 = lwzr_stereo_apf_vec(&c[13], &s[13], apf);

	lwzr_stereo_split_vec(&c[6], &s[6], band3, &apf, &band4);
	b3 = vnegq_f64(lwzr_stereo_apf_vec(&c[11], &s[11], apf));

	lwzr_stereo_split_vec(&c[14], &s[14], band4, &b4, &b5);
	b5 = vnegq_f64(b5);

	const float64x2_t allpass = vaddq_f64(vaddq_f64(b1, b2), vaddq_f64(b3, b4));
	const float64x2_t harm = vaddq_f64(
		vaddq_f64(adaa1_square_vec(b1, &adaaPrev[0]), adaa1_square_vec(b2, &adaaPrev[1])),
		vaddq_f64(adaa1_square_vec(b3, &adaaPrev[2]), adaa1_square_vec(b4, &adaaPrev[3])));
	return vaddq_f64(vaddq_f64(b0, b5), vfmaq_n_f64(allpass, harm, harmScale));
}
#endif

static inline double adaa1_square_scalar(double x, double *prev)
{
	const double p = *prev;
	*prev = x;
	return (x * x + x * p + p * p) * (1.0 / 3.0);
}

void VTInit(VacuumTube *tb, double fs)
{
	tb->pregain = 1.0f;
	tb->postgain = 1.0f;
	tb->needOversample = 0;
	memset(tb->adaaPrev, 0, sizeof(tb->adaaPrev));
	// ADAA-1 handles anti-aliasing cleanly at >= 40 kHz (44.1 / 48 kHz+) without 2x crossover oversampling
	if (fs >= 25000.0 && fs < 40000.0)
	{
		oversample_makeSmp(&tb->smp[0], 2);
		oversample_makeSmp(&tb->smp[1], 2);
		tb->needOversample = 1;
	}
	else if (fs >= 18000.0 && fs < 25000.0)
	{
		oversample_makeSmp(&tb->smp[0], 3);
		oversample_makeSmp(&tb->smp[1], 3);
		tb->needOversample = 1;
	}
	else if (fs >= 14000.0 && fs < 18000.0)
	{
		oversample_makeSmp(&tb->smp[0], 4);
		oversample_makeSmp(&tb->smp[1], 4);
		tb->needOversample = 1;
	}
	else if (fs < 14000.0)
	{
		oversample_makeSmp(&tb->smp[0], 5);
		oversample_makeSmp(&tb->smp[1], 5);
		tb->needOversample = 1;
	}
	memset(tb->subband, 0, sizeof(tb->subband));
	init6BandsCrossover(&tb->subband[0], fs, 300.0, 950.0, 2200.0, 4000.0, 6000.0);
	init6BandsCrossover(&tb->subband[1], fs, 300.0, 950.0, 2200.0, 4000.0, 6000.0);
}
void VTProcess(VacuumTube *tb, float *x1, float *x2, float *out1, float *out2, size_t n)
{
	float upsample[2][5];
#if defined(__aarch64__)
	const LinkwitzRileyCrossover *coeffs = tb->subband[0].sys;
	LR2StereoState st[15];
	float64x2_t adaaPrev[4];
	for (int k = 0; k < 4; k++)
		adaaPrev[k] = (float64x2_t){ tb->adaaPrev[0][k], tb->adaaPrev[1][k] };
	for (int k = 0; k < 15; k++)
	{
		st[k].lp_xm0 = (float64x2_t){ tb->subband[0].sys[k].lp_xm0, tb->subband[1].sys[k].lp_xm0 };
		st[k].lp_xm1 = (float64x2_t){ tb->subband[0].sys[k].lp_xm1, tb->subband[1].sys[k].lp_xm1 };
		st[k].hp_xm0 = (float64x2_t){ tb->subband[0].sys[k].hp_xm0, tb->subband[1].sys[k].hp_xm0 };
		st[k].hp_xm1 = (float64x2_t){ tb->subband[0].sys[k].hp_xm1, tb->subband[1].sys[k].hp_xm1 };
	}
	const float pregain = tb->pregain;
	const float postgain = tb->postgain;
	if (tb->needOversample)
	{
		const int factor = tb->smp[0].factor;
		for (size_t i = 0; i < n; i++)
		{
			oversample_stepupSmp(&tb->smp[0], x1[i] * pregain, upsample[0]);
			oversample_stepupSmp(&tb->smp[1], x2[i] * pregain, upsample[1]);
			for (int j = 0; j < factor; j++)
			{
				const float64x2_t in = { (double)upsample[0][j], (double)upsample[1][j] };
				const float64x2_t out = vt_process_6band_stereo_neon(coeffs, st, adaaPrev, in, 0.2);
				upsample[0][j] = (float)vgetq_lane_f64(out, 0);
				upsample[1][j] = (float)vgetq_lane_f64(out, 1);
			}
			out1[i] = oversample_stepdownSmpFloat(&tb->smp[0], upsample[0]) * postgain;
			out2[i] = oversample_stepdownSmpFloat(&tb->smp[1], upsample[1]) * postgain;
		}
	}
	else
	{
		for (size_t j = 0; j < n; j++)
		{
			const float64x2_t in = { (double)(x1[j] * pregain), (double)(x2[j] * pregain) };
			const float64x2_t out = vt_process_6band_stereo_neon(coeffs, st, adaaPrev, in, 0.22);
			out1[j] = (float)vgetq_lane_f64(out, 0) * postgain;
			out2[j] = (float)vgetq_lane_f64(out, 1) * postgain;
		}
	}
	for (int k = 0; k < 4; k++)
	{
		tb->adaaPrev[0][k] = vgetq_lane_f64(adaaPrev[k], 0);
		tb->adaaPrev[1][k] = vgetq_lane_f64(adaaPrev[k], 1);
	}
	for (int k = 0; k < 15; k++)
	{
		tb->subband[0].sys[k].lp_xm0 = vgetq_lane_f64(st[k].lp_xm0, 0);
		tb->subband[1].sys[k].lp_xm0 = vgetq_lane_f64(st[k].lp_xm0, 1);
		tb->subband[0].sys[k].lp_xm1 = vgetq_lane_f64(st[k].lp_xm1, 0);
		tb->subband[1].sys[k].lp_xm1 = vgetq_lane_f64(st[k].lp_xm1, 1);
		tb->subband[0].sys[k].hp_xm0 = vgetq_lane_f64(st[k].hp_xm0, 0);
		tb->subband[1].sys[k].hp_xm0 = vgetq_lane_f64(st[k].hp_xm0, 1);
		tb->subband[0].sys[k].hp_xm1 = vgetq_lane_f64(st[k].hp_xm1, 0);
		tb->subband[1].sys[k].hp_xm1 = vgetq_lane_f64(st[k].hp_xm1, 1);
	}
#else
	double bandCh1[6], bandCh2[6];
	if (tb->needOversample)
	{
		for (size_t i = 0; i < n; i++)
		{
			oversample_stepupSmp(&tb->smp[0], x1[i] * tb->pregain, upsample[0]);
			oversample_stepupSmp(&tb->smp[1], x2[i] * tb->pregain, upsample[1]);
			for (int j = 0; j < tb->smp[0].factor; j++)
			{
				process6BandsCrossover(&tb->subband[0], upsample[0][j], &bandCh1[0], &bandCh1[1], &bandCh1[2], &bandCh1[3], &bandCh1[4], &bandCh1[5]);
				process6BandsCrossover(&tb->subband[1], upsample[1][j], &bandCh2[0], &bandCh2[1], &bandCh2[2], &bandCh2[3], &bandCh2[4], &bandCh2[5]);
				bandCh1[1] = -bandCh1[1];
				bandCh1[3] = -bandCh1[3];
				bandCh1[5] = -bandCh1[5];
				bandCh2[1] = -bandCh2[1];
				bandCh2[3] = -bandCh2[3];
				bandCh2[5] = -bandCh2[5];
				double allpassCh1 = bandCh1[1] + bandCh1[2] + bandCh1[3] + bandCh1[4];
				double harmCh1 = adaa1_square_scalar(bandCh1[1], &tb->adaaPrev[0][0])
				               + adaa1_square_scalar(bandCh1[2], &tb->adaaPrev[0][1])
				               + adaa1_square_scalar(bandCh1[3], &tb->adaaPrev[0][2])
				               + adaa1_square_scalar(bandCh1[4], &tb->adaaPrev[0][3]);
				double allpassCh2 = bandCh2[1] + bandCh2[2] + bandCh2[3] + bandCh2[4];
				double harmCh2 = adaa1_square_scalar(bandCh2[1], &tb->adaaPrev[1][0])
				               + adaa1_square_scalar(bandCh2[2], &tb->adaaPrev[1][1])
				               + adaa1_square_scalar(bandCh2[3], &tb->adaaPrev[1][2])
				               + adaa1_square_scalar(bandCh2[4], &tb->adaaPrev[1][3]);
				upsample[0][j] = (float)(bandCh1[0] + harmCh1 * 0.2 + allpassCh1 + bandCh1[5]);
				upsample[1][j] = (float)(bandCh2[0] + harmCh2 * 0.2 + allpassCh2 + bandCh2[5]);
			}
			out1[i] = oversample_stepdownSmpFloat(&tb->smp[0], upsample[0]) * tb->postgain;
			out2[i] = oversample_stepdownSmpFloat(&tb->smp[1], upsample[1]) * tb->postgain;
		}
	}
	else
	{
		for (size_t j = 0; j < n; j++)
		{
			process6BandsCrossover(&tb->subband[0], x1[j] * tb->pregain, &bandCh1[0], &bandCh1[1], &bandCh1[2], &bandCh1[3], &bandCh1[4], &bandCh1[5]);
			process6BandsCrossover(&tb->subband[1], x2[j] * tb->pregain, &bandCh2[0], &bandCh2[1], &bandCh2[2], &bandCh2[3], &bandCh2[4], &bandCh2[5]);
			bandCh1[1] = -bandCh1[1];
			bandCh1[3] = -bandCh1[3];
			bandCh1[5] = -bandCh1[5];
			bandCh2[1] = -bandCh2[1];
			bandCh2[3] = -bandCh2[3];
			bandCh2[5] = -bandCh2[5];
			double allpassCh1 = bandCh1[1] + bandCh1[2] + bandCh1[3] + bandCh1[4];
			double harmCh1 = adaa1_square_scalar(bandCh1[1], &tb->adaaPrev[0][0])
			               + adaa1_square_scalar(bandCh1[2], &tb->adaaPrev[0][1])
			               + adaa1_square_scalar(bandCh1[3], &tb->adaaPrev[0][2])
			               + adaa1_square_scalar(bandCh1[4], &tb->adaaPrev[0][3]);
			double allpassCh2 = bandCh2[1] + bandCh2[2] + bandCh2[3] + bandCh2[4];
			double harmCh2 = adaa1_square_scalar(bandCh2[1], &tb->adaaPrev[1][0])
			               + adaa1_square_scalar(bandCh2[2], &tb->adaaPrev[1][1])
			               + adaa1_square_scalar(bandCh2[3], &tb->adaaPrev[1][2])
			               + adaa1_square_scalar(bandCh2[4], &tb->adaaPrev[1][3]);
			out1[j] = (float)(bandCh1[0] + harmCh1 * 0.22 + allpassCh1 + bandCh1[5]) * tb->postgain;
			out2[j] = (float)(bandCh2[0] + harmCh2 * 0.22 + allpassCh2 + bandCh2[5]) * tb->postgain;
		}
	}
#endif
}
void VacuumTubeEnable(JamesDSPLib *jdsp)
{
	jdsp_lock(jdsp);
	VTInit(&jdsp->tube, jdsp->fs);
	jdsp->tubeEnabled = 1;
	jdsp_unlock(jdsp);
}
void VacuumTubeDisable(JamesDSPLib *jdsp)
{
	jdsp_lock(jdsp);
	jdsp->tubeEnabled = 0;
	jdsp_unlock(jdsp);
}
void VacuumTubeSetGain(JamesDSPLib *jdsp, double dbGain)
{
	jdsp_lock(jdsp);
	if (dbGain > 12.0)
		dbGain = 12.0;
	if (dbGain < -3.0)
		dbGain = -3.0;
	jdsp->tube.pregain = db2magf(dbGain);
	jdsp->tube.postgain = 1.0f / jdsp->tube.pregain;
	jdsp_unlock(jdsp);
}
void VacuumTubeProcess(JamesDSPLib *jdsp, size_t n)
{
	VTProcess(&jdsp->tube, jdsp->tmpBuffer[0], jdsp->tmpBuffer[1], jdsp->tmpBuffer[0], jdsp->tmpBuffer[1], n);
}