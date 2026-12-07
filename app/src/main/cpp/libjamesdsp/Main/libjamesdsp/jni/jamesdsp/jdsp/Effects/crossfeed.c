#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <math.h>
#include <float.h>
#include "../jdsp_header.h"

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
		if (jdsp->advXF.mode < 5)
		{
			int idx = jdsp->advXF.mode - 2;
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
		}
		else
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
	if (nMode > 5)
		nMode = 5;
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
	else if (jdsp->advXF.process)
	{
		jdsp->advXF.process(jdsp, (unsigned int)n);
	}
}
