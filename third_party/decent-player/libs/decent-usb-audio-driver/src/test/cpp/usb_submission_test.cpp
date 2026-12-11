// Linux host test: link usb-audio-output.cpp with -Wl,--wrap=ioctl and host
// JNI headers. Android logging and system property reads can be stubbed.
#include "usb-audio-output.h"
#include <cassert>
#include <cerrno>
#include <cstdarg>
#include <cstdlib>
#include <deque>
#include <sys/ioctl.h>
#include <thread>
#include <vector>

static std::deque<usbdevfs_urb *> completions;
static std::vector<uint8_t> audio;
static std::vector<unsigned> packets;
static int submissions, rejectAt;

extern "C" int __wrap_ioctl(int, unsigned long request, ...) {
    va_list args;
    va_start(args, request);
    if (request == USBDEVFS_SUBMITURB) {
        auto *urb = va_arg(args, usbdevfs_urb *);
        va_end(args);
        if (++submissions == rejectAt) { errno = EIO; return -1; }
        auto *data = static_cast<uint8_t *>(urb->buffer);
        audio.insert(audio.end(), data, data + urb->buffer_length);
        for (int i = 0; i < urb->number_of_packets; ++i)
            packets.push_back(urb->iso_frame_desc[i].length);
        completions.push_back(urb);
        return 0;
    }
    assert(request == USBDEVFS_REAPURBNDELAY && !completions.empty());
    *va_arg(args, usbdevfs_urb **) = completions.front();
    va_end(args);
    completions.pop_front();
    return 0;
}

struct Stream {
    UsbAudioContext ctx{};
    Stream() {
        submissions = rejectAt = 0;
        audio.clear();
        packets.clear();
        completions.clear();
        ctx.running.store(true);
        ctx.framesWritten.store(0);
        ctx.writeFailed.store(false);
        ctx.bytesPerFrame = 4;
        ctx.calibratedFpmf = 44100.0 / 8000;
        for (auto &slot : ctx.ring) {
            slot.urb = static_cast<usbdevfs_urb *>(calloc(1, sizeof(usbdevfs_urb) +
                USB_AUDIO_PACKETS_PER_URB * sizeof(usbdevfs_iso_packet_desc)));
            slot.buffer = static_cast<uint8_t *>(malloc(USB_AUDIO_URB_BUFFER_SIZE));
        }
    }
    ~Stream() {
        for (auto &slot : ctx.ring) { free(slot.urb); free(slot.buffer); }
        free(ctx.mergeBuffer);
    }
};

int main() {
    std::vector<uint8_t> pcm(4441 * 4);
    for (size_t i = 0; i < pcm.size(); ++i) pcm[i] = static_cast<uint8_t>(i);
    Stream whole;
    assert(submitPcmToUrbs(&whole.ctx, pcm.data(), pcm.size()));
    assert(whole.ctx.residualBytes > 0);
    assert(whole.ctx.framesWritten.load() * 4 + whole.ctx.residualBytes == (int)pcm.size());
    assert(finishUsbAudio(&whole.ctx) && completions.empty() && audio == pcm);
    const auto expectedPackets = packets;

    Stream fragmented;
    std::atomic<bool> done{false};
    std::thread clock([&] {
        int64_t previous = 0;
        do {
            int64_t current = fragmented.ctx.framesWritten.load();
            assert(current >= previous && current <= 4441);
            previous = current;
        } while (!done.load());
    });
    for (size_t i = 0; i < pcm.size(); i += 4)
        assert(submitPcmToUrbs(&fragmented.ctx, pcm.data() + i, 4));
    assert(finishUsbAudio(&fragmented.ctx));
    done.store(true);
    clock.join();
    assert(audio == pcm && packets == expectedPackets && completions.empty());
    assert(fragmented.ctx.framesWritten.load() == 4441);

    Stream seek;
    assert(submitPcmToUrbs(&seek.ctx, pcm.data(), 60 * 4));
    assert(seek.ctx.residualBytes > 0 && !completions.empty());
    assert(flushUsbAudio(&seek.ctx));
    assert(seek.ctx.framesWritten.load() == 0 && completions.empty());
    audio.clear();
    assert(submitPcmToUrbs(&seek.ctx, pcm.data() + 60 * 4, 4));
    assert(finishUsbAudio(&seek.ctx));
    assert(audio == std::vector<uint8_t>(pcm.begin() + 240, pcm.begin() + 244));

    Stream failed;
    rejectAt = 2;
    assert(!submitPcmToUrbs(&failed.ctx, pcm.data(), pcm.size()));
    assert(failed.ctx.writeFailed.load() && !failed.ctx.running.load());
    assert(failed.ctx.framesWritten.load() == 44 && audio.size() == 44 * 4);

    Stream tail;
    assert(submitPcmToUrbs(&tail.ctx, pcm.data(), 4) && tail.ctx.framesWritten.load() == 0);
    rejectAt = 1;
    assert(!finishUsbAudio(&tail.ctx) && tail.ctx.framesWritten.load() == 0);
}
