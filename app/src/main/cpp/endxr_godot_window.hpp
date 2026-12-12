#ifndef ENDXR_GODOT_WINDOW_HPP
#define ENDXR_GODOT_WINDOW_HPP

#include <EGL/egl.h>
#include <android/native_window_jni.h>
#include <jni.h>

#include <chrono>
#include <cstring>

namespace endxr {

// Only the verified Godot GLES view belonging to the caller's own Activity is
// used. Never choose a different SurfaceView, overlay, or application window.
inline ANativeWindow* acquireGodotRenderWindow(JavaVM* vm, jobject activity) {
    JNIEnv* env = nullptr;
    if (vm == nullptr || activity == nullptr ||
        vm->GetEnv(reinterpret_cast<void**>(&env), JNI_VERSION_1_6) != JNI_OK ||
        env == nullptr || env->ExceptionCheck()) return nullptr;
    if (env->PushLocalFrame(20) != JNI_OK) {
        if (env->ExceptionCheck()) env->ExceptionClear();
        return nullptr;
    }
    const auto call = [env](jobject receiver, const char* name, const char* signature) -> jobject {
        if (receiver == nullptr || env->ExceptionCheck()) return nullptr;
        const jclass cls = env->GetObjectClass(receiver);
        if (cls == nullptr || env->ExceptionCheck()) return nullptr;
        const jmethodID method = env->GetMethodID(cls, name, signature);
        if (method == nullptr || env->ExceptionCheck()) return nullptr;
        return env->CallObjectMethod(receiver, method);
    };
    jobject godot = call(activity, "getGodot", "()Lorg/godotengine/godot/Godot;");
    jobject renderView = call(godot, "getRenderView", "()Lorg/godotengine/godot/GodotRenderView;");
    bool isGodotGlView = false;
    if (renderView != nullptr && !env->ExceptionCheck()) {
        auto type = env->GetObjectClass(renderView);
        auto name = static_cast<jstring>(call(type, "getName", "()Ljava/lang/String;"));
        if (name != nullptr && !env->ExceptionCheck()) {
            const char* value = env->GetStringUTFChars(name, nullptr);
            if (value != nullptr) {
                isGodotGlView = std::strcmp(value, "org.godotengine.godot.GodotGLRenderView") == 0;
                env->ReleaseStringUTFChars(name, value);
            }
        }
    }

    ANativeWindow* window = nullptr;
    if (isGodotGlView) {
        jobject view = call(renderView, "getView", "()Landroid/view/SurfaceView;");
        jobject holder = call(view, "getHolder", "()Landroid/view/SurfaceHolder;");
        jobject surface = call(holder, "getSurface", "()Landroid/view/Surface;");
        if (surface != nullptr && !env->ExceptionCheck()) {
            window = ANativeWindow_fromSurface(env, surface);
        }
    }
    if (env->ExceptionCheck()) {
        env->ExceptionClear();  // A missing method or abandoned surface is an optional-path miss.
        if (window != nullptr) ANativeWindow_release(window);
        window = nullptr;
    }
    env->PopLocalFrame(nullptr);
    return window;
}

class GodotWindowOutput {
public:
    GodotWindowOutput() = default;
    GodotWindowOutput(const GodotWindowOutput&) = delete;
    GodotWindowOutput& operator=(const GodotWindowOutput&) = delete;
    ~GodotWindowOutput() { reset(); }

    EGLSurface refresh(EGLDisplay display, EGLConfig config, JavaVM* vm, jobject activity) {
        const auto now = std::chrono::steady_clock::now();
        if (now < nextRefresh_) return surface_;
        nextRefresh_ = now + std::chrono::milliseconds(400);

        ANativeWindow* candidate = acquireGodotRenderWindow(vm, activity);
        if (candidate == window_ && candidate != nullptr && surface_ != EGL_NO_SURFACE) {
            ANativeWindow_release(candidate);
            return surface_;
        }
        reset();
        if (candidate == nullptr) return EGL_NO_SURFACE;

        const EGLSurface surface = eglCreateWindowSurface(display, config, candidate, nullptr);
        if (surface == EGL_NO_SURFACE) {
            eglGetError();
            ANativeWindow_release(candidate);
            return EGL_NO_SURFACE;
        }
        display_ = display;
        window_ = candidate;
        surface_ = surface;
        return surface_;
    }

    void reset() {
        if (surface_ != EGL_NO_SURFACE) {
            if (eglDestroySurface(display_, surface_) != EGL_TRUE) eglGetError();
        }
        if (window_ != nullptr) ANativeWindow_release(window_);
        surface_ = EGL_NO_SURFACE;
        window_ = nullptr;
        display_ = EGL_NO_DISPLAY;
    }

private:
    EGLDisplay display_ = EGL_NO_DISPLAY;
    EGLSurface surface_ = EGL_NO_SURFACE;
    ANativeWindow* window_ = nullptr;
    std::chrono::steady_clock::time_point nextRefresh_{};
};

} // namespace endxr
#endif
