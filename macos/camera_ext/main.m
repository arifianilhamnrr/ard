#import <Foundation/Foundation.h>
#import <CoreAudio/CoreAudio.h>
#import <CoreMedia/CoreMedia.h>
#import <CoreMediaIO/CoreMediaIO.h>
#import <CoreVideo/CoreVideo.h>

static NSString *const kArdDeviceUUIDString       = @"41524400-CA3E-4A01-8001-000000000001";
static NSString *const kArdSourceStreamUUIDString = @"41524400-CA3E-4A01-8002-000000000002";
static NSString *const kArdSinkStreamUUIDString   = @"41524400-CA3E-4A01-8003-000000000003";

static const int kArdCamWidth  = 1280;
static const int kArdCamHeight = 720;
static const int kArdCamFps    = 30;

@class ArdCameraDeviceSource;

/* ===================== OUTPUT (SOURCE) STREAM ===================== */

@interface ArdCameraSourceStream : NSObject <CMIOExtensionStreamSource>
@property (nonatomic, strong) CMIOExtensionStream *stream;
@property (nonatomic, strong) NSArray<CMIOExtensionStreamFormat *> *formats;
@property (nonatomic, assign) NSUInteger activeFormatIndex;
@property (nonatomic, assign) BOOL streaming;
@property (nonatomic, assign) uint64_t seq;
@property (nonatomic, assign) uint64_t lastSinkHostNs;
@property (nonatomic, strong) dispatch_source_t idleTimer;
@property (nonatomic, strong) dispatch_queue_t timerQueue;
@property (nonatomic, assign) CVPixelBufferPoolRef pixelPool;
@property (nonatomic, assign) CMVideoFormatDescriptionRef formatDesc;

- (instancetype)initWithLocalizedName:(NSString *)name
                             streamID:(NSUUID *)streamID
                           formatDesc:(CMVideoFormatDescriptionRef)desc;
- (void)forwardSampleBuffer:(CMSampleBufferRef)sb;
@end

@implementation ArdCameraSourceStream

- (instancetype)initWithLocalizedName:(NSString *)name
                             streamID:(NSUUID *)streamID
                           formatDesc:(CMVideoFormatDescriptionRef)desc {
    self = [super init];
    if (self) {
        _formatDesc = desc;
        CFRetain(_formatDesc);
        CMIOExtensionStreamFormat *fmt = [[CMIOExtensionStreamFormat alloc]
            initWithFormatDescription:desc
                     maxFrameDuration:CMTimeMake(1, 15)
                     minFrameDuration:CMTimeMake(1, kArdCamFps)
                  validFrameDurations:nil];
        _formats = @[ fmt ];
        _activeFormatIndex = 0;
        _timerQueue = dispatch_queue_create("com.ard.camera.ext.idle", DISPATCH_QUEUE_SERIAL);

        NSDictionary *poolAttrs = @{
            (NSString *)kCVPixelBufferPixelFormatTypeKey: @(kCVPixelFormatType_420YpCbCr8BiPlanarVideoRange),
            (NSString *)kCVPixelBufferWidthKey: @(kArdCamWidth),
            (NSString *)kCVPixelBufferHeightKey: @(kArdCamHeight),
            (NSString *)kCVPixelBufferIOSurfacePropertiesKey: @{},
        };
        CVPixelBufferPoolCreate(kCFAllocatorDefault, NULL, (__bridge CFDictionaryRef)poolAttrs, &_pixelPool);

        _stream = [[CMIOExtensionStream alloc] initWithLocalizedName:name
                                                            streamID:streamID
                                                           direction:CMIOExtensionStreamDirectionSource
                                                           clockType:CMIOExtensionStreamClockTypeHostTime
                                                              source:self];
    }
    return self;
}

- (void)dealloc {
    if (_idleTimer) {
        dispatch_source_cancel(_idleTimer);
        _idleTimer = nil;
    }
    if (_pixelPool) {
        CFRelease(_pixelPool);
        _pixelPool = NULL;
    }
    if (_formatDesc) {
        CFRelease(_formatDesc);
        _formatDesc = NULL;
    }
}

- (NSSet<CMIOExtensionProperty> *)availableProperties {
    return [NSSet setWithObjects:
        CMIOExtensionPropertyStreamActiveFormatIndex,
        CMIOExtensionPropertyStreamFrameDuration,
        nil];
}

- (nullable CMIOExtensionStreamProperties *)streamPropertiesForProperties:(NSSet<CMIOExtensionProperty> *)properties
                                                                    error:(NSError * _Nullable * _Nullable)outError {
    CMIOExtensionStreamProperties *props = [CMIOExtensionStreamProperties streamPropertiesWithDictionary:@{}];
    if ([properties containsObject:CMIOExtensionPropertyStreamActiveFormatIndex]) {
        props.activeFormatIndex = @(self.activeFormatIndex);
    }
    if ([properties containsObject:CMIOExtensionPropertyStreamFrameDuration]) {
        props.frameDuration = (__bridge_transfer NSDictionary *)CMTimeCopyAsDictionary(
            CMTimeMake(1, kArdCamFps), kCFAllocatorDefault);
    }
    return props;
}

- (BOOL)setStreamProperties:(CMIOExtensionStreamProperties *)streamProperties
                      error:(NSError * _Nullable * _Nullable)outError {
    if (streamProperties.activeFormatIndex != nil) {
        self.activeFormatIndex = streamProperties.activeFormatIndex.unsignedIntegerValue;
    }
    return YES;
}

- (BOOL)authorizedToStartStreamForClient:(CMIOExtensionClient *)client {
    return YES;
}

- (void)sendIdleFrame {
    if (!self.streaming || !self.pixelPool) return;
    uint64_t nowNs = clock_gettime_nsec_np(CLOCK_UPTIME_RAW);
    if (nowNs - self.lastSinkHostNs < 1200000000ULL) {
        return; /* Active live frames arriving from ARD Host */
    }

    CVPixelBufferRef pb = NULL;
    if (CVPixelBufferPoolCreatePixelBuffer(kCFAllocatorDefault, self.pixelPool, &pb) != kCVReturnSuccess || !pb) {
        return;
    }
    CVPixelBufferLockBaseAddress(pb, 0);
    /* Deep neutral dark slate NV12 idle frame (Y=20, UV=128) */
    uint8_t *yPlane = (uint8_t *)CVPixelBufferGetBaseAddressOfPlane(pb, 0);
    size_t yBytes = CVPixelBufferGetBytesPerRowOfPlane(pb, 0) * CVPixelBufferGetHeightOfPlane(pb, 0);
    if (yPlane) memset(yPlane, 20, yBytes);
    uint8_t *uvPlane = (uint8_t *)CVPixelBufferGetBaseAddressOfPlane(pb, 1);
    size_t uvBytes = CVPixelBufferGetBytesPerRowOfPlane(pb, 1) * CVPixelBufferGetHeightOfPlane(pb, 1);
    if (uvPlane) memset(uvPlane, 128, uvBytes);
    CVPixelBufferUnlockBaseAddress(pb, 0);

    CMSampleTimingInfo timing;
    memset(&timing, 0, sizeof(timing));
    timing.duration = CMTimeMake(1, kArdCamFps);
    timing.presentationTimeStamp = CMClockGetTime(CMClockGetHostTimeClock());
    timing.decodeTimeStamp = kCMTimeInvalid;

    CMSampleBufferRef sb = NULL;
    if (CMSampleBufferCreateForImageBuffer(kCFAllocatorDefault, pb, true, NULL, NULL, self.formatDesc, &timing, &sb) == noErr && sb) {
        uint64_t hostTime = (uint64_t)(CMTimeGetSeconds(timing.presentationTimeStamp) * (double)NSEC_PER_SEC);
        [self.stream sendSampleBuffer:sb
                        discontinuity:CMIOExtensionStreamDiscontinuityFlagNone
                    hostTimeInNanoseconds:hostTime];
        CFRelease(sb);
    }
    CFRelease(pb);
}

- (void)forwardSampleBuffer:(CMSampleBufferRef)sb {
    if (!self.streaming || !sb) return;
    self.lastSinkHostNs = clock_gettime_nsec_np(CLOCK_UPTIME_RAW);
    CMTime pts = CMSampleBufferGetPresentationTimeStamp(sb);
    if (!CMTIME_IS_VALID(pts)) {
        pts = CMClockGetTime(CMClockGetHostTimeClock());
    }
    uint64_t hostTime = (uint64_t)(CMTimeGetSeconds(pts) * (double)NSEC_PER_SEC);
    [self.stream sendSampleBuffer:sb
                    discontinuity:CMIOExtensionStreamDiscontinuityFlagNone
            hostTimeInNanoseconds:hostTime];
}

- (BOOL)startStreamAndReturnError:(NSError * _Nullable * _Nullable)outError {
    self.streaming = YES;
    if (!self.idleTimer) {
        self.idleTimer = dispatch_source_create(DISPATCH_SOURCE_TYPE_TIMER, 0, 0, self.timerQueue);
        dispatch_source_set_timer(self.idleTimer, DISPATCH_TIME_NOW, 500ULL * NSEC_PER_MSEC, 50ULL * NSEC_PER_MSEC);
        __weak typeof(self) weakSelf = self;
        dispatch_source_set_event_handler(self.idleTimer, ^{
            [weakSelf sendIdleFrame];
        });
        dispatch_resume(self.idleTimer);
    }
    return YES;
}

- (BOOL)stopStreamAndReturnError:(NSError * _Nullable * _Nullable)outError {
    self.streaming = NO;
    if (self.idleTimer) {
        dispatch_source_cancel(self.idleTimer);
        self.idleTimer = nil;
    }
    return YES;
}

@end

/* ===================== INPUT (SINK) STREAM FROM ARD HOST ===================== */

@interface ArdCameraSinkStream : NSObject <CMIOExtensionStreamSource>
@property (nonatomic, strong) CMIOExtensionStream *stream;
@property (nonatomic, strong) NSArray<CMIOExtensionStreamFormat *> *formats;
@property (nonatomic, weak) ArdCameraSourceStream *outputStream;
@property (nonatomic, strong) CMIOExtensionClient *sinkClient;
@property (nonatomic, assign) BOOL sinkActive;
@property (nonatomic, strong) dispatch_queue_t sinkQueue;

- (instancetype)initWithLocalizedName:(NSString *)name
                             streamID:(NSUUID *)streamID
                           formatDesc:(CMVideoFormatDescriptionRef)desc
                         outputStream:(ArdCameraSourceStream *)outputStream;
@end

@implementation ArdCameraSinkStream

- (instancetype)initWithLocalizedName:(NSString *)name
                             streamID:(NSUUID *)streamID
                           formatDesc:(CMVideoFormatDescriptionRef)desc
                         outputStream:(ArdCameraSourceStream *)outputStream {
    self = [super init];
    if (self) {
        CMIOExtensionStreamFormat *fmt = [[CMIOExtensionStreamFormat alloc]
            initWithFormatDescription:desc
                     maxFrameDuration:CMTimeMake(1, 15)
                     minFrameDuration:CMTimeMake(1, kArdCamFps)
                  validFrameDurations:nil];
        _formats = @[ fmt ];
        _outputStream = outputStream;
        _sinkQueue = dispatch_queue_create("com.ard.camera.ext.sink", DISPATCH_QUEUE_SERIAL);
        _stream = [[CMIOExtensionStream alloc] initWithLocalizedName:name
                                                            streamID:streamID
                                                           direction:CMIOExtensionStreamDirectionSink
                                                           clockType:CMIOExtensionStreamClockTypeHostTime
                                                              source:self];
    }
    return self;
}

- (NSSet<CMIOExtensionProperty> *)availableProperties {
    return [NSSet setWithObjects:
        CMIOExtensionPropertyStreamActiveFormatIndex,
        CMIOExtensionPropertyStreamFrameDuration,
        CMIOExtensionPropertyStreamSinkBufferQueueSize,
        CMIOExtensionPropertyStreamSinkBuffersRequiredForStartup,
        CMIOExtensionPropertyStreamSinkBufferUnderrunCount,
        CMIOExtensionPropertyStreamSinkEndOfData,
        nil];
}

- (nullable CMIOExtensionStreamProperties *)streamPropertiesForProperties:(NSSet<CMIOExtensionProperty> *)properties
                                                                    error:(NSError * _Nullable * _Nullable)outError {
    CMIOExtensionStreamProperties *props = [CMIOExtensionStreamProperties streamPropertiesWithDictionary:@{}];
    if ([properties containsObject:CMIOExtensionPropertyStreamActiveFormatIndex]) {
        props.activeFormatIndex = @(0);
    }
    if ([properties containsObject:CMIOExtensionPropertyStreamFrameDuration]) {
        props.frameDuration = (__bridge_transfer NSDictionary *)CMTimeCopyAsDictionary(
            CMTimeMake(1, kArdCamFps), kCFAllocatorDefault);
    }
    if ([properties containsObject:CMIOExtensionPropertyStreamSinkBufferQueueSize]) {
        props.sinkBufferQueueSize = @(2);
    }
    if ([properties containsObject:CMIOExtensionPropertyStreamSinkBuffersRequiredForStartup]) {
        props.sinkBuffersRequiredForStartup = @(1);
    }
    return props;
}

- (BOOL)setStreamProperties:(CMIOExtensionStreamProperties *)streamProperties
                      error:(NSError * _Nullable * _Nullable)outError {
    return YES;
}

- (BOOL)authorizedToStartStreamForClient:(CMIOExtensionClient *)client {
    self.sinkClient = client;
    return YES;
}

- (void)consumeNextBuffer {
    if (!self.sinkActive || !self.sinkClient) return;
    __weak typeof(self) weakSelf = self;
    [self.stream consumeSampleBufferFromClient:self.sinkClient
                             completionHandler:^(CMSampleBufferRef _Nullable sampleBuffer,
                                                 uint64_t sampleBufferSequenceNumber,
                                                 CMIOExtensionStreamDiscontinuityFlags discontinuity,
                                                 BOOL hasMoreSampleBuffers,
                                                 NSError * _Nullable error) {
        __strong typeof(weakSelf) strongSelf = weakSelf;
        if (!strongSelf || !strongSelf.sinkActive) return;
        if (sampleBuffer) {
            [strongSelf.outputStream forwardSampleBuffer:sampleBuffer];
        }
        if (hasMoreSampleBuffers) {
            dispatch_async(strongSelf.sinkQueue, ^{
                [strongSelf consumeNextBuffer];
            });
        } else {
            dispatch_after(dispatch_time(DISPATCH_TIME_NOW, 16ULL * NSEC_PER_MSEC), strongSelf.sinkQueue, ^{
                [strongSelf consumeNextBuffer];
            });
        }
    }];
}

- (BOOL)startStreamAndReturnError:(NSError * _Nullable * _Nullable)outError {
    self.sinkActive = YES;
    dispatch_async(self.sinkQueue, ^{
        [self consumeNextBuffer];
    });
    return YES;
}

- (BOOL)stopStreamAndReturnError:(NSError * _Nullable * _Nullable)outError {
    self.sinkActive = NO;
    return YES;
}

@end

/* ===================== VIRTUAL DEVICE & PROVIDER ===================== */

@interface ArdCameraDeviceSource : NSObject <CMIOExtensionDeviceSource>
@property (nonatomic, strong) CMIOExtensionDevice *device;
@property (nonatomic, strong) ArdCameraSourceStream *sourceStream;
@property (nonatomic, strong) ArdCameraSinkStream *sinkStream;
@end

@implementation ArdCameraDeviceSource

- (instancetype)initWithLocalizedName:(NSString *)localizedName {
    self = [super init];
    if (self) {
        NSUUID *devID = [[NSUUID alloc] initWithUUIDString:kArdDeviceUUIDString];
        _device = [[CMIOExtensionDevice alloc] initWithLocalizedName:localizedName
                                                            deviceID:devID
                                                      legacyDeviceID:kArdDeviceUUIDString
                                                              source:self];

        CMVideoFormatDescriptionRef desc = NULL;
        CMVideoFormatDescriptionCreate(
            kCFAllocatorDefault,
            kCVPixelFormatType_420YpCbCr8BiPlanarVideoRange,
            kArdCamWidth,
            kArdCamHeight,
            NULL,
            &desc
        );

        NSUUID *srcID = [[NSUUID alloc] initWithUUIDString:kArdSourceStreamUUIDString];
        NSUUID *snkID = [[NSUUID alloc] initWithUUIDString:kArdSinkStreamUUIDString];
        _sourceStream = [[ArdCameraSourceStream alloc] initWithLocalizedName:@"ARD Tablet Camera Output"
                                                                    streamID:srcID
                                                                  formatDesc:desc];
        _sinkStream = [[ArdCameraSinkStream alloc] initWithLocalizedName:@"ARD Tablet Camera Sink"
                                                                streamID:snkID
                                                              formatDesc:desc
                                                            outputStream:_sourceStream];
        if (desc) CFRelease(desc);

        NSError *err = nil;
        [_device addStream:_sourceStream.stream error:&err];
        [_device addStream:_sinkStream.stream error:&err];
    }
    return self;
}

- (NSSet<CMIOExtensionProperty> *)availableProperties {
    return [NSSet setWithObjects:
        CMIOExtensionPropertyDeviceTransportType,
        CMIOExtensionPropertyDeviceModel,
        nil];
}

- (nullable CMIOExtensionDeviceProperties *)devicePropertiesForProperties:(NSSet<CMIOExtensionProperty> *)properties
                                                                    error:(NSError * _Nullable * _Nullable)outError {
    CMIOExtensionDeviceProperties *props = [CMIOExtensionDeviceProperties devicePropertiesWithDictionary:@{}];
    if ([properties containsObject:CMIOExtensionPropertyDeviceTransportType]) {
        props.transportType = @(kAudioDeviceTransportTypeVirtual);
    }
    if ([properties containsObject:CMIOExtensionPropertyDeviceModel]) {
        props.model = @"ARD Android Tablet Camera";
    }
    return props;
}

- (BOOL)setDeviceProperties:(CMIOExtensionDeviceProperties *)deviceProperties
                      error:(NSError * _Nullable * _Nullable)outError {
    return YES;
}

@end

@interface ArdCameraProviderSource : NSObject <CMIOExtensionProviderSource>
@property (nonatomic, strong) CMIOExtensionProvider *provider;
@property (nonatomic, strong) ArdCameraDeviceSource *deviceSource;
@end

@implementation ArdCameraProviderSource

- (instancetype)initWithClientQueue:(dispatch_queue_t)clientQueue {
    self = [super init];
    if (self) {
        _provider = [[CMIOExtensionProvider alloc] initWithSource:self clientQueue:clientQueue];
        _deviceSource = [[ArdCameraDeviceSource alloc] initWithLocalizedName:@"ARD Tablet Camera"];
        NSError *err = nil;
        [_provider addDevice:_deviceSource.device error:&err];
    }
    return self;
}

- (BOOL)connectClient:(CMIOExtensionClient *)client error:(NSError * _Nullable * _Nullable)outError {
    return YES;
}

- (void)disconnectClient:(CMIOExtensionClient *)client {
}

- (NSSet<CMIOExtensionProperty> *)availableProperties {
    return [NSSet setWithObject:CMIOExtensionPropertyProviderManufacturer];
}

- (nullable CMIOExtensionProviderProperties *)providerPropertiesForProperties:(NSSet<CMIOExtensionProperty> *)properties
                                                                        error:(NSError * _Nullable * _Nullable)outError {
    CMIOExtensionProviderProperties *props = [CMIOExtensionProviderProperties providerPropertiesWithDictionary:@{}];
    if ([properties containsObject:CMIOExtensionPropertyProviderManufacturer]) {
        props.manufacturer = @"ARD Remote Display";
    }
    return props;
}

- (BOOL)setProviderProperties:(CMIOExtensionProviderProperties *)providerProperties
                        error:(NSError * _Nullable * _Nullable)outError {
    return YES;
}

@end

int main(int argc, const char * argv[]) {
    @autoreleasepool {
        ArdCameraProviderSource *providerSource = [[ArdCameraProviderSource alloc] initWithClientQueue:nil];
        [CMIOExtensionProvider startServiceWithProvider:providerSource.provider];
        CFRunLoopRun();
    }
    return 0;
}
