#include <jni.h>
#include <dlfcn.h>
#include <array>
#include <cstddef>
#include <cstdint>
#include <mutex>
#include <memory>
#include <sstream>
#include <utility>
#include <string>
#include <unordered_map>

namespace {
struct QnnProfileResult { const uint8_t* buffer; uint32_t buffer_length; };
struct QnnDelegateApiVersion { uint32_t major; uint32_t minor; uint32_t patch; };
static_assert(offsetof(QnnProfileResult, buffer) == 0, "QNN profile buffer ABI mismatch");
static_assert(offsetof(QnnProfileResult, buffer_length) == sizeof(void*), "QNN profile length ABI mismatch");
static_assert(sizeof(QnnProfileResult) ==
              ((sizeof(void*) + sizeof(uint32_t) + alignof(void*) - 1) / alignof(void*)) * alignof(void*),
              "QNN profile result struct size mismatch");
using GetApiVersion = QnnDelegateApiVersion (*)();
using PluginCreate = void* (*)(const char* const*, const char* const*, size_t, void (*)(const char*));
using PluginDestroy = void (*)(void*);
using GetProfileResult = QnnProfileResult (*)(void*);
using ClearProfileResult = void (*)(void*);
struct OptionsStorage {
    std::string backend_type;
    std::string backend_path;
    std::string skeleton_path;
    std::string profiling;
    std::array<const char*, 4> keys;
    std::array<const char*, 4> values;

    OptionsStorage(const std::string& backend, const std::string& skeleton, int level)
        : backend_type("dsp"),
          backend_path(backend),
          skeleton_path(skeleton),
          profiling(std::to_string(level)),
          keys({"backend_type", "library_path", "skel_library_dir", "profiling"}),
          values({backend_type.c_str(), backend_path.c_str(), skeleton_path.c_str(), profiling.c_str()}) {}
};

struct NativeDelegateState {
    void* library_handle;
    void* delegate_handle;
    PluginDestroy destroy;
    GetProfileResult get_profile;
    ClearProfileResult clear_profile;
    std::unique_ptr<OptionsStorage> options;
};
std::mutex g_state_mutex;
std::unordered_map<uintptr_t, NativeDelegateState> g_delegate_states;
std::mutex g_error_mutex;
std::string g_last_error;

void set_last_error(const std::string& value) {
    std::lock_guard<std::mutex> lock(g_error_mutex);
    g_last_error = value;
}
void qnn_report_error(const char* message) {
    set_last_error(message == nullptr ? "QNN external delegate reported an unspecified error." : message);
}
std::string jstring_to_string(JNIEnv* env, jstring value) {
    if (value == nullptr) return {};
    const char* chars = env->GetStringUTFChars(value, nullptr);
    if (chars == nullptr) return {};
    std::string result(chars);
    env->ReleaseStringUTFChars(value, chars);
    return result;
}
template <size_t N>
void inspect_library(std::ostringstream& output, const std::string& directory,
                     const char* library_name, const std::array<const char*, N>& symbols) {
    const std::string path = directory + "/" + library_name;
    dlerror();
    void* handle = dlopen(path.c_str(), RTLD_NOW | RTLD_LOCAL);
    if (handle == nullptr) {
        const char* error = dlerror();
        output << "native.library=" << library_name << "; load=failed; error="
               << (error == nullptr ? "unknown" : error) << '\n';
        return;
    }
    output << "native.library=" << library_name << "; load=ok\n";
    for (const char* symbol : symbols) {
        dlerror();
        void* address = dlsym(handle, symbol);
        const char* error = dlerror();
        output << "native.symbol=" << library_name << ":" << symbol
               << "; exported=" << ((address != nullptr && error == nullptr) ? "true" : "false");
        if (error != nullptr) output << "; detail=" << error;
        output << '\n';
    }
    dlclose(handle);
}
}

extern "C" JNIEXPORT jstring JNICALL
Java_com_noyclic_literdsp_NativeQnnExternalDelegate_nativeInspect(
    JNIEnv* env, jclass, jstring native_library_dir) {
    const std::string directory = jstring_to_string(env, native_library_dir);
    if (directory.empty()) return env->NewStringUTF("nativeSymbolProbe=invalid-input");
    std::ostringstream output;
    const std::array<const char*, 7> delegate_symbols = {
        "tflite_plugin_create_delegate", "tflite_plugin_destroy_delegate",
        "TfLiteQnnDelegateOptionsDefault", "TfLiteQnnDelegateCreate",
        "TfLiteQnnDelegateGetProfilingResult", "TfLiteQnnDelegateClearProfilingResult",
        "TfLiteQnnDelegateDelete", "TfLiteQnnDelegateGetApiVersion"
    };
    const std::array<const char*, 7> profile_symbols = {
        "QnnProfile_create", "QnnProfile_setConfig", "QnnProfile_getEvents",
        "QnnProfile_getSubEvents", "QnnProfile_getEventData",
        "QnnProfile_getExtendedEventData", "QnnProfile_free"
    };
    inspect_library(output, directory, "libQnnTFLiteDelegate.so", delegate_symbols);
    {
        const std::string delegate_path = directory + "/libQnnTFLiteDelegate.so";
        void* delegate_library = dlopen(delegate_path.c_str(), RTLD_NOW | RTLD_LOCAL);
        if (delegate_library == nullptr) {
            const char* error = dlerror();
            output << "qnn.delegateApiVersion=unavailable; "
                   << (error == nullptr ? "unknown linker error" : error) << '\\n';
        } else {
            dlerror();
            auto get_api_version = reinterpret_cast<GetApiVersion>(
                dlsym(delegate_library, "TfLiteQnnDelegateGetApiVersion"));
            const char* error = dlerror();
            if (get_api_version == nullptr || error != nullptr) {
                output << "qnn.delegateApiVersion=unavailable; "
                       << (error == nullptr ? "symbol not exported" : error) << '\\n';
            } else {
                const QnnDelegateApiVersion version = get_api_version();
                output << "qnn.delegateApiVersion=" << version.major << '.'
                       << version.minor << '.' << version.patch << '\\n';
            }
            dlclose(delegate_library);
        }
    }
    inspect_library(output, directory, "libQnnDsp.so", profile_symbols);
    inspect_library(output, directory, "libQnnSystem.so", profile_symbols);
    return env->NewStringUTF(output.str().c_str());
}

extern "C" JNIEXPORT jlong JNICALL
Java_com_noyclic_literdsp_NativeQnnExternalDelegate_nativeCreateDelegate(
    JNIEnv* env, jclass, jstring delegate_library_path, jstring backend_library_path,
    jstring skeleton_directory, jint profiling_level) {
    const std::string delegate_path = jstring_to_string(env, delegate_library_path);
    const std::string backend_path = jstring_to_string(env, backend_library_path);
    const std::string skeleton_path = jstring_to_string(env, skeleton_directory);
    if (delegate_path.empty() || backend_path.empty() || skeleton_path.empty()) {
        set_last_error("QNN external delegate requires non-empty delegate, backend and skeleton paths.");
        return 0;
    }
    if (profiling_level < 0 || profiling_level > 2) {
        set_last_error("Unsupported QNN profiling level; expected 0, 1 or 2.");
        return 0;
    }
    set_last_error("");
    dlerror();
    void* library = dlopen(delegate_path.c_str(), RTLD_NOW | RTLD_LOCAL);
    if (library == nullptr) {
        const char* error = dlerror();
        set_last_error(std::string("Could not load libQnnTFLiteDelegate.so: ") +
                       (error == nullptr ? "unknown linker error" : error));
        return 0;
    }
    dlerror();
    auto create = reinterpret_cast<PluginCreate>(dlsym(library, "tflite_plugin_create_delegate"));
    const char* error_text = dlerror();
    const std::string create_error = error_text == nullptr ? "" : error_text;
    dlerror();
    auto destroy = reinterpret_cast<PluginDestroy>(dlsym(library, "tflite_plugin_destroy_delegate"));
    error_text = dlerror();
    const std::string destroy_error = error_text == nullptr ? "" : error_text;
    dlerror();
    auto get_profile = reinterpret_cast<GetProfileResult>(dlsym(library, "TfLiteQnnDelegateGetProfilingResult"));
    error_text = dlerror();
    const std::string profile_error = error_text == nullptr ? "" : error_text;
    dlerror();
    auto clear_profile = reinterpret_cast<ClearProfileResult>(dlsym(library, "TfLiteQnnDelegateClearProfilingResult"));
    error_text = dlerror();
    const std::string clear_error = error_text == nullptr ? "" : error_text;

    if (create == nullptr || !create_error.empty() || destroy == nullptr || !destroy_error.empty() ||
        get_profile == nullptr || !profile_error.empty() || clear_profile == nullptr || !clear_error.empty()) {
        std::ostringstream message;
        message << "QNN per-op profiling symbols are incomplete.";
        if (!create_error.empty()) message << " create=" << create_error;
        if (!destroy_error.empty()) message << " destroy=" << destroy_error;
        if (!profile_error.empty()) message << " getProfile=" << profile_error;
        if (!clear_error.empty()) message << " clearProfile=" << clear_error;
        set_last_error(message.str());
        dlclose(library);
        return 0;
    }

    // Retain option storage until delegate destruction in case the vendor plugin
    // keeps pointers to parsed path strings after its create call returns.
    auto options = std::make_unique<OptionsStorage>(backend_path, skeleton_path, profiling_level);
    void* delegate = create(options->keys.data(), options->values.data(), options->keys.size(), qnn_report_error);
    if (delegate == nullptr) {
        std::lock_guard<std::mutex> lock(g_error_mutex);
        if (g_last_error.empty()) g_last_error = "tflite_plugin_create_delegate returned null without a diagnostic.";
        dlclose(library);
        return 0;
    }
    const uintptr_t key = reinterpret_cast<uintptr_t>(delegate);
    {
        std::lock_guard<std::mutex> lock(g_state_mutex);
        const auto inserted = g_delegate_states.emplace(
            key, NativeDelegateState{library, delegate, destroy, get_profile, clear_profile, std::move(options)});
        if (!inserted.second) {
            destroy(delegate);
            dlclose(library);
            set_last_error("QNN delegate pointer was already registered in the native handle map.");
            return 0;
        }
    }
    return static_cast<jlong>(key);
}

extern "C" JNIEXPORT jstring JNICALL
Java_com_noyclic_literdsp_NativeQnnExternalDelegate_nativeGetLastError(JNIEnv* env, jclass) {
    std::lock_guard<std::mutex> lock(g_error_mutex);
    return env->NewStringUTF(g_last_error.c_str());
}

extern "C" JNIEXPORT jbyteArray JNICALL
Java_com_noyclic_literdsp_NativeQnnExternalDelegate_nativeGetProfilingResult(
    JNIEnv* env, jclass, jlong delegate_handle) {
    std::lock_guard<std::mutex> lock(g_state_mutex);
    const auto found = g_delegate_states.find(static_cast<uintptr_t>(delegate_handle));
    if (found == g_delegate_states.end()) return nullptr;
    const QnnProfileResult result = found->second.get_profile(found->second.delegate_handle);
    constexpr uint32_t kMaxProfileBytes = 32U * 1024U * 1024U;
    if (result.buffer == nullptr || result.buffer_length == 0) return env->NewByteArray(0);
    if (result.buffer_length > kMaxProfileBytes) {
        set_last_error("QNN profiling result exceeds the 32 MiB diagnostic safety limit.");
        return nullptr;
    }
    jbyteArray bytes = env->NewByteArray(static_cast<jsize>(result.buffer_length));
    if (bytes == nullptr) return nullptr;
    env->SetByteArrayRegion(bytes, 0, static_cast<jsize>(result.buffer_length),
                            reinterpret_cast<const jbyte*>(result.buffer));
    return bytes;
}

extern "C" JNIEXPORT void JNICALL
Java_com_noyclic_literdsp_NativeQnnExternalDelegate_nativeClearProfilingResult(
    JNIEnv*, jclass, jlong delegate_handle) {
    std::lock_guard<std::mutex> lock(g_state_mutex);
    const auto found = g_delegate_states.find(static_cast<uintptr_t>(delegate_handle));
    if (found != g_delegate_states.end()) found->second.clear_profile(found->second.delegate_handle);
}

extern "C" JNIEXPORT void JNICALL
Java_com_noyclic_literdsp_NativeQnnExternalDelegate_nativeDestroyQnnDelegate(
    JNIEnv*, jclass, jlong delegate_handle) {
    NativeDelegateState state{};
    bool found_state = false;
    {
        std::lock_guard<std::mutex> lock(g_state_mutex);
        const auto found = g_delegate_states.find(static_cast<uintptr_t>(delegate_handle));
        if (found != g_delegate_states.end()) {
            state = std::move(found->second);
            g_delegate_states.erase(found);
            found_state = true;
        }
    }
    if (!found_state) return;
    state.destroy(state.delegate_handle);
    dlclose(state.library_handle);
}
