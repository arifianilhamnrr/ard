#import <Foundation/Foundation.h>
#import <AppKit/AppKit.h>
#import <CoreGraphics/CoreGraphics.h>
#import <CoreMedia/CoreMedia.h>
#import <CoreMediaIO/CMIOHardware.h>
#import <CoreMediaIO/CMIOHardwareDevice.h>
#import <CoreMediaIO/CMIOHardwareStream.h>
#import <CoreVideo/CoreVideo.h>
#import <CoreAudio/CoreAudio.h>
#import <AudioToolbox/AudioToolbox.h>
#import <VideoToolbox/VideoToolbox.h>
#import <ScreenCaptureKit/ScreenCaptureKit.h>
#import <SystemExtensions/SystemExtensions.h>
#import <ApplicationServices/ApplicationServices.h>

#include <stdint.h>
#include <stdlib.h>
#include <string.h>
#include <stdatomic.h>
#include <pthread.h>
#include <unistd.h>
#include <math.h>
#include <dlfcn.h>

typedef void (*ArdMacFrameCallback)(
    void *user_data,
    const uint8_t *data,
    int len,
    uint64_t pts_us,
    int is_keyframe
);

typedef void (*ArdMacAudioCallback)(
    void *user_data,
    const uint8_t *pcm16_data,
    int len,
    uint64_t pts_us
);

typedef void (*ArdMacVoidCallback)(void *user_data);

/* ===================== BUILT-IN NATIVE VIRTUAL DISPLAY (CGVirtualDisplay) =====================
 * Uses Apple's built-in CoreGraphics CGVirtualDisplay Objective-C runtime API (macOS 11+,
 * both Intel Hackintosh & Apple Silicon) so ARD creates & live-resizes its own virtual monitor
 * (Landscape <-> Portrait, HiDPI scaling, 60/90Hz) WITHOUT needing BetterDisplay!
 */

@interface CGVirtualDisplayMode : NSObject
@property (readonly, nonatomic) unsigned int width;
@property (readonly, nonatomic) unsigned int height;
@property (readonly, nonatomic) double refreshRate;
- (instancetype)initWithWidth:(unsigned int)width height:(unsigned int)height refreshRate:(double)refreshRate;
@end

@interface CGVirtualDisplaySettings : NSObject
@property (nonatomic) unsigned int hiDPI;
@property (retain, nonatomic) NSArray<CGVirtualDisplayMode *> *modes;
@end

@interface CGVirtualDisplayDescriptor : NSObject
@property (retain, nonatomic) dispatch_queue_t queue;
@property (retain, nonatomic) NSString *name;
@property (nonatomic) unsigned int maxPixelsWide;
@property (nonatomic) unsigned int maxPixelsHigh;
@property (nonatomic) CGSize sizeInMillimeters;
@property (nonatomic) unsigned int productID;
@property (nonatomic) unsigned int vendorID;
@property (nonatomic) unsigned int serialNum;
@property (nonatomic) CGPoint redPrimary;
@property (nonatomic) CGPoint greenPrimary;
@property (nonatomic) CGPoint bluePrimary;
@property (nonatomic) CGPoint whitePoint;
@property (copy, nonatomic) void (^terminationHandler)(id display, id error);
@end

@interface CGVirtualDisplay : NSObject
@property (readonly, nonatomic) CGDirectDisplayID displayID;
- (instancetype)initWithDescriptor:(CGVirtualDisplayDescriptor *)descriptor;
- (BOOL)applySettings:(CGVirtualDisplaySettings *)settings;
@end

static id g_virtual_display = nil;
static dispatch_queue_t g_vdisp_queue = nil;
static CGDirectDisplayID g_virtual_display_id = 0;
static int g_vdisp_last_w = 0;
static int g_vdisp_last_h = 0;
static int g_vdisp_logical_w = 0;
static int g_vdisp_logical_h = 0;
static int g_vdisp_last_fps = 0;
static float g_vdisp_last_scale = 0.0f;

static int is_virtual_selector(const char *selector) {
    if (!selector || selector[0] == '\0') return 1;
    if (strcasecmp(selector, "virtual") == 0) return 1;
    if (strcasecmp(selector, "auto") == 0) return 1;
    if (strcasecmp(selector, "HEADLESS-TAB") == 0) return 1;
    return 0;
}

static int g_vdisp_atexit_registered = 0;

void ard_mac_destroy_virtual_display(void);
void ard_mac_configure_display_scaled(uint32_t display_id, int req_w, int req_h, int req_fps, float req_scale);
void ard_mac_configure_display(uint32_t display_id, int req_w, int req_h, int req_fps);
void ard_mac_restore_audio_mute(void);

uint32_t ard_mac_ensure_virtual_display(int req_w, int req_h, int req_fps, float req_scale) {
    @autoreleasepool {
        Class descCls = NSClassFromString(@"CGVirtualDisplayDescriptor");
        Class modeCls = NSClassFromString(@"CGVirtualDisplayMode");
        Class settingsCls = NSClassFromString(@"CGVirtualDisplaySettings");
        Class displayCls = NSClassFromString(@"CGVirtualDisplay");
        if (!descCls || !modeCls || !settingsCls || !displayCls) {
            NSLog(@"[ard-mac] CGVirtualDisplay unavailable on this macOS version; falling back to main display.");
            return CGMainDisplayID();
        }

        if (req_w < 320) req_w = 2560;
        if (req_h < 320) req_h = 1600;
        if (req_fps < 15) req_fps = 60;
        if (req_scale < 0.5f) req_scale = 1.0f;

        BOOL newly_created = NO;
        if (!g_virtual_display) {
            if (!g_vdisp_queue) {
                g_vdisp_queue = dispatch_queue_create("com.ard.mac.virtualdisplay", DISPATCH_QUEUE_SERIAL);
            }
            CGVirtualDisplayDescriptor *desc = [[descCls alloc] init];
            desc.queue = g_vdisp_queue;
            desc.name = @"ARD Virtual Display";
            desc.maxPixelsWide = 3840;
            desc.maxPixelsHigh = 3840;
            /* ~12-inch tablet physical dimensions for natural macOS DPI */
            desc.sizeInMillimeters = (req_h > req_w) ? CGSizeMake(175.0, 280.0) : CGSizeMake(280.0, 175.0);
            desc.vendorID = 0x4152;  /* 'AR' */
            desc.productID = 0x4401; /* 'D\x01' */
            desc.serialNum = 0x0001;
            /* Standard sRGB / Rec.709 primaries so ColorSync assigns accurate color */
            desc.redPrimary = CGPointMake(0.6400, 0.3300);
            desc.greenPrimary = CGPointMake(0.3000, 0.6000);
            desc.bluePrimary = CGPointMake(0.1500, 0.0600);
            desc.whitePoint = CGPointMake(0.3127, 0.3290);
            desc.terminationHandler = ^(id disp, id err) {
                NSLog(@"[ard-mac] Virtual display terminated: %@", err);
                g_virtual_display = nil;
                g_virtual_display_id = 0;
            };

            id vdisp = [[displayCls alloc] initWithDescriptor:desc];
            if (!vdisp) {
                NSLog(@"[ard-mac] Failed to allocate CGVirtualDisplay; falling back to main display.");
                return CGMainDisplayID();
            }
            g_virtual_display = vdisp;
            g_virtual_display_id = [(CGVirtualDisplay *)vdisp displayID];
            if (!g_vdisp_atexit_registered) {
                atexit(ard_mac_destroy_virtual_display);
                g_vdisp_atexit_registered = 1;
            }
            newly_created = YES;
            NSLog(@"[ard-mac] Created built-in native 'ARD Virtual Display' (CGDirectDisplayID=%u)", g_virtual_display_id);
        }

        BOOL changed = newly_created ||
            g_vdisp_last_w != req_w ||
            g_vdisp_last_h != req_h ||
            g_vdisp_last_fps != req_fps ||
            fabsf(g_vdisp_last_scale - req_scale) > 0.05f;

        if (changed && g_virtual_display) {
            CGVirtualDisplaySettings *settings = [[settingsCls alloc] init];
            NSMutableArray *modes = [NSMutableArray array];

            /* For HiDPI scaling (e.g. 1.25x or 2.0x), expose scaled logical mode + native pixel mode.
             * CGVirtualDisplay with hiDPI=1 automatically renders logical WxH at 2x backing resolution. */
            if (req_scale > 1.08f) {
                settings.hiDPI = 1;
                unsigned int log_w = (unsigned int)(((int)roundf((float)req_w / req_scale)) & ~1);
                unsigned int log_h = (unsigned int)(((int)roundf((float)req_h / req_scale)) & ~1);
                if (log_w >= 640 && log_h >= 480) {
                    [modes addObject:[[modeCls alloc] initWithWidth:log_w height:log_h refreshRate:(double)req_fps]];
                    if (req_fps != 60) {
                        [modes addObject:[[modeCls alloc] initWithWidth:log_w height:log_h refreshRate:60.0]];
                    }
                }
            } else {
                settings.hiDPI = 0;
            }

            /* Always include exact native pixel mode (and 60Hz fallback) */
            [modes addObject:[[modeCls alloc] initWithWidth:(unsigned int)req_w height:(unsigned int)req_h refreshRate:(double)req_fps]];
            if (req_fps != 60) {
                [modes addObject:[[modeCls alloc] initWithWidth:(unsigned int)req_w height:(unsigned int)req_h refreshRate:60.0]];
            }

            settings.modes = modes;
            BOOL ok = [(CGVirtualDisplay *)g_virtual_display applySettings:settings];
            if (!ok) {
                NSLog(@"[ard-mac] CGVirtualDisplay applySettings(%dx%d@%d scale=%.2f) returned NO", req_w, req_h, req_fps, req_scale);
            } else {
                g_vdisp_last_w = req_w;
                g_vdisp_last_h = req_h;
                g_vdisp_last_fps = req_fps;
                g_vdisp_last_scale = req_scale;
                /* Track expected logical point dimensions (differs from backing pixels in HiDPI modes) */
                if (req_scale > 1.08f) {
                    int lw = ((int)roundf((float)req_w / req_scale)) & ~1;
                    int lh = ((int)roundf((float)req_h / req_scale)) & ~1;
                    g_vdisp_logical_w = (lw >= 640 && lh >= 480) ? lw : req_w;
                    g_vdisp_logical_h = (lw >= 640 && lh >= 480) ? lh : req_h;
                } else {
                    g_vdisp_logical_w = req_w;
                    g_vdisp_logical_h = req_h;
                }
                /* Give WindowServer a moment to publish the new virtual display mode to ScreenCaptureKit */
                usleep(newly_created ? 220000 : 120000);
                CFRunLoopRunInMode(kCFRunLoopDefaultMode, 0.01, true);
                ard_mac_configure_display_scaled(g_virtual_display_id, req_w, req_h, req_fps, req_scale);
                CFRunLoopRunInMode(kCFRunLoopDefaultMode, 0.01, true);
            }
        }

        return g_virtual_display_id ? g_virtual_display_id : CGMainDisplayID();
    }
}

void ard_mac_destroy_virtual_display(void) {
    @autoreleasepool {
        if (g_virtual_display) {
            NSLog(@"[ard-mac] Destroying built-in 'ARD Virtual Display' (id=%u)", g_virtual_display_id);
            g_virtual_display = nil;
            g_virtual_display_id = 0;
            g_vdisp_last_w = 0;
            g_vdisp_last_h = 0;
            g_vdisp_logical_w = 0;
            g_vdisp_logical_h = 0;
            g_vdisp_last_fps = 0;
            g_vdisp_last_scale = 0.0f;
        }
    }
}

/* ===================== DISPLAY SELECTION & MODE SWITCH ===================== */

uint32_t ard_mac_resolve_display_id(const char *selector) {
    if (is_virtual_selector(selector)) {
        if (g_virtual_display_id != 0) {
            return g_virtual_display_id;
        }
        return ard_mac_ensure_virtual_display(2560, 1600, 60, 1.25f);
    }

    if (selector && strcasecmp(selector, "main") == 0) {
        return CGMainDisplayID();
    }

    CGDirectDisplayID displays[16];
    uint32_t count = 0;
    if (CGGetOnlineDisplayList(16, displays, &count) != kCGErrorSuccess || count == 0) {
        return CGMainDisplayID();
    }

    if (selector && selector[0] != '\0') {
        /* Allow passing numeric display index (0, 1, ...) or direct CGDirectDisplayID */
        char *end = NULL;
        long val = strtol(selector, &end, 10);
        if (end != selector && *end == '\0') {
            if (val >= 0 && (uint32_t)val < count) {
                return displays[val];
            }
            for (uint32_t i = 0; i < count; i++) {
                if (displays[i] == (CGDirectDisplayID)val) {
                    return displays[i];
                }
            }
        }
    }

    return CGMainDisplayID();
}

void ard_mac_configure_display(uint32_t display_id, int req_w, int req_h, int req_fps) {
    ard_mac_configure_display_scaled(display_id, req_w, req_h, req_fps, 1.0f);
}

void ard_mac_configure_display_scaled(uint32_t display_id, int req_w, int req_h, int req_fps, float req_scale) {
    NSDictionary *opts = @{ (__bridge NSString *)kCGDisplayShowDuplicateLowResolutionModes : @YES };
    CFArrayRef modes = CGDisplayCopyAllDisplayModes(display_id, (__bridge CFDictionaryRef)opts);
    if (!modes) return;

    int want_hidpi = (req_scale > 1.08f);
    int target_log_w = want_hidpi ? (((int)roundf((float)req_w / req_scale)) & ~1) : req_w;
    int target_log_h = want_hidpi ? (((int)roundf((float)req_h / req_scale)) & ~1) : req_h;
    if (target_log_w < 640 || target_log_h < 480) {
        target_log_w = req_w;
        target_log_h = req_h;
        want_hidpi = 0;
    }

    CGDisplayModeRef best = NULL;
    int best_score = INT32_MAX;
    CFIndex n = CFArrayGetCount(modes);
    for (CFIndex i = 0; i < n; i++) {
        CGDisplayModeRef m = (CGDisplayModeRef)CFArrayGetValueAtIndex(modes, i);
        int pw = (int)CGDisplayModeGetPixelWidth(m);
        int ph = (int)CGDisplayModeGetPixelHeight(m);
        int lw = (int)CGDisplayModeGetWidth(m);
        int lh = (int)CGDisplayModeGetHeight(m);

        /* Match orientation first (important for auto-rotate with virtual monitors!) */
        int want_portrait = (req_h > req_w);
        int mode_portrait = (lh > lw);
        if (want_portrait != mode_portrait) continue;

        int is_hidpi_mode = (pw > lw) ? 1 : 0;
        int diff;
        int hidpi_pen = 0;
        if (want_hidpi) {
            diff = abs(lw - target_log_w) + abs(lh - target_log_h);
            hidpi_pen = is_hidpi_mode ? 0 : 120;
        } else {
            int diff_px = abs(pw - req_w) + abs(ph - req_h);
            int diff_log = abs(lw - req_w) + abs(lh - req_h);
            diff = diff_px < diff_log ? diff_px : diff_log;
            hidpi_pen = is_hidpi_mode ? 80 : 0;
        }

        double rate = CGDisplayModeGetRefreshRate(m);
        int rate_pen = (rate > 1.0) ? (int)fabs(rate - (double)req_fps) * 4 : 0;
        int score = diff * 10 + hidpi_pen + rate_pen;

        if (score < best_score) {
            best_score = score;
            best = m;
        }
    }

    /* Apply only if reasonably close (e.g. virtual display supports the orientation/size) */
    if (best && best_score < 2400) {
        CGDisplayConfigRef cfg = NULL;
        if (CGBeginDisplayConfiguration(&cfg) == kCGErrorSuccess) {
            if (CGConfigureDisplayWithDisplayMode(cfg, display_id, best, NULL) == kCGErrorSuccess) {
                CGCompleteDisplayConfiguration(cfg, kCGConfigureForSession);
                if (g_virtual_display_id != 0 && display_id == g_virtual_display_id) {
                    int actual_lw = (int)CGDisplayModeGetWidth(best);
                    int actual_lh = (int)CGDisplayModeGetHeight(best);
                    if (actual_lw > 0 && actual_lh > 0) {
                        g_vdisp_logical_w = actual_lw;
                        g_vdisp_logical_h = actual_lh;
                    }
                    NSLog(@"[ard-mac] Active virtual display mode: logical=%dx%d px=%dx%d @%.0fHz",
                          actual_lw, actual_lh,
                          (int)CGDisplayModeGetPixelWidth(best),
                          (int)CGDisplayModeGetPixelHeight(best),
                          CGDisplayModeGetRefreshRate(best));
                }
            } else {
                CGCancelDisplayConfiguration(cfg);
            }
        }
    }

    CFRelease(modes);
}

/* ===================== SCREENCAPTUREKIT + VIDEOTOOLBOX ===================== */

@class ArdScOutputDelegate;

typedef struct ArdMacStream {
    uint32_t display_id;
    int width;
    int height;
    int fps;
    int bitrate_kbps;
    int codec_id; /* 0 = H264, 1 = HEVC */

    VTCompressionSessionRef vt_session;
    SCStream *sc_stream;
    ArdScOutputDelegate *delegate;
    dispatch_queue_t capture_queue;

    ArdMacFrameCallback callback;
    void *user_data;

    _Atomic int force_idr;
    _Atomic int stopping;
    uint64_t start_mach_ns;
} ArdMacStream;

static void append_start_code(NSMutableData *buf) {
    static const uint8_t sc[4] = {0x00, 0x00, 0x00, 0x01};
    [buf appendBytes:sc length:4];
}

static void vt_output_callback(
    void *outputCallbackRefCon,
    void *sourceFrameRefCon,
    OSStatus status,
    VTEncodeInfoFlags infoFlags,
    CMSampleBufferRef sampleBuffer
) {
    ArdMacStream *s = (ArdMacStream *)outputCallbackRefCon;
    if (!s || atomic_load(&s->stopping) || status != noErr || !sampleBuffer) return;
    if (!CMSampleBufferDataIsReady(sampleBuffer)) return;

    int is_keyframe = 1;
    CFArrayRef attachments = CMSampleBufferGetSampleAttachmentsArray(sampleBuffer, false);
    if (attachments && CFArrayGetCount(attachments) > 0) {
        CFDictionaryRef dict = (CFDictionaryRef)CFArrayGetValueAtIndex(attachments, 0);
        CFBooleanRef not_sync = NULL;
        if (CFDictionaryGetValueIfPresent(dict, kCMSampleAttachmentKey_NotSync, (const void **)&not_sync)) {
            if (not_sync == kCFBooleanTrue) {
                is_keyframe = 0;
            }
        }
    }

    NSMutableData *annexb = [[NSMutableData alloc] initWithCapacity:131072];

    /* Prepend VPS/SPS/PPS on every IDR keyframe so Android MediaCodec can always recover/reconfigure cleanly */
    if (is_keyframe) {
        CMFormatDescriptionRef fmt = CMSampleBufferGetFormatDescription(sampleBuffer);
        if (fmt) {
            if (s->codec_id == 1) {
                /* HEVC: VPS (0), SPS (1), PPS (2) */
                size_t ps_count = 0;
                if (CMVideoFormatDescriptionGetHEVCParameterSetAtIndex(fmt, 0, NULL, NULL, &ps_count, NULL) == noErr) {
                    for (size_t i = 0; i < ps_count; i++) {
                        const uint8_t *ps = NULL;
                        size_t ps_len = 0;
                        if (CMVideoFormatDescriptionGetHEVCParameterSetAtIndex(fmt, i, &ps, &ps_len, NULL, NULL) == noErr && ps && ps_len > 0) {
                            append_start_code(annexb);
                            [annexb appendBytes:ps length:ps_len];
                        }
                    }
                }
            } else {
                /* H.264: SPS (0), PPS (1) */
                size_t ps_count = 0;
                if (CMVideoFormatDescriptionGetH264ParameterSetAtIndex(fmt, 0, NULL, NULL, &ps_count, NULL) == noErr) {
                    for (size_t i = 0; i < ps_count; i++) {
                        const uint8_t *ps = NULL;
                        size_t ps_len = 0;
                        if (CMVideoFormatDescriptionGetH264ParameterSetAtIndex(fmt, i, &ps, &ps_len, NULL, NULL) == noErr && ps && ps_len > 0) {
                            append_start_code(annexb);
                            [annexb appendBytes:ps length:ps_len];
                        }
                    }
                }
            }
        }
    }

    /* Convert AVCC/HVCC 4-byte length-prefixed NALUs into Annex-B stream */
    CMBlockBufferRef block = CMSampleBufferGetDataBuffer(sampleBuffer);
    if (!block) return;
    size_t total_len = 0;
    char *data_ptr = NULL;
    if (CMBlockBufferGetDataPointer(block, 0, NULL, &total_len, &data_ptr) != kCMBlockBufferNoErr || !data_ptr) {
        return;
    }

    size_t offset = 0;
    while (offset + 4 <= total_len) {
        uint32_t nalu_len = 0;
        memcpy(&nalu_len, data_ptr + offset, 4);
        nalu_len = CFSwapInt32BigToHost(nalu_len);
        offset += 4;
        if (nalu_len == 0 || offset + nalu_len > total_len) break;
        append_start_code(annexb);
        [annexb appendBytes:(data_ptr + offset) length:nalu_len];
        offset += nalu_len;
    }

    if (annexb.length > 0 && s->callback) {
        CMTime pts = CMSampleBufferGetPresentationTimeStamp(sampleBuffer);
        uint64_t pts_us = CMTIME_IS_VALID(pts)
            ? (uint64_t)(CMTimeGetSeconds(pts) * 1000000.0)
            : 0;
        s->callback(s->user_data, (const uint8_t *)annexb.bytes, (int)annexb.length, pts_us, is_keyframe);
    }
}

@interface ArdScOutputDelegate : NSObject <SCStreamOutput, SCStreamDelegate>
@property (nonatomic, assign) ArdMacStream *owner;
@end

@implementation ArdScOutputDelegate

- (void)stream:(SCStream *)stream
didOutputSampleBuffer:(CMSampleBufferRef)sampleBuffer
        ofType:(SCStreamOutputType)type {
    if (type != SCStreamOutputTypeScreen || !self.owner) return;
    ArdMacStream *s = self.owner;
    if (atomic_load(&s->stopping) || !s->vt_session) return;

    CVImageBufferRef img_buf = CMSampleBufferGetImageBuffer(sampleBuffer);
    if (!img_buf) return;

    CMTime pts = CMSampleBufferGetPresentationTimeStamp(sampleBuffer);
    CMTime dur = CMTimeMake(1, s->fps > 0 ? s->fps : 60);

    NSDictionary *frameProps = nil;
    if (atomic_exchange(&s->force_idr, 0) != 0) {
        frameProps = @{ (__bridge NSString *)kVTEncodeFrameOptionKey_ForceKeyFrame : @YES };
    }

    VTCompressionSessionEncodeFrame(
        s->vt_session,
        img_buf,
        pts,
        dur,
        (__bridge CFDictionaryRef)frameProps,
        NULL,
        NULL
    );
}

- (void)stream:(SCStream *)stream didStopWithError:(NSError *)error {
    if (error) {
        NSLog(@"[ard-mac] SCStream stopped with error: %@", error);
    }
}

@end

ArdMacStream *ard_mac_stream_create(
    uint32_t display_id,
    int width,
    int height,
    int fps,
    int bitrate_kbps,
    int codec_id,
    ArdMacFrameCallback cb,
    void *user_data
) {
    @autoreleasepool {
        ArdMacStream *s = (ArdMacStream *)calloc(1, sizeof(ArdMacStream));
        if (!s) return NULL;
        s->display_id = display_id;
        s->width = width;
        s->height = height;
        s->fps = fps > 0 ? fps : 60;
        s->bitrate_kbps = bitrate_kbps > 0 ? bitrate_kbps : 20000;
        s->codec_id = codec_id;
        s->callback = cb;
        s->user_data = user_data;
        atomic_store(&s->force_idr, 1);
        atomic_store(&s->stopping, 0);

        /* 1. Create VideoToolbox hardware encoder session */
        CMVideoCodecType vt_codec = (codec_id == 1) ? kCMVideoCodecType_HEVC : kCMVideoCodecType_H264;
        NSDictionary *encSpec = @{
            (__bridge NSString *)kVTVideoEncoderSpecification_EnableHardwareAcceleratedVideoEncoder : @YES
        };

        OSStatus st = VTCompressionSessionCreate(
            kCFAllocatorDefault,
            width,
            height,
            vt_codec,
            (__bridge CFDictionaryRef)encSpec,
            NULL,
            NULL,
            vt_output_callback,
            s,
            &s->vt_session
        );
        if (st != noErr || !s->vt_session) {
            NSLog(@"[ard-mac] VTCompressionSessionCreate failed: %d", (int)st);
            free(s);
            return NULL;
        }

        VTSessionSetProperty(s->vt_session, kVTCompressionPropertyKey_RealTime, kCFBooleanTrue);
        VTSessionSetProperty(s->vt_session, kVTCompressionPropertyKey_AllowFrameReordering, kCFBooleanFalse);
        VTSessionSetProperty(
            s->vt_session,
            kVTCompressionPropertyKey_ProfileLevel,
            (codec_id == 1) ? kVTProfileLevel_HEVC_Main_AutoLevel : kVTProfileLevel_H264_Main_AutoLevel
        );
        int gop = s->fps * 600; /* Lossless TCP: avoid periodic 2s IDR micro-stutters on Wi-Fi */
        VTSessionSetProperty(s->vt_session, kVTCompressionPropertyKey_MaxKeyFrameInterval, (__bridge CFTypeRef)@(gop));
        VTSessionSetProperty(s->vt_session, kVTCompressionPropertyKey_ExpectedFrameRate, (__bridge CFTypeRef)@(s->fps));
        int64_t bps = (int64_t)s->bitrate_kbps * 1000LL;
        VTSessionSetProperty(s->vt_session, kVTCompressionPropertyKey_AverageBitRate, (__bridge CFTypeRef)@(bps));
        NSArray *limits = @[ @(bps / 8), @(1.0) ];
        VTSessionSetProperty(s->vt_session, kVTCompressionPropertyKey_DataRateLimits, (__bridge CFTypeRef)limits);
        VTSessionSetProperty(s->vt_session, kVTCompressionPropertyKey_ColorPrimaries, kCVImageBufferColorPrimaries_ITU_R_709_2);
        VTSessionSetProperty(s->vt_session, kVTCompressionPropertyKey_TransferFunction, kCVImageBufferTransferFunction_ITU_R_709_2);
        VTSessionSetProperty(s->vt_session, kVTCompressionPropertyKey_YCbCrMatrix, kCVImageBufferYCbCrMatrix_ITU_R_709_2);
        VTCompressionSessionPrepareToEncodeFrames(s->vt_session);

        /* 2. Acquire SCDisplay via ScreenCaptureKit */
        __block SCDisplay *targetDisplay = nil;
        __block NSError *contentErr = nil;
        dispatch_semaphore_t sem = dispatch_semaphore_create(0);

        [SCShareableContent getShareableContentWithCompletionHandler:^(SCShareableContent *content, NSError *error) {
            if (error) {
                contentErr = error;
            } else {
                for (SCDisplay *d in content.displays) {
                    if (d.displayID == display_id) {
                        targetDisplay = d;
                        break;
                    }
                }
                if (!targetDisplay && content.displays.count > 0) {
                    targetDisplay = content.displays.firstObject;
                }
            }
            dispatch_semaphore_signal(sem);
        }];
        dispatch_semaphore_wait(sem, dispatch_time(DISPATCH_TIME_NOW, 5LL * NSEC_PER_SEC));

        if (!targetDisplay) {
            NSLog(@"[ard-mac] Could not access SCDisplay (err=%@). Grant Screen Recording permission.", contentErr);
            VTCompressionSessionInvalidate(s->vt_session);
            CFRelease(s->vt_session);
            free(s);
            return NULL;
        }

        SCContentFilter *filter = [[SCContentFilter alloc] initWithDisplay:targetDisplay excludingWindows:@[]];
        SCStreamConfiguration *cfg = [[SCStreamConfiguration alloc] init];
        cfg.width = (size_t)width;
        cfg.height = (size_t)height;
        cfg.minimumFrameInterval = CMTimeMake(1, s->fps);
        cfg.pixelFormat = kCVPixelFormatType_420YpCbCr8BiPlanarVideoRange;
        cfg.showsCursor = YES;
        cfg.queueDepth = 2;

        s->delegate = [[ArdScOutputDelegate alloc] init];
        s->delegate.owner = s;
        s->capture_queue = dispatch_queue_create("com.ard.mac.capture", DISPATCH_QUEUE_SERIAL);

        s->sc_stream = [[SCStream alloc] initWithFilter:filter configuration:cfg delegate:s->delegate];
        NSError *addErr = nil;
        if (![s->sc_stream addStreamOutput:s->delegate
                                      type:SCStreamOutputTypeScreen
                        sampleHandlerQueue:s->capture_queue
                                     error:&addErr]) {
            NSLog(@"[ard-mac] addStreamOutput failed: %@", addErr);
            VTCompressionSessionInvalidate(s->vt_session);
            CFRelease(s->vt_session);
            free(s);
            return NULL;
        }

        __block NSError *startErr = nil;
        dispatch_semaphore_t startSem = dispatch_semaphore_create(0);
        [s->sc_stream startCaptureWithCompletionHandler:^(NSError *error) {
            startErr = error;
            dispatch_semaphore_signal(startSem);
        }];
        dispatch_semaphore_wait(startSem, dispatch_time(DISPATCH_TIME_NOW, 5LL * NSEC_PER_SEC));

        if (startErr) {
            NSLog(@"[ard-mac] SCStream startCapture failed: %@", startErr);
            VTCompressionSessionInvalidate(s->vt_session);
            CFRelease(s->vt_session);
            free(s);
            return NULL;
        }

        return s;
    }
}

void ard_mac_stream_force_idr(ArdMacStream *s) {
    if (!s) return;
    atomic_store(&s->force_idr, 1);
}

void ard_mac_stream_destroy(ArdMacStream *s) {
    if (!s) return;
    @autoreleasepool {
        atomic_store(&s->stopping, 1);
        if (s->sc_stream) {
            dispatch_semaphore_t sem = dispatch_semaphore_create(0);
            [s->sc_stream stopCaptureWithCompletionHandler:^(NSError *error) {
                dispatch_semaphore_signal(sem);
            }];
            dispatch_semaphore_wait(sem, dispatch_time(DISPATCH_TIME_NOW, 2LL * NSEC_PER_SEC));
            s->sc_stream = nil;
        }
        if (s->delegate) {
            s->delegate.owner = NULL;
            s->delegate = nil;
        }
        if (s->vt_session) {
            VTCompressionSessionCompleteFrames(s->vt_session, kCMTimeInvalid);
            VTCompressionSessionInvalidate(s->vt_session);
            CFRelease(s->vt_session);
            s->vt_session = NULL;
        }
        s->capture_queue = nil;
        free(s);
    }
}

/* ===================== COREGRAPHICS INPUT INJECTION ===================== */

static CGPoint g_last_pos = {0, 0};
static int g_left_down = 0;
static int g_right_down = 0;
static CGEventFlags g_mod_flags = 0;

/* macOS does not work out double clicks for synthetic events: each mouse event has to carry the
 * click count itself, otherwise two quick clicks stay two single clicks. */
static int64_t g_click_count = 1;
static CFAbsoluteTime g_click_time = 0;
static CGPoint g_click_pos = {0, 0};
static uint32_t g_click_button = 0;

static int64_t ard_mac_next_click_count(uint32_t linux_btn, CGPoint pos) {
    CFAbsoluteTime now = CFAbsoluteTimeGetCurrent();
    int repeat = linux_btn == g_click_button &&
                 (now - g_click_time) <= [NSEvent doubleClickInterval] &&
                 fabs(pos.x - g_click_pos.x) <= 5.0 && fabs(pos.y - g_click_pos.y) <= 5.0;
    g_click_count = repeat ? g_click_count + 1 : 1;
    g_click_time = now;
    g_click_pos = pos;
    g_click_button = linux_btn;
    return g_click_count;
}

/* Post a pointer event carrying the current click count and held keyboard modifiers. */
static void ard_mac_post_mouse(CGEventType type, CGPoint pos, CGMouseButton button) {
    CGEventRef ev = CGEventCreateMouseEvent(NULL, type, pos, button);
    if (!ev) return;
    if (type != kCGEventMouseMoved) {
        CGEventSetIntegerValueField(ev, kCGMouseEventClickState, g_click_count);
    }
    if (g_mod_flags) CGEventSetFlags(ev, g_mod_flags);
    CGEventPost(kCGHIDEventTap, ev);
    CFRelease(ev);
}

/* Safe HiDPI + Non-HiDPI logical display bounds resolver:
 * CoreGraphics events & CGWarpMouseCursorPosition operate in logical points.
 * Uses live CGDisplayBounds whenever its orientation matches our virtual display
 * (automatically exact for 1x non-HiDPI, 1.25x, 1.5x, and 2x HiDPI!), and falls
 * back to tracked logical points (g_vdisp_logical_w/h) right after live rotation
 * if CoreGraphics's bounds cache hasn't flipped orientation yet. */
static CGRect ard_mac_effective_bounds(uint32_t display_id) {
    uint32_t target = (g_virtual_display_id != 0) ? g_virtual_display_id : display_id;
    CGRect bounds = CGDisplayBounds(target);
    if (g_virtual_display_id != 0 && target == g_virtual_display_id &&
        g_vdisp_logical_w > 0 && g_vdisp_logical_h > 0) {
        int want_portrait = (g_vdisp_logical_h > g_vdisp_logical_w);
        int cg_portrait = (bounds.size.height > bounds.size.width);
        if (bounds.size.width < 100.0 || bounds.size.height < 100.0 || want_portrait != cg_portrait) {
            bounds.size.width = (double)g_vdisp_logical_w;
            bounds.size.height = (double)g_vdisp_logical_h;
        }
    }
    return bounds;
}

void ard_mac_pointer_abs(uint32_t display_id, float x_norm, float y_norm) {
    CGRect bounds = ard_mac_effective_bounds(display_id);
    double bw = bounds.size.width;
    double bh = bounds.size.height;
    if (x_norm < 0.0f) x_norm = 0.0f;
    if (x_norm > 1.0f) x_norm = 1.0f;
    if (y_norm < 0.0f) y_norm = 0.0f;
    if (y_norm > 1.0f) y_norm = 1.0f;

    double px = bounds.origin.x + (double)x_norm * bw;
    double py = bounds.origin.y + (double)y_norm * bh;
    if (px > bounds.origin.x + bw - 1.0) px = bounds.origin.x + bw - 1.0;
    if (py > bounds.origin.y + bh - 1.0) py = bounds.origin.y + bh - 1.0;
    CGPoint pt = CGPointMake(px, py);
    g_last_pos = pt;

    /* Warp cursor synchronously so immediate click events land on the exact tapped point */
    CGWarpMouseCursorPosition(pt);
    CGAssociateMouseAndMouseCursorPosition(true);

    CGEventType ev_type = g_left_down ? kCGEventLeftMouseDragged
                        : (g_right_down ? kCGEventRightMouseDragged : kCGEventMouseMoved);
    CGMouseButton btn = g_left_down ? kCGMouseButtonLeft : kCGMouseButtonRight;
    ard_mac_post_mouse(ev_type, pt, btn);
}

void ard_mac_pointer_rel(uint32_t display_id, float dx, float dy) {
    CGRect bounds = ard_mac_effective_bounds(display_id);
    CGPoint pt = CGPointMake(g_last_pos.x + dx, g_last_pos.y + dy);
    if (pt.x < bounds.origin.x) pt.x = bounds.origin.x;
    if (pt.x > bounds.origin.x + bounds.size.width - 1) pt.x = bounds.origin.x + bounds.size.width - 1;
    if (pt.y < bounds.origin.y) pt.y = bounds.origin.y;
    if (pt.y > bounds.origin.y + bounds.size.height - 1) pt.y = bounds.origin.y + bounds.size.height - 1;
    g_last_pos = pt;

    CGEventType ev_type = g_left_down ? kCGEventLeftMouseDragged
                        : (g_right_down ? kCGEventRightMouseDragged : kCGEventMouseMoved);
    CGMouseButton btn = g_left_down ? kCGMouseButtonLeft : kCGMouseButtonRight;
    ard_mac_post_mouse(ev_type, pt, btn);
}

void ard_mac_pointer_btn(uint32_t display_id, uint32_t linux_btn, int pressed, int drag_start) {
    (void)display_id;
    CGEventType ev_type;
    CGMouseButton btn;
    if (linux_btn == 272) { /* BTN_LEFT */
        g_left_down = pressed ? 1 : 0;
        btn = kCGMouseButtonLeft;
        ev_type = pressed ? kCGEventLeftMouseDown : kCGEventLeftMouseUp;
    } else if (linux_btn == 273) { /* BTN_RIGHT */
        g_right_down = pressed ? 1 : 0;
        btn = kCGMouseButtonRight;
        ev_type = pressed ? kCGEventRightMouseDown : kCGEventRightMouseUp;
    } else { /* BTN_MIDDLE */
        btn = kCGMouseButtonCenter;
        ev_type = pressed ? kCGEventOtherMouseDown : kCGEventOtherMouseUp;
    }
    if (pressed) {
        if (drag_start) {
            /* A drag after a tap selects by character / moves a window, not by word. */
            g_click_count = 1;
            g_click_time = 0;
        } else {
            ard_mac_next_click_count(linux_btn, g_last_pos);
        }
    }
    ard_mac_post_mouse(ev_type, g_last_pos, btn);
}

void ard_mac_pointer_scroll(float dx, float dy) {
    /* Carry the fraction over so slow scrolling is not rounded away to nothing. */
    static float rest_x = 0.0f, rest_y = 0.0f;
    rest_x += -dx * 2.0f;
    rest_y += -dy * 2.0f;
    int32_t vy = (int32_t)rest_y;
    int32_t vx = (int32_t)rest_x;
    rest_y -= (float)vy;
    rest_x -= (float)vx;
    if (vx == 0 && vy == 0) return;
    CGEventRef ev = CGEventCreateScrollWheelEvent(NULL, kCGScrollEventUnitPixel, 2, vy, vx);
    if (ev) {
        if (g_mod_flags) CGEventSetFlags(ev, g_mod_flags);
        CGEventPost(kCGHIDEventTap, ev);
        CFRelease(ev);
    }
}

/* Translate Linux evdev keycode to macOS virtual CGKeyCode */
static int evdev_to_macos_keycode(uint32_t k) {
    switch (k) {
        case 1: return 0x35;   /* ESC */
        case 2: return 0x12;   /* 1 */
        case 3: return 0x13;   /* 2 */
        case 4: return 0x14;   /* 3 */
        case 5: return 0x15;   /* 4 */
        case 6: return 0x17;   /* 5 */
        case 7: return 0x16;   /* 6 */
        case 8: return 0x1A;   /* 7 */
        case 9: return 0x1C;   /* 8 */
        case 10: return 0x19;  /* 9 */
        case 11: return 0x1D;  /* 0 */
        case 12: return 0x1B;  /* MINUS */
        case 13: return 0x18;  /* EQUAL */
        case 14: return 0x33;  /* BACKSPACE */
        case 15: return 0x30;  /* TAB */
        case 16: return 0x0C;  /* Q */
        case 17: return 0x0D;  /* W */
        case 18: return 0x0E;  /* E */
        case 19: return 0x0F;  /* R */
        case 20: return 0x11;  /* T */
        case 21: return 0x10;  /* Y */
        case 22: return 0x20;  /* U */
        case 23: return 0x22;  /* I */
        case 24: return 0x1F;  /* O */
        case 25: return 0x23;  /* P */
        case 26: return 0x21;  /* LEFTBRACE */
        case 27: return 0x1E;  /* RIGHTBRACE */
        case 28: return 0x24;  /* ENTER */
        case 29: return 0x3B;  /* LEFTCTRL */
        case 30: return 0x00;  /* A */
        case 31: return 0x01;  /* S */
        case 32: return 0x02;  /* D */
        case 33: return 0x03;  /* F */
        case 34: return 0x05;  /* G */
        case 35: return 0x04;  /* H */
        case 36: return 0x26;  /* J */
        case 37: return 0x28;  /* K */
        case 38: return 0x25;  /* L */
        case 39: return 0x29;  /* SEMICOLON */
        case 40: return 0x27;  /* APOSTROPHE */
        case 41: return 0x32;  /* GRAVE */
        case 42: return 0x38;  /* LEFTSHIFT */
        case 43: return 0x2A;  /* BACKSLASH */
        case 44: return 0x06;  /* Z */
        case 45: return 0x07;  /* X */
        case 46: return 0x08;  /* C */
        case 47: return 0x09;  /* V */
        case 48: return 0x0B;  /* B */
        case 49: return 0x2D;  /* N */
        case 50: return 0x2E;  /* M */
        case 51: return 0x2B;  /* COMMA */
        case 52: return 0x2F;  /* DOT */
        case 53: return 0x2C;  /* SLASH */
        case 54: return 0x3C;  /* RIGHTSHIFT */
        case 56: return 0x3A;  /* LEFTALT / Option */
        case 57: return 0x31;  /* SPACE */
        case 58: return 0x39;  /* CAPSLOCK */
        case 59: return 0x7A;  /* F1 */
        case 60: return 0x78;  /* F2 */
        case 61: return 0x63;  /* F3 */
        case 62: return 0x76;  /* F4 */
        case 63: return 0x60;  /* F5 */
        case 64: return 0x61;  /* F6 */
        case 65: return 0x62;  /* F7 */
        case 66: return 0x64;  /* F8 */
        case 67: return 0x65;  /* F9 */
        case 68: return 0x6D;  /* F10 */
        case 87: return 0x67;  /* F11 */
        case 88: return 0x6F;  /* F12 */
        case 97: return 0x3E;  /* RIGHTCTRL */
        case 100: return 0x3D; /* RIGHTALT */
        case 102: return 0x73; /* HOME */
        case 103: return 0x7E; /* UP */
        case 104: return 0x74; /* PAGEUP */
        case 105: return 0x7B; /* LEFT */
        case 106: return 0x7C; /* RIGHT */
        case 107: return 0x77; /* END */
        case 108: return 0x7D; /* DOWN */
        case 109: return 0x79; /* PAGEDOWN */
        case 111: return 0x75; /* FORWARD DELETE */
        case 125: return 0x37; /* LEFTMETA / Command */
        case 126: return 0x36; /* RIGHTMETA / Command */
        default: return -1;
    }
}

void ard_mac_key_event(uint32_t evdev_keycode, int pressed) {
    int vk = evdev_to_macos_keycode(evdev_keycode);
    if (vk < 0) return;

    /* Update sticky modifier flags */
    CGEventFlags mod = 0;
    if (evdev_keycode == 42 || evdev_keycode == 54) mod = kCGEventFlagMaskShift;
    else if (evdev_keycode == 29 || evdev_keycode == 97) mod = kCGEventFlagMaskControl;
    else if (evdev_keycode == 56 || evdev_keycode == 100) mod = kCGEventFlagMaskAlternate;
    else if (evdev_keycode == 125 || evdev_keycode == 126) mod = kCGEventFlagMaskCommand;

    if (mod != 0) {
        if (pressed) g_mod_flags |= mod;
        else g_mod_flags &= ~mod;
    }

    CGEventRef ev = CGEventCreateKeyboardEvent(NULL, (CGKeyCode)vk, pressed != 0);
    if (ev) {
        CGEventFlags flags = g_mod_flags;
        /* Real arrow keys carry these flags; system shortcuts such as Ctrl+arrow look for them. */
        if (evdev_keycode >= 103 && evdev_keycode <= 108 && evdev_keycode != 104 && evdev_keycode != 107) {
            flags |= kCGEventFlagMaskSecondaryFn | kCGEventFlagMaskNumericPad;
        }
        CGEventSetFlags(ev, flags);
        CGEventPost(kCGHIDEventTap, ev);
        CFRelease(ev);
    }
}


/* ===================== SCREENCAPTUREKIT SYSTEM AUDIO CAPTURE (macOS 13+) ===================== */

static AudioDeviceID g_muted_audio_dev = kAudioObjectUnknown;
static UInt32 g_prev_audio_mute = 0;
static int g_audio_mute_active = 0;
static int g_audio_mute_atexit = 0;

static AudioDeviceID ard_mac_default_output_device(void) {
    AudioDeviceID dev = kAudioObjectUnknown;
    UInt32 size = sizeof(dev);
    AudioObjectPropertyAddress addr = {
        kAudioHardwarePropertyDefaultOutputDevice,
        kAudioObjectPropertyScopeGlobal,
        kAudioObjectPropertyElementMain
    };
    if (AudioObjectGetPropertyData(kAudioObjectSystemObject, &addr, 0, NULL, &size, &dev) == noErr) {
        return dev;
    }
    return kAudioObjectUnknown;
}

static void ard_mac_set_host_audio_mute(int mute) {
    AudioDeviceID dev = ard_mac_default_output_device();
    if (dev == kAudioObjectUnknown) return;

    AudioObjectPropertyAddress muteAddr = {
        kAudioDevicePropertyMute,
        kAudioObjectPropertyScopeOutput,
        kAudioObjectPropertyElementMain
    };
    if (!AudioObjectHasProperty(dev, &muteAddr)) return;

    if (mute) {
        if (!g_audio_mute_active) {
            UInt32 prev = 0;
            UInt32 sz = sizeof(prev);
            AudioObjectGetPropertyData(dev, &muteAddr, 0, NULL, &sz, &prev);
            g_muted_audio_dev = dev;
            g_prev_audio_mute = prev;
            g_audio_mute_active = 1;
            if (!g_audio_mute_atexit) {
                atexit(ard_mac_restore_audio_mute);
                g_audio_mute_atexit = 1;
            }
        }
        UInt32 val = 1;
        AudioObjectSetPropertyData(dev, &muteAddr, 0, NULL, sizeof(val), &val);
        NSLog(@"[ard-mac] Muted Mac default output device while streaming audio to tablet");
    }
}

void ard_mac_restore_audio_mute(void) {
    if (!g_audio_mute_active || g_muted_audio_dev == kAudioObjectUnknown) return;
    AudioObjectPropertyAddress muteAddr = {
        kAudioDevicePropertyMute,
        kAudioObjectPropertyScopeOutput,
        kAudioObjectPropertyElementMain
    };
    if (AudioObjectHasProperty(g_muted_audio_dev, &muteAddr)) {
        UInt32 val = g_prev_audio_mute;
        AudioObjectSetPropertyData(g_muted_audio_dev, &muteAddr, 0, NULL, sizeof(val), &val);
        NSLog(@"[ard-mac] Restored Mac default output mute state (%u)", (unsigned)val);
    }
    g_audio_mute_active = 0;
    g_muted_audio_dev = kAudioObjectUnknown;
}

#define ARD_MAC_AUDIO_FRAME_SAMPLES 480 /* 10ms @ 48kHz */
#define ARD_MAC_AUDIO_CHANNELS 2

/* Runtime-loaded macOS 14.2+ CoreAudio Process Tap (same native API Sunshine uses).
 * Avoids @available / ___isPlatformVersionAtLeast link issues when targeting macOS 13.0. */
typedef OSStatus (*ArdAudioCreateTapFn)(id description, AudioObjectID *outTapID);
typedef OSStatus (*ArdAudioDestroyTapFn)(AudioObjectID tapID);

@interface ArdCATapDescriptionProxy : NSObject
- (instancetype)initStereoGlobalTapButExcludeProcesses:(NSArray<NSNumber *> *)processes;
@property (atomic, copy) NSString *name;
@property (atomic, readwrite, getter=isPrivate, setter=setPrivate:) BOOL privateTap;
@property (atomic, readwrite) NSInteger muteBehavior;
@end

@class ArdScAudioDelegate;

typedef struct ArdMacAudio {
    /* Primary (macOS 14.2+): Native CoreAudio Process Tap + Private Aggregate Device */
    int using_tap;
    AudioObjectID tap_id;
    AudioObjectID agg_dev;
    AudioDeviceIOProcID io_proc_id;
    AudioStreamBasicDescription tap_asbd;
    int target_sample_rate;
    double resample_pos;
    float prev_l;
    float prev_r;
    int has_prev;
    _Atomic uint64_t tap_callbacks;
    _Atomic int logged_audio_flow;

    /* Fallback (macOS 13.x): ScreenCaptureKit audio */
    SCStream *sc_stream;
    ArdScAudioDelegate *delegate;
    dispatch_queue_t audio_queue;

    ArdMacAudioCallback callback;
    void *user_data;
    _Atomic int stopping;
    int muted_host;

    int16_t accum[ARD_MAC_AUDIO_FRAME_SAMPLES * ARD_MAC_AUDIO_CHANNELS];
    int accum_frames;
} ArdMacAudio;

static inline int16_t float_to_s16(float x) {
    if (x > 1.0f) x = 1.0f;
    if (x < -1.0f) x = -1.0f;
    return (int16_t)(x * 32767.0f);
}

static void ard_mac_audio_push_frame(ArdMacAudio *a, int16_t l, int16_t r, uint64_t pts_us) {
    int idx = a->accum_frames * 2;
    a->accum[idx] = l;
    a->accum[idx + 1] = r;
    a->accum_frames++;
    if (a->accum_frames >= ARD_MAC_AUDIO_FRAME_SAMPLES) {
        if (a->callback && !atomic_load(&a->stopping)) {
            a->callback(
                a->user_data,
                (const uint8_t *)a->accum,
                ARD_MAC_AUDIO_FRAME_SAMPLES * ARD_MAC_AUDIO_CHANNELS * (int)sizeof(int16_t),
                pts_us
            );
        }
        a->accum_frames = 0;
    }
}

static void ard_mac_audio_push_resampled(ArdMacAudio *a, float l, float r, double src_rate, uint64_t pts_us) {
    double dst_rate = (a->target_sample_rate > 0) ? (double)a->target_sample_rate : 48000.0;
    if (src_rate <= 1000.0 || fabs(src_rate - dst_rate) < 1.0) {
        ard_mac_audio_push_frame(a, float_to_s16(l), float_to_s16(r), pts_us);
        return;
    }
    if (!a->has_prev) {
        a->prev_l = l;
        a->prev_r = r;
        a->has_prev = 1;
        a->resample_pos = 0.0;
        return;
    }
    double step = src_rate / dst_rate;
    while (a->resample_pos < 1.0) {
        float frac = (float)a->resample_pos;
        float ol = a->prev_l + (l - a->prev_l) * frac;
        float or_ = a->prev_r + (r - a->prev_r) * frac;
        ard_mac_audio_push_frame(a, float_to_s16(ol), float_to_s16(or_), pts_us);
        a->resample_pos += step;
    }
    a->resample_pos -= 1.0;
    a->prev_l = l;
    a->prev_r = r;
}

static OSStatus ard_mac_tap_ioproc(
    AudioObjectID inDevice,
    const AudioTimeStamp *inNow,
    const AudioBufferList *inInputData,
    const AudioTimeStamp *inInputTime,
    AudioBufferList *outOutputData,
    const AudioTimeStamp *inOutputTime,
    void *inClientData
) {
    (void)inDevice;
    (void)inNow;
    (void)outOutputData;
    (void)inOutputTime;

    ArdMacAudio *a = (ArdMacAudio *)inClientData;
    if (!a || atomic_load(&a->stopping) || !inInputData || inInputData->mNumberBuffers == 0) {
        return noErr;
    }

    uint64_t pts_us = (inInputTime && (inInputTime->mFlags & kAudioTimeStampHostTimeValid))
        ? (inInputTime->mHostTime / 1000ULL)
        : 0ULL;

    const AudioStreamBasicDescription *asbd = &a->tap_asbd;
    double src_rate = asbd->mSampleRate > 0.0 ? asbd->mSampleRate : 48000.0;
    int is_float = (asbd->mFormatFlags & kAudioFormatFlagIsFloat) != 0;
    int is_non_interleaved = (asbd->mFormatFlags & kAudioFormatFlagIsNonInterleaved) != 0;
    float peak = 0.0f;

    if (is_float && is_non_interleaved && inInputData->mNumberBuffers >= 1) {
        const float *left = (const float *)inInputData->mBuffers[0].mData;
        const float *right = (inInputData->mNumberBuffers >= 2 && inInputData->mBuffers[1].mData)
            ? (const float *)inInputData->mBuffers[1].mData
            : left;
        int frames = (int)(inInputData->mBuffers[0].mDataByteSize / sizeof(float));
        if (left) {
            for (int i = 0; i < frames; i++) {
                float fl = left[i];
                float fr = right[i];
                float mag = fabsf(fl) > fabsf(fr) ? fabsf(fl) : fabsf(fr);
                if (mag > peak) peak = mag;
                ard_mac_audio_push_resampled(a, fl, fr, src_rate, pts_us);
            }
        }
    } else if (is_float && !is_non_interleaved && inInputData->mBuffers[0].mData) {
        const float *src = (const float *)inInputData->mBuffers[0].mData;
        UInt32 ch = inInputData->mBuffers[0].mNumberChannels;
        if (ch == 0) ch = asbd->mChannelsPerFrame > 0 ? asbd->mChannelsPerFrame : 2;
        int frames = (int)(inInputData->mBuffers[0].mDataByteSize / (sizeof(float) * ch));
        for (int i = 0; i < frames; i++) {
            float fl = src[i * ch];
            float fr = (ch >= 2) ? src[i * ch + 1] : fl;
            float mag = fabsf(fl) > fabsf(fr) ? fabsf(fl) : fabsf(fr);
            if (mag > peak) peak = mag;
            ard_mac_audio_push_resampled(a, fl, fr, src_rate, pts_us);
        }
    } else if (!is_float && asbd->mBitsPerChannel == 16 && inInputData->mBuffers[0].mData) {
        const int16_t *src = (const int16_t *)inInputData->mBuffers[0].mData;
        UInt32 ch = inInputData->mBuffers[0].mNumberChannels;
        if (ch == 0) ch = asbd->mChannelsPerFrame > 0 ? asbd->mChannelsPerFrame : 2;
        int frames = (int)(inInputData->mBuffers[0].mDataByteSize / (sizeof(int16_t) * ch));
        for (int i = 0; i < frames; i++) {
            float fl = (float)src[i * ch] / 32767.0f;
            float fr = (ch >= 2) ? ((float)src[i * ch + 1] / 32767.0f) : fl;
            float mag = fabsf(fl) > fabsf(fr) ? fabsf(fl) : fabsf(fr);
            if (mag > peak) peak = mag;
            ard_mac_audio_push_resampled(a, fl, fr, src_rate, pts_us);
        }
    }

    atomic_fetch_add(&a->tap_callbacks, 1);
    if (peak > 0.0005f && atomic_exchange(&a->logged_audio_flow, 1) == 0) {
        NSLog(@"[ard-mac] CoreAudio system audio tap streaming non-silent audio (src=%.0fHz -> %dHz, peak=%.3f)",
              src_rate, a->target_sample_rate, peak);
    }

    return noErr;
}

static NSString *ard_mac_default_output_uid(void) {
    AudioObjectPropertyAddress devAddr = {
        kAudioHardwarePropertyDefaultOutputDevice,
        kAudioObjectPropertyScopeGlobal,
        kAudioObjectPropertyElementMain
    };
    AudioObjectID dev = kAudioObjectUnknown;
    UInt32 sz = sizeof(dev);
    if (AudioObjectGetPropertyData(kAudioObjectSystemObject, &devAddr, 0, NULL, &sz, &dev) != noErr ||
        dev == kAudioObjectUnknown) {
        return nil;
    }
    AudioObjectPropertyAddress uidAddr = {
        kAudioDevicePropertyDeviceUID,
        kAudioObjectPropertyScopeGlobal,
        kAudioObjectPropertyElementMain
    };
    CFStringRef uid = NULL;
    UInt32 uidSz = sizeof(uid);
    if (AudioObjectGetPropertyData(dev, &uidAddr, 0, NULL, &uidSz, &uid) != noErr || !uid) {
        return nil;
    }
    return CFBridgingRelease(uid);
}

static ArdMacAudio *ard_mac_audio_create_tap(
    int sample_rate,
    int mute_host,
    ArdMacAudioCallback cb,
    void *user_data
) {
    NSOperatingSystemVersion v14_2 = { 14, 2, 0 };
    if (![[NSProcessInfo processInfo] isOperatingSystemAtLeastVersion:v14_2]) {
        return NULL;
    }

    ArdAudioCreateTapFn createTap = (ArdAudioCreateTapFn)dlsym(RTLD_DEFAULT, "AudioHardwareCreateProcessTap");
    ArdAudioDestroyTapFn destroyTap = (ArdAudioDestroyTapFn)dlsym(RTLD_DEFAULT, "AudioHardwareDestroyProcessTap");
    Class tapDescCls = NSClassFromString(@"CATapDescription");
    if (!createTap || !destroyTap || !tapDescCls) {
        return NULL;
    }

    ArdCATapDescriptionProxy *tapDesc =
        [(ArdCATapDescriptionProxy *)[tapDescCls alloc] initStereoGlobalTapButExcludeProcesses:@[]];
    if (!tapDesc) {
        return NULL;
    }
    tapDesc.name = @"ARD System Audio Tap";
    tapDesc.privateTap = YES;
    /* CATapMutedWhenTapped (2) mutes Mac speakers cleanly in CoreAudio while tap receives full audio */
    tapDesc.muteBehavior = mute_host ? 2 : 0;

    AudioObjectID tap_id = kAudioObjectUnknown;
    OSStatus st = createTap(tapDesc, &tap_id);
    if (st != noErr || tap_id == kAudioObjectUnknown) {
        NSLog(@"[ard-mac] AudioHardwareCreateProcessTap failed (status=%d); falling back to ScreenCaptureKit", (int)st);
        return NULL;
    }

    /* Read tap UID & stream format */
    AudioObjectPropertyAddress uidAddr = {
        (AudioObjectPropertySelector)'tuid', /* kAudioTapPropertyUID */
        kAudioObjectPropertyScopeGlobal,
        kAudioObjectPropertyElementMain
    };
    CFStringRef tapUIDRef = NULL;
    UInt32 uidSz = sizeof(tapUIDRef);
    st = AudioObjectGetPropertyData(tap_id, &uidAddr, 0, NULL, &uidSz, &tapUIDRef);
    if (st != noErr || !tapUIDRef) {
        NSLog(@"[ard-mac] Failed to read kAudioTapPropertyUID (status=%d)", (int)st);
        destroyTap(tap_id);
        return NULL;
    }
    NSString *tapUID = CFBridgingRelease(tapUIDRef);

    AudioStreamBasicDescription tapASBD;
    memset(&tapASBD, 0, sizeof(tapASBD));
    AudioObjectPropertyAddress fmtAddr = {
        (AudioObjectPropertySelector)'tfmt', /* kAudioTapPropertyFormat */
        kAudioObjectPropertyScopeGlobal,
        kAudioObjectPropertyElementMain
    };
    UInt32 fmtSz = sizeof(tapASBD);
    AudioObjectGetPropertyData(tap_id, &fmtAddr, 0, NULL, &fmtSz, &tapASBD);

    NSString *outUID = ard_mac_default_output_uid();
    NSString *aggUID = [NSString stringWithFormat:@"com.ard.host.audiotap.%@", [[NSUUID UUID] UUIDString]];
    /* Bind default output device as clock subdevice so AudioDeviceStart starts immediately;
     * we read kAudioDevicePropertyNominalSampleRate below and resample (e.g. 44.1kHz -> 48kHz). */
    NSMutableDictionary *aggDesc = [NSMutableDictionary dictionaryWithDictionary:@{
        @kAudioAggregateDeviceNameKey: @"ARD System Audio Tap",
        @kAudioAggregateDeviceUIDKey: aggUID,
        @kAudioAggregateDeviceIsPrivateKey: @YES,
        @kAudioAggregateDeviceIsStackedKey: @NO,
        @kAudioAggregateDeviceTapAutoStartKey: @YES,
        @kAudioAggregateDeviceTapListKey: @[
            @{
                @kAudioSubTapUIDKey: tapUID,
                @kAudioSubTapDriftCompensationKey: @YES
            }
        ]
    }];
    if (outUID.length > 0) {
        aggDesc[@kAudioAggregateDeviceMainSubDeviceKey] = outUID;
        aggDesc[@kAudioAggregateDeviceClockDeviceKey] = outUID;
        aggDesc[@kAudioAggregateDeviceSubDeviceListKey] = @[
            @{ @kAudioSubDeviceUIDKey: outUID }
        ];
    }

    AudioObjectID agg_dev = kAudioObjectUnknown;
    st = AudioHardwareCreateAggregateDevice((__bridge CFDictionaryRef)aggDesc, &agg_dev);
    if (st != noErr || agg_dev == kAudioObjectUnknown) {
        NSLog(@"[ard-mac] AudioHardwareCreateAggregateDevice failed (status=%d)", (int)st);
        destroyTap(tap_id);
        return NULL;
    }

    /* Read actual input stream ASBD and true nominal sample rate of the aggregate device */
    AudioStreamBasicDescription devASBD;
    memset(&devASBD, 0, sizeof(devASBD));
    AudioObjectPropertyAddress inFmtAddr = {
        kAudioDevicePropertyStreamFormat,
        kAudioObjectPropertyScopeInput,
        kAudioObjectPropertyElementMain
    };
    UInt32 devFmtSz = sizeof(devASBD);
    if (AudioObjectGetPropertyData(agg_dev, &inFmtAddr, 0, NULL, &devFmtSz, &devASBD) == noErr &&
        devASBD.mSampleRate > 0.0) {
        tapASBD = devASBD;
    }
    Float64 nominalSR = 0.0;
    UInt32 srSz = sizeof(nominalSR);
    AudioObjectPropertyAddress srAddr = {
        kAudioDevicePropertyNominalSampleRate,
        kAudioObjectPropertyScopeGlobal,
        kAudioObjectPropertyElementMain
    };
    if (AudioObjectGetPropertyData(agg_dev, &srAddr, 0, NULL, &srSz, &nominalSR) == noErr &&
        nominalSR > 1000.0) {
        tapASBD.mSampleRate = nominalSR;
    }

    ArdMacAudio *a = (ArdMacAudio *)calloc(1, sizeof(ArdMacAudio));
    if (!a) {
        AudioHardwareDestroyAggregateDevice(agg_dev);
        destroyTap(tap_id);
        return NULL;
    }
    a->using_tap = 1;
    a->tap_id = tap_id;
    a->agg_dev = agg_dev;
    a->tap_asbd = tapASBD;
    a->target_sample_rate = sample_rate > 0 ? sample_rate : 48000;
    a->callback = cb;
    a->user_data = user_data;
    atomic_store(&a->stopping, 0);
    atomic_store(&a->tap_callbacks, 0);
    atomic_store(&a->logged_audio_flow, 0);

    st = AudioDeviceCreateIOProcID(agg_dev, ard_mac_tap_ioproc, a, &a->io_proc_id);
    if (st != noErr || !a->io_proc_id) {
        NSLog(@"[ard-mac] AudioDeviceCreateIOProcID failed (status=%d)", (int)st);
        AudioHardwareDestroyAggregateDevice(agg_dev);
        destroyTap(tap_id);
        free(a);
        return NULL;
    }

    st = AudioDeviceStart(agg_dev, a->io_proc_id);
    if (st != noErr) {
        NSLog(@"[ard-mac] AudioDeviceStart failed (status=%d)", (int)st);
        AudioDeviceDestroyIOProcID(agg_dev, a->io_proc_id);
        AudioHardwareDestroyAggregateDevice(agg_dev);
        destroyTap(tap_id);
        free(a);
        return NULL;
    }

    NSLog(@"[ard-mac] CoreAudio system audio tap active (src=%.0fHz %uch fmt=0x%x -> %dHz 2ch PCM16, mute_host=%d)",
          tapASBD.mSampleRate, (unsigned)tapASBD.mChannelsPerFrame, (unsigned)tapASBD.mFormatFlags,
          a->target_sample_rate, mute_host);
    return a;
}

@interface ArdScAudioDelegate : NSObject <SCStreamOutput, SCStreamDelegate>
@property (nonatomic, assign) ArdMacAudio *owner;
@end

@implementation ArdScAudioDelegate

- (void)stream:(SCStream *)stream
didOutputSampleBuffer:(CMSampleBufferRef)sampleBuffer
        ofType:(SCStreamOutputType)type {
    if (type != SCStreamOutputTypeAudio || !self.owner) return;
    ArdMacAudio *a = self.owner;
    if (atomic_load(&a->stopping) || !sampleBuffer || !CMSampleBufferDataIsReady(sampleBuffer)) return;

    CMFormatDescriptionRef fmt = CMSampleBufferGetFormatDescription(sampleBuffer);
    if (!fmt) return;
    const AudioStreamBasicDescription *asbd = CMAudioFormatDescriptionGetStreamBasicDescription(fmt);
    if (!asbd || asbd->mFormatID != kAudioFormatLinearPCM) return;

    CMTime pts = CMSampleBufferGetPresentationTimeStamp(sampleBuffer);
    uint64_t pts_us = CMTIME_IS_VALID(pts) ? (uint64_t)(CMTimeGetSeconds(pts) * 1000000.0) : 0;

    char ablStorage[sizeof(AudioBufferList) + 4 * sizeof(AudioBuffer)];
    AudioBufferList *abl = (AudioBufferList *)ablStorage;
    CMBlockBufferRef blockBuf = NULL;
    OSStatus st = CMSampleBufferGetAudioBufferListWithRetainedBlockBuffer(
        sampleBuffer,
        NULL,
        abl,
        sizeof(ablStorage),
        kCFAllocatorDefault,
        kCFAllocatorDefault,
        kCMSampleBufferFlag_AudioBufferList_Assure16ByteAlignment,
        &blockBuf
    );
    if (st != noErr) {
        if (blockBuf) CFRelease(blockBuf);
        return;
    }

    int is_float = (asbd->mFormatFlags & kAudioFormatFlagIsFloat) != 0;
    int is_non_interleaved = (asbd->mFormatFlags & kAudioFormatFlagIsNonInterleaved) != 0;

    if (is_float && is_non_interleaved && abl->mNumberBuffers >= 1) {
        const float *left = (const float *)abl->mBuffers[0].mData;
        const float *right = (abl->mNumberBuffers >= 2 && abl->mBuffers[1].mData)
            ? (const float *)abl->mBuffers[1].mData
            : left;
        int frames = (int)(abl->mBuffers[0].mDataByteSize / sizeof(float));
        if (left) {
            for (int i = 0; i < frames; i++) {
                ard_mac_audio_push_frame(a, float_to_s16(left[i]), float_to_s16(right[i]), pts_us);
            }
        }
    } else if (is_float && !is_non_interleaved && abl->mNumberBuffers >= 1 && abl->mBuffers[0].mData) {
        const float *src = (const float *)abl->mBuffers[0].mData;
        UInt32 ch = asbd->mChannelsPerFrame > 0 ? asbd->mChannelsPerFrame : 2;
        int frames = (int)(abl->mBuffers[0].mDataByteSize / (sizeof(float) * ch));
        for (int i = 0; i < frames; i++) {
            float l = src[i * ch];
            float r = (ch >= 2) ? src[i * ch + 1] : l;
            ard_mac_audio_push_frame(a, float_to_s16(l), float_to_s16(r), pts_us);
        }
    } else if (!is_float && asbd->mBitsPerChannel == 16 && abl->mNumberBuffers >= 1 && abl->mBuffers[0].mData) {
        const int16_t *src = (const int16_t *)abl->mBuffers[0].mData;
        UInt32 ch = asbd->mChannelsPerFrame > 0 ? asbd->mChannelsPerFrame : 2;
        int frames = (int)(abl->mBuffers[0].mDataByteSize / (sizeof(int16_t) * ch));
        for (int i = 0; i < frames; i++) {
            int16_t l = src[i * ch];
            int16_t r = (ch >= 2) ? src[i * ch + 1] : l;
            ard_mac_audio_push_frame(a, l, r, pts_us);
        }
    }

    if (blockBuf) CFRelease(blockBuf);
}

- (void)stream:(SCStream *)stream didStopWithError:(NSError *)error {
    if (error) {
        NSLog(@"[ard-mac] Audio SCStream stopped with error: %@", error);
    }
}

@end

ArdMacAudio *ard_mac_audio_create(
    int sample_rate,
    int channels,
    int mute_host,
    ArdMacAudioCallback cb,
    void *user_data
) {
    @autoreleasepool {
        /* 1. Prefer macOS 14.2+ CoreAudio System Audio Tap (same native API Sunshine uses).
         * Captures full system audio with native CATapMutedWhenTapped support & zero virtual driver. */
        ArdMacAudio *tapAudio = ard_mac_audio_create_tap(sample_rate, mute_host, cb, user_data);
        if (tapAudio) {
            return tapAudio;
        }

        /* 2. Fallback for macOS 13.x: ScreenCaptureKit audio */
        NSOperatingSystemVersion v13 = { 13, 0, 0 };
        if (![[NSProcessInfo processInfo] isOperatingSystemAtLeastVersion:v13]) {
            NSLog(@"[ard-mac] ScreenCaptureKit audio requires macOS 13.0+; skipping audio stream.");
            return NULL;
        }

        __block SCDisplay *targetDisplay = nil;
        __block NSError *contentErr = nil;
        dispatch_semaphore_t sem = dispatch_semaphore_create(0);

        [SCShareableContent getShareableContentWithCompletionHandler:^(SCShareableContent *content, NSError *error) {
            if (error) {
                contentErr = error;
            } else {
                for (SCDisplay *d in content.displays) {
                    if (g_virtual_display_id != 0 && d.displayID == g_virtual_display_id) {
                        targetDisplay = d;
                        break;
                    }
                }
                if (!targetDisplay && content.displays.count > 0) {
                    targetDisplay = content.displays.firstObject;
                }
            }
            dispatch_semaphore_signal(sem);
        }];
        dispatch_semaphore_wait(sem, dispatch_time(DISPATCH_TIME_NOW, 5LL * NSEC_PER_SEC));

        if (!targetDisplay) {
            NSLog(@"[ard-mac] Audio capture could not access SCDisplay (err=%@)", contentErr);
            return NULL;
        }

        ArdMacAudio *a = (ArdMacAudio *)calloc(1, sizeof(ArdMacAudio));
        if (!a) return NULL;
        a->callback = cb;
        a->user_data = user_data;
        atomic_store(&a->stopping, 0);

        SCContentFilter *filter = [[SCContentFilter alloc] initWithDisplay:targetDisplay excludingWindows:@[]];
        SCStreamConfiguration *cfg = [[SCStreamConfiguration alloc] init];
        /* Minimal video footprint; only audio output handler is attached */
        cfg.width = 64;
        cfg.height = 64;
        cfg.minimumFrameInterval = CMTimeMake(1, 1);
        cfg.capturesAudio = YES;
        cfg.excludesCurrentProcessAudio = YES;
        cfg.sampleRate = sample_rate > 0 ? sample_rate : 48000;
        cfg.channelCount = channels > 0 ? channels : 2;

        a->delegate = [[ArdScAudioDelegate alloc] init];
        a->delegate.owner = a;
        a->audio_queue = dispatch_queue_create("com.ard.mac.audio", DISPATCH_QUEUE_SERIAL);
        a->sc_stream = [[SCStream alloc] initWithFilter:filter configuration:cfg delegate:a->delegate];

        NSError *addErr = nil;
        if (![a->sc_stream addStreamOutput:a->delegate
                                      type:SCStreamOutputTypeAudio
                        sampleHandlerQueue:a->audio_queue
                                     error:&addErr]) {
            NSLog(@"[ard-mac] addStreamOutput(Audio) failed: %@", addErr);
            free(a);
            return NULL;
        }

        __block NSError *startErr = nil;
        dispatch_semaphore_t startSem = dispatch_semaphore_create(0);
        [a->sc_stream startCaptureWithCompletionHandler:^(NSError *error) {
            startErr = error;
            dispatch_semaphore_signal(startSem);
        }];
        dispatch_semaphore_wait(startSem, dispatch_time(DISPATCH_TIME_NOW, 5LL * NSEC_PER_SEC));

        if (startErr) {
            NSLog(@"[ard-mac] Audio SCStream startCapture failed: %@", startErr);
            free(a);
            return NULL;
        }

        if (mute_host) {
            ard_mac_set_host_audio_mute(1);
            a->muted_host = 1;
        }

        NSLog(@"[ard-mac] ScreenCaptureKit system audio active (48kHz 2ch PCM16, mute_host=%d)", mute_host);
        return a;
    }
}

void ard_mac_audio_destroy(ArdMacAudio *a) {
    if (!a) return;
    @autoreleasepool {
        atomic_store(&a->stopping, 1);
        if (a->using_tap) {
            if (a->agg_dev != kAudioObjectUnknown && a->io_proc_id) {
                AudioDeviceStop(a->agg_dev, a->io_proc_id);
                AudioDeviceDestroyIOProcID(a->agg_dev, a->io_proc_id);
                a->io_proc_id = NULL;
            }
            if (a->agg_dev != kAudioObjectUnknown) {
                AudioHardwareDestroyAggregateDevice(a->agg_dev);
                a->agg_dev = kAudioObjectUnknown;
            }
            if (a->tap_id != kAudioObjectUnknown) {
                ArdAudioDestroyTapFn destroyTap =
                    (ArdAudioDestroyTapFn)dlsym(RTLD_DEFAULT, "AudioHardwareDestroyProcessTap");
                if (destroyTap) destroyTap(a->tap_id);
                a->tap_id = kAudioObjectUnknown;
            }
            free(a);
            return;
        }
        if (a->sc_stream) {
            dispatch_semaphore_t sem = dispatch_semaphore_create(0);
            [a->sc_stream stopCaptureWithCompletionHandler:^(NSError *error) {
                dispatch_semaphore_signal(sem);
            }];
            dispatch_semaphore_wait(sem, dispatch_time(DISPATCH_TIME_NOW, 2LL * NSEC_PER_SEC));
            a->sc_stream = nil;
        }
        if (a->delegate) {
            a->delegate.owner = NULL;
            a->delegate = nil;
        }
        a->audio_queue = nil;
        if (a->muted_host) {
            ard_mac_restore_audio_mute();
        }
        free(a);
    }
}

/* ===================== NATIVE MACOS MENU BAR TRAY (NSStatusItem) ===================== */

@interface ArdMacTrayDelegate : NSObject <NSApplicationDelegate>
@property (nonatomic, strong) NSStatusItem *statusItem;
@property (nonatomic, strong) NSMenuItem *statusMenuItem;
@property (nonatomic, strong) NSMenuItem *pinMenuItem;
@property (nonatomic, strong) NSMenuItem *hostInfoMenuItem;
@property (nonatomic, strong) NSMenuItem *disconnectMenuItem;
@property (nonatomic, copy) NSString *currentPin;
@property (nonatomic, assign) ArdMacVoidCallback onDisconnect;
@property (nonatomic, assign) void *disconnectCtx;
- (void)applyStatus:(NSString *)status pin:(NSString *)pin hostInfo:(NSString *)hostInfo connected:(BOOL)connected;
@end

static ArdMacTrayDelegate *g_tray_delegate = nil;

@implementation ArdMacTrayDelegate

- (void)setupStatusItemWithStatus:(NSString *)status
                              pin:(NSString *)pin
                         hostInfo:(NSString *)hostInfo
                        connected:(BOOL)connected {
    self.statusItem = [[NSStatusBar systemStatusBar] statusItemWithLength:NSVariableStatusItemLength];
    NSStatusBarButton *btn = self.statusItem.button;
    if (btn) {
        NSImage *img = [NSImage imageWithSystemSymbolName:@"display.2" accessibilityDescription:@"ARD Host"];
        if (img) {
            img.template = YES;
            btn.image = img;
            btn.imagePosition = NSImageLeft;
        } else {
            btn.title = @"ARD";
        }
        btn.toolTip = @"ARD Remote Display Host";
    }

    NSMenu *menu = [[NSMenu alloc] initWithTitle:@"ARD Host"];
    menu.autoenablesItems = NO;

    NSMenuItem *titleItem = [[NSMenuItem alloc] initWithTitle:@"ARD Remote Display Host" action:nil keyEquivalent:@""];
    titleItem.enabled = NO;
    [menu addItem:titleItem];

    self.statusMenuItem = [[NSMenuItem alloc] initWithTitle:status action:nil keyEquivalent:@""];
    self.statusMenuItem.enabled = NO;
    [menu addItem:self.statusMenuItem];

    self.pinMenuItem = [[NSMenuItem alloc] initWithTitle:[NSString stringWithFormat:@"Copy Wi-Fi PIN: %@", pin]
                                                  action:@selector(copyPinAction:)
                                           keyEquivalent:@"c"];
    self.pinMenuItem.target = self;
    [menu addItem:self.pinMenuItem];

    self.hostInfoMenuItem = [[NSMenuItem alloc] initWithTitle:hostInfo action:nil keyEquivalent:@""];
    self.hostInfoMenuItem.enabled = NO;
    [menu addItem:self.hostInfoMenuItem];

    NSMenuItem *vdispInfo = [[NSMenuItem alloc] initWithTitle:@"Virtual Display + USB ADB Reverse: Active" action:nil keyEquivalent:@""];
    vdispInfo.enabled = NO;
    [menu addItem:vdispInfo];

    [menu addItem:[NSMenuItem separatorItem]];

    self.disconnectMenuItem = [[NSMenuItem alloc] initWithTitle:@"Disconnect Active Tablet"
                                                         action:@selector(disconnectAction:)
                                                  keyEquivalent:@""];
    self.disconnectMenuItem.target = self;
    self.disconnectMenuItem.enabled = connected;
    [menu addItem:self.disconnectMenuItem];

    NSMenuItem *logItem = [[NSMenuItem alloc] initWithTitle:@"Open Log File"
                                                     action:@selector(openLogAction:)
                                              keyEquivalent:@"l"];
    logItem.target = self;
    [menu addItem:logItem];

    NSMenuItem *permItem = [[NSMenuItem alloc] initWithTitle:@"Screen Recording Permissions…"
                                                      action:@selector(openPermissionsAction:)
                                               keyEquivalent:@""];
    permItem.target = self;
    [menu addItem:permItem];

    NSMenuItem *camExtItem = [[NSMenuItem alloc] initWithTitle:@"Install / Enable Virtual Camera…"
                                                        action:@selector(installCameraExtAction:)
                                                 keyEquivalent:@""];
    camExtItem.target = self;
    [menu addItem:camExtItem];

    NSMenuItem *micExtItem = [[NSMenuItem alloc] initWithTitle:@"Install / Enable Virtual Mic…"
                                                        action:@selector(installMicDriverAction:)
                                                 keyEquivalent:@""];
    micExtItem.target = self;
    [menu addItem:micExtItem];

    [menu addItem:[NSMenuItem separatorItem]];

    NSMenuItem *quitItem = [[NSMenuItem alloc] initWithTitle:@"Quit ARD Host"
                                                      action:@selector(quitAction:)
                                               keyEquivalent:@"q"];
    quitItem.target = self;
    [menu addItem:quitItem];

    self.statusItem.menu = menu;
    [self applyStatus:status pin:pin hostInfo:hostInfo connected:connected];
}

- (void)applyStatus:(NSString *)status pin:(NSString *)pin hostInfo:(NSString *)hostInfo connected:(BOOL)connected {
    self.currentPin = pin;
    self.statusMenuItem.title = status;
    self.pinMenuItem.title = [NSString stringWithFormat:@"Copy Wi-Fi PIN: %@", pin];
    self.hostInfoMenuItem.title = hostInfo;
    self.disconnectMenuItem.enabled = connected;
    NSStatusBarButton *btn = self.statusItem.button;
    if (btn) {
        NSString *sym = connected ? @"display.and.arrow.down" : @"display.2";
        NSImage *img = [NSImage imageWithSystemSymbolName:sym accessibilityDescription:@"ARD Host"];
        if (!img) {
            img = [NSImage imageWithSystemSymbolName:@"display.2" accessibilityDescription:@"ARD Host"];
        }
        if (img) {
            img.template = YES;
            btn.image = img;
        }
        btn.title = connected ? @" ●" : @"";
        btn.toolTip = status;
    }
}

- (void)copyPinAction:(id)sender {
    if (self.currentPin.length > 0) {
        NSPasteboard *pb = [NSPasteboard generalPasteboard];
        [pb clearContents];
        [pb setString:self.currentPin forType:NSPasteboardTypeString];
    }
}

- (void)disconnectAction:(id)sender {
    if (self.onDisconnect) {
        self.onDisconnect(self.disconnectCtx);
    }
}

- (void)openLogAction:(id)sender {
    NSString *path = [NSHomeDirectory() stringByAppendingPathComponent:@"Library/Logs/ard-host.log"];
    if (![[NSFileManager defaultManager] fileExistsAtPath:path]) {
        [@"" writeToFile:path atomically:YES encoding:NSUTF8StringEncoding error:nil];
    }
    [[NSWorkspace sharedWorkspace] openURL:[NSURL fileURLWithPath:path]];
}

- (void)openPermissionsAction:(id)sender {
    NSURL *url = [NSURL URLWithString:@"x-apple.systempreferences:com.apple.preference.security?Privacy_ScreenCapture"];
    if (url) {
        [[NSWorkspace sharedWorkspace] openURL:url];
    }
}

- (void)installCameraExtAction:(id)sender {
    extern void ard_mac_activate_camera_extension(void);
    ard_mac_activate_camera_extension();
}

- (void)installMicDriverAction:(id)sender {
    extern void ard_mac_install_mic_driver(void);
    ard_mac_install_mic_driver();
}

- (void)quitAction:(id)sender {
    ard_mac_restore_audio_mute();
    ard_mac_destroy_virtual_display();
    [NSApp terminate:nil];
    _exit(0);
}

@end

void ard_mac_tray_init_and_run(
    const char *initial_status,
    const char *initial_pin,
    const char *initial_host_info,
    int initially_connected,
    ArdMacVoidCallback on_disconnect,
    void *disconnect_ctx
) {
    @autoreleasepool {
        NSApplication *app = [NSApplication sharedApplication];
        [app setActivationPolicy:NSApplicationActivationPolicyAccessory];

        ArdMacTrayDelegate *del = [[ArdMacTrayDelegate alloc] init];
        del.onDisconnect = on_disconnect;
        del.disconnectCtx = disconnect_ctx;
        g_tray_delegate = del;
        [app setDelegate:del];

        NSString *sStatus = initial_status ? [NSString stringWithUTF8String:initial_status] : @"Listening…";
        NSString *sPin = initial_pin ? [NSString stringWithUTF8String:initial_pin] : @"----";
        NSString *sInfo = initial_host_info ? [NSString stringWithUTF8String:initial_host_info] : @"ARD Host";
        [del setupStatusItemWithStatus:sStatus pin:sPin hostInfo:sInfo connected:(initially_connected != 0)];

        [app finishLaunching];
        [app run];
    }
}

void ard_mac_tray_update(
    const char *status_line,
    const char *pin,
    const char *host_info,
    int is_connected
) {
    @autoreleasepool {
        NSString *sStatus = status_line ? [NSString stringWithUTF8String:status_line] : @"Listening…";
        NSString *sPin = pin ? [NSString stringWithUTF8String:pin] : @"----";
        NSString *sInfo = host_info ? [NSString stringWithUTF8String:host_info] : @"ARD Host";
        BOOL conn = (is_connected != 0);
        dispatch_async(dispatch_get_main_queue(), ^{
            if (g_tray_delegate) {
                [g_tray_delegate applyStatus:sStatus pin:sPin hostInfo:sInfo connected:conn];
            }
        });
    }
}


/* ===================== NATIVE MACOS VIRTUAL CAMERA (CMIOExtension Sink Feeder) ===================== */

static NSString *const kArdCamDeviceUID = @"41524400-CA3E-4A01-8001-000000000001";

@interface ArdCamExtActivator : NSObject <OSSystemExtensionRequestDelegate>
@end

static ArdCamExtActivator *g_cam_ext_activator = nil;

@implementation ArdCamExtActivator

- (OSSystemExtensionReplacementAction)request:(OSSystemExtensionRequest *)request
                  actionForReplacingExtension:(OSSystemExtensionProperties *)existing
                                withExtension:(OSSystemExtensionProperties *)ext {
    return OSSystemExtensionReplacementActionReplace;
}

- (void)requestNeedsUserApproval:(OSSystemExtensionRequest *)request {
    NSLog(@"[ard-mac] Camera Extension requires user approval in System Settings -> Privacy & Security.");
    dispatch_async(dispatch_get_main_queue(), ^{
        NSURL *url = [NSURL URLWithString:@"x-apple.systempreferences:com.apple.preference.security"];
        if (url) [[NSWorkspace sharedWorkspace] openURL:url];
    });
}

- (void)request:(OSSystemExtensionRequest *)request didFinishWithResult:(OSSystemExtensionRequestResult)result {
    NSLog(@"[ard-mac] ARD Virtual Camera Extension activated cleanly (result=%ld).", (long)result);
}

- (void)request:(OSSystemExtensionRequest *)request didFailWithError:(NSError *)error {
    NSLog(@"[ard-mac] Camera Extension activation failed: %@", error);
    NSLog(@"[ard-mac] Tip (Hackintosh/SIP-off): run '/Applications/ARD Host.app/Contents/Resources/enable-macos-camera.sh' once in Terminal.");
}

@end

void ard_mac_activate_camera_extension(void) {
    @autoreleasepool {
        if (!g_cam_ext_activator) {
            g_cam_ext_activator = [[ArdCamExtActivator alloc] init];
        }
        OSSystemExtensionRequest *req =
            [OSSystemExtensionRequest activationRequestForExtension:@"com.ard.host.camera"
                                                              queue:dispatch_get_main_queue()];
        req.delegate = g_cam_ext_activator;
        [[OSSystemExtensionManager sharedManager] submitRequest:req];
        NSLog(@"[ard-mac] Submitted activation request for com.ard.host.camera.systemextension");
    }
}

typedef struct ArdMacCameraSink {
    CMIODeviceID device_id;
    CMIOStreamID sink_stream_id;
    CMSimpleQueueRef sink_queue;
    int stream_started;

    CMVideoFormatDescriptionRef h264_fmt;
    VTDecompressionSessionRef vt_dec;
    uint8_t *sps_buf;
    size_t sps_len;
    uint8_t *pps_buf;
    size_t pps_len;
    _Atomic int stopping;
} ArdMacCameraSink;

static void ard_cmio_queue_altered_cb(CMIOStreamID streamID, void *token, void *refCon) {
    (void)streamID;
    (void)token;
    (void)refCon;
}

static void ard_vt_dec_output_cb(
    void *decompressionOutputRefCon,
    void *sourceFrameRefCon,
    OSStatus status,
    VTDecodeInfoFlags infoFlags,
    CVImageBufferRef imageBuffer,
    CMTime presentationTimeStamp,
    CMTime presentationDuration
) {
    (void)sourceFrameRefCon;
    (void)infoFlags;
    ArdMacCameraSink *cam = (ArdMacCameraSink *)decompressionOutputRefCon;
    if (!cam || atomic_load(&cam->stopping) || status != noErr || !imageBuffer || !cam->sink_queue) {
        return;
    }
    if (CMSimpleQueueGetCount(cam->sink_queue) >= CMSimpleQueueGetCapacity(cam->sink_queue)) {
        return; /* Sink queue full: drop frame instead of blocking decoder */
    }

    CMVideoFormatDescriptionRef fmt = NULL;
    if (CMVideoFormatDescriptionCreateForImageBuffer(kCFAllocatorDefault, imageBuffer, &fmt) != noErr || !fmt) {
        return;
    }

    CMSampleTimingInfo timing;
    memset(&timing, 0, sizeof(timing));
    timing.duration = CMTIME_IS_VALID(presentationDuration) ? presentationDuration : CMTimeMake(1, 30);
    timing.presentationTimeStamp = CMClockGetTime(CMClockGetHostTimeClock());
    timing.decodeTimeStamp = kCMTimeInvalid;

    CMSampleBufferRef sb = NULL;
    if (CMSampleBufferCreateForImageBuffer(kCFAllocatorDefault, imageBuffer, true, NULL, NULL, fmt, &timing, &sb) == noErr && sb) {
        OSStatus enq = CMSimpleQueueEnqueue(cam->sink_queue, sb);
        if (enq != noErr) {
            CFRelease(sb);
        }
        /* Ownership of sb transfers to CMIO queue on successful enqueue */
    }
    CFRelease(fmt);
}

static int ard_find_cmio_sink_stream(CMIODeviceID *outDev, CMIOStreamID *outStream) {
    CMIOObjectPropertyAddress devListAddr = {
        kCMIOHardwarePropertyDevices,
        kCMIOObjectPropertyScopeGlobal,
        kCMIOObjectPropertyElementMain
    };
    UInt32 dataSize = 0;
    if (CMIOObjectGetPropertyDataSize(kCMIOObjectSystemObject, &devListAddr, 0, NULL, &dataSize) != noErr ||
        dataSize < sizeof(CMIODeviceID)) {
        return 0;
    }

    UInt32 count = dataSize / sizeof(CMIODeviceID);
    CMIODeviceID *devices = (CMIODeviceID *)calloc(count, sizeof(CMIODeviceID));
    if (!devices) return 0;

    UInt32 used = 0;
    int found = 0;
    if (CMIOObjectGetPropertyData(kCMIOObjectSystemObject, &devListAddr, 0, NULL, dataSize, &used, devices) == noErr) {
        for (UInt32 i = 0; i < count && !found; i++) {
            CMIOObjectPropertyAddress uidAddr = {
                kCMIODevicePropertyDeviceUID,
                kCMIOObjectPropertyScopeGlobal,
                kCMIOObjectPropertyElementMain
            };
            CFStringRef uidRef = NULL;
            UInt32 uidSize = sizeof(uidRef);
            UInt32 uidUsed = 0;
            if (CMIOObjectGetPropertyData(devices[i], &uidAddr, 0, NULL, uidSize, &uidUsed, &uidRef) == noErr && uidRef) {
                BOOL match = [(__bridge NSString *)uidRef isEqualToString:kArdCamDeviceUID];
                CFRelease(uidRef);
                if (!match) continue;

                CMIOObjectPropertyAddress streamsAddr = {
                    kCMIODevicePropertyStreams,
                    kCMIOObjectPropertyScopeGlobal,
                    kCMIOObjectPropertyElementMain
                };
                UInt32 stSize = 0;
                if (CMIOObjectGetPropertyDataSize(devices[i], &streamsAddr, 0, NULL, &stSize) == noErr &&
                    stSize >= sizeof(CMIOStreamID)) {
                    UInt32 sCount = stSize / sizeof(CMIOStreamID);
                    CMIOStreamID *streams = (CMIOStreamID *)calloc(sCount, sizeof(CMIOStreamID));
                    UInt32 stUsed = 0;
                    if (streams && CMIOObjectGetPropertyData(devices[i], &streamsAddr, 0, NULL, stSize, &stUsed, streams) == noErr) {
                        for (UInt32 s = 0; s < sCount; s++) {
                            CMIOObjectPropertyAddress dirAddr = {
                                kCMIOStreamPropertyDirection,
                                kCMIOObjectPropertyScopeGlobal,
                                kCMIOObjectPropertyElementMain
                            };
                            UInt32 dir = 1;
                            UInt32 dirUsed = 0;
                            if (CMIOObjectGetPropertyData(streams[s], &dirAddr, 0, NULL, sizeof(dir), &dirUsed, &dir) == noErr && dir == 0) {
                                *outDev = devices[i];
                                *outStream = streams[s];
                                found = 1;
                                break;
                            }
                        }
                    }
                    free(streams);
                }
            }
        }
    }
    free(devices);
    return found;
}

ArdMacCameraSink *ard_mac_camera_create(int width, int height, int fps, int rot_deg) {
    (void)width;
    (void)height;
    (void)fps;
    (void)rot_deg;
    @autoreleasepool {
        CMIODeviceID dev = 0;
        CMIOStreamID sinkStream = 0;
        if (!ard_find_cmio_sink_stream(&dev, &sinkStream)) {
            NSLog(@"[ard-mac] ARD Tablet Camera CMIOExtension not found yet. Enable it from Menu Bar -> 'Install / Enable Virtual Camera…' (or run enable-macos-camera.sh).");
            return NULL;
        }

        CMSimpleQueueRef queue = NULL;
        OSStatus qst = CMIOStreamCopyBufferQueue(sinkStream, ard_cmio_queue_altered_cb, NULL, &queue);
        if (qst != noErr || !queue) {
            NSLog(@"[ard-mac] CMIOStreamCopyBufferQueue failed: %d", (int)qst);
            return NULL;
        }

        OSStatus sst = CMIODeviceStartStream(dev, sinkStream);
        if (sst != noErr) {
            NSLog(@"[ard-mac] CMIODeviceStartStream(sink) failed: %d", (int)sst);
            CFRelease(queue);
            return NULL;
        }

        ArdMacCameraSink *cam = (ArdMacCameraSink *)calloc(1, sizeof(ArdMacCameraSink));
        if (!cam) {
            CMIODeviceStopStream(dev, sinkStream);
            CFRelease(queue);
            return NULL;
        }
        cam->device_id = dev;
        cam->sink_stream_id = sinkStream;
        cam->sink_queue = queue;
        cam->stream_started = 1;
        atomic_store(&cam->stopping, 0);
        NSLog(@"[ard-mac] Connected to native CMIOExtension 'ARD Tablet Camera' sink stream (dev=%u stream=%u)",
              (unsigned)dev, (unsigned)sinkStream);
        return cam;
    }
}

static int ard_mac_cam_ensure_decoder(ArdMacCameraSink *cam) {
    if (cam->vt_dec) return 1;
    if (!cam->sps_buf || cam->sps_len == 0 || !cam->pps_buf || cam->pps_len == 0) return 0;

    const uint8_t *psPtrs[2] = { cam->sps_buf, cam->pps_buf };
    size_t psLens[2] = { cam->sps_len, cam->pps_len };
    CMVideoFormatDescriptionRef fmt = NULL;
    OSStatus st = CMVideoFormatDescriptionCreateFromH264ParameterSets(
        kCFAllocatorDefault, 2, psPtrs, psLens, 4, &fmt);
    if (st != noErr || !fmt) return 0;

    NSDictionary *dstAttrs = @{
        (NSString *)kCVPixelBufferPixelFormatTypeKey: @(kCVPixelFormatType_420YpCbCr8BiPlanarVideoRange),
        (NSString *)kCVPixelBufferIOSurfacePropertiesKey: @{},
    };
    VTDecompressionOutputCallbackRecord cbRec = { ard_vt_dec_output_cb, cam };
    VTDecompressionSessionRef dec = NULL;
    st = VTDecompressionSessionCreate(
        kCFAllocatorDefault,
        fmt,
        NULL,
        (__bridge CFDictionaryRef)dstAttrs,
        &cbRec,
        &dec
    );
    if (st != noErr || !dec) {
        CFRelease(fmt);
        return 0;
    }
    VTSessionSetProperty(dec, kVTDecompressionPropertyKey_RealTime, kCFBooleanTrue);
    cam->h264_fmt = fmt;
    cam->vt_dec = dec;
    return 1;
}

int ard_mac_camera_push_h264(ArdMacCameraSink *cam, const uint8_t *data, int len, uint64_t pts_us) {
    if (!cam || atomic_load(&cam->stopping) || !data || len <= 4) return -1;

    @autoreleasepool {
        NSMutableData *avcc = [[NSMutableData alloc] initWithCapacity:(NSUInteger)len + 32];
        int i = 0;
        while (i < len) {
            /* Find Annex-B start code (00 00 01 or 00 00 00 01) */
            int sc_len = 0;
            while (i + 3 <= len) {
                if (data[i] == 0 && data[i + 1] == 0 && data[i + 2] == 1) {
                    sc_len = 3;
                    break;
                }
                if (i + 4 <= len && data[i] == 0 && data[i + 1] == 0 && data[i + 2] == 0 && data[i + 3] == 1) {
                    sc_len = 4;
                    break;
                }
                i++;
            }
            if (sc_len == 0) break;
            int nalu_start = i + sc_len;
            int j = nalu_start;
            while (j + 3 <= len) {
                if (data[j] == 0 && data[j + 1] == 0 &&
                    (data[j + 2] == 1 || (j + 4 <= len && data[j + 2] == 0 && data[j + 3] == 1))) {
                    break;
                }
                j++;
            }
            int nalu_end = (j + 3 <= len) ? j : len;
            int nalu_len = nalu_end - nalu_start;
            if (nalu_len > 0) {
                uint8_t nalu_type = data[nalu_start] & 0x1F;
                if (nalu_type == 7) {
                    free(cam->sps_buf);
                    cam->sps_buf = (uint8_t *)malloc((size_t)nalu_len);
                    if (cam->sps_buf) {
                        memcpy(cam->sps_buf, data + nalu_start, (size_t)nalu_len);
                        cam->sps_len = (size_t)nalu_len;
                    }
                } else if (nalu_type == 8) {
                    free(cam->pps_buf);
                    cam->pps_buf = (uint8_t *)malloc((size_t)nalu_len);
                    if (cam->pps_buf) {
                        memcpy(cam->pps_buf, data + nalu_start, (size_t)nalu_len);
                        cam->pps_len = (size_t)nalu_len;
                    }
                } else if (nalu_type == 1 || nalu_type == 5) {
                    uint32_t be_len = CFSwapInt32HostToBig((uint32_t)nalu_len);
                    [avcc appendBytes:&be_len length:4];
                    [avcc appendBytes:(data + nalu_start) length:(NSUInteger)nalu_len];
                }
            }
            i = nalu_end;
        }

        if (avcc.length == 0 || !ard_mac_cam_ensure_decoder(cam)) {
            return 0;
        }

        CMBlockBufferRef block = NULL;
        OSStatus st = CMBlockBufferCreateWithMemoryBlock(
            kCFAllocatorDefault,
            NULL,
            avcc.length,
            kCFAllocatorDefault,
            NULL,
            0,
            avcc.length,
            0,
            &block
        );
        if (st != noErr || !block) return -1;
        CMBlockBufferReplaceDataBytes(avcc.bytes, block, 0, avcc.length);

        CMSampleTimingInfo timing;
        memset(&timing, 0, sizeof(timing));
        timing.duration = CMTimeMake(1, 30);
        timing.presentationTimeStamp = CMTimeMake((int64_t)pts_us, 1000000);
        timing.decodeTimeStamp = kCMTimeInvalid;

        size_t sampleSize = avcc.length;
        CMSampleBufferRef sb = NULL;
        st = CMSampleBufferCreateReady(
            kCFAllocatorDefault,
            block,
            cam->h264_fmt,
            1,
            1,
            &timing,
            1,
            &sampleSize,
            &sb
        );
        CFRelease(block);
        if (st != noErr || !sb) return -1;

        VTDecodeFrameFlags flags = kVTDecodeFrame_EnableAsynchronousDecompression;
        VTDecompressionSessionDecodeFrame(cam->vt_dec, sb, flags, NULL, NULL);
        CFRelease(sb);
        return 1;
    }
}

void ard_mac_camera_destroy(ArdMacCameraSink *cam) {
    if (!cam) return;
    atomic_store(&cam->stopping, 1);
    if (cam->vt_dec) {
        VTDecompressionSessionWaitForAsynchronousFrames(cam->vt_dec);
        VTDecompressionSessionInvalidate(cam->vt_dec);
        CFRelease(cam->vt_dec);
        cam->vt_dec = NULL;
    }
    if (cam->h264_fmt) {
        CFRelease(cam->h264_fmt);
        cam->h264_fmt = NULL;
    }
    if (cam->stream_started) {
        CMIODeviceStopStream(cam->device_id, cam->sink_stream_id);
        cam->stream_started = 0;
    }
    if (cam->sink_queue) {
        CFRelease(cam->sink_queue);
        cam->sink_queue = NULL;
    }
    free(cam->sps_buf);
    free(cam->pps_buf);
    free(cam);
}

/* ===================== NATIVE COREAUDIO VIRTUAL MICROPHONE SINK =====================
 * Feeds incoming 48kHz mono PCM16 tablet mic frames into the bundled CoreAudio HAL
 * AudioServerPlugIn ("ARD Tablet Mic", UID com.ard.host.mic.device) via AudioQueue,
 * and automatically switches/restores macOS default input device.
 */

#define ARD_MAC_MIC_NUM_BUFS 8
#define ARD_MAC_MIC_BUF_BYTES 4096

typedef struct ArdMacMicSink {
    AudioQueueRef queue;
    AudioQueueBufferRef bufs[ARD_MAC_MIC_NUM_BUFS];
    int free_stack[ARD_MAC_MIC_NUM_BUFS];
    int free_count;
    pthread_mutex_t mu;
    AudioDeviceID prev_default_input;
    int restored_default;
    _Atomic int stopping;
} ArdMacMicSink;

static AudioDeviceID ard_mac_find_mic_device(void) {
    CFStringRef uid = CFSTR("com.ard.host.mic.device");
    AudioDeviceID devID = kAudioObjectUnknown;
    AudioObjectPropertyAddress addr = {
        kAudioHardwarePropertyTranslateUIDToDevice,
        kAudioObjectPropertyScopeGlobal,
        kAudioObjectPropertyElementMain
    };
    UInt32 size = sizeof(devID);
    OSStatus st = AudioObjectGetPropertyData(
        kAudioObjectSystemObject, &addr, sizeof(uid), &uid, &size, &devID
    );
    if (st == noErr && devID != kAudioObjectUnknown) {
        return devID;
    }
    return kAudioObjectUnknown;
}

static AudioDeviceID ard_mac_get_default_input_device(void) {
    AudioDeviceID devID = kAudioObjectUnknown;
    UInt32 size = sizeof(devID);
    AudioObjectPropertyAddress addr = {
        kAudioHardwarePropertyDefaultInputDevice,
        kAudioObjectPropertyScopeGlobal,
        kAudioObjectPropertyElementMain
    };
    if (AudioObjectGetPropertyData(kAudioObjectSystemObject, &addr, 0, NULL, &size, &devID) == noErr) {
        return devID;
    }
    return kAudioObjectUnknown;
}

static void ard_mac_set_default_input_device(AudioDeviceID devID) {
    if (devID == kAudioObjectUnknown) return;
    AudioObjectPropertyAddress addr = {
        kAudioHardwarePropertyDefaultInputDevice,
        kAudioObjectPropertyScopeGlobal,
        kAudioObjectPropertyElementMain
    };
    AudioObjectSetPropertyData(kAudioObjectSystemObject, &addr, 0, NULL, sizeof(devID), &devID);
}

static void ard_mac_mic_aq_callback(void *inUserData, AudioQueueRef inAQ, AudioQueueBufferRef inBuffer) {
    (void)inAQ;
    ArdMacMicSink *m = (ArdMacMicSink *)inUserData;
    if (!m || atomic_load(&m->stopping)) return;
    pthread_mutex_lock(&m->mu);
    for (int i = 0; i < ARD_MAC_MIC_NUM_BUFS; i++) {
        if (m->bufs[i] == inBuffer && m->free_count < ARD_MAC_MIC_NUM_BUFS) {
            m->free_stack[m->free_count++] = i;
            break;
        }
    }
    pthread_mutex_unlock(&m->mu);
}

void ard_mac_install_mic_driver(void) {
    @autoreleasepool {
        NSString *resPath = [[NSBundle mainBundle] resourcePath];
        NSString *srcDriver = [resPath stringByAppendingPathComponent:@"ARDMic.driver"];
        if (![[NSFileManager defaultManager] fileExistsAtPath:srcDriver]) {
            NSAlert *a = [[NSAlert alloc] init];
            a.messageText = @"ARDMic.driver Not Found in App Bundle";
            a.informativeText = @"Please install ARD Host using the .pkg installer or ensure ARD Host.app was packaged cleanly.";
            [a runModal];
            return;
        }
        NSString *cmd = [NSString stringWithFormat:
            @"do shell script \"mkdir -p /Library/Audio/Plug-Ins/HAL && rm -rf /Library/Audio/Plug-Ins/HAL/ARDMic.driver && cp -R '%@' /Library/Audio/Plug-Ins/HAL/ARDMic.driver && chown -R root:wheel /Library/Audio/Plug-Ins/HAL/ARDMic.driver && killall -9 coreaudiod || true\" with administrator privileges",
            srcDriver];
        NSAppleScript *script = [[NSAppleScript alloc] initWithSource:cmd];
        NSDictionary *errInfo = nil;
        [script executeAndReturnError:&errInfo];
        dispatch_async(dispatch_get_main_queue(), ^{
            NSAlert *a = [[NSAlert alloc] init];
            if (errInfo) {
                a.messageText = @"Virtual Mic Installation Cancelled or Failed";
                a.informativeText = [NSString stringWithFormat:@"%@", errInfo[NSAppleScriptErrorMessage] ?: errInfo];
            } else {
                a.messageText = @"ARD Tablet Mic Installed";
                a.informativeText = @"CoreAudio has been reloaded. 'ARD Tablet Mic' is now available in Zoom, Meet, Discord, FaceTime, and System Settings -> Sound -> Input.";
            }
            [a runModal];
        });
    }
}

ArdMacMicSink *ard_mac_mic_create(int sample_rate, int channels) {
    if (sample_rate < 8000 || sample_rate > 96000) sample_rate = 48000;
    if (channels < 1 || channels > 2) channels = 1;

    AudioDeviceID micDev = ard_mac_find_mic_device();
    if (micDev == kAudioObjectUnknown) {
        NSLog(@"[ard-mac] 'ARD Tablet Mic' HAL driver not installed yet. Click Menu Bar -> 'Install / Enable Virtual Mic…' (or install via .pkg).");
        return NULL;
    }

    ArdMacMicSink *m = (ArdMacMicSink *)calloc(1, sizeof(ArdMacMicSink));
    if (!m) return NULL;
    pthread_mutex_init(&m->mu, NULL);
    atomic_store(&m->stopping, 0);

    AudioStreamBasicDescription fmt;
    memset(&fmt, 0, sizeof(fmt));
    fmt.mSampleRate       = (Float64)sample_rate;
    fmt.mFormatID         = kAudioFormatLinearPCM;
    fmt.mFormatFlags      = kLinearPCMFormatFlagIsSignedInteger | kLinearPCMFormatFlagIsPacked;
    fmt.mBitsPerChannel   = 16;
    fmt.mChannelsPerFrame = (UInt32)channels;
    fmt.mBytesPerFrame    = (UInt32)(channels * 2);
    fmt.mFramesPerPacket  = 1;
    fmt.mBytesPerPacket   = fmt.mBytesPerFrame;

    OSStatus st = AudioQueueNewOutput(&fmt, ard_mac_mic_aq_callback, m, NULL, NULL, 0, &m->queue);
    if (st != noErr || !m->queue) {
        NSLog(@"[ard-mac] AudioQueueNewOutput failed: %d", (int)st);
        pthread_mutex_destroy(&m->mu);
        free(m);
        return NULL;
    }

    CFStringRef devUID = CFSTR("com.ard.host.mic.device");
    st = AudioQueueSetProperty(m->queue, kAudioQueueProperty_CurrentDevice, &devUID, sizeof(devUID));
    if (st != noErr) {
        NSLog(@"[ard-mac] AudioQueueSetProperty(CurrentDevice) failed: %d", (int)st);
        AudioQueueDispose(m->queue, true);
        pthread_mutex_destroy(&m->mu);
        free(m);
        return NULL;
    }

    m->free_count = 0;
    for (int i = 0; i < ARD_MAC_MIC_NUM_BUFS; i++) {
        st = AudioQueueAllocateBuffer(m->queue, ARD_MAC_MIC_BUF_BYTES, &m->bufs[i]);
        if (st != noErr || !m->bufs[i]) {
            AudioQueueDispose(m->queue, true);
            pthread_mutex_destroy(&m->mu);
            free(m);
            return NULL;
        }
        m->free_stack[m->free_count++] = i;
    }

    st = AudioQueueStart(m->queue, NULL);
    if (st != noErr) {
        NSLog(@"[ard-mac] AudioQueueStart failed: %d", (int)st);
        AudioQueueDispose(m->queue, true);
        pthread_mutex_destroy(&m->mu);
        free(m);
        return NULL;
    }

    AudioDeviceID prev = ard_mac_get_default_input_device();
    if (prev != kAudioObjectUnknown && prev != micDev) {
        m->prev_default_input = prev;
    } else {
        m->prev_default_input = kAudioObjectUnknown;
    }
    ard_mac_set_default_input_device(micDev);
    return m;
}

int ard_mac_mic_push_pcm16(ArdMacMicSink *m, const uint8_t *data, int len) {
    if (!m || !m->queue || !data || len <= 0 || atomic_load(&m->stopping)) return -1;
    if (len > ARD_MAC_MIC_BUF_BYTES) len = ARD_MAC_MIC_BUF_BYTES;

    int idx = -1;
    pthread_mutex_lock(&m->mu);
    if (m->free_count > 0) {
        idx = m->free_stack[--m->free_count];
    }
    pthread_mutex_unlock(&m->mu);
    if (idx < 0) {
        /* Drop packet on overrun to keep mic latency minimal */
        return 0;
    }

    AudioQueueBufferRef buf = m->bufs[idx];
    memcpy(buf->mAudioData, data, (size_t)len);
    buf->mAudioDataByteSize = (UInt32)len;
    OSStatus st = AudioQueueEnqueueBuffer(m->queue, buf, 0, NULL);
    if (st != noErr) {
        pthread_mutex_lock(&m->mu);
        if (m->free_count < ARD_MAC_MIC_NUM_BUFS) {
            m->free_stack[m->free_count++] = idx;
        }
        pthread_mutex_unlock(&m->mu);
        return -1;
    }
    return 1;
}

void ard_mac_mic_destroy(ArdMacMicSink *m) {
    if (!m) return;
    atomic_store(&m->stopping, 1);
    if (m->queue) {
        AudioQueueStop(m->queue, true);
        AudioQueueDispose(m->queue, true);
        m->queue = NULL;
    }
    if (m->prev_default_input != kAudioObjectUnknown) {
        ard_mac_set_default_input_device(m->prev_default_input);
        m->prev_default_input = kAudioObjectUnknown;
    }
    pthread_mutex_destroy(&m->mu);
    free(m);
}
