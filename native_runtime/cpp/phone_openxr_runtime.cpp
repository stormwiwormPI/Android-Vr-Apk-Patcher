// XR Patcher Hybrid Android OpenXR 1.0/1.1 Loader & In-Process Phone VR Runtime
//
// Architecture:
// 1. On Meta Quest / Horizon OS or phones with a system OpenXR runtime (e.g. Monado),
//    delegates 100% transparently to the APK's preserved original loader (`libopenxr_orignl.so`).
// 2. On standard Android phones with no OpenXR runtime installed (where `libopenxr_orignl.so`
//    returns XR_ERROR_RUNTIME_UNAVAILABLE), activates an in-process OpenXR 1.0/1.1 GLES3 runtime:
//    - Curved Side-by-Side Stereo VR compositor (Brown-Conrady barrel distortion + CA fix)
//    - Hardware Gyroscope / Game Rotation Vector 6DoF neck-model head tracking
//    - Dual Left & Right Hand Tracking (26 joints + XR_FB_hand_tracking_aim + Pinch = Trigger Click)
//    - Supports GL_TEXTURE_2D and GL_TEXTURE_2D_ARRAY (multiview) swapchains for NativeActivity,
//      Unity OpenXR, Unreal OpenXR, and Godot OpenXR apps.

#define XR_USE_PLATFORM_ANDROID 1
#define XR_USE_GRAPHICS_API_OPENGL_ES 1
#define XR_USE_TIMESPEC 1
#define XR_EXPORT __attribute__((visibility("default")))

#include <jni.h>
#include <EGL/egl.h>
#include <GLES3/gl3.h>
#include <android/asset_manager.h>
#include <android/asset_manager_jni.h>
#include <android/log.h>
#include <android/looper.h>
#include <android/native_window.h>
#include <android/native_window_jni.h>
#include <android/sensor.h>

#include <openxr/openxr.h>
#include <openxr/openxr_platform.h>

#include <dlfcn.h>
#include <math.h>
#include <pthread.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <time.h>

#include <algorithm>
#include <atomic>
#include <deque>
#include <mutex>
#include <string>
#include <unordered_map>
#include <vector>

#define LOG_TAG "XRPatcherOpenXR"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, LOG_TAG, __VA_ARGS__)
#define LOGW(...) __android_log_print(ANDROID_LOG_WARN, LOG_TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, __VA_ARGS__)

#ifndef GL_SRGB8_ALPHA8
#define GL_SRGB8_ALPHA8 0x8C43
#endif
#ifndef GL_RGBA16F
#define GL_RGBA16F 0x881A
#endif
#ifndef GL_DEPTH_COMPONENT24
#define GL_DEPTH_COMPONENT24 0x81A6
#endif
#ifndef GL_DEPTH24_STENCIL8
#define GL_DEPTH24_STENCIL8 0x88F0
#endif
#ifndef GL_DEPTH_COMPONENT32F
#define GL_DEPTH_COMPONENT32F 0x8CAC
#endif

namespace {

constexpr float kPi = 3.14159265358979323846f;
constexpr float kDegToRad = kPi / 180.0f;
constexpr float kStandingEyeHeight = 1.60f;
constexpr int64_t kFrameDurationNs = 16666667LL; // 60 Hz

// ---------- Math Helpers ----------

struct Vec3 {
    float x, y, z;
};

struct Quat {
    float x, y, z, w;
};

static Quat quatIdentity() { return {0.0f, 0.0f, 0.0f, 1.0f}; }

static Quat quatNormalize(Quat q) {
    float len = sqrtf(q.x * q.x + q.y * q.y + q.z * q.z + q.w * q.w);
    if (len < 1e-6f) return quatIdentity();
    float inv = 1.0f / len;
    return {q.x * inv, q.y * inv, q.z * inv, q.w * inv};
}

static Quat quatMul(Quat a, Quat b) {
    return {
        a.w * b.x + a.x * b.w + a.y * b.z - a.z * b.y,
        a.w * b.y - a.x * b.z + a.y * b.w + a.z * b.x,
        a.w * b.z + a.x * b.y - a.y * b.x + a.z * b.w,
        a.w * b.w - a.x * b.x - a.y * b.y - a.z * b.z,
    };
}

static Quat quatConj(Quat q) { return {-q.x, -q.y, -q.z, q.w}; }

static Quat quatFromAxisAngle(float ax, float ay, float az, float rad) {
    float half = rad * 0.5f;
    float s = sinf(half);
    return quatNormalize({ax * s, ay * s, az * s, cosf(half)});
}

static Vec3 quatRotate(Quat q, Vec3 v) {
    float tx = 2.0f * (q.y * v.z - q.z * v.y);
    float ty = 2.0f * (q.z * v.x - q.x * v.z);
    float tz = 2.0f * (q.x * v.y - q.y * v.x);
    return {
        v.x + q.w * tx + (q.y * tz - q.z * ty),
        v.y + q.w * ty + (q.z * tx - q.x * tz),
        v.z + q.w * tz + (q.x * ty - q.y * tx),
    };
}

static XrPosef poseMul(const XrPosef& a, const XrPosef& b) {
    Quat qa{a.orientation.x, a.orientation.y, a.orientation.z, a.orientation.w};
    Quat qb{b.orientation.x, b.orientation.y, b.orientation.z, b.orientation.w};
    Quat qr = quatNormalize(quatMul(qa, qb));
    Vec3 pb = quatRotate(qa, {b.position.x, b.position.y, b.position.z});
    return {
        {qr.x, qr.y, qr.z, qr.w},
        {a.position.x + pb.x, a.position.y + pb.y, a.position.z + pb.z},
    };
}

static XrPosef poseInverse(const XrPosef& p) {
    Quat q = quatConj(quatNormalize({p.orientation.x, p.orientation.y, p.orientation.z, p.orientation.w}));
    Vec3 invPos = quatRotate(q, {-p.position.x, -p.position.y, -p.position.z});
    return {{q.x, q.y, q.z, q.w}, {invPos.x, invPos.y, invPos.z}};
}

static int64_t nowNs() {
    struct timespec ts {};
    clock_gettime(CLOCK_MONOTONIC, &ts);
    return (int64_t)ts.tv_sec * 1000000000LL + (int64_t)ts.tv_nsec;
}

// ---------- Profile Configuration (parsed from assets/openxr_patch/vr_profile.json) ----------

struct VrProfile {
    float k1 = 0.24f;
    float k2 = 0.18f;
    float ipdMm = 63.0f;
    float fovDeg = 96.0f;
    float gyroSensitivity = 1.0f;
    bool chromaticFix = true;
    bool enableSplitScreen = true;
    bool dualHandControllers = true;
    bool pinchIsTriggerClick = true;
};

static bool extractJsonFloat(const std::string& json, const char* key, float* out) {
    std::string needle = std::string("\"") + key + "\"";
    size_t pos = json.find(needle);
    if (pos == std::string::npos) return false;
    pos = json.find(':', pos + needle.size());
    if (pos == std::string::npos) return false;
    const char* start = json.c_str() + pos + 1;
    char* end = nullptr;
    float val = strtof(start, &end);
    if (end == start) return false;
    *out = val;
    return true;
}

static bool extractJsonBool(const std::string& json, const char* key, bool* out) {
    std::string needle = std::string("\"") + key + "\"";
    size_t pos = json.find(needle);
    if (pos == std::string::npos) return false;
    pos = json.find(':', pos + needle.size());
    if (pos == std::string::npos) return false;
    while (pos + 1 < json.size() && (json[pos + 1] == ' ' || json[pos + 1] == '\t')) pos++;
    if (json.compare(pos + 1, 4, "true") == 0) {
        *out = true;
        return true;
    }
    if (json.compare(pos + 1, 5, "false") == 0) {
        *out = false;
        return true;
    }
    return false;
}

// ---------- Hybrid Original Loader Forwarding State ----------

static std::mutex g_origMutex;
static void* g_origHandle = nullptr;
static bool g_origSearched = false;
static std::atomic<bool> g_useOrigRuntime{false};
static std::atomic<bool> g_phoneRuntimeActive{false};
static PFN_xrGetInstanceProcAddr g_origGetInstanceProcAddr = nullptr;
static XrInstance g_origInstance = XR_NULL_HANDLE;

static void ensureOrigLoadedLocked() {
    if (g_origSearched) return;
    g_origSearched = true;

    // Locate sibling libopenxr_orignl.so next to our own .so first
    Dl_info dli {};
    if (dladdr((void*)&xrCreateInstance, &dli) && dli.dli_fname) {
        std::string selfPath(dli.dli_fname);
        size_t slash = selfPath.find_last_of('/');
        if (slash != std::string::npos) {
            std::string sibling = selfPath.substr(0, slash + 1) + "libopenxr_orignl.so";
            g_origHandle = dlopen(sibling.c_str(), RTLD_NOW | RTLD_LOCAL);
            if (g_origHandle) {
                LOGI("Loaded sibling original loader: %s", sibling.c_str());
            }
        }
    }
    if (!g_origHandle) {
        g_origHandle = dlopen("libopenxr_orignl.so", RTLD_NOW | RTLD_LOCAL);
        if (g_origHandle) {
            LOGI("Loaded original loader via namespace: libopenxr_orignl.so");
        }
    }
    if (g_origHandle) {
        void* sym = dlsym(g_origHandle, "xrGetInstanceProcAddr");
        if (sym && sym != (void*)&xrGetInstanceProcAddr) {
            g_origGetInstanceProcAddr = (PFN_xrGetInstanceProcAddr)sym;
        } else {
            LOGW("Original loader symbol collided with self; disabling passthrough");
            g_origHandle = nullptr;
            g_origGetInstanceProcAddr = nullptr;
        }
    }
}

static void* resolveOrigProc(XrInstance instance, const char* name, void* selfAddr) {
    std::lock_guard<std::mutex> lock(g_origMutex);
    ensureOrigLoadedLocked();
    if (!g_origHandle) return nullptr;
    if (g_origGetInstanceProcAddr) {
        PFN_xrVoidFunction fn = nullptr;
        if (XR_SUCCEEDED(g_origGetInstanceProcAddr(instance, name, &fn)) && fn && (void*)fn != selfAddr) {
            return (void*)fn;
        }
    }
    void* sym = dlsym(g_origHandle, name);
    if (sym == selfAddr) return nullptr;
    return sym;
}

static void* resolveOrigSymbol(const char* name, void* selfAddr) {
    return resolveOrigProc(g_origInstance, name, selfAddr);
}

// ---------- Phone OpenXR Runtime State ----------

struct SwapchainObj {
    XrSwapchainCreateInfo info {};
    std::vector<GLuint> textures;
    uint32_t nextAcquire = 0;
    uint32_t lastAcquired = 0;
    uint32_t lastReleased = 0;
    bool hasReleased = false;
    bool isArray = false;
    bool isCubemap = false;
    bool isSrgb = false;
};

enum class SpaceKind {
    REFERENCE,
    ACTION,
};

struct SpaceObj {
    SpaceKind kind = SpaceKind::REFERENCE;
    XrReferenceSpaceType refType = XR_REFERENCE_SPACE_TYPE_LOCAL;
    XrAction action = XR_NULL_HANDLE;
    XrPath subactionPath = XR_NULL_PATH;
    XrPosef poseInSpace {{0, 0, 0, 1}, {0, 0, 0}};
};

struct ActionSetObj {
    std::string name;
    std::string localizedName;
    uint32_t priority = 0;
};

struct ActionObj {
    XrActionSet set = XR_NULL_HANDLE;
    std::string name;
    std::string localizedName;
    XrActionType type = XR_ACTION_TYPE_BOOLEAN_INPUT;
    std::vector<XrPath> subactionPaths;
    // Bound full path strings (e.g. "/user/hand/left/input/trigger/value")
    std::vector<std::string> boundPaths;
    bool prevBoolLeft = false;
    bool prevBoolRight = false;
    float prevFloatLeft = 0.0f;
    float prevFloatRight = 0.0f;
};

struct HandTrackerObj {
    XrHandEXT hand = XR_HAND_LEFT_EXT;
};

struct HandTouchState {
    bool leftActive = false;
    bool leftHasPose = false;
    float leftNormX = 0.0f;
    float leftNormY = 0.0f;
    float leftNormZ = 0.0f;
    bool leftPinch = false;
    bool leftGrip = false;
    bool rightActive = false;
    bool rightHasPose = false;
    float rightNormX = 0.0f;
    float rightNormY = 0.0f;
    float rightNormZ = 0.0f;
    bool rightPinch = false;
    bool rightGrip = false;
    float dragYawRad = 0.0f;
    float dragPitchRad = 0.0f;
};

static JavaVM* g_vm = nullptr;
static jobject g_appContext = nullptr;
static VrProfile g_profile {};

static std::mutex g_stateMutex;
static bool g_instanceCreated = false;
static bool g_sessionCreated = false;
static bool g_sessionRunning = false;
static XrSessionState g_sessionState = XR_SESSION_STATE_UNKNOWN;
static std::deque<XrEventDataBuffer> g_eventQueue;

// Path registry
static std::vector<std::string> g_paths;
static std::unordered_map<std::string, XrPath> g_pathToId;

// Active OpenXR objects
static std::vector<SwapchainObj*> g_swapchains;
static std::vector<SpaceObj*> g_spaces;
static std::vector<ActionSetObj*> g_actionSets;
static std::vector<ActionObj*> g_actions;
static std::vector<HandTrackerObj*> g_handTrackers;
static std::unordered_map<std::string, XrPath> g_currentInteractionProfiles;

// Head tracking & hand input state
static std::mutex g_sensorMutex;
static Quat g_headQuat = {0, 0, 0, 1};
static bool g_hasHardwareGyro = false;
static bool g_yawInitialized = false;
static float g_initialYawRad = 0.0f;
static std::atomic<bool> g_sensorThreadRunning{false};
static pthread_t g_sensorThread {};
static HandTouchState g_handTouch {};

// Overlay ANativeWindow & GLES3 Stereo Compositor
static std::mutex g_windowMutex;
static ANativeWindow* g_nativeWindow = nullptr;
static int g_surfaceWidth = 1920;
static int g_surfaceHeight = 1080;
static bool g_windowDirty = false;

static EGLDisplay g_appEglDisplay = EGL_NO_DISPLAY;
static EGLConfig g_appEglConfig = nullptr;
static EGLContext g_appEglContext = EGL_NO_CONTEXT;

static EGLConfig g_compEglConfig = nullptr;
static EGLContext g_compEglContext = EGL_NO_CONTEXT;
static EGLSurface g_compEglSurface = EGL_NO_SURFACE;
static bool g_compUsingAppContext = false;
static GLuint g_prog2D = 0;
static GLuint g_progArray = 0;
static GLuint g_compVao = 0;
static int64_t g_lastFrameTimeNs = 0;

// ---------- Supported Extensions for Phone Runtime (Controllers-Only, NO 3D hand mesh) ----------

static const XrExtensionProperties kPhoneExtensions[] = {
    {XR_TYPE_EXTENSION_PROPERTIES, nullptr, XR_KHR_LOADER_INIT_EXTENSION_NAME, 2},
    {XR_TYPE_EXTENSION_PROPERTIES, nullptr, XR_KHR_LOADER_INIT_ANDROID_EXTENSION_NAME, 1},
    {XR_TYPE_EXTENSION_PROPERTIES, nullptr, XR_KHR_ANDROID_CREATE_INSTANCE_EXTENSION_NAME, 3},
    {XR_TYPE_EXTENSION_PROPERTIES, nullptr, XR_KHR_OPENGL_ES_ENABLE_EXTENSION_NAME, 8},
    {XR_TYPE_EXTENSION_PROPERTIES, nullptr, XR_KHR_ANDROID_THREAD_SETTINGS_EXTENSION_NAME, 5},
    {XR_TYPE_EXTENSION_PROPERTIES, nullptr, XR_KHR_CONVERT_TIMESPEC_TIME_EXTENSION_NAME, 1},
    {XR_TYPE_EXTENSION_PROPERTIES, nullptr, XR_KHR_VISIBILITY_MASK_EXTENSION_NAME, 2},
    {XR_TYPE_EXTENSION_PROPERTIES, nullptr, XR_EXT_LOCAL_FLOOR_EXTENSION_NAME, 1},
    {XR_TYPE_EXTENSION_PROPERTIES, nullptr, XR_EXT_PERFORMANCE_SETTINGS_EXTENSION_NAME, 4},
    {XR_TYPE_EXTENSION_PROPERTIES, nullptr, XR_EXT_DEBUG_UTILS_EXTENSION_NAME, 4},
    {XR_TYPE_EXTENSION_PROPERTIES, nullptr, XR_OCULUS_ANDROID_SESSION_STATE_ENABLE_EXTENSION_NAME, 1},
    {XR_TYPE_EXTENSION_PROPERTIES, nullptr, XR_FB_DISPLAY_REFRESH_RATE_EXTENSION_NAME, 1},
    {XR_TYPE_EXTENSION_PROPERTIES, nullptr, XR_FB_COLOR_SPACE_EXTENSION_NAME, 3},
    {XR_TYPE_EXTENSION_PROPERTIES, nullptr, XR_FB_SWAPCHAIN_UPDATE_STATE_EXTENSION_NAME, 3},
    {XR_TYPE_EXTENSION_PROPERTIES, nullptr, XR_FB_SWAPCHAIN_UPDATE_STATE_OPENGL_ES_EXTENSION_NAME, 1},
    {XR_TYPE_EXTENSION_PROPERTIES, nullptr, XR_FB_FOVEATION_EXTENSION_NAME, 1},
    {XR_TYPE_EXTENSION_PROPERTIES, nullptr, XR_FB_FOVEATION_CONFIGURATION_EXTENSION_NAME, 1},
    {XR_TYPE_EXTENSION_PROPERTIES, nullptr, XR_FB_PASSTHROUGH_EXTENSION_NAME, 4},
    {XR_TYPE_EXTENSION_PROPERTIES, nullptr, XR_FB_COMPOSITION_LAYER_SETTINGS_EXTENSION_NAME, 1},
    {XR_TYPE_EXTENSION_PROPERTIES, nullptr, XR_FB_COMPOSITION_LAYER_ALPHA_BLEND_EXTENSION_NAME, 2},
    {XR_TYPE_EXTENSION_PROPERTIES, nullptr, XR_FB_COMPOSITION_LAYER_IMAGE_LAYOUT_EXTENSION_NAME, 1},
    {XR_TYPE_EXTENSION_PROPERTIES, nullptr, XR_FB_COMPOSITION_LAYER_SECURE_CONTENT_EXTENSION_NAME, 1},
    {XR_TYPE_EXTENSION_PROPERTIES, nullptr, XR_FB_SPACE_WARP_EXTENSION_NAME, 2},
    {XR_TYPE_EXTENSION_PROPERTIES, nullptr, XR_FB_TOUCH_CONTROLLER_PRO_EXTENSION_NAME, 1},
    {XR_TYPE_EXTENSION_PROPERTIES, nullptr, XR_META_TOUCH_CONTROLLER_PLUS_EXTENSION_NAME, 1},
    {XR_TYPE_EXTENSION_PROPERTIES, nullptr, XR_FB_TOUCH_CONTROLLER_PROXIMITY_EXTENSION_NAME, 1},
    {XR_TYPE_EXTENSION_PROPERTIES, nullptr, XR_KHR_COMPOSITION_LAYER_DEPTH_EXTENSION_NAME, 6},
    {XR_TYPE_EXTENSION_PROPERTIES, nullptr, XR_KHR_COMPOSITION_LAYER_CYLINDER_EXTENSION_NAME, 4},
    {XR_TYPE_EXTENSION_PROPERTIES, nullptr, XR_KHR_COMPOSITION_LAYER_EQUIRECT_EXTENSION_NAME, 3},
    {XR_TYPE_EXTENSION_PROPERTIES, nullptr, XR_KHR_COMPOSITION_LAYER_EQUIRECT2_EXTENSION_NAME, 1},
    {XR_TYPE_EXTENSION_PROPERTIES, nullptr, XR_KHR_COMPOSITION_LAYER_CUBE_EXTENSION_NAME, 8},
    {XR_TYPE_EXTENSION_PROPERTIES, nullptr, XR_KHR_COMPOSITION_LAYER_COLOR_SCALE_BIAS_EXTENSION_NAME, 5},
};

static XrPath internPathLocked(const std::string& s) {
    auto it = g_pathToId.find(s);
    if (it != g_pathToId.end()) return it->second;
    g_paths.push_back(s);
    XrPath id = (XrPath)g_paths.size(); // 1-based; 0 is XR_NULL_PATH
    g_pathToId[s] = id;
    return id;
}

static std::string lookupPathLocked(XrPath p) {
    if (p == XR_NULL_PATH || p > g_paths.size()) return "";
    return g_paths[p - 1];
}

static void enqueueSessionStateLocked(XrSessionState newState) {
    g_sessionState = newState;
    XrEventDataBuffer buf {};
    auto* ev = reinterpret_cast<XrEventDataSessionStateChanged*>(&buf);
    ev->type = XR_TYPE_EVENT_DATA_SESSION_STATE_CHANGED;
    ev->next = nullptr;
    ev->session = (XrSession)(uintptr_t)0x58525345ULL;
    ev->state = newState;
    ev->time = nowNs();
    g_eventQueue.push_back(buf);
}

static void enqueueInteractionProfileChangedLocked() {
    XrEventDataBuffer buf {};
    auto* ev = reinterpret_cast<XrEventDataInteractionProfileChanged*>(&buf);
    ev->type = XR_TYPE_EVENT_DATA_INTERACTION_PROFILE_CHANGED;
    ev->next = nullptr;
    ev->session = (XrSession)(uintptr_t)0x58525345ULL;
    g_eventQueue.push_back(buf);
}

// ---------- JNI Surface & Multi-Touch Callbacks from PhoneXrOverlay ----------

static void JNICALL jniOnSurfaceChanged(JNIEnv* env, jclass, jobject surface, jint width, jint height) {
    ANativeWindow* newWin = surface ? ANativeWindow_fromSurface(env, surface) : nullptr;
    std::lock_guard<std::mutex> lock(g_windowMutex);
    if (g_nativeWindow) {
        ANativeWindow_release(g_nativeWindow);
    }
    g_nativeWindow = newWin;
    if (width > 0) g_surfaceWidth = width;
    if (height > 0) g_surfaceHeight = height;
    g_windowDirty = true;
    LOGI("PhoneXrOverlay surface changed: %dx%d (win=%p)", g_surfaceWidth, g_surfaceHeight, newWin);
}

static void JNICALL jniOnSurfaceDestroyed(JNIEnv*, jclass) {
    std::lock_guard<std::mutex> lock(g_windowMutex);
    if (g_nativeWindow) {
        ANativeWindow_release(g_nativeWindow);
        g_nativeWindow = nullptr;
    }
    g_windowDirty = true;
    LOGI("PhoneXrOverlay surface destroyed");
}

static void JNICALL jniOnHandTouchState(
    JNIEnv*, jclass,
    jboolean leftActive, jfloat leftX, jfloat leftY, jboolean leftPinch,
    jboolean rightActive, jfloat rightX, jfloat rightY, jboolean rightPinch,
    jfloat dragDx, jfloat dragDy
) {
    std::lock_guard<std::mutex> lock(g_sensorMutex);
    g_handTouch.leftActive = (leftActive == JNI_TRUE);
    if (g_handTouch.leftActive) {
        g_handTouch.leftHasPose = true;
        g_handTouch.leftNormX = leftX;
        g_handTouch.leftNormY = leftY;
    }
    g_handTouch.leftPinch = (leftPinch == JNI_TRUE);
    g_handTouch.rightActive = (rightActive == JNI_TRUE);
    if (g_handTouch.rightActive) {
        g_handTouch.rightHasPose = true;
        g_handTouch.rightNormX = rightX;
        g_handTouch.rightNormY = rightY;
    }
    g_handTouch.rightPinch = (rightPinch == JNI_TRUE);
    if (!g_hasHardwareGyro) {
        g_handTouch.dragYawRad -= dragDx * 2.2f * g_profile.gyroSensitivity;
        g_handTouch.dragPitchRad = std::max(-1.35f, std::min(1.35f, g_handTouch.dragPitchRad - dragDy * 1.6f * g_profile.gyroSensitivity));
    }
}

static void JNICALL jniOnDualControllerState(
    JNIEnv*, jclass,
    jboolean leftActive, jfloat leftX, jfloat leftY, jfloat leftZ, jboolean leftPinch, jboolean leftGrip,
    jboolean rightActive, jfloat rightX, jfloat rightY, jfloat rightZ, jboolean rightPinch, jboolean rightGrip,
    jfloat dragDx, jfloat dragDy
) {
    std::lock_guard<std::mutex> lock(g_sensorMutex);
    g_handTouch.leftActive = (leftActive == JNI_TRUE);
    if (g_handTouch.leftActive) {
        g_handTouch.leftHasPose = true;
        g_handTouch.leftNormX = std::max(-1.0f, std::min(1.0f, leftX));
        g_handTouch.leftNormY = std::max(-1.0f, std::min(1.0f, leftY));
        g_handTouch.leftNormZ = std::max(-1.0f, std::min(1.0f, leftZ));
    }
    g_handTouch.leftPinch = (leftPinch == JNI_TRUE);
    g_handTouch.leftGrip = (leftGrip == JNI_TRUE);

    g_handTouch.rightActive = (rightActive == JNI_TRUE);
    if (g_handTouch.rightActive) {
        g_handTouch.rightHasPose = true;
        g_handTouch.rightNormX = std::max(-1.0f, std::min(1.0f, rightX));
        g_handTouch.rightNormY = std::max(-1.0f, std::min(1.0f, rightY));
        g_handTouch.rightNormZ = std::max(-1.0f, std::min(1.0f, rightZ));
    }
    g_handTouch.rightPinch = (rightPinch == JNI_TRUE);
    g_handTouch.rightGrip = (rightGrip == JNI_TRUE);

    if (!g_hasHardwareGyro && (dragDx != 0.0f || dragDy != 0.0f)) {
        g_handTouch.dragYawRad -= dragDx * 2.2f * g_profile.gyroSensitivity;
        g_handTouch.dragPitchRad = std::max(-1.35f, std::min(1.35f, g_handTouch.dragPitchRad - dragDy * 1.6f * g_profile.gyroSensitivity));
    }
}

static void loadVrProfileFromAssets(JNIEnv* env, jobject context) {
    if (!env || !context) return;
    jclass ctxCls = env->GetObjectClass(context);
    if (!ctxCls) return;
    jmethodID getAssetsMid = env->GetMethodID(ctxCls, "getAssets", "()Landroid/content/res/AssetManager;");
    if (!getAssetsMid) {
        env->ExceptionClear();
        env->DeleteLocalRef(ctxCls);
        return;
    }
    jobject javaAm = env->CallObjectMethod(context, getAssetsMid);
    env->DeleteLocalRef(ctxCls);
    if (env->ExceptionCheck() || !javaAm) {
        env->ExceptionClear();
        return;
    }
    AAssetManager* am = AAssetManager_fromJava(env, javaAm);
    if (am) {
        AAsset* asset = AAssetManager_open(am, "openxr_patch/vr_profile.json", AASSET_MODE_BUFFER);
        if (asset) {
            const void* buf = AAsset_getBuffer(asset);
            off_t len = AAsset_getLength(asset);
            if (buf && len > 0) {
                std::string json(static_cast<const char*>(buf), static_cast<size_t>(len));
                extractJsonFloat(json, "barrelDistortionK1", &g_profile.k1);
                extractJsonFloat(json, "barrelDistortionK2", &g_profile.k2);
                extractJsonFloat(json, "ipdMm", &g_profile.ipdMm);
                extractJsonFloat(json, "fovDegrees", &g_profile.fovDeg);
                extractJsonFloat(json, "sensitivity", &g_profile.gyroSensitivity);
                extractJsonBool(json, "chromaticAberrationCorrection", &g_profile.chromaticFix);
                extractJsonBool(json, "dualControllerEmulation", &g_profile.dualHandControllers);
                extractJsonBool(json, "pinchIsTriggerClick", &g_profile.pinchIsTriggerClick);
                size_t sbsPos = json.find("\"splitScreenOptics\"");
                if (sbsPos != std::string::npos) {
                    std::string sub = json.substr(sbsPos);
                    extractJsonBool(sub, "enabled", &g_profile.enableSplitScreen);
                }
                LOGI("Loaded vr_profile.json: k1=%.3f k2=%.3f ipd=%.1f fov=%.0f sbs=%d",
                     g_profile.k1, g_profile.k2, g_profile.ipdMm, g_profile.fovDeg, (int)g_profile.enableSplitScreen);
            }
            AAsset_close(asset);
        }
    }
    env->DeleteLocalRef(javaAm);
}

static void attachPhoneXrOverlay() {
    if (!g_vm || !g_appContext) return;
    JNIEnv* env = nullptr;
    bool didAttach = false;
    if (g_vm->GetEnv((void**)&env, JNI_VERSION_1_6) == JNI_EDETACHED) {
        if (g_vm->AttachCurrentThread(&env, nullptr) != JNI_OK) return;
        didAttach = true;
    }
    if (!env) return;

    loadVrProfileFromAssets(env, g_appContext);

    jclass ctxCls = env->GetObjectClass(g_appContext);
    jmethodID getClMid = env->GetMethodID(ctxCls, "getClassLoader", "()Ljava/lang/ClassLoader;");
    jobject clObj = getClMid ? env->CallObjectMethod(g_appContext, getClMid) : nullptr;
    env->DeleteLocalRef(ctxCls);
    if (env->ExceptionCheck() || !clObj) {
        env->ExceptionClear();
        if (didAttach) g_vm->DetachCurrentThread();
        return;
    }

    jclass clCls = env->GetObjectClass(clObj);
    jmethodID loadClassMid = env->GetMethodID(clCls, "loadClass", "(Ljava/lang/String;)Ljava/lang/Class;");
    jstring clsName = env->NewStringUTF("com.xrpatcher.runtime.PhoneXrOverlay");
    jclass overlayCls = (jclass)env->CallObjectMethod(clObj, loadClassMid, clsName);
    env->DeleteLocalRef(clsName);
    env->DeleteLocalRef(clCls);
    env->DeleteLocalRef(clObj);

    if (env->ExceptionCheck() || !overlayCls) {
        env->ExceptionClear();
        LOGW("PhoneXrOverlay class not found in APK DEX");
        if (didAttach) g_vm->DetachCurrentThread();
        return;
    }

    static const JNINativeMethod kMethods[] = {
        {"nativeOnSurfaceChanged", "(Landroid/view/Surface;II)V", (void*)&jniOnSurfaceChanged},
        {"nativeOnSurfaceDestroyed", "()V", (void*)&jniOnSurfaceDestroyed},
        {"nativeOnHandTouchState", "(ZFFZZFFZFF)V", (void*)&jniOnHandTouchState},
        {"nativeOnDualControllerState", "(ZFFFZZZFFFZZFF)V", (void*)&jniOnDualControllerState},
    };
    if (env->RegisterNatives(overlayCls, kMethods, 4) != 0) {
        env->ExceptionClear();
        LOGW("RegisterNatives failed for PhoneXrOverlay");
    }

    jmethodID attachMid = env->GetStaticMethodID(overlayCls, "attach", "(Landroid/content/Context;)V");
    if (attachMid) {
        env->CallStaticVoidMethod(overlayCls, attachMid, g_appContext);
        if (env->ExceptionCheck()) env->ExceptionClear();
        LOGI("Attached PhoneXrOverlay to application context");
    }

    env->DeleteLocalRef(overlayCls);
    if (didAttach) g_vm->DetachCurrentThread();
}

// ---------- Hardware Gyroscope / Rotation Vector Thread ----------

static void* sensorThreadMain(void*) {
    ALooper* looper = ALooper_prepare(ALOOPER_PREPARE_ALLOW_NON_CALLBACKS);
#pragma clang diagnostic push
#pragma clang diagnostic ignored "-Wdeprecated-declarations"
    ASensorManager* mgr = ASensorManager_getInstance();
#pragma clang diagnostic pop
    if (!mgr) return nullptr;

    const ASensor* sensor = ASensorManager_getDefaultSensor(mgr, ASENSOR_TYPE_GAME_ROTATION_VECTOR);
    if (!sensor) sensor = ASensorManager_getDefaultSensor(mgr, ASENSOR_TYPE_ROTATION_VECTOR);
    if (!sensor) {
        LOGW("No hardware rotation vector sensor found; using touch-look fallback");
        return nullptr;
    }

    ASensorEventQueue* queue = ASensorManager_createEventQueue(mgr, looper, 1, nullptr, nullptr);
    if (!queue) return nullptr;

    ASensorEventQueue_enableSensor(queue, sensor);
    ASensorEventQueue_setEventRate(queue, sensor, 10000); // 100 Hz

    // Basis remap from Android landscape-left sensor frame to OpenXR (+X right, +Y up, -Z forward):
    // In landscape (phone rotated 90 deg CCW), Android +X points forward-right, +Y points up-left,
    // +Z points out of the screen toward user's face.
    // Remap: q_xr = q_world_to_xr * q_sensor * q_device_to_head
    const Quat qWorldToXr = quatFromAxisAngle(1.0f, 0.0f, 0.0f, -kPi * 0.5f);
    const Quat qLandscape = quatFromAxisAngle(0.0f, 0.0f, 1.0f, -kPi * 0.5f);

    while (g_sensorThreadRunning.load()) {
        int ident = ALooper_pollOnce(20, nullptr, nullptr, nullptr);
        if (ident == 1) {
            ASensorEvent ev {};
            while (ASensorEventQueue_getEvents(queue, &ev, 1) > 0) {
                float qx = ev.data[0];
                float qy = ev.data[1];
                float qz = ev.data[2];
                float qw = ev.data[3];
                if (qw == 0.0f && (qx * qx + qy * qy + qz * qz) <= 1.0f) {
                    qw = sqrtf(std::max(0.0f, 1.0f - qx * qx - qy * qy - qz * qz));
                }
                Quat qSensor = quatNormalize({qx, qy, qz, qw});
                Quat qHead = quatNormalize(quatMul(qWorldToXr, quatMul(qSensor, qLandscape)));

                std::lock_guard<std::mutex> lock(g_sensorMutex);
                if (!g_yawInitialized) {
                    // Extract current yaw around +Y so initial view faces straight ahead (-Z)
                    Vec3 fwd = quatRotate(qHead, {0.0f, 0.0f, -1.0f});
                    g_initialYawRad = atan2f(-fwd.x, -fwd.z);
                    g_yawInitialized = true;
                }
                Quat qRecenter = quatFromAxisAngle(0.0f, 1.0f, 0.0f, -g_initialYawRad);
                g_headQuat = quatNormalize(quatMul(qRecenter, qHead));
                g_hasHardwareGyro = true;
            }
        }
    }

    ASensorEventQueue_disableSensor(queue, sensor);
    ASensorManager_destroyEventQueue(mgr, queue);
    return nullptr;
}

static void startSensorThread() {
    if (g_sensorThreadRunning.exchange(true)) return;
    if (pthread_create(&g_sensorThread, nullptr, sensorThreadMain, nullptr) != 0) {
        g_sensorThreadRunning.store(false);
    }
}

static XrPosef getHeadPoseInLocalFloor() {
    std::lock_guard<std::mutex> lock(g_sensorMutex);
    Quat q = g_headQuat;
    if (!g_hasHardwareGyro) {
        Quat qYaw = quatFromAxisAngle(0.0f, 1.0f, 0.0f, g_handTouch.dragYawRad);
        Quat qPitch = quatFromAxisAngle(1.0f, 0.0f, 0.0f, g_handTouch.dragPitchRad);
        q = quatNormalize(quatMul(qYaw, qPitch));
    }
    // 6DoF anatomical neck model offset relative to standing eye height
    Vec3 neckOffset = quatRotate(q, {0.0f, 0.08f, -0.06f});
    return {
        {q.x, q.y, q.z, q.w},
        {neckOffset.x, kStandingEyeHeight + neckOffset.y - 0.08f, neckOffset.z + 0.06f},
    };
}

static XrPosef getRefSpaceOriginInLocalFloor(XrReferenceSpaceType refType) {
    switch (refType) {
        case XR_REFERENCE_SPACE_TYPE_VIEW:
            return getHeadPoseInLocalFloor();
        case XR_REFERENCE_SPACE_TYPE_LOCAL:
            return {{0, 0, 0, 1}, {0.0f, kStandingEyeHeight, 0.0f}};
        case XR_REFERENCE_SPACE_TYPE_STAGE:
        case XR_REFERENCE_SPACE_TYPE_LOCAL_FLOOR_EXT:
        default:
            return {{0, 0, 0, 1}, {0.0f, 0.0f, 0.0f}};
    }
}

static XrPosef getHandPoseInLocalFloor(bool isRight, bool isAim) {
    XrPosef head = getHeadPoseInLocalFloor();
    HandTouchState touch;
    {
        std::lock_guard<std::mutex> lock(g_sensorMutex);
        touch = g_handTouch;
    }

    float sign = isRight ? 1.0f : -1.0f;
    bool hasPose = isRight ? (touch.rightActive || touch.rightHasPose) : (touch.leftActive || touch.leftHasPose);
    float nx = isRight ? touch.rightNormX : touch.leftNormX;
    float ny = isRight ? touch.rightNormY : touch.leftNormY;
    float nz = isRight ? touch.rightNormZ : touch.leftNormZ;

    // Natural 3D Left & Right controller reach in front of the user's head
    float localX = sign * 0.20f + (hasPose ? nx * 0.34f : 0.0f);
    float localY = -0.14f + (hasPose ? ny * 0.30f : 0.0f);
    float localZ = (isAim ? -0.42f : -0.38f) + (hasPose ? nz * 0.18f : 0.0f);

    Quat aimTilt = quatIdentity();
    if (hasPose) {
        Quat yaw = quatFromAxisAngle(0.0f, 1.0f, 0.0f, -nx * 0.72f);
        Quat pitch = quatFromAxisAngle(1.0f, 0.0f, 0.0f, ny * 0.58f);
        aimTilt = quatNormalize(quatMul(yaw, pitch));
    }

    XrPosef rel {{aimTilt.x, aimTilt.y, aimTilt.z, aimTilt.w}, {localX, localY, localZ}};
    return poseMul(head, rel);
}

static XrPosef getSpacePoseInLocalFloorLocked(const SpaceObj* sp) {
    if (!sp) return {{0, 0, 0, 1}, {0, 0, 0}};
    if (sp->kind == SpaceKind::REFERENCE) {
        return poseMul(getRefSpaceOriginInLocalFloor(sp->refType), sp->poseInSpace);
    }
    // Action space: decide Left vs Right hand and Aim vs Grip
    std::string subStr = lookupPathLocked(sp->subactionPath);
    bool isRight = (subStr.find("right") != std::string::npos);
    bool isLeft = (subStr.find("left") != std::string::npos);
    bool isAim = true;
    auto* act = reinterpret_cast<ActionObj*>(sp->action);
    if (act) {
        if (!isRight && !isLeft) {
            if (act->name.find("right") != std::string::npos || act->name.find("Right") != std::string::npos) {
                isRight = true;
            } else if (act->name.find("left") != std::string::npos || act->name.find("Left") != std::string::npos) {
                isLeft = true;
            }
        }
        if (!isRight && !isLeft) {
            for (const auto& bp : act->boundPaths) {
                if (bp.find("/user/hand/right") != std::string::npos) {
                    isRight = true;
                    break;
                }
                if (bp.find("/user/hand/left") != std::string::npos) {
                    isLeft = true;
                    break;
                }
            }
        }
        if (act->name.find("grip") != std::string::npos || act->name.find("Grip") != std::string::npos) isAim = false;
        for (const auto& bp : act->boundPaths) {
            if (bp.find("/grip/") != std::string::npos) isAim = false;
        }
    }
    return poseMul(getHandPoseInLocalFloor(isRight, isAim), sp->poseInSpace);
}

// ---------- Curved Side-by-Side GLES 3.0 Stereo Compositor ----------

static const char* kVertShaderSrc = R"(#version 300 es
layout(location = 0) in vec2 aPos;
out vec2 vUv;
void main() {
    vUv = aPos * 0.5 + 0.5;
    gl_Position = vec4(aPos, 0.0, 1.0);
}
)";

static const char* kFragShader2DSrc = R"(#version 300 es
precision highp float;
uniform sampler2D uEyeTex;
uniform vec4 uUvRect;   // xy = offset, zw = scale
uniform vec4 uParams;   // x = k1, y = k2, z = caOffset, w = centerShiftX
uniform float uLinearToSrgb;
uniform float uVignette; // 1 = lens vignette (split-screen HMD), 0 = flat mono view
in vec2 vUv;
out vec4 fragColor;

vec2 barrel(vec2 p, float scale) {
    float r2 = dot(p, p);
    float f = 1.0 + (uParams.x * r2) + (uParams.y * r2 * r2);
    // Normalise so the middle of each image edge maps exactly to the viewport edge: the picture fills
    // the eye area and only the corners curve in (barrel shape) instead of the whole image shrinking.
    float fEdge = 1.0 + uParams.x + uParams.y;
    return p * (f / fEdge) * scale;
}

vec3 encodeSrgb(vec3 c) {
    c = clamp(c, 0.0, 1.0);
    vec3 lo = c * 12.92;
    vec3 hi = 1.055 * pow(max(c, vec3(0.00001)), vec3(1.0 / 2.4)) - 0.055;
    return mix(lo, hi, step(vec3(0.0031308), c));
}

void main() {
    vec2 centered = (vUv - vec2(0.5 + uParams.w, 0.5)) * 2.0;
    vec2 uvR = barrel(centered, 1.0 + uParams.z) * 0.5 + 0.5;
    vec2 uvG = barrel(centered, 1.0) * 0.5 + 0.5;
    vec2 uvB = barrel(centered, 1.0 - uParams.z) * 0.5 + 0.5;

    if (any(lessThan(uvG, vec2(0.0))) || any(greaterThan(uvG, vec2(1.0)))) {
        fragColor = vec4(0.0, 0.0, 0.0, 1.0);
        return;
    }

    vec2 sR = uUvRect.xy + clamp(uvR, 0.0, 1.0) * uUvRect.zw;
    vec2 sG = uUvRect.xy + clamp(uvG, 0.0, 1.0) * uUvRect.zw;
    vec2 sB = uUvRect.xy + clamp(uvB, 0.0, 1.0) * uUvRect.zw;

    vec4 texG = texture(uEyeTex, sG);
    vec3 col = vec3(texture(uEyeTex, sR).r, texG.g, texture(uEyeTex, sB).b);
    if (uLinearToSrgb > 0.5) {
        col = encodeSrgb(col);
    }
    float vignette = mix(1.0, smoothstep(1.32, 0.96, length(centered)), uVignette);
    fragColor = vec4(col * vignette, texG.a);
}
)";

static const char* kFragShaderArraySrc = R"(#version 300 es
precision highp float;
uniform sampler2DArray uEyeTexArray;
uniform float uLayer;
uniform vec4 uUvRect;
uniform vec4 uParams;
uniform float uLinearToSrgb;
uniform float uVignette; // 1 = lens vignette (split-screen HMD), 0 = flat mono view
in vec2 vUv;
out vec4 fragColor;

vec2 barrel(vec2 p, float scale) {
    float r2 = dot(p, p);
    float f = 1.0 + (uParams.x * r2) + (uParams.y * r2 * r2);
    // Normalise so the middle of each image edge maps exactly to the viewport edge: the picture fills
    // the eye area and only the corners curve in (barrel shape) instead of the whole image shrinking.
    float fEdge = 1.0 + uParams.x + uParams.y;
    return p * (f / fEdge) * scale;
}

vec3 encodeSrgb(vec3 c) {
    c = clamp(c, 0.0, 1.0);
    vec3 lo = c * 12.92;
    vec3 hi = 1.055 * pow(max(c, vec3(0.00001)), vec3(1.0 / 2.4)) - 0.055;
    return mix(lo, hi, step(vec3(0.0031308), c));
}

void main() {
    vec2 centered = (vUv - vec2(0.5 + uParams.w, 0.5)) * 2.0;
    vec2 uvR = barrel(centered, 1.0 + uParams.z) * 0.5 + 0.5;
    vec2 uvG = barrel(centered, 1.0) * 0.5 + 0.5;
    vec2 uvB = barrel(centered, 1.0 - uParams.z) * 0.5 + 0.5;

    if (any(lessThan(uvG, vec2(0.0))) || any(greaterThan(uvG, vec2(1.0)))) {
        fragColor = vec4(0.0, 0.0, 0.0, 1.0);
        return;
    }

    vec2 sR = uUvRect.xy + clamp(uvR, 0.0, 1.0) * uUvRect.zw;
    vec2 sG = uUvRect.xy + clamp(uvG, 0.0, 1.0) * uUvRect.zw;
    vec2 sB = uUvRect.xy + clamp(uvB, 0.0, 1.0) * uUvRect.zw;

    vec4 texG = texture(uEyeTexArray, vec3(sG, uLayer));
    vec3 col = vec3(texture(uEyeTexArray, vec3(sR, uLayer)).r, texG.g, texture(uEyeTexArray, vec3(sB, uLayer)).b);
    if (uLinearToSrgb > 0.5) {
        col = encodeSrgb(col);
    }
    float vignette = mix(1.0, smoothstep(1.32, 0.96, length(centered)), uVignette);
    fragColor = vec4(col * vignette, texG.a);
}
)";

static GLuint compileShader(GLenum type, const char* src) {
    GLuint s = glCreateShader(type);
    glShaderSource(s, 1, &src, nullptr);
    glCompileShader(s);
    GLint ok = 0;
    glGetShaderiv(s, GL_COMPILE_STATUS, &ok);
    if (!ok) {
        char log[512];
        glGetShaderInfoLog(s, sizeof(log), nullptr, log);
        LOGE("Compositor shader compile failed: %s", log);
        glDeleteShader(s);
        return 0;
    }
    return s;
}

static GLuint buildProgram(const char* fragSrc) {
    GLuint vs = compileShader(GL_VERTEX_SHADER, kVertShaderSrc);
    GLuint fs = compileShader(GL_FRAGMENT_SHADER, fragSrc);
    if (!vs || !fs) {
        if (vs) glDeleteShader(vs);
        if (fs) glDeleteShader(fs);
        return 0;
    }
    GLuint p = glCreateProgram();
    glAttachShader(p, vs);
    glAttachShader(p, fs);
    glLinkProgram(p);
    glDeleteShader(vs);
    glDeleteShader(fs);
    GLint ok = 0;
    glGetProgramiv(p, GL_LINK_STATUS, &ok);
    if (!ok) {
        glDeleteProgram(p);
        return 0;
    }
    return p;
}

static void initCompositorResources() {
    if (g_prog2D != 0) return;
    g_prog2D = buildProgram(kFragShader2DSrc);
    g_progArray = buildProgram(kFragShaderArraySrc);

    static const float kQuadVerts[] = {
        -1.0f, -1.0f,
         1.0f, -1.0f,
        -1.0f,  1.0f,
         1.0f,  1.0f,
    };
    GLuint vbo = 0;
    glGenVertexArrays(1, &g_compVao);
    glGenBuffers(1, &vbo);
    glBindVertexArray(g_compVao);
    glBindBuffer(GL_ARRAY_BUFFER, vbo);
    glBufferData(GL_ARRAY_BUFFER, sizeof(kQuadVerts), kQuadVerts, GL_STATIC_DRAW);
    glEnableVertexAttribArray(0);
    glVertexAttribPointer(0, 2, GL_FLOAT, GL_FALSE, 2 * sizeof(float), (void*)0);
    glBindVertexArray(0);
}

static bool ensureCompositorEglReady() {
    if (g_appEglDisplay == EGL_NO_DISPLAY) {
        g_appEglDisplay = eglGetCurrentDisplay();
    }
    if (g_appEglContext == EGL_NO_CONTEXT) {
        g_appEglContext = eglGetCurrentContext();
    }
    if (g_appEglDisplay == EGL_NO_DISPLAY || g_appEglContext == EGL_NO_CONTEXT) {
        return false;
    }

    ANativeWindow* winCopy = nullptr;
    bool dirty = false;
    {
        std::lock_guard<std::mutex> lock(g_windowMutex);
        if (!g_nativeWindow) {
            if (g_compEglSurface != EGL_NO_SURFACE) {
                eglDestroySurface(g_appEglDisplay, g_compEglSurface);
                g_compEglSurface = EGL_NO_SURFACE;
            }
            return false;
        }
        winCopy = g_nativeWindow;
        ANativeWindow_acquire(winCopy);
        dirty = g_windowDirty;
        g_windowDirty = false;
    }

    if (g_compEglConfig == nullptr) {
        // 1. Try querying exact EGLConfig ID from the app's context (handles EGL_KHR_no_config_context too)
        EGLint ctxCfgId = 0;
        if (g_appEglConfig == nullptr &&
            eglQueryContext(g_appEglDisplay, g_appEglContext, EGL_CONFIG_ID, &ctxCfgId) &&
            ctxCfgId > 0) {
            const EGLint idAttribs[] = {EGL_CONFIG_ID, ctxCfgId, EGL_NONE};
            EGLint num = 0;
            EGLConfig matched = nullptr;
            if (eglChooseConfig(g_appEglDisplay, idAttribs, &matched, 1, &num) && num >= 1) {
                g_appEglConfig = matched;
            }
        }
        // 2. Prefer app's own EGLConfig if it supports window surfaces
        if (g_appEglConfig != nullptr) {
            EGLint surfaceType = 0;
            if (eglGetConfigAttrib(g_appEglDisplay, g_appEglConfig, EGL_SURFACE_TYPE, &surfaceType) &&
                (surfaceType & EGL_WINDOW_BIT) != 0) {
                g_compEglConfig = g_appEglConfig;
            }
        }
        // 3. Fallback standard RGBA8 ES3 window config
        if (g_compEglConfig == nullptr) {
            const EGLint cfgAttribs[] = {
                EGL_SURFACE_TYPE, EGL_WINDOW_BIT,
                EGL_RENDERABLE_TYPE, EGL_OPENGL_ES3_BIT,
                EGL_RED_SIZE, 8,
                EGL_GREEN_SIZE, 8,
                EGL_BLUE_SIZE, 8,
                EGL_ALPHA_SIZE, 8,
                EGL_NONE,
            };
            EGLint numCfg = 0;
            if (!eglChooseConfig(g_appEglDisplay, cfgAttribs, &g_compEglConfig, 1, &numCfg) || numCfg < 1) {
                const EGLint fallbackAttribs[] = {
                    EGL_SURFACE_TYPE, EGL_WINDOW_BIT,
                    EGL_RED_SIZE, 8,
                    EGL_GREEN_SIZE, 8,
                    EGL_BLUE_SIZE, 8,
                    EGL_NONE,
                };
                eglChooseConfig(g_appEglDisplay, fallbackAttribs, &g_compEglConfig, 1, &numCfg);
            }
        }
    }

    if (dirty && g_compEglSurface != EGL_NO_SURFACE) {
        eglDestroySurface(g_appEglDisplay, g_compEglSurface);
        g_compEglSurface = EGL_NO_SURFACE;
    }

    if (g_compEglSurface == EGL_NO_SURFACE && g_compEglConfig != nullptr) {
        g_compEglSurface = eglCreateWindowSurface(g_appEglDisplay, g_compEglConfig, winCopy, nullptr);
    }

    if (g_compEglContext == EGL_NO_CONTEXT && !g_compUsingAppContext && g_compEglConfig != nullptr) {
        const EGLint ctxAttribs[] = {
            EGL_CONTEXT_CLIENT_VERSION, 3,
            EGL_NONE,
        };
        g_compEglContext = eglCreateContext(g_appEglDisplay, g_compEglConfig, g_appEglContext, ctxAttribs);
        if (g_compEglContext == EGL_NO_CONTEXT) {
            // Try EGL_NO_CONFIG_KHR (nullptr) shared context for drivers with strict config matching
            g_compEglContext = eglCreateContext(g_appEglDisplay, nullptr, g_appEglContext, ctxAttribs);
        }
        if (g_compEglContext == EGL_NO_CONTEXT) {
            // Final bulletproof fallback: draw directly using the app's own EGLContext (saving/restoring GL state)
            LOGW("Shared compositor context unavailable (err=0x%x); using direct app EGL context fallback", eglGetError());
            g_compUsingAppContext = true;
        }
    }

    ANativeWindow_release(winCopy);
    return g_compEglSurface != EGL_NO_SURFACE && (g_compEglContext != EGL_NO_CONTEXT || g_compUsingAppContext);
}

static void drawSwapchainSubImage(
    const XrSwapchainSubImage& subImage,
    int vpX, int vpY, int vpW, int vpH,
    bool isRightEye,
    bool applyLensWarp
) {
    auto* sc = reinterpret_cast<SwapchainObj*>(subImage.swapchain);
    if (!sc || sc->textures.empty()) return;

    uint32_t imgIdx = sc->hasReleased ? sc->lastReleased : sc->lastAcquired;
    if (imgIdx >= sc->textures.size()) imgIdx = 0;
    GLuint texId = sc->textures[imgIdx];
    if (texId == 0) return;

    float sw = (float)std::max(1u, sc->info.width);
    float sh = (float)std::max(1u, sc->info.height);
    float rx = (float)subImage.imageRect.offset.x / sw;
    float ry = (float)subImage.imageRect.offset.y / sh;
    float rw = (subImage.imageRect.extent.width > 0 ? (float)subImage.imageRect.extent.width : sw) / sw;
    float rh = (subImage.imageRect.extent.height > 0 ? (float)subImage.imageRect.extent.height : sh) / sh;

    float ipdShift = applyLensWarp ? (g_profile.ipdMm - 63.0f) / 160.0f : 0.0f;
    float centerShift = 0.0f; (void)ipdShift; (void)isRightEye;
    float caOffset = (applyLensWarp && g_profile.chromaticFix) ? 0.008f : 0.0f;
    float k1 = (applyLensWarp && g_profile.enableSplitScreen) ? g_profile.k1 : 0.0f;
    float k2 = (applyLensWarp && g_profile.enableSplitScreen) ? g_profile.k2 : 0.0f;

    glViewport(vpX, vpY, vpW, vpH);
    glActiveTexture(GL_TEXTURE0);

    float linearToSrgb = sc->isSrgb ? 1.0f : 0.0f;

    if (sc->isArray && g_progArray) {
        glUseProgram(g_progArray);
        glBindTexture(GL_TEXTURE_2D_ARRAY, texId);
        glUniform1i(glGetUniformLocation(g_progArray, "uEyeTexArray"), 0);
        glUniform1f(glGetUniformLocation(g_progArray, "uLayer"), (float)subImage.imageArrayIndex);
        glUniform4f(glGetUniformLocation(g_progArray, "uUvRect"), rx, ry, rw, rh);
        glUniform4f(glGetUniformLocation(g_progArray, "uParams"), k1, k2, caOffset, centerShift);
        glUniform1f(glGetUniformLocation(g_progArray, "uLinearToSrgb"), linearToSrgb);
        glUniform1f(glGetUniformLocation(g_progArray, "uVignette"), applyLensWarp ? 1.0f : 0.0f);
    } else if (g_prog2D) {
        glUseProgram(g_prog2D);
        glBindTexture(GL_TEXTURE_2D, texId);
        glUniform1i(glGetUniformLocation(g_prog2D, "uEyeTex"), 0);
        glUniform4f(glGetUniformLocation(g_prog2D, "uUvRect"), rx, ry, rw, rh);
        glUniform4f(glGetUniformLocation(g_prog2D, "uParams"), k1, k2, caOffset, centerShift);
        glUniform1f(glGetUniformLocation(g_prog2D, "uLinearToSrgb"), linearToSrgb);
        glUniform1f(glGetUniformLocation(g_prog2D, "uVignette"), applyLensWarp ? 1.0f : 0.0f);
    }

    glBindVertexArray(g_compVao);
    glDrawArrays(GL_TRIANGLE_STRIP, 0, 4);
}

// Aspect-correct ("contain") placement of a sub-image inside the full surface. Used when split
// screen is OFF so a square per-eye render is letterboxed/pillarboxed instead of being stretched
// across the phone's landscape surface.
static void fitSubImageViewport(
    const XrSwapchainSubImage& subImage, int surfW, int surfH,
    int* outX, int* outY, int* outW, int* outH
) {
    float imgW = (float)subImage.imageRect.extent.width;
    float imgH = (float)subImage.imageRect.extent.height;
    if (imgW <= 0.0f || imgH <= 0.0f) {
        auto* sc = reinterpret_cast<SwapchainObj*>(subImage.swapchain);
        if (sc) {
            imgW = (float)sc->info.width;
            imgH = (float)sc->info.height;
        }
    }
    *outX = 0; *outY = 0; *outW = surfW; *outH = surfH;
    if (imgW <= 0.0f || imgH <= 0.0f || surfW <= 0 || surfH <= 0) return;
    float imgAspect = imgW / imgH;
    float surfAspect = (float)surfW / (float)surfH;
    if (imgAspect < surfAspect) {
        int w = std::max(1, (int)((float)surfH * imgAspect + 0.5f));
        *outW = w;
        *outX = (surfW - w) / 2;
    } else if (imgAspect > surfAspect) {
        int h = std::max(1, (int)((float)surfW / imgAspect + 0.5f));
        *outH = h;
        *outY = (surfH - h) / 2;
    }
}

static void drawMonoSubImage(const XrSwapchainSubImage& subImage, int surfW, int surfH) {
    int x, y, w, h;
    fitSubImageViewport(subImage, surfW, surfH, &x, &y, &w, &h);
    drawSwapchainSubImage(subImage, x, y, w, h, false, false);
}

// Split-screen layout: the two eye images sit side by side in the middle of the screen (touching,
// like a phone VR viewer), each with the aspect ratio of the rendered eye image, instead of being
// centred inside separate half-screens (which left a wide gap and shrank the picture).
struct EyeRects { int lx, ly, lw, lh, rx, ry, rw, rh; };

static float subImageAspect(const XrSwapchainSubImage& subImage) {
    float w = (float)subImage.imageRect.extent.width;
    float h = (float)subImage.imageRect.extent.height;
    if (w <= 0.0f || h <= 0.0f) {
        auto* sc = reinterpret_cast<SwapchainObj*>(subImage.swapchain);
        if (sc) { w = (float)sc->info.width; h = (float)sc->info.height; }
    }
    return (w > 0.0f && h > 0.0f) ? (w / h) : 1.0f;
}

static EyeRects computeEyeRects(int surfW, int surfH, float eyeAspect) {
    int halfW = surfW / 2;
    int eyeH = surfH;
    int eyeW = (int)((float)eyeH * eyeAspect + 0.5f);
    if (eyeW > halfW) {
        eyeW = halfW;
        eyeH = std::max(1, (int)((float)eyeW / eyeAspect + 0.5f));
    }
    eyeW = std::max(1, eyeW);
    // IPD setting nudges the eyes apart (>63mm) or together (<63mm); 63mm = touching.
    int shift = (int)((g_profile.ipdMm - 63.0f) * 0.01f * (float)eyeW);
    shift = std::max(-eyeW / 20, std::min(halfW - eyeW, shift));
    int y = (surfH - eyeH) / 2;
    EyeRects r;
    r.lw = eyeW; r.lh = eyeH; r.ly = y; r.lx = halfW - eyeW - shift;
    r.rw = eyeW; r.rh = eyeH; r.ry = y; r.rx = halfW + shift;
    return r;
}

static void compositeFrameToPhoneOverlay(const XrFrameEndInfo* frameEndInfo) {
    if (!frameEndInfo || frameEndInfo->layerCount == 0 || !frameEndInfo->layers) return;

    // Ensure app's GL commands to swapchain textures are visible to our compositor
    if (eglGetCurrentContext() != EGL_NO_CONTEXT) {
        glFlush();
    }

    if (!ensureCompositorEglReady()) return;

    EGLSurface prevDraw = eglGetCurrentSurface(EGL_DRAW);
    EGLSurface prevRead = eglGetCurrentSurface(EGL_READ);
    EGLContext prevCtx = eglGetCurrentContext();

    EGLContext targetCtx = g_compUsingAppContext ? g_appEglContext : g_compEglContext;
    if (!eglMakeCurrent(g_appEglDisplay, g_compEglSurface, g_compEglSurface, targetCtx)) {
        // Fallback to direct app context if shared context makeCurrent failed
        if (!g_compUsingAppContext) {
            g_compUsingAppContext = true;
            if (!eglMakeCurrent(g_appEglDisplay, g_compEglSurface, g_compEglSurface, g_appEglContext)) {
                return;
            }
        } else {
            return;
        }
    }

    // Save app GL state when sharing the app's own context directly
    GLint savedFbo = 0, savedProg = 0, savedVao = 0, savedActiveTex = 0, savedTex2D = 0, savedTexArr = 0;
    GLint savedViewport[4] = {0, 0, 0, 0};
    GLboolean savedDepth = GL_FALSE, savedCull = GL_FALSE, savedScissor = GL_FALSE, savedBlend = GL_FALSE;
    if (g_compUsingAppContext) {
        glGetIntegerv(GL_FRAMEBUFFER_BINDING, &savedFbo);
        glGetIntegerv(GL_CURRENT_PROGRAM, &savedProg);
        glGetIntegerv(GL_VERTEX_ARRAY_BINDING, &savedVao);
        glGetIntegerv(GL_ACTIVE_TEXTURE, &savedActiveTex);
        glGetIntegerv(GL_TEXTURE_BINDING_2D, &savedTex2D);
        glGetIntegerv(GL_TEXTURE_BINDING_2D_ARRAY, &savedTexArr);
        glGetIntegerv(GL_VIEWPORT, savedViewport);
        savedDepth = glIsEnabled(GL_DEPTH_TEST);
        savedCull = glIsEnabled(GL_CULL_FACE);
        savedScissor = glIsEnabled(GL_SCISSOR_TEST);
        savedBlend = glIsEnabled(GL_BLEND);
        glBindFramebuffer(GL_FRAMEBUFFER, 0);
    }

    initCompositorResources();

    EGLint surfW = 0, surfH = 0;
    eglQuerySurface(g_appEglDisplay, g_compEglSurface, EGL_WIDTH, &surfW);
    eglQuerySurface(g_appEglDisplay, g_compEglSurface, EGL_HEIGHT, &surfH);
    if (surfW <= 0) surfW = g_surfaceWidth;
    if (surfH <= 0) surfH = g_surfaceHeight;

    glDisable(GL_DEPTH_TEST);
    glDisable(GL_CULL_FACE);
    glDisable(GL_SCISSOR_TEST);
    glDisable(GL_BLEND);
    glViewport(0, 0, surfW, surfH);
    glClearColor(0.0f, 0.0f, 0.0f, 1.0f);
    glClear(GL_COLOR_BUFFER_BIT);

    bool drewBaseLayer = false;

    for (uint32_t i = 0; i < frameEndInfo->layerCount; ++i) {
        const XrCompositionLayerBaseHeader* hdr = frameEndInfo->layers[i];
        if (!hdr) continue;

        if (hdr->type == XR_TYPE_COMPOSITION_LAYER_PROJECTION) {
            const auto* proj = reinterpret_cast<const XrCompositionLayerProjection*>(hdr);
            if (drewBaseLayer) {
                glEnable(GL_BLEND);
                glBlendFunc(GL_SRC_ALPHA, GL_ONE_MINUS_SRC_ALPHA);
            } else {
                glDisable(GL_BLEND);
            }
            if (proj->viewCount >= 2 && g_profile.enableSplitScreen) {
                EyeRects er = computeEyeRects(surfW, surfH, subImageAspect(proj->views[0].subImage));
                drawSwapchainSubImage(proj->views[0].subImage, er.lx, er.ly, er.lw, er.lh, false, true);
                drawSwapchainSubImage(proj->views[1].subImage, er.rx, er.ry, er.rw, er.rh, true, true);
            } else if (proj->viewCount >= 1) {
                // Mono view: no lens warp / IPD shift / vignette, and keep the eye image's aspect ratio.
                drawMonoSubImage(proj->views[0].subImage, surfW, surfH);
            }
            drewBaseLayer = true;
        } else if (hdr->type == XR_TYPE_COMPOSITION_LAYER_QUAD) {
            const auto* quad = reinterpret_cast<const XrCompositionLayerQuad*>(hdr);
            if (drewBaseLayer) {
                glEnable(GL_BLEND);
                glBlendFunc(GL_SRC_ALPHA, GL_ONE_MINUS_SRC_ALPHA);
            } else {
                glDisable(GL_BLEND);
            }
            if (g_profile.enableSplitScreen) {
                EyeRects er = computeEyeRects(surfW, surfH, 1.0f);
                int insetX = er.lw / 10;
                int insetY = er.lh / 10;
                int qw = std::max(1, er.lw - 2 * insetX);
                int qh = std::max(1, er.lh - 2 * insetY);
                if (quad->eyeVisibility == XR_EYE_VISIBILITY_BOTH || quad->eyeVisibility == XR_EYE_VISIBILITY_LEFT) {
                    drawSwapchainSubImage(quad->subImage, er.lx + insetX, er.ly + insetY, qw, qh, false, true);
                }
                if (quad->eyeVisibility == XR_EYE_VISIBILITY_BOTH || quad->eyeVisibility == XR_EYE_VISIBILITY_RIGHT) {
                    drawSwapchainSubImage(quad->subImage, er.rx + insetX, er.ry + insetY, qw, qh, true, true);
                }
            } else {
                drawMonoSubImage(quad->subImage, surfW, surfH);
            }
            drewBaseLayer = true;
        } else if (hdr->type == XR_TYPE_COMPOSITION_LAYER_CYLINDER_KHR) {
            const auto* cyl = reinterpret_cast<const XrCompositionLayerCylinderKHR*>(hdr);
            if (drewBaseLayer) {
                glEnable(GL_BLEND);
                glBlendFunc(GL_SRC_ALPHA, GL_ONE_MINUS_SRC_ALPHA);
            } else {
                glDisable(GL_BLEND);
            }
            if (g_profile.enableSplitScreen) {
                EyeRects er = computeEyeRects(surfW, surfH, 1.0f);
                if (cyl->eyeVisibility == XR_EYE_VISIBILITY_BOTH || cyl->eyeVisibility == XR_EYE_VISIBILITY_LEFT) {
                    drawSwapchainSubImage(cyl->subImage, er.lx, er.ly, er.lw, er.lh, false, true);
                }
                if (cyl->eyeVisibility == XR_EYE_VISIBILITY_BOTH || cyl->eyeVisibility == XR_EYE_VISIBILITY_RIGHT) {
                    drawSwapchainSubImage(cyl->subImage, er.rx, er.ry, er.rw, er.rh, true, true);
                }
            } else {
                drawMonoSubImage(cyl->subImage, surfW, surfH);
            }
            drewBaseLayer = true;
        }
    }

    eglSwapBuffers(g_appEglDisplay, g_compEglSurface);

    if (g_compUsingAppContext) {
        glBindFramebuffer(GL_FRAMEBUFFER, (GLuint)savedFbo);
        glUseProgram((GLuint)savedProg);
        glBindVertexArray((GLuint)savedVao);
        glActiveTexture((GLenum)savedActiveTex);
        glBindTexture(GL_TEXTURE_2D, (GLuint)savedTex2D);
        glBindTexture(GL_TEXTURE_2D_ARRAY, (GLuint)savedTexArr);
        glViewport(savedViewport[0], savedViewport[1], savedViewport[2], savedViewport[3]);
        if (savedDepth) glEnable(GL_DEPTH_TEST); else glDisable(GL_DEPTH_TEST);
        if (savedCull) glEnable(GL_CULL_FACE); else glDisable(GL_CULL_FACE);
        if (savedScissor) glEnable(GL_SCISSOR_TEST); else glDisable(GL_SCISSOR_TEST);
        if (savedBlend) glEnable(GL_BLEND); else glDisable(GL_BLEND);
    }

    // Restore app's exact prior EGL context and surfaces
    eglMakeCurrent(g_appEglDisplay, prevDraw, prevRead, prevCtx);
}

// ---------- Phone Extension Functions ----------

static XRAPI_ATTR XrResult XRAPI_CALL phone_xrGetOpenGLESGraphicsRequirementsKHR(
    XrInstance, XrSystemId, XrGraphicsRequirementsOpenGLESKHR* reqs
) {
    if (!reqs) return XR_ERROR_VALIDATION_FAILURE;
    reqs->minApiVersionSupported = XR_MAKE_VERSION(3, 0, 0);
    reqs->maxApiVersionSupported = XR_MAKE_VERSION(3, 2, 0);
    return XR_SUCCESS;
}

static XRAPI_ATTR XrResult XRAPI_CALL phone_xrSetAndroidApplicationThreadKHR(
    XrSession, XrAndroidThreadTypeKHR, uint32_t
) {
    return XR_SUCCESS;
}

static XRAPI_ATTR XrResult XRAPI_CALL phone_xrConvertTimespecTimeToTimeKHR(
    XrInstance, const struct timespec* timespecTime, XrTime* time
) {
    if (!timespecTime || !time) return XR_ERROR_VALIDATION_FAILURE;
    *time = (XrTime)timespecTime->tv_sec * 1000000000LL + (XrTime)timespecTime->tv_nsec;
    return XR_SUCCESS;
}

static XRAPI_ATTR XrResult XRAPI_CALL phone_xrConvertTimeToTimespecTimeKHR(
    XrInstance, XrTime time, struct timespec* timespecTime
) {
    if (!timespecTime) return XR_ERROR_VALIDATION_FAILURE;
    timespecTime->tv_sec = (time_t)(time / 1000000000LL);
    timespecTime->tv_nsec = (long)(time % 1000000000LL);
    return XR_SUCCESS;
}

static XRAPI_ATTR XrResult XRAPI_CALL phone_xrCreateHandTrackerEXT(
    XrSession, const XrHandTrackerCreateInfoEXT* createInfo, XrHandTrackerEXT* handTracker
) {
    if (!createInfo || !handTracker) return XR_ERROR_VALIDATION_FAILURE;
    auto* ht = new HandTrackerObj();
    ht->hand = createInfo->hand;
    std::lock_guard<std::mutex> lock(g_stateMutex);
    g_handTrackers.push_back(ht);
    *handTracker = reinterpret_cast<XrHandTrackerEXT>(ht);
    return XR_SUCCESS;
}

static XRAPI_ATTR XrResult XRAPI_CALL phone_xrDestroyHandTrackerEXT(XrHandTrackerEXT handTracker) {
    auto* ht = reinterpret_cast<HandTrackerObj*>(handTracker);
    if (!ht) return XR_SUCCESS;
    std::lock_guard<std::mutex> lock(g_stateMutex);
    g_handTrackers.erase(std::remove(g_handTrackers.begin(), g_handTrackers.end(), ht), g_handTrackers.end());
    delete ht;
    return XR_SUCCESS;
}

static XRAPI_ATTR XrResult XRAPI_CALL phone_xrLocateHandJointsEXT(
    XrHandTrackerEXT handTracker,
    const XrHandJointsLocateInfoEXT* locateInfo,
    XrHandJointLocationsEXT* locations
) {
    auto* ht = reinterpret_cast<HandTrackerObj*>(handTracker);
    if (!ht || !locateInfo || !locations) return XR_ERROR_VALIDATION_FAILURE;

    bool isRight = (ht->hand == XR_HAND_RIGHT_EXT);
    float side = isRight ? 1.0f : -1.0f;

    HandTouchState touch;
    {
        std::lock_guard<std::mutex> lock(g_sensorMutex);
        touch = g_handTouch;
    }
    bool pinching = isRight ? touch.rightPinch : touch.leftPinch;

    XrPosef basePose;
    {
        std::lock_guard<std::mutex> lock(g_stateMutex);
        basePose = getSpacePoseInLocalFloorLocked(reinterpret_cast<SpaceObj*>(locateInfo->baseSpace));
    }
    XrPosef handWorld = getHandPoseInLocalFloor(isRight, false);
    XrPosef handInBase = poseMul(poseInverse(basePose), handWorld);

    locations->isActive = XR_TRUE;
    const XrSpaceLocationFlags kValidFlags =
        XR_SPACE_LOCATION_ORIENTATION_VALID_BIT |
        XR_SPACE_LOCATION_POSITION_VALID_BIT |
        XR_SPACE_LOCATION_ORIENTATION_TRACKED_BIT |
        XR_SPACE_LOCATION_POSITION_TRACKED_BIT;

    // Anatomically laid-out 26 OpenXR hand joints (thumb + index curl toward pinch point when pinching)
    const uint32_t count = std::min(locations->jointCount, (uint32_t)XR_HAND_JOINT_COUNT_EXT);
    for (uint32_t j = 0; j < count; ++j) {
        Vec3 off {0.0f, 0.0f, 0.0f};
        float radius = 0.011f;
        switch (j) {
            case XR_HAND_JOINT_PALM_EXT: off = {0.0f, 0.0f, -0.04f}; radius = 0.020f; break;
            case XR_HAND_JOINT_WRIST_EXT: off = {0.0f, 0.0f, 0.02f}; radius = 0.022f; break;
            // Thumb (joints 2..5)
            case XR_HAND_JOINT_THUMB_METACARPAL_EXT: off = {-side * 0.025f, -0.005f, -0.015f}; break;
            case XR_HAND_JOINT_THUMB_PROXIMAL_EXT: off = {-side * 0.042f, -0.005f, -0.042f}; break;
            case XR_HAND_JOINT_THUMB_DISTAL_EXT: off = {-side * (pinching ? 0.022f : 0.052f), -0.004f, -0.068f}; break;
            case XR_HAND_JOINT_THUMB_TIP_EXT: off = {-side * (pinching ? 0.016f : 0.060f), 0.0f, -0.088f}; radius = 0.009f; break;
            // Index (joints 6..10)
            case XR_HAND_JOINT_INDEX_METACARPAL_EXT: off = {-side * 0.018f, 0.005f, -0.040f}; break;
            case XR_HAND_JOINT_INDEX_PROXIMAL_EXT: off = {-side * 0.020f, 0.006f, -0.078f}; break;
            case XR_HAND_JOINT_INDEX_INTERMEDIATE_EXT: off = {-side * 0.018f, pinching ? 0.002f : 0.006f, -0.100f}; break;
            case XR_HAND_JOINT_INDEX_DISTAL_EXT: off = {-side * 0.016f, pinching ? -0.001f : 0.005f, -0.112f}; break;
            case XR_HAND_JOINT_INDEX_TIP_EXT: off = {-side * 0.016f, pinching ? 0.0f : 0.004f, pinching ? -0.092f : -0.126f}; radius = 0.008f; break;
            // Middle (joints 11..15)
            case XR_HAND_JOINT_MIDDLE_METACARPAL_EXT: off = {0.0f, 0.006f, -0.042f}; break;
            case XR_HAND_JOINT_MIDDLE_PROXIMAL_EXT: off = {0.0f, 0.007f, -0.082f}; break;
            case XR_HAND_JOINT_MIDDLE_INTERMEDIATE_EXT: off = {0.0f, 0.007f, -0.110f}; break;
            case XR_HAND_JOINT_MIDDLE_DISTAL_EXT: off = {0.0f, 0.006f, -0.128f}; break;
            case XR_HAND_JOINT_MIDDLE_TIP_EXT: off = {0.0f, 0.005f, -0.142f}; radius = 0.008f; break;
            // Ring (joints 16..20)
            case XR_HAND_JOINT_RING_METACARPAL_EXT: off = {side * 0.016f, 0.004f, -0.040f}; break;
            case XR_HAND_JOINT_RING_PROXIMAL_EXT: off = {side * 0.018f, 0.004f, -0.078f}; break;
            case XR_HAND_JOINT_RING_INTERMEDIATE_EXT: off = {side * 0.018f, 0.004f, -0.104f}; break;
            case XR_HAND_JOINT_RING_DISTAL_EXT: off = {side * 0.018f, 0.003f, -0.120f}; break;
            case XR_HAND_JOINT_RING_TIP_EXT: off = {side * 0.018f, 0.002f, -0.132f}; radius = 0.008f; break;
            // Little (joints 21..25)
            case XR_HAND_JOINT_LITTLE_METACARPAL_EXT: off = {side * 0.030f, 0.0f, -0.036f}; break;
            case XR_HAND_JOINT_LITTLE_PROXIMAL_EXT: off = {side * 0.034f, 0.0f, -0.068f}; break;
            case XR_HAND_JOINT_LITTLE_INTERMEDIATE_EXT: off = {side * 0.034f, 0.0f, -0.088f}; break;
            case XR_HAND_JOINT_LITTLE_DISTAL_EXT: off = {side * 0.034f, -0.001f, -0.102f}; break;
            case XR_HAND_JOINT_LITTLE_TIP_EXT: off = {side * 0.034f, -0.002f, -0.114f}; radius = 0.007f; break;
        }
        XrPosef jLocal {{0, 0, 0, 1}, {off.x, off.y, off.z}};
        locations->jointLocations[j].locationFlags = kValidFlags;
        locations->jointLocations[j].pose = poseMul(handInBase, jLocal);
        locations->jointLocations[j].radius = radius;
    }

    // Populate chained XR_FB_hand_tracking_aim if caller requested it!
    for (auto* next = static_cast<XrBaseOutStructure*>(locations->next); next != nullptr; next = next->next) {
        if (next->type == XR_TYPE_HAND_TRACKING_AIM_STATE_FB) {
            auto* aim = reinterpret_cast<XrHandTrackingAimStateFB*>(next);
            aim->status = XR_HAND_TRACKING_AIM_COMPUTED_BIT_FB | XR_HAND_TRACKING_AIM_VALID_BIT_FB;
            if (pinching && g_profile.pinchIsTriggerClick) {
                aim->status |= XR_HAND_TRACKING_AIM_INDEX_PINCHING_BIT_FB;
            }
            XrPosef aimWorld = getHandPoseInLocalFloor(isRight, true);
            aim->aimPose = poseMul(poseInverse(basePose), aimWorld);
            aim->pinchStrengthIndex = (pinching && g_profile.pinchIsTriggerClick) ? 1.0f : 0.0f;
            aim->pinchStrengthMiddle = 0.0f;
            aim->pinchStrengthRing = 0.0f;
            aim->pinchStrengthLittle = 0.0f;
        }
    }

    return XR_SUCCESS;
}

static XRAPI_ATTR XrResult XRAPI_CALL phone_xrPerfSettingsSetPerformanceLevelEXT(
    XrSession, XrPerfSettingsDomainEXT, XrPerfSettingsLevelEXT
) {
    return XR_SUCCESS;
}

static XRAPI_ATTR XrResult XRAPI_CALL phone_xrEnumerateDisplayRefreshRatesFB(
    XrSession, uint32_t capacity, uint32_t* countOutput, float* rates
) {
    if (!countOutput) return XR_ERROR_VALIDATION_FAILURE;
    *countOutput = 1;
    if (capacity > 0 && rates) rates[0] = 60.0f;
    return XR_SUCCESS;
}

static XRAPI_ATTR XrResult XRAPI_CALL phone_xrGetDisplayRefreshRateFB(XrSession, float* displayRefreshRate) {
    if (!displayRefreshRate) return XR_ERROR_VALIDATION_FAILURE;
    *displayRefreshRate = 60.0f;
    return XR_SUCCESS;
}

static XRAPI_ATTR XrResult XRAPI_CALL phone_xrRequestDisplayRefreshRateFB(XrSession, float) {
    return XR_SUCCESS;
}

static XRAPI_ATTR XrResult XRAPI_CALL phone_xrEnumerateColorSpacesFB(
    XrSession, uint32_t capacity, uint32_t* countOutput, XrColorSpaceFB* colorSpaces
) {
    if (!countOutput) return XR_ERROR_VALIDATION_FAILURE;
    *countOutput = 1;
    if (capacity > 0 && colorSpaces) colorSpaces[0] = XR_COLOR_SPACE_REC709_FB;
    return XR_SUCCESS;
}

static XRAPI_ATTR XrResult XRAPI_CALL phone_xrSetColorSpaceFB(XrSession, const XrColorSpaceFB) {
    return XR_SUCCESS;
}

static XRAPI_ATTR XrResult XRAPI_CALL phone_xrUpdateSwapchainFB(XrSwapchain, const XrSwapchainStateBaseHeaderFB*) {
    return XR_SUCCESS;
}

static XRAPI_ATTR XrResult XRAPI_CALL phone_xrGetSwapchainStateFB(XrSwapchain, XrSwapchainStateBaseHeaderFB*) {
    return XR_SUCCESS;
}

static XRAPI_ATTR XrResult XRAPI_CALL phone_xrCreateFoveationProfileFB(
    XrSession, const XrFoveationProfileCreateInfoFB*, XrFoveationProfileFB* profile
) {
    if (profile) *profile = (XrFoveationProfileFB)(uintptr_t)0x464F5631ULL;
    return XR_SUCCESS;
}

static XRAPI_ATTR XrResult XRAPI_CALL phone_xrDestroyFoveationProfileFB(XrFoveationProfileFB) {
    return XR_SUCCESS;
}

static XRAPI_ATTR XrResult XRAPI_CALL phone_xrCreatePassthroughFB(
    XrSession, const XrPassthroughCreateInfoFB*, XrPassthroughFB* outPassthrough
) {
    if (outPassthrough) *outPassthrough = (XrPassthroughFB)(uintptr_t)0x50544831ULL;
    return XR_SUCCESS;
}

static XRAPI_ATTR XrResult XRAPI_CALL phone_xrDestroyPassthroughFB(XrPassthroughFB) {
    return XR_SUCCESS;
}

static XRAPI_ATTR XrResult XRAPI_CALL phone_xrPassthroughStartFB(XrPassthroughFB) {
    return XR_SUCCESS;
}

static XRAPI_ATTR XrResult XRAPI_CALL phone_xrPassthroughPauseFB(XrPassthroughFB) {
    return XR_SUCCESS;
}

static XRAPI_ATTR XrResult XRAPI_CALL phone_xrCreatePassthroughLayerFB(
    XrSession, const XrPassthroughLayerCreateInfoFB*, XrPassthroughLayerFB* outLayer
) {
    if (outLayer) *outLayer = (XrPassthroughLayerFB)(uintptr_t)0x50544C31ULL;
    return XR_SUCCESS;
}

static XRAPI_ATTR XrResult XRAPI_CALL phone_xrDestroyPassthroughLayerFB(XrPassthroughLayerFB) {
    return XR_SUCCESS;
}

static XRAPI_ATTR XrResult XRAPI_CALL phone_xrPassthroughLayerPauseFB(XrPassthroughLayerFB) {
    return XR_SUCCESS;
}

static XRAPI_ATTR XrResult XRAPI_CALL phone_xrPassthroughLayerResumeFB(XrPassthroughLayerFB) {
    return XR_SUCCESS;
}

static XRAPI_ATTR XrResult XRAPI_CALL phone_xrPassthroughLayerSetStyleFB(
    XrPassthroughLayerFB, const XrPassthroughStyleFB*
) {
    return XR_SUCCESS;
}

static XRAPI_ATTR XrResult XRAPI_CALL phone_xrGetVisibilityMaskKHR(
    XrSession, XrViewConfigurationType, uint32_t, XrVisibilityMaskTypeKHR, XrVisibilityMaskKHR* visibilityMask
) {
    if (!visibilityMask) return XR_ERROR_VALIDATION_FAILURE;
    visibilityMask->vertexCountOutput = 0;
    visibilityMask->indexCountOutput = 0;
    return XR_SUCCESS;
}

static XRAPI_ATTR XrResult XRAPI_CALL phone_xrSetDebugUtilsObjectNameEXT(
    XrInstance, const XrDebugUtilsObjectNameInfoEXT*
) {
    return XR_SUCCESS;
}

static XRAPI_ATTR XrResult XRAPI_CALL phone_xrCreateDebugUtilsMessengerEXT(
    XrInstance, const XrDebugUtilsMessengerCreateInfoEXT*, XrDebugUtilsMessengerEXT* messenger
) {
    if (messenger) *messenger = (XrDebugUtilsMessengerEXT)(uintptr_t)0x44424731ULL;
    return XR_SUCCESS;
}

static XRAPI_ATTR XrResult XRAPI_CALL phone_xrDestroyDebugUtilsMessengerEXT(XrDebugUtilsMessengerEXT) {
    return XR_SUCCESS;
}

static XRAPI_ATTR XrResult XRAPI_CALL phone_xrSubmitDebugUtilsMessageEXT(
    XrInstance, XrDebugUtilsMessageSeverityFlagsEXT, XrDebugUtilsMessageTypeFlagsEXT, const XrDebugUtilsMessengerCallbackDataEXT*
) {
    return XR_SUCCESS;
}

static XRAPI_ATTR XrResult XRAPI_CALL phone_xrSessionBeginDebugUtilsLabelRegionEXT(
    XrSession, const XrDebugUtilsLabelEXT*
) {
    return XR_SUCCESS;
}

static XRAPI_ATTR XrResult XRAPI_CALL phone_xrSessionEndDebugUtilsLabelRegionEXT(XrSession) {
    return XR_SUCCESS;
}

static XRAPI_ATTR XrResult XRAPI_CALL phone_xrSessionInsertDebugUtilsLabelEXT(
    XrSession, const XrDebugUtilsLabelEXT*
) {
    return XR_SUCCESS;
}

// Forward-declare exported xrInitializeLoaderKHR so xrGetInstanceProcAddr can return it
extern "C" XR_EXPORT XRAPI_ATTR XrResult XRAPI_CALL xrInitializeLoaderKHR(const XrLoaderInitInfoBaseHeaderKHR* loaderInitInfo);

} // namespace

// ============================================================================
// Exported OpenXR 1.0 / 1.1 C API Symbols (SONAME: libopenxr_loader.so)
// ============================================================================

#define FORWARD_TO_ORIG(fnName, ...)                                                    \
    do {                                                                                \
        if (g_useOrigRuntime.load()) {                                                  \
            static PFN_##fnName s_orig = nullptr;                                       \
            if (!s_orig) s_orig = (PFN_##fnName)resolveOrigSymbol(#fnName, (void*)&fnName); \
            if (s_orig) return s_orig(__VA_ARGS__);                                     \
        }                                                                               \
    } while (0)

extern "C" {

#pragma GCC visibility push(default)

// Also export JNI symbols directly so standard JNI resolution works even if RegisterNatives was skipped
JNIEXPORT void JNICALL Java_com_xrpatcher_runtime_PhoneXrOverlay_nativeOnSurfaceChanged(
    JNIEnv* env, jclass cls, jobject surface, jint width, jint height
) {
    jniOnSurfaceChanged(env, cls, surface, width, height);
}

JNIEXPORT void JNICALL Java_com_xrpatcher_runtime_PhoneXrOverlay_nativeOnSurfaceDestroyed(
    JNIEnv* env, jclass cls
) {
    jniOnSurfaceDestroyed(env, cls);
}

JNIEXPORT void JNICALL Java_com_xrpatcher_runtime_PhoneXrOverlay_nativeOnHandTouchState(
    JNIEnv* env, jclass cls,
    jboolean la, jfloat lx, jfloat ly, jboolean lp,
    jboolean ra, jfloat rx, jfloat ry, jboolean rp,
    jfloat dx, jfloat dy
) {
    jniOnHandTouchState(env, cls, la, lx, ly, lp, ra, rx, ry, rp, dx, dy);
}

JNIEXPORT void JNICALL Java_com_xrpatcher_runtime_PhoneXrOverlay_nativeOnDualControllerState(
    JNIEnv* env, jclass cls,
    jboolean la, jfloat lx, jfloat ly, jfloat lz, jboolean lp, jboolean lg,
    jboolean ra, jfloat rx, jfloat ry, jfloat rz, jboolean rp, jboolean rg,
    jfloat dx, jfloat dy
) {
    jniOnDualControllerState(env, cls, la, lx, ly, lz, lp, lg, ra, rx, ry, rz, rp, rg, dx, dy);
}

XRAPI_ATTR XrResult XRAPI_CALL xrInitializeLoaderKHR(const XrLoaderInitInfoBaseHeaderKHR* loaderInitInfo) {
    if (loaderInitInfo && loaderInitInfo->type == XR_TYPE_LOADER_INIT_INFO_ANDROID_KHR) {
        const auto* androidInfo = reinterpret_cast<const XrLoaderInitInfoAndroidKHR*>(loaderInitInfo);
        if (androidInfo->applicationVM && androidInfo->applicationContext) {
            g_vm = static_cast<JavaVM*>(androidInfo->applicationVM);
            JNIEnv* env = nullptr;
            bool didAttach = false;
            if (g_vm->GetEnv((void**)&env, JNI_VERSION_1_6) == JNI_EDETACHED) {
                if (g_vm->AttachCurrentThread(&env, nullptr) == JNI_OK) didAttach = true;
            }
            if (env) {
                if (g_appContext) env->DeleteGlobalRef(g_appContext);
                g_appContext = env->NewGlobalRef(static_cast<jobject>(androidInfo->applicationContext));
                if (didAttach) g_vm->DetachCurrentThread();
            }
        }
    }

    // Forward to original loader too (via xrGetInstanceProcAddr first, then dlsym) so Quest / Monado brokers initialize cleanly!
    auto origInit = (PFN_xrInitializeLoaderKHR)resolveOrigProc(XR_NULL_HANDLE, "xrInitializeLoaderKHR", (void*)&xrInitializeLoaderKHR);
    if (origInit) {
        XrResult res = origInit(loaderInitInfo);
        if (XR_SUCCEEDED(res)) {
            return res;
        }
        LOGW("Original xrInitializeLoaderKHR returned %d; phone runtime remains ready", (int)res);
    }
    return XR_SUCCESS;
}

XRAPI_ATTR XrResult XRAPI_CALL xrEnumerateApiLayerProperties(
    uint32_t propertyCapacityInput, uint32_t* propertyCountOutput, XrApiLayerProperties* properties
) {
    if (!g_phoneRuntimeActive.load()) {
        auto origFn = (PFN_xrEnumerateApiLayerProperties)resolveOrigProc(XR_NULL_HANDLE, "xrEnumerateApiLayerProperties", (void*)&xrEnumerateApiLayerProperties);
        if (origFn) {
            XrResult r = origFn(propertyCapacityInput, propertyCountOutput, properties);
            if (XR_SUCCEEDED(r)) return r;
        }
    }
    if (!propertyCountOutput) return XR_ERROR_VALIDATION_FAILURE;
    *propertyCountOutput = 0;
    return XR_SUCCESS;
}

XRAPI_ATTR XrResult XRAPI_CALL xrEnumerateInstanceExtensionProperties(
    const char* layerName,
    uint32_t propertyCapacityInput,
    uint32_t* propertyCountOutput,
    XrExtensionProperties* properties
) {
    if (!g_phoneRuntimeActive.load()) {
        auto origFn = (PFN_xrEnumerateInstanceExtensionProperties)resolveOrigProc(
            XR_NULL_HANDLE, "xrEnumerateInstanceExtensionProperties", (void*)&xrEnumerateInstanceExtensionProperties
        );
        if (origFn) {
            XrResult r = origFn(layerName, propertyCapacityInput, propertyCountOutput, properties);
            if (XR_SUCCEEDED(r) && propertyCountOutput && *propertyCountOutput > 0) {
                return r;
            }
            LOGI("No system OpenXR runtime found (err=%d); activating built-in Phone OpenXR runtime", (int)r);
            g_useOrigRuntime.store(false);
            g_phoneRuntimeActive.store(true);
        }
    }
    if (!propertyCountOutput) return XR_ERROR_VALIDATION_FAILURE;
    const uint32_t count = (uint32_t)(sizeof(kPhoneExtensions) / sizeof(kPhoneExtensions[0]));
    *propertyCountOutput = count;
    if (propertyCapacityInput == 0) return XR_SUCCESS;
    if (propertyCapacityInput < count) return XR_ERROR_SIZE_INSUFFICIENT;
    if (properties) {
        for (uint32_t i = 0; i < count; ++i) {
            properties[i].type = XR_TYPE_EXTENSION_PROPERTIES;
            strncpy(properties[i].extensionName, kPhoneExtensions[i].extensionName, XR_MAX_EXTENSION_NAME_SIZE - 1);
            properties[i].extensionName[XR_MAX_EXTENSION_NAME_SIZE - 1] = '\0';
            properties[i].extensionVersion = kPhoneExtensions[i].extensionVersion;
        }
    }
    return XR_SUCCESS;
}

XRAPI_ATTR XrResult XRAPI_CALL xrCreateInstance(const XrInstanceCreateInfo* createInfo, XrInstance* instance) {
    if (!createInfo || !instance) return XR_ERROR_VALIDATION_FAILURE;

    // Extract Android context from XR_KHR_android_create_instance if caller didn't call xrInitializeLoaderKHR
    for (const auto* next = static_cast<const XrBaseInStructure*>(createInfo->next); next != nullptr; next = next->next) {
        if (next->type == XR_TYPE_INSTANCE_CREATE_INFO_ANDROID_KHR) {
            const auto* ainfo = reinterpret_cast<const XrInstanceCreateInfoAndroidKHR*>(next);
            if (ainfo->applicationVM && ainfo->applicationActivity && !g_appContext) {
                g_vm = static_cast<JavaVM*>(ainfo->applicationVM);
                JNIEnv* env = nullptr;
                bool didAttach = false;
                if (g_vm->GetEnv((void**)&env, JNI_VERSION_1_6) == JNI_EDETACHED) {
                    if (g_vm->AttachCurrentThread(&env, nullptr) == JNI_OK) didAttach = true;
                }
                if (env) {
                    g_appContext = env->NewGlobalRef(static_cast<jobject>(ainfo->applicationActivity));
                    if (didAttach) g_vm->DetachCurrentThread();
                }
            }
        }
    }

    // First try the APK's original Quest/Khronos OpenXR loader (100% native on Meta Quest & Monado!)
    if (!g_phoneRuntimeActive.load()) {
        auto origCreate = (PFN_xrCreateInstance)resolveOrigProc(XR_NULL_HANDLE, "xrCreateInstance", (void*)&xrCreateInstance);
        if (origCreate) {
            XrResult r = origCreate(createInfo, instance);
            if (XR_SUCCEEDED(r)) {
                g_origInstance = *instance;
                g_useOrigRuntime.store(true);
                LOGI("Using native system OpenXR runtime via libopenxr_orignl.so");
                return r;
            }
            LOGI("Original xrCreateInstance failed (%d); booting built-in Phone OpenXR runtime", (int)r);
        }
    }

    g_useOrigRuntime.store(false);
    g_phoneRuntimeActive.store(true);

    {
        std::lock_guard<std::mutex> lock(g_stateMutex);
        g_instanceCreated = true;
        g_eventQueue.clear();
        g_sessionState = XR_SESSION_STATE_UNKNOWN;
    }

    attachPhoneXrOverlay();
    startSensorThread();

    *instance = (XrInstance)(uintptr_t)0x5852494EULL;
    LOGI("Phone OpenXR 1.0/1.1 instance created (app=%s)", createInfo->applicationInfo.applicationName);
    return XR_SUCCESS;
}

XRAPI_ATTR XrResult XRAPI_CALL xrDestroyInstance(XrInstance instance) {
    FORWARD_TO_ORIG(xrDestroyInstance, instance);
    g_sensorThreadRunning.store(false);
    std::lock_guard<std::mutex> lock(g_stateMutex);
    g_instanceCreated = false;
    g_sessionCreated = false;
    g_sessionRunning = false;
    g_eventQueue.clear();
    return XR_SUCCESS;
}

XRAPI_ATTR XrResult XRAPI_CALL xrGetInstanceProperties(XrInstance instance, XrInstanceProperties* props) {
    FORWARD_TO_ORIG(xrGetInstanceProperties, instance, props);
    if (!props) return XR_ERROR_VALIDATION_FAILURE;
    props->runtimeVersion = XR_MAKE_VERSION(1, 0, 34);
    strncpy(props->runtimeName, "XR Patcher Phone OpenXR Runtime", XR_MAX_RUNTIME_NAME_SIZE - 1);
    props->runtimeName[XR_MAX_RUNTIME_NAME_SIZE - 1] = '\0';
    return XR_SUCCESS;
}

XRAPI_ATTR XrResult XRAPI_CALL xrGetSystem(XrInstance instance, const XrSystemGetInfo* getInfo, XrSystemId* systemId) {
    FORWARD_TO_ORIG(xrGetSystem, instance, getInfo, systemId);
    if (!getInfo || !systemId) return XR_ERROR_VALIDATION_FAILURE;
    if (getInfo->formFactor != XR_FORM_FACTOR_HEAD_MOUNTED_DISPLAY) {
        return XR_ERROR_FORM_FACTOR_UNSUPPORTED;
    }
    *systemId = (XrSystemId)1;
    return XR_SUCCESS;
}

XRAPI_ATTR XrResult XRAPI_CALL xrGetSystemProperties(
    XrInstance instance, XrSystemId systemId, XrSystemProperties* props
) {
    FORWARD_TO_ORIG(xrGetSystemProperties, instance, systemId, props);
    if (!props) return XR_ERROR_VALIDATION_FAILURE;
    props->systemId = systemId;
    props->vendorId = 0x5852;
    strncpy(props->systemName, "XR Patcher Phone Stereo HMD", XR_MAX_SYSTEM_NAME_SIZE - 1);
    props->systemName[XR_MAX_SYSTEM_NAME_SIZE - 1] = '\0';
    props->graphicsProperties.maxSwapchainImageWidth = 4096;
    props->graphicsProperties.maxSwapchainImageHeight = 4096;
    props->graphicsProperties.maxLayerCount = 16;
    props->trackingProperties.orientationTracking = XR_TRUE;
    props->trackingProperties.positionTracking = XR_TRUE;

    for (auto* next = static_cast<XrBaseOutStructure*>(props->next); next != nullptr; next = next->next) {
        if (next->type == XR_TYPE_SYSTEM_HAND_TRACKING_PROPERTIES_EXT) {
            // Treat hands strictly as standard Left & Right VR controllers (no 3D articulated hand mesh)
            reinterpret_cast<XrSystemHandTrackingPropertiesEXT*>(next)->supportsHandTracking = XR_FALSE;
        } else if (next->type == XR_TYPE_SYSTEM_COLOR_SPACE_PROPERTIES_FB) {
            reinterpret_cast<XrSystemColorSpacePropertiesFB*>(next)->colorSpace = XR_COLOR_SPACE_REC709_FB;
        }
    }
    return XR_SUCCESS;
}

XRAPI_ATTR XrResult XRAPI_CALL xrEnumerateViewConfigurations(
    XrInstance instance, XrSystemId systemId, uint32_t cap, uint32_t* countOut, XrViewConfigurationType* configs
) {
    FORWARD_TO_ORIG(xrEnumerateViewConfigurations, instance, systemId, cap, countOut, configs);
    if (!countOut) return XR_ERROR_VALIDATION_FAILURE;
    *countOut = 1;
    if (cap > 0 && configs) configs[0] = XR_VIEW_CONFIGURATION_TYPE_PRIMARY_STEREO;
    return XR_SUCCESS;
}

XRAPI_ATTR XrResult XRAPI_CALL xrGetViewConfigurationProperties(
    XrInstance instance, XrSystemId systemId, XrViewConfigurationType viewConfigType, XrViewConfigurationProperties* props
) {
    FORWARD_TO_ORIG(xrGetViewConfigurationProperties, instance, systemId, viewConfigType, props);
    if (!props) return XR_ERROR_VALIDATION_FAILURE;
    props->viewConfigurationType = viewConfigType;
    props->fovMutable = XR_TRUE;
    return XR_SUCCESS;
}

XRAPI_ATTR XrResult XRAPI_CALL xrEnumerateViewConfigurationViews(
    XrInstance instance, XrSystemId systemId, XrViewConfigurationType viewConfigType,
    uint32_t cap, uint32_t* countOut, XrViewConfigurationView* views
) {
    FORWARD_TO_ORIG(xrEnumerateViewConfigurationViews, instance, systemId, viewConfigType, cap, countOut, views);
    if (!countOut) return XR_ERROR_VALIDATION_FAILURE;
    *countOut = 2;
    if (cap == 0) return XR_SUCCESS;
    if (cap < 2) return XR_ERROR_SIZE_INSUFFICIENT;
    if (views) {
        for (int i = 0; i < 2; ++i) {
            views[i].recommendedImageRectWidth = 1024;
            views[i].maxImageRectWidth = 2048;
            views[i].recommendedImageRectHeight = 1024;
            views[i].maxImageRectHeight = 2048;
            views[i].recommendedSwapchainSampleCount = 1;
            views[i].maxSwapchainSampleCount = 4;
        }
    }
    return XR_SUCCESS;
}

XRAPI_ATTR XrResult XRAPI_CALL xrEnumerateEnvironmentBlendModes(
    XrInstance instance, XrSystemId systemId, XrViewConfigurationType viewConfigType,
    uint32_t cap, uint32_t* countOut, XrEnvironmentBlendMode* modes
) {
    FORWARD_TO_ORIG(xrEnumerateEnvironmentBlendModes, instance, systemId, viewConfigType, cap, countOut, modes);
    if (!countOut) return XR_ERROR_VALIDATION_FAILURE;
    *countOut = 1;
    if (cap > 0 && modes) modes[0] = XR_ENVIRONMENT_BLEND_MODE_OPAQUE;
    return XR_SUCCESS;
}

XRAPI_ATTR XrResult XRAPI_CALL xrCreateSession(
    XrInstance instance, const XrSessionCreateInfo* createInfo, XrSession* session
) {
    FORWARD_TO_ORIG(xrCreateSession, instance, createInfo, session);
    if (!createInfo || !session) return XR_ERROR_VALIDATION_FAILURE;

    for (const auto* next = static_cast<const XrBaseInStructure*>(createInfo->next); next != nullptr; next = next->next) {
        if (next->type == XR_TYPE_GRAPHICS_BINDING_OPENGL_ES_ANDROID_KHR) {
            const auto* gl = reinterpret_cast<const XrGraphicsBindingOpenGLESAndroidKHR*>(next);
            g_appEglDisplay = gl->display;
            g_appEglConfig = gl->config;
            g_appEglContext = gl->context;
            LOGI("Bound GLES session: display=%p config=%p ctx=%p", gl->display, gl->config, gl->context);
        }
    }

    {
        std::lock_guard<std::mutex> lock(g_stateMutex);
        g_sessionCreated = true;
        g_sessionRunning = false;
        g_eventQueue.clear();
        enqueueSessionStateLocked(XR_SESSION_STATE_IDLE);
        enqueueSessionStateLocked(XR_SESSION_STATE_READY);
    }

    *session = (XrSession)(uintptr_t)0x58525345ULL;
    return XR_SUCCESS;
}

XRAPI_ATTR XrResult XRAPI_CALL xrDestroySession(XrSession session) {
    FORWARD_TO_ORIG(xrDestroySession, session);
    if (g_appEglDisplay != EGL_NO_DISPLAY) {
        if (g_compEglSurface != EGL_NO_SURFACE) {
            eglDestroySurface(g_appEglDisplay, g_compEglSurface);
            g_compEglSurface = EGL_NO_SURFACE;
        }
        if (g_compEglContext != EGL_NO_CONTEXT) {
            eglDestroyContext(g_appEglDisplay, g_compEglContext);
            g_compEglContext = EGL_NO_CONTEXT;
        }
    }
    g_prog2D = 0;
    g_progArray = 0;
    g_compVao = 0;
    std::lock_guard<std::mutex> lock(g_stateMutex);
    g_sessionCreated = false;
    g_sessionRunning = false;
    return XR_SUCCESS;
}

XRAPI_ATTR XrResult XRAPI_CALL xrBeginSession(XrSession session, const XrSessionBeginInfo* beginInfo) {
    FORWARD_TO_ORIG(xrBeginSession, session, beginInfo);
    std::lock_guard<std::mutex> lock(g_stateMutex);
    g_sessionRunning = true;
    enqueueSessionStateLocked(XR_SESSION_STATE_SYNCHRONIZED);
    enqueueSessionStateLocked(XR_SESSION_STATE_VISIBLE);
    enqueueSessionStateLocked(XR_SESSION_STATE_FOCUSED);
    enqueueInteractionProfileChangedLocked();
    return XR_SUCCESS;
}

XRAPI_ATTR XrResult XRAPI_CALL xrEndSession(XrSession session) {
    FORWARD_TO_ORIG(xrEndSession, session);
    std::lock_guard<std::mutex> lock(g_stateMutex);
    g_sessionRunning = false;
    enqueueSessionStateLocked(XR_SESSION_STATE_STOPPING);
    enqueueSessionStateLocked(XR_SESSION_STATE_IDLE);
    return XR_SUCCESS;
}

XRAPI_ATTR XrResult XRAPI_CALL xrRequestExitSession(XrSession session) {
    FORWARD_TO_ORIG(xrRequestExitSession, session);
    std::lock_guard<std::mutex> lock(g_stateMutex);
    enqueueSessionStateLocked(XR_SESSION_STATE_EXITING);
    return XR_SUCCESS;
}

XRAPI_ATTR XrResult XRAPI_CALL xrPollEvent(XrInstance instance, XrEventDataBuffer* eventData) {
    FORWARD_TO_ORIG(xrPollEvent, instance, eventData);
    if (!eventData) return XR_ERROR_VALIDATION_FAILURE;
    std::lock_guard<std::mutex> lock(g_stateMutex);
    if (g_eventQueue.empty()) return XR_EVENT_UNAVAILABLE;
    *eventData = g_eventQueue.front();
    g_eventQueue.pop_front();
    return XR_SUCCESS;
}

XRAPI_ATTR XrResult XRAPI_CALL xrEnumerateReferenceSpaces(
    XrSession session, uint32_t cap, uint32_t* countOut, XrReferenceSpaceType* spaces
) {
    FORWARD_TO_ORIG(xrEnumerateReferenceSpaces, session, cap, countOut, spaces);
    if (!countOut) return XR_ERROR_VALIDATION_FAILURE;
    static const XrReferenceSpaceType kSpaces[] = {
        XR_REFERENCE_SPACE_TYPE_VIEW,
        XR_REFERENCE_SPACE_TYPE_LOCAL,
        XR_REFERENCE_SPACE_TYPE_STAGE,
        XR_REFERENCE_SPACE_TYPE_LOCAL_FLOOR_EXT,
    };
    *countOut = 4;
    if (cap == 0) return XR_SUCCESS;
    if (cap < 4) return XR_ERROR_SIZE_INSUFFICIENT;
    if (spaces) memcpy(spaces, kSpaces, sizeof(kSpaces));
    return XR_SUCCESS;
}

XRAPI_ATTR XrResult XRAPI_CALL xrCreateReferenceSpace(
    XrSession session, const XrReferenceSpaceCreateInfo* createInfo, XrSpace* space
) {
    FORWARD_TO_ORIG(xrCreateReferenceSpace, session, createInfo, space);
    if (!createInfo || !space) return XR_ERROR_VALIDATION_FAILURE;
    auto* sp = new SpaceObj();
    sp->kind = SpaceKind::REFERENCE;
    sp->refType = createInfo->referenceSpaceType;
    sp->poseInSpace = createInfo->poseInReferenceSpace;
    std::lock_guard<std::mutex> lock(g_stateMutex);
    g_spaces.push_back(sp);
    *space = reinterpret_cast<XrSpace>(sp);
    return XR_SUCCESS;
}

XRAPI_ATTR XrResult XRAPI_CALL xrGetReferenceSpaceBoundsRect(
    XrSession session, XrReferenceSpaceType refSpaceType, XrExtent2Df* bounds
) {
    FORWARD_TO_ORIG(xrGetReferenceSpaceBoundsRect, session, refSpaceType, bounds);
    if (!bounds) return XR_ERROR_VALIDATION_FAILURE;
    bounds->width = 2.0f;
    bounds->height = 2.0f;
    return XR_SUCCESS;
}

XRAPI_ATTR XrResult XRAPI_CALL xrCreateActionSpace(
    XrSession session, const XrActionSpaceCreateInfo* createInfo, XrSpace* space
) {
    FORWARD_TO_ORIG(xrCreateActionSpace, session, createInfo, space);
    if (!createInfo || !space) return XR_ERROR_VALIDATION_FAILURE;
    auto* sp = new SpaceObj();
    sp->kind = SpaceKind::ACTION;
    sp->action = createInfo->action;
    sp->subactionPath = createInfo->subactionPath;
    sp->poseInSpace = createInfo->poseInActionSpace;
    std::lock_guard<std::mutex> lock(g_stateMutex);
    g_spaces.push_back(sp);
    *space = reinterpret_cast<XrSpace>(sp);
    return XR_SUCCESS;
}

XRAPI_ATTR XrResult XRAPI_CALL xrDestroySpace(XrSpace space) {
    FORWARD_TO_ORIG(xrDestroySpace, space);
    auto* sp = reinterpret_cast<SpaceObj*>(space);
    if (!sp) return XR_SUCCESS;
    std::lock_guard<std::mutex> lock(g_stateMutex);
    g_spaces.erase(std::remove(g_spaces.begin(), g_spaces.end(), sp), g_spaces.end());
    delete sp;
    return XR_SUCCESS;
}

XRAPI_ATTR XrResult XRAPI_CALL xrLocateSpace(
    XrSpace space, XrSpace baseSpace, XrTime time, XrSpaceLocation* location
) {
    FORWARD_TO_ORIG(xrLocateSpace, space, baseSpace, time, location);
    if (!location) return XR_ERROR_VALIDATION_FAILURE;

    XrPosef targetWorld, baseWorld;
    {
        std::lock_guard<std::mutex> lock(g_stateMutex);
        targetWorld = getSpacePoseInLocalFloorLocked(reinterpret_cast<SpaceObj*>(space));
        baseWorld = getSpacePoseInLocalFloorLocked(reinterpret_cast<SpaceObj*>(baseSpace));
    }

    location->locationFlags =
        XR_SPACE_LOCATION_ORIENTATION_VALID_BIT |
        XR_SPACE_LOCATION_POSITION_VALID_BIT |
        XR_SPACE_LOCATION_ORIENTATION_TRACKED_BIT |
        XR_SPACE_LOCATION_POSITION_TRACKED_BIT;
    location->pose = poseMul(poseInverse(baseWorld), targetWorld);

    for (auto* next = static_cast<XrBaseOutStructure*>(location->next); next != nullptr; next = next->next) {
        if (next->type == XR_TYPE_SPACE_VELOCITY) {
            auto* vel = reinterpret_cast<XrSpaceVelocity*>(next);
            vel->velocityFlags = XR_SPACE_VELOCITY_LINEAR_VALID_BIT | XR_SPACE_VELOCITY_ANGULAR_VALID_BIT;
            vel->linearVelocity = {0, 0, 0};
            vel->angularVelocity = {0, 0, 0};
        }
    }
    return XR_SUCCESS;
}

XRAPI_ATTR XrResult XRAPI_CALL xrLocateSpaces(
    XrSession session, const XrSpacesLocateInfo* locateInfo, XrSpaceLocations* spaceLocations
) {
    FORWARD_TO_ORIG(xrLocateSpaces, session, locateInfo, spaceLocations);
    if (!locateInfo || !spaceLocations) return XR_ERROR_VALIDATION_FAILURE;
    const uint32_t count = std::min(locateInfo->spaceCount, spaceLocations->locationCount);
    for (uint32_t i = 0; i < count; ++i) {
        XrSpaceLocation loc {XR_TYPE_SPACE_LOCATION, nullptr, 0, {{0, 0, 0, 1}, {0, 0, 0}}};
        xrLocateSpace(locateInfo->spaces[i], locateInfo->baseSpace, locateInfo->time, &loc);
        spaceLocations->locations[i].locationFlags = loc.locationFlags;
        spaceLocations->locations[i].pose = loc.pose;
    }
    return XR_SUCCESS;
}

XRAPI_ATTR XrResult XRAPI_CALL xrEnumerateSwapchainFormats(
    XrSession session, uint32_t cap, uint32_t* countOut, int64_t* formats
) {
    FORWARD_TO_ORIG(xrEnumerateSwapchainFormats, session, cap, countOut, formats);
    if (!countOut) return XR_ERROR_VALIDATION_FAILURE;
    static const int64_t kFormats[] = {
        GL_SRGB8_ALPHA8,
        GL_RGBA8,
        GL_RGBA16F,
        GL_RGB10_A2,
        GL_DEPTH_COMPONENT24,
        GL_DEPTH24_STENCIL8,
        GL_DEPTH_COMPONENT32F,
        GL_DEPTH32F_STENCIL8,
        GL_DEPTH_COMPONENT16,
    };
    const uint32_t n = (uint32_t)(sizeof(kFormats) / sizeof(kFormats[0]));
    *countOut = n;
    if (cap == 0) return XR_SUCCESS;
    if (cap < n) return XR_ERROR_SIZE_INSUFFICIENT;
    if (formats) memcpy(formats, kFormats, sizeof(kFormats));
    return XR_SUCCESS;
}

XRAPI_ATTR XrResult XRAPI_CALL xrCreateSwapchain(
    XrSession session, const XrSwapchainCreateInfo* createInfo, XrSwapchain* swapchain
) {
    FORWARD_TO_ORIG(xrCreateSwapchain, session, createInfo, swapchain);
    if (!createInfo || !swapchain) return XR_ERROR_VALIDATION_FAILURE;

    auto* sc = new SwapchainObj();
    sc->info = *createInfo;
    sc->isCubemap = (createInfo->faceCount == 6);
    sc->isArray = (!sc->isCubemap && createInfo->arraySize > 1);

    const uint32_t imgCount = (createInfo->createFlags & XR_SWAPCHAIN_CREATE_STATIC_IMAGE_BIT) ? 1u : 3u;
    const uint32_t w = std::max(1u, createInfo->width);
    const uint32_t h = std::max(1u, createInfo->height);
    const uint32_t levels = std::max(1u, createInfo->mipCount);
    const uint32_t layers = std::max(1u, createInfo->arraySize);
    GLenum internalFormat = (GLenum)createInfo->format;
    // Normalize unsized formats to sized GLES3 formats required by glTexStorage2D/3D
    if (internalFormat == 0 || internalFormat == GL_RGBA) internalFormat = GL_RGBA8;
    else if (internalFormat == GL_RGB) internalFormat = GL_RGB8;
    else if (internalFormat == GL_DEPTH_COMPONENT) internalFormat = GL_DEPTH_COMPONENT24;
    else if (internalFormat == GL_DEPTH_STENCIL) internalFormat = GL_DEPTH24_STENCIL8;
    sc->isSrgb = (internalFormat == GL_SRGB8_ALPHA8 || internalFormat == GL_SRGB8);

    // Ensure a valid GLES context is current while allocating swapchain textures
    EGLContext prevCtx = eglGetCurrentContext();
    EGLSurface prevDraw = eglGetCurrentSurface(EGL_DRAW);
    EGLSurface prevRead = eglGetCurrentSurface(EGL_READ);
    EGLSurface tempPbuffer = EGL_NO_SURFACE;
    bool madeTempCurrent = false;
    if (prevCtx == EGL_NO_CONTEXT && g_appEglDisplay != EGL_NO_DISPLAY && g_appEglContext != EGL_NO_CONTEXT) {
        EGLConfig pbCfg = g_appEglConfig;
        if (!pbCfg) {
            const EGLint pbAttribs[] = {EGL_SURFACE_TYPE, EGL_PBUFFER_BIT, EGL_RENDERABLE_TYPE, EGL_OPENGL_ES3_BIT, EGL_NONE};
            EGLint n = 0;
            eglChooseConfig(g_appEglDisplay, pbAttribs, &pbCfg, 1, &n);
        }
        if (pbCfg) {
            const EGLint surfAttribs[] = {EGL_WIDTH, 1, EGL_HEIGHT, 1, EGL_NONE};
            tempPbuffer = eglCreatePbufferSurface(g_appEglDisplay, pbCfg, surfAttribs);
            if (tempPbuffer != EGL_NO_SURFACE &&
                eglMakeCurrent(g_appEglDisplay, tempPbuffer, tempPbuffer, g_appEglContext)) {
                madeTempCurrent = true;
            }
        }
    }

    sc->textures.resize(imgCount, 0);
    glGenTextures((GLsizei)imgCount, sc->textures.data());

    GLint prevTex2D = 0, prevTexArr = 0, prevTexCube = 0;
    glGetIntegerv(GL_TEXTURE_BINDING_2D, &prevTex2D);
    glGetIntegerv(GL_TEXTURE_BINDING_2D_ARRAY, &prevTexArr);
    glGetIntegerv(GL_TEXTURE_BINDING_CUBE_MAP, &prevTexCube);
    while (glGetError() != GL_NO_ERROR) {}

    for (uint32_t i = 0; i < imgCount; ++i) {
        if (sc->isCubemap) {
            glBindTexture(GL_TEXTURE_CUBE_MAP, sc->textures[i]);
            glTexStorage2D(GL_TEXTURE_CUBE_MAP, (GLsizei)levels, internalFormat, (GLsizei)w, (GLsizei)h);
            if (glGetError() != GL_NO_ERROR) {
                glTexStorage2D(GL_TEXTURE_CUBE_MAP, (GLsizei)levels, GL_RGBA8, (GLsizei)w, (GLsizei)h);
            }
            glTexParameteri(GL_TEXTURE_CUBE_MAP, GL_TEXTURE_MIN_FILTER, GL_LINEAR);
            glTexParameteri(GL_TEXTURE_CUBE_MAP, GL_TEXTURE_MAG_FILTER, GL_LINEAR);
            glTexParameteri(GL_TEXTURE_CUBE_MAP, GL_TEXTURE_WRAP_S, GL_CLAMP_TO_EDGE);
            glTexParameteri(GL_TEXTURE_CUBE_MAP, GL_TEXTURE_WRAP_T, GL_CLAMP_TO_EDGE);
        } else if (sc->isArray) {
            glBindTexture(GL_TEXTURE_2D_ARRAY, sc->textures[i]);
            glTexStorage3D(GL_TEXTURE_2D_ARRAY, (GLsizei)levels, internalFormat, (GLsizei)w, (GLsizei)h, (GLsizei)layers);
            if (glGetError() != GL_NO_ERROR) {
                glTexStorage3D(GL_TEXTURE_2D_ARRAY, (GLsizei)levels, GL_RGBA8, (GLsizei)w, (GLsizei)h, (GLsizei)layers);
            }
            glTexParameteri(GL_TEXTURE_2D_ARRAY, GL_TEXTURE_MIN_FILTER, GL_LINEAR);
            glTexParameteri(GL_TEXTURE_2D_ARRAY, GL_TEXTURE_MAG_FILTER, GL_LINEAR);
            glTexParameteri(GL_TEXTURE_2D_ARRAY, GL_TEXTURE_WRAP_S, GL_CLAMP_TO_EDGE);
            glTexParameteri(GL_TEXTURE_2D_ARRAY, GL_TEXTURE_WRAP_T, GL_CLAMP_TO_EDGE);
        } else {
            glBindTexture(GL_TEXTURE_2D, sc->textures[i]);
            glTexStorage2D(GL_TEXTURE_2D, (GLsizei)levels, internalFormat, (GLsizei)w, (GLsizei)h);
            if (glGetError() != GL_NO_ERROR) {
                glTexStorage2D(GL_TEXTURE_2D, (GLsizei)levels, GL_RGBA8, (GLsizei)w, (GLsizei)h);
            }
            glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MIN_FILTER, GL_LINEAR);
            glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MAG_FILTER, GL_LINEAR);
            glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_S, GL_CLAMP_TO_EDGE);
            glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_T, GL_CLAMP_TO_EDGE);
        }
    }

    glBindTexture(GL_TEXTURE_2D, (GLuint)prevTex2D);
    glBindTexture(GL_TEXTURE_2D_ARRAY, (GLuint)prevTexArr);
    glBindTexture(GL_TEXTURE_CUBE_MAP, (GLuint)prevTexCube);
    while (glGetError() != GL_NO_ERROR) {}

    if (madeTempCurrent) {
        eglMakeCurrent(g_appEglDisplay, prevDraw, prevRead, prevCtx);
    }
    if (tempPbuffer != EGL_NO_SURFACE) {
        eglDestroySurface(g_appEglDisplay, tempPbuffer);
    }

    std::lock_guard<std::mutex> lock(g_stateMutex);
    g_swapchains.push_back(sc);
    *swapchain = reinterpret_cast<XrSwapchain>(sc);
    return XR_SUCCESS;
}

XRAPI_ATTR XrResult XRAPI_CALL xrDestroySwapchain(XrSwapchain swapchain) {
    FORWARD_TO_ORIG(xrDestroySwapchain, swapchain);
    auto* sc = reinterpret_cast<SwapchainObj*>(swapchain);
    if (!sc) return XR_SUCCESS;
    if (!sc->textures.empty() && eglGetCurrentContext() != EGL_NO_CONTEXT) {
        glDeleteTextures((GLsizei)sc->textures.size(), sc->textures.data());
    }
    std::lock_guard<std::mutex> lock(g_stateMutex);
    g_swapchains.erase(std::remove(g_swapchains.begin(), g_swapchains.end(), sc), g_swapchains.end());
    delete sc;
    return XR_SUCCESS;
}

XRAPI_ATTR XrResult XRAPI_CALL xrEnumerateSwapchainImages(
    XrSwapchain swapchain, uint32_t cap, uint32_t* countOut, XrSwapchainImageBaseHeader* images
) {
    FORWARD_TO_ORIG(xrEnumerateSwapchainImages, swapchain, cap, countOut, images);
    auto* sc = reinterpret_cast<SwapchainObj*>(swapchain);
    if (!sc || !countOut) return XR_ERROR_VALIDATION_FAILURE;
    const uint32_t n = (uint32_t)sc->textures.size();
    *countOut = n;
    if (cap == 0) return XR_SUCCESS;
    if (cap < n) return XR_ERROR_SIZE_INSUFFICIENT;
    auto* glImgs = reinterpret_cast<XrSwapchainImageOpenGLESKHR*>(images);
    for (uint32_t i = 0; i < n; ++i) {
        glImgs[i].type = XR_TYPE_SWAPCHAIN_IMAGE_OPENGL_ES_KHR;
        glImgs[i].image = sc->textures[i];
    }
    return XR_SUCCESS;
}

XRAPI_ATTR XrResult XRAPI_CALL xrAcquireSwapchainImage(
    XrSwapchain swapchain, const XrSwapchainImageAcquireInfo* acquireInfo, uint32_t* index
) {
    FORWARD_TO_ORIG(xrAcquireSwapchainImage, swapchain, acquireInfo, index);
    auto* sc = reinterpret_cast<SwapchainObj*>(swapchain);
    if (!sc || !index || sc->textures.empty()) return XR_ERROR_VALIDATION_FAILURE;
    uint32_t idx = sc->nextAcquire % (uint32_t)sc->textures.size();
    sc->lastAcquired = idx;
    sc->nextAcquire = (idx + 1u) % (uint32_t)sc->textures.size();
    *index = idx;
    return XR_SUCCESS;
}

XRAPI_ATTR XrResult XRAPI_CALL xrWaitSwapchainImage(XrSwapchain swapchain, const XrSwapchainImageWaitInfo* waitInfo) {
    FORWARD_TO_ORIG(xrWaitSwapchainImage, swapchain, waitInfo);
    return XR_SUCCESS;
}

XRAPI_ATTR XrResult XRAPI_CALL xrReleaseSwapchainImage(XrSwapchain swapchain, const XrSwapchainImageReleaseInfo* releaseInfo) {
    FORWARD_TO_ORIG(xrReleaseSwapchainImage, swapchain, releaseInfo);
    auto* sc = reinterpret_cast<SwapchainObj*>(swapchain);
    if (sc) {
        sc->lastReleased = sc->lastAcquired;
        sc->hasReleased = true;
    }
    return XR_SUCCESS;
}

XRAPI_ATTR XrResult XRAPI_CALL xrWaitFrame(
    XrSession session, const XrFrameWaitInfo* frameWaitInfo, XrFrameState* frameState
) {
    FORWARD_TO_ORIG(xrWaitFrame, session, frameWaitInfo, frameState);
    if (!frameState) return XR_ERROR_VALIDATION_FAILURE;

    // Pace to ~60Hz cleanly so the app doesn't busy-spin CPU/GPU
    int64_t now = nowNs();
    if (g_lastFrameTimeNs > 0) {
        int64_t nextTarget = g_lastFrameTimeNs + kFrameDurationNs;
        if (now < nextTarget) {
            int64_t delta = nextTarget - now;
            struct timespec req {};
            req.tv_sec = (time_t)(delta / 1000000000LL);
            req.tv_nsec = (long)(delta % 1000000000LL);
            nanosleep(&req, nullptr);
            now = nowNs();
        }
    }
    g_lastFrameTimeNs = now;

    frameState->predictedDisplayTime = now + kFrameDurationNs;
    frameState->predictedDisplayPeriod = kFrameDurationNs;
    frameState->shouldRender = XR_TRUE;
    return XR_SUCCESS;
}

XRAPI_ATTR XrResult XRAPI_CALL xrBeginFrame(XrSession session, const XrFrameBeginInfo* frameBeginInfo) {
    FORWARD_TO_ORIG(xrBeginFrame, session, frameBeginInfo);
    return XR_SUCCESS;
}

XRAPI_ATTR XrResult XRAPI_CALL xrEndFrame(XrSession session, const XrFrameEndInfo* frameEndInfo) {
    FORWARD_TO_ORIG(xrEndFrame, session, frameEndInfo);
    compositeFrameToPhoneOverlay(frameEndInfo);
    return XR_SUCCESS;
}

XRAPI_ATTR XrResult XRAPI_CALL xrLocateViews(
    XrSession session, const XrViewLocateInfo* locateInfo, XrViewState* viewState,
    uint32_t viewCapacityInput, uint32_t* viewCountOutput, XrView* views
) {
    FORWARD_TO_ORIG(xrLocateViews, session, locateInfo, viewState, viewCapacityInput, viewCountOutput, views);
    if (!locateInfo || !viewState || !viewCountOutput) return XR_ERROR_VALIDATION_FAILURE;

    *viewCountOutput = 2;
    viewState->viewStateFlags =
        XR_VIEW_STATE_ORIENTATION_VALID_BIT |
        XR_VIEW_STATE_POSITION_VALID_BIT |
        XR_VIEW_STATE_ORIENTATION_TRACKED_BIT |
        XR_VIEW_STATE_POSITION_TRACKED_BIT;

    if (viewCapacityInput == 0) return XR_SUCCESS;
    if (viewCapacityInput < 2) return XR_ERROR_SIZE_INSUFFICIENT;

    XrPosef baseWorld;
    {
        std::lock_guard<std::mutex> lock(g_stateMutex);
        baseWorld = getSpacePoseInLocalFloorLocked(reinterpret_cast<SpaceObj*>(locateInfo->space));
    }
    XrPosef headWorld = getHeadPoseInLocalFloor();
    XrPosef headInBase = poseMul(poseInverse(baseWorld), headWorld);

    float halfIpd = (g_profile.ipdMm * 0.001f) * 0.5f;
    float halfFov = std::max(30.0f, std::min(62.0f, g_profile.fovDeg * 0.5f)) * kDegToRad;

    for (int i = 0; i < 2; ++i) {
        float eyeX = (i == 0) ? -halfIpd : halfIpd;
        XrPosef eyeRel {{0, 0, 0, 1}, {eyeX, 0.0f, 0.0f}};
        views[i].type = XR_TYPE_VIEW;
        views[i].pose = poseMul(headInBase, eyeRel);
        views[i].fov.angleLeft = -halfFov;
        views[i].fov.angleRight = halfFov;
        views[i].fov.angleUp = halfFov;
        views[i].fov.angleDown = -halfFov;
    }
    return XR_SUCCESS;
}

XRAPI_ATTR XrResult XRAPI_CALL xrStringToPath(XrInstance instance, const char* pathString, XrPath* path) {
    FORWARD_TO_ORIG(xrStringToPath, instance, pathString, path);
    if (!pathString || !path) return XR_ERROR_VALIDATION_FAILURE;
    std::lock_guard<std::mutex> lock(g_stateMutex);
    *path = internPathLocked(pathString);
    return XR_SUCCESS;
}

XRAPI_ATTR XrResult XRAPI_CALL xrPathToString(
    XrInstance instance, XrPath path, uint32_t cap, uint32_t* countOut, char* buffer
) {
    FORWARD_TO_ORIG(xrPathToString, instance, path, cap, countOut, buffer);
    if (!countOut) return XR_ERROR_VALIDATION_FAILURE;
    std::lock_guard<std::mutex> lock(g_stateMutex);
    std::string s = lookupPathLocked(path);
    if (s.empty()) return XR_ERROR_PATH_INVALID;
    *countOut = (uint32_t)(s.size() + 1);
    if (cap == 0) return XR_SUCCESS;
    if (cap < *countOut) return XR_ERROR_SIZE_INSUFFICIENT;
    if (buffer) memcpy(buffer, s.c_str(), *countOut);
    return XR_SUCCESS;
}

XRAPI_ATTR XrResult XRAPI_CALL xrCreateActionSet(
    XrInstance instance, const XrActionSetCreateInfo* createInfo, XrActionSet* actionSet
) {
    FORWARD_TO_ORIG(xrCreateActionSet, instance, createInfo, actionSet);
    if (!createInfo || !actionSet) return XR_ERROR_VALIDATION_FAILURE;
    auto* as = new ActionSetObj();
    as->name = createInfo->actionSetName;
    as->localizedName = createInfo->localizedActionSetName;
    as->priority = createInfo->priority;
    std::lock_guard<std::mutex> lock(g_stateMutex);
    g_actionSets.push_back(as);
    *actionSet = reinterpret_cast<XrActionSet>(as);
    return XR_SUCCESS;
}

XRAPI_ATTR XrResult XRAPI_CALL xrDestroyActionSet(XrActionSet actionSet) {
    FORWARD_TO_ORIG(xrDestroyActionSet, actionSet);
    auto* as = reinterpret_cast<ActionSetObj*>(actionSet);
    if (!as) return XR_SUCCESS;
    std::lock_guard<std::mutex> lock(g_stateMutex);
    g_actionSets.erase(std::remove(g_actionSets.begin(), g_actionSets.end(), as), g_actionSets.end());
    delete as;
    return XR_SUCCESS;
}

XRAPI_ATTR XrResult XRAPI_CALL xrCreateAction(
    XrActionSet actionSet, const XrActionCreateInfo* createInfo, XrAction* action
) {
    FORWARD_TO_ORIG(xrCreateAction, actionSet, createInfo, action);
    if (!createInfo || !action) return XR_ERROR_VALIDATION_FAILURE;
    auto* act = new ActionObj();
    act->set = actionSet;
    act->name = createInfo->actionName;
    act->localizedName = createInfo->localizedActionName;
    act->type = createInfo->actionType;
    for (uint32_t i = 0; i < createInfo->countSubactionPaths; ++i) {
        act->subactionPaths.push_back(createInfo->subactionPaths[i]);
    }
    std::lock_guard<std::mutex> lock(g_stateMutex);
    g_actions.push_back(act);
    *action = reinterpret_cast<XrAction>(act);
    return XR_SUCCESS;
}

XRAPI_ATTR XrResult XRAPI_CALL xrDestroyAction(XrAction action) {
    FORWARD_TO_ORIG(xrDestroyAction, action);
    auto* act = reinterpret_cast<ActionObj*>(action);
    if (!act) return XR_SUCCESS;
    std::lock_guard<std::mutex> lock(g_stateMutex);
    g_actions.erase(std::remove(g_actions.begin(), g_actions.end(), act), g_actions.end());
    delete act;
    return XR_SUCCESS;
}

XRAPI_ATTR XrResult XRAPI_CALL xrSuggestInteractionProfileBindings(
    XrInstance instance, const XrInteractionProfileSuggestedBinding* suggestedBindings
) {
    FORWARD_TO_ORIG(xrSuggestInteractionProfileBindings, instance, suggestedBindings);
    if (!suggestedBindings) return XR_ERROR_VALIDATION_FAILURE;
    std::lock_guard<std::mutex> lock(g_stateMutex);
    std::string profStr = lookupPathLocked(suggestedBindings->interactionProfile);
    bool isTouchProfile = (profStr.find("touch_controller") != std::string::npos);
    bool alreadyHasTouch = false;
    auto itLeft = g_currentInteractionProfiles.find("/user/hand/left");
    if (itLeft != g_currentInteractionProfiles.end()) {
        std::string cur = lookupPathLocked(itLeft->second);
        alreadyHasTouch = (cur.find("touch_controller") != std::string::npos);
    }
    // Prefer Oculus/Meta Touch Controller profile over generic simple_controller
    if (isTouchProfile || !alreadyHasTouch) {
        g_currentInteractionProfiles["/user/hand/left"] = suggestedBindings->interactionProfile;
        g_currentInteractionProfiles["/user/hand/right"] = suggestedBindings->interactionProfile;
    }
    for (uint32_t i = 0; i < suggestedBindings->countSuggestedBindings; ++i) {
        const auto& b = suggestedBindings->suggestedBindings[i];
        auto* act = reinterpret_cast<ActionObj*>(b.action);
        if (!act) continue;
        std::string p = lookupPathLocked(b.binding);
        if (!p.empty()) {
            act->boundPaths.push_back(p);
        }
    }
    return XR_SUCCESS;
}

XRAPI_ATTR XrResult XRAPI_CALL xrAttachSessionActionSets(
    XrSession session, const XrSessionActionSetsAttachInfo* attachInfo
) {
    FORWARD_TO_ORIG(xrAttachSessionActionSets, session, attachInfo);
    std::lock_guard<std::mutex> lock(g_stateMutex);
    enqueueInteractionProfileChangedLocked();
    return XR_SUCCESS;
}

XRAPI_ATTR XrResult XRAPI_CALL xrGetCurrentInteractionProfile(
    XrSession session, XrPath topLevelUserPath, XrInteractionProfileState* interactionProfile
) {
    FORWARD_TO_ORIG(xrGetCurrentInteractionProfile, session, topLevelUserPath, interactionProfile);
    if (!interactionProfile) return XR_ERROR_VALIDATION_FAILURE;
    std::lock_guard<std::mutex> lock(g_stateMutex);
    std::string key = lookupPathLocked(topLevelUserPath);
    auto it = g_currentInteractionProfiles.find(key);
    interactionProfile->interactionProfile = (it != g_currentInteractionProfiles.end()) ? it->second : XR_NULL_PATH;
    return XR_SUCCESS;
}

XRAPI_ATTR XrResult XRAPI_CALL xrSyncActions(XrSession session, const XrActionsSyncInfo* syncInfo) {
    FORWARD_TO_ORIG(xrSyncActions, session, syncInfo);
    return XR_SUCCESS;
}

static void classifyAction(
    const ActionObj* act,
    const std::string& subStr,
    bool* outIsRight,
    bool* outIsTrigger,
    bool* outIsGrip
) {
    bool isRight = (subStr.find("right") != std::string::npos);
    bool isLeft = (subStr.find("left") != std::string::npos);
    bool isTrigger = false;
    bool isGrip = false;

    if (!isRight && !isLeft) {
        if (act->name.find("right") != std::string::npos || act->name.find("Right") != std::string::npos) isRight = true;
        else if (act->name.find("left") != std::string::npos || act->name.find("Left") != std::string::npos) isLeft = true;
    }

    for (const auto& bp : act->boundPaths) {
        if (!isRight && !isLeft) {
            if (bp.find("/user/hand/right") != std::string::npos) isRight = true;
            else if (bp.find("/user/hand/left") != std::string::npos) isLeft = true;
        }
        if (bp.find("trigger") != std::string::npos ||
            bp.find("select/click") != std::string::npos ||
            bp.find("pinch") != std::string::npos) {
            isTrigger = true;
        }
        if (bp.find("squeeze") != std::string::npos || bp.find("grip") != std::string::npos) {
            isGrip = true;
        }
    }
    if (!isTrigger && !isGrip) {
        if (act->name.find("trigger") != std::string::npos ||
            act->name.find("select") != std::string::npos ||
            act->name.find("pinch") != std::string::npos ||
            act->name.find("click") != std::string::npos) {
            isTrigger = true;
        } else if (act->name.find("squeeze") != std::string::npos || act->name.find("grip") != std::string::npos) {
            isGrip = true;
        }
    }
    *outIsRight = isRight;
    *outIsTrigger = isTrigger;
    *outIsGrip = isGrip;
}

XRAPI_ATTR XrResult XRAPI_CALL xrGetActionStateBoolean(
    XrSession session, const XrActionStateGetInfo* getInfo, XrActionStateBoolean* state
) {
    FORWARD_TO_ORIG(xrGetActionStateBoolean, session, getInfo, state);
    if (!getInfo || !state) return XR_ERROR_VALIDATION_FAILURE;

    auto* act = reinterpret_cast<ActionObj*>(getInfo->action);
    std::string subStr;
    {
        std::lock_guard<std::mutex> lock(g_stateMutex);
        subStr = lookupPathLocked(getInfo->subactionPath);
    }

    HandTouchState touch;
    {
        std::lock_guard<std::mutex> lock(g_sensorMutex);
        touch = g_handTouch;
    }

    bool isRight = false, isTrigger = false, isGrip = false;
    if (act) classifyAction(act, subStr, &isRight, &isTrigger, &isGrip);

    bool pressed = false;
    if (isTrigger && g_profile.pinchIsTriggerClick) {
        pressed = isRight ? touch.rightPinch : touch.leftPinch;
    } else if (isGrip) {
        pressed = isRight ? touch.rightGrip : touch.leftGrip;
    }
    bool prev = act ? (isRight ? act->prevBoolRight : act->prevBoolLeft) : false;
    if (act) {
        if (isRight) act->prevBoolRight = pressed;
        else act->prevBoolLeft = pressed;
    }

    state->currentState = pressed ? XR_TRUE : XR_FALSE;
    state->changedSinceLastSync = (pressed != prev) ? XR_TRUE : XR_FALSE;
    state->lastChangeTime = nowNs();
    state->isActive = XR_TRUE;
    return XR_SUCCESS;
}

XRAPI_ATTR XrResult XRAPI_CALL xrGetActionStateFloat(
    XrSession session, const XrActionStateGetInfo* getInfo, XrActionStateFloat* state
) {
    FORWARD_TO_ORIG(xrGetActionStateFloat, session, getInfo, state);
    if (!getInfo || !state) return XR_ERROR_VALIDATION_FAILURE;

    auto* act = reinterpret_cast<ActionObj*>(getInfo->action);
    std::string subStr;
    {
        std::lock_guard<std::mutex> lock(g_stateMutex);
        subStr = lookupPathLocked(getInfo->subactionPath);
    }

    HandTouchState touch;
    {
        std::lock_guard<std::mutex> lock(g_sensorMutex);
        touch = g_handTouch;
    }

    bool isRight = false, isTrigger = false, isGrip = false;
    if (act) classifyAction(act, subStr, &isRight, &isTrigger, &isGrip);

    float val = 0.0f;
    if (isTrigger && g_profile.pinchIsTriggerClick) {
        val = (isRight ? touch.rightPinch : touch.leftPinch) ? 1.0f : 0.0f;
    } else if (isGrip) {
        val = (isRight ? touch.rightGrip : touch.leftGrip) ? 1.0f : 0.0f;
    }
    float prev = act ? (isRight ? act->prevFloatRight : act->prevFloatLeft) : 0.0f;
    if (act) {
        if (isRight) act->prevFloatRight = val;
        else act->prevFloatLeft = val;
    }

    state->currentState = val;
    state->changedSinceLastSync = (fabsf(val - prev) > 0.01f) ? XR_TRUE : XR_FALSE;
    state->lastChangeTime = nowNs();
    state->isActive = XR_TRUE;
    return XR_SUCCESS;
}

XRAPI_ATTR XrResult XRAPI_CALL xrGetActionStateVector2f(
    XrSession session, const XrActionStateGetInfo* getInfo, XrActionStateVector2f* state
) {
    FORWARD_TO_ORIG(xrGetActionStateVector2f, session, getInfo, state);
    if (!state) return XR_ERROR_VALIDATION_FAILURE;
    state->currentState = {0.0f, 0.0f};
    state->changedSinceLastSync = XR_FALSE;
    state->lastChangeTime = nowNs();
    state->isActive = XR_TRUE;
    return XR_SUCCESS;
}

XRAPI_ATTR XrResult XRAPI_CALL xrGetActionStatePose(
    XrSession session, const XrActionStateGetInfo* getInfo, XrActionStatePose* state
) {
    FORWARD_TO_ORIG(xrGetActionStatePose, session, getInfo, state);
    if (!state) return XR_ERROR_VALIDATION_FAILURE;
    state->isActive = XR_TRUE;
    return XR_SUCCESS;
}

XRAPI_ATTR XrResult XRAPI_CALL xrEnumerateBoundSourcesForAction(
    XrSession session, const XrBoundSourcesForActionEnumerateInfo* enumerateInfo,
    uint32_t cap, uint32_t* countOut, XrPath* sources
) {
    FORWARD_TO_ORIG(xrEnumerateBoundSourcesForAction, session, enumerateInfo, cap, countOut, sources);
    if (!countOut) return XR_ERROR_VALIDATION_FAILURE;
    auto* act = enumerateInfo ? reinterpret_cast<ActionObj*>(enumerateInfo->action) : nullptr;
    if (!act) {
        *countOut = 0;
        return XR_SUCCESS;
    }
    std::lock_guard<std::mutex> lock(g_stateMutex);
    const uint32_t n = (uint32_t)act->boundPaths.size();
    *countOut = n;
    if (cap == 0) return XR_SUCCESS;
    if (cap < n) return XR_ERROR_SIZE_INSUFFICIENT;
    if (sources) {
        for (uint32_t i = 0; i < n; ++i) {
            sources[i] = internPathLocked(act->boundPaths[i]);
        }
    }
    return XR_SUCCESS;
}

XRAPI_ATTR XrResult XRAPI_CALL xrGetInputSourceLocalizedName(
    XrSession session, const XrInputSourceLocalizedNameGetInfo* getInfo,
    uint32_t cap, uint32_t* countOut, char* buffer
) {
    FORWARD_TO_ORIG(xrGetInputSourceLocalizedName, session, getInfo, cap, countOut, buffer);
    if (!countOut) return XR_ERROR_VALIDATION_FAILURE;
    const char* name = "Phone Hand Controller";
    *countOut = (uint32_t)(strlen(name) + 1);
    if (cap >= *countOut && buffer) memcpy(buffer, name, *countOut);
    return XR_SUCCESS;
}

XRAPI_ATTR XrResult XRAPI_CALL xrApplyHapticFeedback(
    XrSession session, const XrHapticActionInfo* hapticActionInfo, const XrHapticBaseHeader* hapticFeedback
) {
    FORWARD_TO_ORIG(xrApplyHapticFeedback, session, hapticActionInfo, hapticFeedback);
    return XR_SUCCESS;
}

XRAPI_ATTR XrResult XRAPI_CALL xrStopHapticFeedback(
    XrSession session, const XrHapticActionInfo* hapticActionInfo
) {
    FORWARD_TO_ORIG(xrStopHapticFeedback, session, hapticActionInfo);
    return XR_SUCCESS;
}

XRAPI_ATTR XrResult XRAPI_CALL xrResultToString(XrInstance instance, XrResult value, char buffer[XR_MAX_RESULT_STRING_SIZE]) {
    FORWARD_TO_ORIG(xrResultToString, instance, value, buffer);
    if (!buffer) return XR_ERROR_VALIDATION_FAILURE;
    snprintf(buffer, XR_MAX_RESULT_STRING_SIZE, "XR_RESULT_%d", (int)value);
    return XR_SUCCESS;
}

XRAPI_ATTR XrResult XRAPI_CALL xrStructureTypeToString(
    XrInstance instance, XrStructureType value, char buffer[XR_MAX_STRUCTURE_NAME_SIZE]
) {
    FORWARD_TO_ORIG(xrStructureTypeToString, instance, value, buffer);
    if (!buffer) return XR_ERROR_VALIDATION_FAILURE;
    snprintf(buffer, XR_MAX_STRUCTURE_NAME_SIZE, "XR_TYPE_%d", (int)value);
    return XR_SUCCESS;
}

XRAPI_ATTR XrResult XRAPI_CALL xrGetInstanceProcAddr(
    XrInstance instance, const char* name, PFN_xrVoidFunction* function
) {
    if (!name || !function) return XR_ERROR_VALIDATION_FAILURE;

    // Intercept pre-instance calls so our hybrid loader always decides cleanly between Quest/Monado vs Phone
    if (strcmp(name, "xrInitializeLoaderKHR") == 0) {
        *function = (PFN_xrVoidFunction)&xrInitializeLoaderKHR;
        return XR_SUCCESS;
    }
    if (strcmp(name, "xrEnumerateInstanceExtensionProperties") == 0) {
        *function = (PFN_xrVoidFunction)&xrEnumerateInstanceExtensionProperties;
        return XR_SUCCESS;
    }
    if (strcmp(name, "xrEnumerateApiLayerProperties") == 0) {
        *function = (PFN_xrVoidFunction)&xrEnumerateApiLayerProperties;
        return XR_SUCCESS;
    }
    if (strcmp(name, "xrCreateInstance") == 0) {
        *function = (PFN_xrVoidFunction)&xrCreateInstance;
        return XR_SUCCESS;
    }

    // If a real Quest / Monado OpenXR runtime is active, forward ALL instance calls straight to it!
    if (g_useOrigRuntime.load()) {
        std::lock_guard<std::mutex> lock(g_origMutex);
        ensureOrigLoadedLocked();
        if (g_origGetInstanceProcAddr) {
            return g_origGetInstanceProcAddr(instance, name, function);
        }
    }

    // Built-in Phone OpenXR Runtime dispatch table
    #define MATCH_FN(fn) if (strcmp(name, #fn) == 0) { *function = (PFN_xrVoidFunction)&fn; return XR_SUCCESS; }
    #define MATCH_PHONE(xrName, implFn) if (strcmp(name, #xrName) == 0) { *function = (PFN_xrVoidFunction)&implFn; return XR_SUCCESS; }

    MATCH_FN(xrDestroyInstance)
    MATCH_FN(xrGetInstanceProperties)
    MATCH_FN(xrPollEvent)
    MATCH_FN(xrResultToString)
    MATCH_FN(xrStructureTypeToString)
    MATCH_FN(xrGetSystem)
    MATCH_FN(xrGetSystemProperties)
    MATCH_FN(xrEnumerateEnvironmentBlendModes)
    MATCH_FN(xrCreateSession)
    MATCH_FN(xrDestroySession)
    MATCH_FN(xrEnumerateReferenceSpaces)
    MATCH_FN(xrCreateReferenceSpace)
    MATCH_FN(xrGetReferenceSpaceBoundsRect)
    MATCH_FN(xrCreateActionSpace)
    MATCH_FN(xrLocateSpace)
    MATCH_FN(xrLocateSpaces)
    MATCH_FN(xrDestroySpace)
    MATCH_FN(xrEnumerateViewConfigurations)
    MATCH_FN(xrGetViewConfigurationProperties)
    MATCH_FN(xrEnumerateViewConfigurationViews)
    MATCH_FN(xrEnumerateSwapchainFormats)
    MATCH_FN(xrCreateSwapchain)
    MATCH_FN(xrDestroySwapchain)
    MATCH_FN(xrEnumerateSwapchainImages)
    MATCH_FN(xrAcquireSwapchainImage)
    MATCH_FN(xrWaitSwapchainImage)
    MATCH_FN(xrReleaseSwapchainImage)
    MATCH_FN(xrBeginSession)
    MATCH_FN(xrEndSession)
    MATCH_FN(xrRequestExitSession)
    MATCH_FN(xrWaitFrame)
    MATCH_FN(xrBeginFrame)
    MATCH_FN(xrEndFrame)
    MATCH_FN(xrLocateViews)
    MATCH_FN(xrStringToPath)
    MATCH_FN(xrPathToString)
    MATCH_FN(xrCreateActionSet)
    MATCH_FN(xrDestroyActionSet)
    MATCH_FN(xrCreateAction)
    MATCH_FN(xrDestroyAction)
    MATCH_FN(xrSuggestInteractionProfileBindings)
    MATCH_FN(xrAttachSessionActionSets)
    MATCH_FN(xrGetCurrentInteractionProfile)
    MATCH_FN(xrGetActionStateBoolean)
    MATCH_FN(xrGetActionStateFloat)
    MATCH_FN(xrGetActionStateVector2f)
    MATCH_FN(xrGetActionStatePose)
    MATCH_FN(xrSyncActions)
    MATCH_FN(xrEnumerateBoundSourcesForAction)
    MATCH_FN(xrGetInputSourceLocalizedName)
    MATCH_FN(xrApplyHapticFeedback)
    MATCH_FN(xrStopHapticFeedback)
    MATCH_FN(xrGetInstanceProcAddr)

    // Extension entry points (controller-only mode: no 3D hand tracking / hand mesh extensions)
    MATCH_PHONE(xrGetOpenGLESGraphicsRequirementsKHR, phone_xrGetOpenGLESGraphicsRequirementsKHR)
    MATCH_PHONE(xrSetAndroidApplicationThreadKHR, phone_xrSetAndroidApplicationThreadKHR)
    MATCH_PHONE(xrConvertTimespecTimeToTimeKHR, phone_xrConvertTimespecTimeToTimeKHR)
    MATCH_PHONE(xrConvertTimeToTimespecTimeKHR, phone_xrConvertTimeToTimespecTimeKHR)
    MATCH_PHONE(xrGetVisibilityMaskKHR, phone_xrGetVisibilityMaskKHR)
    MATCH_PHONE(xrPerfSettingsSetPerformanceLevelEXT, phone_xrPerfSettingsSetPerformanceLevelEXT)
    MATCH_PHONE(xrSetDebugUtilsObjectNameEXT, phone_xrSetDebugUtilsObjectNameEXT)
    MATCH_PHONE(xrCreateDebugUtilsMessengerEXT, phone_xrCreateDebugUtilsMessengerEXT)
    MATCH_PHONE(xrDestroyDebugUtilsMessengerEXT, phone_xrDestroyDebugUtilsMessengerEXT)
    MATCH_PHONE(xrSubmitDebugUtilsMessageEXT, phone_xrSubmitDebugUtilsMessageEXT)
    MATCH_PHONE(xrSessionBeginDebugUtilsLabelRegionEXT, phone_xrSessionBeginDebugUtilsLabelRegionEXT)
    MATCH_PHONE(xrSessionEndDebugUtilsLabelRegionEXT, phone_xrSessionEndDebugUtilsLabelRegionEXT)
    MATCH_PHONE(xrSessionInsertDebugUtilsLabelEXT, phone_xrSessionInsertDebugUtilsLabelEXT)
    MATCH_PHONE(xrEnumerateDisplayRefreshRatesFB, phone_xrEnumerateDisplayRefreshRatesFB)
    MATCH_PHONE(xrGetDisplayRefreshRateFB, phone_xrGetDisplayRefreshRateFB)
    MATCH_PHONE(xrRequestDisplayRefreshRateFB, phone_xrRequestDisplayRefreshRateFB)
    MATCH_PHONE(xrEnumerateColorSpacesFB, phone_xrEnumerateColorSpacesFB)
    MATCH_PHONE(xrSetColorSpaceFB, phone_xrSetColorSpaceFB)
    MATCH_PHONE(xrUpdateSwapchainFB, phone_xrUpdateSwapchainFB)
    MATCH_PHONE(xrGetSwapchainStateFB, phone_xrGetSwapchainStateFB)
    MATCH_PHONE(xrCreateFoveationProfileFB, phone_xrCreateFoveationProfileFB)
    MATCH_PHONE(xrDestroyFoveationProfileFB, phone_xrDestroyFoveationProfileFB)
    MATCH_PHONE(xrCreatePassthroughFB, phone_xrCreatePassthroughFB)
    MATCH_PHONE(xrDestroyPassthroughFB, phone_xrDestroyPassthroughFB)
    MATCH_PHONE(xrPassthroughStartFB, phone_xrPassthroughStartFB)
    MATCH_PHONE(xrPassthroughPauseFB, phone_xrPassthroughPauseFB)
    MATCH_PHONE(xrCreatePassthroughLayerFB, phone_xrCreatePassthroughLayerFB)
    MATCH_PHONE(xrDestroyPassthroughLayerFB, phone_xrDestroyPassthroughLayerFB)
    MATCH_PHONE(xrPassthroughLayerPauseFB, phone_xrPassthroughLayerPauseFB)
    MATCH_PHONE(xrPassthroughLayerResumeFB, phone_xrPassthroughLayerResumeFB)
    MATCH_PHONE(xrPassthroughLayerSetStyleFB, phone_xrPassthroughLayerSetStyleFB)

    #undef MATCH_FN
    #undef MATCH_PHONE

    *function = nullptr;
    return XR_ERROR_FUNCTION_UNSUPPORTED;
}

#pragma GCC visibility pop

} // extern "C"
