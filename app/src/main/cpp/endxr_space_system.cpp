#include "endxr_space_system.hpp"

#include <cmath>

namespace endxr {
namespace {
constexpr float kMinimumQuaternionNormSquared = 1.0e-12f;
constexpr float kMaximumPositionMagnitude = 1.0e6f;

bool finite(float value) { return std::isfinite(value); }
SpaceQuaternion normalizeQuaternion(const SpaceQuaternion& q) {
    const float normSquared=q.x*q.x+q.y*q.y+q.z*q.z+q.w*q.w;
    if (!finite(normSquared) || normSquared <= kMinimumQuaternionNormSquared) return {};
    const float inverseNorm=1.0f/std::sqrt(normSquared);
    return {q.x*inverseNorm,q.y*inverseNorm,q.z*inverseNorm,q.w*inverseNorm};
}
SpaceQuaternion multiply(const SpaceQuaternion& a,const SpaceQuaternion& b) {
    return {
        a.w*b.x+a.x*b.w+a.y*b.z-a.z*b.y,
        a.w*b.y-a.x*b.z+a.y*b.w+a.z*b.x,
        a.w*b.z+a.x*b.y-a.y*b.x+a.z*b.w,
        a.w*b.w-a.x*b.x-a.y*b.y-a.z*b.z
    };
}
SpaceVector3 rotate(const SpaceQuaternion& q,const SpaceVector3& v) {
    const SpaceVector3 qv{q.x,q.y,q.z};
    const SpaceVector3 t{
        2.0f*(qv.y*v.z-qv.z*v.y),
        2.0f*(qv.z*v.x-qv.x*v.z),
        2.0f*(qv.x*v.y-qv.y*v.x)
    };
    const SpaceVector3 cross{
        qv.y*t.z-qv.z*t.y,
        qv.z*t.x-qv.x*t.z,
        qv.x*t.y-qv.y*t.x
    };
    return {v.x+q.w*t.x+cross.x,v.y+q.w*t.y+cross.y,v.z+q.w*t.z+cross.z};
}
bool frameInLocal(SpaceReferenceKind kind,bool viewValid,const SpaceQuaternion& view,
                  float eyeHeight,SpacePose* frame) {
    if(frame==nullptr)return false;
    *frame={};
    if(kind==SpaceReferenceKind::View) {
        if(!viewValid)return false;
        frame->orientation=normalizeQuaternion(view);
        const float n=frame->orientation.x*frame->orientation.x+
            frame->orientation.y*frame->orientation.y+
            frame->orientation.z*frame->orientation.z+
            frame->orientation.w*frame->orientation.w;
        return finite(n)&&n>0.5f;
    }
    if(kind==SpaceReferenceKind::Stage) frame->position.y=-eyeHeight;
    return true;
}
} // namespace

bool isValidSpacePose(const SpacePose& pose) {
    const auto bounded=[](float v){return finite(v)&&std::fabs(v)<=kMaximumPositionMagnitude;};
    if(!bounded(pose.position.x)||!bounded(pose.position.y)||!bounded(pose.position.z)||
       !finite(pose.orientation.x)||!finite(pose.orientation.y)||
       !finite(pose.orientation.z)||!finite(pose.orientation.w)) return false;
    const float n=pose.orientation.x*pose.orientation.x+
        pose.orientation.y*pose.orientation.y+pose.orientation.z*pose.orientation.z+
        pose.orientation.w*pose.orientation.w;
    return finite(n)&&n>kMinimumQuaternionNormSquared;
}
bool normalizeSpacePose(const SpacePose& input,SpacePose* output) {
    if(output==nullptr||!isValidSpacePose(input))return false;
    *output=input;
    output->orientation=normalizeQuaternion(input.orientation);
    return true;
}
SpacePose composeSpacePose(const SpacePose& parent,const SpacePose& child) {
    SpacePose p{},c{};
    if(!normalizeSpacePose(parent,&p)||!normalizeSpacePose(child,&c))return {};
    const SpaceVector3 offset=rotate(p.orientation,c.position);
    return {normalizeQuaternion(multiply(p.orientation,c.orientation)),
        {p.position.x+offset.x,p.position.y+offset.y,p.position.z+offset.z}};
}
SpacePose inverseSpacePose(const SpacePose& value) {
    SpacePose p{};
    if(!normalizeSpacePose(value,&p))return {};
    const SpaceQuaternion inverse{-p.orientation.x,-p.orientation.y,-p.orientation.z,p.orientation.w};
    const SpaceVector3 negative{-p.position.x,-p.position.y,-p.position.z};
    return {inverse,rotate(inverse,negative)};
}
bool locateReferenceSpace(
    SpaceReferenceKind objectKind,const SpacePose& objectOffset,
    SpaceReferenceKind baseKind,const SpacePose& baseOffset,
    bool viewOrientationValid,const SpaceQuaternion& viewOrientation,
    float stageEyeHeightMeters,SpacePose* output) {
    if(output==nullptr||!isValidSpacePose(objectOffset)||!isValidSpacePose(baseOffset)||
       !finite(stageEyeHeightMeters)||stageEyeHeightMeters<=0.0f||
       stageEyeHeightMeters>10.0f)return false;
    const bool needsView=objectKind!=baseKind&&
        (objectKind==SpaceReferenceKind::View||baseKind==SpaceReferenceKind::View);
    if(needsView&&!viewOrientationValid)return false;
    SpacePose objectFrame{},baseFrame{};
    if(!frameInLocal(objectKind,viewOrientationValid,viewOrientation,stageEyeHeightMeters,&objectFrame)||
       !frameInLocal(baseKind,viewOrientationValid,viewOrientation,stageEyeHeightMeters,&baseFrame))return false;
    const SpacePose objectInLocal=composeSpacePose(objectFrame,objectOffset);
    const SpacePose baseInLocal=composeSpacePose(baseFrame,baseOffset);
    *output=composeSpacePose(inverseSpacePose(baseInLocal),objectInLocal);
    return isValidSpacePose(*output);
}
} // namespace endxr
