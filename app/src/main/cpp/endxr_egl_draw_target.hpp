#ifndef ENDXR_EGL_DRAW_TARGET_HPP
#define ENDXR_EGL_DRAW_TARGET_HPP

#include <EGL/egl.h>

namespace endxr {

// Switch surfaces on the same context so application swapchain textures stay
// accessible, then restore both original surfaces (they need not be the same).
class ScopedEglDrawTarget {
public:
    ScopedEglDrawTarget() = default;
    ScopedEglDrawTarget(const ScopedEglDrawTarget&) = delete;
    ScopedEglDrawTarget& operator=(const ScopedEglDrawTarget&) = delete;
    ~ScopedEglDrawTarget() { restore(); }

    bool bind(EGLDisplay display, EGLContext context, EGLSurface output) {
        if (bound_ || display == EGL_NO_DISPLAY || context == EGL_NO_CONTEXT ||
            output == EGL_NO_SURFACE || eglGetCurrentDisplay() != display ||
            eglGetCurrentContext() != context) return false;
        draw_ = eglGetCurrentSurface(EGL_DRAW);
        read_ = eglGetCurrentSurface(EGL_READ);
        if (output == draw_ || output == read_) return false;
        if (eglMakeCurrent(display, output, output, context) != EGL_TRUE) {
            eglGetError();
            return false;
        }
        display_ = display;
        context_ = context;
        output_ = output;
        bound_ = true;
        return true;
    }

    bool swap() const {
        if (!bound_ || eglGetCurrentDisplay() != display_ ||
            eglGetCurrentContext() != context_ ||
            eglGetCurrentSurface(EGL_DRAW) != output_) return false;
        if (eglSwapBuffers(display_, output_) == EGL_TRUE) return true;
        eglGetError();
        return false;
    }

    bool restore() {
        if (!bound_) return true;
        bound_ = false;
        if (eglMakeCurrent(display_, draw_, read_, context_) == EGL_TRUE) return true;
        eglGetError();
        return false;
    }

private:
    EGLDisplay display_ = EGL_NO_DISPLAY;
    EGLContext context_ = EGL_NO_CONTEXT;
    EGLSurface draw_ = EGL_NO_SURFACE;
    EGLSurface read_ = EGL_NO_SURFACE;
    EGLSurface output_ = EGL_NO_SURFACE;
    bool bound_ = false;
};

} // namespace endxr
#endif
