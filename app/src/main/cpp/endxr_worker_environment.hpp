#pragma once

namespace endxr {
enum class WorkerEnvironmentState { Attached, Detached, Unavailable };

// Scoped to a single native worker. Borrow a Java-owned attachment, or attach
// once and release it after the worker's final telemetry flush.
template<class VM, class Env>
class WorkerEnvironment final {
public:
    using Lookup = WorkerEnvironmentState (*)(VM&, Env*&);
    using Attach = bool (*)(VM&, Env*&);
    using Detach = void (*)(VM&);

    WorkerEnvironment(VM& vm, Lookup lookup, Attach attach, Detach detach)
        : vm_(vm), lookup_(lookup), attach_(attach), detach_(detach) {}
    WorkerEnvironment(const WorkerEnvironment&) = delete;
    WorkerEnvironment& operator=(const WorkerEnvironment&) = delete;
    ~WorkerEnvironment() { if (owned_) detach_(vm_); }

    Env* acquire() {
        if (env_ != nullptr) return env_;
        Env* candidate = nullptr;
        switch (lookup_(vm_, candidate)) {
            case WorkerEnvironmentState::Attached:
                env_ = candidate;
                break;
            case WorkerEnvironmentState::Detached:
                if (attach_(vm_, candidate)) {
                    owned_ = true;
                    env_ = candidate;
                }
                break;
            case WorkerEnvironmentState::Unavailable:
                break;
        }
        return env_;
    }

private:
    VM& vm_;
    Lookup lookup_;
    Attach attach_;
    Detach detach_;
    Env* env_ = nullptr;
    bool owned_ = false;
};
} // namespace endxr
