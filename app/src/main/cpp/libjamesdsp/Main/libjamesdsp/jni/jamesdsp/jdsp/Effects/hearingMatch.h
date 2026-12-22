#ifndef _HEARING_MATCH_H_
#define _HEARING_MATCH_H_

#include <stddef.h>

struct dspsys;

#define HEARING_MATCH_BANDS (5)

typedef struct
{
	double b0, b1, b2, a1, a2;
	double z1, z2;
} HmBiquad;

typedef struct
{
	double strength; // 0.0 .. 1.0 (default 0.5)
	double leftGainsDb[HEARING_MATCH_BANDS];
	double rightGainsDb[HEARING_MATCH_BANDS];
	double makeupGain; // linear <= 1.0 (-max(maxL, maxR))
	int numActiveL;
	int numActiveR;
	HmBiquad leftSec[HEARING_MATCH_BANDS];
	HmBiquad rightSec[HEARING_MATCH_BANDS];
} HearingMatch;

extern void HearingMatchConstructor(struct dspsys *jdsp);
extern void HearingMatchRefresh(struct dspsys *jdsp);
extern void HearingMatchSetParams(
	struct dspsys *jdsp,
	float strength,
	const float leftDb[HEARING_MATCH_BANDS],
	const float rightDb[HEARING_MATCH_BANDS]
);
extern void HearingMatchEnable(struct dspsys *jdsp);
extern void HearingMatchDisable(struct dspsys *jdsp);
extern void HearingMatchProcess(struct dspsys *jdsp, size_t n);

#endif
