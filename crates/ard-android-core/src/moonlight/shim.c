/*
 * Flattens the moonlight-common-c structs and callbacks into plain functions, so the Rust side
 * never has to mirror C struct layouts.
 *
 * SPDX-License-Identifier: GPL-3.0-or-later
 */
#include <Limelight.h>

#include <arpa/inet.h>
#include <stdarg.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>

/* Implemented in Rust (mod.rs). */
extern void ard_ml_on_log(const char* message);
extern void ard_ml_on_stage(const char* name, int failed, int error);
extern void ard_ml_on_connected(void);
extern void ard_ml_on_terminated(int error);
extern void ard_ml_on_connection_quality(int status);
extern int ard_ml_on_video_setup(int format, int width, int height, int fps);
extern int ard_ml_on_video_frame(const unsigned char* data, int length, int isIdr, unsigned long long ptsUs);
extern int ard_ml_on_audio_setup(int sampleRate, int channels, int streams, int coupledStreams,
                                 int samplesPerFrame, const unsigned char* mapping);
extern void ard_ml_on_audio_packet(const unsigned char* data, int length);

static unsigned char* s_frame;
static int s_frameCapacity;

static void logMessage(const char* format, ...) {
    char buffer[512];
    va_list args;
    va_start(args, format);
    vsnprintf(buffer, sizeof(buffer), format, args);
    va_end(args);
    ard_ml_on_log(buffer);
}

static void stageStarting(int stage) {
    ard_ml_on_stage(LiGetStageName(stage), 0, 0);
}

static void stageFailed(int stage, int errorCode) {
    ard_ml_on_stage(LiGetStageName(stage), 1, errorCode);
}

static int videoSetup(int videoFormat, int width, int height, int redrawRate, void* context, int drFlags) {
    (void)context;
    (void)drFlags;
    return ard_ml_on_video_setup(videoFormat, width, height, redrawRate);
}

/* The decoder wants one contiguous Annex B buffer; the library hands us a chain. */
static int submitDecodeUnit(PDECODE_UNIT unit) {
    if (unit->fullLength > s_frameCapacity) {
        unsigned char* grown = realloc(s_frame, (size_t)unit->fullLength);
        if (grown == NULL) {
            return DR_NEED_IDR;
        }
        s_frame = grown;
        s_frameCapacity = unit->fullLength;
    }
    int offset = 0;
    for (PLENTRY entry = unit->bufferList; entry != NULL; entry = entry->next) {
        memcpy(s_frame + offset, entry->data, (size_t)entry->length);
        offset += entry->length;
    }
    return ard_ml_on_video_frame(s_frame, offset, unit->frameType == FRAME_TYPE_IDR,
                                 unit->presentationTimeUs) ? DR_OK : DR_NEED_IDR;
}

static void videoCleanup(void) {
    free(s_frame);
    s_frame = NULL;
    s_frameCapacity = 0;
}

static int audioInit(int audioConfiguration, const POPUS_MULTISTREAM_CONFIGURATION opus, void* context, int arFlags) {
    (void)audioConfiguration;
    (void)context;
    (void)arFlags;
    return ard_ml_on_audio_setup(opus->sampleRate, opus->channelCount, opus->streams, opus->coupledStreams,
                                 opus->samplesPerFrame, opus->mapping);
}

static void audioSample(char* data, int length) {
    /* A NULL/zero sample marks a lost packet; the decoder simply skips it. */
    if (data != NULL && length > 0) {
        ard_ml_on_audio_packet((const unsigned char*)data, length);
    }
}

int ard_ml_start(const char* address, const char* appVersion, const char* gfeVersion, const char* rtspUrl,
                 int codecModeSupport, int width, int height, int fps, int bitrateKbps, int videoFormats,
                 int audioChannels, const unsigned char* riKey, int riKeyId) {
    SERVER_INFORMATION server;
    LiInitializeServerInformation(&server);
    server.address = address;
    server.serverInfoAppVersion = appVersion;
    server.serverInfoGfeVersion = gfeVersion;
    server.rtspSessionUrl = rtspUrl;
    server.serverCodecModeSupport = codecModeSupport;

    STREAM_CONFIGURATION config;
    LiInitializeStreamConfiguration(&config);
    config.width = width;
    config.height = height;
    config.fps = fps;
    config.bitrate = bitrateKbps;
    config.packetSize = 1392;
    config.streamingRemotely = STREAM_CFG_AUTO;
    config.audioConfiguration = audioChannels == 6 ? AUDIO_CONFIGURATION_51_SURROUND
                              : audioChannels == 8 ? AUDIO_CONFIGURATION_71_SURROUND
                              : AUDIO_CONFIGURATION_STEREO;
    config.supportedVideoFormats = videoFormats;
    config.clientRefreshRateX100 = fps * 100;
    config.colorSpace = COLORSPACE_REC_709;
    config.encryptionFlags = ENCFLG_AUDIO;
    memcpy(config.remoteInputAesKey, riKey, 16);
    uint32_t idBigEndian = htonl((uint32_t)riKeyId);
    memcpy(config.remoteInputAesIv, &idBigEndian, sizeof(idBigEndian));

    CONNECTION_LISTENER_CALLBACKS connection;
    LiInitializeConnectionCallbacks(&connection);
    connection.stageStarting = stageStarting;
    connection.stageFailed = stageFailed;
    connection.connectionStarted = ard_ml_on_connected;
    connection.connectionTerminated = ard_ml_on_terminated;
    connection.connectionStatusUpdate = ard_ml_on_connection_quality;

    DECODER_RENDERER_CALLBACKS video;
    LiInitializeVideoCallbacks(&video);
    video.setup = videoSetup;
    video.submitDecodeUnit = submitDecodeUnit;
    video.cleanup = videoCleanup;

    AUDIO_RENDERER_CALLBACKS audio;
    LiInitializeAudioCallbacks(&audio);
    audio.init = audioInit;
    audio.decodeAndPlaySample = audioSample;
    audio.capabilities = CAPABILITY_SUPPORTS_ARBITRARY_AUDIO_DURATION;

    LiSetLoggingCallback(logMessage);
    return LiStartConnection(&server, &config, &connection, &video, &audio, NULL, 0, NULL, 0);
}
