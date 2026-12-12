#include "endxr_tracking_hub.hpp"

#include <array>
#include <cmath>
#include <cstdlib>
#include <iostream>
#include <limits>
#include <thread>

namespace {
void expect(bool condition, const char* message) {
    if (!condition) {
        std::cerr << "FAILED: " << message << '\n';
        std::exit(1);
    }
}

using Clock = endxr::TrackingClock;
using namespace std::chrono_literals;

std::array<float, endxr::kTrackingJointFloatCount> validJoints() {
    std::array<float, endxr::kTrackingJointFloatCount> values{};
    for (std::size_t joint = 0; joint < endxr::kTrackingJointCount; ++joint) {
        const std::size_t offset = joint * 8;
        values[offset] = 0.01f;
        values[offset + 1] = -0.02f;
        values[offset + 2] = 0.03f;
        values[offset + 3] = 0.012f;
        values[offset + 7] = 1.0f;
    }
    return values;
}

std::array<float, 7> validPose() {
    return {0.1f, 0.2f, -1.0f, 0.0f, 0.0f, 0.0f, 1.2f};
}

void testControllerSanitizationAndPerHandFreshness() {
    endxr::TrackingHub hub;
    const auto now = Clock::time_point{} + 10s;
    expect(hub.publishController(
        0, true, 1.4f, -0.5f, std::numeric_limits<float>::infinity(), -0.25f, 7, now
    ), "publish left controller sample");
    const auto left = hub.readController(0, now + 100ms);
    expect(left.active, "left controller sample is active");
    expect(left.trigger == 1.0f && left.grip == 0.0f, "trigger and grip are clamped");
    expect(left.stick_x == 0.0f && left.stick_y == -0.25f,
           "non-finite stick input is neutral and finite stick input is retained");
    expect(left.buttons == 7, "button mask is retained");
    expect(!hub.readController(1, now + 100ms).active, "right hand remains independent");
    expect(!hub.readController(0, now + 301ms).active, "controller input expires after 300 ms");
    expect(!hub.publishController(2, true, 0, 0, 0, 0, 0, now),
           "reject an out-of-range hand index");
}

void testHandPoseAndJointNormalization() {
    endxr::TrackingHub hub;
    const auto now = Clock::time_point{} + 20s;
    const auto pose = validPose();
    auto joints = validJoints();
    expect(hub.publishHandPose(0, true, pose, now), "publish a valid palm pose");
    expect(hub.publishHandJoints(0, true, joints.data(), joints.size(), now + 5ms),
           "publish a valid 26-joint sample");
    const auto sample = hub.readHandTracking(0, now + 100ms);
    expect(sample.active && sample.pose_fresh && sample.joints_fresh,
           "fresh pose and joint channels form an active hand sample");
    expect(std::abs(sample.palm_orientation[3] - 1.0f) < 0.0001f,
           "palm quaternion is normalized");
    expect(std::abs(sample.joints[7] - 1.0f) < 0.0001f,
           "joint quaternion is normalized independently");
    expect(sample.joints.size() == endxr::kTrackingJointFloatCount,
           "sample retains all 26 eight-float joint records");
    expect(!hub.readHandTracking(1, now + 100ms).active,
           "unpublished right hand remains inactive");
}

void testChannelsExpireIndependently() {
    endxr::TrackingHub hub;
    const auto now = Clock::time_point{} + 30s;
    const auto pose = validPose();
    auto joints = validJoints();
    expect(hub.publishHandPose(0, true, pose, now), "publish palm pose");
    expect(hub.publishHandJoints(0, true, joints.data(), joints.size(), now + 10ms),
           "publish joints");
    expect(hub.publishController(0, true, 0.8f, 0.4f, 0, 0, 0, now + 290ms),
           "refresh controller channel only");
    expect(hub.readController(0, now + 300ms).active,
           "refreshed controller channel is still fresh");
    const auto hand = hub.readHandTracking(0, now + 311ms);
    expect(!hand.active && !hand.pose_fresh,
           "fresh controller input cannot keep an old palm pose alive");
    expect(!hand.joints_fresh, "old hand joints expire independently too");
}

void testInvalidJointPayloadCannotPublishPartialData() {
    endxr::TrackingHub hub;
    const auto now = Clock::time_point{} + 40s;
    const auto pose = validPose();
    auto joints = validJoints();
    expect(hub.publishHandPose(0, true, pose, now), "publish palm pose");
    expect(hub.publishHandJoints(0, true, joints.data(), joints.size(), now + 1ms),
           "publish original joint sample");
    joints[13] = std::numeric_limits<float>::quiet_NaN();
    expect(!hub.publishHandJoints(0, true, joints.data(), joints.size(), now + 2ms),
           "reject a joint sample containing NaN");
    expect(!hub.readHandTracking(0, now + 3ms).active,
           "invalid joint data clears the previously published joint snapshot");
    expect(hub.readHandTracking(0, now + 3ms).pose_fresh,
           "invalid joint data does not corrupt the independent palm channel");
    expect(!hub.publishHandJoints(0, true, joints.data(), joints.size() - 1, now + 4ms),
           "reject a truncated 26-joint payload");
    expect(!hub.readHandTracking(0, now + 5ms).active,
           "truncated joint payload cannot publish a partial snapshot");
}

void testNewPalmPoseInvalidatesPreviousJointSnapshot() {
    endxr::TrackingHub hub;
    const auto now = Clock::time_point{} + 45s;
    const auto firstPose = validPose();
    auto secondPose = validPose();
    secondPose[0] += 0.02f;
    auto joints = validJoints();
    expect(hub.publishHandPose(0, true, firstPose, now), "publish initial palm pose");
    expect(hub.publishHandJoints(0, true, joints.data(), joints.size(), now + 1ms),
           "publish joints matching initial pose");
    expect(hub.readHandTracking(0, now + 2ms).active,
           "matching pose and joint channels form active hand");

    expect(hub.publishHandPose(0, true, secondPose, now + 3ms),
           "publish a newer palm pose");
    const auto betweenPolls = hub.readHandTracking(0, now + 4ms);
    expect(betweenPolls.pose_fresh && !betweenPolls.joints_fresh && !betweenPolls.active,
           "new palm pose cannot be combined with previous joint poll");
    expect(hub.publishHandJoints(0, true, joints.data(), joints.size(), now + 5ms),
           "publish joints paired with the newer palm pose");
    expect(hub.readHandTracking(0, now + 6ms).active,
           "paired fresh pose and joint channels restore active hand");
}

void testExternalHandPublicationIsCoherentAndRepeatsDoNotRefreshIt() {
    endxr::TrackingHub hub;
    const auto now = Clock::time_point{} + 46s;
    auto pose = validPose();
    auto joints = validJoints();
    expect(hub.publishExternalHandSample(0, true, pose, true, joints.data(), joints.size(), now, 100, 55),
           "publish a coherent externally timestamped sample");
    const auto first = hub.readHandTracking(0, now);
    expect(first.active && first.pose_updated_at == first.joints_updated_at &&
           first.published_at_boot_ns == 100 && first.analyzer_ingress_at_boot_ns == 55,
           "joint and palm become visible together");
    expect(hub.publishExternalHandSample(0, true, pose, true, joints.data(), joints.size(), now + 290ms, 100, 65),
           "accept the same producer sample without republishing");
    const auto repeat = hub.readHandTracking(0, now + 290ms);
    expect(repeat.pose_sequence == first.pose_sequence && repeat.joints_sequence == first.joints_sequence &&
           repeat.analyzer_ingress_at_boot_ns == 55,
           "identical IPC polls do not churn native state");
    expect(!hub.readHandTracking(0, now + 301ms).pose_fresh,
           "identical IPC polls cannot extend the native freshness lifetime");
    pose[0] += 0.02f;
    expect(hub.publishExternalHandSample(0, true, pose, false, nullptr, 0, now + 305ms, 200),
           "a new palm with no joints is usable");
    const auto palmOnly = hub.readHandTracking(0, now + 305ms);
    expect(palmOnly.pose_fresh && !palmOnly.joints_fresh &&
           palmOnly.published_at_boot_ns == 200 && palmOnly.analyzer_ingress_at_boot_ns == 0 &&
           palmOnly.palm_position[0] == pose[0],
           "new palm has no stale joints from the preceding publication");
    hub.clearHandPoses(now + 306ms);
    expect(hub.publishExternalHandSample(0, true, pose, true, joints.data(), joints.size(), now + 307ms, 200),
           "resume after explicit clear even when producer timestamp has not advanced");
    expect(hub.readHandTracking(0, now + 307ms).active, "fresh sample restored after IPC outage");
    expect(!hub.publishExternalHandSample(0, true, pose, true, joints.data(), joints.size() - 1, now + 308ms, 300),
           "malformed active joints rejected without abandoning a valid palm");
    const auto malformed = hub.readHandTracking(0, now + 308ms);
    expect(malformed.pose_fresh && !malformed.joints_fresh, "malformed joint bytes cannot neutralize a valid palm");
    expect(hub.publishExternalHandSample(0, false, pose, false, nullptr, 0, now + 309ms, 300),
           "loss takes effect even at the same producer timestamp");
    expect(!hub.readHandTracking(0, now + 309ms).pose_fresh, "loss clears the palm immediately");
}

void testClearingControllerAndHandChannelsIsIndependent() {
    endxr::TrackingHub hub;
    const auto now = Clock::time_point{} + 50s;
    const auto pose = validPose();
    auto joints = validJoints();
    expect(hub.publishController(0, true, 0.7f, 0.2f, 0, 0, 1, now),
           "publish controller");
    expect(hub.publishHandPose(0, true, pose, now), "publish pose");
    expect(hub.publishHandJoints(0, true, joints.data(), joints.size(), now),
           "publish joints");

    hub.clearControllers(now + 1ms);
    expect(!hub.readController(0, now + 2ms).active, "controller clear removes buttons and axes");
    expect(hub.readHandTracking(0, now + 2ms).active,
           "controller clear does not remove independent hand tracking");

    expect(hub.publishController(0, true, 0.5f, 0.1f, 0, 0, 0, now + 3ms),
           "republish controller");
    hub.clearHandPoses(now + 4ms);
    expect(hub.readController(0, now + 5ms).active,
           "hand pose clear leaves controller input intact");
    expect(!hub.readHandTracking(0, now + 5ms).active,
           "hand pose clear invalidates palm and joint data");
}

void testInvalidPoseClearsOnlyHandTracking() {
    endxr::TrackingHub hub;
    const auto now = Clock::time_point{} + 60s;
    const auto pose = validPose();
    auto joints = validJoints();
    expect(hub.publishController(1, true, 0.9f, 0.8f, 0, 0, 3, now),
           "publish independent controller");
    expect(hub.publishHandPose(1, true, pose, now), "publish valid palm pose");
    expect(hub.publishHandJoints(1, true, joints.data(), joints.size(), now),
           "publish valid joints");
    auto badPose = pose;
    badPose[2] = 0.0f;
    expect(!hub.publishHandPose(1, true, badPose, now + 1ms),
           "reject a palm pose outside the accepted tracking volume");
    expect(!hub.readHandTracking(1, now + 2ms).active,
           "invalid palm pose clears hand joints too");
    expect(hub.readController(1, now + 2ms).active,
           "invalid hand tracking does not erase controller channels");
}

void testCombinedSnapshotSharesOneSequenceBoundary() {
    endxr::TrackingHub hub;
    const auto now = Clock::time_point{} + 65s;
    const auto pose = validPose();
    auto joints = validJoints();
    expect(hub.publishController(0, true, 0.6f, 0.3f, 0.1f, 0.2f, 5, now),
           "publish controller before combined snapshot");
    expect(hub.publishHandPose(0, true, pose, now + 1ms),
           "publish pose before combined snapshot");
    expect(hub.publishHandJoints(0, true, joints.data(), joints.size(), now + 2ms),
           "publish joints before combined snapshot");
    const auto snapshot = hub.readSnapshot(0, now + 3ms);
    expect(snapshot.controller.active && snapshot.hand.active,
           "combined snapshot contains both independently fresh channels");
    expect(snapshot.sequence == snapshot.hand.sequence,
           "combined snapshot exposes one aggregate sequence boundary");
    expect(snapshot.controller.sequence < snapshot.sequence,
           "aggregate sequence includes hand-channel publication after controller input");
}

void testPoseContinuitySurvivesFreshUpdatesButNotClearOrTimeout() {
    endxr::TrackingHub hub;
    const auto now = Clock::time_point{} + 67s;
    const auto pose = validPose();
    expect(hub.publishHandPose(0, true, pose, now), "first valid tracking sample");
    const auto initial = hub.readSnapshot(0, now).hand.pose_continuity;
    expect(hub.publishHandPose(0, true, pose, now + 30ms), "fresh update");
    expect(hub.isPoseContinuous(0, initial, now + 32ms),
           "normal updates leave synchronized geometry usable");
    expect(!hub.isPoseContinuous(0, initial, now + 331ms), "pose expires while IPC is silent");
    expect(hub.publishHandPose(0, true, pose, now + 340ms), "update after timeout");
    expect(!hub.isPoseContinuous(0, initial, now + 341ms),
           "update after timeout cannot restore the old synchronized pose");
    const auto resumed = hub.readSnapshot(0, now + 341ms).hand.pose_continuity;
    expect(hub.isPoseContinuous(0, resumed, now + 341ms), "new epoch supplies usable pose");
    hub.clearHandPoses(now + 342ms);
    expect(hub.publishHandPose(0, true, pose, now + 343ms), "update after explicit loss");
    expect(!hub.isPoseContinuous(0, resumed, now + 344ms),
           "a clear followed by a rapid update cannot revive the old epoch");
}

void testConcurrentLeftAndRightPublication() {
    endxr::TrackingHub hub;
    const auto now = Clock::time_point{} + 70s;
    constexpr int kUpdates = 5000;
    std::thread left([&] {
        for (int i = 0; i < kUpdates; ++i) {
            hub.publishController(0, true, 0.5f, 0.25f, 0.1f, -0.1f, 1, now + i * 1us);
        }
    });
    std::thread right([&] {
        for (int i = 0; i < kUpdates; ++i) {
            hub.publishController(1, true, 0.75f, 0.5f, -0.1f, 0.1f, 2, now + i * 1us);
        }
    });
    left.join();
    right.join();
    const auto leftResult = hub.readController(0, now + 10ms);
    const auto rightResult = hub.readController(1, now + 10ms);
    expect(leftResult.active && rightResult.active,
           "both concurrent hand publishers preserve an active final snapshot");
    expect(leftResult.sequence == static_cast<std::uint64_t>(kUpdates) &&
           rightResult.sequence == static_cast<std::uint64_t>(kUpdates),
           "per-hand update sequences remain monotonic and independent");
    expect(leftResult.buttons == 1 && rightResult.buttons == 2,
           "concurrent publishers never cross left/right input state");
}
} // namespace

int main() {
    testControllerSanitizationAndPerHandFreshness();
    testHandPoseAndJointNormalization();
    testChannelsExpireIndependently();
    testInvalidJointPayloadCannotPublishPartialData();
    testNewPalmPoseInvalidatesPreviousJointSnapshot();
    testExternalHandPublicationIsCoherentAndRepeatsDoNotRefreshIt();
    testClearingControllerAndHandChannelsIsIndependent();
    testInvalidPoseClearsOnlyHandTracking();
    testCombinedSnapshotSharesOneSequenceBoundary();
    testPoseContinuitySurvivesFreshUpdatesButNotClearOrTimeout();
    testConcurrentLeftAndRightPublication();
    std::cout << "EndXR TrackingHub: all native tests passed.\n";
    return 0;
}
