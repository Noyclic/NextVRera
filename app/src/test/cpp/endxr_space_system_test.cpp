#include "endxr_space_system.hpp"

#include <cmath>
#include <cstdlib>
#include <iostream>
#include <limits>

namespace {
void expect(bool condition,const char* message){if(!condition){std::cerr<<"FAILED: "<<message<<'\n';std::exit(1);}}
bool near(float a,float b){return std::fabs(a-b)<0.001f;}
using namespace endxr;
void testPoseValidationAndNormalization(){
    SpacePose p{};p.position={1.0f,-2.0f,3.0f};p.orientation={0.0f,0.0f,0.0f,2.0f};
    SpacePose normalized{};
    expect(normalizeSpacePose(p,&normalized),"accept finite non-zero pose");
    expect(near(normalized.orientation.w,1.0f),"normalize non-unit quaternion");
    p.position.x=std::numeric_limits<float>::quiet_NaN();
    expect(!isValidSpacePose(p),"reject non-finite position");
    p.position.x=0.0f;p.orientation={0.0f,0.0f,0.0f,0.0f};
    expect(!isValidSpacePose(p),"reject zero quaternion");
    expect(!normalizeSpacePose({},nullptr),"reject null normalization output");
}
void testCompositionAndInverse(){
    SpacePose parent{};parent.position={1.0f,0.0f,0.0f};
    parent.orientation={0.0f,0.0f,0.70710678f,0.70710678f};
    SpacePose child{};child.position={1.0f,0.0f,0.0f};
    const auto combined=composeSpacePose(parent,child);
    expect(near(combined.position.x,1.0f)&&near(combined.position.y,1.0f),
           "compose rotates child translation into parent frame");
    const auto identity=composeSpacePose(inverseSpacePose(combined),combined);
    expect(near(identity.position.x,0.0f)&&near(identity.position.y,0.0f)&&
           near(identity.orientation.w,1.0f),"inverse and composition recover identity");
}
void testReferenceFrameResolution(){
    SpacePose identity{};
    SpacePose localOffset{};localOffset.position={0.2f,0.0f,-0.5f};
    SpacePose located{};
    expect(locateReferenceSpace(SpaceReferenceKind::Local,localOffset,
        SpaceReferenceKind::Local,identity,false,{},1.65f,&located),
        "same LOCAL frame resolves without head orientation");
    expect(near(located.position.x,0.2f)&&near(located.position.z,-0.5f),
        "same-frame offset remains unchanged");
    expect(!locateReferenceSpace(SpaceReferenceKind::View,identity,
        SpaceReferenceKind::Local,identity,false,{},1.65f,&located),
        "cross-frame VIEW transform requires fresh head orientation");
    SpaceQuaternion yaw{0.0f,0.0f,0.70710678f,0.70710678f};
    expect(locateReferenceSpace(SpaceReferenceKind::View,identity,
        SpaceReferenceKind::Local,identity,true,yaw,1.65f,&located),
        "fresh VIEW orientation resolves cross-frame transform");
    expect(near(located.orientation.z,0.70710678f),
        "VIEW frame orientation is preserved relative to LOCAL");
    expect(locateReferenceSpace(SpaceReferenceKind::Stage,identity,
        SpaceReferenceKind::Local,identity,false,{},1.65f,&located),
        "STAGE floor transform resolves without claiming head tracking");
    expect(near(located.position.y,-1.65f),"STAGE origin uses configured eye-height offset");
    expect(!locateReferenceSpace(SpaceReferenceKind::Local,identity,
        SpaceReferenceKind::Stage,identity,false,{},-1.0f,&located),
        "reject invalid stage eye height");
}
}
int main(){
    testPoseValidationAndNormalization();
    testCompositionAndInverse();
    testReferenceFrameResolution();
    std::cout<<"EndXR SpaceSystem tests passed\n";
    return 0;
}
