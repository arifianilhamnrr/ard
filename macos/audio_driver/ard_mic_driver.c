/*
 * ARDMic.driver — Native macOS CoreAudio AudioServerPlugIn Virtual Microphone
 * Exposes a universal 48kHz mono Float32 virtual microphone ("ARD Tablet Mic")
 * with an internal lock-free loopback ring buffer:
 *   - ard-host plays tablet PCM16 audio to this device's Output stream
 *   - Any macOS app (Zoom, FaceTime, Discord, Chrome, OBS) captures it from Input
 * Zero kernel extensions, works on Apple Silicon (arm64) & Intel/Hackintosh (x86_64),
 * works with SIP ON or OFF.
 */

#include <CoreAudio/AudioServerPlugIn.h>
#include <CoreFoundation/CoreFoundation.h>
#include <mach/mach_time.h>
#include <pthread.h>
#include <stdatomic.h>
#include <stdint.h>
#include <stdlib.h>
#include <string.h>

#define kPlugIn_BundleID    "com.ard.host.mic.driver"
#define kDevice_UID         "com.ard.host.mic.device"
#define kDevice_ModelUID    "com.ard.host.mic.model"
#define kDevice_Name        "ARD Tablet Mic"
#define kManufacturer_Name  "ARD Remote Display"

/* Factory UUID: 4F8E9C12-7A3B-4D65-91E2-8C0B4E73A101 */
#define kARDMicFactoryUUID CFUUIDGetConstantUUIDWithBytes(NULL, \
    0x4F, 0x8E, 0x9C, 0x12, 0x7A, 0x3B, 0x4D, 0x65, \
    0x91, 0xE2, 0x8C, 0x0B, 0x4E, 0x73, 0xA1, 0x01)

enum {
    kObjectID_PlugIn       = kAudioObjectPlugInObject, /* 1 */
    kObjectID_Device       = 2,
    kObjectID_Stream_Input = 3,
    kObjectID_Stream_Output = 4,
};

#define kSampleRate         48000.0
#define kNumChannels        1
#define kBitsPerChannel     32
#define kBytesPerFrame      (kNumChannels * (kBitsPerChannel / 8))
#define kRingBufferFrames   16384u
#define kRingBufferMask     (kRingBufferFrames - 1u)
#define kSafetyOffsetFrames 128u

static pthread_mutex_t          g_state_mutex = PTHREAD_MUTEX_INITIALIZER;
static UInt32                   g_ref_count = 0;
static AudioServerPlugInHostRef g_host = NULL;
static UInt32                   g_io_clients = 0;

/* Anchor clock state */
static Float64                  g_host_ticks_per_frame = 0.0;
static UInt64                   g_anchor_host_time = 0;
static UInt64                   g_number_time_stamps = 0;

/* Lock-free loopback ring buffer (Output -> Input) */
static float                    g_ring[kRingBufferFrames];
static _Atomic uint64_t         g_write_pos = 0;
static _Atomic uint64_t         g_read_pos = 0;
static _Atomic uint64_t         g_last_write_host_time = 0;

static inline AudioStreamBasicDescription make_asbd(void) {
    AudioStreamBasicDescription d;
    memset(&d, 0, sizeof(d));
    d.mSampleRate       = kSampleRate;
    d.mFormatID         = kAudioFormatLinearPCM;
    d.mFormatFlags      = kAudioFormatFlagIsFloat | kAudioFormatFlagsNativeEndian | kAudioFormatFlagIsPacked;
    d.mBytesPerPacket   = kBytesPerFrame;
    d.mFramesPerPacket  = 1;
    d.mBytesPerFrame    = kBytesPerFrame;
    d.mChannelsPerFrame = kNumChannels;
    d.mBitsPerChannel   = kBitsPerChannel;
    return d;
}

static inline AudioStreamRangedDescription make_ranged_asbd(void) {
    AudioStreamRangedDescription r;
    r.mFormat = make_asbd();
    r.mSampleRateRange.mMinimum = kSampleRate;
    r.mSampleRateRange.mMaximum = kSampleRate;
    return r;
}

/* ================= COM IUnknown ================= */

static HRESULT STDMETHODCALLTYPE ard_QueryInterface(void *inDriver, REFIID inUUID, LPVOID *outInterface) {
    (void)inDriver;
    if (!outInterface) return E_POINTER;
    CFUUIDRef requested = CFUUIDCreateFromUUIDBytes(NULL, inUUID);
    if (!requested) return E_NOINTERFACE;
    Boolean match = CFEqual(requested, IUnknownUUID) || CFEqual(requested, kAudioServerPlugInDriverInterfaceUUID);
    CFRelease(requested);
    if (match) {
        pthread_mutex_lock(&g_state_mutex);
        g_ref_count++;
        pthread_mutex_unlock(&g_state_mutex);
        *outInterface = inDriver;
        return S_OK;
    }
    *outInterface = NULL;
    return E_NOINTERFACE;
}

static ULONG STDMETHODCALLTYPE ard_AddRef(void *inDriver) {
    (void)inDriver;
    pthread_mutex_lock(&g_state_mutex);
    ULONG r = ++g_ref_count;
    pthread_mutex_unlock(&g_state_mutex);
    return r;
}

static ULONG STDMETHODCALLTYPE ard_Release(void *inDriver) {
    (void)inDriver;
    pthread_mutex_lock(&g_state_mutex);
    ULONG r = (g_ref_count > 0) ? --g_ref_count : 0;
    pthread_mutex_unlock(&g_state_mutex);
    return r;
}

/* ================= Lifecycle ================= */

static OSStatus ard_Initialize(AudioServerPlugInDriverRef inDriver, AudioServerPlugInHostRef inHost) {
    (void)inDriver;
    pthread_mutex_lock(&g_state_mutex);
    g_host = inHost;
    mach_timebase_info_data_t tb;
    mach_timebase_info(&tb);
    Float64 host_clock_freq = (Float64)tb.denom / (Float64)tb.numer * 1000000000.0;
    g_host_ticks_per_frame = host_clock_freq / kSampleRate;
    memset(g_ring, 0, sizeof(g_ring));
    atomic_store(&g_write_pos, 0);
    atomic_store(&g_read_pos, 0);
    atomic_store(&g_last_write_host_time, 0);
    pthread_mutex_unlock(&g_state_mutex);
    return kAudioHardwareNoError;
}

static OSStatus ard_CreateDevice(
    AudioServerPlugInDriverRef inDriver,
    CFDictionaryRef inDescription,
    const AudioServerPlugInClientInfo *inClientInfo,
    AudioObjectID *outDeviceObjectID
) {
    (void)inDriver; (void)inDescription; (void)inClientInfo; (void)outDeviceObjectID;
    return kAudioHardwareUnsupportedOperationError;
}

static OSStatus ard_DestroyDevice(AudioServerPlugInDriverRef inDriver, AudioObjectID inDeviceObjectID) {
    (void)inDriver; (void)inDeviceObjectID;
    return kAudioHardwareUnsupportedOperationError;
}

static OSStatus ard_AddDeviceClient(
    AudioServerPlugInDriverRef inDriver,
    AudioObjectID inDeviceObjectID,
    const AudioServerPlugInClientInfo *inClientInfo
) {
    (void)inDriver; (void)inDeviceObjectID; (void)inClientInfo;
    return kAudioHardwareNoError;
}

static OSStatus ard_RemoveDeviceClient(
    AudioServerPlugInDriverRef inDriver,
    AudioObjectID inDeviceObjectID,
    const AudioServerPlugInClientInfo *inClientInfo
) {
    (void)inDriver; (void)inDeviceObjectID; (void)inClientInfo;
    return kAudioHardwareNoError;
}

static OSStatus ard_PerformDeviceConfigurationChange(
    AudioServerPlugInDriverRef inDriver,
    AudioObjectID inDeviceObjectID,
    UInt64 inChangeAction,
    void *inChangeInfo
) {
    (void)inDriver; (void)inDeviceObjectID; (void)inChangeAction; (void)inChangeInfo;
    return kAudioHardwareNoError;
}

static OSStatus ard_AbortDeviceConfigurationChange(
    AudioServerPlugInDriverRef inDriver,
    AudioObjectID inDeviceObjectID,
    UInt64 inChangeAction,
    void *inChangeInfo
) {
    (void)inDriver; (void)inDeviceObjectID; (void)inChangeAction; (void)inChangeInfo;
    return kAudioHardwareNoError;
}

/* ================= Properties ================= */

static Boolean ard_HasProperty(
    AudioServerPlugInDriverRef inDriver,
    AudioObjectID inObjectID,
    pid_t inClientProcessID,
    const AudioObjectPropertyAddress *inAddress
) {
    (void)inDriver; (void)inClientProcessID;
    if (!inAddress) return false;
    AudioObjectPropertySelector sel = inAddress->mSelector;

    if (inObjectID == kObjectID_PlugIn) {
        switch (sel) {
            case kAudioObjectPropertyBaseClass:
            case kAudioObjectPropertyClass:
            case kAudioObjectPropertyOwner:
            case kAudioObjectPropertyManufacturer:
            case kAudioObjectPropertyOwnedObjects:
            case kAudioPlugInPropertyDeviceList:
            case kAudioPlugInPropertyTranslateUIDToDevice:
            case kAudioPlugInPropertyResourceBundle:
                return true;
            default:
                return false;
        }
    }
    if (inObjectID == kObjectID_Device) {
        switch (sel) {
            case kAudioObjectPropertyBaseClass:
            case kAudioObjectPropertyClass:
            case kAudioObjectPropertyOwner:
            case kAudioObjectPropertyName:
            case kAudioObjectPropertyManufacturer:
            case kAudioObjectPropertyOwnedObjects:
            case kAudioDevicePropertyDeviceUID:
            case kAudioDevicePropertyModelUID:
            case kAudioDevicePropertyTransportType:
            case kAudioDevicePropertyRelatedDevices:
            case kAudioDevicePropertyClockDomain:
            case kAudioDevicePropertyDeviceIsAlive:
            case kAudioDevicePropertyDeviceIsRunning:
            case kAudioDevicePropertyDeviceCanBeDefaultDevice:
            case kAudioDevicePropertyDeviceCanBeDefaultSystemDevice:
            case kAudioDevicePropertyLatency:
            case kAudioDevicePropertyStreams:
            case kAudioObjectPropertyControlList:
            case kAudioDevicePropertySafetyOffset:
            case kAudioDevicePropertyNominalSampleRate:
            case kAudioDevicePropertyAvailableNominalSampleRates:
            case kAudioDevicePropertyIsHidden:
            case kAudioDevicePropertyZeroTimeStampPeriod:
            case kAudioDevicePropertyPreferredChannelsForStereo:
            case kAudioDevicePropertyPreferredChannelLayout:
                return true;
            default:
                return false;
        }
    }
    if (inObjectID == kObjectID_Stream_Input || inObjectID == kObjectID_Stream_Output) {
        switch (sel) {
            case kAudioObjectPropertyBaseClass:
            case kAudioObjectPropertyClass:
            case kAudioObjectPropertyOwner:
            case kAudioStreamPropertyIsActive:
            case kAudioStreamPropertyDirection:
            case kAudioStreamPropertyTerminalType:
            case kAudioStreamPropertyStartingChannel:
            case kAudioStreamPropertyLatency:
            case kAudioStreamPropertyVirtualFormat:
            case kAudioStreamPropertyPhysicalFormat:
            case kAudioStreamPropertyAvailableVirtualFormats:
            case kAudioStreamPropertyAvailablePhysicalFormats:
                return true;
            default:
                return false;
        }
    }
    return false;
}

static OSStatus ard_IsPropertySettable(
    AudioServerPlugInDriverRef inDriver,
    AudioObjectID inObjectID,
    pid_t inClientProcessID,
    const AudioObjectPropertyAddress *inAddress,
    Boolean *outIsSettable
) {
    (void)inDriver; (void)inObjectID; (void)inClientProcessID; (void)inAddress;
    if (outIsSettable) *outIsSettable = false;
    return kAudioHardwareNoError;
}

static OSStatus ard_GetPropertyDataSize(
    AudioServerPlugInDriverRef inDriver,
    AudioObjectID inObjectID,
    pid_t inClientProcessID,
    const AudioObjectPropertyAddress *inAddress,
    UInt32 inQualifierDataSize,
    const void *inQualifierData,
    UInt32 *outDataSize
) {
    (void)inDriver; (void)inClientProcessID; (void)inQualifierDataSize; (void)inQualifierData;
    if (!inAddress || !outDataSize) return kAudioHardwareIllegalOperationError;
    AudioObjectPropertySelector sel = inAddress->mSelector;
    AudioObjectPropertyScope scope = inAddress->mScope;

    if (inObjectID == kObjectID_PlugIn) {
        switch (sel) {
            case kAudioObjectPropertyBaseClass:
            case kAudioObjectPropertyClass:
                *outDataSize = sizeof(AudioClassID); return kAudioHardwareNoError;
            case kAudioObjectPropertyOwner:
            case kAudioObjectPropertyOwnedObjects:
            case kAudioPlugInPropertyDeviceList:
            case kAudioPlugInPropertyTranslateUIDToDevice:
                *outDataSize = sizeof(AudioObjectID); return kAudioHardwareNoError;
            case kAudioObjectPropertyManufacturer:
            case kAudioPlugInPropertyResourceBundle:
                *outDataSize = sizeof(CFStringRef); return kAudioHardwareNoError;
            default:
                return kAudioHardwareUnknownPropertyError;
        }
    }
    if (inObjectID == kObjectID_Device) {
        switch (sel) {
            case kAudioObjectPropertyBaseClass:
            case kAudioObjectPropertyClass:
                *outDataSize = sizeof(AudioClassID); return kAudioHardwareNoError;
            case kAudioObjectPropertyOwner:
            case kAudioDevicePropertyRelatedDevices:
                *outDataSize = sizeof(AudioObjectID); return kAudioHardwareNoError;
            case kAudioObjectPropertyName:
            case kAudioObjectPropertyManufacturer:
            case kAudioDevicePropertyDeviceUID:
            case kAudioDevicePropertyModelUID:
                *outDataSize = sizeof(CFStringRef); return kAudioHardwareNoError;
            case kAudioObjectPropertyOwnedObjects:
            case kAudioDevicePropertyStreams:
                if (scope == kAudioObjectPropertyScopeInput || scope == kAudioObjectPropertyScopeOutput) {
                    *outDataSize = sizeof(AudioObjectID);
                } else {
                    *outDataSize = 2 * sizeof(AudioObjectID);
                }
                return kAudioHardwareNoError;
            case kAudioObjectPropertyControlList:
                *outDataSize = 0; return kAudioHardwareNoError;
            case kAudioDevicePropertyTransportType:
            case kAudioDevicePropertyClockDomain:
            case kAudioDevicePropertyDeviceIsAlive:
            case kAudioDevicePropertyDeviceIsRunning:
            case kAudioDevicePropertyDeviceCanBeDefaultDevice:
            case kAudioDevicePropertyDeviceCanBeDefaultSystemDevice:
            case kAudioDevicePropertyLatency:
            case kAudioDevicePropertySafetyOffset:
            case kAudioDevicePropertyIsHidden:
            case kAudioDevicePropertyZeroTimeStampPeriod:
                *outDataSize = sizeof(UInt32); return kAudioHardwareNoError;
            case kAudioDevicePropertyNominalSampleRate:
                *outDataSize = sizeof(Float64); return kAudioHardwareNoError;
            case kAudioDevicePropertyAvailableNominalSampleRates:
                *outDataSize = sizeof(AudioValueRange); return kAudioHardwareNoError;
            case kAudioDevicePropertyPreferredChannelsForStereo:
                *outDataSize = 2 * sizeof(UInt32); return kAudioHardwareNoError;
            case kAudioDevicePropertyPreferredChannelLayout:
                *outDataSize = (UInt32)offsetof(AudioChannelLayout, mChannelDescriptions[1]);
                return kAudioHardwareNoError;
            default:
                return kAudioHardwareUnknownPropertyError;
        }
    }
    if (inObjectID == kObjectID_Stream_Input || inObjectID == kObjectID_Stream_Output) {
        switch (sel) {
            case kAudioObjectPropertyBaseClass:
            case kAudioObjectPropertyClass:
                *outDataSize = sizeof(AudioClassID); return kAudioHardwareNoError;
            case kAudioObjectPropertyOwner:
                *outDataSize = sizeof(AudioObjectID); return kAudioHardwareNoError;
            case kAudioStreamPropertyIsActive:
            case kAudioStreamPropertyDirection:
            case kAudioStreamPropertyTerminalType:
            case kAudioStreamPropertyStartingChannel:
            case kAudioStreamPropertyLatency:
                *outDataSize = sizeof(UInt32); return kAudioHardwareNoError;
            case kAudioStreamPropertyVirtualFormat:
            case kAudioStreamPropertyPhysicalFormat:
                *outDataSize = sizeof(AudioStreamBasicDescription); return kAudioHardwareNoError;
            case kAudioStreamPropertyAvailableVirtualFormats:
            case kAudioStreamPropertyAvailablePhysicalFormats:
                *outDataSize = sizeof(AudioStreamRangedDescription); return kAudioHardwareNoError;
            default:
                return kAudioHardwareUnknownPropertyError;
        }
    }
    return kAudioHardwareBadObjectError;
}

static OSStatus ard_GetPropertyData(
    AudioServerPlugInDriverRef inDriver,
    AudioObjectID inObjectID,
    pid_t inClientProcessID,
    const AudioObjectPropertyAddress *inAddress,
    UInt32 inQualifierDataSize,
    const void *inQualifierData,
    UInt32 inDataSize,
    UInt32 *outDataSize,
    void *outData
) {
    (void)inDriver; (void)inClientProcessID;
    if (!inAddress || !outDataSize || !outData) return kAudioHardwareIllegalOperationError;
    AudioObjectPropertySelector sel = inAddress->mSelector;
    AudioObjectPropertyScope scope = inAddress->mScope;

    if (inObjectID == kObjectID_PlugIn) {
        switch (sel) {
            case kAudioObjectPropertyBaseClass:
                *(AudioClassID *)outData = kAudioObjectClassID;
                *outDataSize = sizeof(AudioClassID); return kAudioHardwareNoError;
            case kAudioObjectPropertyClass:
                *(AudioClassID *)outData = kAudioPlugInClassID;
                *outDataSize = sizeof(AudioClassID); return kAudioHardwareNoError;
            case kAudioObjectPropertyOwner:
                *(AudioObjectID *)outData = kAudioObjectUnknown;
                *outDataSize = sizeof(AudioObjectID); return kAudioHardwareNoError;
            case kAudioObjectPropertyManufacturer:
                *(CFStringRef *)outData = CFSTR(kManufacturer_Name);
                *outDataSize = sizeof(CFStringRef); return kAudioHardwareNoError;
            case kAudioObjectPropertyOwnedObjects:
            case kAudioPlugInPropertyDeviceList:
                *(AudioObjectID *)outData = kObjectID_Device;
                *outDataSize = sizeof(AudioObjectID); return kAudioHardwareNoError;
            case kAudioPlugInPropertyTranslateUIDToDevice: {
                AudioObjectID dev = kAudioObjectUnknown;
                if (inQualifierDataSize == sizeof(CFStringRef) && inQualifierData) {
                    CFStringRef uid = *(const CFStringRef *)inQualifierData;
                    if (uid && CFEqual(uid, CFSTR(kDevice_UID))) {
                        dev = kObjectID_Device;
                    }
                }
                *(AudioObjectID *)outData = dev;
                *outDataSize = sizeof(AudioObjectID);
                return kAudioHardwareNoError;
            }
            case kAudioPlugInPropertyResourceBundle:
                *(CFStringRef *)outData = CFSTR("");
                *outDataSize = sizeof(CFStringRef); return kAudioHardwareNoError;
            default:
                return kAudioHardwareUnknownPropertyError;
        }
    }

    if (inObjectID == kObjectID_Device) {
        switch (sel) {
            case kAudioObjectPropertyBaseClass:
                *(AudioClassID *)outData = kAudioObjectClassID;
                *outDataSize = sizeof(AudioClassID); return kAudioHardwareNoError;
            case kAudioObjectPropertyClass:
                *(AudioClassID *)outData = kAudioDeviceClassID;
                *outDataSize = sizeof(AudioClassID); return kAudioHardwareNoError;
            case kAudioObjectPropertyOwner:
                *(AudioObjectID *)outData = kObjectID_PlugIn;
                *outDataSize = sizeof(AudioObjectID); return kAudioHardwareNoError;
            case kAudioObjectPropertyName:
                *(CFStringRef *)outData = CFSTR(kDevice_Name);
                *outDataSize = sizeof(CFStringRef); return kAudioHardwareNoError;
            case kAudioObjectPropertyManufacturer:
                *(CFStringRef *)outData = CFSTR(kManufacturer_Name);
                *outDataSize = sizeof(CFStringRef); return kAudioHardwareNoError;
            case kAudioDevicePropertyDeviceUID:
                *(CFStringRef *)outData = CFSTR(kDevice_UID);
                *outDataSize = sizeof(CFStringRef); return kAudioHardwareNoError;
            case kAudioDevicePropertyModelUID:
                *(CFStringRef *)outData = CFSTR(kDevice_ModelUID);
                *outDataSize = sizeof(CFStringRef); return kAudioHardwareNoError;
            case kAudioDevicePropertyTransportType:
                *(UInt32 *)outData = kAudioDeviceTransportTypeVirtual;
                *outDataSize = sizeof(UInt32); return kAudioHardwareNoError;
            case kAudioDevicePropertyRelatedDevices:
                *(AudioObjectID *)outData = kObjectID_Device;
                *outDataSize = sizeof(AudioObjectID); return kAudioHardwareNoError;
            case kAudioDevicePropertyClockDomain:
                *(UInt32 *)outData = 0;
                *outDataSize = sizeof(UInt32); return kAudioHardwareNoError;
            case kAudioDevicePropertyDeviceIsAlive:
                *(UInt32 *)outData = 1;
                *outDataSize = sizeof(UInt32); return kAudioHardwareNoError;
            case kAudioDevicePropertyDeviceIsRunning:
                pthread_mutex_lock(&g_state_mutex);
                *(UInt32 *)outData = (g_io_clients > 0) ? 1u : 0u;
                pthread_mutex_unlock(&g_state_mutex);
                *outDataSize = sizeof(UInt32); return kAudioHardwareNoError;
            case kAudioDevicePropertyDeviceCanBeDefaultDevice:
                *(UInt32 *)outData = (scope == kAudioObjectPropertyScopeInput) ? 1u : 0u;
                *outDataSize = sizeof(UInt32); return kAudioHardwareNoError;
            case kAudioDevicePropertyDeviceCanBeDefaultSystemDevice:
                *(UInt32 *)outData = 0;
                *outDataSize = sizeof(UInt32); return kAudioHardwareNoError;
            case kAudioDevicePropertyLatency:
                *(UInt32 *)outData = 0;
                *outDataSize = sizeof(UInt32); return kAudioHardwareNoError;
            case kAudioObjectPropertyOwnedObjects:
            case kAudioDevicePropertyStreams: {
                AudioObjectID *ids = (AudioObjectID *)outData;
                if (scope == kAudioObjectPropertyScopeInput) {
                    ids[0] = kObjectID_Stream_Input;
                    *outDataSize = sizeof(AudioObjectID);
                } else if (scope == kAudioObjectPropertyScopeOutput) {
                    ids[0] = kObjectID_Stream_Output;
                    *outDataSize = sizeof(AudioObjectID);
                } else {
                    UInt32 count = (inDataSize >= 2 * sizeof(AudioObjectID)) ? 2u : 1u;
                    ids[0] = kObjectID_Stream_Input;
                    if (count > 1) ids[1] = kObjectID_Stream_Output;
                    *outDataSize = count * sizeof(AudioObjectID);
                }
                return kAudioHardwareNoError;
            }
            case kAudioObjectPropertyControlList:
                *outDataSize = 0; return kAudioHardwareNoError;
            case kAudioDevicePropertySafetyOffset:
                *(UInt32 *)outData = kSafetyOffsetFrames;
                *outDataSize = sizeof(UInt32); return kAudioHardwareNoError;
            case kAudioDevicePropertyNominalSampleRate:
                *(Float64 *)outData = kSampleRate;
                *outDataSize = sizeof(Float64); return kAudioHardwareNoError;
            case kAudioDevicePropertyAvailableNominalSampleRates: {
                AudioValueRange *r = (AudioValueRange *)outData;
                r->mMinimum = kSampleRate;
                r->mMaximum = kSampleRate;
                *outDataSize = sizeof(AudioValueRange);
                return kAudioHardwareNoError;
            }
            case kAudioDevicePropertyIsHidden:
                *(UInt32 *)outData = 0;
                *outDataSize = sizeof(UInt32); return kAudioHardwareNoError;
            case kAudioDevicePropertyZeroTimeStampPeriod:
                *(UInt32 *)outData = kRingBufferFrames;
                *outDataSize = sizeof(UInt32); return kAudioHardwareNoError;
            case kAudioDevicePropertyPreferredChannelsForStereo: {
                UInt32 *ch = (UInt32 *)outData;
                ch[0] = 1;
                ch[1] = 1;
                *outDataSize = 2 * sizeof(UInt32);
                return kAudioHardwareNoError;
            }
            case kAudioDevicePropertyPreferredChannelLayout: {
                AudioChannelLayout *l = (AudioChannelLayout *)outData;
                memset(l, 0, offsetof(AudioChannelLayout, mChannelDescriptions[1]));
                l->mChannelLayoutTag = kAudioChannelLayoutTag_UseChannelDescriptions;
                l->mNumberChannelDescriptions = 1;
                l->mChannelDescriptions[0].mChannelLabel = kAudioChannelLabel_Mono;
                *outDataSize = (UInt32)offsetof(AudioChannelLayout, mChannelDescriptions[1]);
                return kAudioHardwareNoError;
            }
            default:
                return kAudioHardwareUnknownPropertyError;
        }
    }

    if (inObjectID == kObjectID_Stream_Input || inObjectID == kObjectID_Stream_Output) {
        Boolean is_input = (inObjectID == kObjectID_Stream_Input);
        switch (sel) {
            case kAudioObjectPropertyBaseClass:
                *(AudioClassID *)outData = kAudioObjectClassID;
                *outDataSize = sizeof(AudioClassID); return kAudioHardwareNoError;
            case kAudioObjectPropertyClass:
                *(AudioClassID *)outData = kAudioStreamClassID;
                *outDataSize = sizeof(AudioClassID); return kAudioHardwareNoError;
            case kAudioObjectPropertyOwner:
                *(AudioObjectID *)outData = kObjectID_Device;
                *outDataSize = sizeof(AudioObjectID); return kAudioHardwareNoError;
            case kAudioStreamPropertyIsActive:
                *(UInt32 *)outData = 1;
                *outDataSize = sizeof(UInt32); return kAudioHardwareNoError;
            case kAudioStreamPropertyDirection:
                *(UInt32 *)outData = is_input ? 1u : 0u; /* 1 = input, 0 = output */
                *outDataSize = sizeof(UInt32); return kAudioHardwareNoError;
            case kAudioStreamPropertyTerminalType:
                *(UInt32 *)outData = is_input ? kAudioStreamTerminalTypeMicrophone : kAudioStreamTerminalTypeSpeaker;
                *outDataSize = sizeof(UInt32); return kAudioHardwareNoError;
            case kAudioStreamPropertyStartingChannel:
                *(UInt32 *)outData = 1;
                *outDataSize = sizeof(UInt32); return kAudioHardwareNoError;
            case kAudioStreamPropertyLatency:
                *(UInt32 *)outData = 0;
                *outDataSize = sizeof(UInt32); return kAudioHardwareNoError;
            case kAudioStreamPropertyVirtualFormat:
            case kAudioStreamPropertyPhysicalFormat:
                *(AudioStreamBasicDescription *)outData = make_asbd();
                *outDataSize = sizeof(AudioStreamBasicDescription); return kAudioHardwareNoError;
            case kAudioStreamPropertyAvailableVirtualFormats:
            case kAudioStreamPropertyAvailablePhysicalFormats:
                *(AudioStreamRangedDescription *)outData = make_ranged_asbd();
                *outDataSize = sizeof(AudioStreamRangedDescription); return kAudioHardwareNoError;
            default:
                return kAudioHardwareUnknownPropertyError;
        }
    }

    return kAudioHardwareBadObjectError;
}

static OSStatus ard_SetPropertyData(
    AudioServerPlugInDriverRef inDriver,
    AudioObjectID inObjectID,
    pid_t inClientProcessID,
    const AudioObjectPropertyAddress *inAddress,
    UInt32 inQualifierDataSize,
    const void *inQualifierData,
    UInt32 inDataSize,
    const void *inData
) {
    (void)inDriver; (void)inObjectID; (void)inClientProcessID; (void)inAddress;
    (void)inQualifierDataSize; (void)inQualifierData; (void)inDataSize; (void)inData;
    return kAudioHardwareUnsupportedOperationError;
}

/* ================= IO Operations ================= */

static OSStatus ard_StartIO(AudioServerPlugInDriverRef inDriver, AudioObjectID inDeviceObjectID, UInt32 inClientID) {
    (void)inDriver; (void)inClientID;
    if (inDeviceObjectID != kObjectID_Device) return kAudioHardwareBadObjectError;
    pthread_mutex_lock(&g_state_mutex);
    if (g_io_clients == 0) {
        g_number_time_stamps = 0;
        g_anchor_host_time = mach_absolute_time();
        memset(g_ring, 0, sizeof(g_ring));
        atomic_store(&g_write_pos, 0);
        atomic_store(&g_read_pos, 0);
    }
    g_io_clients++;
    pthread_mutex_unlock(&g_state_mutex);
    return kAudioHardwareNoError;
}

static OSStatus ard_StopIO(AudioServerPlugInDriverRef inDriver, AudioObjectID inDeviceObjectID, UInt32 inClientID) {
    (void)inDriver; (void)inClientID;
    if (inDeviceObjectID != kObjectID_Device) return kAudioHardwareBadObjectError;
    pthread_mutex_lock(&g_state_mutex);
    if (g_io_clients > 0) g_io_clients--;
    pthread_mutex_unlock(&g_state_mutex);
    return kAudioHardwareNoError;
}

static OSStatus ard_GetZeroTimeStamp(
    AudioServerPlugInDriverRef inDriver,
    AudioObjectID inDeviceObjectID,
    UInt32 inClientID,
    Float64 *outSampleTime,
    UInt64 *outHostTime,
    UInt64 *outSeed
) {
    (void)inDriver; (void)inClientID;
    if (inDeviceObjectID != kObjectID_Device) return kAudioHardwareBadObjectError;

    UInt64 now = mach_absolute_time();
    Float64 ticks_per_ring = g_host_ticks_per_frame * (Float64)kRingBufferFrames;

    pthread_mutex_lock(&g_state_mutex);
    UInt64 next_host = g_anchor_host_time + (UInt64)((Float64)(g_number_time_stamps + 1) * ticks_per_ring);
    if (next_host <= now) {
        g_number_time_stamps = (UInt64)((Float64)(now - g_anchor_host_time) / ticks_per_ring);
    }
    *outSampleTime = (Float64)(g_number_time_stamps * kRingBufferFrames);
    *outHostTime   = g_anchor_host_time + (UInt64)((Float64)g_number_time_stamps * ticks_per_ring);
    *outSeed       = 1;
    pthread_mutex_unlock(&g_state_mutex);
    return kAudioHardwareNoError;
}

static OSStatus ard_WillDoIOOperation(
    AudioServerPlugInDriverRef inDriver,
    AudioObjectID inDeviceObjectID,
    UInt32 inClientID,
    UInt32 inOperationID,
    Boolean *outWillDo,
    Boolean *outWillDoInPlace
) {
    (void)inDriver; (void)inClientID;
    if (inDeviceObjectID != kObjectID_Device) return kAudioHardwareBadObjectError;
    Boolean will_do = (inOperationID == kAudioServerPlugInIOOperationReadInput ||
                       inOperationID == kAudioServerPlugInIOOperationWriteMix);
    if (outWillDo) *outWillDo = will_do;
    if (outWillDoInPlace) *outWillDoInPlace = true;
    return kAudioHardwareNoError;
}

static OSStatus ard_BeginIOOperation(
    AudioServerPlugInDriverRef inDriver,
    AudioObjectID inDeviceObjectID,
    UInt32 inClientID,
    UInt32 inOperationID,
    UInt32 inIOBufferFrameSize,
    const AudioServerPlugInIOCycleInfo *inIOCycleInfo
) {
    (void)inDriver; (void)inDeviceObjectID; (void)inClientID;
    (void)inOperationID; (void)inIOBufferFrameSize; (void)inIOCycleInfo;
    return kAudioHardwareNoError;
}

static OSStatus ard_DoIOOperation(
    AudioServerPlugInDriverRef inDriver,
    AudioObjectID inDeviceObjectID,
    AudioObjectID inStreamObjectID,
    UInt32 inClientID,
    UInt32 inOperationID,
    UInt32 inIOBufferFrameSize,
    const AudioServerPlugInIOCycleInfo *inIOCycleInfo,
    void *ioMainBuffer,
    void *ioSecondaryBuffer
) {
    (void)inDriver; (void)inStreamObjectID; (void)inClientID;
    (void)inIOCycleInfo; (void)ioSecondaryBuffer;
    if (inDeviceObjectID != kObjectID_Device) return kAudioHardwareBadObjectError;
    if (!ioMainBuffer || inIOBufferFrameSize == 0) return kAudioHardwareNoError;

    float *buf = (float *)ioMainBuffer;

    if (inOperationID == kAudioServerPlugInIOOperationWriteMix) {
        uint64_t w = atomic_load_explicit(&g_write_pos, memory_order_relaxed);
        for (UInt32 i = 0; i < inIOBufferFrameSize; i++) {
            g_ring[(w + i) & kRingBufferMask] = buf[i];
        }
        atomic_store_explicit(&g_write_pos, w + inIOBufferFrameSize, memory_order_release);
        atomic_store_explicit(&g_last_write_host_time, mach_absolute_time(), memory_order_relaxed);
    } else if (inOperationID == kAudioServerPlugInIOOperationReadInput) {
        uint64_t w = atomic_load_explicit(&g_write_pos, memory_order_acquire);
        uint64_t r = atomic_load_explicit(&g_read_pos, memory_order_relaxed);
        uint64_t avail = (w >= r) ? (w - r) : 0;

        /* Keep latency tight (~20-40ms): if writer got far ahead, jump near write head */
        if (avail > (uint64_t)inIOBufferFrameSize * 6u) {
            r = w - (uint64_t)inIOBufferFrameSize * 2u;
            avail = w - r;
        }

        if (avail >= inIOBufferFrameSize) {
            for (UInt32 i = 0; i < inIOBufferFrameSize; i++) {
                buf[i] = g_ring[(r + i) & kRingBufferMask];
            }
            atomic_store_explicit(&g_read_pos, r + inIOBufferFrameSize, memory_order_relaxed);
        } else {
            /* Partial or idle silence */
            for (UInt32 i = 0; i < (UInt32)avail; i++) {
                buf[i] = g_ring[(r + i) & kRingBufferMask];
            }
            if (avail < inIOBufferFrameSize) {
                memset(buf + avail, 0, (inIOBufferFrameSize - (UInt32)avail) * sizeof(float));
            }
            atomic_store_explicit(&g_read_pos, r + avail, memory_order_relaxed);
        }
    }
    return kAudioHardwareNoError;
}

static OSStatus ard_EndIOOperation(
    AudioServerPlugInDriverRef inDriver,
    AudioObjectID inDeviceObjectID,
    UInt32 inClientID,
    UInt32 inOperationID,
    UInt32 inIOBufferFrameSize,
    const AudioServerPlugInIOCycleInfo *inIOCycleInfo
) {
    (void)inDriver; (void)inDeviceObjectID; (void)inClientID;
    (void)inOperationID; (void)inIOBufferFrameSize; (void)inIOCycleInfo;
    return kAudioHardwareNoError;
}

/* ================= Driver VTable & Factory ================= */

static AudioServerPlugInDriverInterface g_driver_interface = {
    NULL,
    ard_QueryInterface,
    ard_AddRef,
    ard_Release,
    ard_Initialize,
    ard_CreateDevice,
    ard_DestroyDevice,
    ard_AddDeviceClient,
    ard_RemoveDeviceClient,
    ard_PerformDeviceConfigurationChange,
    ard_AbortDeviceConfigurationChange,
    ard_HasProperty,
    ard_IsPropertySettable,
    ard_GetPropertyDataSize,
    ard_GetPropertyData,
    ard_SetPropertyData,
    ard_StartIO,
    ard_StopIO,
    ard_GetZeroTimeStamp,
    ard_WillDoIOOperation,
    ard_BeginIOOperation,
    ard_DoIOOperation,
    ard_EndIOOperation,
};

static AudioServerPlugInDriverInterface *g_driver_interface_ptr = &g_driver_interface;

__attribute__((visibility("default")))
void *ARDMic_Create(CFAllocatorRef inAllocator, CFUUIDRef inRequestedTypeUUID) {
    (void)inAllocator;
    if (inRequestedTypeUUID && CFEqual(inRequestedTypeUUID, kAudioServerPlugInTypeUUID)) {
        return &g_driver_interface_ptr;
    }
    return NULL;
}
