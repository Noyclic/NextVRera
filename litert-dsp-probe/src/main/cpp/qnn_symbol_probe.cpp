#include <jni.h>
#include <dlfcn.h>

#include <array>
#include <sstream>
#include <string>

namespace {

std::string to_string(JNIEnv* env, jstring value) {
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
               << (error == nullptr ? "unknown" : error) << '\\n';
        return;
    }

    output << "native.library=" << library_name << "; load=ok\\n";
    for (const char* symbol : symbols) {
        dlerror();
        void* address = dlsym(handle, symbol);
        const char* error = dlerror();
        output << "native.symbol=" << library_name << ":" << symbol
               << "; exported=" << ((address != nullptr && error == nullptr) ? "true" : "false");
        if (error != nullptr) output << "; detail=" << error;
        output << '\\n';
    }
    dlclose(handle);
}

}  // namespace

extern "C" JNIEXPORT jstring JNICALL
Java_com_noyclic_literdsp_NativeQnnSymbolInspector_nativeInspect(
    JNIEnv* env, jclass, jstring native_library_dir) {
    const std::string directory = to_string(env, native_library_dir);
    if (directory.empty()) return env->NewStringUTF("nativeSymbolProbe=invalid-input");

    std::ostringstream output;
    const std::array<const char*, 8> delegate_symbols = {
        "tflite_plugin_create_delegate",
        "tflite_plugin_destroy_delegate",
        "TfLiteQnnDelegateOptionsDefault",
        "TfLiteQnnDelegateCreate",
        "TfLiteQnnDelegateGetProfilingResult",
        "TfLiteQnnDelegateClearProfilingResult",
        "TfLiteQnnDelegateDelete",
        "TfLiteQnnDelegateGetApiVersion"
    };
    const std::array<const char*, 7> profile_symbols = {
        "QnnProfile_create",
        "QnnProfile_setConfig",
        "QnnProfile_getEvents",
        "QnnProfile_getSubEvents",
        "QnnProfile_getEventData",
        "QnnProfile_getExtendedEventData",
        "QnnProfile_free"
    };

    inspect_library(output, directory, "libQnnTFLiteDelegate.so", delegate_symbols);
    inspect_library(output, directory, "libQnnDsp.so", profile_symbols);
    inspect_library(output, directory, "libQnnSystem.so", profile_symbols);
    return env->NewStringUTF(output.str().c_str());
}
