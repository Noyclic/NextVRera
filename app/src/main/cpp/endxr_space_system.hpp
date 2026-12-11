#pragma once

#include <array>

namespace endxr {

enum class SpaceReferenceKind : unsigned char { Local, View, Stage };

struct SpaceVector3 { float x=0.0f, y=0.0f, z=0.0f; };
struct SpaceQuaternion { float x=0.0f, y=0.0f, z=0.0f, w=1.0f; };
struct SpacePose { SpaceQuaternion orientation{}; SpaceVector3 position{}; };

bool isValidSpacePose(const SpacePose& pose);
bool normalizeSpacePose(const SpacePose& input, SpacePose* output);
SpacePose composeSpacePose(const SpacePose& parent, const SpacePose& child);
SpacePose inverseSpacePose(const SpacePose& pose);

// Resolves a reference-space offset into a common LOCAL frame, then expresses
// the object pose relative to the base. VIEW needs a fresh head orientation
// only when converting between distinct reference-frame kinds.
bool locateReferenceSpace(
    SpaceReferenceKind objectKind, const SpacePose& objectOffset,
    SpaceReferenceKind baseKind, const SpacePose& baseOffset,
    bool viewOrientationValid, const SpaceQuaternion& viewOrientation,
    float stageEyeHeightMeters, SpacePose* output);

} // namespace endxr
