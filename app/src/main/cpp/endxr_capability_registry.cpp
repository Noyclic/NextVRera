#include "endxr_capability_registry.hpp"

namespace endxr {
namespace {
constexpr std::size_t indexOf(CapabilityId id) { return static_cast<std::size_t>(id); }
constexpr std::size_t indexOf(CapabilitySource source) { return static_cast<std::size_t>(source); }

bool isDynamic(CapabilitySource source) {
    return source == CapabilitySource::RuntimeEnumeration ||
           source == CapabilitySource::RuntimeInstance ||
           source == CapabilitySource::RuntimeSession ||
           source == CapabilitySource::TrackingHub ||
           source == CapabilitySource::GraphicsBackend;
}
} // namespace

const char* capabilityIdName(CapabilityId id) {
    switch (id) {
        case CapabilityId::OpenXrRuntime: return "openxr_runtime";
        case CapabilityId::StereoProjection: return "stereo_projection";
        case CapabilityId::OpenGles: return "opengles";
        case CapabilityId::Vulkan: return "vulkan";
        case CapabilityId::ControllerInput: return "controller_input";
        case CapabilityId::HandTracking: return "hand_tracking";
        case CapabilityId::HandInteraction: return "hand_interaction";
        case CapabilityId::LocalFloor: return "local_floor";
        case CapabilityId::ViewOrientation: return "view_orientation";
        case CapabilityId::Count: break;
    }
    return "unknown";
}

const char* capabilityStateName(CapabilityState state) {
    switch (state) {
        case CapabilityState::Unknown: return "unknown";
        case CapabilityState::Detected: return "detected";
        case CapabilityState::Implemented: return "implemented";
        case CapabilityState::Advertised: return "advertised";
        case CapabilityState::Enabled: return "enabled";
        case CapabilityState::Available: return "available";
        case CapabilityState::Active: return "active";
        case CapabilityState::Degraded: return "degraded";
        case CapabilityState::Unavailable: return "unavailable";
    }
    return "unknown";
}

const char* capabilitySourceName(CapabilitySource source) {
    switch (source) {
        case CapabilitySource::None: return "none";
        case CapabilitySource::HardwareProbe: return "hardware_probe";
        case CapabilitySource::BuildConfiguration: return "build_configuration";
        case CapabilitySource::RuntimeEnumeration: return "runtime_enumeration";
        case CapabilitySource::RuntimeInstance: return "runtime_instance";
        case CapabilitySource::RuntimeSession: return "runtime_session";
        case CapabilitySource::TrackingHub: return "tracking_hub";
        case CapabilitySource::GraphicsBackend: return "graphics_backend";
        case CapabilitySource::Count: break;
    }
    return "unknown";
}

const char* capabilityReasonName(CapabilityReason reason) {
    switch (reason) {
        case CapabilityReason::None: return "none";
        case CapabilityReason::NotProbed: return "not_probed";
        case CapabilityReason::HardwareFeatureMissing: return "hardware_feature_missing";
        case CapabilityReason::NotCompiled: return "not_compiled";
        case CapabilityReason::NotAdvertised: return "not_advertised";
        case CapabilityReason::NotEnabledByApplication: return "not_enabled_by_application";
        case CapabilityReason::MissingPrerequisite: return "missing_prerequisite";
        case CapabilityReason::SessionNotCreated: return "session_not_created";
        case CapabilityReason::SessionNotRunning: return "session_not_running";
        case CapabilityReason::InputDataStale: return "input_data_stale";
        case CapabilityReason::BackendNotInitialized: return "backend_not_initialized";
        case CapabilityReason::ProbeFailed: return "probe_failed";
        case CapabilityReason::ExplicitlyDisabled: return "explicitly_disabled";
        case CapabilityReason::ActiveEvidence: return "active_evidence";
    }
    return "unknown";
}

CapabilityRegistry::CapabilityRegistry() {
    for (std::size_t i = 0; i < snapshot_.records.size(); ++i) {
        const auto id = static_cast<CapabilityId>(i);
        snapshot_.records[i].id = id;
        for (std::size_t source = 0; source < snapshot_.evidence[i].size(); ++source) {
            snapshot_.evidence[i][source].id = id;
            snapshot_.evidence[i][source].source = static_cast<CapabilitySource>(source);
        }
    }
}

bool CapabilityRegistry::validPublication(
    CapabilityId id, CapabilityState state, CapabilitySource source,
    CapabilityReason reason, bool verified
) {
    if (indexOf(id) >= indexOf(CapabilityId::Count) ||
        source == CapabilitySource::None || indexOf(source) >= indexOf(CapabilitySource::Count)) return false;
    if (state == CapabilityState::Active && !verified) return false;
    if ((state == CapabilityState::Detected && source != CapabilitySource::HardwareProbe) ||
        (state == CapabilityState::Advertised && source != CapabilitySource::RuntimeEnumeration) ||
        (state == CapabilityState::Enabled && source != CapabilitySource::RuntimeInstance) ||
        (state == CapabilityState::Active && source != CapabilitySource::RuntimeSession &&
         source != CapabilitySource::TrackingHub && source != CapabilitySource::GraphicsBackend)) {
        return false;
    }
    if (state == CapabilityState::Unknown && reason == CapabilityReason::None) return false;
    return true;
}

bool CapabilityRegistry::publish(
    CapabilityId id, CapabilityState state, CapabilitySource source,
    CapabilityReason reason, std::uint32_t version,
    std::uint64_t observedAtNs, bool verified
) {
    if (!validPublication(id, state, source, reason, verified)) return false;
    std::lock_guard<std::mutex> lock(mutex_);
    const std::size_t index = indexOf(id);
    CapabilityRecord& evidence = snapshot_.evidence[index][indexOf(source)];
    // A zero timestamp means the caller has no ordering clock. It must not bypass
    // ordering once this source has published a timestamped observation.
    if (evidence.source == source && evidence.observed_at_ns > observedAtNs) return false;
    ++snapshot_.sequence;
    if (snapshot_.sequence == 0) ++snapshot_.sequence;
    const CapabilityRecord accepted{id, state, source, reason, version, observedAtNs, snapshot_.sequence, verified};
    evidence = accepted;
    snapshot_.records[index] = accepted;
    return true;
}

CapabilityRecord CapabilityRegistry::read(CapabilityId id) const {
    std::lock_guard<std::mutex> lock(mutex_);
    if (indexOf(id) >= snapshot_.records.size()) return CapabilityRecord{};
    return snapshot_.records[indexOf(id)];
}

CapabilityRecord CapabilityRegistry::readEvidence(CapabilityId id, CapabilitySource source) const {
    std::lock_guard<std::mutex> lock(mutex_);
    if (indexOf(id) >= snapshot_.evidence.size() || source == CapabilitySource::None ||
        indexOf(source) >= indexOf(CapabilitySource::Count)) return CapabilityRecord{};
    return snapshot_.evidence[indexOf(id)][indexOf(source)];
}

CapabilitySnapshot CapabilityRegistry::snapshot() const {
    std::lock_guard<std::mutex> lock(mutex_);
    return snapshot_;
}

void CapabilityRegistry::resetDynamic() {
    std::lock_guard<std::mutex> lock(mutex_);
    for (std::size_t i = 0; i < snapshot_.evidence.size(); ++i) {
        for (std::size_t source = 0; source < snapshot_.evidence[i].size(); ++source) {
            const auto sourceId = static_cast<CapabilitySource>(source);
            if (isDynamic(sourceId)) {
                auto& record = snapshot_.evidence[i][source];
                record = CapabilityRecord{};
                record.id = static_cast<CapabilityId>(i);
                record.source = sourceId;
            }
        }
        CapabilityRecord summary{};
        summary.id = static_cast<CapabilityId>(i);
        const auto hw = indexOf(CapabilitySource::HardwareProbe);
        const auto build = indexOf(CapabilitySource::BuildConfiguration);
        if (snapshot_.evidence[i][hw].state != CapabilityState::Unknown) summary = snapshot_.evidence[i][hw];
        else if (snapshot_.evidence[i][build].state != CapabilityState::Unknown) summary = snapshot_.evidence[i][build];
        snapshot_.records[i] = summary;
    }
    ++snapshot_.sequence;
    if (snapshot_.sequence == 0) ++snapshot_.sequence;
}

CapabilityRegistry& capabilityRegistry() {
    static CapabilityRegistry registry;
    return registry;
}

} // namespace endxr
