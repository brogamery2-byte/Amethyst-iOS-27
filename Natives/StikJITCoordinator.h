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


// Result of a helper request. txmPresent is nil when the helper could not tell.
typedef void (^AMEJITHelperCompletion)(BOOL success, NSString *message, NSNumber *txmPresent);

// Built-in StikJIT helper (PlugIns/AmethystJITHelper.appex). Completion blocks may run on any queue.
// nil when the helper can be started, otherwise a user-facing reason.
+ (NSString *)helperUnavailableReason;
+ (void)prepareDeviceWithCompletion:(AMEJITHelperCompletion)completion;
// Attaches to this process and runs the JIT script. The request lasts as long as the debugger does.
+ (void)enableJITWithScript:(NSData *)script forceScript:(BOOL)forceScript completion:(AMEJITHelperCompletion)completion;
+ (void)resetDDIWithCompletion:(AMEJITHelperCompletion)completion;

@end
