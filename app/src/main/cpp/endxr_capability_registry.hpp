#pragma once

#include <array>
#include <cstddef>
#include <cstdint>
#include <mutex>

namespace endxr {

enum class CapabilityId : std::uint8_t {
    OpenXrRuntime = 0,
    StereoProjection,
    OpenGles,
    Vulkan,
    ControllerInput,
    HandTracking,
    HandInteraction,
    LocalFloor,
    ViewOrientation,
    Count
};

enum class CapabilityState : std::uint8_t {
    Unknown = 0,
    Detected,
    Implemented,
    Advertised,
    Enabled,
    Available,
    Active,
    Degraded,
    Unavailable
};

enum class CapabilitySource : std::uint8_t {
    None = 0,
    HardwareProbe,
    BuildConfiguration,
    RuntimeEnumeration,
    RuntimeInstance,
    RuntimeSession,
    TrackingHub,
    GraphicsBackend,
    Count
};

enum class CapabilityReason : std::uint16_t {
    None = 0,
    NotProbed,
    HardwareFeatureMissing,
    NotCompiled,
    NotAdvertised,
    NotEnabledByApplication,
    MissingPrerequisite,
    SessionNotCreated,
    SessionNotRunning,
    InputDataStale,
    BackendNotInitialized,
    ProbeFailed,
    ExplicitlyDisabled,
    ActiveEvidence
};

struct CapabilityRecord {
    CapabilityId id = CapabilityId::OpenXrRuntime;
    CapabilityState state = CapabilityState::Unknown;
    CapabilitySource source = CapabilitySource::None;
    CapabilityReason reason = CapabilityReason::NotProbed;
    std::uint32_t version = 0;
    std::uint64_t observed_at_ns = 0;
    std::uint64_t sequence = 0;
    bool verified = false;
};

struct CapabilitySnapshot {
    static constexpr std::size_t kCapabilityCount = static_cast<std::size_t>(CapabilityId::Count);
    static constexpr std::size_t kSourceCount = static_cast<std::size_t>(CapabilitySource::Count);
    std::array<CapabilityRecord, kCapabilityCount> records{};
    std::array<std::array<CapabilityRecord, kSourceCount>, kCapabilityCount> evidence{};
    std::uint64_t sequence = 0;
};

const char* capabilityIdName(CapabilityId id);
const char* capabilityStateName(CapabilityState state);
const char* capabilitySourceName(CapabilitySource source);
const char* capabilityReasonName(CapabilityReason reason);

/**
 * Conservative process-local capability ledger.
 *
 * A record is evidence, not a promise: callers must publish the strongest state
 * they have actually observed. Updates are atomic per snapshot and each accepted
 * publication receives a monotonic sequence. Static hardware facts and dynamic
 * runtime state use distinct sources and timestamps.
 */
class CapabilityRegistry final {
public:
    CapabilityRegistry();

    bool publish(CapabilityId id, CapabilityState state, CapabilitySource source,
                 CapabilityReason reason, std::uint32_t version = 0,
                 std::uint64_t observedAtNs = 0, bool verified = true);
    CapabilityRecord read(CapabilityId id) const;
    CapabilityRecord readEvidence(CapabilityId id, CapabilitySource source) const;
    CapabilitySnapshot snapshot() const;
    void resetDynamic();

private:
    static bool validPublication(CapabilityId id, CapabilityState state,
                                 CapabilitySource source, CapabilityReason reason,
                                 bool verified);
    mutable std::mutex mutex_;
    CapabilitySnapshot snapshot_{};
};

CapabilityRegistry& capabilityRegistry();

} // namespace endxr
