#include <errno.h>
#include <fcntl.h>
#include <linux/videodev2.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/ioctl.h>
#include <unistd.h>

#include <libavcodec/avcodec.h>
#include <libavutil/imgutils.h>
#include <libswscale/swscale.h>

typedef struct ArdLinuxCam {
    int v4l_fd;
    int out_w;
    int out_h;
    int rot_deg;

    AVCodecContext *dec;
    AVPacket *pkt;
    AVFrame *frame;
    struct SwsContext *sws;
    int sws_w;
    int sws_h;
    enum AVPixelFormat sws_fmt;

    uint8_t *rgb_buf;
    uint8_t *rot_buf;
    uint8_t *yuyv_buf;
    int yuyv_size;
    struct SwsContext *rot_to_yuyv;
} ArdLinuxCam;

static int configure_v4l2_output(int fd, int w, int h) {
    struct v4l2_format fmt;
    memset(&fmt, 0, sizeof(fmt));
    fmt.type = V4L2_BUF_TYPE_VIDEO_OUTPUT;
    fmt.fmt.pix.width = (uint32_t)w;
    fmt.fmt.pix.height = (uint32_t)h;
    fmt.fmt.pix.pixelformat = V4L2_PIX_FMT_YUYV;
    fmt.fmt.pix.field = V4L2_FIELD_NONE;
    fmt.fmt.pix.bytesperline = (uint32_t)(w * 2);
    fmt.fmt.pix.sizeimage = (uint32_t)(w * h * 2);
    fmt.fmt.pix.colorspace = V4L2_COLORSPACE_REC709;
    if (ioctl(fd, VIDIOC_S_FMT, &fmt) < 0) {
        fprintf(stderr, "[ard-cam] VIDIOC_S_FMT(%dx%d YUYV) failed: %s\n", w, h, strerror(errno));
        return -1;
    }
    return 0;
}

ArdLinuxCam *ard_cam_v4l2_open(const char *dev_path, int width, int height, int rot_deg) {
    if (!dev_path || width <= 0 || height <= 0) return NULL;
    rot_deg = ((rot_deg % 360) + 360) % 360;
    int swap_wh = (rot_deg == 90 || rot_deg == 270);
    int out_w = swap_wh ? height : width;
    int out_h = swap_wh ? width : height;

    int fd = open(dev_path, O_WRONLY);
    if (fd < 0) {
        fprintf(stderr, "[ard-cam] Could not open %s: %s\n", dev_path, strerror(errno));
        return NULL;
    }

    if (configure_v4l2_output(fd, out_w, out_h) != 0) {
        close(fd);
        return NULL;
    }

    const AVCodec *codec = avcodec_find_decoder(AV_CODEC_ID_H264);
    if (!codec) {
        fprintf(stderr, "[ard-cam] H.264 decoder not found in libavcodec\n");
        close(fd);
        return NULL;
    }

    AVCodecContext *dec = avcodec_alloc_context3(codec);
    if (!dec) {
        close(fd);
        return NULL;
    }
    dec->thread_count = 2;
    dec->flags |= AV_CODEC_FLAG_LOW_DELAY;
    if (avcodec_open2(dec, codec, NULL) < 0) {
        fprintf(stderr, "[ard-cam] avcodec_open2(H264) failed\n");
        avcodec_free_context(&dec);
        close(fd);
        return NULL;
    }

    ArdLinuxCam *c = (ArdLinuxCam *)calloc(1, sizeof(ArdLinuxCam));
    if (!c) {
        avcodec_free_context(&dec);
        close(fd);
        return NULL;
    }
    c->v4l_fd = fd;
    c->out_w = out_w;
    c->out_h = out_h;
    c->rot_deg = rot_deg;
    c->dec = dec;
    c->pkt = av_packet_alloc();
    c->frame = av_frame_alloc();
    c->yuyv_size = out_w * out_h * 2;
    c->yuyv_buf = (uint8_t *)malloc((size_t)c->yuyv_size);
    if (!c->pkt || !c->frame || !c->yuyv_buf) {
        if (c->yuyv_buf) free(c->yuyv_buf);
        if (c->frame) av_frame_free(&c->frame);
        if (c->pkt) av_packet_free(&c->pkt);
        avcodec_free_context(&c->dec);
        close(fd);
        free(c);
        return NULL;
    }

    if (rot_deg != 0) {
        c->rgb_buf = (uint8_t *)malloc((size_t)(width * height * 3));
        c->rot_buf = (uint8_t *)malloc((size_t)(out_w * out_h * 3));
        c->rot_to_yuyv = sws_getContext(
            out_w, out_h, AV_PIX_FMT_RGB24,
            out_w, out_h, AV_PIX_FMT_YUYV422,
            SWS_FAST_BILINEAR, NULL, NULL, NULL
        );
    }

    return c;
}

static void rotate_rgb24(const uint8_t *src, int sw, int sh, uint8_t *dst, int deg) {
    if (deg == 90) {
        /* 90 deg CW: (x, y) -> (sh - 1 - y, x) */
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
        /* 270 deg CW (90 CCW): (x, y) -> (y, sw - 1 - x) */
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

int ard_cam_v4l2_push_h264(ArdLinuxCam *c, const uint8_t *data, int len) {
    if (!c || !data || len <= 0) return -1;

    c->pkt->data = (uint8_t *)data;
    c->pkt->size = len;
    int ret = avcodec_send_packet(c->dec, c->pkt);
    if (ret < 0) return -1;

    int pushed = 0;
    while (avcodec_receive_frame(c->dec, c->frame) == 0) {
        int fw = c->frame->width;
        int fh = c->frame->height;
        enum AVPixelFormat ffmt = (enum AVPixelFormat)c->frame->format;

        if (c->rot_deg == 0) {
            if (!c->sws || c->sws_w != fw || c->sws_h != fh || c->sws_fmt != ffmt) {
                if (c->sws) sws_freeContext(c->sws);
                c->sws = sws_getContext(
                    fw, fh, ffmt,
                    c->out_w, c->out_h, AV_PIX_FMT_YUYV422,
                    SWS_FAST_BILINEAR, NULL, NULL, NULL
                );
                c->sws_w = fw;
                c->sws_h = fh;
                c->sws_fmt = ffmt;
            }
            if (!c->sws) continue;
            uint8_t *dst_planes[1] = { c->yuyv_buf };
            int dst_linesize[1] = { c->out_w * 2 };
            sws_scale(
                c->sws,
                (const uint8_t *const *)c->frame->data,
                c->frame->linesize,
                0, fh,
                dst_planes, dst_linesize
            );
        } else {
            int in_w = (c->rot_deg == 90 || c->rot_deg == 270) ? c->out_h : c->out_w;
            int in_h = (c->rot_deg == 90 || c->rot_deg == 270) ? c->out_w : c->out_h;
            if (!c->sws || c->sws_w != fw || c->sws_h != fh || c->sws_fmt != ffmt) {
                if (c->sws) sws_freeContext(c->sws);
                c->sws = sws_getContext(
                    fw, fh, ffmt,
                    in_w, in_h, AV_PIX_FMT_RGB24,
                    SWS_FAST_BILINEAR, NULL, NULL, NULL
                );
                c->sws_w = fw;
                c->sws_h = fh;
                c->sws_fmt = ffmt;
            }
            if (!c->sws || !c->rgb_buf || !c->rot_buf || !c->rot_to_yuyv) continue;
            uint8_t *rgb_planes[1] = { c->rgb_buf };
            int rgb_linesize[1] = { in_w * 3 };
            sws_scale(
                c->sws,
                (const uint8_t *const *)c->frame->data,
                c->frame->linesize,
                0, fh,
                rgb_planes, rgb_linesize
            );
            rotate_rgb24(c->rgb_buf, in_w, in_h, c->rot_buf, c->rot_deg);
            const uint8_t *rot_planes[1] = { c->rot_buf };
            int rot_linesize[1] = { c->out_w * 3 };
            uint8_t *yuyv_planes[1] = { c->yuyv_buf };
            int yuyv_linesize[1] = { c->out_w * 2 };
            sws_scale(c->rot_to_yuyv, rot_planes, rot_linesize, 0, c->out_h, yuyv_planes, yuyv_linesize);
        }

        ssize_t w = write(c->v4l_fd, c->yuyv_buf, (size_t)c->yuyv_size);
        if (w == c->yuyv_size) {
            pushed++;
        }
    }
    return pushed;
}

void ard_cam_v4l2_close(ArdLinuxCam *c) {
    if (!c) return;
    if (c->rot_to_yuyv) sws_freeContext(c->rot_to_yuyv);
    if (c->sws) sws_freeContext(c->sws);
    if (c->rgb_buf) free(c->rgb_buf);
    if (c->rot_buf) free(c->rot_buf);
    if (c->yuyv_buf) free(c->yuyv_buf);
    if (c->frame) av_frame_free(&c->frame);
    if (c->pkt) av_packet_free(&c->pkt);
    if (c->dec) avcodec_free_context(&c->dec);
    if (c->v4l_fd >= 0) close(c->v4l_fd);
    free(c);
}
