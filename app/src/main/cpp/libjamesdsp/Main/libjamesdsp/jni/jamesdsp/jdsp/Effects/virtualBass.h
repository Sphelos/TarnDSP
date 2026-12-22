#ifndef _VIRTUAL_BASS_H_
#define _VIRTUAL_BASS_H_

#include <stddef.h>

struct dspsys;

typedef struct
{
	double g, k, a1, a2, a3;
} VbSvfCoeffs;

typedef struct
{
	double z1, z2;
} VbSvfState;

typedef struct
{
	float strength;      // 0.0 .. 1.0 (default 0.25)
	float cutoffHz;      // 60.0 .. 110.0 Hz (default 85.0)
	float fs;
	// Sub-bass extraction bandpass (28 Hz .. cutoffHz)
	VbSvfCoeffs hp28;
	VbSvfCoeffs lpCut;
	VbSvfState hp28State;
	VbSvfState lpCutState;
	// Harmonic cleanup bandpass (55 Hz .. 280 Hz)
	VbSvfCoeffs harmHp55;
	VbSvfCoeffs harmLp280;
	VbSvfState harmHp55State;
	VbSvfState harmLp280State;
	// 1-pole DC blocker after ADAA-1 nonlinear shaper
	double dcX1, dcY1, dcR;
	// Envelope follower (attack ~15 ms, release ~120 ms)
	double env;
	double envAtt, envRel;
	// ADAA-1 previous normalized input sample
	double prevX;
} VirtualBass;

extern void VirtualBassConstructor(struct dspsys *jdsp);
extern void VirtualBassRefresh(struct dspsys *jdsp);
extern void VirtualBassSetParams(struct dspsys *jdsp, float strength, float cutoffHz);
extern void VirtualBassEnable(struct dspsys *jdsp);
extern void VirtualBassDisable(struct dspsys *jdsp);
extern void VirtualBassProcess(struct dspsys *jdsp, size_t n);

#endif
