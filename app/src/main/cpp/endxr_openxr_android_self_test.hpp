#pragma once

#include <jni.h>

#include <cstdint>
#include <string>

// Vulkan version is the unsigned Android feature version, or -1 if the feature is
// unlisted and -2 if the declaration could not be queried.
std::string runEndXrOpenXrAndroidSelfTest(JavaVM* vm, jobject activity, std::int64_t vulkanHardwareVersion);
