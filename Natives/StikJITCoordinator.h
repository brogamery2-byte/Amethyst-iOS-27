#import <Foundation/Foundation.h>

// Which mechanism Amethyst uses to get JIT.
typedef NS_ENUM(NSInteger, AMEJITMethod) {
    AMEJITMethodWaitForDebugger = 0,
    AMEJITMethodStikDebug = 1,
    AMEJITMethodBuiltInStikJIT = 2,
};

// Host-side helpers for the Built-in StikJIT integration.
// The helper app extension that actually calls StikJIT is added separately.
@interface StikJITCoordinator : NSObject

// YES if this process was signed with get-task-allow = true.
+ (BOOL)hasGetTaskAllow;

// YES when running inside LiveContainer (Built-in StikJIT is unavailable there).
+ (BOOL)isRunningInLiveContainer;

// Documents/StikJIT/pairingFile.plist
+ (NSURL *)pairingFileURL;
+ (BOOL)hasPairingFile;

// Copies a user-picked pairing file into place (atomic replace).
+ (BOOL)importPairingFileFromURL:(NSURL *)url error:(NSError **)error;

// Returns nil when the method can be started, otherwise a user-facing reason.
+ (NSString *)preflightErrorForMethod:(AMEJITMethod)method;

@end
