/**
 * @file usb-audio-output.cpp
 * @brief Direct USB audio output via Linux usbdevfs isochronous transfers.
 *
 * Pipeline: pre-allocated ring buffer of USB_AUDIO_NUM_URBS (= 80) URBs.
 * No malloc/free during streaming — completely avoids ARM MTE pointer tag
 * issues on Samsung devices.
 *
 * ISO URBs with ISO_ASAP complete in FIFO order, so we use a simple ring
 * with submit/reap indices. No need to identify which URB was reaped.
 */

#include "usb-audio-output.h"
#include "usb-audio-mute.h"

#include <jni.h>
#include <android/log.h>
#include <cerrno>
#include <cmath>
#include <cstdlib>
#include <cstring>
#include <new>
#include <unistd.h>
#include <time.h>
#include <atomic>
#include <climits>
#include <poll.h>
#include <sys/ioctl.h>
#include <sys/system_properties.h>
#include <linux/usbdevice_fs.h>

// Debug toggle: "adb shell setprop debug.decent.nofeedback 1" disables the
// continuous async-feedback polling (keeps the one-shot initial read).
static bool feedbackPollDisabled() {
    char v[PROP_VALUE_MAX] = {0};
    __system_property_get("debug.decent.nofeedback", v);
    return v[0] == '1';
}

#ifndef USBDEVFS_URB_ISO_ASAP
#define USBDEVFS_URB_ISO_ASAP 0x02
#endif

#define TAG "UsbAudioOutput"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO,  TAG, __VA_ARGS__)
#define LOGW(...) __android_log_print(ANDROID_LOG_WARN,  TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, TAG, __VA_ARGS__)

// ── Float → PCM conversion ──────────────────────────────────────────

static inline float clampf(float v) { return v > 1.0f ? 1.0f : (v < -1.0f ? -1.0f : v); }

/** Track the float-path peak and count values clampf() will hard-clip.
 *  Returns [v] unchanged so it can wrap the input in the converters below
 *  without changing what they compute. */
static inline float trackFloatLevel(UsbAudioContext *ctx, float v) {
    float a = v < 0.0f ? -v : v;
    if (a > ctx->floatPeakAbs) ctx->floatPeakAbs = a;
    if (a > 1.0f) ctx->floatClipped++;
    return v;
}

// Bit-perfect float→int conversion matching FFmpeg's libswresample normalization.
// FFmpeg normalizes: int / 2^N (e.g., int16 / 32768.0).
// Reconversion: float × 2^N gives exact round-trip for 16-bit and 24-bit because:
//   - 2^N is exactly representable in float32 (power of 2)
//   - float32 has 24-bit mantissa, covering int16 (16-bit) and int24 (24-bit) exactly
// Clamp after scaling to handle the asymmetry: -1.0 × 32768 = -32768 (valid min),
// but +1.0 × 32768 = 32768 (exceeds max 32767, needs clamping).
// Round to nearest (away from zero on ties) rather than truncating toward zero:
// a plain (int)s cast always rounds down in magnitude, which is a consistent
// downward bias of up to 1 LSB on every sample. That round trip is normally
// exact anyway (see above), but any upstream resampling/mixing/gain that
// isn't itself power-of-two-exact makes this bias real, not just theoretical.

static void convertFloatToInt16(UsbAudioContext *ctx, const float *src, uint8_t *dst, int n) {
    auto *out = reinterpret_cast<int16_t *>(dst);
    for (int i = 0; i < n; i++) {
        float s = roundf(clampf(trackFloatLevel(ctx, src[i])) * 32768.0f);
        if (s > 32767.0f) s = 32767.0f;
        if (s < -32768.0f) s = -32768.0f;
        out[i] = (int16_t)s;
    }
}
static void convertFloatToInt24(UsbAudioContext *ctx, const float *src, uint8_t *dst, int n) {
    for (int i = 0; i < n; i++) {
        float s = roundf(clampf(trackFloatLevel(ctx, src[i])) * 8388608.0f);
        if (s > 8388607.0f) s = 8388607.0f;
        if (s < -8388608.0f) s = -8388608.0f;
        int32_t v = (int32_t)s;
        dst[i*3] = v & 0xFF; dst[i*3+1] = (v>>8) & 0xFF; dst[i*3+2] = (v>>16) & 0xFF;
    }
}
static void convertFloatToInt32(UsbAudioContext *ctx, const float *src, uint8_t *dst, int n) {
    auto *out = reinterpret_cast<int32_t *>(dst);
    for (int i = 0; i < n; i++) {
        // Use double: float32 can't represent 2147483648.0 exactly (needs 31 bits,
        // float32 has 24-bit mantissa). Double has 53-bit mantissa — sufficient.
        double s = round((double)clampf(trackFloatLevel(ctx, src[i])) * 2147483648.0);
        if (s > 2147483647.0) s = 2147483647.0;
        if (s < -2147483648.0) s = -2147483648.0;
        out[i] = (int32_t)s;
    }
}

// ── Ring buffer management ──────────────────────────────────────────

/**
 * Allocate all URB slots in the ring buffer.
 * Called once at stream creation. All memory stays alive until destroy.
 */
static bool allocRing(UsbAudioContext *ctx) {
    size_t urbStructSize = sizeof(struct usbdevfs_urb) +
                           USB_AUDIO_PACKETS_PER_URB * sizeof(struct usbdevfs_iso_packet_desc);
    for (int i = 0; i < USB_AUDIO_NUM_URBS; i++) {
        ctx->ring[i].urb = (struct usbdevfs_urb *)calloc(1, urbStructSize);
        ctx->ring[i].buffer = (uint8_t *)malloc(USB_AUDIO_URB_BUFFER_SIZE);
        ctx->ring[i].dataLength = 0;
        if (!ctx->ring[i].urb || !ctx->ring[i].buffer) {
            LOGE("allocRing: OOM at slot %d", i);
            // Free what we allocated
            for (int j = 0; j <= i; j++) {
                free(ctx->ring[j].urb);
                free(ctx->ring[j].buffer);
            }
            return false;
        }
    }
    ctx->ringAllocated = true;
    return true;
}

/**
 * Free all URB slots. Called once at stream destruction.
 */
static void freeRing(UsbAudioContext *ctx) {
    if (!ctx->ringAllocated) return;
    for (int i = 0; i < USB_AUDIO_NUM_URBS; i++) {
        free(ctx->ring[i].urb);
        free(ctx->ring[i].buffer);
        ctx->ring[i].urb = nullptr;
        ctx->ring[i].buffer = nullptr;
    }
    ctx->ringAllocated = false;
}

// ── USB helpers ─────────────────────────────────────────────────────

/**
 * Worst-case bytes in one URB for this stream: the most frames a packet can
 * carry (nominal frames per microframe, plus the ~1% the async feedback may
 * push it up — handleFeedbackCompletion() accepts up to +1%), times bytes
 * per frame, times packets per URB. Must fit in USB_AUDIO_URB_BUFFER_SIZE.
 */
static int maxUrbBytesFor(int sampleRate, int bytesPerFrame) {
    int maxFramesPerPacket = (int)ceil(sampleRate / 8000.0 * 1.01);
    return maxFramesPerPacket * bytesPerFrame * USB_AUDIO_PACKETS_PER_URB;
}

/** One-shot read of the raw 4-byte feedback value (0 on failure). */
static uint32_t readFeedbackRaw(int fd, int ep) {
    uint8_t fb[4] = {};
    size_t sz = sizeof(struct usbdevfs_urb) + sizeof(struct usbdevfs_iso_packet_desc);
    auto *u = (struct usbdevfs_urb *)calloc(1, sz);
    if (!u) return 0;
    u->type = USBDEVFS_URB_TYPE_ISO;
    u->flags = USBDEVFS_URB_ISO_ASAP;
    u->endpoint = (unsigned char)ep;
    u->buffer = fb;
    u->buffer_length = 4;
    u->number_of_packets = 1;
    u->iso_frame_desc[0].length = 4;
    if (ioctl(fd, USBDEVFS_SUBMITURB, u) < 0) { free(u); return 0; }
    struct usbdevfs_urb *c = nullptr;
    usleep(2000);
    if (ioctl(fd, USBDEVFS_REAPURBNDELAY, &c) < 0) {
        ioctl(fd, USBDEVFS_DISCARDURB, u);
        ioctl(fd, USBDEVFS_REAPURBNDELAY, &c);
        free(u); return 0;
    }
    uint32_t raw = 0;
    if (u->iso_frame_desc[0].actual_length >= 3) {
        raw = (uint32_t)fb[0] | ((uint32_t)fb[1] << 8) | ((uint32_t)fb[2] << 16) |
              (u->iso_frame_desc[0].actual_length >= 4 ? ((uint32_t)fb[3] << 24) : 0u);
    }
    free(u);
    return raw;
}

/**
 * Converts a raw feedback value to frames per microframe. UAC2 high-speed
 * feedback is Q16.16, but some DACs report another scale (10.14 in 3 bytes,
 * or per 1 ms frame); like Linux snd-usb-audio, the power-of-two scale that
 * lands near the nominal rate is detected once from the first plausible
 * reading. Returns 0 if the value is unusable.
 */
static double feedbackToFpmf(UsbAudioContext *ctx, uint32_t raw) {
    if (raw == 0) return 0;
    double nominal = ctx->sampleRate / 8000.0;
    double f = raw / 65536.0;
    if (ctx->feedbackShift == FEEDBACK_SHIFT_UNKNOWN) {
        int shift = 0;
        double g = f;
        while (g < nominal * 0.75 && shift < 8) { g *= 2; shift++; }
        while (g > nominal * 1.5 && shift > -8) { g /= 2; shift--; }
        if (!(g > nominal * 0.75 && g < nominal * 1.5)) return 0;
        ctx->feedbackShift = shift;
        if (shift != 0) {
            LOGI("Feedback: non-Q16.16 format detected, scaling by 2^%d", shift);
        }
    }
    return ldexp(f, ctx->feedbackShift);
}

// ── Continuous feedback ─────────────────────────────────────────────

/**
 * Allocate and initialize the feedback URB (called once at creation).
 */
static bool allocFeedbackUrb(UsbAudioContext *ctx) {
    size_t sz = sizeof(struct usbdevfs_urb) + sizeof(struct usbdevfs_iso_packet_desc);
    ctx->feedbackUrb = (struct usbdevfs_urb *)calloc(1, sz);
    if (!ctx->feedbackUrb) return false;
    ctx->feedbackInFlight = false;
    memset(ctx->feedbackBuffer, 0, sizeof(ctx->feedbackBuffer));
    return true;
}

/**
 * Submit the feedback URB to read the DAC's async feedback endpoint.
 * The endpoint returns 4 bytes (Q16.16 format) reporting the DAC's
 * actual frames-per-microframe.
 */
static bool submitFeedbackUrb(UsbAudioContext *ctx) {
    if (ctx->endpointFeedback <= 0 || !ctx->feedbackUrb || ctx->feedbackInFlight)
        return false;

    struct usbdevfs_urb *u = ctx->feedbackUrb;
    size_t sz = sizeof(struct usbdevfs_urb) + sizeof(struct usbdevfs_iso_packet_desc);
    memset(u, 0, sz);
    u->type = USBDEVFS_URB_TYPE_ISO;
    u->flags = USBDEVFS_URB_ISO_ASAP;
    u->endpoint = (unsigned char)ctx->endpointFeedback;
    u->buffer = ctx->feedbackBuffer;
    u->buffer_length = 4;
    u->number_of_packets = 1;
    u->iso_frame_desc[0].length = 4;

    if (ioctl(ctx->fd, USBDEVFS_SUBMITURB, u) < 0) {
        LOGW("submitFeedbackUrb: failed errno=%d (%s)", errno, strerror(errno));
        return false;
    }
    ctx->feedbackInFlight = true;
    return true;
}

/**
 * Process a completed feedback URB: parse the DAC's clock rate and
 * update calibratedFpmf for real-time clock tracking.
 *
 * Also keeps the instrumentation that answers the question this loop exists to
 * answer: is the DAC's reported clock steady, or does it swing? The instantaneous
 * value is already logged by the once-per-second "Write:" line; what this adds is
 * the per-window min/max ppm envelope, plus counts of rejected and unparseable
 * samples. A single bad reading, or quiet noise, is invisible in an
 * instantaneous log but shows up here.
 */
static std::atomic<int64_t> g_feedbackCount{0};

/** Feedback samples per instrumentation window (≈10 s at the ~1 kHz feedback rate). */
static const int64_t kFeedbackWindowSamples = 10000;

static void handleFeedbackCompletion(UsbAudioContext *ctx) {
    ctx->feedbackInFlight = false;
    int64_t count = ++g_feedbackCount;

    unsigned len = ctx->feedbackUrb->iso_frame_desc[0].actual_length;
    if (len < 3) {
        // Short/empty transfer: there is no value to parse at all.
        ctx->fbUnusableWindow++;
        if (ctx->fbUnusableWindow <= 3) {
            LOGW("Feedback UNUSABLE: short transfer (len=%u)", len);
        }
    } else {
        uint8_t *fb = ctx->feedbackBuffer;
        uint32_t raw = (uint32_t)fb[0] | ((uint32_t)fb[1] << 8) | ((uint32_t)fb[2] << 16) |
                       (len >= 4 ? ((uint32_t)fb[3] << 24) : 0u);
        double newFpmf = feedbackToFpmf(ctx, raw);

        // Sanity check: feedback should be within ±1% of nominal
        double nominal = ctx->sampleRate / 8000.0;

        if (newFpmf == 0.0) {
            // feedbackToFpmf() refused the value: a zero read, or feedbackShift
            // is still unknown and no power-of-two scale brought it near nominal.
            // A different failure from "parsed, but out of range".
            ctx->fbUnusableWindow++;
            if (ctx->fbUnusableWindow <= 3) {
                LOGW("Feedback UNUSABLE: raw=0x%08x len=%u (feedbackShift=%d)",
                     raw, len, ctx->feedbackShift);
            }
        } else {
            double ppm = (newFpmf - nominal) / nominal * 1e6;
            if (newFpmf > nominal * 0.99 && newFpmf < nominal * 1.01) {
                if (!ctx->fbWindowStarted) {
                    ctx->fbPpmMin = ppm;
                    ctx->fbPpmMax = ppm;
                    ctx->fbWindowStarted = true;
                } else {
                    if (ppm < ctx->fbPpmMin) ctx->fbPpmMin = ppm;
                    if (ppm > ctx->fbPpmMax) ctx->fbPpmMax = ppm;
                }
                ctx->fbWindowCount++;
                ctx->calibratedFpmf = newFpmf;
            } else {
                // Outside ±1% of nominal — must never size packets (it could push
                // an URB past its slot buffer). Full detail for the first few,
                // then one in a hundred: a DAC that always reports garbage must
                // not flood logd from the audio thread.
                ctx->fbRejectedWindow++;
                ctx->fbRejectedTotal++;
                double absPpm = ppm < 0 ? -ppm : ppm;
                if (absPpm > ctx->fbRejectedWorstPpm) ctx->fbRejectedWorstPpm = absPpm;
                if (ctx->fbRejectedTotal <= 5 || ctx->fbRejectedTotal % 100 == 0) {
                    LOGW("Feedback REJECTED #%lld: raw=0x%08x fpmf=%.4f (%.1f Hz) = %+.0f ppm off nominal",
                         (long long)ctx->fbRejectedTotal, raw, newFpmf, newFpmf * 8000.0, ppm);
                }
            }
        }
    }

    // Window summary. The min/max envelope is the measurement that matters: a
    // clock that reads 6.0002 every time gives min=max=+33 ppm, whereas one that
    // averages +33 ppm while swinging between -200 and +400 does not.
    if (count % kFeedbackWindowSamples == 0) {
        LOGI("Feedback #%lld: now=%.4f (%.1f Hz); drift min=%+.1f max=%+.1f ppm over %lld samples; "
             "rejected=%lld (total %lld, worst |%.0f| ppm); unusable=%lld",
             (long long)count, ctx->calibratedFpmf, ctx->calibratedFpmf * 8000.0,
             ctx->fbWindowStarted ? ctx->fbPpmMin : 0.0,
             ctx->fbWindowStarted ? ctx->fbPpmMax : 0.0,
             (long long)ctx->fbWindowCount,
             (long long)ctx->fbRejectedWindow,
             (long long)ctx->fbRejectedTotal,
             ctx->fbRejectedWorstPpm,
             (long long)ctx->fbUnusableWindow);
        // Start a fresh window.
        ctx->fbWindowStarted = false;
        ctx->fbWindowCount = 0;
        ctx->fbRejectedWindow = 0;
        ctx->fbRejectedWorstPpm = 0.0;
        ctx->fbUnusableWindow = 0;
    }

    // Resubmit for continuous tracking
    if (ctx->running.load()) submitFeedbackUrb(ctx);
}

// ── ISO URB submission / reap ───────────────────────────────────────

/**
 * Submit the URB at ring[submitIdx] with the given packet layout.
 * @param numPackets  Actual number of packets (no zero-length padding)
 * Returns 0 on success, -1 on error.
 */
static int submitRingUrb(UsbAudioContext *ctx, const int *pktSizes, int numPackets, int totalBytes) {
    UrbSlot *slot = &ctx->ring[ctx->submitIdx];
    struct usbdevfs_urb *u = slot->urb;

    // Clear the full URB struct including iso_frame_desc (stale actual_length/status)
    size_t clearSize = sizeof(struct usbdevfs_urb) +
                       numPackets * sizeof(struct usbdevfs_iso_packet_desc);
    memset(u, 0, clearSize);

    u->type = USBDEVFS_URB_TYPE_ISO;
    u->flags = USBDEVFS_URB_ISO_ASAP;
    u->endpoint = (unsigned char)ctx->endpointOut;
    u->buffer = slot->buffer;
    u->buffer_length = totalBytes;
    u->number_of_packets = numPackets;
    for (int i = 0; i < numPackets; i++)
        u->iso_frame_desc[i].length = (unsigned)pktSizes[i];

    slot->dataLength = totalBytes;

    int ret = ioctl(ctx->fd, USBDEVFS_SUBMITURB, u);
    if (ret < 0) {
        LOGE("SUBMITURB FAILED slot=%d ep=0x%02x bytes=%d pkts=%d errno=%d (%s)",
             ctx->submitIdx, ctx->endpointOut, totalBytes, numPackets, errno, strerror(errno));
        return -1;
    }

    ctx->submitIdx = (ctx->submitIdx + 1) % USB_AUDIO_NUM_URBS;
    ctx->urbsInFlight++;
    ctx->framesWritten.fetch_add(totalBytes / ctx->bytesPerFrame, std::memory_order_relaxed);
    return 0;
}

/** True if [u] is one of this context's audio ring URBs. */
static bool isRingUrb(const UsbAudioContext *ctx, const struct usbdevfs_urb *u) {
    for (int i = 0; i < USB_AUDIO_NUM_URBS; i++)
        if (ctx->ring[i].urb == u) return true;
    return false;
}

static long elapsedMsSince(const struct timespec *start) {
    struct timespec now;
    clock_gettime(CLOCK_MONOTONIC, &now);
    return (now.tv_sec - start->tv_sec) * 1000L + (now.tv_nsec - start->tv_nsec) / 1000000L;
}

/**
 * Reap the oldest submitted URB (at ring[reapIdx]).
 * ISO URBs with ISO_ASAP complete in FIFO order, so we always reap
 * the oldest one.
 *
 * IMPORTANT: REAPURBNDELAY returns ANY completed URB — audio or feedback.
 * If we get a feedback URB, we process it (update fpmf, resubmit) and
 * retry. This implements continuous real-time clock calibration on the
 * same thread as audio URB recycling — no second thread, no extra
 * synchronization.
 *
 * Waiting: usbfs signals POLLOUT on the device fd as soon as an async URB has
 * completed, so the thread sleeps in poll() until there is something to reap
 * (it used to poll REAPURBNDELAY every 125 µs: ~8000 wake-ups/s at nice -19
 * in the steady state, where the ring is always full).
 *
 * @param timeoutMs  Maximum wait in milliseconds (wall clock)
 * @return 0 = success (audio URB reaped), -1 = error, -2 = timeout
 */
static int reapOldestUrb(UsbAudioContext *ctx, int timeoutMs) {
    struct timespec start;
    clock_gettime(CLOCK_MONOTONIC, &start);

    for (;;) {
        if (elapsedMsSince(&start) >= timeoutMs) return -2;
        struct usbdevfs_urb *c = nullptr;
        int ret = ioctl(ctx->fd, USBDEVFS_REAPURBNDELAY, &c);
        if (ret == 0 && c != nullptr) {
            // Check if this is a feedback URB (not an audio URB)
            if (c == ctx->feedbackUrb) {
                handleFeedbackCompletion(ctx);
                continue;  // retry — we need an audio URB
            }
            if (!isRingUrb(ctx, c)) {
                // Leftover from an earlier session (e.g. a leaked one-shot
                // feedback URB): counting it would desync the ring.
                LOGW("reapOldestUrb: ignoring foreign completion %p", c);
                continue;
            }
            // Audio URB reaped successfully
            ctx->reapIdx = (ctx->reapIdx + 1) % USB_AUDIO_NUM_URBS;
            ctx->urbsInFlight--;
            if (c->status || c->error_count) return -1;
            for (int i = 0; i < c->number_of_packets; ++i) {
                if (c->iso_frame_desc[i].status) return -1;
            }
            return 0;
        }
        if (ret < 0 && errno != EAGAIN) {
            if (errno == EINTR) continue;
            LOGE("reapOldestUrb: error errno=%d (%s)", errno, strerror(errno));
            return -1;
        }
        long waited = elapsedMsSince(&start);
        if (waited >= timeoutMs) return -2;  // timeout

        struct pollfd pfd;
        pfd.fd = ctx->fd;
        pfd.events = POLLOUT | POLLWRNORM;
        pfd.revents = 0;
        int pr = poll(&pfd, 1, (int)(timeoutMs - waited));
        if (pr < 0 && errno != EINTR) {
            usleep(125);  // poll not usable here: fall back to the old cadence
        } else if (pr > 0 && (pfd.revents & (POLLHUP | POLLERR | POLLNVAL)) &&
                   !(pfd.revents & POLLOUT)) {
            // Device gone: the next REAPURBNDELAY reports the error (ENODEV);
            // avoid spinning on an fd that polls ready forever.
            usleep(1000);
        }
    }
}

/**
 * Drain ALL in-flight URBs. Blocks until every URB is reaped or timeout.
 *
 * @param discardPending when true, issue USBDEVFS_DISCARDURB for URBs that did
 *        not complete naturally. When false, leave them for the caller's
 *        USBDEVFS_RESET/close (the exit path): on the Amlogic kernel,
 *        DISCARDURB for an already-completed URB can block inside usbfs and
 *        wedge the release thread, which is what left the DAC claimed after
 *        Exit until a physical replug.
 * @return Number of URBs successfully drained
 */
static int drainAllUrbs(UsbAudioContext *ctx, bool discardPending = true) {
    int drained = 0;
    int initialCount = ctx->urbsInFlight;
    LOGI("drainAllUrbs: draining %d URBs (feedback=%s, discardPending=%d)...",
         initialCount, ctx->feedbackInFlight ? "in-flight" : "idle",
         discardPending ? 1 : 0);

    // Discard the feedback URB first so it doesn't interfere with draining
    if (discardPending && ctx->feedbackInFlight && ctx->feedbackUrb) {
        ioctl(ctx->fd, USBDEVFS_DISCARDURB, ctx->feedbackUrb);
        struct usbdevfs_urb *c = nullptr;
        for (int i = 0; i < 50; i++) {
            if (ioctl(ctx->fd, USBDEVFS_REAPURBNDELAY, &c) == 0) {
                if (c == ctx->feedbackUrb) break;
                if (ctx->urbsInFlight > 0 && isRingUrb(ctx, c)) {
                    ctx->reapIdx = (ctx->reapIdx + 1) % USB_AUDIO_NUM_URBS;
                    --ctx->urbsInFlight;
                    ++drained;
                }
            }
            usleep(100);
        }
        ctx->feedbackInFlight = false;
    }

    // Phase 1: try to reap naturally (URBs that completed normally)
    while (ctx->urbsInFlight > 0) {
        int result = reapOldestUrb(ctx, 500);
        if (result == 0) {
            drained++;
        } else {
            break;
        }
    }

    if (ctx->urbsInFlight > 0) {
        const int remaining = ctx->urbsInFlight;
        LOGW("drainAllUrbs: %d/%d reaped naturally, %d still in flight",
             drained, initialCount, remaining);

        if (discardPending) {
            // Phase 2: ask the kernel to discard the remaining URBs. On the
            // Amlogic kernel this can block if the URB already completed, which
            // is why the exit path calls us with discardPending=false and lets
            // USBDEVFS_RESET/close abort them instead.
            for (int i = 0; i < remaining; i++) {
                int slotIdx = (ctx->reapIdx + i) % USB_AUDIO_NUM_URBS;
                ioctl(ctx->fd, USBDEVFS_DISCARDURB, ctx->ring[slotIdx].urb);
            }
        }

        // Phase 3: Reap ALL pending completions from the event ring. CRITICAL:
        // Don't match 1:1 with discards — REAPURBNDELAY returns completions from
        // ANY endpoint in ANY order. We must drain the entire completion queue
        // to prevent event ring accumulation that would corrupt future streams.
        int reaped = 0;
        for (int attempt = 0; attempt < 500; attempt++) {
            struct usbdevfs_urb *c = nullptr;
            int ret = ioctl(ctx->fd, USBDEVFS_REAPURBNDELAY, &c);
            if (ret == 0 && c != nullptr) {
                reaped++;
            } else if (ret < 0 && errno != EAGAIN) {
                LOGE("drainAllUrbs: reap error errno=%d", errno);
                break;
            } else {
                usleep(1000);  // 1ms
            }
        }
        if (discardPending) {
            LOGI("drainAllUrbs: discarded %d, reaped %d completions", remaining, reaped);
        } else {
            LOGI("drainAllUrbs: reaped %d completions, left %d for reset/close",
                 reaped, remaining - reaped);
        }
        drained += reaped;

        // Phase 4: Flush any remaining stale completions (from previous
        // sessions' leaked feedback URBs, etc.)
        for (int i = 0; i < 10; i++) {
            struct usbdevfs_urb *c = nullptr;
            if (ioctl(ctx->fd, USBDEVFS_REAPURBNDELAY, &c) == 0 && c != nullptr) {
                LOGW("drainAllUrbs: flushed stale completion %p", c);
                drained++;
            } else {
                break;
            }
        }
    }

    // Reset ring to clean state
    ctx->urbsInFlight = 0;
    ctx->submitIdx = 0;
    ctx->reapIdx = 0;

    LOGI("drainAllUrbs: drained %d/%d, ring reset", drained, initialCount);
    return drained;
}

// ── JNI entry points ────────────────────────────────────────────────

static bool failWrite(UsbAudioContext *ctx) {
    ctx->writeFailed.store(true);
    ctx->running.store(false);
    return false;
}

// A full ring holds about 80 ms. Keep one deadline for the entire drain;
// feedback completions and individual slow URBs must not extend it.
static bool waitForAudioRing(UsbAudioContext *ctx) {
    struct timespec start;
    clock_gettime(CLOCK_MONOTONIC, &start);
    while (ctx->urbsInFlight > 0 && ctx->running.load()) {
        long remaining = 500 - elapsedMsSince(&start);
        if (remaining <= 0 || reapOldestUrb(ctx, (int)remaining) != 0) return failWrite(ctx);
    }
    return ctx->urbsInFlight == 0;
}

extern "C" {

JNIEXPORT jlong JNICALL
Java_com_decent_usbaudio_UsbAudioStream_nativeUsbAudioCreate(
        JNIEnv *, jobject, jint fd, jint ifId, jint epOut, jint epFb,
        jint rate, jint ch, jint bits, jint maxPkt, jint strictResolution) {
    LOGI("Create: fd=%d ep=0x%02x rate=%d ch=%d bits=%d maxPkt=%d",
         fd, epOut, rate, ch, bits, maxPkt);
    // Refuse formats whose URBs would not fit the fixed ring-slot buffers
    // (previously 705.6/768 kHz silently overflowed them). Returning 0 makes
    // UsbAudioStream.isReady false, so the sink falls back to system audio.
    int worstUrbBytes = maxUrbBytesFor(rate, (bits / 8) * ch);
    if (worstUrbBytes > USB_AUDIO_URB_BUFFER_SIZE) {
        LOGE("Create: rate=%d ch=%d bits=%d needs up to %d bytes per URB, "
             "buffer is %d — format not supported by the USB driver",
             rate, ch, bits, worstUrbBytes, USB_AUDIO_URB_BUFFER_SIZE);
        return 0;
    }

    auto *ctx = new(std::nothrow) UsbAudioContext();
    if (!ctx) return 0;
    ctx->fd = fd;
    ctx->interfaceId = ifId;
    ctx->endpointOut = epOut;
    ctx->endpointFeedback = epFb;
    ctx->sampleRate = rate;
    ctx->channelCount = ch;
    ctx->bitDepth = bits;
    ctx->strictResolution = strictResolution;
    ctx->bytesPerSample = bits / 8;
    ctx->bytesPerFrame = (bits / 8) * ch;
    ctx->maxPacketSize = maxPkt;
    ctx->running.store(false);
    ctx->transferBuffer = nullptr;
    ctx->transferBufferCapacity = 0;
    ctx->writeFailed.store(false);
    ctx->framesWritten = 0;
    ctx->interfaceClaimed = true;
    ctx->submitIdx = 0;
    ctx->reapIdx = 0;
    ctx->urbsInFlight = 0;
    ctx->ringAllocated = false;
    ctx->frameAccumulator = 0.0;
    ctx->calibratedFpmf = rate / 8000.0;
    ctx->residualBytes = 0;
    memset(ctx->residualBuffer, 0, sizeof(ctx->residualBuffer));
    memset(ctx->ring, 0, sizeof(ctx->ring));
    ctx->feedbackUrb = nullptr;
    ctx->feedbackInFlight = false;
    memset(ctx->feedbackBuffer, 0, sizeof(ctx->feedbackBuffer));
    ctx->feedbackShift = FEEDBACK_SHIFT_UNKNOWN;
    ctx->mergeBuffer = nullptr;
    ctx->mergeCapacity = 0;
    // Feedback instrumentation
    ctx->fbPpmMin = 0.0;
    ctx->fbPpmMax = 0.0;
    ctx->fbWindowStarted = false;
    ctx->fbWindowCount = 0;
    ctx->fbRejectedWindow = 0;
    ctx->fbRejectedTotal = 0;
    ctx->fbRejectedWorstPpm = 0.0;
    ctx->fbUnusableWindow = 0;
    // Float-path level instrumentation
    ctx->floatPeakAbs = 0.0;
    ctx->floatClipped = 0;
    ctx->floatSamples = 0;
    ctx->floatClipWarned = 0;

    if (!allocRing(ctx)) {
        delete ctx;
        return 0;
    }

    if (!allocFeedbackUrb(ctx)) {
        freeRing(ctx);
        delete ctx;
        return 0;
    }

    return reinterpret_cast<jlong>(ctx);
}

JNIEXPORT jboolean JNICALL
Java_com_decent_usbaudio_UsbAudioStream_nativeUsbAudioSetAltSetting(
        JNIEnv *, jobject, jlong h, jint alt) {
    auto *ctx = reinterpret_cast<UsbAudioContext *>(h);
    if (!ctx) return JNI_FALSE;
    struct usbdevfs_setinterface si = {};
    si.interface = (unsigned)ctx->interfaceId;
    si.altsetting = (unsigned)alt;
    int r = ioctl(ctx->fd, USBDEVFS_SETINTERFACE, &si);
    LOGI("setAlt(%d,%d): ret=%d errno=%d", ctx->interfaceId, alt, r, errno);
    return r >= 0 ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jboolean JNICALL
Java_com_decent_usbaudio_UsbAudioStream_nativeUsbAudioSetSampleRate(
        JNIEnv *, jobject, jlong h, jint rate, jint csId) {
    auto *ctx = reinterpret_cast<UsbAudioContext *>(h);
    if (!ctx) return JNI_FALSE;
    ctx->sampleRate = rate;
    return JNI_TRUE;
}

JNIEXPORT jboolean JNICALL
Java_com_decent_usbaudio_UsbAudioStream_nativeUsbAudioStart(
        JNIEnv *, jobject, jlong h) {
    auto *ctx = reinterpret_cast<UsbAudioContext *>(h);
    if (!ctx) return JNI_FALSE;
    ctx->running.store(true);
    ctx->framesWritten = 0;
    ctx->submitIdx = 0;
    ctx->reapIdx = 0;
    ctx->urbsInFlight = 0;
    ctx->frameAccumulator = 0.0;
    ctx->residualBytes = 0;

    // Initial calibration from the DAC's async feedback endpoint.
    // Pipeline is empty here, so REAPURBNDELAY can only return the feedback URB.
    double nominalFpmf = ctx->sampleRate / 8000.0;
    ctx->calibratedFpmf = nominalFpmf;
    ctx->feedbackShift = FEEDBACK_SHIFT_UNKNOWN;
    // Fresh instrumentation window for this stream (fbRejectedTotal is kept:
    // it is cumulative over the context's lifetime).
    ctx->fbPpmMin = 0.0;
    ctx->fbPpmMax = 0.0;
    ctx->fbWindowStarted = false;
    ctx->fbWindowCount = 0;
    ctx->fbRejectedWindow = 0;
    ctx->fbRejectedWorstPpm = 0.0;
    ctx->fbUnusableWindow = 0;
    ctx->floatPeakAbs = 0.0;
    ctx->floatClipped = 0;
    ctx->floatSamples = 0;
    ctx->floatClipWarned = 0;

    if (ctx->endpointFeedback > 0) {
        double fb = feedbackToFpmf(ctx, readFeedbackRaw(ctx->fd, ctx->endpointFeedback));
        // Same ±1% sanity window as handleFeedbackCompletion(): a misparsed
        // or bogus first reading must not size packets (it could otherwise
        // blow URBs past USB_AUDIO_URB_BUFFER_SIZE).
        if (fb > 0 && !(fb > nominalFpmf * 0.99 && fb < nominalFpmf * 1.01)) {
            LOGW("Start: initial feedback %.4f fpmf outside ±1%% of nominal %.4f — ignoring",
                 fb, nominalFpmf);
            fb = 0;
        }
        if (fb > 0) {
            ctx->calibratedFpmf = fb;
            LOGI("Start: initial feedback=%.4f fpmf (%.1f Hz), nominal=%.4f (%.1f Hz)",
                 fb, fb * 8000.0, nominalFpmf, nominalFpmf * 8000.0);
        } else {
            LOGW("Start: feedback not responding, using nominal %.4f fpmf", nominalFpmf);
        }

        // Start continuous feedback: submit a feedback URB that will be
        // automatically recycled in the reap loop during streaming.
        // The host controller schedules the feedback endpoint once per
        // microframe (~1 ms effective interval).
        if (!feedbackPollDisabled()) {
            submitFeedbackUrb(ctx);
        }
    }

    LOGI("Start: rate=%d ch=%d bits=%d ring=%d slots×%dpkt fpmf=%.4f feedback=%s",
         ctx->sampleRate, ctx->channelCount, ctx->bitDepth,
         USB_AUDIO_NUM_URBS, USB_AUDIO_PACKETS_PER_URB,
         ctx->calibratedFpmf,
         ctx->feedbackInFlight ? "continuous" : "one-shot");
    return JNI_TRUE;
}

JNIEXPORT void JNICALL
Java_com_decent_usbaudio_UsbAudioStream_nativeUsbAudioWrite(
        JNIEnv *env, jobject, jlong h, jfloatArray pcm) {
    auto *ctx = reinterpret_cast<UsbAudioContext *>(h);
    if (!ctx || !ctx->running.load()) return;

    jint totalSamples = env->GetArrayLength(pcm);
    if (totalSamples <= 0) return;
    if (totalSamples % ctx->channelCount != 0 || totalSamples > INT_MAX / ctx->bytesPerSample) {
        failWrite(ctx);
        return;
    }
    int totalFrames = totalSamples / ctx->channelCount;
    int totalBytes = totalSamples * ctx->bytesPerSample;

    // Resize transfer buffer if needed
    if (!ctx->transferBuffer || ctx->transferBufferCapacity < totalBytes) {
        free(ctx->transferBuffer);
        ctx->transferBuffer = (uint8_t *)malloc(totalBytes);
        ctx->transferBufferCapacity = ctx->transferBuffer ? totalBytes : 0;
        if (!ctx->transferBuffer) { LOGE("Write: OOM"); failWrite(ctx); return; }
    }

    struct timespec writeStart, writeEnd;
    clock_gettime(CLOCK_MONOTONIC, &writeStart);
    static thread_local long writeCallCount = 0;
    writeCallCount++;

    // Convert float PCM to target bit depth
    jfloat *f = env->GetFloatArrayElements(pcm, nullptr);
    if (!f) {
        // GetArrayElements can leave OutOfMemoryError pending. Surface this on
        // the renderer through the same write error as native allocation failure.
        if (env->ExceptionCheck()) env->ExceptionClear();
        failWrite(ctx);
        return;
    }
    switch (ctx->bitDepth) {
        case 16: convertFloatToInt16(ctx, f, ctx->transferBuffer, totalSamples); break;
        case 24: convertFloatToInt24(ctx, f, ctx->transferBuffer, totalSamples); break;
        case 32: convertFloatToInt32(ctx, f, ctx->transferBuffer, totalSamples); break;
        default: env->ReleaseFloatArrayElements(pcm, f, JNI_ABORT); failWrite(ctx); return;
    }
    env->ReleaseFloatArrayElements(pcm, f, JNI_ABORT);

    // ── Float-path level / clipping instrumentation ──────────────────
    // clampf() is the only lossy step in the float path, and hard-clipping a
    // decoded sample is a real, audible defect (harsh, metallic, compressed).
    // Count it and report the window peak; a non-zero clip count with a peak
    // above 0 dBFS is the fingerprint of it.
    ctx->floatSamples += totalSamples;
    if (ctx->floatClipped > 0 && ctx->floatClipped != ctx->floatClipWarned) {
        ctx->floatClipWarned = ctx->floatClipped;
        if (ctx->floatClipWarned <= 3 || ctx->floatClipWarned % 1000 == 0) {
            LOGW("Float path CLIPPING: %lld samples past full scale (peak %.2f)",
                 (long long)ctx->floatClipped, ctx->floatPeakAbs);
        }
    }
    if (ctx->floatSamples >= (int64_t)ctx->sampleRate * 10) {
        double peakDb = ctx->floatPeakAbs > 0.0 ? 20.0 * log10(ctx->floatPeakAbs) : -999.0;
        LOGI("Float path #%ld: peak=%.2f dBFS, clipped=%lld of %lld samples%s",
             writeCallCount, peakDb,
             (long long)ctx->floatClipped, (long long)ctx->floatSamples,
             ctx->floatClipped > 0 ? "  <-- INPUT EXCEEDS FULL SCALE" : "");
        ctx->floatPeakAbs = 0.0;
        ctx->floatClipped = 0;
        ctx->floatSamples = 0;
    }

    // Submit converted PCM to USB pipeline (shared with raw path)
    if (!submitPcmToUrbs(ctx, ctx->transferBuffer, totalBytes)) return;

    clock_gettime(CLOCK_MONOTONIC, &writeEnd);
    long writeUs = (writeEnd.tv_sec - writeStart.tv_sec) * 1000000L +
                   (writeEnd.tv_nsec - writeStart.tv_nsec) / 1000L;
    // Log genuine stalls only. In the steady state a write blocks for roughly
    // half the audio it submits — the URB ring is full by design and the call is
    // paced by the DAC — so the old ">10ms" threshold fired on every single
    // call: ~40 lines/s on the audio thread and into logd, drowning the useful
    // signal. 150ms is above anything this design produces and below the 200ms
    // reap timeout, so it marks real trouble. The once-a-second "Write:" line
    // below is the heartbeat.
    if (writeUs > 150000) {
        LOGW("nativeWrite #%ld: %d samples took %ldus (%.1fms) — long stall, inflight=%d",
             writeCallCount, totalSamples, writeUs, writeUs / 1000.0, ctx->urbsInFlight);
    }

    // Periodic logging (~once per second)
    if (ctx->framesWritten % ctx->sampleRate < (int64_t)totalFrames) {
        LOGI("Write: %lld frames (~%.0f sec) inflight=%d fpmf=%.4f (%.1f Hz)",
             (long long)ctx->framesWritten, (double)ctx->framesWritten/ctx->sampleRate,
             ctx->urbsInFlight, ctx->calibratedFpmf, ctx->calibratedFpmf * 8000.0);
    }
}

JNIEXPORT void JNICALL
Java_com_decent_usbaudio_UsbAudioStream_nativeUsbAudioStop(
        JNIEnv *, jobject, jlong h) {
    auto *ctx = reinterpret_cast<UsbAudioContext *>(h);
    if (!ctx) return;
    ctx->running.store(false);
    LOGI("Stop: %lld submitted frames", (long long)ctx->framesWritten.load());
}

JNIEXPORT void JNICALL
Java_com_decent_usbaudio_UsbAudioStream_nativeSetMute(
        JNIEnv *, jobject, jlong h, jboolean muted, jboolean dop) {
    using Mute = UsbAudioContext::Mute;
    auto *ctx = reinterpret_cast<UsbAudioContext *>(h);
    ctx->mute.store(!muted ? Mute::Off : dop ? Mute::Dop : Mute::Pcm);
}

JNIEXPORT void JNICALL
Java_com_decent_usbaudio_UsbAudioStream_nativeFlush(JNIEnv *, jobject, jlong h) {
    if (h) flushUsbAudio(reinterpret_cast<UsbAudioContext *>(h));
}

JNIEXPORT jint JNICALL
Java_com_decent_usbaudio_UsbAudioStream_nativeDrainUrbs(
        JNIEnv *, jobject, jlong h, jboolean discardPending) {
    auto *ctx = reinterpret_cast<UsbAudioContext *>(h);
    if (!ctx) return 0;
    ctx->running.store(false);
    return drainAllUrbs(ctx, discardPending == JNI_TRUE);
}

JNIEXPORT void JNICALL
Java_com_decent_usbaudio_UsbAudioStream_nativeUsbAudioDestroy(
        JNIEnv *, jobject, jlong h) {
    auto *ctx = reinterpret_cast<UsbAudioContext *>(h);
    if (!ctx) return;
    ctx->running.store(false);

    if (ctx->urbsInFlight > 0) {
        // Normal destroy path: discard pending URBs before freeing the ring.
        // The exit path already drained with discardPending=false and reset
        // urbsInFlight, so it does not reach this call; releaseUsbForIdle then
        // resets/closes the device and aborts anything still pending.
        drainAllUrbs(ctx, true);
    }

    freeRing(ctx);
    free(ctx->feedbackUrb);
    ctx->feedbackUrb = nullptr;
    free(ctx->transferBuffer);
    free(ctx->mergeBuffer);
    LOGI("Destroy: %lld frames total", (long long)ctx->framesWritten);
    delete ctx;
}

JNIEXPORT jboolean JNICALL
Java_com_decent_usbaudio_UsbAudioStream_nativeIsRunning(
        JNIEnv *, jobject, jlong h) {
    auto *ctx = reinterpret_cast<UsbAudioContext *>(h);
    if (!ctx) return JNI_FALSE;
    return ctx->running.load() ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jlong JNICALL
Java_com_decent_usbaudio_UsbAudioStream_nativeGetFramesWritten(
        JNIEnv *, jobject, jlong h) {
    auto *ctx = reinterpret_cast<UsbAudioContext *>(h);
    if (!ctx) return 0;
    return (jlong)ctx->framesWritten;
}

JNIEXPORT jint JNICALL
Java_com_decent_usbaudio_UsbAudioStream_nativeUsbReset(
        JNIEnv *, jclass, jint fd) {
    LOGI("USBDEVFS_RESET fd=%d", fd);
    int ret = ioctl(fd, USBDEVFS_RESET, 0);
    if (ret < 0) { LOGE("RESET FAILED errno=%d", errno); return ret; }
    LOGI("RESET OK, claiming interfaces...");
    struct usbdevfs_ioctl cmd = {}; cmd.ifno = 0; cmd.ioctl_code = USBDEVFS_DISCONNECT;
    ioctl(fd, USBDEVFS_IOCTL, &cmd);
    int i0 = 0; ioctl(fd, USBDEVFS_CLAIMINTERFACE, &i0);
    cmd.ifno = 1; ioctl(fd, USBDEVFS_IOCTL, &cmd);
    int i1 = 1; ioctl(fd, USBDEVFS_CLAIMINTERFACE, &i1);
    struct usbdevfs_setinterface si = {}; si.interface = 1; si.altsetting = 0;
    ioctl(fd, USBDEVFS_SETINTERFACE, &si);
    return 0;
}

JNIEXPORT jint JNICALL
Java_com_decent_usbaudio_UsbAudioStream_nativeUsbResetOnly(
        JNIEnv *, jclass, jint fd) {
    LOGI("USBDEVFS_RESET (release) fd=%d", fd);
    int ret = ioctl(fd, USBDEVFS_RESET, 0);
    if (ret < 0) { LOGE("RESET (release) FAILED errno=%d", errno); return ret; }
    LOGI("USBDEVFS_RESET OK — DAC re-enumerating, kernel rebinding system audio driver");
    return 0;
}

JNIEXPORT jint JNICALL
Java_com_decent_usbaudio_UsbAudioStream_nativeUsbConnect(
        JNIEnv *, jclass, jint fd, jint ifaceId) {
    struct usbdevfs_ioctl cmd = {};
    cmd.ifno = (unsigned int)ifaceId;
    cmd.ioctl_code = USBDEVFS_CONNECT;
    int ret = ioctl(fd, USBDEVFS_IOCTL, &cmd);
    if (ret < 0) {
        // Return the POSIX errno (positive) so the Kotlin caller can log the real
        // failure reason into its debug log instead of an unhelpful -1. EBUSY(16)
        // here has been observed to mean the interface is no longer claimed by us
        // (the caller already released it), so the connect has nothing to re-bind.
        LOGW("USBDEVFS_CONNECT iface=%d errno=%d (%s) — kernel may have no default driver or already rebound",
             ifaceId, errno, strerror(errno));
        return errno;
    }
    LOGI("USBDEVFS_CONNECT iface=%d OK — kernel driver re-bound", ifaceId);
    return 0;
}

} // extern "C" — pause for non-JNI functions used by native-audio-engine

// ── Integer padding (lossless, zero float) ──────────────────────────

// 16-bit → 32-bit: shift left 16
void padInt16ToInt32(const uint8_t *src, uint8_t *dst, int numSamples) {
    auto *out = reinterpret_cast<int32_t *>(dst);
    auto *in16 = reinterpret_cast<const int16_t *>(src);
    // Shift as unsigned: left-shifting a negative signed value is undefined
    // behaviour before C++20 (same bits either way, but no UB in the bit-perfect path).
    for (int i = 0; i < numSamples; i++) out[i] = (int32_t)((uint32_t)(int32_t)in16[i] << 16);
}

// int32 (24-bit sign-extended from libFLAC) → 32-bit: shift left 8
void shiftInt32From24(const uint8_t *src, uint8_t *dst, int numSamples) {
    auto *out = reinterpret_cast<int32_t *>(dst);
    auto *in32 = reinterpret_cast<const int32_t *>(src);
    for (int i = 0; i < numSamples; i++) out[i] = (int32_t)((uint32_t)in32[i] << 8);
}

// 24-bit packed (3 bytes/sample) → 32-bit: read 3 bytes, sign-extend, shift left 8
void padInt24ToInt32(const uint8_t *src, uint8_t *dst, int numSamples) {
    auto *out = reinterpret_cast<int32_t *>(dst);
    for (int i = 0; i < numSamples; i++) {
        int32_t s = src[i*3] | (src[i*3+1] << 8) | (src[i*3+2] << 16);
        if (s & 0x800000) s |= 0xFF000000;  // sign-extend from 24 to 32 bits
        out[i] = (int32_t)((uint32_t)s << 8);  // shift to fill 32-bit range (unsigned: no UB)
    }
}

// 16-bit → 24-bit packed: shift left 8 (lossless)
void padInt16ToInt24(const uint8_t *src, uint8_t *dst, int numSamples) {
    auto *in16 = reinterpret_cast<const int16_t *>(src);
    for (int i = 0; i < numSamples; i++) {
        uint32_t v = (uint32_t)(int32_t)in16[i] << 8;
        dst[i*3]   = (uint8_t)(v & 0xFF);
        dst[i*3+1] = (uint8_t)((v >> 8) & 0xFF);
        dst[i*3+2] = (uint8_t)((v >> 16) & 0xFF);
    }
}

static inline int32_t readPackedLE(const uint8_t *p, int bytes) {
    switch (bytes) {
        case 2: return (int16_t)(uint16_t)(p[0] | (p[1] << 8));
        case 3: {
            uint32_t s = (uint32_t)p[0] | ((uint32_t)p[1] << 8) | ((uint32_t)p[2] << 16);
            if (s & 0x800000u) s |= 0xFF000000u;
            return (int32_t)s;
        }
        default:
            return (int32_t)((uint32_t)p[0] | ((uint32_t)p[1] << 8) |
                             ((uint32_t)p[2] << 16) | ((uint32_t)p[3] << 24));
    }
}

static inline void writePackedLE(uint8_t *p, int bytes, int32_t v) {
    uint32_t u = (uint32_t)v;
    for (int b = 0; b < bytes; b++) p[b] = (uint8_t)((u >> (8 * b)) & 0xFF);
}

bool convertIntPcmDepth(const uint8_t *src, int inBits, uint8_t *dst, int outBits, int numSamples) {
    auto ok = [](int b) { return b == 16 || b == 24 || b == 32; };
    if (!ok(inBits) || !ok(outBits)) return false;
    const int inB = inBits / 8, outB = outBits / 8;
    for (int i = 0; i < numSamples; i++) {
        int64_t s = readPackedLE(src + (size_t)i * inB, inB);
        int64_t o;
        if (outBits >= inBits) {
            o = s * ((int64_t)1 << (outBits - inBits));       // exact
        } else {
            const int drop = inBits - outBits;
            o = (s + ((int64_t)1 << (drop - 1))) >> drop;      // round to nearest
            const int64_t maxV = ((int64_t)1 << (outBits - 1)) - 1;
            if (o > maxV) o = maxV;                           // saturate (min cannot overflow)
        }
        writePackedLE(dst + (size_t)i * outB, outB, (int32_t)o);
    }
    return true;
}

// ── Shared URB submission logic ─────────────────────────────────────

/**
 * Submit PCM data (already in the target bit depth) to the USB pipeline.
 * Used by both nativeUsbAudioWrite (float path) and nativeUsbAudioWriteRaw.
 */
static bool submitPackets(UsbAudioContext *ctx, const uint8_t *data, int bytes, bool final) {
    if (bytes % ctx->bytesPerFrame != 0) return failWrite(ctx);
    while (bytes > 0 && ctx->running.load()) {
        int packets[USB_AUDIO_PACKETS_PER_URB];
        int count = 0, used = 0;
        // Commit the fractional phase only when this layout is actually submitted.
        double phase = ctx->frameAccumulator;
        while (count < USB_AUDIO_PACKETS_PER_URB && used < bytes) {
            phase += ctx->calibratedFpmf;
            int frames = (int)phase;
            phase -= frames;
            int packet = frames * ctx->bytesPerFrame;
            if (packet > bytes - used) {
                if (!final) break;
                packet = bytes - used;
            }
            packets[count++] = packet;
            used += packet;
        }
        if (!final && count < USB_AUDIO_PACKETS_PER_URB) {
            if (bytes > (int)sizeof(ctx->residualBuffer)) return failWrite(ctx);
            memcpy(ctx->residualBuffer, data, bytes);
            ctx->residualBytes = bytes;
            return true;
        }
        if (used <= 0 || used > USB_AUDIO_URB_BUFFER_SIZE) return failWrite(ctx);
        if (ctx->urbsInFlight >= USB_AUDIO_NUM_URBS && reapOldestUrb(ctx, 200) != 0) {
            LOGE("USB audio completion failed or timed out");
            return failWrite(ctx);
        }
        // Both the native FLAC engine and the Media3 writer submit here.
        auto *out = ctx->ring[ctx->submitIdx].buffer;
        const auto mute = ctx->mute.load(std::memory_order_relaxed);
        if (mute == UsbAudioContext::Mute::Off) {
            memcpy(out, data, used);
        } else {
            writeUsbSilence(out, data, used, ctx->bytesPerSample, mute == UsbAudioContext::Mute::Dop);
        }
        if (submitRingUrb(ctx, packets, count, used) < 0) return failWrite(ctx);
        ctx->frameAccumulator = phase;
        bytes -= used;
        data += used;
    }
    return bytes == 0;
}

bool submitPcmToUrbs(UsbAudioContext *ctx, const uint8_t *data, int bytes) {
    if (!ctx->running.load()) return false;
    if (ctx->residualBytes) {
        if (bytes > INT_MAX - ctx->residualBytes) return failWrite(ctx);
        int need = ctx->residualBytes + bytes;
        if (need > ctx->mergeCapacity) {
            auto *buf = (uint8_t *)realloc(ctx->mergeBuffer, need);
            if (!buf) return failWrite(ctx);
            ctx->mergeBuffer = buf;
            ctx->mergeCapacity = need;
        }
        memcpy(ctx->mergeBuffer, ctx->residualBuffer, ctx->residualBytes);
        memcpy(ctx->mergeBuffer + ctx->residualBytes, data, bytes);
        data = ctx->mergeBuffer;
        bytes = need;
        ctx->residualBytes = 0;
    }
    return submitPackets(ctx, data, bytes, false);
}

bool finishUsbAudio(UsbAudioContext *ctx) {
    if (!ctx->running.load()) return false;
    if (!submitPackets(ctx, ctx->residualBuffer, ctx->residualBytes, true)) return false;
    ctx->residualBytes = 0;
    return waitForAudioRing(ctx);
}

bool flushUsbAudio(UsbAudioContext *ctx) {
    if (!waitForAudioRing(ctx)) return false;
    ctx->frameAccumulator = 0.0;
    ctx->residualBytes = 0;
    ctx->framesWritten.store(0);
    return true;
}

// ── Raw bytes write (no float, for libFLAC integer path) ────────────

extern "C" {  // resume JNI functions

JNIEXPORT void JNICALL
Java_com_decent_usbaudio_UsbAudioStream_nativeFinish(JNIEnv *, jobject, jlong h) {
    finishUsbAudio(reinterpret_cast<UsbAudioContext *>(h));
}

JNIEXPORT jboolean JNICALL
Java_com_decent_usbaudio_UsbAudioStream_nativeHasWriteError(JNIEnv *, jobject, jlong h) {
    return reinterpret_cast<UsbAudioContext *>(h)->writeFailed.load();
}

JNIEXPORT void JNICALL
Java_com_decent_usbaudio_UsbAudioStream_nativeUsbAudioWriteRaw(
        JNIEnv *env, jobject, jlong h, jbyteArray pcm, jint inputBitDepth) {
    auto *ctx = reinterpret_cast<UsbAudioContext *>(h);
    if (!ctx || !ctx->running.load()) return;

    jint inputBytes = env->GetArrayLength(pcm);
    if (inputBytes <= 0) return;

    int inputBps = inputBitDepth / 8;
    if (inputBps <= 0 || inputBytes % inputBps) { failWrite(ctx); return; }
    int totalSamples = inputBytes / inputBps;
    if (totalSamples % ctx->channelCount != 0 || totalSamples > INT_MAX / ctx->bytesPerSample) {
        failWrite(ctx);
        return;
    }
    int totalFrames = totalSamples / ctx->channelCount;
    int outputBytes = totalSamples * ctx->bytesPerSample;

    // Resize transfer buffer if needed
    if (!ctx->transferBuffer || ctx->transferBufferCapacity < outputBytes) {
        free(ctx->transferBuffer);
        ctx->transferBuffer = (uint8_t *)malloc(outputBytes);
        ctx->transferBufferCapacity = ctx->transferBuffer ? outputBytes : 0;
        if (!ctx->transferBuffer) { LOGE("WriteRaw: OOM"); failWrite(ctx); return; }
    }

    jbyte *rawData = env->GetByteArrayElements(pcm, nullptr);
    if (!rawData) {
        if (env->ExceptionCheck()) env->ExceptionClear();
        failWrite(ctx);
        return;
    }

    // Bit-depth matching: pad input to DAC's bit depth (lossless integer ops).
    // 32-bit input (C.ENCODING_PCM_32BIT) is full-scale int32 and is sent
    // as-is; there is no "24-bit in 32" input on this path (the old branch for
    // it sat after the equal-depth case and could never run).
    if (inputBitDepth == ctx->bitDepth) {
        // Same bit depth: straight copy
        memcpy(ctx->transferBuffer, rawData, (size_t)totalSamples * (size_t)inputBps);
    } else if (inputBitDepth == 16 && ctx->bitDepth == 32) {
        padInt16ToInt32((uint8_t *)rawData, ctx->transferBuffer, totalSamples);
    } else if (inputBitDepth == 24 && ctx->bitDepth == 32) {
        // 24-bit packed (3 bytes/sample) → 32-bit: sign-extend + shift left 8
        padInt24ToInt32((uint8_t *)rawData, ctx->transferBuffer, totalSamples);
    } else if (inputBitDepth == 16 && ctx->bitDepth == 24) {
        // DAC with a 3-byte subslot: 16-bit → 24-bit packed, lossless
        padInt16ToInt24((uint8_t *)rawData, ctx->transferBuffer, totalSamples);
    } else if (convertIntPcmDepth((uint8_t *)rawData, inputBitDepth,
                                  ctx->transferBuffer, ctx->bitDepth, totalSamples)) {
        // The remaining combinations used to be dropped as silence. Widening
        // (32-bit container ← anything is handled above; this is e.g. 16 → 24)
        // is exact; narrowing — a source deeper than the DAC's best format —
        // cannot be bit-perfect on this DAC and is rounded. Say so once per stream.
        if (inputBitDepth > ctx->bitDepth && ctx->framesWritten == 0) {
            LOGW("WriteRaw: %d-bit source on a %d-bit DAC format — rounded, NOT bit-perfect",
                 inputBitDepth, ctx->bitDepth);
        }
    } else {
        LOGE("WriteRaw: unsupported bit-depth conversion %d → %d", inputBitDepth, ctx->bitDepth);
        env->ReleaseByteArrayElements(pcm, rawData, JNI_ABORT);
        failWrite(ctx);
        return;
    }

    env->ReleaseByteArrayElements(pcm, rawData, JNI_ABORT);

    // Submit to USB pipeline
    if (!submitPcmToUrbs(ctx, ctx->transferBuffer, outputBytes)) return;
    if (ctx->framesWritten % ctx->sampleRate < (int64_t)totalFrames) {
        LOGI("WriteRaw: %lld frames (~%.0f sec) inflight=%d inputBits=%d fpmf=%.4f fb#%lld",
             (long long)ctx->framesWritten, (double)ctx->framesWritten/ctx->sampleRate,
             ctx->urbsInFlight, inputBitDepth, ctx->calibratedFpmf, (long long)g_feedbackCount.load());
    }
}

} // extern "C"
