/**
 * @file usb-audio-output.h
 * @brief Direct USB audio output context for bit-perfect playback.
 *
 * Pipeline architecture:
 * - Pre-allocated ring buffer of 64 URB slots
 * - Each URB = 8 ISO packets (1ms of audio at high-speed)
 * - URBs complete in FIFO order (ISO_ASAP guarantees this)
 * - No malloc/free during streaming — avoids MTE pointer tag issues
 */

#pragma once

#include <atomic>
#include <cstdint>
#include <linux/usbdevice_fs.h>

/**
 * Number of isochronous packets per URB submission.
 * At USB high-speed (125us microframes), 8 packets = 1ms of audio.
 */
#define USB_AUDIO_PACKETS_PER_URB 8

/**
 * Number of URBs in the ring buffer.
 * 80 URBs ≈ 80 ms of in-flight audio at 44.1 kHz, which empirically gives
 * the xHCI host controller enough scheduling headroom to maintain
 * continuous isochronous output without underruns on commodity Android
 * SoCs. Smaller pipelines (< ~64 URBs at 44.1 kHz) trigger glitches as
 * the ring drains faster than the URB submit/reap cycle can refill it.
 */
#define USB_AUDIO_NUM_URBS 80

/**
 * Max bytes per URB data buffer (also the size of the residual buffer).
 * Bytes per URB = frames per microframe × bytes per frame × 8 packets, and
 * the async feedback lets frames per microframe run up to ~1% above nominal.
 * Worst case at 768 kHz, 32-bit stereo: ceil(96 × 1.01) = 97 frames × 8 bytes
 *   × 8 packets = 6208 bytes. The old 4096 only covered 384 kHz (3072 bytes),
 *   so 705.6/768 kHz overflowed every ring slot and dropped audio.
 * 8192 covers stereo 32-bit up to ~1 MHz (and e.g. 8ch 32-bit at 192 kHz).
 * Streams that would still exceed it are refused at creation — see
 * maxUrbBytesFor() in usb-audio-output.cpp — instead of corrupting memory.
 */
#define USB_AUDIO_URB_BUFFER_SIZE 8192

/**
 * One slot in the pre-allocated URB ring buffer.
 * The URB struct and data buffer are allocated once at stream creation
 * and reused for the lifetime of the stream. This avoids all MTE
 * pointer tag issues since we never pass malloc'd pointers through
 * the kernel and back.
 */
struct UrbSlot {
    /**
     * The URB struct, heap-allocated with enough trailing space for
     * USB_AUDIO_PACKETS_PER_URB iso_frame_desc entries.
     */
    struct usbdevfs_urb *urb;

    /** Data buffer for PCM audio. Fixed size, pre-allocated. */
    uint8_t *buffer;

    /** Actual number of bytes written to buffer for current submission. */
    int dataLength;
};

/**
 * Aggregate state for one USB audio output stream.
 */
struct UsbAudioContext {
    int fd;
    int interfaceId;
    int endpointOut;
    int endpointFeedback;
    int32_t sampleRate;
    int32_t channelCount;
    int32_t bitDepth;
    int32_t strictResolution; // valid bits in the slot, or zero for best-effort playback
    int32_t bytesPerSample;
    int32_t bytesPerFrame;
    int32_t maxPacketSize;

    std::atomic<bool> running;
    enum class Mute { Off, Pcm, Dop };
    std::atomic<Mute> mute{Mute::Off};

    /** Scratch buffer for PCM format conversion (float -> int16/24/32). */
    uint8_t *transferBuffer;
    int32_t transferBufferCapacity;

    /** Whole PCM frames accepted by USBDEVFS_SUBMITURB since the last reset. */
    std::atomic<int64_t> framesWritten;
    std::atomic<bool> writeFailed;
    bool interfaceClaimed;

    // ── Ring buffer ─────────────────────────────────────────────
    /** Pre-allocated URB slots. Never freed during streaming. */
    UrbSlot ring[USB_AUDIO_NUM_URBS];

    /** Index of next slot to fill and submit (wraps modulo NUM_URBS). */
    int submitIdx;

    /** Index of next slot to reap (wraps modulo NUM_URBS). */
    int reapIdx;

    /** Number of URBs currently submitted and not yet reaped. */
    int urbsInFlight;

    /** Whether ring buffers have been allocated. */
    bool ringAllocated;

    /** Fractional accumulator for sample-rate-to-packet-size conversion. */
    double frameAccumulator;

    /**
     * Frames per microframe, calibrated from the DAC's async feedback endpoint.
     * More accurate than the nominal sampleRate/8000.0 calculation because it
     * reflects the DAC's actual hardware clock frequency.
     * E.g., nominal 44100Hz = 5.5125 fpmf, but DAC may report 5.5127 (44101.6Hz).
     * Without calibration, the drift causes periodic pops as the DAC's internal
     * buffer underflows or overflows.
     */
    double calibratedFpmf;

    /**
     * Whole PCM frames not yet sufficient for a full URB. Prepended on the
     * next write, submitted at EOS, or discarded on a seek.
     */
    uint8_t residualBuffer[USB_AUDIO_URB_BUFFER_SIZE];
    int residualBytes;

    /** Residual + new data joined for one submit. Grown on demand and kept, so
     *  the steady-state audio path does no malloc/free. */
    uint8_t *mergeBuffer;
    int mergeCapacity;

    // ── Continuous feedback ─────────────────────────────────────
    /**
     * Dedicated URB for the async feedback endpoint. Submitted at start
     * and continuously recycled during streaming. When the reap loop
     * gets this URB instead of an audio URB, it updates calibratedFpmf
     * and resubmits — tracking the DAC's actual clock in real-time.
     * Effective polling interval is ~1 ms (the host controller schedules
     * the feedback endpoint once per microframe).
     */
    struct usbdevfs_urb *feedbackUrb;
    uint8_t feedbackBuffer[4];
    bool feedbackInFlight;

    /** Power-of-two scale that turns the DAC's raw feedback value into Q16.16
     *  frames per microframe (0 for spec-conforming DACs); detected from the
     *  first plausible reading. FEEDBACK_SHIFT_UNKNOWN until then. */
    int feedbackShift;

    // ── Feedback clock instrumentation (writer thread only) ───────────
    // handleFeedbackCompletion() runs on the audio thread at ~1 kHz, so this
    // accumulates arithmetic there and only formats (expensive) when a window
    // closes or an outlier appears. The point is the min/max envelope: an
    // instantaneous value that looks stable says nothing about how far the
    // clock actually swings between reports.

    /** Deviation-from-nominal envelope over the current window, in ppm.
     *  fbWindowStarted guards against reporting 0/0 for an empty window. */
    double fbPpmMin;
    double fbPpmMax;
    bool fbWindowStarted;

    /** Accepted feedback samples in the current window. */
    int64_t fbWindowCount;

    /** Samples rejected by the ±1% sanity gate: this window, and cumulative. */
    int64_t fbRejectedWindow;
    int64_t fbRejectedTotal;

    /** Largest |ppm| rejected in the current window. */
    double fbRejectedWorstPpm;

    /** Samples feedbackToFpmf could not parse (zero value, bad scale, short
     *  transfer) in the current window. Distinct from an out-of-range value. */
    int64_t fbUnusableWindow;

    // ── Float-path input level instrumentation (writer thread only) ───
    // The float decoder path (radio / MP3 / AAC: media3 → float →
    // convertFloatToIntNN) is the only place a stream is not integer-exact.
    // clampf() is its one lossy operation: a decoded sample beyond ±1.0 is
    // hard-clipped, which is audible as a hard, metallic, depthless signal and
    // is invisible everywhere else in the pipeline. Peak level plus a clip
    // count turns "sounds bad sometimes" into a number.
    double floatPeakAbs;   // max |sample| since the window started
    int64_t floatClipped;  // samples hard-clipped since the window started
    int64_t floatSamples;  // samples processed since the window started
    int64_t floatClipWarned;// floatClipped value of the last per-clip warning
};

#define FEEDBACK_SHIFT_UNKNOWN (-1000)

// ── Functions accessible from native-audio-engine ──────────────────

/**
 * Submit PCM data (already in the target bit depth) to the USB pipeline.
 * Blocks when the URB ring is full (natural backpressure from DAC clock).
 */
bool submitPcmToUrbs(UsbAudioContext *ctx, const uint8_t *pcmData, int totalBytes);
/** Submit the final whole frames and wait for the audio ring to finish. */
bool finishUsbAudio(UsbAudioContext *ctx);
bool flushUsbAudio(UsbAudioContext *ctx);

/** 16-bit → 32-bit: shift left 16. */
void padInt16ToInt32(const uint8_t *src, uint8_t *dst, int numSamples);

/** 24-bit packed (3 bytes/sample) → 32-bit: sign-extend + shift left 8. */
void padInt24ToInt32(const uint8_t *src, uint8_t *dst, int numSamples);

/** 16-bit → 24-bit packed (3 bytes/sample): shift left 8. Lossless — for DACs
 *  whose best alt setting uses a 3-byte subslot. */
void padInt16ToInt24(const uint8_t *src, uint8_t *dst, int numSamples);

/**
 * Generic packed little-endian integer PCM depth change for the combinations
 * the dedicated pads do not cover. inBits/outBits ∈ {16, 24, 32}. Widening is
 * an exact left shift. Narrowing (source deeper than the DAC's best format)
 * cannot be bit-perfect: it rounds to nearest with saturation, as the float
 * path does. Returns false for an unsupported depth.
 */
bool convertIntPcmDepth(const uint8_t *src, int inBits, uint8_t *dst, int outBits, int numSamples);

/** int32 holding a sign-extended 24-bit value → 32-bit: shift left 8.
 *  (Not used by the write paths: 32-bit input is treated as full-scale int32.) */
void shiftInt32From24(const uint8_t *src, uint8_t *dst, int numSamples);
