#if defined(NDEBUG)
#error "This standalone EGL integration test requires assertions."
#endif

#include "endxr_egl_config.hpp"

#include <cassert>
#include <cstring>
#include <iostream>

int main() {
    const EGLDisplay display = eglGetDisplay(EGL_DEFAULT_DISPLAY);
    assert(display != EGL_NO_DISPLAY);
    assert(eglInitialize(display, nullptr, nullptr) == EGL_TRUE);
    assert(eglBindAPI(EGL_OPENGL_ES_API) == EGL_TRUE);
    const EGLint wanted[] = {
        EGL_SURFACE_TYPE, EGL_PBUFFER_BIT,
        EGL_RENDERABLE_TYPE, EGL_OPENGL_ES3_BIT,
        EGL_NONE
    };
    EGLConfig expected = nullptr;
    EGLint configCount = 0;
    assert(eglChooseConfig(display, wanted, &expected, 1, &configCount) == EGL_TRUE);
    assert(configCount > 0 && expected != nullptr);

    const EGLint pbufferAttrs[] = {EGL_WIDTH, 8, EGL_HEIGHT, 8, EGL_NONE};
    const EGLSurface surface = eglCreatePbufferSurface(display, expected, pbufferAttrs);
    const EGLint contextAttrs[] = {EGL_CONTEXT_CLIENT_VERSION, 3, EGL_NONE};
    const EGLContext context = eglCreateContext(display, expected, EGL_NO_CONTEXT, contextAttrs);
    const EGLContext sibling = eglCreateContext(display, expected, EGL_NO_CONTEXT, contextAttrs);
    assert(surface != EGL_NO_SURFACE && context != EGL_NO_CONTEXT && sibling != EGL_NO_CONTEXT);
    assert(eglMakeCurrent(display, surface, surface, context) == EGL_TRUE);

    const auto recovered = endxr::recoverCurrentGlesEglConfig(display, context);
    assert(recovered.config == expected);
    assert(std::strcmp(recovered.source, "recovered_from_current_context") == 0);
    assert(eglGetCurrentContext() == context);
    assert(eglGetCurrentSurface(EGL_DRAW) == surface);
    assert(eglGetCurrentSurface(EGL_READ) == surface);

    const auto other = endxr::recoverCurrentGlesEglConfig(display, sibling);
    assert(other.config == nullptr && std::strcmp(other.source, "context_not_current") == 0);
    const auto nullContext = endxr::recoverCurrentGlesEglConfig(display, EGL_NO_CONTEXT);
    assert(nullContext.config == nullptr);
    assert(std::strcmp(nullContext.source, "missing_display_or_context") == 0);

    const char* extensions = eglQueryString(display, EGL_EXTENSIONS);
    if (extensions != nullptr && std::strstr(extensions, "EGL_KHR_no_config_context") != nullptr &&
        std::strstr(extensions, "EGL_KHR_surfaceless_context") != nullptr) {
        const EGLContext noConfig = eglCreateContext(display, nullptr, EGL_NO_CONTEXT, contextAttrs);
        assert(noConfig != EGL_NO_CONTEXT);
        assert(eglMakeCurrent(display, EGL_NO_SURFACE, EGL_NO_SURFACE, noConfig) == EGL_TRUE);
        const auto unresolvable = endxr::recoverCurrentGlesEglConfig(display, noConfig);
        assert(unresolvable.config == nullptr);
        assert(std::strcmp(unresolvable.source, "context_config_id_invalid") == 0 ||
               std::strcmp(unresolvable.source, "context_config_query_failed") == 0);
        assert(eglMakeCurrent(display, EGL_NO_SURFACE, EGL_NO_SURFACE, EGL_NO_CONTEXT) == EGL_TRUE);
        assert(eglDestroyContext(display, noConfig) == EGL_TRUE);
        std::cout << "Configless context correctly rejected.\n";
    } else {
        std::cout << "Configless EGL test skipped (driver extension not present).\n";
    }

    assert(eglMakeCurrent(display, EGL_NO_SURFACE, EGL_NO_SURFACE, EGL_NO_CONTEXT) == EGL_TRUE);
    assert(endxr::recoverCurrentGlesEglConfig(display, context).config == nullptr);
    assert(eglDestroyContext(display, sibling) == EGL_TRUE);
    assert(eglDestroyContext(display, context) == EGL_TRUE);
    assert(eglDestroySurface(display, surface) == EGL_TRUE);
    assert(eglTerminate(display) == EGL_TRUE);
    std::cout << "EndXR EGLConfig recovery: passed.\n";
}
