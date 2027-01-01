// Host test: c++ -std=c++17 app/src/test/cpp/usb_audio_mute_test.cpp -o /tmp/usb_audio_mute_test
#include "../../../../third_party/decent-player/libs/decent-usb-audio-driver/src/main/jni/usb-audio-mute.h"
#include <cassert>
#include <vector>

int main() {
    for (int width : {2, 3, 4}) {
        std::vector<uint8_t> source(width * 4, 0x7f);
        for (int i = 0; i < 4; ++i) source[(i + 1) * width - 1] = i < 2 ? 0x05 : 0xfa;
        const auto original = source;
        auto result = source;
        writeUsbSilence(result.data(), source.data(), source.size(), width, false);
        for (auto b : result) assert(b == 0);
        if (width >= 3) {
            writeUsbSilence(result.data(), source.data(), source.size(), width, true);
            for (int i = 0; i < 4; ++i) {
                const int high = (i + 1) * width - 1;
                assert(result[high] == original[high]);
                assert(result[high - 1] == 0x69 && result[high - 2] == 0x69);
                if (width == 4) assert(result[high - 3] == 0);
            }
        }
        assert(source == original);
        source.back() = 0;
        writeUsbSilence(result.data(), source.data(), source.size(), width, true);
        for (auto b : result) assert(b == 0);
    }
}
