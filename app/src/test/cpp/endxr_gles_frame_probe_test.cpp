#include "endxr_egl_config.hpp"
#include "endxr_egl_draw_target.hpp"
#include "endxr_gles_frame_probe.hpp"

#include <cassert>
#include <iostream>

int main() {
    assert(!endxr::allowFrameSample(30, 0, 1000));
    assert(!endxr::allowFrameSample(31, 1000, 1001));
    assert(endxr::allowFrameSample(30, 1000, 1001));
    assert(endxr::allowFrameSample(120, 1000, 3500));
    assert(!endxr::allowFrameSample(120, 1000, 3501));
    assert(!endxr::allowFrameSample(120, 1000, 999));

    const auto display = eglGetDisplay(EGL_DEFAULT_DISPLAY);
    assert(display != EGL_NO_DISPLAY && eglInitialize(display, nullptr, nullptr));
    assert(eglBindAPI(EGL_OPENGL_ES_API));
    const EGLint wanted[] = {
        EGL_SURFACE_TYPE, EGL_PBUFFER_BIT, EGL_RENDERABLE_TYPE, EGL_OPENGL_ES3_BIT,
        EGL_RED_SIZE, 8, EGL_GREEN_SIZE, 8, EGL_BLUE_SIZE, 8, EGL_ALPHA_SIZE, 8, EGL_NONE
    };
    EGLConfig cfg = nullptr;
    EGLint count = 0;
    assert(eglChooseConfig(display, wanted, &cfg, 1, &count) && count == 1);
    const EGLint pbufferAttrs[] = {EGL_WIDTH, 8, EGL_HEIGHT, 8, EGL_NONE};
    const EGLint ctxAttrs[] = {EGL_CONTEXT_CLIENT_VERSION, 3, EGL_NONE};
    const auto surface = eglCreatePbufferSurface(display, cfg, pbufferAttrs);
    const auto context = eglCreateContext(display, cfg, EGL_NO_CONTEXT, ctxAttrs);
    assert(surface != EGL_NO_SURFACE && context != EGL_NO_CONTEXT);
    assert(eglMakeCurrent(display, surface, surface, context));

    glClearColor(0, 0, 0, 1);
    glClear(GL_COLOR_BUFFER_BIT);
    GLuint pbo = 0;
    glGenBuffers(1, &pbo);
    glBindBuffer(GL_PIXEL_PACK_BUFFER, pbo);
    glBufferData(GL_PIXEL_PACK_BUFFER, 256, nullptr, GL_STREAM_READ);
    glPixelStorei(GL_PACK_ALIGNMENT, 8);
    glPixelStorei(GL_PACK_ROW_LENGTH, 20);
    glPixelStorei(GL_PACK_SKIP_ROWS, 1);
    glPixelStorei(GL_PACK_SKIP_PIXELS, 2);

    using Signal = endxr::SampleSignal;
    {
        endxr::ScopedGlesFrameProbe disabled(false);
        assert(disabled.sample(0, 0, 8, 8) == Signal::Unavailable);
    }
    {
        endxr::ScopedGlesFrameProbe enabled(true);
        assert(enabled.sample(0, 0, 8, 8) == Signal::NearBlack);
        glClearColor(0.7f, 0, 0, 1);
        glClear(GL_COLOR_BUFFER_BIT);
        assert(enabled.sample(0, 0, 8, 8) == Signal::NonBlack);
        const auto validReadBuffer = GL_BACK;
        glReadBuffer(GL_NONE);
        assert(enabled.sample(0, 0, 8, 8) == Signal::Unavailable);
        glReadBuffer(validReadBuffer);

        GLuint texture = 0, source = 0;
        glGenTextures(1, &texture);
        glBindTexture(GL_TEXTURE_2D, texture);
        glTexStorage2D(GL_TEXTURE_2D, 1, GL_RGBA8, 8, 8);
        glGenFramebuffers(1, &source);
        glBindFramebuffer(GL_FRAMEBUFFER, source);
        glFramebufferTexture2D(GL_FRAMEBUFFER, GL_COLOR_ATTACHMENT0, GL_TEXTURE_2D, texture, 0);
        glClearColor(0, 0, 0, 1);
        glClear(GL_COLOR_BUFFER_BIT);
        assert(enabled.sample(0, 0, 8, 8) == Signal::NearBlack);
        glClearColor(0, 0.7f, 0, 1);
        glClear(GL_COLOR_BUFFER_BIT);
        assert(enabled.sample(0, 0, 8, 8) == Signal::NonBlack);
        glBindFramebuffer(GL_DRAW_FRAMEBUFFER, 0);
        glBlitFramebuffer(0, 0, 8, 8, 0, 0, 4, 8, GL_COLOR_BUFFER_BIT, GL_LINEAR);
        glBindFramebuffer(GL_READ_FRAMEBUFFER, 0);
        assert(enabled.sample(0, 0, 4, 8) == Signal::NonBlack);
        glDeleteFramebuffers(1, &source);
        glDeleteTextures(1, &texture);
    }
    GLint actual = 0;
    glGetIntegerv(GL_PIXEL_PACK_BUFFER_BINDING, &actual); assert(actual == GLint(pbo));
    glGetIntegerv(GL_PACK_ALIGNMENT, &actual); assert(actual == 8);
    glGetIntegerv(GL_PACK_ROW_LENGTH, &actual); assert(actual == 20);
    glGetIntegerv(GL_PACK_SKIP_ROWS, &actual); assert(actual == 1);
    glGetIntegerv(GL_PACK_SKIP_PIXELS, &actual); assert(actual == 2);
    assert(glGetError() == GL_NO_ERROR);
    // Distinct caller draw/read bindings mimic an engine using a scratch pbuffer.
    // The larger surrogate target must receive both eyes and leave both bindings intact.
    const EGLint outputAttrs[] = {EGL_WIDTH, 64, EGL_HEIGHT, 32, EGL_NONE};
    const auto output = eglCreatePbufferSurface(display, cfg, outputAttrs);
    const auto callerRead = eglCreatePbufferSurface(display, cfg, pbufferAttrs);
    assert(output != EGL_NO_SURFACE && callerRead != EGL_NO_SURFACE);
    assert(eglMakeCurrent(display, output, output, context));
    glClearColor(0, 0, 0, 1);
    glClear(GL_COLOR_BUFFER_BIT);
    assert(eglMakeCurrent(display, surface, callerRead, context));
    {
        endxr::ScopedEglDrawTarget target;
        assert(!target.bind(display, context, surface));
        assert(!target.bind(display, context, callerRead));
        assert(!target.bind(display, context, EGL_NO_SURFACE));
        assert(target.bind(display, context, output));
        assert(eglGetCurrentSurface(EGL_READ) == output);
        glEnable(GL_SCISSOR_TEST);
        glScissor(0, 0, 32, 32);
        glClearColor(0.9f, 0, 0, 1);
        glClear(GL_COLOR_BUFFER_BIT);
        glScissor(32, 0, 32, 32);
        glClearColor(0, 0.9f, 0, 1);
        glClear(GL_COLOR_BUFFER_BIT);
        glDisable(GL_SCISSOR_TEST);
        assert(target.swap());
    }
    assert(eglGetCurrentSurface(EGL_DRAW) == surface);
    assert(eglGetCurrentSurface(EGL_READ) == callerRead);
    assert(eglGetCurrentContext() == context);
    assert(eglMakeCurrent(display, output, output, context));
    glBindBuffer(GL_PIXEL_PACK_BUFFER, 0);
    glPixelStorei(GL_PACK_ALIGNMENT, 1);
    glPixelStorei(GL_PACK_ROW_LENGTH, 0);
    glPixelStorei(GL_PACK_SKIP_ROWS, 0);
    glPixelStorei(GL_PACK_SKIP_PIXELS, 0);
    std::array<GLubyte, 4> left{}, right{};
    glReadPixels(16, 16, 1, 1, GL_RGBA, GL_UNSIGNED_BYTE, left.data());
    glReadPixels(48, 16, 1, 1, GL_RGBA, GL_UNSIGNED_BYTE, right.data());
    assert(left[0] > 220 && left[1] == 0);
    assert(right[1] > 220 && right[0] == 0);
    assert(eglMakeCurrent(display, surface, surface, context));
    assert(eglDestroySurface(display, callerRead));
    assert(eglDestroySurface(display, output));
    glDeleteBuffers(1, &pbo);
    assert(eglMakeCurrent(display, EGL_NO_SURFACE, EGL_NO_SURFACE, EGL_NO_CONTEXT));
    assert(eglDestroyContext(display, context) && eglDestroySurface(display, surface));
    assert(eglTerminate(display));
    std::cout << "EndXR sparse frame probe: passed.\n";
}
