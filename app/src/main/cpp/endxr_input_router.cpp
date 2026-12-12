#include "endxr_input_router.hpp"

#include <algorithm>
#include <cmath>
#include <limits>
#include <utility>

namespace endxr {
namespace {
constexpr std::size_t kPalm = 0;
constexpr std::size_t kThumbTip = 5;
constexpr std::size_t kIndexMetacarpal = 6;
constexpr std::size_t kIndexTip = 10;
constexpr std::size_t kMiddleMetacarpal = 11;
constexpr std::size_t kMiddleTip = 15;
constexpr std::size_t kRingMetacarpal = 16;
constexpr std::size_t kRingTip = 20;
constexpr std::size_t kLittleMetacarpal = 21;
constexpr std::size_t kLittleTip = 25;

float finiteOrZero(float value) { return std::isfinite(value) ? value : 0.0f; }
float clampUnit(float value) { return std::clamp(finiteOrZero(value), 0.0f, 1.0f); }
std::array<float, 3> jointPosition(const InputFrame& frame, std::size_t joint) {
    const std::size_t offset = joint * kInputRouterJointStride;
    return {frame.hand_joints[offset], frame.hand_joints[offset + 1], frame.hand_joints[offset + 2]};
}
InputPose jointPose(const InputFrame& frame, std::size_t joint) {
    const std::size_t offset = joint * kInputRouterJointStride;
    InputPose pose{};
    pose.position = {frame.hand_joints[offset], frame.hand_joints[offset + 1], frame.hand_joints[offset + 2]};
    pose.orientation = {frame.hand_joints[offset + 4], frame.hand_joints[offset + 5],
                        frame.hand_joints[offset + 6], frame.hand_joints[offset + 7]};
    return pose;
}
float distance(const std::array<float, 3>& a, const std::array<float, 3>& b) {
    const float dx = a[0] - b[0], dy = a[1] - b[1], dz = a[2] - b[2];
    return std::sqrt(dx * dx + dy * dy + dz * dz);
}
bool foldRatio(const InputFrame& frame, std::size_t metacarpal, std::size_t fingertip, float* ratio) {
    if (ratio == nullptr) return false;
    const float palmLength = distance(jointPosition(frame, kPalm), jointPosition(frame, metacarpal));
    const float foldedLength = distance(jointPosition(frame, metacarpal), jointPosition(frame, fingertip));
    if (!std::isfinite(palmLength) || !std::isfinite(foldedLength) ||
        palmLength < 0.015f || foldedLength < 0.001f || foldedLength > 0.5f) return false;
    *ratio = foldedLength / palmLength;
    return std::isfinite(*ratio) && *ratio > 0.1f && *ratio < 6.0f;
}
InputPose normalizedPose(InputPose pose) {
    double norm = 0.0;
    bool finiteOrientation = true;
    for (float value : pose.orientation) {
        finiteOrientation = finiteOrientation && std::isfinite(value);
        norm += static_cast<double>(value) * value;
    }
    norm = std::sqrt(norm);
    if (!finiteOrientation || !std::isfinite(norm) || norm < 0.5 || norm > 1.5)
        pose.orientation = {0.0f, 0.0f, 0.0f, 1.0f};
    else
        for (float& value : pose.orientation) value = static_cast<float>(value / norm);
    for (float& value : pose.position) value = finiteOrZero(value);
    return pose;
}
std::array<float, 4> multiplyQuaternion(const std::array<float, 4>& a, const std::array<float, 4>& b) {
    return {
        a[3] * b[0] + a[0] * b[3] + a[1] * b[2] - a[2] * b[1],
        a[3] * b[1] - a[0] * b[2] + a[1] * b[3] + a[2] * b[0],
        a[3] * b[2] + a[0] * b[1] - a[1] * b[0] + a[2] * b[3],
        a[3] * b[3] - a[0] * b[0] - a[1] * b[1] - a[2] * b[2]
    };
}
std::array<float, 3> rotateVector(const std::array<float, 4>& q, const std::array<float, 3>& value) {
    const std::array<float, 3> t{
        2.0f * (q[1] * value[2] - q[2] * value[1]),
        2.0f * (q[2] * value[0] - q[0] * value[2]),
        2.0f * (q[0] * value[1] - q[1] * value[0])
    };
    const std::array<float, 3> cross{
        q[1] * t[2] - q[2] * t[1],
        q[2] * t[0] - q[0] * t[2],
        q[0] * t[1] - q[1] * t[0]
    };
    return {value[0] + q[3] * t[0] + cross[0],
            value[1] + q[3] * t[1] + cross[1],
            value[2] + q[3] * t[2] + cross[2]};
}
InputPose composePose(const InputPose& parentInput, const InputPose& childInput) {
    const InputPose parent = normalizedPose(parentInput), child = normalizedPose(childInput);
    const auto offset = rotateVector(parent.orientation, child.position);
    InputPose result{};
    result.orientation = multiplyQuaternion(parent.orientation, child.orientation);
    double norm = 0.0;
    for (float value : result.orientation) norm += static_cast<double>(value) * value;
    norm = std::sqrt(norm);
    if (norm > 0.0001 && std::isfinite(norm))
        for (float& value : result.orientation) value = static_cast<float>(value / norm);
    else result.orientation = {0.0f, 0.0f, 0.0f, 1.0f};
    for (std::size_t i = 0; i < 3; ++i) result.position[i] = parent.position[i] + offset[i];
    return result;
}
bool isHandInteractionProfile(std::string_view path) {
    return path == "/interaction_profiles/ext/hand_interaction_ext";
}
} // namespace

InputSourceMode InputRouter::sourceMode(const InputFrame& frame) {
    const bool hand = frame.pose_active || frame.hand_joints_active;
    if (frame.controller_active && hand) return InputSourceMode::Hybrid;
    if (frame.controller_active) return InputSourceMode::Controller;
    if (hand) return InputSourceMode::Hand;
    return InputSourceMode::None;
}
int InputRouter::profilePriority(std::string_view profile_path) {
    if (profile_path == "/interaction_profiles/ext/hand_interaction_ext") return -1;
    if (profile_path == "/interaction_profiles/meta/touch_pro_controller") return 0;
    if (profile_path == "/interaction_profiles/oculus/touch_controller") return 1;
    if (profile_path == "/interaction_profiles/meta/touch_controller_plus") return 2;
    if (profile_path == "/interaction_profiles/htc/vive_controller") return 3;
    if (profile_path == "/interaction_profiles/khr/simple_controller") return 4;
    return std::numeric_limits<int>::max();
}
bool InputRouter::profileAvailable(std::string_view profile_path, const InputFrame& frame) {
    if (profilePriority(profile_path) == std::numeric_limits<int>::max()) return false;
    const bool completeHand = frame.hand_joints_active && frame.pose_active;
    if (isHandInteractionProfile(profile_path))
        return completeHand || (frame.controller_active && frame.pose_active);
    // A complete, fresh hand sample can emulate controller-style profile paths.
    return frame.controller_active || completeHand;
}
InputComponent InputRouter::componentFromPath(std::string_view path) {
    const auto marker = path.rfind("/input/");
    if (marker == std::string_view::npos) return InputComponent::Unknown;
    const auto component = path.substr(marker + 7);
#define ENDXR_COMPONENT(path_value, enum_value) \
    if (component == path_value) return InputComponent::enum_value
    ENDXR_COMPONENT("select/click", SelectClick);
    ENDXR_COMPONENT("trigger/click", TriggerClick);
    ENDXR_COMPONENT("select/value", SelectValue);
    ENDXR_COMPONENT("trigger/value", TriggerValue);
    ENDXR_COMPONENT("pinch_ext/value", PinchValue);
    ENDXR_COMPONENT("aim_activate_ext/value", AimActivationValue);
    ENDXR_COMPONENT("squeeze/click", SqueezeClick);
    ENDXR_COMPONENT("grip/click", GripClick);
    ENDXR_COMPONENT("squeeze/value", SqueezeValue);
    ENDXR_COMPONENT("grip/value", GripValue);
    ENDXR_COMPONENT("grasp_ext/value", GraspValue);
    ENDXR_COMPONENT("pinch_ext/ready_ext", PinchReady);
    ENDXR_COMPONENT("aim_activate_ext/ready_ext", AimReady);
    ENDXR_COMPONENT("grasp_ext/ready_ext", GraspReady);
    ENDXR_COMPONENT("thumbstick", Thumbstick);
    ENDXR_COMPONENT("thumbstick/x", ThumbstickX);
    ENDXR_COMPONENT("thumbstick/y", ThumbstickY);
    ENDXR_COMPONENT("a/click", ButtonA);
    ENDXR_COMPONENT("b/click", ButtonB);
    ENDXR_COMPONENT("x/click", ButtonX);
    ENDXR_COMPONENT("y/click", ButtonY);
    ENDXR_COMPONENT("menu/click", MenuClick);
    ENDXR_COMPONENT("grip/pose", GripPose);
    ENDXR_COMPONENT("aim/pose", AimPose);
    ENDXR_COMPONENT("pinch_ext/pose", PinchPose);
    ENDXR_COMPONENT("poke_ext/pose", PokePose);
#undef ENDXR_COMPONENT
    return InputComponent::Unknown;
}
float InputRouter::estimatePinchStrength(const InputFrame& frame) {
    if (!frame.hand_joints_active) return 0.0f;
    const float palmScale = distance(jointPosition(frame, kPalm), jointPosition(frame, kIndexMetacarpal));
    const float tipDistance = distance(jointPosition(frame, kThumbTip), jointPosition(frame, kIndexTip));
    if (!std::isfinite(palmScale) || !std::isfinite(tipDistance) || palmScale < 0.015f) return 0.0f;
    const float ratio = tipDistance / palmScale;
    if (!std::isfinite(ratio) || ratio < 0.0f || ratio > 6.0f) return 0.0f;
    return clampUnit((0.90f - ratio) / 0.65f);
}
float InputRouter::estimateGraspStrength(const InputFrame& frame) {
    if (!frame.hand_joints_active) return 0.0f;
    constexpr std::array<std::pair<std::size_t, std::size_t>, 4> fingers{{
        {kIndexMetacarpal, kIndexTip}, {kMiddleMetacarpal, kMiddleTip},
        {kRingMetacarpal, kRingTip}, {kLittleMetacarpal, kLittleTip}
    }};
    float total = 0.0f;
    std::size_t valid = 0;
    for (const auto& finger : fingers) {
        float ratio = 0.0f;
        if (!foldRatio(frame, finger.first, finger.second, &ratio)) continue;
        total += clampUnit((1.60f - ratio) / 0.95f);
        ++valid;
    }
    return valid >= 3 ? clampUnit(total / static_cast<float>(valid)) : 0.0f;
}
float InputRouter::estimateAimActivationStrength(const InputFrame& frame) {
    if (!frame.hand_joints_active) return 0.0f;
    float indexFold = 0.0f;
    if (!foldRatio(frame, kIndexMetacarpal, kIndexTip, &indexFold)) return 0.0f;
    const float indexExtended = clampUnit((indexFold - 1.0f) / 0.65f);
    constexpr std::array<std::pair<std::size_t, std::size_t>, 3> supportFingers{{
        {kMiddleMetacarpal, kMiddleTip}, {kRingMetacarpal, kRingTip}, {kLittleMetacarpal, kLittleTip}
    }};
    float supportCurl = 0.0f;
    std::size_t valid = 0;
    for (const auto& finger : supportFingers) {
        float ratio = 0.0f;
        if (!foldRatio(frame, finger.first, finger.second, &ratio)) continue;
        supportCurl += clampUnit((1.60f - ratio) / 0.95f);
        ++valid;
    }
    if (valid < 2) return 0.0f;
    return clampUnit(indexExtended * supportCurl / static_cast<float>(valid));
}
RoutedActionValue InputRouter::resolveActionValue(
    const std::vector<InputBinding>& bindings,
    const std::array<InputFrame, kInputRouterHandCount>& frames) {
    RoutedActionValue result{};
    for (const auto& binding : bindings) {
        if (binding.hand >= frames.size()) continue;
        const auto& frame = frames[binding.hand];
        const auto source = sourceMode(frame);
        const bool controller = source == InputSourceMode::Controller || source == InputSourceMode::Hybrid;
        const bool hand = source == InputSourceMode::Hand || source == InputSourceMode::Hybrid;
        bool recognized = true, pressed = false;
        float scalar = 0.0f;
        std::array<float, 2> vector{{0.0f, 0.0f}};
        switch (binding.component) {
            case InputComponent::SelectClick:
            case InputComponent::TriggerClick:
            case InputComponent::SelectValue:
            case InputComponent::TriggerValue:
            case InputComponent::PinchValue:
                // The producer's controller sample already carries MediaPipe pinch
                // strength. Preserve it in hybrid mode; derive from joints only when
                // the hand is the sole available source.
                if (controller) scalar = clampUnit(frame.trigger);
                else if (hand && frame.hand_joints_active) scalar = estimatePinchStrength(frame);
                else { recognized = false; break; }
                pressed = scalar >= 0.5f;
                break;
            case InputComponent::AimActivationValue:
                if (frame.hand_joints_active) scalar = estimateAimActivationStrength(frame);
                else if (controller) scalar = clampUnit(frame.trigger);
                else { recognized = false; break; }
                pressed = scalar >= 0.5f;
                break;
            case InputComponent::SqueezeClick:
            case InputComponent::GripClick:
            case InputComponent::SqueezeValue:
            case InputComponent::GripValue:
            case InputComponent::GraspValue:
                // As with pinch, retain the authoritative upstream grip estimate
                // whenever its controller-style channel is still fresh.
                if (controller) scalar = clampUnit(frame.grip);
                else if (hand && frame.hand_joints_active) scalar = estimateGraspStrength(frame);
                else { recognized = false; break; }
                pressed = scalar >= 0.5f;
                break;
            case InputComponent::PinchReady:
            case InputComponent::AimReady:
            case InputComponent::GraspReady:
                recognized = source != InputSourceMode::None;
                scalar = recognized ? 1.0f : 0.0f;
                pressed = recognized;
                break;
            case InputComponent::Thumbstick:
                recognized = controller;
                vector = {finiteOrZero(frame.stick_x), finiteOrZero(frame.stick_y)};
                break;
            case InputComponent::ThumbstickX:
                recognized = controller;
                scalar = finiteOrZero(frame.stick_x);
                pressed = std::abs(scalar) > 0.5f;
                break;
            case InputComponent::ThumbstickY:
                recognized = controller;
                scalar = finiteOrZero(frame.stick_y);
                pressed = std::abs(scalar) > 0.5f;
                break;
            case InputComponent::ButtonA:
            case InputComponent::ButtonB:
            case InputComponent::ButtonX:
            case InputComponent::ButtonY:
            case InputComponent::MenuClick: {
                recognized = controller;
                const std::uint32_t bit = binding.component == InputComponent::ButtonA ? 0u :
                    binding.component == InputComponent::ButtonB ? 1u :
                    binding.component == InputComponent::ButtonX ? 2u :
                    binding.component == InputComponent::ButtonY ? 3u : 4u;
                pressed = recognized && (frame.buttons & (1u << bit)) != 0;
                scalar = pressed ? 1.0f : 0.0f;
                break;
            }
            default:
                recognized = false;
                break;
        }
        if (!recognized) continue;
        result.active = true;
        result.boolean_value = result.boolean_value || pressed;
        result.scalar_value = std::max(result.scalar_value, finiteOrZero(scalar));
        if (binding.component == InputComponent::Thumbstick) result.vector_value = vector;
    }
    return result;
}
RoutedPose InputRouter::resolveActionPose(
    const std::vector<InputComponent>& components, std::string_view profile_path, const InputFrame& frame) {
    RoutedPose result{};
    if (!frame.pose_active || sourceMode(frame) == InputSourceMode::None) return result;
    const InputPose palm = normalizedPose(frame.palm_pose);
    for (const auto component : components) {
        InputPose offset{};
        offset.orientation = {0.0f, 0.0f, 0.0f, 1.0f};
        switch (component) {
            case InputComponent::GripPose:
                result.active = true;
                result.component = component;
                result.pose = palm;
                return result;
            case InputComponent::AimPose:
                offset.position = {0.0f, 0.0f, -0.12f};
                result.active = true;
                result.component = component;
                result.pose = composePose(palm, offset);
                return result;
            case InputComponent::PinchPose:
            case InputComponent::PokePose:
                if (isHandInteractionProfile(profile_path) && frame.hand_joints_active) {
                    if (component == InputComponent::PokePose) offset = jointPose(frame, kIndexTip);
                    else {
                        const auto thumb = jointPosition(frame, kThumbTip);
                        const auto index = jointPosition(frame, kIndexTip);
                        offset.position = {(thumb[0] + index[0]) * 0.5f,
                                           (thumb[1] + index[1]) * 0.5f,
                                           (thumb[2] + index[2]) * 0.5f};
                    }
                } else {
                    offset.position = component == InputComponent::PokePose
                        ? std::array<float, 3>{{0.0f, 0.0f, -0.10f}}
                        : std::array<float, 3>{{0.0f, 0.0f, -0.06f}};
                }
                result.active = true;
                result.component = component;
                result.pose = composePose(palm, offset);
                return result;
            default:
                break;
        }
    }
    return result;
}
} // namespace endxr
