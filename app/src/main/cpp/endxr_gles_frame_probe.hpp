#ifndef ENDXR_GLES_FRAME_PROBE_HPP
#define ENDXR_GLES_FRAME_PROBE_HPP

#include <GLES3/gl3.h>

#include <array>
#include <cstdint>

namespace endxr {

// Only a recent positive response from the package-scoped trace provider
// allows a readback. The renderer never blocks on a provider call.
inline bool allowFrameSample(std::uint64_t frame, std::int64_t lastGrantedMs,
                             std::int64_t nowMs) {
    return (frame == 30 || (frame >= 120 && frame % 120 == 0)) &&
        lastGrantedMs > 0 && nowMs >= lastGrantedMs && nowMs - lastGrantedMs <= 2500;
}

enum class SampleSignal { Unavailable, NearBlack, NonBlack };

inline const char* sampleSignalName(SampleSignal signal) {
    switch (signal) {
        case SampleSignal::NearBlack: return "near_black";
        case SampleSignal::NonBlack: return "nonblack";
        default: return "unavailable";
    }
}

// Read only in-memory RGB from a few sparse points. Never retain or export a
// pixel value. Leave the caller's pixel-pack configuration exactly as found.
class ScopedGlesFrameProbe {
public:
    explicit ScopedGlesFrameProbe(bool enabled) : enabled_(enabled) {
        if (!enabled_) return;
        glGetIntegerv(GL_PIXEL_PACK_BUFFER_BINDING, &packBuffer_);
        for (std::size_t i = 0; i < parameters_.size(); ++i) {
            glGetIntegerv(parameters_[i], &saved_[i]);
            glPixelStorei(parameters_[i], i == 0 ? 1 : 0);
        }
        glBindBuffer(GL_PIXEL_PACK_BUFFER, 0);
    }

    ~ScopedGlesFrameProbe() {
        if (!enabled_) return;
        glBindBuffer(GL_PIXEL_PACK_BUFFER, static_cast<GLuint>(packBuffer_));
        for (std::size_t i = 0; i < parameters_.size(); ++i) {
            glPixelStorei(parameters_[i], saved_[i]);
        }
    }

    ScopedGlesFrameProbe(const ScopedGlesFrameProbe&) = delete;
    ScopedGlesFrameProbe& operator=(const ScopedGlesFrameProbe&) = delete;

    SampleSignal sample(GLint x, GLint y, GLsizei width, GLsizei height) const {
        if (!enabled_ || width < 1 || height < 1 ||
            glCheckFramebufferStatus(GL_READ_FRAMEBUFFER) != GL_FRAMEBUFFER_COMPLETE) {
            return SampleSignal::Unavailable;
        }
        GLint readBuffer = GL_NONE;
        glGetIntegerv(GL_READ_BUFFER, &readBuffer);
        if (readBuffer == GL_NONE) return SampleSignal::Unavailable;

        // Centre and four interior points; keep them within the eye rectangle
        // even at 1x1. A sparse dark sample is not proof of an all-black frame.
        constexpr std::array<std::array<unsigned, 2>, 5> positions{{
            {{2, 2}}, {{1, 1}}, {{1, 3}}, {{3, 1}}, {{3, 3}}
        }};
        constexpr std::array<GLubyte, 4> sentinel{{217, 101, 57, 193}};
        for (const auto& pos : positions) {
            auto pixel = sentinel;
            glReadPixels(x + static_cast<GLint>((width - 1LL) * pos[0] / 4),
                         y + static_cast<GLint>((height - 1LL) * pos[1] / 4),
                         1, 1, GL_RGBA, GL_UNSIGNED_BYTE, pixel.data());
            if (pixel == sentinel) return SampleSignal::Unavailable;
            if (pixel[0] > 4 || pixel[1] > 4 || pixel[2] > 4) return SampleSignal::NonBlack;
        }
        return SampleSignal::NearBlack;
    }

private:
    static constexpr std::array<GLenum, 4> parameters_{{
        GL_PACK_ALIGNMENT, GL_PACK_ROW_LENGTH, GL_PACK_SKIP_ROWS, GL_PACK_SKIP_PIXELS
    }};
    std::array<GLint, 4> saved_{};
    GLint packBuffer_ = 0;
    bool enabled_;
};

} // namespace endxr

#endif
