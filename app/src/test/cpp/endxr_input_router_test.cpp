#include "endxr_input_router.hpp"

#include <array>
#include <cmath>
#include <cstdlib>
#include <iostream>
#include <limits>

namespace {
void expect(bool condition, const char* message) {
    if (!condition) {
        std::cerr << "FAILED: " << message << '\n';
        std::exit(1);
    }
}
using namespace endxr;
InputFrame handFrame(bool curled, bool pointing = false) {
    InputFrame frame{};
    frame.pose_active = true;
    frame.hand_joints_active = true;
    frame.palm_pose.position = {0.1f, 0.2f, -0.4f};
    frame.palm_pose.orientation = {0.0f, 0.0f, 0.0f, 1.0f};
    auto setJoint = [&](std::size_t index, float x, float y, float z) {
        const auto offset = index * kInputRouterJointStride;
        frame.hand_joints[offset] = x;
        frame.hand_joints[offset + 1] = y;
        frame.hand_joints[offset + 2] = z;
        frame.hand_joints[offset + 7] = 1.0f;
    };
    setJoint(0, 0, 0, 0);
    setJoint(5, curled ? 0.02f : 0.4f, 0, 0);
    setJoint(6, 0.1f, 0, 0);
    setJoint(10, curled ? 0.03f : 0.5f, 0, 0);
    setJoint(11, 0.2f, 0, 0);
    setJoint(15, curled ? 0.23f : (pointing ? 0.23f : 0.8f), 0, 0);
    setJoint(16, 0.3f, 0, 0);
    setJoint(20, curled ? 0.34f : (pointing ? 0.34f : 1.1f), 0, 0);
    setJoint(21, 0.4f, 0, 0);
    setJoint(25, curled ? 0.46f : (pointing ? 0.46f : 1.4f), 0, 0);
    return frame;
}
void testSourceModeAndProfiles() {
    InputFrame empty{};
    expect(InputRouter::sourceMode(empty) == InputSourceMode::None, "empty frame has no source");
    InputFrame controller{};
    controller.controller_active = true;
    expect(InputRouter::sourceMode(controller) == InputSourceMode::Controller, "controller-only frame is classified");
    InputFrame hand{};
    hand.pose_active = true;
    expect(InputRouter::sourceMode(hand) == InputSourceMode::Hand, "hand-only frame is classified without controller input");
    hand.controller_active = true;
    expect(InputRouter::sourceMode(hand) == InputSourceMode::Hybrid, "combined frame is classified as hybrid");
    expect(InputRouter::profilePriority("/interaction_profiles/ext/hand_interaction_ext") <
           InputRouter::profilePriority("/interaction_profiles/meta/touch_pro_controller"),
           "hand interaction profile keeps highest priority");
    hand.hand_joints_active = true;
    expect(InputRouter::profileAvailable("/interaction_profiles/ext/hand_interaction_ext", hand),
           "hand profile is available on independent hand data");
    hand.hand_joints_active = false;
    expect(InputRouter::profileAvailable("/interaction_profiles/ext/hand_interaction_ext", hand),
           "fresh controller-style pose keeps hand-interaction profile usable without joints");
    expect(InputRouter::profileAvailable("/interaction_profiles/oculus/touch_controller", hand),
           "active controller keeps the Touch profile available");
    hand.pose_active = false;
    expect(!InputRouter::profileAvailable("/interaction_profiles/ext/hand_interaction_ext", hand),
           "hand-interaction profile requires a fresh pose even with controller input");
    hand.pose_active = true;
    hand.hand_joints_active = true;
    hand.controller_active = false;
    expect(InputRouter::profileAvailable("/interaction_profiles/ext/hand_interaction_ext", hand),
           "complete hand sample enables the hand-interaction profile without controller input");
    expect(InputRouter::profileAvailable("/interaction_profiles/oculus/touch_controller", hand),
           "complete hand sample can emulate a controller-style profile");
    hand.pose_active = false;
    expect(!InputRouter::profileAvailable("/interaction_profiles/oculus/touch_controller", hand),
           "stale palm data does not advertise an emulated controller profile");
    expect(!InputRouter::profileAvailable("/unsupported/profile", hand),
           "unsupported profiles are never selected");
}
void testComponentParsing() {
    expect(InputRouter::componentFromPath("/user/hand/left/input/select/click") == InputComponent::SelectClick,
           "parse boolean select path");
    expect(InputRouter::componentFromPath("/user/hand/right/input/poke_ext/pose") == InputComponent::PokePose,
           "parse hand poke pose");
    expect(InputRouter::componentFromPath("/user/hand/left/input/not_real") == InputComponent::Unknown,
           "unknown components stay unsupported");
    expect(InputRouter::componentFromPath("/user/hand/left") == InputComponent::Unknown,
           "top-level user path is not a binding component");
}
void testControllerRoutesAndHandIsolation() {
    std::array<InputFrame, 2> frames{};
    frames[0].controller_active = true;
    frames[0].trigger = 0.91f;
    frames[0].grip = 0.4f;
    frames[0].stick_x = -0.35f;
    frames[0].stick_y = 0.6f;
    frames[0].buttons = 1u;
    std::vector<InputBinding> bindings{{0, InputComponent::SelectClick}};
    auto select = InputRouter::resolveActionValue(bindings, frames);
    expect(select.active && select.boolean_value && std::abs(select.scalar_value - 0.91f) < 0.001f,
           "controller trigger drives select");
    bindings = {{1, InputComponent::SelectClick}};
    expect(!InputRouter::resolveActionValue(bindings, frames).active,
           "left controller does not activate right-hand route");
    bindings = {{0, InputComponent::Thumbstick}};
    auto stick = InputRouter::resolveActionValue(bindings, frames);
    expect(stick.active && std::abs(stick.vector_value[0] + 0.35f) < 0.001f &&
           std::abs(stick.vector_value[1] - 0.6f) < 0.001f, "thumbstick preserves both axes");
    bindings = {{0, InputComponent::ButtonA}};
    expect(InputRouter::resolveActionValue(bindings, frames).boolean_value, "face button mapping retains bit contract");
}
void testHandOnlyRoutes() {
    std::array<InputFrame, 2> frames{};
    frames[0] = handFrame(true);
    expect(InputRouter::estimatePinchStrength(frames[0]) > 0.75f, "close tips produce strong pinch");
    expect(InputRouter::estimateGraspStrength(frames[0]) > 0.75f, "curled fingers produce grasp");
    expect(InputRouter::estimateAimActivationStrength(frames[0]) < 0.1f, "closed index does not point");
    frames[0] = handFrame(false);
    expect(InputRouter::estimatePinchStrength(frames[0]) < 0.2f, "separated tips produce neutral pinch");
    expect(InputRouter::estimateGraspStrength(frames[0]) < 0.2f, "extended fingers produce neutral grasp");
    expect(InputRouter::estimateAimActivationStrength(frames[0]) < 0.1f, "open hand does not point");
    frames[0] = handFrame(false, true);
    expect(InputRouter::estimateAimActivationStrength(frames[0]) > 0.7f, "pointing gesture is recognized");
    frames[0] = handFrame(false);
    std::vector<InputBinding> bindings{{0, InputComponent::PinchValue, true}};
    auto value = InputRouter::resolveActionValue(bindings, frames);
    expect(value.active && value.scalar_value < 0.2f, "hand-only pinch binds without controller.active");
    frames[0] = handFrame(false, true);
    bindings = {{0, InputComponent::AimActivationValue}};
    value = InputRouter::resolveActionValue(bindings, frames);
    expect(value.active && value.scalar_value > 0.7f, "hand-only pointing gesture routes");
    frames[0] = handFrame(true);
    value = InputRouter::resolveActionValue({{0, InputComponent::PinchValue, false}}, frames);
    expect(value.active && value.scalar_value > 0.75f,
           "hand-only input can emulate a Touch trigger binding");
    value = InputRouter::resolveActionValue({{0, InputComponent::GraspValue, false}}, frames);
    expect(value.active && value.scalar_value > 0.75f,
           "hand-only input can emulate a Touch grip binding");
    frames[0] = handFrame(false);
    bindings = {{0, InputComponent::GraspValue, true}};
    value = InputRouter::resolveActionValue(bindings, frames);
    expect(value.active && value.scalar_value < 0.2f, "hand-only open-hand grasp routes");
    bindings = {{0, InputComponent::PinchReady, true}};
    value = InputRouter::resolveActionValue(bindings, frames);
    expect(value.active && value.boolean_value, "fresh hand input reports ready");
    bindings = {{0, InputComponent::Thumbstick}};
    expect(!InputRouter::resolveActionValue(bindings, frames).active, "hand-only does not fabricate thumbstick");
    bindings = {{0, InputComponent::ButtonA}};
    expect(!InputRouter::resolveActionValue(bindings, frames).active, "hand-only does not fabricate face buttons");
}
void testHybridProfilePrecedence() {
    std::array<InputFrame, 2> frames{};
    frames[0] = handFrame(true);
    frames[0].controller_active = true;
    frames[0].trigger = 0.1f;
    frames[0].grip = 0.15f;
    auto handProfilePinch = InputRouter::resolveActionValue({{0, InputComponent::PinchValue, true}}, frames);
    expect(handProfilePinch.active && std::abs(handProfilePinch.scalar_value - 0.1f) < 0.001f,
           "hybrid hand-interaction profile preserves the upstream MediaPipe trigger sample");
    auto controllerPinch = InputRouter::resolveActionValue({{0, InputComponent::PinchValue, false}}, frames);
    expect(controllerPinch.active && std::abs(controllerPinch.scalar_value - 0.1f) < 0.001f,
           "controller profile retains the upstream trigger sample in hybrid mode");
    auto handProfileGrasp = InputRouter::resolveActionValue({{0, InputComponent::GraspValue, true}}, frames);
    expect(handProfileGrasp.active && std::abs(handProfileGrasp.scalar_value - 0.15f) < 0.001f,
           "hybrid hand-interaction profile preserves the upstream MediaPipe grip sample");
    auto controllerGrasp = InputRouter::resolveActionValue({{0, InputComponent::GraspValue, false}}, frames);
    expect(controllerGrasp.active && std::abs(controllerGrasp.scalar_value - 0.15f) < 0.001f,
           "controller profile retains the upstream grip sample in hybrid mode");
}
void testHandPoseRoutesWithoutControllerGate() {
    InputFrame frame = handFrame(false);
    auto pose = InputRouter::resolveActionPose({InputComponent::GripPose},
        "/interaction_profiles/oculus/touch_controller", frame);
    expect(pose.active && std::abs(pose.pose.position[0] - 0.1f) < 0.001f,
           "fresh palm pose activates grip pose without controller input");
    pose = InputRouter::resolveActionPose({InputComponent::AimPose},
        "/interaction_profiles/oculus/touch_controller", frame);
    expect(pose.active && std::abs(pose.pose.position[2] + 0.52f) < 0.001f, "aim pose is offset ahead of palm");
    pose = InputRouter::resolveActionPose({InputComponent::PokePose},
        "/interaction_profiles/ext/hand_interaction_ext", frame);
    expect(pose.active && std::abs(pose.pose.position[0] - 0.6f) < 0.001f, "poke uses index fingertip");
    pose = InputRouter::resolveActionPose({InputComponent::PinchPose},
        "/interaction_profiles/ext/hand_interaction_ext", frame);
    expect(pose.active && std::abs(pose.pose.position[0] - 0.55f) < 0.001f, "pinch uses fingertip midpoint");
    frame.pose_active = false;
    expect(!InputRouter::resolveActionPose({InputComponent::PinchPose},
        "/interaction_profiles/ext/hand_interaction_ext", frame).active, "stale palm deactivates pose");
}
void testSanitizationAndBounds() {
    std::array<InputFrame, 2> frames{};
    frames[0].controller_active = true;
    frames[0].trigger = std::numeric_limits<float>::quiet_NaN();
    frames[0].stick_x = std::numeric_limits<float>::infinity();
    auto value = InputRouter::resolveActionValue({{0, InputComponent::TriggerValue}}, frames);
    expect(value.active && value.scalar_value == 0.0f && !value.boolean_value, "non-finite controller values become neutral");
    value = InputRouter::resolveActionValue({{9, InputComponent::TriggerValue}}, frames);
    expect(!value.active, "invalid hand index is ignored");
}
} // namespace
int main() {
    testSourceModeAndProfiles();
    testComponentParsing();
    testControllerRoutesAndHandIsolation();
    testHandOnlyRoutes();
    testHybridProfilePrecedence();
    testHandPoseRoutesWithoutControllerGate();
    testSanitizationAndBounds();
    std::cout << "EndXR InputRouter: all native tests passed.\n";
    return 0;
}
