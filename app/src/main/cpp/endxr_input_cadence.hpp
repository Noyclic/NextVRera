#pragma once

#include <algorithm>
#include <array>
#include <cstdint>

namespace endxr {
// Timing metadata only. No positions, rotations, or gesture values leave input.
struct InputPollSample {
    bool read = false;
    bool stale = false;
    unsigned handMask = 0;
    std::int64_t publishedAtNs = 0; // Android elapsed realtime; zero means unavailable.
};

struct InputCadenceWindow {
    unsigned polls = 0;
    unsigned readFailures = 0;
    unsigned stalePolls = 0;
    unsigned noHandPolls = 0;
    unsigned unknownAgePolls = 0;
    unsigned leftPolls = 0;
    unsigned rightPolls = 0;
    unsigned leftUpdates = 0;
    unsigned rightUpdates = 0;
    std::int64_t maxAgeMs = 0;
    std::int64_t maxSampleGapMs = 0;
    std::int64_t maxPollGapMs = 0;
};

class InputCadence {
public:
    void observe(InputPollSample sample, std::int64_t nowNs) {
        ++window_.polls;
        if (nowNs > lastPollNs_) {
            if (lastPollNs_ > 0) {
                accumulateMaxMs(window_.maxPollGapMs, nowNs - lastPollNs_);
            }
            lastPollNs_ = nowNs;
        }
        if (!sample.read) {
            ++window_.readFailures;
            return;
        }
        if (sample.stale) {
            ++window_.stalePolls;
            return;
        }
        const unsigned handMask = sample.handMask & 3u;
        if (handMask == 0) {
            ++window_.noHandPolls;
            return;
        }
        if (handMask & 1u) ++window_.leftPolls;
        if (handMask & 2u) ++window_.rightPolls;
        const auto published = sample.publishedAtNs;
        if (published <= 0 || published > nowNs) {
            ++window_.unknownAgePolls;
            return;
        }
        accumulateMaxMs(window_.maxAgeMs, nowNs - published);
        if (published > lastSampleNs_) {
            if (lastSampleNs_ > 0) {
                accumulateMaxMs(window_.maxSampleGapMs, published - lastSampleNs_);
            }
            lastSampleNs_ = published;
        }
        for (unsigned hand = 0; hand < lastHandSampleNs_.size(); ++hand) {
            if ((handMask & (1u << hand)) && published > lastHandSampleNs_[hand]) {
                lastHandSampleNs_[hand] = published;
                ++(hand == 0 ? window_.leftUpdates : window_.rightUpdates);
            }
        }
    }

    InputCadenceWindow takeWindow() {
        const auto result = window_;
        window_ = {};
        return result;
    }

private:
    static void accumulateMaxMs(std::int64_t& current, std::int64_t elapsedNs) {
        current = std::max(current, elapsedNs / 1000000);
    }

    InputCadenceWindow window_{};
    std::int64_t lastPollNs_ = 0;
    std::int64_t lastSampleNs_ = 0;
    std::array<std::int64_t, 2> lastHandSampleNs_{};
};
} // namespace endxr
