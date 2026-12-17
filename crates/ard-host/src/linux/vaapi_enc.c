#define _GNU_SOURCE
#include <errno.h>
#include <fcntl.h>
#include <pthread.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <unistd.h>

#include <drm/drm_fourcc.h>
#include <gbm.h>
#include <va/va.h>
#include <va/va_drmcommon.h>
#include <va/va_vpp.h>
#include <xkbcommon/xkbcommon.h>

#include <libavcodec/avcodec.h>
#include <libavutil/avutil.h>
#include <libavutil/hwcontext.h>
#include <libavutil/hwcontext_vaapi.h>
#include <libavutil/opt.h>
#include <libavutil/pixdesc.h>
#include <libswscale/swscale.h>

/* ===================== SHARED GBM DMA-BUF ALLOCATOR ===================== */

static pthread_mutex_t g_gbm_lock = PTHREAD_MUTEX_INITIALIZER;
static int g_gbm_drm_fd = -1;
static struct gbm_device *g_gbm_dev = NULL;
static char g_gbm_node[128] = {0};

static struct gbm_device *acquire_shared_gbm(const char *render_node) {
    pthread_mutex_lock(&g_gbm_lock);
    if (g_gbm_dev && strcmp(g_gbm_node, render_node) == 0) {
        struct gbm_device *dev = g_gbm_dev;
        pthread_mutex_unlock(&g_gbm_lock);
        return dev;
    }
    int fd = open(render_node, O_RDWR | O_CLOEXEC);
    if (fd < 0) {
        pthread_mutex_unlock(&g_gbm_lock);
        return NULL;
    }
    struct gbm_device *dev = gbm_create_device(fd);
    if (!dev) {
        close(fd);
        pthread_mutex_unlock(&g_gbm_lock);
        return NULL;
    }
    g_gbm_drm_fd = fd;
    g_gbm_dev = dev;
    snprintf(g_gbm_node, sizeof(g_gbm_node), "%s", render_node);
    pthread_mutex_unlock(&g_gbm_lock);
    return dev;
}

typedef struct {
    struct gbm_bo *bo;
    int prime_fd;
    uint32_t width;
    uint32_t height;
    uint32_t format;
    uint32_t stride;
    uint32_t offset;
    uint64_t modifier;
} ArdGbmBo;

ArdGbmBo *ard_gbm_alloc(
    const char *render_node,
    uint32_t width,
    uint32_t height,
    uint32_t drm_fourcc,
    int prefer_linear,
    int *out_prime_fd,
    uint32_t *out_stride,
    uint32_t *out_offset,
    uint64_t *out_modifier
) {
    struct gbm_device *gbm = acquire_shared_gbm(render_node);
    if (!gbm) return NULL;

    ArdGbmBo *obj = (ArdGbmBo *)calloc(1, sizeof(ArdGbmBo));
    if (!obj) return NULL;
    obj->prime_fd = -1;

    if (!prefer_linear) {
        /* Prefer native GPU-tiled VRAM (avoids 3D detiling blit in Hyprland compositor) */
        obj->bo = gbm_bo_create(gbm, width, height, drm_fourcc, GBM_BO_USE_RENDERING);
    }
    if (!obj->bo) {
        uint64_t linear_mod = DRM_FORMAT_MOD_LINEAR;
        obj->bo = gbm_bo_create_with_modifiers(
            gbm,
            width,
            height,
            drm_fourcc,
            &linear_mod,
            1
        );
    }
    if (!obj->bo) {
        obj->bo = gbm_bo_create(
            gbm,
            width,
            height,
            drm_fourcc,
            GBM_BO_USE_RENDERING | GBM_BO_USE_LINEAR
        );
    }
    if (!obj->bo) {
        obj->bo = gbm_bo_create(gbm, width, height, drm_fourcc, GBM_BO_USE_RENDERING);
    }
    if (!obj->bo) {
        free(obj);
        return NULL;
    }

    obj->prime_fd = gbm_bo_get_fd(obj->bo);
    if (obj->prime_fd < 0) {
        gbm_bo_destroy(obj->bo);
        free(obj);
        return NULL;
    }

    obj->width = width;
    obj->height = height;
    obj->format = drm_fourcc;
    obj->stride = gbm_bo_get_stride(obj->bo);
    obj->offset = gbm_bo_get_offset(obj->bo, 0);
    obj->modifier = gbm_bo_get_modifier(obj->bo);

    *out_prime_fd = obj->prime_fd;
    *out_stride = obj->stride;
    *out_offset = obj->offset;
    *out_modifier = obj->modifier;
    return obj;
}

void ard_gbm_free(ArdGbmBo *obj) {
    if (!obj) return;
    if (obj->prime_fd >= 0) close(obj->prime_fd);
    if (obj->bo) gbm_bo_destroy(obj->bo);
    free(obj);
}

/* ===================== XKB HELPER ===================== */

typedef struct {
    struct xkb_context *ctx;
    struct xkb_keymap *keymap;
    struct xkb_state *state;
} ArdXkb;

ArdXkb *ard_xkb_create(char **out_keymap_str, size_t *out_len) {
    ArdXkb *x = (ArdXkb *)calloc(1, sizeof(ArdXkb));
    if (!x) return NULL;
    x->ctx = xkb_context_new(XKB_CONTEXT_NO_FLAGS);
    if (!x->ctx) {
        free(x);
        return NULL;
    }
    struct xkb_rule_names names = {
        .rules = NULL,
        .model = NULL,
        .layout = "us",
        .variant = NULL,
        .options = NULL,
    };
    x->keymap = xkb_keymap_new_from_names(x->ctx, &names, XKB_KEYMAP_COMPILE_NO_FLAGS);
    if (!x->keymap) {
        xkb_context_unref(x->ctx);
        free(x);
        return NULL;
    }
    x->state = xkb_state_new(x->keymap);
    if (!x->state) {
        xkb_keymap_unref(x->keymap);
        xkb_context_unref(x->ctx);
        free(x);
        return NULL;
    }

    char *str = xkb_keymap_get_as_string(x->keymap, XKB_KEYMAP_FORMAT_TEXT_V1);
    if (!str) {
        xkb_state_unref(x->state);
        xkb_keymap_unref(x->keymap);
        xkb_context_unref(x->ctx);
        free(x);
        return NULL;
    }
    *out_keymap_str = str;
    *out_len = strlen(str) + 1;
    return x;
}

void ard_xkb_update_key(
    ArdXkb *x,
    uint32_t evdev_keycode,
    int pressed,
    uint32_t *out_depressed,
    uint32_t *out_latched,
    uint32_t *out_locked,
    uint32_t *out_group
) {
    if (!x || !x->state) return;
    /* XKB keycode = Linux evdev keycode + 8 */
    xkb_state_update_key(
        x->state,
        evdev_keycode + 8,
        pressed ? XKB_KEY_DOWN : XKB_KEY_UP
    );
    *out_depressed = xkb_state_serialize_mods(x->state, XKB_STATE_MODS_DEPRESSED);
    *out_latched = xkb_state_serialize_mods(x->state, XKB_STATE_MODS_LATCHED);
    *out_locked = xkb_state_serialize_mods(x->state, XKB_STATE_MODS_LOCKED);
    *out_group = xkb_state_serialize_layout(x->state, XKB_STATE_LAYOUT_EFFECTIVE);
}

void ard_xkb_free_str(char *s) {
    free(s);
}

void ard_xkb_destroy(ArdXkb *x) {
    if (!x) return;
    if (x->state) xkb_state_unref(x->state);
    if (x->keymap) xkb_keymap_unref(x->keymap);
    if (x->ctx) xkb_context_unref(x->ctx);
    free(x);
}

/* ===================== VAAPI HARDWARE ENCODER ===================== */

/* Cached DMA-BUF -> libva VASurfaceID mapping (zero per-frame import/destroy churn) */
#define ARD_DMABUF_CACHE_SIZE 4
typedef struct {
    int fd;
    int src_w;
    int src_h;
    uint32_t stride;
    uint32_t offset;
    uint64_t modifier;
    uint32_t drm_fourcc;
    VASurfaceID surface;
} ArdDmabufCacheEntry;

typedef struct {
    int width;        /* Logical display width */
    int height;       /* Logical display height */
    int coded_width;  /* Actual VAAPI encoded width (swapped when transpose_clock == 1) */
    int coded_height; /* Actual VAAPI encoded height */
    int transpose_clock; /* 1 when tall portrait (height > 2160) is rotated 90° CW on GPU for AMD VCN */
    int fps;
    int bitrate_kbps;
    int codec_id; /* 0 = H264, 1 = HEVC */

    AVBufferRef *vaapi_dev_ctx;
    AVBufferRef *enc_hw_frames_ctx;
    AVCodecContext *avctx;
    AVPacket *pkt;

    /* Direct single-pass libva VPP (BGRX/ARGB -> NV12 + optional 90° CW rotation in ONE GPU pass) */
    VADisplay va_dpy;
    VAConfigID vpp_cfg;
    VAContextID vpp_ctx;
    int vpp_ready;
    int dmabuf_failed;
    ArdDmabufCacheEntry dmabuf_cache[ARD_DMABUF_CACHE_SIZE];
    int dmabuf_cache_next;

    /* SHM fallback conversion */
    struct SwsContext *sws_ctx;
    int sws_src_w;
    int sws_src_h;
    enum AVPixelFormat sws_src_fmt;
    AVFrame *sw_nv12_frame;
    AVFrame *hw_nv12_frame;

    /* Scratch output buffer for encoded Annex-B packet */
    uint8_t *out_buf;
    size_t out_cap;
} ArdEncoder;

static enum AVPixelFormat drm_fourcc_to_av_pixfmt(uint32_t fourcc) {
    switch (fourcc) {
        case DRM_FORMAT_XRGB8888: return AV_PIX_FMT_BGR0;
        case DRM_FORMAT_ARGB8888: return AV_PIX_FMT_BGRA;
        case DRM_FORMAT_XBGR8888: return AV_PIX_FMT_RGB0;
        case DRM_FORMAT_ABGR8888: return AV_PIX_FMT_RGBA;
        case DRM_FORMAT_BGRX8888: return AV_PIX_FMT_0RGB;
        case DRM_FORMAT_BGRA8888: return AV_PIX_FMT_ARGB;
        case DRM_FORMAT_RGBX8888: return AV_PIX_FMT_0BGR;
        case DRM_FORMAT_RGBA8888: return AV_PIX_FMT_ABGR;
        default: return AV_PIX_FMT_BGR0;
    }
}

static uint32_t drm_fourcc_to_va_fourcc(uint32_t fourcc) {
    switch (fourcc) {
        case DRM_FORMAT_XRGB8888: return VA_FOURCC_BGRX;
        case DRM_FORMAT_ARGB8888: return VA_FOURCC_BGRA;
        case DRM_FORMAT_XBGR8888: return VA_FOURCC_RGBX;
        case DRM_FORMAT_ABGR8888: return VA_FOURCC_RGBA;
        default: return VA_FOURCC_BGRX;
    }
}

static void free_dmabuf_cache_entry(ArdEncoder *e, ArdDmabufCacheEntry *c) {
    if (c->surface != VA_INVALID_SURFACE && e->va_dpy) {
        vaDestroySurfaces(e->va_dpy, &c->surface, 1);
    }
    c->surface = VA_INVALID_SURFACE;
    c->fd = -1;
}

static void reset_vpp(ArdEncoder *e) {
    for (int i = 0; i < ARD_DMABUF_CACHE_SIZE; i++) {
        free_dmabuf_cache_entry(e, &e->dmabuf_cache[i]);
    }
    e->dmabuf_cache_next = 0;
    if (e->va_dpy) {
        if (e->vpp_ctx != VA_INVALID_ID) {
            vaDestroyContext(e->va_dpy, e->vpp_ctx);
            e->vpp_ctx = VA_INVALID_ID;
        }
        if (e->vpp_cfg != VA_INVALID_ID) {
            vaDestroyConfig(e->va_dpy, e->vpp_cfg);
            e->vpp_cfg = VA_INVALID_ID;
        }
    }
    e->vpp_ready = 0;
}

static int init_vpp(ArdEncoder *e) {
    if (e->vpp_ready) return 0;
    if (!e->va_dpy) return -1;

    VAStatus st = vaCreateConfig(
        e->va_dpy,
        VAProfileNone,
        VAEntrypointVideoProc,
        NULL,
        0,
        &e->vpp_cfg
    );
    if (st != VA_STATUS_SUCCESS) {
        e->vpp_cfg = VA_INVALID_ID;
        return -1;
    }

    st = vaCreateContext(
        e->va_dpy,
        e->vpp_cfg,
        e->coded_width,
        e->coded_height,
        0,
        NULL,
        0,
        &e->vpp_ctx
    );
    if (st != VA_STATUS_SUCCESS) {
        vaDestroyConfig(e->va_dpy, e->vpp_cfg);
        e->vpp_cfg = VA_INVALID_ID;
        e->vpp_ctx = VA_INVALID_ID;
        return -1;
    }

    e->vpp_ready = 1;
    return 0;
}

ArdEncoder *ard_enc_create(
    const char *render_node,
    int width,
    int height,
    int fps,
    int bitrate_kbps,
    int codec_id
) {
    av_log_set_level(AV_LOG_ERROR);

    ArdEncoder *e = (ArdEncoder *)calloc(1, sizeof(ArdEncoder));
    if (!e) return NULL;
    e->vpp_cfg = VA_INVALID_ID;
    e->vpp_ctx = VA_INVALID_ID;
    for (int i = 0; i < ARD_DMABUF_CACHE_SIZE; i++) {
        e->dmabuf_cache[i].fd = -1;
        e->dmabuf_cache[i].surface = VA_INVALID_SURFACE;
    }
    e->width = width;
    e->height = height;
    /* AMD VCN 2.0 firmware rejects encode heights > 2160; rotate 90° CW in the same single-pass
       libva VPP color-convert call so tall portrait encodes at full native 2560x1600 with zero extra pass */
    e->transpose_clock = (height > 2160 && width <= 2160) ? 1 : 0;
    e->coded_width = e->transpose_clock ? height : width;
    e->coded_height = e->transpose_clock ? width : height;
    e->fps = fps > 0 ? fps : 60;
    e->bitrate_kbps = bitrate_kbps > 0 ? bitrate_kbps : 20000;
    e->codec_id = codec_id;

    /* Create single VAAPI device context directly (no extra DRM hwdevice context) */
    if (av_hwdevice_ctx_create(&e->vaapi_dev_ctx, AV_HWDEVICE_TYPE_VAAPI, render_node, NULL, 0) < 0) {
        goto fail;
    }
    AVHWDeviceContext *hw_dev = (AVHWDeviceContext *)e->vaapi_dev_ctx->data;
    AVVAAPIDeviceContext *va_hw = (AVVAAPIDeviceContext *)hw_dev->hwctx;
    e->va_dpy = va_hw->display;

    const char *codec_name = (codec_id == 1) ? "hevc_vaapi" : "h264_vaapi";
    const AVCodec *codec = avcodec_find_encoder_by_name(codec_name);
    if (!codec) {
        fprintf(stderr, "[ard-enc] Encoder %s not found\n", codec_name);
        goto fail;
    }

    e->avctx = avcodec_alloc_context3(codec);
    if (!e->avctx) goto fail;

    e->avctx->width = e->coded_width;
    e->avctx->height = e->coded_height;
    e->avctx->time_base = (AVRational){1, 1000000};
    e->avctx->framerate = (AVRational){e->fps, 1};
    e->avctx->pix_fmt = AV_PIX_FMT_VAAPI;
    e->avctx->max_b_frames = 0;
    if (codec_id == 0) {
        /* 1 reference frame ensures zero DPB reorder delay on Android H.264 decoders */
        e->avctx->refs = 1;
    }
    /* Over lossless TCP, periodic IDR keyframes every 2s cause 300KB Wi-Fi micro-stutters.
       Use a very long GOP; host still forces an immediate IDR on connect, rotate, and KeyframeReq. */
    e->avctx->gop_size = e->fps * 600;
    e->avctx->bit_rate = (int64_t)e->bitrate_kbps * 1000LL;
    e->avctx->rc_max_rate = (e->avctx->bit_rate * 11) / 10;
    e->avctx->rc_buffer_size = e->avctx->bit_rate / 4;
    /* Floor QP at 18 so AMD VCN VBR doesn't drop to QP=1 and burn 20-40KB/frame on static desktops */
    e->avctx->qmin = 18;
    e->avctx->qmax = 42;
    e->avctx->flags |= AV_CODEC_FLAG_LOW_DELAY;
    e->avctx->compression_level = 7; /* Fastest VAAPI speed preset for 90Hz real-time */
    e->avctx->color_primaries = AVCOL_PRI_BT709;
    e->avctx->color_trc = AVCOL_TRC_BT709;
    e->avctx->colorspace = AVCOL_SPC_BT709;
    e->avctx->color_range = AVCOL_RANGE_MPEG;

    e->enc_hw_frames_ctx = av_hwframe_ctx_alloc(e->vaapi_dev_ctx);
    if (!e->enc_hw_frames_ctx) goto fail;
    AVHWFramesContext *fc = (AVHWFramesContext *)e->enc_hw_frames_ctx->data;
    fc->format = AV_PIX_FMT_VAAPI;
    fc->sw_format = AV_PIX_FMT_NV12;
    fc->width = e->coded_width;
    fc->height = e->coded_height;
    fc->initial_pool_size = 10;
    if (av_hwframe_ctx_init(e->enc_hw_frames_ctx) < 0) goto fail;

    e->avctx->hw_device_ctx = av_buffer_ref(e->vaapi_dev_ctx);
    e->avctx->hw_frames_ctx = av_buffer_ref(e->enc_hw_frames_ctx);

    const char *async_depth = (e->fps > 60) ? "2" : "1";
    AVDictionary *opts = NULL;
    av_dict_set(&opts, "rc_mode", "VBR", 0);
    av_dict_set(&opts, "async_depth", async_depth, 0);
    av_dict_set(&opts, "profile", "main", 0);

    if (avcodec_open2(e->avctx, codec, &opts) < 0) {
        av_dict_free(&opts);
        /* Retry without forcing CBR in case driver prefers VBR */
        AVDictionary *opts2 = NULL;
        av_dict_set(&opts2, "async_depth", async_depth, 0);
        if (avcodec_open2(e->avctx, codec, &opts2) < 0) {
            av_dict_free(&opts2);
            goto fail;
        }
        av_dict_free(&opts2);
    } else {
        av_dict_free(&opts);
    }

    e->pkt = av_packet_alloc();
    e->sw_nv12_frame = av_frame_alloc();
    e->hw_nv12_frame = av_frame_alloc();
    if (!e->pkt || !e->sw_nv12_frame || !e->hw_nv12_frame) goto fail;

    e->sw_nv12_frame->format = AV_PIX_FMT_NV12;
    e->sw_nv12_frame->width = e->coded_width;
    e->sw_nv12_frame->height = e->coded_height;
    if (av_frame_get_buffer(e->sw_nv12_frame, 32) < 0) goto fail;

    return e;

fail:
    if (e) {
        reset_vpp(e);
        if (e->sw_nv12_frame) av_frame_free(&e->sw_nv12_frame);
        if (e->hw_nv12_frame) av_frame_free(&e->hw_nv12_frame);
        if (e->pkt) av_packet_free(&e->pkt);
        if (e->avctx) avcodec_free_context(&e->avctx);
        if (e->enc_hw_frames_ctx) av_buffer_unref(&e->enc_hw_frames_ctx);
        if (e->vaapi_dev_ctx) av_buffer_unref(&e->vaapi_dev_ctx);
        free(e);
    }
    return NULL;
}

static int encode_vaapi_frame(
    ArdEncoder *e,
    AVFrame *va_frame,
    int64_t pts_us,
    int force_idr,
    uint8_t **out_data,
    int *out_len,
    int *out_is_keyframe
) {
    va_frame->pts = pts_us;
    va_frame->pict_type = force_idr ? AV_PICTURE_TYPE_I : AV_PICTURE_TYPE_NONE;
    if (force_idr) {
        va_frame->flags |= AV_FRAME_FLAG_KEY;
    } else {
        va_frame->flags &= ~AV_FRAME_FLAG_KEY;
    }

    int ret = avcodec_send_frame(e->avctx, va_frame);
    if (ret < 0) return ret;

    av_packet_unref(e->pkt);
    ret = avcodec_receive_packet(e->avctx, e->pkt);
    if (ret == AVERROR(EAGAIN)) {
        /* Pipeline warming up (async_depth > 1): not an error */
        *out_data = NULL;
        *out_len = 0;
        *out_is_keyframe = 0;
        return 0;
    }
    if (ret < 0) return ret;

    if ((size_t)e->pkt->size > e->out_cap) {
        size_t new_cap = (size_t)e->pkt->size + 65536;
        uint8_t *nb = (uint8_t *)realloc(e->out_buf, new_cap);
        if (!nb) return AVERROR(ENOMEM);
        e->out_buf = nb;
        e->out_cap = new_cap;
    }
    memcpy(e->out_buf, e->pkt->data, (size_t)e->pkt->size);
    *out_data = e->out_buf;
    *out_len = e->pkt->size;
    *out_is_keyframe = (e->pkt->flags & AV_PKT_FLAG_KEY) ? 1 : 0;
    return 0;
}

int ard_enc_encode_dmabuf(
    ArdEncoder *e,
    int dmabuf_fd,
    uint32_t drm_fourcc,
    int src_w,
    int src_h,
    uint32_t stride,
    uint32_t offset,
    uint64_t modifier,
    int64_t pts_us,
    int force_idr,
    uint8_t **out_data,
    int *out_len,
    int *out_is_keyframe
) {
    if (!e || e->dmabuf_failed || !e->va_dpy) return -1;

    if (!e->vpp_ready && init_vpp(e) < 0) {
        e->dmabuf_failed = 1;
        return -1;
    }

    /* Look up cached VASurfaceID for this persistent GBM DMA-BUF slot */
    ArdDmabufCacheEntry *cached = NULL;
    for (int i = 0; i < ARD_DMABUF_CACHE_SIZE; i++) {
        ArdDmabufCacheEntry *c = &e->dmabuf_cache[i];
        if (c->surface != VA_INVALID_SURFACE &&
            c->fd == dmabuf_fd &&
            c->src_w == src_w &&
            c->src_h == src_h &&
            c->stride == stride &&
            c->offset == offset &&
            c->modifier == modifier &&
            c->drm_fourcc == drm_fourcc) {
            cached = c;
            break;
        }
    }

    if (!cached) {
        int slot_idx = e->dmabuf_cache_next % ARD_DMABUF_CACHE_SIZE;
        e->dmabuf_cache_next = (slot_idx + 1) % ARD_DMABUF_CACHE_SIZE;
        cached = &e->dmabuf_cache[slot_idx];
        free_dmabuf_cache_entry(e, cached);

        VADRMPRIMESurfaceDescriptor prime;
        memset(&prime, 0, sizeof(prime));
        prime.fourcc = drm_fourcc_to_va_fourcc(drm_fourcc);
        prime.width = (uint32_t)src_w;
        prime.height = (uint32_t)src_h;
        prime.num_objects = 1;
        prime.objects[0].fd = dmabuf_fd;
        prime.objects[0].size = stride * (uint32_t)src_h;
        prime.objects[0].drm_format_modifier = modifier;
        prime.num_layers = 1;
        prime.layers[0].drm_format = drm_fourcc;
        prime.layers[0].num_planes = 1;
        prime.layers[0].object_index[0] = 0;
        prime.layers[0].offset[0] = offset;
        prime.layers[0].pitch[0] = stride;

        VASurfaceAttrib attribs[2];
        memset(attribs, 0, sizeof(attribs));
        attribs[0].type = VASurfaceAttribMemoryType;
        attribs[0].flags = VA_SURFACE_ATTRIB_SETTABLE;
        attribs[0].value.type = VAGenericValueTypeInteger;
        attribs[0].value.value.i = VA_SURFACE_ATTRIB_MEM_TYPE_DRM_PRIME_2;

        attribs[1].type = VASurfaceAttribExternalBufferDescriptor;
        attribs[1].flags = VA_SURFACE_ATTRIB_SETTABLE;
        attribs[1].value.type = VAGenericValueTypePointer;
        attribs[1].value.value.p = &prime;

        VASurfaceID surf = VA_INVALID_SURFACE;
        VAStatus st = vaCreateSurfaces(
            e->va_dpy,
            VA_RT_FORMAT_RGB32,
            (unsigned int)src_w,
            (unsigned int)src_h,
            &surf,
            1,
            attribs,
            2
        );
        if (st != VA_STATUS_SUCCESS || surf == VA_INVALID_SURFACE) {
            e->dmabuf_failed = 1;
            return -1;
        }

        cached->fd = dmabuf_fd;
        cached->src_w = src_w;
        cached->src_h = src_h;
        cached->stride = stride;
        cached->offset = offset;
        cached->modifier = modifier;
        cached->drm_fourcc = drm_fourcc;
        cached->surface = surf;
    }

    /* Grab a recycled encoder NV12 VAAPI surface directly from enc_hw_frames_ctx */
    av_frame_unref(e->hw_nv12_frame);
    if (av_hwframe_get_buffer(e->enc_hw_frames_ctx, e->hw_nv12_frame, 0) < 0) {
        e->dmabuf_failed = 1;
        return -1;
    }
    VASurfaceID dst_surf = (VASurfaceID)(uintptr_t)e->hw_nv12_frame->data[3];

    /* Single-pass GPU VPP: BGRX/ARGB -> BT.709 NV12 + optional 90° CW rotation in ONE pass */
    VARectangle src_r = { 0, 0, (uint16_t)src_w, (uint16_t)src_h };
    VARectangle dst_r = { 0, 0, (uint16_t)e->coded_width, (uint16_t)e->coded_height };
    VAProcPipelineParameterBuffer pp;
    memset(&pp, 0, sizeof(pp));
    pp.surface = cached->surface;
    pp.surface_region = &src_r;
    pp.output_region = &dst_r;
    pp.surface_color_standard = VAProcColorStandardNone;
    pp.output_color_standard = VAProcColorStandardBT709;
    pp.rotation_state = e->transpose_clock ? VA_ROTATION_90 : VA_ROTATION_NONE;
    pp.filter_flags = VA_FILTER_SCALING_FAST;

    VABufferID pp_buf = VA_INVALID_ID;
    VAStatus st = vaCreateBuffer(
        e->va_dpy,
        e->vpp_ctx,
        VAProcPipelineParameterBufferType,
        sizeof(pp),
        1,
        &pp,
        &pp_buf
    );
    if (st == VA_STATUS_SUCCESS) {
        st = vaBeginPicture(e->va_dpy, e->vpp_ctx, dst_surf);
        if (st == VA_STATUS_SUCCESS) {
            st = vaRenderPicture(e->va_dpy, e->vpp_ctx, &pp_buf, 1);
        }
        if (st == VA_STATUS_SUCCESS) {
            st = vaEndPicture(e->va_dpy, e->vpp_ctx);
        }
        vaDestroyBuffer(e->va_dpy, pp_buf);
    }

    if (st != VA_STATUS_SUCCESS) {
        e->dmabuf_failed = 1;
        av_frame_unref(e->hw_nv12_frame);
        return -1;
    }

    int ret = encode_vaapi_frame(
        e,
        e->hw_nv12_frame,
        pts_us,
        force_idr,
        out_data,
        out_len,
        out_is_keyframe
    );
    av_frame_unref(e->hw_nv12_frame);
    return ret;
}

int ard_enc_encode_shm(
    ArdEncoder *e,
    const uint8_t *src_data,
    int src_w,
    int src_h,
    int stride,
    uint32_t drm_fourcc,
    int64_t pts_us,
    int force_idr,
    uint8_t **out_data,
    int *out_len,
    int *out_is_keyframe
) {
    if (!e || !src_data) return -1;

    enum AVPixelFormat src_fmt = drm_fourcc_to_av_pixfmt(drm_fourcc);
    if (!e->sws_ctx ||
        e->sws_src_w != src_w ||
        e->sws_src_h != src_h ||
        e->sws_src_fmt != src_fmt) {
        if (e->sws_ctx) sws_freeContext(e->sws_ctx);
        e->sws_ctx = sws_getContext(
            src_w,
            src_h,
            src_fmt,
            e->width,
            e->height,
            AV_PIX_FMT_NV12,
            SWS_FAST_BILINEAR,
            NULL,
            NULL,
            NULL
        );
        if (!e->sws_ctx) return -1;
        e->sws_src_w = src_w;
        e->sws_src_h = src_h;
        e->sws_src_fmt = src_fmt;
    }

    const uint8_t *src_slices[4] = {src_data, NULL, NULL, NULL};
    int src_strides[4] = {stride, 0, 0, 0};

    if (av_frame_make_writable(e->sw_nv12_frame) < 0) return -1;
    sws_scale(
        e->sws_ctx,
        src_slices,
        src_strides,
        0,
        src_h,
        e->sw_nv12_frame->data,
        e->sw_nv12_frame->linesize
    );

    av_frame_unref(e->hw_nv12_frame);
    if (av_hwframe_get_buffer(e->enc_hw_frames_ctx, e->hw_nv12_frame, 0) < 0) return -1;
    if (av_hwframe_transfer_data(e->hw_nv12_frame, e->sw_nv12_frame, 0) < 0) return -1;

    return encode_vaapi_frame(
        e,
        e->hw_nv12_frame,
        pts_us,
        force_idr,
        out_data,
        out_len,
        out_is_keyframe
    );
}

int ard_enc_get_coded_width(const ArdEncoder *e) {
    return e ? e->coded_width : 0;
}

int ard_enc_get_coded_height(const ArdEncoder *e) {
    return e ? e->coded_height : 0;
}

int ard_enc_get_rotation_deg(const ArdEncoder *e) {
    return (e && e->transpose_clock) ? 270 : 0;
}

void ard_enc_destroy(ArdEncoder *e) {
    if (!e) return;
    reset_vpp(e);
    if (e->sws_ctx) sws_freeContext(e->sws_ctx);
    if (e->sw_nv12_frame) av_frame_free(&e->sw_nv12_frame);
    if (e->hw_nv12_frame) av_frame_free(&e->hw_nv12_frame);
    if (e->pkt) av_packet_free(&e->pkt);
    if (e->avctx) avcodec_free_context(&e->avctx);
    if (e->enc_hw_frames_ctx) av_buffer_unref(&e->enc_hw_frames_ctx);
    if (e->vaapi_dev_ctx) av_buffer_unref(&e->vaapi_dev_ctx);
    free(e->out_buf);
    free(e);
}
