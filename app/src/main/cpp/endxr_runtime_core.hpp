#pragma once
#include <cstdint>
#include <mutex>
#include <string>
namespace endxr {
enum class RuntimeState : std::uint8_t { Cold, Initialized, SessionReady, Running, Stopping, Lost };
/** Render dimensions are per-eye dimensions, not combined side-by-side output dimensions. */
struct RuntimeConfig { std::uint32_t width=800; std::uint32_t height=800; std::uint32_t target_fps=30; };
struct FrameTiming { std::uint64_t frame_index=0; std::int64_t predicted_display_time_ns=0; std::int64_t predicted_display_period_ns=0; std::int64_t frame_deadline_ns=0; };
struct RuntimeSnapshot {
    RuntimeState state=RuntimeState::Cold; RuntimeConfig config{};
    std::uint64_t frames_started=0, submitted_frames=0, dropped_frames=0, late_frames=0;
    std::int64_t last_lateness_ns=0; std::string last_error;
};
/** Platform-independent EndXR lifecycle/frame scheduler shared by JNI and each OpenXR session. */
class RuntimeCore final {
public:
    bool initialize(const RuntimeConfig&, std::string* error=nullptr);
    bool createSession(std::string* error=nullptr);
    bool beginSession(std::string* error=nullptr);
    bool waitFrame(std::int64_t monotonic_now_ns, FrameTiming*, std::string* error=nullptr, bool predict_one_period_ahead=false);
    bool beginFrame(std::uint64_t frame_index, std::string* error=nullptr);
    // beginFrame is optional for the legacy JNI facade; the OpenXR frontend always calls it.
    bool endFrame(const FrameTiming&, bool submitted, std::string* error=nullptr);
    bool requestStop(std::string* error=nullptr);
    bool destroySession(std::string* error=nullptr);
    bool markLost(const std::string&, std::string* error=nullptr);
    void shutdown();
    RuntimeSnapshot snapshot() const;
    bool isRunning() const; bool isActive() const; bool isStopping() const;
    bool hasActiveFrame() const; bool hasBegunFrame() const;
private:
    bool failLocked(const char*, std::string*);
    mutable std::mutex mutex_;
    RuntimeState state_=RuntimeState::Cold;
    RuntimeConfig config_{};
    std::uint64_t next_frame_index_=1, frames_started_=0, submitted_frames_=0;
    std::uint64_t dropped_frames_=0, late_frames_=0, active_frame_index_=0;
    bool frame_begun_=false;
    std::int64_t last_predicted_time_ns_=0, active_frame_deadline_ns_=0, last_lateness_ns_=0;
    std::string last_error_;
};
} // namespace endxr
