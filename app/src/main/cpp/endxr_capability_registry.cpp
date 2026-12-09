#include "endxr_capability_registry.hpp"

namespace endxr {
namespace {
constexpr std::size_t indexOf(CapabilityId id) {
    return static_cast<std::size_t>(id);
}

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

CapabilityRegistry::CapabilityRegistry() {
    for (std::size_t i = 0; i < snapshot_.records.size(); ++i) {
        snapshot_.records[i].id = static_cast<CapabilityId>(i);
    }
}

bool CapabilityRegistry::validPublication(
    CapabilityId id, CapabilityState state, CapabilitySource source,
    CapabilityReason reason, bool verified
) {
    if (indexOf(id) >= indexOf(CapabilityId::Count) ||
        source == CapabilitySource::None) return false;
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
    CapabilityRecord& current = snapshot_.records[index];

    // Do not let an older observation overwrite a newer observation from the
    // same evidence source. Different sources may legitimately report separate
    // layers (e.g. hardware detected vs runtime advertised).
    if (current.source == source && observedAtNs != 0 &&
        current.observed_at_ns > observedAtNs) return false;

    ++snapshot_.sequence;
    if (snapshot_.sequence == 0) ++snapshot_.sequence;
    current = CapabilityRecord{id, state, source, reason, version,
                                observedAtNs, snapshot_.sequence, verified};
    if (source == CapabilitySource::HardwareProbe ||
        source == CapabilitySource::BuildConfiguration) {
        staticFacts_[index] = current;
    }
    return true;
}

CapabilityRecord CapabilityRegistry::read(CapabilityId id) const {
    std::lock_guard<std::mutex> lock(mutex_);
    if (indexOf(id) >= snapshot_.records.size()) return CapabilityRecord{};
    return snapshot_.records[indexOf(id)];
}

CapabilitySnapshot CapabilityRegistry::snapshot() const {
    std::lock_guard<std::mutex> lock(mutex_);
    return snapshot_;
}

void CapabilityRegistry::resetDynamic() {
    std::lock_guard<std::mutex> lock(mutex_);
    for (CapabilityRecord& record : snapshot_.records) {
        if (isDynamic(record.source)) {
            const CapabilityId id = record.id;
            record = hardwareFacts_[indexOf(id)];
            record.id = id;
        }
    }
    ++snapshot_.sequence;
    if (snapshot_.sequence == 0) ++snapshot_.sequence;
}

CapabilityRegistry& capabilityRegistry() {
    static CapabilityRegistry registry;
    return registry;
}

} // namespace endxr
