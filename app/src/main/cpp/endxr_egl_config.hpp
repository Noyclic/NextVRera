#pragma once

#include <EGL/egl.h>

namespace endxr {

struct EglConfigRecovery {
    EGLConfig config = nullptr;
    const char* source = "not_checked";
};

// Compatibility for clients that omit the EGLConfig field. An EGLConfig is
// still required internally: resolve the exact config of the caller's current
// GLES context. Never guess a config or substitute a different context.
inline EglConfigRecovery recoverCurrentGlesEglConfig(EGLDisplay display, EGLContext context) {
    if (display == EGL_NO_DISPLAY || context == EGL_NO_CONTEXT) {
        return {nullptr, "missing_display_or_context"};
    }
    if (eglGetCurrentDisplay() != display || eglGetCurrentContext() != context) {
        return {nullptr, "context_not_current"};
    }

    EGLint clientType = EGL_NONE;
    if (eglQueryContext(display, context, EGL_CONTEXT_CLIENT_TYPE, &clientType) != EGL_TRUE) {
        return {nullptr, "context_client_type_query_failed"};
    }
    if (clientType != EGL_OPENGL_ES_API) {
        return {nullptr, "context_not_opengl_es"};
    }

    EGLint configId = 0;
    if (eglQueryContext(display, context, EGL_CONFIG_ID, &configId) != EGL_TRUE) {
        return {nullptr, "context_config_query_failed"};
    }
    if (configId <= 0) {
        return {nullptr, "context_config_id_invalid"};
    }

    const EGLint attributes[] = {EGL_CONFIG_ID, configId, EGL_NONE};
    EGLConfig config = nullptr;
    EGLint count = 0;
    if (eglChooseConfig(display, attributes, &config, 1, &count) != EGL_TRUE ||
        count != 1 || config == nullptr) {
        return {nullptr, "config_lookup_failed"};
    }

    EGLint actualId = 0;
    if (eglGetConfigAttrib(display, config, EGL_CONFIG_ID, &actualId) != EGL_TRUE ||
        actualId != configId) {
        return {nullptr, "config_id_unverified"};
    }
    return {config, "recovered_from_current_context"};
}

}  // namespace endxr
