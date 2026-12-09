#include "endxr_capability_registry.hpp"

#include <cassert>
#include <cstdint>
#include <iostream>
#include <string>
#include <thread>
#include <vector>

using namespace endxr;

int main() {
    CapabilityRegistry registry;
    auto initial = registry.snapshot();
    assert(initial.sequence == 0);
    assert(initial.records.size() == static_cast<std::size_t>(CapabilityId::Count));
    for (std::size_t i = 0; i < initial.records.size(); ++i) {
        assert(initial.records[i].id == static_cast<CapabilityId>(i));
        assert(initial.records[i].state == CapabilityState::Unknown);
        assert(!initial.records[i].verified);
    }

    // "Detected" is reserved for actual hardware-probe evidence.
    assert(!registry.publish(CapabilityId::Vulkan, CapabilityState::Detected,
                             CapabilitySource::BuildConfiguration,
                             CapabilityReason::None));
    assert(registry.publish(CapabilityId::Vulkan, CapabilityState::Detected,
                            CapabilitySource::HardwareProbe,
                            CapabilityReason::None, 0x00401000, 100));
    auto vulkan = registry.read(CapabilityId::Vulkan);
    assert(vulkan.state == CapabilityState::Detected);
    assert(vulkan.verified && vulkan.source == CapabilitySource::HardwareProbe);
    assert(registry.publish(CapabilityId::StereoProjection, CapabilityState::Implemented,
                            CapabilitySource::BuildConfiguration,
                            CapabilityReason::None, 1, 105));

    // Hardware detection does not silently imply runtime advertisement.
    assert(registry.read(CapabilityId::Vulkan).state == CapabilityState::Detected);
    assert(registry.publish(CapabilityId::Vulkan, CapabilityState::Unavailable,
                            CapabilitySource::RuntimeEnumeration,
                            CapabilityReason::NotAdvertised, 0, 110));
    assert(registry.read(CapabilityId::Vulkan).state == CapabilityState::Unavailable);
    assert(registry.readEvidence(CapabilityId::Vulkan, CapabilitySource::HardwareProbe).state == CapabilityState::Detected);
    assert(registry.readEvidence(CapabilityId::Vulkan, CapabilitySource::RuntimeEnumeration).state == CapabilityState::Unavailable);

    // Advertised, enabled and active are separate explicit observations.
    assert(registry.publish(CapabilityId::HandTracking, CapabilityState::Advertised,
                            CapabilitySource::RuntimeEnumeration,
                            CapabilityReason::None, 2, 120));
    assert(registry.publish(CapabilityId::HandTracking, CapabilityState::Enabled,
                            CapabilitySource::RuntimeInstance,
                            CapabilityReason::None, 2, 130));
    assert(!registry.publish(CapabilityId::HandTracking, CapabilityState::Active,
                             CapabilitySource::RuntimeInstance,
                             CapabilityReason::ActiveEvidence, 2, 140));
    assert(registry.publish(CapabilityId::HandTracking, CapabilityState::Active,
                            CapabilitySource::TrackingHub,
                            CapabilityReason::ActiveEvidence, 2, 150));
    assert(registry.read(CapabilityId::HandTracking).state == CapabilityState::Active);

    // Out-of-order evidence from the same source cannot roll state backwards.
    assert(!registry.publish(CapabilityId::HandTracking, CapabilityState::Degraded,
                             CapabilitySource::TrackingHub,
                             CapabilityReason::InputDataStale, 2, 149));
    assert(registry.read(CapabilityId::HandTracking).state == CapabilityState::Active);
    // An unordered (zero-timestamp) update cannot bypass a known source clock.
    assert(!registry.publish(CapabilityId::HandTracking, CapabilityState::Degraded,
                             CapabilitySource::TrackingHub,
                             CapabilityReason::InputDataStale, 2, 0));
    assert(registry.read(CapabilityId::HandTracking).state == CapabilityState::Active);

    // A snapshot is coherent and has one global monotonically increasing sequence.
    const auto beforeThreads = registry.snapshot().sequence;
    std::vector<std::thread> writers;
    for (std::uint64_t i = 0; i < 8; ++i) {
        writers.emplace_back([&registry, i] {
            for (std::uint64_t n = 0; n < 100; ++n) {
                registry.publish(CapabilityId::ControllerInput,
                                 (n % 2 == 0) ? CapabilityState::Available : CapabilityState::Degraded,
                                 CapabilitySource::TrackingHub,
                                 (n % 2 == 0) ? CapabilityReason::None : CapabilityReason::InputDataStale,
                                 0, 1000 + i * 100 + n);
            }
        });
    }
    for (auto& writer : writers) writer.join();
    const auto concurrent = registry.snapshot();
    assert(concurrent.sequence > beforeThreads);
    assert(concurrent.records[static_cast<std::size_t>(CapabilityId::ControllerInput)].sequence <=
           concurrent.sequence);

    // Reset clears runtime observations without erasing static hardware facts.
    registry.resetDynamic();
    assert(registry.read(CapabilityId::HandTracking).state == CapabilityState::Unknown);
    assert(registry.read(CapabilityId::ControllerInput).state == CapabilityState::Unknown);
    assert(registry.read(CapabilityId::Vulkan).state == CapabilityState::Detected);
    assert(registry.readEvidence(CapabilityId::Vulkan, CapabilitySource::HardwareProbe).state == CapabilityState::Detected);
    assert(registry.readEvidence(CapabilityId::Vulkan, CapabilitySource::RuntimeEnumeration).state == CapabilityState::Unknown);
    assert(registry.read(CapabilityId::StereoProjection).state == CapabilityState::Implemented);
    assert(registry.read(CapabilityId::StereoProjection).source == CapabilitySource::BuildConfiguration);

    assert(std::string(capabilityIdName(CapabilityId::StereoProjection)) == "stereo_projection");
    assert(std::string(capabilityStateName(CapabilityState::Advertised)) == "advertised");
    std::cout << "EndXR CapabilityRegistry tests passed\n";
    return 0;
}
