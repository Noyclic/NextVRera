#pragma once

#include <array>
#include <cstddef>
#include <cstdint>
#include <string_view>
#include <vector>

namespace endxr {
inline constexpr std::size_t kInputRouterHandCount = 2;
inline constexpr std::size_t kInputRouterJointCount = 26;
inline constexpr std::size_t kInputRouterJointStride = 8;
inline constexpr std::size_t kInputRouterJointFloatCount = kInputRouterJointCount * kInputRouterJointStride;

struct InputPose {
    std::array<float, 3> position{{0.0f, 0.0f, 0.0f}};
    std::array<float, 4> orientation{{0.0f, 0.0f, 0.0f, 1.0f}};
};
struct InputFrame {
    bool controller_active = false;
    float trigger = 0.0f;
    float grip = 0.0f;
    float stick_x = 0.0f;
    float stick_y = 0.0f;
    std::uint32_t buttons = 0;
    bool pose_active = false;
    InputPose palm_pose{};
    std::int64_t pose_published_at_boot_ns = 0;
    std::int64_t pose_analyzer_ingress_at_boot_ns = 0;
    std::uint64_t pose_continuity = 0;
    bool hand_joints_active = false;
    std::array<float, kInputRouterJointFloatCount> hand_joints{};
};
enum class InputSourceMode : std::uint8_t { None, Controller, Hand, Hybrid };
enum class InputComponent : std::uint8_t {
    Unknown,
    SelectClick, TriggerClick, SelectValue, TriggerValue, PinchValue,
    AimActivationValue, SqueezeClick, GripClick, SqueezeValue, GripValue,
    GraspValue, PinchReady, AimReady, GraspReady,
    Thumbstick, ThumbstickX, ThumbstickY,
    ButtonA, ButtonB, ButtonX, ButtonY, MenuClick,
    GripPose, AimPose, PinchPose, PokePose
};
struct InputBinding {
    std::size_t hand = 0;
    InputComponent component = InputComponent::Unknown;
    bool hand_interaction_profile = false;
};
struct RoutedActionValue {
    bool active = false;
    bool boolean_value = false;
    float scalar_value = 0.0f;
    std::array<float, 2> vector_value{{0.0f, 0.0f}};
};
struct RoutedPose {
    bool active = false;
    InputPose pose{};
    InputComponent component = InputComponent::Unknown;
};

class InputRouter final {
public:
    static InputSourceMode sourceMode(const InputFrame& frame);
    static int profilePriority(std::string_view profile_path);
    static bool profileAvailable(std::string_view profile_path, const InputFrame& frame);
    static InputComponent componentFromPath(std::string_view binding_path);
    static RoutedActionValue resolveActionValue(
        const std::vector<InputBinding>& bindings,
        const std::array<InputFrame, kInputRouterHandCount>& frames);
    static RoutedPose resolveActionPose(
        const std::vector<InputComponent>& components,
        std::string_view profile_path,
        const InputFrame& frame);
    static float estimatePinchStrength(const InputFrame& frame);
    static float estimateGraspStrength(const InputFrame& frame);
    static float estimateAimActivationStrength(const InputFrame& frame);
};
} // namespace endxr
