#include "endxr_tracking_hub.hpp"

#include <algorithm>
#include <cmath>
#include <limits>

namespace endxr {
namespace {

bool fresh(
    TrackingClock::time_point now,
    TrackingClock::time_point updatedAt,
    std::chrono::milliseconds timeout
) {
    return timeout.count() >= 0 &&
        updatedAt.time_since_epoch().count() != 0 &&
        now >= updatedAt && now - updatedAt <= timeout;
}

float finiteClamp(float value, float minimum, float maximum) {
    if (!std::isfinite(value)) return 0.0f;
    return std::clamp(value, minimum, maximum);
}


} // namespace

void TrackingHub::advance(std::uint64_t& value) {
    if (value != std::numeric_limits<std::uint64_t>::max()) ++value;
}

bool TrackingHub::publishController(
    std::size_t hand, bool active, float trigger, float grip,
    float stickX, float stickY, std::uint32_t buttons, TrackingClock::time_point now
) {
    if (hand >= hands_.size()) return false;
    std::lock_guard<std::mutex> lock(mutex_);
    auto& state = hands_[hand];
    state.controller.active = active;
    state.controller.trigger = active ? finiteClamp(trigger, 0.0f, 1.0f) : 0.0f;
    state.controller.grip = active ? finiteClamp(grip, 0.0f, 1.0f) : 0.0f;
    state.controller.stick_x = active ? finiteClamp(stickX, -1.0f, 1.0f) : 0.0f;
    state.controller.stick_y = active ? finiteClamp(stickY, -1.0f, 1.0f) : 0.0f;
    state.controller.buttons = active ? buttons : 0;
    advance(state.sequence);
    advance(state.controller_sequence);
    state.controller.sequence = state.controller_sequence;
    state.controller.updated_at = now;
    return true;
}

void TrackingHub::clearController(std::size_t hand, TrackingClock::time_point now) {
    if (hand >= hands_.size()) return;
    std::lock_guard<std::mutex> lock(mutex_);
    auto& state = hands_[hand];
    state.controller = ControllerSnapshot{};
    advance(state.sequence);
    advance(state.controller_sequence);
    state.controller.sequence = state.controller_sequence;
    state.controller.updated_at = now;
}

void TrackingHub::clearControllers(TrackingClock::time_point now) {
    std::lock_guard<std::mutex> lock(mutex_);
    for (auto& state : hands_) {
        state.controller = ControllerSnapshot{};
        advance(state.sequence);
        advance(state.controller_sequence);
        state.controller.sequence = state.controller_sequence;
        state.controller.updated_at = now;
    }
}

bool TrackingHub::publishHandPose(
    std::size_t hand, bool active, const std::array<float, 7>& pose,
    TrackingClock::time_point now, std::int64_t publishedAtBootNs
) {
    if (hand >= hands_.size()) return false;
    std::lock_guard<std::mutex> lock(mutex_);
    return publishPoseLocked(hands_[hand], active, pose, now, publishedAtBootNs);
}

bool TrackingHub::publishPoseLocked(
    HandState& state, bool active, const std::array<float, 7>& pose,
    TrackingClock::time_point now, std::int64_t publishedAtBootNs
) {
    state.pose_updated_at = now;
    state.published_at_boot_ns = 0;
    advance(state.sequence);
    advance(state.pose_sequence);
    if (!active) {
        state.pose_active = false;
        state.published_at_boot_ns = 0;
        state.palm_position = {0.0f, 0.0f, 0.0f};
        state.palm_orientation = {0.0f, 0.0f, 0.0f, 1.0f};
        state.joints_active = false;
        state.joints.fill(0.0f);
        state.joints_updated_at = now;
        advance(state.sequence);
        advance(state.joints_sequence);
        return true;
    }

    for (float value : pose) {
        if (!std::isfinite(value)) {
            state.pose_active = false;
            state.palm_position = {0.0f, 0.0f, 0.0f};
            state.palm_orientation = {0.0f, 0.0f, 0.0f, 1.0f};
            state.joints_active = false;
            state.joints.fill(0.0f);
            state.joints_updated_at = now;
            advance(state.sequence);
            advance(state.joints_sequence);
            return false;
        }
    }

    const float x = pose[0], y = pose[1], z = pose[2];
    const double magnitude = std::sqrt(
        static_cast<double>(pose[3]) * pose[3] +
        static_cast<double>(pose[4]) * pose[4] +
        static_cast<double>(pose[5]) * pose[5] +
        static_cast<double>(pose[6]) * pose[6]
    );
    const bool valid = std::isfinite(magnitude) && magnitude >= 0.5 && magnitude <= 1.5 &&
        std::abs(x) <= 8.0f && std::abs(y) <= 6.0f &&
        z <= -0.25f && z >= -6.0f;
    if (!valid) {
        state.pose_active = false;
        state.published_at_boot_ns = 0;
        state.palm_position = {0.0f, 0.0f, 0.0f};
        state.palm_orientation = {0.0f, 0.0f, 0.0f, 1.0f};
        state.joints_active = false;
        state.joints.fill(0.0f);
        state.joints_updated_at = now;
        advance(state.sequence);
        advance(state.joints_sequence);
        return false;
    }

    // Joints are spatially coupled to this palm sample. Do not combine a new
    // pose with the previous poll's joint buffer, even while that buffer is
    // technically inside its time window.
    state.joints_active = false;
    state.joints.fill(0.0f);
    state.joints_updated_at = now;
    advance(state.sequence);
    advance(state.joints_sequence);
    state.pose_active = true;
    state.published_at_boot_ns = publishedAtBootNs;
    state.palm_position = {x, y, z};
    state.palm_orientation = {
        static_cast<float>(pose[3] / magnitude),
        static_cast<float>(pose[4] / magnitude),
        static_cast<float>(pose[5] / magnitude),
        static_cast<float>(pose[6] / magnitude)
    };
    return true;
}

bool TrackingHub::publishHandJoints(
    std::size_t hand, bool active, const float* values, std::size_t floatCount,
    TrackingClock::time_point now
) {
    if (hand >= hands_.size()) return false;
    std::lock_guard<std::mutex> lock(mutex_);
    return publishJointsLocked(hands_[hand], active, values, floatCount, now);
}

bool TrackingHub::publishJointsLocked(
    HandState& state, bool active, const float* values, std::size_t floatCount,
    TrackingClock::time_point now
) {
    state.joints_updated_at = now;
    advance(state.sequence);
    advance(state.joints_sequence);
    state.joints_active = false;
    state.joints.fill(0.0f);
    if (!active) return true;
    if (!state.pose_active ||
        !fresh(now, state.pose_updated_at, kTrackingStaleTimeout) ||
        values == nullptr || floatCount != kTrackingJointFloatCount) {
        return false;
    }

    std::array<float, kTrackingJointFloatCount> sanitized{};
    for (std::size_t joint = 0; joint < kTrackingJointCount; ++joint) {
        const std::size_t offset = joint * 8;
        for (std::size_t component = 0; component < 8; ++component) {
            if (!std::isfinite(values[offset + component])) return false;
        }
        if (std::abs(values[offset]) > 0.24f ||
            std::abs(values[offset + 1]) > 0.24f ||
            std::abs(values[offset + 2]) > 0.24f ||
            values[offset + 3] < 0.001f || values[offset + 3] > 0.04f) {
            return false;
        }

        const double magnitude = std::sqrt(
            static_cast<double>(values[offset + 4]) * values[offset + 4] +
            static_cast<double>(values[offset + 5]) * values[offset + 5] +
            static_cast<double>(values[offset + 6]) * values[offset + 6] +
            static_cast<double>(values[offset + 7]) * values[offset + 7]
        );
        if (!std::isfinite(magnitude) || magnitude < 0.5 || magnitude > 1.5) return false;
        for (std::size_t component = 0; component < 4; ++component) {
            sanitized[offset + component] = values[offset + component];
            sanitized[offset + 4 + component] = static_cast<float>(
                values[offset + 4 + component] / magnitude
            );
        }
    }

    state.joints = sanitized;
    state.joints_active = true;
    return true;
}

bool TrackingHub::publishExternalHandSample(
    std::size_t hand, bool poseActive, const std::array<float, 7>& pose,
    bool jointsActive, const float* joints, std::size_t jointFloatCount,
    TrackingClock::time_point now, std::int64_t publishedAtBootNs
) {
    if (hand >= hands_.size()) return false;
    std::lock_guard<std::mutex> lock(mutex_);
    auto& state = hands_[hand];
    if (poseActive && state.pose_active && publishedAtBootNs > 0 &&
        state.published_at_boot_ns == publishedAtBootNs &&
        state.joints_active == jointsActive) return true;
    if (!publishPoseLocked(state, poseActive, pose, now, publishedAtBootNs)) return false;
    return !poseActive || !jointsActive ||
        publishJointsLocked(state, true, joints, jointFloatCount, now);
}

void TrackingHub::clearHandPoses(TrackingClock::time_point now) {
    std::lock_guard<std::mutex> lock(mutex_);
    for (auto& state : hands_) {
        state.pose_active = false;
        state.published_at_boot_ns = 0;
        state.palm_position = {0.0f, 0.0f, 0.0f};
        state.palm_orientation = {0.0f, 0.0f, 0.0f, 1.0f};
        state.joints_active = false;
        state.joints.fill(0.0f);
        state.pose_updated_at = now;
        state.joints_updated_at = now;
        advance(state.sequence);
        advance(state.pose_sequence);
        advance(state.joints_sequence);
    }
}

TrackingSnapshot TrackingHub::readSnapshot(
    std::size_t hand, TrackingClock::time_point now, std::chrono::milliseconds timeout
) const {
    TrackingSnapshot snapshot{};
    if (hand >= hands_.size()) return snapshot;
    std::lock_guard<std::mutex> lock(mutex_);
    const auto& input = hands_[hand];
    snapshot.sequence = input.sequence;

    if (input.controller.active && fresh(now, input.controller.updated_at, timeout)) {
        snapshot.controller = input.controller;
    }

    auto& tracking = snapshot.hand;
    tracking.sequence = input.sequence;
    tracking.pose_sequence = input.pose_sequence;
    tracking.joints_sequence = input.joints_sequence;
    tracking.pose_updated_at = input.pose_updated_at;
    tracking.joints_updated_at = input.joints_updated_at;
    tracking.pose_fresh = input.pose_active && fresh(now, input.pose_updated_at, timeout);
    tracking.joints_fresh = input.joints_active && fresh(now, input.joints_updated_at, timeout);
    tracking.active = tracking.pose_fresh && tracking.joints_fresh;
    if (tracking.pose_fresh) {
        tracking.published_at_boot_ns = input.published_at_boot_ns;
        tracking.palm_position = input.palm_position;
        tracking.palm_orientation = input.palm_orientation;
    }
    if (tracking.pose_fresh && tracking.joints_fresh) tracking.joints = input.joints;
    return snapshot;
}

ControllerSnapshot TrackingHub::readController(
    std::size_t hand, TrackingClock::time_point now, std::chrono::milliseconds timeout
) const {
    return readSnapshot(hand, now, timeout).controller;
}

HandTrackingSnapshot TrackingHub::readHandTracking(
    std::size_t hand, TrackingClock::time_point now, std::chrono::milliseconds timeout
) const {
    return readSnapshot(hand, now, timeout).hand;
}

TrackingHub& trackingHub() {
    static TrackingHub hub;
    return hub;
}

} // namespace endxr
