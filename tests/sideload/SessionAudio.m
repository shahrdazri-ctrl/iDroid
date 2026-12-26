// SPDX-License-Identifier: GPL-3.0-or-later
// Only part of the disposable session build. Round-trip a calibration
// signal in an app-owned project, then send it through the iOS mixer.
// No microphone, sample library, Apple account or network access.
#import <AVFAudio/AVFAudio.h>
#import <Foundation/Foundation.h>
#include <math.h>

static void reportAudio(NSURL *directory, NSString *step) {
  [step writeToURL:[directory URLByAppendingPathComponent:@"AudioProbe.txt"]
        atomically:YES encoding:NSUTF8StringEncoding error:nil];
}

static const AVAudioFrameCount tone = 2 * 48000, nextTone = 2 * 48000 + 24000;

// A phase-sensitive stereo pair, half a second of silence, then a pair
// with independent frequencies to distinguish speaker processing from mono.
static void calibration(AVAudioFrameCount i, float *l, float *r) {
  *l = *r = 0;
  if (i < tone) {
    *l = .18f * sin(2 * M_PI * 997 * i / 48000.);
    *r = -.5f * (*l);
  } else if (i >= nextTone) {
    *l = .18f * sin(2 * M_PI * 997 * (i - nextTone) / 48000.);
    *r = .18f * sin(2 * M_PI * 1499 * (i - nextTone) / 48000.);
  }
}

static BOOL roundTrip(NSURL *file, AVAudioFormat *format) {
  const AVAudioFrameCount count = nextTone + tone;
  @autoreleasepool {
    AVAudioPCMBuffer *source = [[AVAudioPCMBuffer alloc] initWithPCMFormat:format frameCapacity:count];
    if (!source.floatChannelData) return NO;
    source.frameLength = count;
    for (AVAudioFrameCount i = 0; i < count; i++) {
      calibration(i, &source.floatChannelData[0][i], &source.floatChannelData[1][i]);
    }
    AVAudioFile *writer = [[AVAudioFile alloc] initForWriting:file settings:format.settings error:nil];
    if (![writer writeFromBuffer:source error:nil]) return NO;
  }
  AVAudioFile *reader = [[AVAudioFile alloc] initForReading:file error:nil];
  if (reader.length != count || reader.processingFormat.channelCount != 2 ||
      reader.processingFormat.sampleRate != 48000) return NO;
  AVAudioPCMBuffer *copy = [[AVAudioPCMBuffer alloc] initWithPCMFormat:format frameCapacity:count];
  if (![reader readIntoBuffer:copy error:nil] || copy.frameLength != count || !copy.floatChannelData) return NO;
  for (AVAudioFrameCount i = 0; i < count; i++) {
    float l = copy.floatChannelData[0][i], r = copy.floatChannelData[1][i];
    float left, right;
    calibration(i, &left, &right);
    if (!isfinite(l) || !isfinite(r) || fabs(l - left) > .0001 || fabs(r - right) > .0001) return NO;
  }
  return YES;
}

static void render(NSURL *directory, NSURL *file) {
  AVAudioFormat *format = [[AVAudioFormat alloc] initStandardFormatWithSampleRate:48000 channels:2];
  reportAudio(directory, @"file");
  if (!roundTrip(file, format)) return;
  reportAudio(directory, @"session");
  AVAudioSession *session = AVAudioSession.sharedInstance;
  if (![session setCategory:AVAudioSessionCategoryPlayback error:nil] || ![session setActive:YES error:nil]) return;
  AVAudioEngine *engine = [AVAudioEngine new];
  AVAudioPlayerNode *player = [AVAudioPlayerNode new];
  __block unsigned samples = 0, matches = 0, result = 0;
  BOOL tapped = NO;
  @try {
    reportAudio(directory, @"engine");
    AVAudioFile *audio = [[AVAudioFile alloc] initForReading:file error:nil];
    if (!audio) return;
    [engine attachNode:player];
    [engine connect:player to:engine.mainMixerNode format:audio.processingFormat];
    // Inspect only our own app mixer before the system speaker processing.
    // The render callback does no disk I/O and retains no buffers.
    [engine.mainMixerNode installTapOnBus:0 bufferSize:2048 format:nil
        block:^(AVAudioPCMBuffer *buffer, AVAudioTime *when) {
      if (samples >= 48000 || !buffer.floatChannelData || buffer.format.channelCount != 2) return;
      const float *l = buffer.floatChannelData[0], *r = buffer.floatChannelData[1];
      const NSUInteger stride = buffer.stride;
      for (AVAudioFrameCount i = 0; i < buffer.frameLength; i++) {
        const float left = l[i * stride], right = r[i * stride];
        if (fabs(left) < .01) continue;
        if (fabs(right + .5 * left) < .06 * fabs(left)) matches++;
        if (++samples == 48000) {
          __atomic_store_n(&result, matches > 45600 ? 1u : 2u, __ATOMIC_RELEASE);
          break;
        }
      }
    }];
    tapped = YES;
    if (![engine startAndReturnError:nil]) return;
    reportAudio(directory, @"playing");
    // Let the host attach to the speaker even on a cold audio service.
    [NSThread sleepForTimeInterval:1.0];
    // The selected port can be empty until the engine starts I/O.
    AVAudioSessionPort type = session.currentRoute.outputs.firstObject.portType;
    NSString *route = !type ? @"none" :
                      [type isEqual:AVAudioSessionPortBuiltInSpeaker] ? @"speaker" :
                      [type isEqual:AVAudioSessionPortBuiltInReceiver] ? @"receiver" :
                      [type isEqual:AVAudioSessionPortHeadphones] ? @"headphones" :
                      [type isEqual:AVAudioSessionPortUSBAudio] ? @"usb" :
                      [type isEqual:AVAudioSessionPortLineOut] ? @"line" : @"other";
    [route writeToURL:[directory URLByAppendingPathComponent:@"AudioRoute.txt"]
            atomically:YES encoding:NSUTF8StringEncoding error:nil];
    dispatch_semaphore_t done = dispatch_semaphore_create(0);
    [player scheduleFile:audio atTime:nil completionCallbackType:AVAudioPlayerNodeCompletionDataPlayedBack
        completionHandler:^(AVAudioPlayerNodeCompletionCallbackType type) { dispatch_semaphore_signal(done); }];
    [player play];
    if (dispatch_semaphore_wait(done, dispatch_time(DISPATCH_TIME_NOW, 10 * NSEC_PER_SEC)) == 0)
      reportAudio(directory, @"finished");
  } @finally {
    [player stop];
    [engine stop];
    if (tapped) [engine.mainMixerNode removeTapOnBus:0];
    unsigned check = __atomic_load_n(&result, __ATOMIC_ACQUIRE);
    NSString *stage = check == 1 ? @"preserved" : check == 2 ? @"changed" : @"unavailable";
    [stage writeToURL:[directory URLByAppendingPathComponent:@"AudioMix.txt"]
           atomically:YES encoding:NSUTF8StringEncoding error:nil];
    [session setActive:NO error:nil];
  }
}

void sessionAudioCheck(void) {
  dispatch_async(dispatch_get_global_queue(QOS_CLASS_USER_INITIATED, 0), ^{
    @autoreleasepool {
      NSURL *dir = [NSFileManager.defaultManager URLsForDirectory:NSDocumentDirectory
                                                       inDomains:NSUserDomainMask].firstObject;
      NSURL *file = [dir URLByAppendingPathComponent:@"SessionCalibration.caf"];
      @try {
        render(dir, file);
      } @catch (NSException *exception) {
        // The status file already holds the failed stage. No exception text.
      } @finally {
        [NSFileManager.defaultManager removeItemAtURL:file error:nil];
      }
    }
  });
}
