#pragma once

#include <array>
#include <chrono>
#include <cstddef>
#include <cstdint>
#include <mutex>

namespace endxr {

using TrackingClock = std::chrono::steady_clock;
inline constexpr std::size_t kTrackingHandCount = 2;
inline constexpr std::size_t kTrackingJointCount = 26;
inline constexpr std::size_t kTrackingJointFloatCount = kTrackingJointCount * 8;
inline constexpr std::chrono::milliseconds kTrackingStaleTimeout{300};

struct ControllerSnapshot {
    bool active = false;
    float trigger = 0.0f;
    float grip = 0.0f;
    float stick_x = 0.0f;
    float stick_y = 0.0f;
    std::uint32_t buttons = 0;
    std::uint64_t sequence = 0;
    TrackingClock::time_point updated_at{};
};

struct HandTrackingSnapshot {
    bool active = false;
    bool pose_fresh = false;
    bool joints_fresh = false;
    std::array<float, 3> palm_position{{0.0f, 0.0f, 0.0f}};
    std::array<float, 4> palm_orientation{{0.0f, 0.0f, 0.0f, 1.0f}};
    std::array<float, kTrackingJointFloatCount> joints{};
    std::uint64_t sequence = 0;
    std::uint64_t pose_sequence = 0;
    std::uint64_t pose_continuity = 0;
    std::int64_t published_at_boot_ns = 0;
    std::int64_t analyzer_ingress_at_boot_ns = 0;
    std::uint64_t joints_sequence = 0;
    TrackingClock::time_point pose_updated_at{};
    TrackingClock::time_point joints_updated_at{};
};

struct TrackingSnapshot {
    std::uint64_t sequence = 0;
    ControllerSnapshot controller{};
    HandTrackingSnapshot hand{};
};

/**
 * Thread-safe, platform-independent source of truth for left/right XR input.
 *
 * Controller, palm-pose and joint channels have independent timestamps. A fresh
 * update to one channel can never extend the lifetime of stale data in another.
 * The hub deliberately knows nothing about Android, JNI, Binder or OpenXR types.
 */
class TrackingHub final {
public:
    bool publishController(
        std::size_t hand, bool active, float trigger, float grip,
        float stickX, float stickY, std::uint32_t buttons,
        TrackingClock::time_point now = TrackingClock::now()
    );
    void clearController(
        std::size_t hand, TrackingClock::time_point now = TrackingClock::now()
    );
    void clearControllers(TrackingClock::time_point now = TrackingClock::now());

    bool publishHandPose(
        std::size_t hand, bool active, const std::array<float, 7>& pose,
        TrackingClock::time_point now = TrackingClock::now(), std::int64_t publishedAtBootNs = 0
    );
    bool publishHandJoints(
        std::size_t hand, bool active, const float* values, std::size_t floatCount,
        TrackingClock::time_point now = TrackingClock::now()
    );
    // External snapshots already pair the palm and joints on the provider side.
    // Publish them as a unit without giving repeat reads a new lifetime.
    bool publishExternalHandSample(
        std::size_t hand, bool poseActive, const std::array<float, 7>& pose,
        bool jointsActive, const float* joints, std::size_t jointFloatCount,
        TrackingClock::time_point now, std::int64_t publishedAtBootNs,
        std::int64_t analyzerIngressAtBootNs = 0
    );
    void clearHandPoses(TrackingClock::time_point now = TrackingClock::now());
    bool isPoseContinuous(
        std::size_t hand, std::uint64_t continuity,
        TrackingClock::time_point now = TrackingClock::now()
    ) const;

    ControllerSnapshot readController(
        std::size_t hand, TrackingClock::time_point now = TrackingClock::now(),
        std::chrono::milliseconds timeout = kTrackingStaleTimeout
    ) const;
    HandTrackingSnapshot readHandTracking(
        std::size_t hand, TrackingClock::time_point now = TrackingClock::now(),
        std::chrono::milliseconds timeout = kTrackingStaleTimeout
    ) const;
    TrackingSnapshot readSnapshot(
        std::size_t hand, TrackingClock::time_point now = TrackingClock::now(),
        std::chrono::milliseconds timeout = kTrackingStaleTimeout
    ) const;

private:
    struct HandState {
        ControllerSnapshot controller{};
        bool pose_active = false;
        std::int64_t published_at_boot_ns = 0;
        std::int64_t analyzer_ingress_at_boot_ns = 0;
        std::array<float, 3> palm_position{{0.0f, 0.0f, 0.0f}};
        std::array<float, 4> palm_orientation{{0.0f, 0.0f, 0.0f, 1.0f}};
        bool joints_active = false;
        std::array<float, kTrackingJointFloatCount> joints{};
        std::uint64_t sequence = 0;
        std::uint64_t controller_sequence = 0;
        std::uint64_t pose_sequence = 0;
        std::uint64_t pose_continuity = 0;
        std::uint64_t joints_sequence = 0;
        TrackingClock::time_point pose_updated_at{};
        TrackingClock::time_point joints_updated_at{};
    };

    static bool publishPoseLocked(
        HandState& state, bool active, const std::array<float, 7>& pose,
        TrackingClock::time_point now, std::int64_t publishedAtBootNs,
        std::int64_t analyzerIngressAtBootNs = 0
    );
    static bool publishJointsLocked(
        HandState& state, bool active, const float* values, std::size_t floatCount,
        TrackingClock::time_point now
    );
    static void advance(std::uint64_t& value);
    mutable std::mutex mutex_;
    std::array<HandState, kTrackingHandCount> hands_{};
};

TrackingHub& trackingHub();

} // namespace endxr
