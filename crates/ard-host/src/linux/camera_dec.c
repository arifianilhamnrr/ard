#include <errno.h>
#include <fcntl.h>
#include <linux/videodev2.h>
#include <pthread.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/ioctl.h>
#include <unistd.h>

#include <libavcodec/avcodec.h>
#include <libavutil/imgutils.h>
#include <libswscale/swscale.h>

#define ARD_CAM_OUT_W 1280
#define ARD_CAM_OUT_H 720
#define ARD_CAM_OUT_FPS 30

/* Persistent shared V4L2 MJPEG output device kept open in state=capture so
 * Android/Waydroid ExternalCameraProvider & Linux apps always see ARD Tablet
 * Camera as a ready 1280x720@30fps MJPEG webcam, even while idle or rotating. */
typedef struct ArdV4l2Device {
    int fd;
    pthread_mutex_t write_mu;
    uint8_t *standby_jpg;
    int standby_jpg_len;
} ArdV4l2Device;

typedef struct ArdLinuxCam {
    ArdV4l2Device *dev; /* borrowed, owned by Rust OnceLock */
    int rot_deg;
    int64_t frame_idx;

    AVCodecContext *dec;
    AVPacket *dec_pkt;
    AVFrame *dec_frame;

    AVCodecContext *mjpeg_enc;
    AVPacket *enc_pkt;
    AVFrame *yuv_frame;

    struct SwsContext *sws;
    int sws_w;
    int sws_h;
    enum AVPixelFormat sws_fmt;

    /* Used when rot_deg != 0 */
    uint8_t *rgb_in;
    int rgb_in_w;
    int rgb_in_h;
    uint8_t *rgb_rot;
    int rgb_rot_w;
    int rgb_rot_h;
    uint8_t *rgb_fit;
    int fit_w;
    int fit_h;
    uint8_t *rgb_canvas;
    struct SwsContext *sws_fit;
    struct SwsContext *sws_canvas_to_yuv;
} ArdLinuxCam;

static int configure_v4l2_mjpeg_output(int fd, int w, int h, int fps) {
    struct v4l2_format fmt;
    memset(&fmt, 0, sizeof(fmt));
    fmt.type = V4L2_BUF_TYPE_VIDEO_OUTPUT;
    fmt.fmt.pix.width = (uint32_t)w;
    fmt.fmt.pix.height = (uint32_t)h;
    fmt.fmt.pix.pixelformat = V4L2_PIX_FMT_MJPEG;
    fmt.fmt.pix.field = V4L2_FIELD_NONE;
    fmt.fmt.pix.bytesperline = 0;
    fmt.fmt.pix.sizeimage = (uint32_t)(w * h * 2);
    fmt.fmt.pix.colorspace = V4L2_COLORSPACE_JPEG;
    if (ioctl(fd, VIDIOC_S_FMT, &fmt) < 0) {
        fprintf(stderr, "[ard-cam] VIDIOC_S_FMT(%dx%d MJPEG) failed: %s\n", w, h, strerror(errno));
        return -1;
    }

    struct v4l2_streamparm parm;
    memset(&parm, 0, sizeof(parm));
    parm.type = V4L2_BUF_TYPE_VIDEO_OUTPUT;
    parm.parm.output.timeperframe.numerator = 1;
    parm.parm.output.timeperframe.denominator = (uint32_t)(fps > 0 ? fps : 30);
    if (ioctl(fd, VIDIOC_S_PARM, &parm) < 0) {
        fprintf(stderr, "[ard-cam] VIDIOC_S_PARM(%dfps) warning: %s\n", fps, strerror(errno));
    }
    return 0;
}

static AVCodecContext *create_mjpeg_encoder(int w, int h, int fps, int qscale) {
    const AVCodec *codec = avcodec_find_encoder(AV_CODEC_ID_MJPEG);
    if (!codec) {
        fprintf(stderr, "[ard-cam] MJPEG encoder not found in libavcodec\n");
        return NULL;
    }
    AVCodecContext *enc = avcodec_alloc_context3(codec);
    if (!enc) return NULL;
    enc->width = w;
    enc->height = h;
    enc->pix_fmt = AV_PIX_FMT_YUVJ420P;
    enc->time_base = (AVRational){1, fps > 0 ? fps : 30};
    enc->framerate = (AVRational){fps > 0 ? fps : 30, 1};
    enc->color_range = AVCOL_RANGE_JPEG;
    enc->strict_std_compliance = FF_COMPLIANCE_UNOFFICIAL;
    enc->flags |= AV_CODEC_FLAG_QSCALE;
    enc->global_quality = qscale * FF_QP2LAMBDA;
    enc->thread_count = 1;
    if (avcodec_open2(enc, codec, NULL) < 0) {
        fprintf(stderr, "[ard-cam] avcodec_open2(MJPEG) failed\n");
        avcodec_free_context(&enc);
        return NULL;
    }
    return enc;
}

static int encode_standby_jpeg(int w, int h, uint8_t **out_buf, int *out_len) {
    AVCodecContext *enc = create_mjpeg_encoder(w, h, ARD_CAM_OUT_FPS, 6);
    if (!enc) return -1;

    AVFrame *f = av_frame_alloc();
    AVPacket *pkt = av_packet_alloc();
    if (!f || !pkt) {
        if (f) av_frame_free(&f);
        if (pkt) av_packet_free(&pkt);
        avcodec_free_context(&enc);
        return -1;
    }

    f->format = AV_PIX_FMT_YUVJ420P;
    f->width = w;
    f->height = h;
    f->color_range = AVCOL_RANGE_JPEG;
    if (av_frame_get_buffer(f, 32) < 0) {
        av_frame_free(&f);
        av_packet_free(&pkt);
        avcodec_free_context(&enc);
        return -1;
    }

    /* Clean dark slate standby canvas (#101622) with subtle centered ring */
    int cx = w / 2;
    int cy = h / 2;
    for (int y = 0; y < h; y++) {
        uint8_t *row = f->data[0] + y * f->linesize[0];
        for (int x = 0; x < w; x++) {
            int dx = x - cx;
            int dy = y - cy;
            int d2 = dx * dx + dy * dy;
            if (d2 >= 42 * 42 && d2 <= 48 * 48) {
                row[x] = 96;
            } else if (d2 <= 10 * 10) {
                row[x] = 140;
            } else {
                row[x] = 22;
            }
        }
    }
    for (int y = 0; y < h / 2; y++) {
        memset(f->data[1] + y * f->linesize[1], 134, (size_t)(w / 2));
        memset(f->data[2] + y * f->linesize[2], 124, (size_t)(w / 2));
    }

    f->pts = 0;
    f->quality = enc->global_quality;

    int ok = -1;
    int sret = avcodec_send_frame(enc, f);
    if (sret >= 0) {
        int rret = avcodec_receive_packet(enc, pkt);
        if (rret == AVERROR(EAGAIN)) {
            avcodec_send_frame(enc, NULL);
            rret = avcodec_receive_packet(enc, pkt);
        }
        if (rret == 0 && pkt->size > 0) {
            uint8_t *copy = (uint8_t *)malloc((size_t)pkt->size);
            if (copy) {
                memcpy(copy, pkt->data, (size_t)pkt->size);
                *out_buf = copy;
                *out_len = pkt->size;
                ok = 0;
            }
            av_packet_unref(pkt);
        } else {
            fprintf(stderr, "[ard-cam] standby MJPEG receive_packet failed: %d\n", rret);
        }
    } else {
        fprintf(stderr, "[ard-cam] standby MJPEG send_frame failed: %d\n", sret);
    }

    av_frame_free(&f);
    av_packet_free(&pkt);
    avcodec_free_context(&enc);
    return ok;
}

ArdV4l2Device *ard_cam_v4l2_dev_open(const char *dev_path) {
    if (!dev_path) return NULL;
    int fd = open(dev_path, O_RDWR);
    if (fd < 0) {
        fprintf(stderr, "[ard-cam] Could not open %s: %s\n", dev_path, strerror(errno));
        return NULL;
    }

    if (configure_v4l2_mjpeg_output(fd, ARD_CAM_OUT_W, ARD_CAM_OUT_H, ARD_CAM_OUT_FPS) != 0) {
        close(fd);
        return NULL;
    }

    uint8_t *jpg = NULL;
    int jpg_len = 0;
    if (encode_standby_jpeg(ARD_CAM_OUT_W, ARD_CAM_OUT_H, &jpg, &jpg_len) != 0) {
        close(fd);
        return NULL;
    }

    ArdV4l2Device *dev = (ArdV4l2Device *)calloc(1, sizeof(ArdV4l2Device));
    if (!dev) {
        free(jpg);
        close(fd);
        return NULL;
    }
    dev->fd = fd;
    pthread_mutex_init(&dev->write_mu, NULL);
    dev->standby_jpg = jpg;
    dev->standby_jpg_len = jpg_len;

    /* Immediately push 1 standby JPEG so v4l2loopback enters state=capture */
    ssize_t w = write(dev->fd, dev->standby_jpg, (size_t)dev->standby_jpg_len);
    if (w != dev->standby_jpg_len) {
        fprintf(stderr, "[ard-cam] Initial standby write returned %zd (%s)\n", w, strerror(errno));
    }
    return dev;
}

int ard_cam_v4l2_dev_push_standby(ArdV4l2Device *dev) {
    if (!dev || dev->fd < 0 || !dev->standby_jpg || dev->standby_jpg_len <= 0) return -1;
    pthread_mutex_lock(&dev->write_mu);
    ssize_t w = write(dev->fd, dev->standby_jpg, (size_t)dev->standby_jpg_len);
    pthread_mutex_unlock(&dev->write_mu);
    return (w == dev->standby_jpg_len) ? 0 : -1;
}

static int write_jpeg_to_dev(ArdV4l2Device *dev, const uint8_t *data, int len) {
    if (!dev || dev->fd < 0 || !data || len <= 0) return -1;
    pthread_mutex_lock(&dev->write_mu);
    ssize_t w = write(dev->fd, data, (size_t)len);
    pthread_mutex_unlock(&dev->write_mu);
    return (w == len) ? 0 : -1;
}

ArdLinuxCam *ard_cam_v4l2_session_open(ArdV4l2Device *dev, int rot_deg) {
    if (!dev) return NULL;
    rot_deg = ((rot_deg % 360) + 360) % 360;

    const AVCodec *codec = avcodec_find_decoder(AV_CODEC_ID_H264);
    if (!codec) {
        fprintf(stderr, "[ard-cam] H.264 decoder not found in libavcodec\n");
        return NULL;
    }
    AVCodecContext *dec = avcodec_alloc_context3(codec);
    if (!dec) return NULL;
    dec->thread_count = 2;
    dec->flags |= AV_CODEC_FLAG_LOW_DELAY;
    if (avcodec_open2(dec, codec, NULL) < 0) {
        fprintf(stderr, "[ard-cam] avcodec_open2(H264) failed\n");
        avcodec_free_context(&dec);
        return NULL;
    }

    AVCodecContext *mjpeg_enc = create_mjpeg_encoder(ARD_CAM_OUT_W, ARD_CAM_OUT_H, ARD_CAM_OUT_FPS, 4);
    if (!mjpeg_enc) {
        avcodec_free_context(&dec);
        return NULL;
    }

    ArdLinuxCam *c = (ArdLinuxCam *)calloc(1, sizeof(ArdLinuxCam));
    if (!c) {
        avcodec_free_context(&mjpeg_enc);
        avcodec_free_context(&dec);
        return NULL;
    }
    c->dev = dev;
    c->rot_deg = rot_deg;
    c->dec = dec;
    c->dec_pkt = av_packet_alloc();
    c->dec_frame = av_frame_alloc();
    c->mjpeg_enc = mjpeg_enc;
    c->enc_pkt = av_packet_alloc();
    c->yuv_frame = av_frame_alloc();

    if (!c->dec_pkt || !c->dec_frame || !c->enc_pkt || !c->yuv_frame) {
        goto fail;
    }

    c->yuv_frame->format = AV_PIX_FMT_YUVJ420P;
    c->yuv_frame->width = ARD_CAM_OUT_W;
    c->yuv_frame->height = ARD_CAM_OUT_H;
    c->yuv_frame->color_range = AVCOL_RANGE_JPEG;
    if (av_frame_get_buffer(c->yuv_frame, 32) < 0) {
        goto fail;
    }

    if (rot_deg != 0) {
        c->rgb_canvas = (uint8_t *)malloc((size_t)(ARD_CAM_OUT_W * ARD_CAM_OUT_H * 3));
        if (!c->rgb_canvas) goto fail;
        /* Dark pillarbox background #101622 */
        for (int i = 0; i < ARD_CAM_OUT_W * ARD_CAM_OUT_H; i++) {
            c->rgb_canvas[i * 3 + 0] = 16;
            c->rgb_canvas[i * 3 + 1] = 22;
            c->rgb_canvas[i * 3 + 2] = 34;
        }
        c->sws_canvas_to_yuv = sws_getContext(
            ARD_CAM_OUT_W, ARD_CAM_OUT_H, AV_PIX_FMT_RGB24,
            ARD_CAM_OUT_W, ARD_CAM_OUT_H, AV_PIX_FMT_YUVJ420P,
            SWS_FAST_BILINEAR, NULL, NULL, NULL
        );
        if (!c->sws_canvas_to_yuv) goto fail;
    }

    return c;

fail:
    if (c->sws_canvas_to_yuv) sws_freeContext(c->sws_canvas_to_yuv);
    if (c->rgb_canvas) free(c->rgb_canvas);
    if (c->yuv_frame) av_frame_free(&c->yuv_frame);
    if (c->enc_pkt) av_packet_free(&c->enc_pkt);
    if (c->dec_frame) av_frame_free(&c->dec_frame);
    if (c->dec_pkt) av_packet_free(&c->dec_pkt);
    if (c->mjpeg_enc) avcodec_free_context(&c->mjpeg_enc);
    if (c->dec) avcodec_free_context(&c->dec);
    free(c);
    return NULL;
}

static void rotate_rgb24(const uint8_t *src, int sw, int sh, uint8_t *dst, int deg) {
    if (deg == 90) {
        int dw = sh;
        for (int y = 0; y < sh; y++) {
            for (int x = 0; x < sw; x++) {
                int s = (y * sw + x) * 3;
                int d = (x * dw + (sh - 1 - y)) * 3;
                dst[d] = src[s];
                dst[d + 1] = src[s + 1];
                dst[d + 2] = src[s + 2];
            }
        }
    } else if (deg == 270) {
        int dw = sh;
        for (int y = 0; y < sh; y++) {
            for (int x = 0; x < sw; x++) {
                int s = (y * sw + x) * 3;
                int d = ((sw - 1 - x) * dw + y) * 3;
                dst[d] = src[s];
                dst[d + 1] = src[s + 1];
                dst[d + 2] = src[s + 2];
            }
        }
    } else if (deg == 180) {
        int total = sw * sh;
        for (int i = 0; i < total; i++) {
            int s = i * 3;
            int d = (total - 1 - i) * 3;
            dst[d] = src[s];
            dst[d + 1] = src[s + 1];
            dst[d + 2] = src[s + 2];
        }
    }
}

static int ensure_rotate_buffers(ArdLinuxCam *c, int fw, int fh, enum AVPixelFormat ffmt) {
    if (c->sws && c->sws_w == fw && c->sws_h == fh && c->sws_fmt == ffmt) {
        return 0;
    }
    if (c->sws) sws_freeContext(c->sws);
    if (c->sws_fit) sws_freeContext(c->sws_fit);
    free(c->rgb_in);
    free(c->rgb_rot);
    free(c->rgb_fit);
    c->sws = NULL;
    c->sws_fit = NULL;
    c->rgb_in = NULL;
    c->rgb_rot = NULL;
    c->rgb_fit = NULL;

    int swap_wh = (c->rot_deg == 90 || c->rot_deg == 270);
    int rw = swap_wh ? fh : fw;
    int rh = swap_wh ? fw : fh;

    /* Aspect-preserving fit inside 1280x720 */
    int fit_w = ARD_CAM_OUT_W;
    int fit_h = ARD_CAM_OUT_H;
    if ((int64_t)rw * ARD_CAM_OUT_H > (int64_t)ARD_CAM_OUT_W * rh) {
        fit_w = ARD_CAM_OUT_W;
        fit_h = (int)(((int64_t)ARD_CAM_OUT_W * rh) / rw) & ~1;
        if (fit_h < 2) fit_h = 2;
    } else {
        fit_h = ARD_CAM_OUT_H;
        fit_w = (int)(((int64_t)ARD_CAM_OUT_H * rw) / rh) & ~1;
        if (fit_w < 2) fit_w = 2;
    }

    c->rgb_in = (uint8_t *)malloc((size_t)(fw * fh * 3));
    c->rgb_rot = (uint8_t *)malloc((size_t)(rw * rh * 3));
    c->rgb_fit = (uint8_t *)malloc((size_t)(fit_w * fit_h * 3));
    if (!c->rgb_in || !c->rgb_rot || !c->rgb_fit) return -1;

    c->sws = sws_getContext(
        fw, fh, ffmt,
        fw, fh, AV_PIX_FMT_RGB24,
        SWS_FAST_BILINEAR, NULL, NULL, NULL
    );
    c->sws_fit = sws_getContext(
        rw, rh, AV_PIX_FMT_RGB24,
        fit_w, fit_h, AV_PIX_FMT_RGB24,
        SWS_FAST_BILINEAR, NULL, NULL, NULL
    );
    if (!c->sws || !c->sws_fit) return -1;

    c->rgb_in_w = fw;
    c->rgb_in_h = fh;
    c->rgb_rot_w = rw;
    c->rgb_rot_h = rh;
    c->fit_w = fit_w;
    c->fit_h = fit_h;
    c->sws_w = fw;
    c->sws_h = fh;
    c->sws_fmt = ffmt;
    return 0;
}

int ard_cam_v4l2_push_h264(ArdLinuxCam *c, const uint8_t *data, int len) {
    if (!c || !data || len <= 0) return -1;

    c->dec_pkt->data = (uint8_t *)data;
    c->dec_pkt->size = len;
    if (avcodec_send_packet(c->dec, c->dec_pkt) < 0) return -1;

    int pushed = 0;
    while (avcodec_receive_frame(c->dec, c->dec_frame) == 0) {
        int fw = c->dec_frame->width;
        int fh = c->dec_frame->height;
        enum AVPixelFormat ffmt = (enum AVPixelFormat)c->dec_frame->format;
        if (fw <= 0 || fh <= 0) continue;

        if (av_frame_make_writable(c->yuv_frame) < 0) continue;

        if (c->rot_deg == 0) {
            if (!c->sws || c->sws_w != fw || c->sws_h != fh || c->sws_fmt != ffmt) {
                if (c->sws) sws_freeContext(c->sws);
                c->sws = sws_getContext(
                    fw, fh, ffmt,
                    ARD_CAM_OUT_W, ARD_CAM_OUT_H, AV_PIX_FMT_YUVJ420P,
                    SWS_FAST_BILINEAR, NULL, NULL, NULL
                );
                c->sws_w = fw;
                c->sws_h = fh;
                c->sws_fmt = ffmt;
            }
            if (!c->sws) continue;
            sws_scale(
                c->sws,
                (const uint8_t *const *)c->dec_frame->data,
                c->dec_frame->linesize,
                0, fh,
                c->yuv_frame->data,
                c->yuv_frame->linesize
            );
        } else {
            if (ensure_rotate_buffers(c, fw, fh, ffmt) != 0) continue;

            uint8_t *rgb_in_planes[1] = { c->rgb_in };
            int rgb_in_stride[1] = { fw * 3 };
            sws_scale(
                c->sws,
                (const uint8_t *const *)c->dec_frame->data,
                c->dec_frame->linesize,
                0, fh,
                rgb_in_planes, rgb_in_stride
            );

            rotate_rgb24(c->rgb_in, fw, fh, c->rgb_rot, c->rot_deg);

            const uint8_t *rot_planes[1] = { c->rgb_rot };
            int rot_stride[1] = { c->rgb_rot_w * 3 };
            uint8_t *fit_planes[1] = { c->rgb_fit };
            int fit_stride[1] = { c->fit_w * 3 };
            sws_scale(
                c->sws_fit,
                rot_planes, rot_stride,
                0, c->rgb_rot_h,
                fit_planes, fit_stride
            );

            int pad_x = (ARD_CAM_OUT_W - c->fit_w) / 2;
            int pad_y = (ARD_CAM_OUT_H - c->fit_h) / 2;
            for (int y = 0; y < c->fit_h; y++) {
                memcpy(
                    c->rgb_canvas + ((pad_y + y) * ARD_CAM_OUT_W + pad_x) * 3,
                    c->rgb_fit + y * c->fit_w * 3,
                    (size_t)(c->fit_w * 3)
                );
            }

            const uint8_t *canvas_planes[1] = { c->rgb_canvas };
            int canvas_stride[1] = { ARD_CAM_OUT_W * 3 };
            sws_scale(
                c->sws_canvas_to_yuv,
                canvas_planes, canvas_stride,
                0, ARD_CAM_OUT_H,
                c->yuv_frame->data,
                c->yuv_frame->linesize
            );
        }

        c->yuv_frame->pts = c->frame_idx++;
        c->yuv_frame->quality = c->mjpeg_enc->global_quality;
        if (avcodec_send_frame(c->mjpeg_enc, c->yuv_frame) >= 0) {
            while (avcodec_receive_packet(c->mjpeg_enc, c->enc_pkt) == 0) {
                if (write_jpeg_to_dev(c->dev, c->enc_pkt->data, c->enc_pkt->size) == 0) {
                    pushed++;
                }
                av_packet_unref(c->enc_pkt);
            }
        }
    }
    return pushed;
}

void ard_cam_v4l2_session_close(ArdLinuxCam *c) {
    if (!c) return;
    if (c->sws_canvas_to_yuv) sws_freeContext(c->sws_canvas_to_yuv);
    if (c->sws_fit) sws_freeContext(c->sws_fit);
    if (c->sws) sws_freeContext(c->sws);
    free(c->rgb_canvas);
    free(c->rgb_fit);
    free(c->rgb_rot);
    free(c->rgb_in);
    if (c->yuv_frame) av_frame_free(&c->yuv_frame);
    if (c->enc_pkt) av_packet_free(&c->enc_pkt);
    if (c->dec_frame) av_frame_free(&c->dec_frame);
    if (c->dec_pkt) av_packet_free(&c->dec_pkt);
    if (c->mjpeg_enc) avcodec_free_context(&c->mjpeg_enc);
    if (c->dec) avcodec_free_context(&c->dec);
    free(c);
}
