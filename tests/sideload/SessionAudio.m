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

static BOOL roundTrip(NSURL *file, AVAudioFormat *format) {
  const AVAudioFrameCount count = 2 * 48000;
  @autoreleasepool {
    AVAudioPCMBuffer *source = [[AVAudioPCMBuffer alloc] initWithPCMFormat:format frameCapacity:count];
    if (!source.floatChannelData) return NO;
    source.frameLength = count;
    for (AVAudioFrameCount i = 0; i < count; i++) {
      const float value = .18f * sin(2 * M_PI * 997 * i / 48000.);
      source.floatChannelData[0][i] = value;
      source.floatChannelData[1][i] = -.5f * value;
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
    if (!isfinite(l) || !isfinite(r) || fabs(l - .18 * sin(2 * M_PI * 997 * i / 48000.)) > .0001 ||
        fabs(r + .5 * l) > .0001) return NO;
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
  @try {
    reportAudio(directory, @"engine");
    AVAudioFile *audio = [[AVAudioFile alloc] initForReading:file error:nil];
    if (!audio) return;
    [engine attachNode:player];
    [engine connect:player to:engine.mainMixerNode format:audio.processingFormat];
    if (![engine startAndReturnError:nil]) return;
    reportAudio(directory, @"playing");
    // Let the host attach to the speaker even on a cold audio service.
    [NSThread sleepForTimeInterval:1.0];
    dispatch_semaphore_t done = dispatch_semaphore_create(0);
    [player scheduleFile:audio atTime:nil completionCallbackType:AVAudioPlayerNodeCompletionDataPlayedBack
        completionHandler:^(AVAudioPlayerNodeCompletionCallbackType type) { dispatch_semaphore_signal(done); }];
    [player play];
    if (dispatch_semaphore_wait(done, dispatch_time(DISPATCH_TIME_NOW, 6 * NSEC_PER_SEC)) == 0)
      reportAudio(directory, @"finished");
  } @finally {
    [player stop];
    [engine stop];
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
