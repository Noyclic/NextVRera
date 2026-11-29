#include <jni.h>
#include <dlfcn.h>
#include <array>
#include <sstream>
#include <string>

namespace {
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
}  // namespace

extern "C" JNIEXPORT jstring JNICALL
Java_com_noyclic_literdsp_NativeQnnSymbolProbe_inspectNative(
    JNIEnv* env, jclass /* clazz */, jstring native_library_dir) {
    if (native_library_dir == nullptr) return env->NewStringUTF("nativeSymbolProbe=invalid-input");
    const char* chars = env->GetStringUTFChars(native_library_dir, nullptr);
    if (chars == nullptr) return env->NewStringUTF("nativeSymbolProbe=string-access-failed");
    const std::string directory(chars);
    env->ReleaseStringUTFChars(native_library_dir, chars);

    std::ostringstream output;
    const std::array<const char*, 5> delegate_symbols = {
        "TfLiteQnnDelegateOptionsDefault", "TfLiteQnnDelegateCreate",
        "TfLiteQnnDelegateGetProfilingResult", "TfLiteQnnDelegateClearProfilingResult",
        "TfLiteQnnDelegateDelete"
    };
    const std::array<const char*, 7> profile_symbols = {
        "QnnProfile_create", "QnnProfile_setConfig", "QnnProfile_getEvents",
        "QnnProfile_getSubEvents", "QnnProfile_getEventData",
        "QnnProfile_getExtendedEventData", "QnnProfile_free"
    };
    inspect_library(output, directory, "libQnnTFLiteDelegate.so", delegate_symbols);
    inspect_library(output, directory, "libQnnDsp.so", profile_symbols);
    inspect_library(output, directory, "libQnnSystem.so", profile_symbols);
    return env->NewStringUTF(output.str().c_str());
}
