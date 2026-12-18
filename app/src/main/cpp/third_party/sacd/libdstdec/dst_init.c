/***********************************************************************
MPEG-4 Audio RM Module
Lossless coding of 1-bit oversampled audio - DST (Direct Stream Transfer)

This software was originally developed by:

* Aad Rijnberg 
  Philips Digital Systems Laboratories Eindhoven 
  <aad.rijnberg@philips.com>

* Fons Bruekers
  Philips Research Laboratories Eindhoven
  <fons.bruekers@philips.com>

* Eric Knapen
  Philips Digital Systems Laboratories Eindhoven
  <h.w.m.knapen@philips.com>

And edited by:

* Richard Theelen
  Philips Digital Systems Laboratories Eindhoven
  <r.h.m.theelen@philips.com>

in the course of development of the MPEG-4 Audio standard ISO-14496-1, 2 and 3.
This software module is an implementation of a part of one or more MPEG-4 Audio
tools as specified by the MPEG-4 Audio standard. ISO/IEC gives users of the
MPEG-4 Audio standards free licence to this software module or modifications
thereof for use in hardware or software products claiming conformance to the
MPEG-4 Audio standards. Those intending to use this software module in hardware
or software products are advised that this use may infringe existing patents.
The original developers of this software of this module and their company,
the subsequent editors and their companies, and ISO/EIC have no liability for
use of this software module or modifications thereof in an implementation.
Copyright is not released for non MPEG-4 Audio conforming products. The
original developer retains full right to use this code for his/her own purpose,
assign or donate the code to a third party and to inhibit third party from
using the code for non MPEG-4 Audio conforming products. This copyright notice
must be included in all copies of derivative works.

Copyright © 2004.

Source file: DST_init.c (DST Coder Initialisation)

Required libraries: <none>

Authors:
RT:  Richard Theelen, PDSL-labs Eindhoven <r.h.m.theelen@philips.com>

Changes:
08-Mar-2004 RT  Initial version

************************************************************************/


/*============================================================================*/
/*       INCLUDES                                                             */
/*============================================================================*/

#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include "dst_init.h"
#include "ccp_calc.h"
#include "conststr.h"
#include "types.h"

/*============================================================================*/
/*       STATIC FUNCTION IMPLEMENTATIONS                                      */
/*============================================================================*/

/* Decoder matrices have two dimensions of known, bounded size. Keep the row
 * pointers and their data together so partial initialization needs only free(). */
static void *allocate_matrix(size_t rows, size_t columns, size_t element_size)
{
  size_t stride = columns * element_size;
  void **table = malloc(rows * (sizeof(*table) + stride));
  if (!table) return NULL;
  unsigned char *data = (unsigned char *)(table + rows);
  for (size_t i = 0; i < rows; ++i) table[i] = data + i * stride;
  return table;
}

/* Release memory for all dynamic variables of the decoder.*/
static void FreeDecMemory (ebunch * D) 
{
  free(D->FrameHdr.ICoefA);

  free(D->StrFilter.m);
  free(D->StrFilter.Data);
  free(D->StrFilter.CPredOrder);
  free(D->StrFilter.CPredCoef);
  free(D->StrFilter.Coded);
  free(D->StrFilter.BestMethod);
  free(D->StrFilter.DataLen);
  free(D->StrPtable.m);
  free(D->StrPtable.Data);
  free(D->StrPtable.CPredOrder);
  free(D->StrPtable.CPredCoef);
  free(D->StrPtable.Coded);
  free(D->StrPtable.BestMethod);
  free(D->StrPtable.DataLen);
  free(D->P_one);
  free(D->AData);
}

/* Allocate memory for all dynamic variables of the decoder. */
static int AllocateDecMemory (ebunch * D)
{
  D->FrameHdr.ICoefA = allocate_matrix(D->FrameHdr.MaxNrOfFilters, (1<<SIZE_CODEDPREDORDER), sizeof(**D->FrameHdr.ICoefA));
  if (!D->FrameHdr.ICoefA) return -1;

  D->StrFilter.Coded = calloc(D->FrameHdr.MaxNrOfFilters, sizeof(*D->StrFilter.Coded));
  if (!D->StrFilter.Coded) return -1;
  D->StrFilter.BestMethod = calloc(D->FrameHdr.MaxNrOfFilters, sizeof(*D->StrFilter.BestMethod));
  if (!D->StrFilter.BestMethod) return -1;
  D->StrFilter.m = allocate_matrix(D->FrameHdr.MaxNrOfFilters, NROFFRICEMETHODS, sizeof(**D->StrFilter.m));
  if (!D->StrFilter.m) return -1;
  D->StrFilter.Data = allocate_matrix(D->FrameHdr.MaxNrOfFilters, (1<<SIZE_CODEDPREDORDER) * SIZE_PREDCOEF, sizeof(**D->StrFilter.Data));
  if (!D->StrFilter.Data) return -1;
  D->StrFilter.DataLen = calloc(D->FrameHdr.MaxNrOfFilters, sizeof(*D->StrFilter.DataLen));
  if (!D->StrFilter.DataLen) return -1;
  D->StrFilter.CPredOrder = calloc(NROFFRICEMETHODS, sizeof(*D->StrFilter.CPredOrder));
  if (!D->StrFilter.CPredOrder) return -1;
  D->StrFilter.CPredCoef = allocate_matrix(NROFFRICEMETHODS, MAXCPREDORDER, sizeof(**D->StrFilter.CPredCoef));
  if (!D->StrFilter.CPredCoef) return -1;
  D->StrPtable.Coded = calloc(D->FrameHdr.MaxNrOfPtables, sizeof(*D->StrPtable.Coded));
  if (!D->StrPtable.Coded) return -1;
  D->StrPtable.BestMethod = calloc(D->FrameHdr.MaxNrOfPtables, sizeof(*D->StrPtable.BestMethod));
  if (!D->StrPtable.BestMethod) return -1;
  D->StrPtable.m  = allocate_matrix(D->FrameHdr.MaxNrOfPtables, NROFPRICEMETHODS, sizeof(**D->StrPtable.m));
  if (!D->StrPtable.m) return -1;
  D->StrPtable.Data = allocate_matrix(D->FrameHdr.MaxNrOfPtables, AC_BITS * AC_HISMAX, sizeof(**D->StrPtable.Data));
  if (!D->StrPtable.Data) return -1;
  D->StrPtable.DataLen = calloc(D->FrameHdr.MaxNrOfPtables, sizeof(*D->StrPtable.DataLen));
  if (!D->StrPtable.DataLen) return -1;
  D->StrPtable.CPredOrder = calloc(NROFPRICEMETHODS, sizeof(*D->StrPtable.CPredOrder));
  if (!D->StrPtable.CPredOrder) return -1;
  D->StrPtable.CPredCoef = allocate_matrix(NROFPRICEMETHODS, MAXCPREDORDER, sizeof(**D->StrPtable.CPredCoef));
  if (!D->StrPtable.CPredCoef) return -1;
  D->P_one = allocate_matrix(D->FrameHdr.MaxNrOfPtables, AC_HISMAX, sizeof(**D->P_one));
  if (!D->P_one) return -1;
  D->AData = calloc(D->FrameHdr.BitStreamLen,  sizeof(*D->AData));
  if (!D->AData) return -1;
  return 0;
}

/***************************************************************************/
/*                                                                         */
/* name     : DST_InitDecoder                                              */
/*                                                                         */
/* function : Complete initialisation of the DST decoder.                  */
/*                                                                         */
/* pre      : argc, argv[][]                                               */
/*                                                                         */
/* post     : D->CodOpt: .Format, .Mask, .InStreamName, .JobName,          */
/*                       .OutFileName, .DebugName, .Debug, .LengthName,    */
/*                       .Length                                           */
/*            D->StrFilter.TableType, D->StrPtable.TableType               */
/*                                                                         */
/*            Memory allocated for:                                        */
/*              D->FirPtrs    : .Pnt,                                      */
/*              D->FrameHdr   : .PredOrder, .ICoefA,                       */
/*                              .FSeg.NrOfSegments, .FSeg.SegmentLen,      */
/*                              .FSeg.Table4Segment, .Filter4Bit,          */
/*                              .PSeg.NrOfSegments, .PSeg.SegmentLen,      */
/*                              .PSeg.Table4Segment, .Ptable4Bit,          */
/*              D->DsdFrame,                                               */
/*              D->PredicVal, D->P_one, D->AData                           */
/*                                                                         */
/***************************************************************************/

int DST_InitDecoder(ebunch * D, int NrOfChannels, int SampleRate) 
{
  int  retval = 0;

  memset(D, 0, sizeof(ebunch));

  if (NrOfChannels < 1 || NrOfChannels > MAX_CHANNELS ||
      (SampleRate != 64 && SampleRate != 128 && SampleRate != 256)) return -1;
  D->FrameHdr.NrOfChannels   = NrOfChannels;
  /*  64FS =>  4704 */
  /* 128FS =>  9408 */
  /* 256FS => 18816 */
  D->FrameHdr.MaxFrameLen    = (588 * SampleRate / 8); 
  D->FrameHdr.ByteStreamLen  = D->FrameHdr.MaxFrameLen   * D->FrameHdr.NrOfChannels;
  D->FrameHdr.BitStreamLen   = D->FrameHdr.ByteStreamLen * RESOL;
  D->FrameHdr.NrOfBitsPerCh  = D->FrameHdr.MaxFrameLen   * RESOL;
  D->FrameHdr.MaxNrOfFilters = 2 * D->FrameHdr.NrOfChannels;
  D->FrameHdr.MaxNrOfPtables = 2 * D->FrameHdr.NrOfChannels;

  D->FrameHdr.FrameNr = 0;
  D->StrFilter.TableType = FILTER;
  D->StrPtable.TableType = PTABLE;

  retval = AllocateDecMemory(D);

  if (retval==0) 
  {
    retval = CCP_CalcInit(&D->StrFilter);
  }
  if (retval==0) 
  {
    retval = CCP_CalcInit(&D->StrPtable);
  }

  if (retval != 0) FreeDecMemory(D);
  return retval;
}

/***************************************************************************/
/*                                                                         */
/* name     : DST_CloseDecoder                                             */
/*                                                                         */
/* function : Complete termination of the DST decoder.                     */
/*                                                                         */
/* pre      : Complete D-structure                                         */
/*                                                                         */
/* post     : None                                                         */
/*                                                                         */
/***************************************************************************/

int DST_CloseDecoder(ebunch * D)
{
  int retval = 0;
  /* Free the memory that was used for the arrays */
  FreeDecMemory(D);

  return(retval);
}

