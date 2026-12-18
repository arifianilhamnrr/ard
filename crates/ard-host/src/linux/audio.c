#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>

#include <opus/opus_multistream.h>
#include <pulse/error.h>
#include <pulse/simple.h>

#define ARD_AUDIO_RATE 48000
#define ARD_AUDIO_FRAME_SAMPLES 480 /* 10ms @ 48kHz */

typedef struct {
    pa_simple *pa;
    OpusMSEncoder *enc;
    int channels;
    int16_t *pcm_buf;
    size_t pcm_bytes;
} ArdAudioCap;

ArdAudioCap *ard_audio_open(const char *source_name, int channels, int bitrate_kbps) {
    if (channels != 2 && channels != 6 && channels != 8) {
        channels = 2;
    }

    ArdAudioCap *cap = (ArdAudioCap *)calloc(1, sizeof(ArdAudioCap));
    if (!cap) return NULL;
    cap->channels = channels;

    /* Use Vorbis / Opus Mapping Family 1 channel order directly in PulseAudio/PipeWire */
    pa_channel_map cmap;
    pa_channel_map_init(&cmap);
    cmap.channels = (uint8_t)channels;
    if (channels == 2) {
        cmap.map[0] = PA_CHANNEL_POSITION_FRONT_LEFT;
        cmap.map[1] = PA_CHANNEL_POSITION_FRONT_RIGHT;
    } else if (channels == 6) {
        /* Vorbis 5.1: FL, FC, FR, RL, RR, LFE */
        cmap.map[0] = PA_CHANNEL_POSITION_FRONT_LEFT;
        cmap.map[1] = PA_CHANNEL_POSITION_FRONT_CENTER;
        cmap.map[2] = PA_CHANNEL_POSITION_FRONT_RIGHT;
        cmap.map[3] = PA_CHANNEL_POSITION_REAR_LEFT;
        cmap.map[4] = PA_CHANNEL_POSITION_REAR_RIGHT;
        cmap.map[5] = PA_CHANNEL_POSITION_LFE;
    } else {
        /* Vorbis 7.1: FL, FC, FR, SL, SR, RL, RR, LFE */
        cmap.map[0] = PA_CHANNEL_POSITION_FRONT_LEFT;
        cmap.map[1] = PA_CHANNEL_POSITION_FRONT_CENTER;
        cmap.map[2] = PA_CHANNEL_POSITION_FRONT_RIGHT;
        cmap.map[3] = PA_CHANNEL_POSITION_SIDE_LEFT;
        cmap.map[4] = PA_CHANNEL_POSITION_SIDE_RIGHT;
        cmap.map[5] = PA_CHANNEL_POSITION_REAR_LEFT;
        cmap.map[6] = PA_CHANNEL_POSITION_REAR_RIGHT;
        cmap.map[7] = PA_CHANNEL_POSITION_LFE;
    }

    pa_sample_spec ss = {
        .format = PA_SAMPLE_S16LE,
        .rate = ARD_AUDIO_RATE,
        .channels = (uint8_t)channels,
    };

    cap->pcm_bytes = (size_t)ARD_AUDIO_FRAME_SAMPLES * (size_t)channels * sizeof(int16_t);
    pa_buffer_attr attr = {
        .maxlength = (uint32_t)(cap->pcm_bytes * 4),
        .tlength = (uint32_t)-1,
        .prebuf = (uint32_t)-1,
        .minreq = (uint32_t)-1,
        .fragsize = (uint32_t)cap->pcm_bytes,
    };

    int pa_err = 0;
    cap->pa = pa_simple_new(
        NULL,
        "ARD Host",
        PA_STREAM_RECORD,
        (source_name && source_name[0]) ? source_name : NULL,
        "ARD Low-Latency Audio",
        &ss,
        &cmap,
        &attr,
        &pa_err
    );
    if (!cap->pa) {
        fprintf(stderr, "[ard-audio] pa_simple_new failed: %s\n", pa_strerror(pa_err));
        free(cap);
        return NULL;
    }

    int streams = 1;
    int coupled = 1;
    unsigned char mapping[8] = {0, 1, 0, 0, 0, 0, 0, 0};
    if (channels == 6) {
        streams = 4;
        coupled = 2;
        unsigned char m6[6] = {0, 4, 1, 2, 3, 5};
        memcpy(mapping, m6, 6);
    } else if (channels == 8) {
        streams = 5;
        coupled = 3;
        unsigned char m8[8] = {0, 6, 1, 2, 3, 4, 5, 7};
        memcpy(mapping, m8, 8);
    }

    int opus_err = OPUS_OK;
    cap->enc = opus_multistream_encoder_create(
        ARD_AUDIO_RATE,
        channels,
        streams,
        coupled,
        mapping,
        OPUS_APPLICATION_RESTRICTED_LOWDELAY,
        &opus_err
    );
    if (!cap->enc || opus_err != OPUS_OK) {
        fprintf(stderr, "[ard-audio] opus_multistream_encoder_create failed: %d\n", opus_err);
        pa_simple_free(cap->pa);
        free(cap);
        return NULL;
    }

    opus_multistream_encoder_ctl(cap->enc, OPUS_SET_BITRATE((opus_int32)bitrate_kbps * 1000));
    opus_multistream_encoder_ctl(cap->enc, OPUS_SET_COMPLEXITY(5));
    opus_multistream_encoder_ctl(cap->enc, OPUS_SET_SIGNAL(OPUS_SIGNAL_MUSIC));

    cap->pcm_buf = (int16_t *)malloc(cap->pcm_bytes);
    if (!cap->pcm_buf) {
        opus_multistream_encoder_destroy(cap->enc);
        pa_simple_free(cap->pa);
        free(cap);
        return NULL;
    }

    return cap;
}

int ard_audio_read_opus(ArdAudioCap *cap, uint8_t *out_buf, int out_cap) {
    if (!cap || !cap->pa || !cap->enc || !out_buf || out_cap <= 0) return -1;

    int pa_err = 0;
    if (pa_simple_read(cap->pa, cap->pcm_buf, cap->pcm_bytes, &pa_err) < 0) {
        return -1;
    }

    int encoded = opus_multistream_encode(
        cap->enc,
        cap->pcm_buf,
        ARD_AUDIO_FRAME_SAMPLES,
        out_buf,
        out_cap
    );
    return encoded;
}

void ard_audio_close(ArdAudioCap *cap) {
    if (!cap) return;
    if (cap->enc) opus_multistream_encoder_destroy(cap->enc);
    if (cap->pa) pa_simple_free(cap->pa);
    free(cap->pcm_buf);
    free(cap);
}

/* ---- Virtual Microphone Playback Feeder (writes tablet PCM16 into ard_mic_sink) ---- */

typedef struct {
    pa_simple *pa;
} ArdMicOut;

ArdMicOut *ard_mic_open(const char *sink_name, int sample_rate, int channels) {
    if (sample_rate < 8000 || sample_rate > 96000) sample_rate = 48000;
    if (channels < 1 || channels > 2) channels = 1;

    pa_sample_spec ss = {
        .format = PA_SAMPLE_S16LE,
        .rate = (uint32_t)sample_rate,
        .channels = (uint8_t)channels,
    };

    /* 20ms target latency buffer */
    uint32_t frame_bytes = (uint32_t)((sample_rate / 100) * channels * 2);
    pa_buffer_attr attr = {
        .maxlength = frame_bytes * 6,
        .tlength = frame_bytes * 2,
        .prebuf = frame_bytes,
        .minreq = frame_bytes,
        .fragsize = (uint32_t)-1,
    };

    int pa_err = 0;
    pa_simple *pa = pa_simple_new(
        NULL,
        "ARD Host Mic",
        PA_STREAM_PLAYBACK,
        (sink_name && sink_name[0]) ? sink_name : NULL,
        "ARD Tablet Microphone",
        &ss,
        NULL,
        &attr,
        &pa_err
    );
    if (!pa) {
        fprintf(stderr, "[ard-mic] pa_simple_new('%s') failed: %s\n",
                sink_name ? sink_name : "default", pa_strerror(pa_err));
        return NULL;
    }

    ArdMicOut *m = (ArdMicOut *)calloc(1, sizeof(ArdMicOut));
    if (!m) {
        pa_simple_free(pa);
        return NULL;
    }
    m->pa = pa;
    return m;
}

int ard_mic_write(ArdMicOut *m, const uint8_t *pcm, int len) {
    if (!m || !m->pa || !pcm || len <= 0) return -1;
    int pa_err = 0;
    if (pa_simple_write(m->pa, pcm, (size_t)len, &pa_err) < 0) {
        return -1;
    }
    return 0;
}

void ard_mic_close(ArdMicOut *m) {
    if (!m) return;
    if (m->pa) pa_simple_free(m->pa);
    free(m);
}
