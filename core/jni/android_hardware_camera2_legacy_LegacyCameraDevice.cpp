/*
 * Copyright (C) 2014 The Android Open Source Project
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

#define LOG_TAG "Legacy-CameraDevice-JNI"
// #define LOG_NDEBUG 0
#include <utils/Log.h>
#include <utils/Errors.h>
#include <utils/Trace.h>
#include <camera/CameraUtils.h>
#include <camera/camera2/OutputConfiguration.h>

#include "jni.h"
#include <nativehelper/JNIHelp.h>
#include "android_hardware_Camera.h"
#include "core_jni_helpers.h"
#include "android_runtime/android_view_Surface.h"
#include "android_runtime/android_graphics_SurfaceTexture.h"

#include <cutils/native_handle.h>
#include <cutils/properties.h>
#include <gui/IGraphicBufferProducer.h>
#include <gui/IProducerListener.h>
#include <gui/Surface.h>
#include <hardware/camera3.h>
#include <surfacetexture/SurfaceTexture.h>
#include <system/camera_metadata.h>
#include <system/window.h>
#include <ui/GraphicBuffer.h>
#include <utils/Mutex.h>
#include <utils/ThreadDefs.h>

#include <errno.h>
#include <fcntl.h>
#include <stdint.h>
#include <inttypes.h>
#include <sys/resource.h>
#include <unistd.h>

#include <condition_variable>
#include <deque>
#include <map>
#include <mutex>
#include <thread>
#include <utility>
#if defined(__ARM_NEON)
#include <arm_neon.h>
#endif

using namespace android;

// fully-qualified class name
#define CAMERA_DEVICE_CLASS_NAME "android/hardware/camera2/legacy/LegacyCameraDevice"
#define CAMERA_DEVICE_BUFFER_SLACK  3
#define DONT_CARE 0

#define ARRAY_SIZE(a) (sizeof(a)/sizeof(*(a)))

#define ALIGN(x, mask) ( ((x) + (mask) - 1) & ~((mask) - 1) )

// Use BAD_VALUE for surface abandoned error
#define OVERRIDE_SURFACE_ERROR(err) \
do {                                \
    if (err == -ENODEV) {           \
        err = BAD_VALUE;            \
    }                               \
} while (0)

#define UPDATE(md, tag, data, size)               \
do {                                              \
    if ((md).update((tag), (data), (size))) {     \
        ALOGE("Update " #tag " failed!");         \
        return BAD_VALUE;                         \
    }                                             \
} while (0)

/**
 * Convert from RGB 888 to Y'CbCr using the conversion specified in JFIF v1.02
 */
static void rgbToYuv420(uint8_t* rgbBuf, size_t width, size_t height, uint8_t* yPlane,
        uint8_t* crPlane, uint8_t* cbPlane, size_t chromaStep, size_t yStride, size_t chromaStride) {
    uint8_t R, G, B;
    size_t index = 0;
    for (size_t j = 0; j < height; j++) {
        uint8_t* cr = crPlane;
        uint8_t* cb = cbPlane;
        uint8_t* y = yPlane;
        bool jEven = (j & 1) == 0;
        for (size_t i = 0; i < width; i++) {
            R = rgbBuf[index++];
            G = rgbBuf[index++];
            B = rgbBuf[index++];
            *y++ = (77 * R + 150 * G +  29 * B) >> 8;
            if (jEven && (i & 1) == 0) {
                *cb = (( -43 * R - 85 * G + 128 * B) >> 8) + 128;
                *cr = (( 128 * R - 107 * G - 21 * B) >> 8) + 128;
                cr += chromaStep;
                cb += chromaStep;
            }
            // Skip alpha
            index++;
        }
        yPlane += yStride;
        if (jEven) {
            crPlane += chromaStride;
            cbPlane += chromaStride;
        }
    }
}

static void rgbToYuv420(uint8_t* rgbBuf, size_t width, size_t height, android_ycbcr* ycbcr) {
    size_t cStep = ycbcr->chroma_step;
    size_t cStride = ycbcr->cstride;
    size_t yStride = ycbcr->ystride;
    ALOGV("%s: yStride is: %zu, cStride is: %zu, cStep is: %zu", __FUNCTION__, yStride, cStride,
            cStep);
    rgbToYuv420(rgbBuf, width, height, reinterpret_cast<uint8_t*>(ycbcr->y),
            reinterpret_cast<uint8_t*>(ycbcr->cr), reinterpret_cast<uint8_t*>(ycbcr->cb),
            cStep, yStride, cStride);
}

static status_t connectSurface(const sp<Surface>& surface, int32_t maxBufferSlack,
        const sp<SurfaceListener>& listener = nullptr) {
    status_t err = NO_ERROR;

    err = surface->connect(NATIVE_WINDOW_API_CAMERA, listener);
    if (err != OK) {
        ALOGE("%s: Unable to connect to surface, error %s (%d).", __FUNCTION__,
                strerror(-err), err);
        return err;
    }

    err = native_window_set_usage(surface.get(), GRALLOC_USAGE_SW_WRITE_OFTEN);
    if (err != NO_ERROR) {
        ALOGE("%s: Failed to set native window usage flag, error %s (%d).", __FUNCTION__,
                strerror(-err), err);
        OVERRIDE_SURFACE_ERROR(err);
        return err;
    }

    int minUndequeuedBuffers;
    err = static_cast<ANativeWindow*>(surface.get())->query(surface.get(),
            NATIVE_WINDOW_MIN_UNDEQUEUED_BUFFERS, &minUndequeuedBuffers);
    if (err != NO_ERROR) {
        ALOGE("%s: Failed to get native window min undequeued buffers, error %s (%d).",
                __FUNCTION__, strerror(-err), err);
        OVERRIDE_SURFACE_ERROR(err);
        return err;
    }

    ALOGV("%s: Setting buffer count to %d", __FUNCTION__,
            maxBufferSlack + 1 + minUndequeuedBuffers);
    err = native_window_set_buffer_count(surface.get(), maxBufferSlack + 1 + minUndequeuedBuffers);
    if (err != NO_ERROR) {
        ALOGE("%s: Failed to set native window buffer count, error %s (%d).", __FUNCTION__,
                strerror(-err), err);
        OVERRIDE_SURFACE_ERROR(err);
        return err;
    }
    return NO_ERROR;
}

/**
 * Produce a frame in the given surface.
 *
 * Args:
 *    anw - a surface to produce a frame in.
 *    pixelBuffer - image buffer to generate a frame from.
 *    width - width of the pixelBuffer in pixels.
 *    height - height of the pixelBuffer in pixels.
 *    pixelFmt - format of the pixelBuffer, one of:
 *               HAL_PIXEL_FORMAT_YCrCb_420_SP,
 *               HAL_PIXEL_FORMAT_YCbCr_420_888,
 *               HAL_PIXEL_FORMAT_BLOB
 *    bufSize - the size of the pixelBuffer in bytes.
 */
static status_t produceFrame(const sp<ANativeWindow>& anw,
                             uint8_t* pixelBuffer,
                             int32_t bufWidth, // Width of the pixelBuffer
                             int32_t bufHeight, // Height of the pixelBuffer
                             int32_t pixelFmt, // Format of the pixelBuffer
                             int32_t bufSize) {
    ATRACE_CALL();
    status_t err = NO_ERROR;
    ANativeWindowBuffer* anb;
    ALOGV("%s: Dequeue buffer from %p %dx%d (fmt=%x, size=%x)",
            __FUNCTION__, anw.get(), bufWidth, bufHeight, pixelFmt, bufSize);

    if (anw == 0) {
        ALOGE("%s: anw must not be NULL", __FUNCTION__);
        return BAD_VALUE;
    } else if (pixelBuffer == NULL) {
        ALOGE("%s: pixelBuffer must not be NULL", __FUNCTION__);
        return BAD_VALUE;
    } else if (bufWidth < 0) {
        ALOGE("%s: width must be non-negative", __FUNCTION__);
        return BAD_VALUE;
    } else if (bufHeight < 0) {
        ALOGE("%s: height must be non-negative", __FUNCTION__);
        return BAD_VALUE;
    } else if (bufSize < 0) {
        ALOGE("%s: bufSize must be non-negative", __FUNCTION__);
        return BAD_VALUE;
    }

    size_t width = static_cast<size_t>(bufWidth);
    size_t height = static_cast<size_t>(bufHeight);
    size_t bufferLength = static_cast<size_t>(bufSize);

    // TODO: Switch to using Surface::lock and Surface::unlockAndPost
    err = native_window_dequeue_buffer_and_wait(anw.get(), &anb);
    if (err != NO_ERROR) {
        ALOGE("%s: Failed to dequeue buffer, error %s (%d).", __FUNCTION__,
                strerror(-err), err);
        OVERRIDE_SURFACE_ERROR(err);
        return err;
    }

    sp<GraphicBuffer> buf(GraphicBuffer::from(anb));
    uint32_t grallocBufWidth = buf->getWidth();
    uint32_t grallocBufHeight = buf->getHeight();
    uint32_t grallocBufStride = buf->getStride();
    if (grallocBufWidth != width || grallocBufHeight != height) {
        ALOGE("%s: Received gralloc buffer with bad dimensions %" PRIu32 "x%" PRIu32
                ", expecting dimensions %zu x %zu",  __FUNCTION__, grallocBufWidth,
                grallocBufHeight, width, height);
        return BAD_VALUE;
    }

    int32_t bufFmt = 0;
    err = anw->query(anw.get(), NATIVE_WINDOW_FORMAT, &bufFmt);
    if (err != NO_ERROR) {
        ALOGE("%s: Error while querying surface pixel format %s (%d).", __FUNCTION__,
                strerror(-err), err);
        OVERRIDE_SURFACE_ERROR(err);
        return err;
    }

    uint64_t tmpSize = (pixelFmt == HAL_PIXEL_FORMAT_BLOB) ? grallocBufWidth :
            4 * grallocBufHeight * grallocBufWidth;
    if (bufFmt != pixelFmt) {
        if (bufFmt == HAL_PIXEL_FORMAT_RGBA_8888 && pixelFmt == HAL_PIXEL_FORMAT_BLOB) {
            ALOGV("%s: Using BLOB to RGBA format override.", __FUNCTION__);
            tmpSize = 4 * (grallocBufWidth + grallocBufStride * (grallocBufHeight - 1));
        } else {
            ALOGW("%s: Format mismatch in produceFrame: expecting format %#" PRIx32
                    ", but received buffer with format %#" PRIx32, __FUNCTION__, pixelFmt, bufFmt);
        }
    }

    if (tmpSize > SIZE_MAX) {
        ALOGE("%s: Overflow calculating size, buffer with dimens %zu x %zu is absurdly large...",
                __FUNCTION__, width, height);
        return BAD_VALUE;
    }

    size_t totalSizeBytes = tmpSize;

    ALOGV("%s: Pixel format chosen: %x", __FUNCTION__, pixelFmt);
    switch(pixelFmt) {
        case HAL_PIXEL_FORMAT_YCrCb_420_SP: {
            if (bufferLength < totalSizeBytes) {
                ALOGE("%s: PixelBuffer size %zu too small for given dimensions",
                        __FUNCTION__, bufferLength);
                return BAD_VALUE;
            }
            uint8_t* img = NULL;
            ALOGV("%s: Lock buffer from %p for write", __FUNCTION__, anw.get());
            err = buf->lock(GRALLOC_USAGE_SW_WRITE_OFTEN, (void**)(&img));
            if (err != NO_ERROR) return err;

            uint8_t* yPlane = img;
            uint8_t* uPlane = img + height * width;
            uint8_t* vPlane = uPlane + 1;
            size_t chromaStep = 2;
            size_t yStride = width;
            size_t chromaStride = width;

            rgbToYuv420(pixelBuffer, width, height, yPlane,
                    uPlane, vPlane, chromaStep, yStride, chromaStride);
            break;
        }
        case HAL_PIXEL_FORMAT_YV12: {
            if (bufferLength < totalSizeBytes) {
                ALOGE("%s: PixelBuffer size %zu too small for given dimensions",
                        __FUNCTION__, bufferLength);
                return BAD_VALUE;
            }

            if ((width & 1) || (height & 1)) {
                ALOGE("%s: Dimens %zu x %zu are not divisible by 2.", __FUNCTION__, width, height);
                return BAD_VALUE;
            }

            uint8_t* img = NULL;
            ALOGV("%s: Lock buffer from %p for write", __FUNCTION__, anw.get());
            err = buf->lock(GRALLOC_USAGE_SW_WRITE_OFTEN, (void**)(&img));
            if (err != NO_ERROR) {
                ALOGE("%s: Error %s (%d) while locking gralloc buffer for write.", __FUNCTION__,
                        strerror(-err), err);
                return err;
            }

            uint32_t stride = buf->getStride();
            ALOGV("%s: stride is: %" PRIu32, __FUNCTION__, stride);
            LOG_ALWAYS_FATAL_IF(stride % 16, "Stride is not 16 pixel aligned %d", stride);

            uint32_t cStride = ALIGN(stride / 2, 16);
            size_t chromaStep = 1;

            uint8_t* yPlane = img;
            uint8_t* crPlane = img + static_cast<uint32_t>(height) * stride;
            uint8_t* cbPlane = crPlane + cStride * static_cast<uint32_t>(height) / 2;

            rgbToYuv420(pixelBuffer, width, height, yPlane,
                    crPlane, cbPlane, chromaStep, stride, cStride);
            break;
        }
        case HAL_PIXEL_FORMAT_YCbCr_420_888: {
            // Software writes with YCbCr_420_888 format are unsupported
            // by the gralloc module for now
            if (bufferLength < totalSizeBytes) {
                ALOGE("%s: PixelBuffer size %zu too small for given dimensions",
                        __FUNCTION__, bufferLength);
                return BAD_VALUE;
            }
            android_ycbcr ycbcr = android_ycbcr();
            ALOGV("%s: Lock buffer from %p for write", __FUNCTION__, anw.get());

            err = buf->lockYCbCr(GRALLOC_USAGE_SW_WRITE_OFTEN, &ycbcr);
            if (err != NO_ERROR) {
                ALOGE("%s: Failed to lock ycbcr buffer, error %s (%d).", __FUNCTION__,
                        strerror(-err), err);
                return err;
            }
            rgbToYuv420(pixelBuffer, width, height, &ycbcr);
            break;
        }
        case HAL_PIXEL_FORMAT_BLOB: {
            int8_t* img = NULL;
            struct camera3_jpeg_blob footer = {
                .jpeg_blob_id = CAMERA3_JPEG_BLOB_ID,
                .jpeg_size = (uint32_t)bufferLength
            };

            size_t totalJpegSize = bufferLength + sizeof(footer);
            totalJpegSize = (totalJpegSize + 3) & ~0x3; // round up to nearest octonibble

            if (totalJpegSize > totalSizeBytes) {
                ALOGE("%s: Pixel buffer needs size %zu, cannot fit in gralloc buffer of size %zu",
                        __FUNCTION__, totalJpegSize, totalSizeBytes);
                return BAD_VALUE;
            }

            err = buf->lock(GRALLOC_USAGE_SW_WRITE_OFTEN, (void**)(&img));
            if (err != NO_ERROR) {
                ALOGE("%s: Failed to lock buffer, error %s (%d).", __FUNCTION__, strerror(-err),
                        err);
                return err;
            }

            memcpy(img, pixelBuffer, bufferLength);
            memcpy(img + totalSizeBytes - sizeof(footer), &footer, sizeof(footer));
            break;
        }
        default: {
            ALOGE("%s: Invalid pixel format in produceFrame: %x", __FUNCTION__, pixelFmt);
            return BAD_VALUE;
        }
    }

    ALOGV("%s: Unlock buffer from %p", __FUNCTION__, anw.get());
    err = buf->unlock();
    if (err != NO_ERROR) {
        ALOGE("%s: Failed to unlock buffer, error %s (%d).", __FUNCTION__, strerror(-err), err);
        return err;
    }

    ALOGV("%s: Queue buffer to %p", __FUNCTION__, anw.get());
    err = anw->queueBuffer(anw.get(), buf->getNativeBuffer(), /*fenceFd*/-1);
    if (err != NO_ERROR) {
        ALOGE("%s: Failed to queue buffer, error %s (%d).", __FUNCTION__, strerror(-err), err);
        OVERRIDE_SURFACE_ERROR(err);
        return err;
    }
    return NO_ERROR;
}

static sp<ANativeWindow> getNativeWindow(JNIEnv* env, jobject surface) {
    sp<ANativeWindow> anw;
    if (surface) {
        anw = android_view_Surface_getNativeWindow(env, surface);
        if (env->ExceptionCheck()) {
            return NULL;
        }
    } else {
        jniThrowNullPointerException(env, "surface");
        return NULL;
    }
    if (anw == NULL) {
        ALOGE("%s: Surface had no valid native window.", __FUNCTION__);
        return NULL;
    }
    return anw;
}

static sp<ANativeWindow> getSurfaceTextureNativeWindow(JNIEnv* env, jobject thiz) {
    sp<IGraphicBufferProducer> producer(SurfaceTexture_getProducer(env, thiz));
    sp<Surface> surfaceTextureClient(producer != NULL ? sp<Surface>::make(producer) : nullptr);
    return surfaceTextureClient;
}

static sp<ANativeWindow> getNativeWindowFromTexture(JNIEnv* env, jobject surfaceTexture) {
    sp<ANativeWindow> anw;
    if (surfaceTexture) {
        anw = getSurfaceTextureNativeWindow(env, surfaceTexture);
        if (env->ExceptionCheck()) {
            return NULL;
        }
    } else {
        jniThrowNullPointerException(env, "surfaceTexture");
        return NULL;
    }
    if (anw == NULL) {
        jniThrowExceptionFmt(env, "java/lang/IllegalArgumentException",
                "SurfaceTexture had no valid native window.");
        return NULL;
    }
    return anw;
}

static sp<Surface> getSurface(JNIEnv* env, jobject surface) {
    sp<Surface> s;
    if (surface) {
        s = android_view_Surface_getSurface(env, surface);
        if (env->ExceptionCheck()) {
            return NULL;
        }
    } else {
        jniThrowNullPointerException(env, "surface");
        return NULL;
    }
    if (s == NULL) {
        jniThrowExceptionFmt(env, "java/lang/IllegalArgumentException",
                "Surface had no valid native Surface.");
        return NULL;
    }
    return s;
}

// Reverses each two-byte pair of an interleaved chroma row, turning CbCr into
// CrCb, 64 bytes per NEON iteration.
static void swapRecordingChromaRow(uint8_t* dst, const uint8_t* src, size_t n) {
    size_t i = 0;
#if defined(__ARM_NEON)
    for (; i + 64 <= n; i += 64) {
        uint8x16_t a = vrev16q_u8(vld1q_u8(src + i));
        uint8x16_t b = vrev16q_u8(vld1q_u8(src + i + 16));
        uint8x16_t c = vrev16q_u8(vld1q_u8(src + i + 32));
        uint8x16_t d = vrev16q_u8(vld1q_u8(src + i + 48));
        vst1q_u8(dst + i, a);
        vst1q_u8(dst + i + 16, b);
        vst1q_u8(dst + i + 32, c);
        vst1q_u8(dst + i + 48, d);
    }
    for (; i + 16 <= n; i += 16) {
        vst1q_u8(dst + i, vrev16q_u8(vld1q_u8(src + i)));
    }
#endif
    for (; i + 1 < n; i += 2) {
        dst[i] = src[i + 1];
        dst[i + 1] = src[i];
    }
}

/*
 * Passes the HAL1 recording stream on to a video encoder or GL texture surface.
 *
 * With VIDEO_BUFFER_MODE_DATA_CALLBACK_YUV the HAL delivers each recording
 * frame as NV12 pixels in shared memory, laid out as the Venus encoder input
 * (Y stride aligned to 128, Y scanlines to 32, chroma scanlines to 16, chroma
 * after the padded luma plane), or tightly packed. Each frame is copied row by
 * row into a buffer dequeued from the surface, the chroma pairs reversed for
 * an NV21 texture target, and stamped with the HAL timestamp. A frame that
 * finds no free encoder buffer within kDequeueTimeoutNs is dropped.
 *
 * On MSM8974 a video encoder doesn't need the copy: the shared memory of a frame
 * is the ION buffer the camera hardware wrote it to, and the encoder reads that
 * layout. Such frames are lent: a graphics buffer around the frame's memory is
 * attached to the encoder's buffer queue, and the frame goes back to the HAL
 * once the encoder has released that buffer. Copying took 20 to 40 percent of a
 * processor core at 1080p, and four times as much for 4K.
 *
 * The HAL delivers frames one at a time through a oneway binder queue, so the
 * callback's wall time bounds the HAL's delivery rate. The callback therefore
 * runs at ANDROID_PRIORITY_URGENT_DISPLAY, reads pixels through an IMemory it
 * keeps per HAL buffer for the whole session (a fresh proxy costs a binder
 * round trip and a heap map per frame), and hands the frame back to the HAL
 * on a release thread, whose binder call leaves the callback's serial path.
 * Every received frame reaches Camera::releaseRecordingFrame exactly once, and
 * deactivate() returns only after the release queue is empty.
 */
class RecordingStreamBridge : public CameraRecordingFrameSink {
public:
    // Hears that the surface's consumer released a buffer, and tells the bridge.
    class ReleaseListener : public StubSurfaceListener {
    public:
        void setBridge(const sp<RecordingStreamBridge>& bridge) {
            std::lock_guard<std::mutex> lock(mLock);
            mBridge = bridge;
        }

        void onBufferReleased() override {
            sp<RecordingStreamBridge> bridge;
            {
                std::lock_guard<std::mutex> lock(mLock);
                bridge = mBridge.promote();
            }
            if (bridge != nullptr) {
                bridge->onBufferReleased();
            }
        }

        bool needsReleaseNotify() override { return true; }

    private:
        std::mutex mLock;
        wp<RecordingStreamBridge> mBridge;  // guarded by mLock
    };

    // canLend tells whether the consumer is a video encoder, which may be able to
    // read the camera's own buffers.
    RecordingStreamBridge(const sp<Surface>& surface, uint32_t width, uint32_t height, bool canLend)
            : mSurface(surface), mWidth(width), mHeight(height),
              mLending(canLend ? Lending::UNDECIDED : Lending::NO),
              mReleaser(&RecordingStreamBridge::releaseLoop, this) {}

    ~RecordingStreamBridge() override {
        stopReleaser();
        for (auto& [binder, lent] : mLent) {
            lent.buffer.clear();
            native_handle_close(lent.handle);
            native_handle_delete(lent.handle);
        }
    }

    void onRecordingFrame(const sp<Camera>& camera, nsecs_t timestamp,
            const sp<IMemory>& frame) override {
        errno = 0;
        const int callerNice = getpriority(PRIO_PROCESS, 0);
        const bool restoreNice = errno == 0 && callerNice > ANDROID_PRIORITY_URGENT_DISPLAY;
        if (restoreNice) {
            setpriority(PRIO_PROCESS, 0, ANDROID_PRIORITY_URGENT_DISPLAY);
        }
        {
            // Queued under mLock, so a deactivate() that follows this frame finds
            // its release already queued and waits for it.
            Mutex::Autolock _l(mLock);
            bool lent = false;
            if (mActive && frame != nullptr) {
                if (canLend_l(frame)) {
                    lent = lendFrame_l(camera, timestamp, frame);
                } else {
                    copyFrame_l(timestamp, sessionMemory_l(frame));
                }
            }
            if (!lent) {
                queueRelease(camera, frame);
            }
        }
        if (restoreNice) {
            setpriority(PRIO_PROCESS, 0, callerNice);
        }
    }

    void deactivate() override {
        {
            Mutex::Autolock _l(mLock);
            mActive = false;
            mSessionMemory.clear();
            ALOGI("%s: %ux%u recording stream: %" PRIu64 " frames copied, %" PRIu64 " lent, %"
                    PRIu64 " dropped", __FUNCTION__, mWidth, mHeight, mCopied, mLentFrames,
                    mDropped);
        }
        // The encoder may still read the last frames. Wait for them, but not for
        // long: it can keep one until the next frame comes, or be gone already.
        for (int i = 0; i < kMaxReturnWaits && isAnythingLent(); i++) {
            usleep(kReturnWaitUs);
        }
        {
            Mutex::Autolock _l(mLock);
            returnAll_l();
        }
        std::unique_lock<std::mutex> lock(mReleaseLock);
        mReleaseIdle.wait(lock, [this] { return mReleaseQueue.empty() && !mReleasing; });
    }

    static constexpr nsecs_t dequeueTimeoutNs() { return kDequeueTimeoutNs; }

private:
    static constexpr nsecs_t kDequeueTimeoutNs = 20000000; // 20 ms
    // The HAL recording pool holds far fewer buffers; a larger map means the HAL
    // hands out fresh MemoryBase objects, and the map restarts rather than grows.
    static constexpr size_t kMaxSessionMemory = 64;
    // Buffers the encoder's queue can hold while frames are lent. More than the
    // HAL has, so attaching one never has to take the place of another.
    static constexpr int kLentBuffers = 24;
    static constexpr int kMaxReturnWaits = 20;
    static constexpr useconds_t kReturnWaitUs = 5000;

    // What the MSM8974 gralloc puts into a buffer's handle (private_handle_t in its
    // gralloc_priv.h): two file descriptors, then twelve integers.
    static constexpr int kMsmFds = 2;
    static constexpr int kMsmInts = 12;
    enum { MSM_FD, MSM_FD_METADATA, MSM_MAGIC, MSM_FLAGS, MSM_SIZE, MSM_OFFSET, MSM_TYPE, MSM_BASE,
            MSM_OFFSET_METADATA, MSM_GPU_ADDRESS, MSM_FORMAT, MSM_WIDTH, MSM_HEIGHT,
            MSM_BASE_METADATA };
    static constexpr int kMsmMagic = 0x676d736d;    // "gmsm"
    static constexpr int kMsmFormatNv12Venus = 0x102;  // HAL_PIXEL_FORMAT_NV12_ENCODEABLE
    // PRIV_FLAGS_SECURE_BUFFER: gralloc doesn't map the memory. Only the video
    // hardware reads it, and a 4K frame takes 12 MB of addresses in each process.
    static constexpr int kMsmFlagUnmapped = 0x400;

    enum class Lending { UNDECIDED, YES, NO };

    // A buffer of the HAL as a graphics buffer.
    struct Lent {
        native_handle_t* handle = nullptr;  // the buffer's; it doesn't own it
        sp<GraphicBuffer> buffer;
        sp<Camera> camera;                  // these two are set while the encoder has it
        sp<IMemory> frame;
    };

    // Returns whether frames can be lent to the encoder. Found out with the first
    // one: its memory must be a buffer of the camera hardware in the encoder's
    // layout, and a buffer of the encoder's queue must be described by a handle
    // this code knows. That buffer is then the pattern for the lent ones.
    bool canLend_l(const sp<IMemory>& frame) {
        if (mLending != Lending::UNDECIDED) {
            return mLending == Lending::YES;
        }
        mLending = Lending::NO;
        if (!property_get_bool("debug.camera.legacy_record_lend", true)) {
            return false;
        }
        ssize_t offset = 0;
        size_t size = 0;
        const sp<IMemoryHeap> heap = frame->getMemory(&offset, &size);
        const size_t stride = ALIGN(mWidth, 128);
        if (heap == nullptr || offset != 0 || !isDmaBuffer(heap->getHeapID())
                || size < stride * (ALIGN(mHeight, 32) + (mHeight + 1) / 2)) {
            return false;
        }
        ANativeWindow* anw = mSurface.get();
        ANativeWindowBuffer* anb;
        if (native_window_dequeue_buffer_and_wait(anw, &anb) != NO_ERROR) {
            return false;
        }
        const sp<GraphicBuffer> pattern(GraphicBuffer::from(anb));
        const native_handle_t* h = pattern->handle;
        if (h->numFds != kMsmFds || h->numInts != kMsmInts || h->data[MSM_MAGIC] != kMsmMagic
                || h->data[MSM_FORMAT] != kMsmFormatNv12Venus) {
            anw->cancelBuffer(anw, anb, /*fenceFd*/-1);
            return false;
        }
        if (mSurface->detachBuffer(pattern) != NO_ERROR
                || mSurface->setMaxDequeuedBufferCount(kLentBuffers) != NO_ERROR) {
            return false;
        }
        mPattern = pattern;
        mLending = Lending::YES;
        ALOGI("%s: the encoder reads the camera's %ux%u buffers of %zu bytes directly", __FUNCTION__,
                mWidth, mHeight, size);
        return true;
    }

    // Returns whether a file descriptor stands for a buffer that hardware can use.
    static bool isDmaBuffer(int fd) {
        char path[32], target[64];
        snprintf(path, sizeof(path), "/proc/self/fd/%d", fd);
        const ssize_t length = readlink(path, target, sizeof(target) - 1);
        if (length <= 0) {
            return false;
        }
        target[length] = 0;
        return strstr(target, "dmabuf") != nullptr;
    }

    // Lends a frame to the encoder. Returns false if that failed: then the frame
    // is dropped and the caller returns it to the HAL.
    bool lendFrame_l(const sp<Camera>& camera, nsecs_t timestamp, const sp<IMemory>& frame) {
        // The binder is kept as the key, so its address can't get a new meaning.
        Lent& lent = mLent[IInterface::asBinder(frame)];
        if (lent.frame != nullptr || (lent.buffer == nullptr && !makeBuffer_l(frame, &lent))) {
            mDropped++;
            return false;
        }
        ANativeWindow* anw = mSurface.get();
        status_t err = mSurface->attachBuffer(lent.buffer.get());
        if (err != NO_ERROR) {
            // The encoder is gone, or it doesn't take the buffer.
            if (mDropped++ == 0) {
                ALOGW("%s: can't attach a buffer: %s (%d)", __FUNCTION__, strerror(-err), err);
            }
            returnAll_l();
            return false;
        }
        err = native_window_set_buffers_timestamp(anw, timestamp);
        if (err == NO_ERROR) {
            err = anw->queueBuffer(anw, lent.buffer.get(), /*fenceFd*/-1);
        }
        if (err != NO_ERROR) {
            ALOGE("%s: queueBuffer failed: %s (%d)", __FUNCTION__, strerror(-err), err);
            mSurface->detachBuffer(lent.buffer);
            mDropped++;
            return false;
        }
        lent.camera = camera;
        lent.frame = frame;
        mLentFrames++;
        return true;
    }

    // Makes a graphics buffer of a frame's memory. Returns false if that failed.
    bool makeBuffer_l(const sp<IMemory>& frame, Lent* lent) {
        size_t size = 0;
        const sp<IMemoryHeap> heap = frame->getMemory(/*offset*/nullptr, &size);
        native_handle_t* handle = heap != nullptr ? native_handle_clone(mPattern->handle) : nullptr;
        if (handle == nullptr) {
            return false;
        }
        close(handle->data[MSM_FD]);
        handle->data[MSM_FD] = fcntl(heap->getHeapID(), F_DUPFD_CLOEXEC, 0);
        handle->data[MSM_FLAGS] |= kMsmFlagUnmapped;
        handle->data[MSM_SIZE] = static_cast<int>(size);
        handle->data[MSM_OFFSET] = 0;
        handle->data[MSM_BASE] = 0;
        handle->data[MSM_GPU_ADDRESS] = 0;
        handle->data[MSM_BASE_METADATA] = 0;
        lent->handle = handle;
        lent->buffer = sp<GraphicBuffer>::make(handle, GraphicBuffer::WRAP_HANDLE,
                mPattern->getWidth(), mPattern->getHeight(), mPattern->getPixelFormat(),
                mPattern->getLayerCount(), mPattern->getUsage(), mPattern->getStride());
        return true;
    }

    // The encoder released a buffer; the release thread takes care of it.
    void onBufferReleased() {
        std::lock_guard<std::mutex> lock(mReleaseLock);
        mBuffersReleased++;
        mReleaseReady.notify_one();
    }

    // Takes released buffers out of the encoder's queue and returns their frames to the HAL.
    void takeBack(int count) {
        Mutex::Autolock _l(mLock);
        if (mLending != Lending::YES) {
            return;
        }
        for (; count > 0; count--) {
            sp<GraphicBuffer> buffer;
            sp<Fence> fence;
            if (mSurface->detachNextBuffer(&buffer, &fence) != NO_ERROR) {
                return;
            }
            for (auto& [binder, lent] : mLent) {
                if (lent.frame != nullptr && lent.buffer->getId() == buffer->getId()) {
                    returnFrame_l(&lent);
                    break;
                }
            }
        }
    }

    void returnFrame_l(Lent* lent) {
        queueRelease(lent->camera, lent->frame);
        lent->camera.clear();
        lent->frame.clear();
    }

    void returnAll_l() {
        for (auto& [binder, lent] : mLent) {
            if (lent.frame != nullptr) {
                returnFrame_l(&lent);
            }
        }
    }

    bool isAnythingLent() {
        Mutex::Autolock _l(mLock);
        for (const auto& [binder, lent] : mLent) {
            if (lent.frame != nullptr) {
                return true;
            }
        }
        return false;
    }

    // Returns the session's IMemory for frame's HAL buffer, keeping frame as that
    // buffer's IMemory the first time the buffer appears.
    sp<IMemory> sessionMemory_l(const sp<IMemory>& frame) {
        const IBinder* key = IInterface::asBinder(frame).get();
        auto it = mSessionMemory.find(key);
        if (it != mSessionMemory.end()) {
            return it->second;
        }
        if (mSessionMemory.size() >= kMaxSessionMemory) {
            mSessionMemory.clear();
        }
        mSessionMemory.emplace(key, frame);
        return frame;
    }

    void queueRelease(const sp<Camera>& camera, const sp<IMemory>& frame) {
        {
            std::lock_guard<std::mutex> lock(mReleaseLock);
            if (!mReleaserStopped) {
                mReleaseQueue.emplace_back(camera, frame);
                mReleaseReady.notify_one();
                return;
            }
        }
        camera->releaseRecordingFrame(frame);
    }

    void releaseLoop() {
        setpriority(PRIO_PROCESS, 0, ANDROID_PRIORITY_URGENT_DISPLAY);
        std::unique_lock<std::mutex> lock(mReleaseLock);
        for (;;) {
            mReleaseReady.wait(lock, [this] {
                return mReleaserStopped || !mReleaseQueue.empty() || mBuffersReleased > 0;
            });
            if (mBuffersReleased > 0 && !mReleaserStopped) {
                const int count = std::exchange(mBuffersReleased, 0);
                lock.unlock();
                takeBack(count);
                lock.lock();
                continue;
            }
            if (mReleaseQueue.empty()) {
                return;
            }
            std::pair<sp<Camera>, sp<IMemory>> next = std::move(mReleaseQueue.front());
            mReleaseQueue.pop_front();
            mReleasing = true;
            lock.unlock();
            next.first->releaseRecordingFrame(next.second);
            next = {};
            lock.lock();
            mReleasing = false;
            if (mReleaseQueue.empty()) {
                mReleaseIdle.notify_all();
            }
        }
    }

    void stopReleaser() {
        {
            std::lock_guard<std::mutex> lock(mReleaseLock);
            mReleaserStopped = true;
            mReleaseReady.notify_one();
        }
        if (mReleaser.joinable()) {
            mReleaser.join();
        }
    }

    void copyFrame_l(nsecs_t timestamp, const sp<IMemory>& frame) {
        const uint8_t* src = static_cast<const uint8_t*>(frame->unsecurePointer());
        const size_t srcSize = frame->size();
        const size_t chromaRows = (mHeight + 1) / 2;
        size_t srcYStride = ALIGN(mWidth, 128);
        size_t srcChromaOffset = srcYStride * ALIGN(mHeight, 32);
        if (src == nullptr || srcSize < srcChromaOffset + srcYStride * chromaRows) {
            srcYStride = mWidth;
            srcChromaOffset = static_cast<size_t>(mWidth) * mHeight;
            if (src == nullptr || srcSize < srcChromaOffset + srcYStride * chromaRows) {
                ALOGE("%s: %zu-byte frame is too small for %ux%u NV12", __FUNCTION__, srcSize,
                        mWidth, mHeight);
                mDropped++;
                return;
            }
        }

        ANativeWindow* anw = mSurface.get();
        ANativeWindowBuffer* anb;
        status_t err = native_window_dequeue_buffer_and_wait(anw, &anb);
        if (err != NO_ERROR) {
            if (mDropped++ == 0 || err != TIMED_OUT) {
                ALOGW("%s: no encoder buffer, dropping frame: %s (%d)", __FUNCTION__,
                        strerror(-err), err);
            }
            return;
        }
        sp<GraphicBuffer> buf(GraphicBuffer::from(anb));
        android_ycbcr ycbcr = android_ycbcr();
        err = buf->lockYCbCr(GRALLOC_USAGE_SW_WRITE_OFTEN, &ycbcr);
        if (err != NO_ERROR) {
            ALOGE("%s: lockYCbCr failed: %s (%d)", __FUNCTION__, strerror(-err), err);
            anw->cancelBuffer(anw, anb, /*fenceFd*/-1);
            mDropped++;
            return;
        }
        if (mCopied == 0) {
            ALOGI("%s: %ux%u source %zu bytes, y stride %zu, chroma at %zu; target y stride %zu,"
                    " c stride %zu, chroma step %zu, cb at %td, cr at %td", __FUNCTION__, mWidth,
                    mHeight, srcSize, srcYStride, srcChromaOffset, ycbcr.ystride, ycbcr.cstride,
                    ycbcr.chroma_step, static_cast<uint8_t*>(ycbcr.cb) -
                    static_cast<uint8_t*>(ycbcr.y), static_cast<uint8_t*>(ycbcr.cr) -
                    static_cast<uint8_t*>(ycbcr.y));
        }

        uint8_t* dstY = static_cast<uint8_t*>(ycbcr.y);
        for (size_t row = 0; row < mHeight; row++) {
            memcpy(dstY + row * ycbcr.ystride, src + row * srcYStride, mWidth);
        }
        const uint8_t* srcC = src + srcChromaOffset;
        uint8_t* dstCb = static_cast<uint8_t*>(ycbcr.cb);
        uint8_t* dstCr = static_cast<uint8_t*>(ycbcr.cr);
        const size_t chromaBytes = mWidth & ~1u;
        for (size_t row = 0; row < chromaRows; row++) {
            const uint8_t* in = srcC + row * srcYStride;
            if (ycbcr.chroma_step == 2 && dstCr == dstCb + 1) {
                memcpy(dstCb + row * ycbcr.cstride, in, chromaBytes);
                continue;
            }
            if (ycbcr.chroma_step == 2 && dstCb == dstCr + 1) {
                swapRecordingChromaRow(dstCr + row * ycbcr.cstride, in, chromaBytes);
                continue;
            }
            uint8_t* cb = dstCb + row * ycbcr.cstride;
            uint8_t* cr = dstCr + row * ycbcr.cstride;
            for (size_t col = 0; col < mWidth / 2; col++) {
                cb[col * ycbcr.chroma_step] = in[2 * col];
                cr[col * ycbcr.chroma_step] = in[2 * col + 1];
            }
        }

        err = buf->unlock();
        if (err == NO_ERROR) {
            err = native_window_set_buffers_timestamp(anw, timestamp);
        }
        if (err != NO_ERROR) {
            ALOGE("%s: unable to finish buffer: %s (%d)", __FUNCTION__, strerror(-err), err);
            anw->cancelBuffer(anw, anb, /*fenceFd*/-1);
            mDropped++;
            return;
        }
        err = anw->queueBuffer(anw, anb, /*fenceFd*/-1);
        if (err != NO_ERROR) {
            ALOGE("%s: queueBuffer failed: %s (%d)", __FUNCTION__, strerror(-err), err);
            mDropped++;
            return;
        }
        mCopied++;
    }

    Mutex mLock;
    const sp<Surface> mSurface;
    const uint32_t mWidth;
    const uint32_t mHeight;
    bool mActive = true;
    uint64_t mCopied = 0;
    uint64_t mLentFrames = 0;
    uint64_t mDropped = 0;
    std::map<const IBinder*, sp<IMemory>> mSessionMemory; // guarded by mLock

    Lending mLending;                    // these three are guarded by mLock
    sp<GraphicBuffer> mPattern;
    std::map<sp<IBinder>, Lent> mLent;   // per buffer of the HAL

    std::mutex mReleaseLock;
    std::condition_variable mReleaseReady;
    std::condition_variable mReleaseIdle;
    std::deque<std::pair<sp<Camera>, sp<IMemory>>> mReleaseQueue;
    int mBuffersReleased = 0;            // by the encoder, not taken back yet
    bool mReleasing = false;
    bool mReleaserStopped = false;
    // Declared last: the thread starts in the constructor and uses every member above.
    std::thread mReleaser;
};

extern "C" {

static jint LegacyCameraDevice_nativeDisconnectSurface(JNIEnv* env, jobject thiz,
          jobject surface) {
    ALOGV("nativeDisconnectSurface");
    if (surface == nullptr) return NO_ERROR;

    sp<ANativeWindow> anw;
    if ((anw = getNativeWindow(env, surface)) == NULL) {
        ALOGV("Buffer queue has already been abandoned.");
        return NO_ERROR;
    }

    status_t err = native_window_api_disconnect(anw.get(), NATIVE_WINDOW_API_CAMERA);
    if(err != NO_ERROR) {
        jniThrowException(env, "java/lang/UnsupportedOperationException",
            "Error while disconnecting surface");
        OVERRIDE_SURFACE_ERROR(err);
        return err;
    }
    return NO_ERROR;
}

static jint LegacyCameraDevice_nativeDetectTextureDimens(JNIEnv* env, jobject thiz,
        jobject surfaceTexture, jintArray dimens) {
    ALOGV("nativeDetectTextureDimens");
    sp<ANativeWindow> anw;
    if ((anw = getNativeWindowFromTexture(env, surfaceTexture)) == NULL) {
        ALOGE("%s: Could not retrieve native window from SurfaceTexture.", __FUNCTION__);
        return BAD_VALUE;
    }

    int32_t dimenBuf[2];
    status_t err = anw->query(anw.get(), NATIVE_WINDOW_WIDTH, dimenBuf);
    if(err != NO_ERROR) {
        ALOGE("%s: Error while querying SurfaceTexture width %s (%d)", __FUNCTION__,
                strerror(-err), err);
        OVERRIDE_SURFACE_ERROR(err);
        return err;
    }

    err = anw->query(anw.get(), NATIVE_WINDOW_HEIGHT, dimenBuf + 1);
    if(err != NO_ERROR) {
        ALOGE("%s: Error while querying SurfaceTexture height %s (%d)", __FUNCTION__,
                strerror(-err), err);
        OVERRIDE_SURFACE_ERROR(err);
        return err;
    }

    env->SetIntArrayRegion(dimens, /*start*/0, /*length*/ARRAY_SIZE(dimenBuf), dimenBuf);
    if (env->ExceptionCheck()) {
        return BAD_VALUE;
    }
    return NO_ERROR;
}

static jint LegacyCameraDevice_nativeConnectSurface(JNIEnv* env, jobject thiz, jobject surface) {
    ALOGV("nativeConnectSurface");
    sp<Surface> s;
    if ((s = getSurface(env, surface)) == NULL) {
        ALOGE("%s: Could not retrieve surface.", __FUNCTION__);
        return BAD_VALUE;
    }
    status_t err = connectSurface(s, CAMERA_DEVICE_BUFFER_SLACK);
    if (err != NO_ERROR) {
        ALOGE("%s: Error while configuring surface %s (%d).", __FUNCTION__, strerror(-err), err);
        OVERRIDE_SURFACE_ERROR(err);
        return err;
    }
    return NO_ERROR;
}

static jint LegacyCameraDevice_nativeProduceFrame(JNIEnv* env, jobject thiz, jobject surface,
        jbyteArray pixelBuffer, jint width, jint height, jint pixelFormat) {
    ALOGV("nativeProduceFrame");
    sp<ANativeWindow> anw;

    if ((anw = getNativeWindow(env, surface)) == NULL) {
        ALOGE("%s: Could not retrieve native window from surface.", __FUNCTION__);
        return BAD_VALUE;
    }

    if (pixelBuffer == NULL) {
        jniThrowNullPointerException(env, "pixelBuffer");
        return DONT_CARE;
    }

    int32_t bufSize = static_cast<int32_t>(env->GetArrayLength(pixelBuffer));
    jbyte* pixels = env->GetByteArrayElements(pixelBuffer, /*is_copy*/NULL);

    if (pixels == NULL) {
        jniThrowNullPointerException(env, "pixels");
        return DONT_CARE;
    }

    status_t err = produceFrame(anw, reinterpret_cast<uint8_t*>(pixels), width, height,
            pixelFormat, bufSize);
    env->ReleaseByteArrayElements(pixelBuffer, pixels, JNI_ABORT);

    if (err != NO_ERROR) {
        ALOGE("%s: Error while producing frame %s (%d).", __FUNCTION__, strerror(-err), err);
        return err;
    }
    return NO_ERROR;
}

static jint LegacyCameraDevice_nativeSetSurfaceFormat(JNIEnv* env, jobject thiz, jobject surface,
        jint pixelFormat) {
    ALOGV("nativeSetSurfaceType");
    sp<ANativeWindow> anw;
    if ((anw = getNativeWindow(env, surface)) == NULL) {
        ALOGE("%s: Could not retrieve native window from surface.", __FUNCTION__);
        return BAD_VALUE;
    }
    status_t err = native_window_set_buffers_format(anw.get(), pixelFormat);
    if (err != NO_ERROR) {
        ALOGE("%s: Error while setting surface format %s (%d).", __FUNCTION__, strerror(-err), err);
        OVERRIDE_SURFACE_ERROR(err);
        return err;
    }
    return NO_ERROR;
}

static jint LegacyCameraDevice_nativeSetSurfaceDimens(JNIEnv* env, jobject thiz, jobject surface,
        jint width, jint height) {
    ALOGV("nativeSetSurfaceDimens");
    sp<ANativeWindow> anw;
    if ((anw = getNativeWindow(env, surface)) == NULL) {
        ALOGE("%s: Could not retrieve native window from surface.", __FUNCTION__);
        return BAD_VALUE;
    }

    // Set user dimensions only
    // The producer dimensions are owned by GL
    status_t err = native_window_set_buffers_user_dimensions(anw.get(), width, height);
    if (err != NO_ERROR) {
        ALOGE("%s: Error while setting surface user dimens %s (%d).", __FUNCTION__, strerror(-err),
                err);
        OVERRIDE_SURFACE_ERROR(err);
        return err;
    }
    return NO_ERROR;
}

static jint LegacyCameraDevice_nativeSetSurfaceOrientation(JNIEnv* env, jobject thiz,
        jobject surface, jint facing, jint orientation) {
    ALOGV("nativeSetSurfaceOrientation");
    sp<ANativeWindow> anw;
    if ((anw = getNativeWindow(env, surface)) == NULL) {
        ALOGE("%s: Could not retrieve native window from surface.", __FUNCTION__);
        return BAD_VALUE;
    }

    status_t err = NO_ERROR;
    CameraMetadata staticMetadata;

    int32_t orientVal = static_cast<int32_t>(orientation);
    uint8_t facingVal = static_cast<uint8_t>(facing);
    staticMetadata.update(ANDROID_SENSOR_ORIENTATION, &orientVal, 1);
    staticMetadata.update(ANDROID_LENS_FACING, &facingVal, 1);

    int32_t transform = 0;

    // MIRROR_MODE_AUTO flips front-facing buffers horizontally and the
    // inverse-display flag keeps the buffer aligned with the physical sensor
    // under UI rotation, the transform the HAL1 Camera2Client applies to its
    // preview stream.
    if ((err = CameraUtils::getRotationTransform(staticMetadata,
            OutputConfiguration::MIRROR_MODE_AUTO, /*enableTransformInverseDisplay*/true,
            /*out*/&transform)) != NO_ERROR) {
        ALOGE("%s: Invalid rotation transform %s (%d)", __FUNCTION__, strerror(-err),
                err);
        return err;
    }

    ALOGV("%s: Setting buffer sticky transform to %d", __FUNCTION__, transform);

    if ((err = native_window_set_buffers_sticky_transform(anw.get(), transform)) != NO_ERROR) {
        ALOGE("%s: Unable to configure surface transform, error %s (%d)", __FUNCTION__,
                strerror(-err), err);
        return err;
    }

    return NO_ERROR;
}

static jint LegacyCameraDevice_nativeSetNextTimestamp(JNIEnv* env, jobject thiz, jobject surface,
        jlong timestamp) {
    ALOGV("nativeSetNextTimestamp");
    sp<ANativeWindow> anw;
    if ((anw = getNativeWindow(env, surface)) == NULL) {
        ALOGE("%s: Could not retrieve native window from surface.", __FUNCTION__);
        return BAD_VALUE;
    }

    status_t err = NO_ERROR;

    if ((err = native_window_set_buffers_timestamp(anw.get(), static_cast<int64_t>(timestamp))) !=
            NO_ERROR) {
        ALOGE("%s: Unable to set surface timestamp, error %s (%d)", __FUNCTION__, strerror(-err),
                err);
        return err;
    }
    return NO_ERROR;
}

static jint LegacyCameraDevice_nativeSetScalingMode(JNIEnv* env, jobject thiz, jobject surface,
        jint mode) {
    ALOGV("nativeSetScalingMode");
    sp<ANativeWindow> anw;
    if ((anw = getNativeWindow(env, surface)) == NULL) {
        ALOGE("%s: Could not retrieve native window from surface.", __FUNCTION__);
        return BAD_VALUE;
    }
    status_t err = NO_ERROR;
    if ((err = native_window_set_scaling_mode(anw.get(), static_cast<int>(mode))) != NO_ERROR) {
        ALOGE("%s: Unable to set surface scaling mode, error %s (%d)", __FUNCTION__,
                strerror(-err), err);
        return err;
    }
    return NO_ERROR;
}

static jint LegacyCameraDevice_nativeStartRecordingStream(JNIEnv* env, jobject thiz,
        jobject camera, jobject surface, jint width, jint height) {
    ALOGV("nativeStartRecordingStream");
    if (width <= 0 || height <= 0) {
        return BAD_VALUE;
    }
    sp<Surface> s = getSurface(env, surface);
    if (s == nullptr) {
        return BAD_VALUE;
    }
    int consumerUsage = 0;
    status_t err = s->query(NATIVE_WINDOW_CONSUMER_USAGE_BITS, &consumerUsage);
    const bool encoder = (consumerUsage & GRALLOC_USAGE_HW_VIDEO_ENCODER) != 0;
    sp<RecordingStreamBridge::ReleaseListener> listener;
    if (encoder) {
        listener = sp<RecordingStreamBridge::ReleaseListener>::make();
    }
    if (err == NO_ERROR) {
        err = connectSurface(s, CAMERA_DEVICE_BUFFER_SLACK, listener);
    }
    if (err == NO_ERROR) {
        err = native_window_set_buffers_dimensions(s.get(), width, height);
    }
    // A GL texture consumer imports the buffer through eglCreateImageKHR, and
    // the Adreno EGL driver accepts YCrCb_420_SP there but rejects the
    // flexible YCbCr_420_888 enum; an encoder takes YCbCr_420_888, which
    // gralloc resolves to its encodeable layout. copyFrame_l writes either
    // through lockYCbCr.
    if (err == NO_ERROR) {
        bool textureOnly = (consumerUsage & GRALLOC_USAGE_HW_TEXTURE) != 0 && !encoder;
        err = native_window_set_buffers_format(s.get(), textureOnly
                ? HAL_PIXEL_FORMAT_YCrCb_420_SP : HAL_PIXEL_FORMAT_YCbCr_420_888);
    }
    if (err != NO_ERROR) {
        ALOGE("%s: unable to configure the recording surface: %s (%d)", __FUNCTION__,
                strerror(-err), err);
        native_window_api_disconnect(s.get(), NATIVE_WINDOW_API_CAMERA);
        OVERRIDE_SURFACE_ERROR(err);
        return err;
    }
    s->setDequeueTimeout(RecordingStreamBridge::dequeueTimeoutNs());

    sp<RecordingStreamBridge> bridge = sp<RecordingStreamBridge>::make(s,
            static_cast<uint32_t>(width), static_cast<uint32_t>(height), encoder);
    if (listener != nullptr) {
        listener->setBridge(bridge);
    }
    sp<CameraRecordingFrameSink> previous;
    sp<Camera> c = android_hardware_Camera_setRecordingFrameSink(env, camera, bridge, &previous);
    if (c == nullptr) {
        native_window_api_disconnect(s.get(), NATIVE_WINDOW_API_CAMERA);
        return NO_INIT;
    }
    err = c->setVideoBufferMode(hardware::ICamera::VIDEO_BUFFER_MODE_DATA_CALLBACK_YUV);
    if (err == NO_ERROR) {
        err = c->startRecording();
    }
    if (err != NO_ERROR) {
        ALOGE("%s: unable to start the recording stream: %s (%d)", __FUNCTION__,
                strerror(-err), err);
        android_hardware_Camera_setRecordingFrameSink(env, camera, previous, nullptr);
        bridge->deactivate();
        native_window_api_disconnect(s.get(), NATIVE_WINDOW_API_CAMERA);
        return err;
    }
    ALOGI("%s: %dx%d recording stream feeds a surface with consumer usage 0x%x", __FUNCTION__,
            width, height, consumerUsage);
    return NO_ERROR;
}

static jint LegacyCameraDevice_nativeStopRecordingStream(JNIEnv* env, jobject thiz,
        jobject camera, jobject surface) {
    ALOGV("nativeStopRecordingStream");
    sp<CameraRecordingFrameSink> previous;
    sp<Camera> c = android_hardware_Camera_setRecordingFrameSink(env, camera, nullptr, &previous);
    if (c == nullptr) {
        return NO_INIT;
    }
    // The bridge returns queued frames on its release thread; deactivate() drains
    // that queue so every frame reaches the HAL before its recording stream stops.
    if (previous != nullptr) {
        previous->deactivate();
    }
    c->stopRecording();
    sp<ANativeWindow> anw = getNativeWindow(env, surface);
    if (anw != nullptr) {
        native_window_api_disconnect(anw.get(), NATIVE_WINDOW_API_CAMERA);
    }
    return NO_ERROR;
}

static jint LegacyCameraDevice_nativeGetJpegFooterSize(JNIEnv* env, jobject thiz) {
    ALOGV("nativeGetJpegFooterSize");
    return static_cast<jint>(sizeof(struct camera3_jpeg_blob));
}

} // extern "C"

static const JNINativeMethod gCameraDeviceMethods[] = {
    { "nativeConnectSurface",
    "(Landroid/view/Surface;)I",
    (void *)LegacyCameraDevice_nativeConnectSurface },
    { "nativeProduceFrame",
    "(Landroid/view/Surface;[BIII)I",
    (void *)LegacyCameraDevice_nativeProduceFrame },
    { "nativeSetSurfaceFormat",
    "(Landroid/view/Surface;I)I",
    (void *)LegacyCameraDevice_nativeSetSurfaceFormat },
    { "nativeSetSurfaceDimens",
    "(Landroid/view/Surface;II)I",
    (void *)LegacyCameraDevice_nativeSetSurfaceDimens },
    { "nativeDetectTextureDimens",
    "(Landroid/graphics/SurfaceTexture;[I)I",
    (void *)LegacyCameraDevice_nativeDetectTextureDimens },
    { "nativeSetSurfaceOrientation",
    "(Landroid/view/Surface;II)I",
    (void *)LegacyCameraDevice_nativeSetSurfaceOrientation },
    { "nativeSetNextTimestamp",
    "(Landroid/view/Surface;J)I",
    (void *)LegacyCameraDevice_nativeSetNextTimestamp },
    { "nativeGetJpegFooterSize",
    "()I",
    (void *)LegacyCameraDevice_nativeGetJpegFooterSize },
    { "nativeSetScalingMode",
    "(Landroid/view/Surface;I)I",
    (void *)LegacyCameraDevice_nativeSetScalingMode },
    { "nativeDisconnectSurface",
    "(Landroid/view/Surface;)I",
    (void *)LegacyCameraDevice_nativeDisconnectSurface },
    { "nativeStartRecordingStream",
    "(Landroid/hardware/Camera;Landroid/view/Surface;II)I",
    (void *)LegacyCameraDevice_nativeStartRecordingStream },
    { "nativeStopRecordingStream",
    "(Landroid/hardware/Camera;Landroid/view/Surface;)I",
    (void *)LegacyCameraDevice_nativeStopRecordingStream },
};

// Get all the required offsets in java class and register native functions
int register_android_hardware_camera2_legacy_LegacyCameraDevice(JNIEnv* env)
{
    // Register native functions
    return RegisterMethodsOrDie(env,
            CAMERA_DEVICE_CLASS_NAME,
            gCameraDeviceMethods,
            NELEM(gCameraDeviceMethods));
}
