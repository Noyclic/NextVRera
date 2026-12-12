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
    std::int64_t pipelineLatencyMs = 0;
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
    unsigned oneHandUpdates = 0;
    unsigned twoHandUpdates = 0;
    std::int64_t oneHandMaxGapMs = 0;
    std::int64_t twoHandMaxGapMs = 0;
    unsigned timedPipelineUpdates = 0;
    std::int64_t maxPipelineMs = 0;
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
            lastSampleHandCount_ = 0;
            return;
        }
        if (sample.stale) {
            ++window_.stalePolls;
            lastSampleHandCount_ = 0;
            return;
        }
        const unsigned handMask = sample.handMask & 3u;
        if (handMask == 0) {
            ++window_.noHandPolls;
            lastSampleHandCount_ = 0;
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
            const unsigned handCount = handMask == 3u ? 2u : 1u;
            ++(handCount == 2 ? window_.twoHandUpdates : window_.oneHandUpdates);
            if (lastSampleNs_ > 0 && lastSampleHandCount_ == handCount) {
                accumulateMaxMs(handCount == 2 ? window_.twoHandMaxGapMs : window_.oneHandMaxGapMs,
                    published - lastSampleNs_);
            }
            lastSampleHandCount_ = handCount;
            if (sample.pipelineLatencyMs > 0) {
                ++window_.timedPipelineUpdates;
                window_.maxPipelineMs = std::max(window_.maxPipelineMs, sample.pipelineLatencyMs);
            }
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
    unsigned lastSampleHandCount_ = 0;
    std::array<std::int64_t, 2> lastHandSampleNs_{};
};
// A shared elapsed-realtime boundary for the IPC and in-game pose windows.
struct CadenceWindowBoundary {
    std::int64_t durationMs = 0;
    std::int64_t endBootMs = 0;
    bool partial = false;
};

class CadenceWindowClock {
public:
    explicit CadenceWindowClock(std::int64_t startBootNs) : startBootNs_(startBootNs) {}

    CadenceWindowBoundary closeIfDue(std::int64_t nowBootNs, bool stopping) {
        constexpr std::int64_t kNsPerMs = 1000000;
        constexpr std::int64_t kTargetNs = 1000 * kNsPerMs;
        if (nowBootNs <= 0 || nowBootNs < startBootNs_) return {};
        if (startBootNs_ <= 0) {
            startBootNs_ = nowBootNs;
            return {};
        }
        const auto elapsed = nowBootNs - startBootNs_;
        if (elapsed < kNsPerMs || (!stopping && elapsed < kTargetNs)) return {};
        startBootNs_ = nowBootNs;
        return {elapsed / kNsPerMs, nowBootNs / kNsPerMs, stopping && elapsed < kTargetNs};
    }

private:
    std::int64_t startBootNs_ = 0;
};

// These are requested/returned action-space poses, independent of producer and IPC counters.
struct PoseReadWindow {
    unsigned reads = 0, invalid = 0, newPoses = 0, repeated = 0, untimed = 0;
    unsigned grip = 0, aim = 0, outOfOrder = 0, ingressTimed = 0;
    std::int64_t ageSumMs = 0, maxAgeMs = -1;
    std::int64_t ingressSumMs = 0, maxIngressMs = -1, ingressToPublishSumMs = 0;
    unsigned timed() const { return newPoses + repeated; }
    std::int64_t meanAgeMs() const { return timed() == 0 ? -1 : ageSumMs / timed(); }
    std::int64_t meanIngressMs() const {
        return ingressTimed == 0 ? -1 : ingressSumMs / ingressTimed;
    }
    std::int64_t meanBeforePublicationMs() const {
        return ingressTimed == 0 ? -1 : ingressToPublishSumMs / ingressTimed;
    }
};

class PoseReadCadence {
public:
    void observe(std::size_t hand, bool valid, bool grip, bool aim,
                 std::int64_t publishedNs, std::int64_t nowNs, std::int64_t ingressNs = 0) {
        if (hand >= windows_.size()) return;
        auto& window = windows_[hand];
        ++window.reads;
        if (!valid) {
            ++window.invalid;
            return;
        }
        if (grip) ++window.grip;
        if (aim) ++window.aim;
        if (publishedNs <= 0 || publishedNs > nowNs) {
            ++window.untimed;
            return;
        }
        if (publishedNs < latestPublishedNs_[hand]) {
            ++window.outOfOrder;
            return;
        }
        if (publishedNs > latestPublishedNs_[hand]) {
            ++window.newPoses;
            latestPublishedNs_[hand] = publishedNs;
        } else {
            ++window.repeated;
        }
        const auto ageMs = (nowNs - publishedNs) / 1000000;
        window.ageSumMs += ageMs;
        window.maxAgeMs = std::max(window.maxAgeMs, ageMs);
        if (ingressNs > 0 && ingressNs <= publishedNs) {
            const auto ingressMs = (nowNs - ingressNs) / 1000000;
            ++window.ingressTimed;
            window.ingressSumMs += ingressMs;
            window.ingressToPublishSumMs += (publishedNs - ingressNs) / 1000000;
            window.maxIngressMs = std::max(window.maxIngressMs, ingressMs);
        }
    }

    std::array<PoseReadWindow, 2> takeWindow() {
        const auto result = windows_;
        windows_ = {};
        return result;
    }

private:
    std::array<PoseReadWindow, 2> windows_{};
    std::array<std::int64_t, 2> latestPublishedNs_{};
};
} // namespace endxr
