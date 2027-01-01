#pragma once

#include <cstdint>
#include <cstring>

// Write silence only into the outgoing slot, leaving queued source data intact.
// DoP carries the alternating marker in the high byte, including after 24->32
// widening. Keep the DAC locked by replacing just the DSD payload with idle.
inline void writeUsbSilence(uint8_t *out, const uint8_t *in, int bytes, int width, bool dop) {
    std::memset(out, 0, bytes);
    if (!dop || (width != 3 && width != 4) || bytes < 2 * width || bytes % (2 * width)) return;
    // The renderer can preconfigure DoP while the previous PCM track drains.
    // Require a complete valid stereo marker sequence before emitting DSD.
    uint8_t marker = in[width - 1];
    if (marker != 0x05 && marker != 0xfa) return;
    for (int high = width - 1; high < bytes; high += 2 * width) {
        if (in[high] != marker || in[high + width] != marker) return;
        marker ^= 0xff;
    }
    for (int high = width - 1; high < bytes; high += width) {
        out[high] = in[high];
        out[high - 1] = out[high - 2] = 0x69;
    }
}
