#import "StikJITCoordinator.h"

#include <dlfcn.h>
#include <stdlib.h>
#import <objc/message.h>

// Security framework SPI (not in the public iOS headers).
extern void *SecTaskCreateFromSelf(CFAllocatorRef allocator);
extern CFTypeRef SecTaskCopyValueForEntitlement(void *task, CFStringRef entitlement, CFErrorRef *error);

static NSString *const kStikJITErrorDomain = @"AmethystStikJIT";
static NSString *const kHelperFile = @"AmethystJITHelper.appex";
static NSString *const kRequestKey = @"AmethystJITRequest";
static NSString *const kResponseKey = @"AmethystJITResponse";

// Helper extensions with a request in flight, kept alive until the request ends.
static NSMutableArray *sRunningExtensions;

@implementation StikJITCoordinator

+ (BOOL)hasGetTaskAllow {
    void *task = SecTaskCreateFromSelf(NULL);
    if (task == NULL) {
        return NO;
    }
    CFTypeRef value = SecTaskCopyValueForEntitlement(task, CFSTR("get-task-allow"), NULL);
    BOOL result = (value == kCFBooleanTrue);
    if (value != NULL) {
        CFRelease(value);
    }
    CFRelease((CFTypeRef)task);
    return result;
}

+ (BOOL)isRunningInLiveContainer {
    return getenv("LC_HOME_PATH") != NULL;
}

+ (NSURL *)pairingFileURL {
    NSURL *documents = [NSFileManager.defaultManager URLsForDirectory:NSDocumentDirectory inDomains:NSUserDomainMask].firstObject;
    return [[documents URLByAppendingPathComponent:@"StikJIT" isDirectory:YES] URLByAppendingPathComponent:@"pairingFile.plist"];
}

+ (BOOL)hasPairingFile {
    return [NSFileManager.defaultManager isReadableFileAtPath:self.pairingFileURL.path];
}

+ (BOOL)importPairingFileFromURL:(NSURL *)url error:(NSError **)error {
    BOOL scoped = [url startAccessingSecurityScopedResource];
    NSData *data = [NSData dataWithContentsOfURL:url options:0 error:error];
    if (scoped) {
        [url stopAccessingSecurityScopedResource];
    }
    if (!data) {
        return NO;
    }

    // A pairing file is a property list dictionary. Never log its contents.
    id plist = [NSPropertyListSerialization propertyListWithData:data options:NSPropertyListImmutable format:NULL error:NULL];
    if (![plist isKindOfClass:NSDictionary.class]) {
        if (error) {
            *error = [NSError errorWithDomain:kStikJITErrorDomain code:1 userInfo:@{NSLocalizedDescriptionKey: @"This is not a valid pairing file."}];
        }
        return NO;
    }

    NSURL *destination = self.pairingFileURL;
    if (![NSFileManager.defaultManager createDirectoryAtURL:destination.URLByDeletingLastPathComponent withIntermediateDirectories:YES attributes:nil error:error]) {
        return NO;
    }
    return [data writeToURL:destination options:NSDataWritingAtomic error:error];
}

+ (NSString *)preflightErrorForMethod:(AMEJITMethod)method {
    if (method == AMEJITMethodWaitForDebugger) {
        return nil;
    }

    if (![self hasGetTaskAllow]) {
        return @"This installation does not have get-task-allow. Reinstall Amethyst using a signing method that keeps this entitlement.";
    }

    if (method == AMEJITMethodBuiltInStikJIT) {
        if (![NSProcessInfo.processInfo isOperatingSystemAtLeastVersion:(NSOperatingSystemVersion){17, 4, 0}]) {
            return @"Built-in StikJIT requires iOS 17.4 or later.";
        }
        if ([self isRunningInLiveContainer]) {
            return @"Built-in StikJIT is unavailable inside LiveContainer. Choose StikDebug or Wait for Debugger.";
        }
        if (![self hasPairingFile]) {
            return @"Import a valid pairing file before enabling JIT.";
        }
    }
    return nil;
}

#pragma mark - Built-in StikJIT helper

+ (NSString *)helperIdentifier {
    NSURL *url = [NSBundle.mainBundle.builtInPlugInsURL URLByAppendingPathComponent:kHelperFile];
    return [NSBundle bundleWithURL:url].bundleIdentifier;
}

+ (NSString *)helperUnavailableReason {
    if ([self helperIdentifier] == nil) {
        return @"The JIT helper is missing from this installation. Reinstall Amethyst and keep its app extensions when your signing tool asks.";
    }
    if (NSClassFromString(@"NSExtension") == nil) {
        dlopen("/System/Library/Frameworks/ExtensionFoundation.framework/ExtensionFoundation", RTLD_NOW);
    }
    if (NSClassFromString(@"NSExtension") == nil) {
        return @"iOS did not provide the extension API the JIT helper needs.";
    }
    return nil;
}

// One extension request per call. The request goes to the helper as JSON in the input item's
// userInfo, and the helper answers with JSON in the item it completes the request with.
+ (void)sendRequest:(NSDictionary *)json completion:(AMEJITHelperCompletion)completion {
    NSString *reason = [self helperUnavailableReason];
    if (reason != nil) {
        completion(NO, reason, nil);
        return;
    }

    NSString *identifier = [self helperIdentifier];
    NSError *error = nil;
    id (*factory)(id, SEL, NSString *, NSError **) = (void *)objc_msgSend;
    id helper = factory(NSClassFromString(@"NSExtension"), NSSelectorFromString(@"extensionWithIdentifier:error:"), identifier, &error);
    if (helper == nil) {
        completion(NO, [NSString stringWithFormat:@"The JIT helper (%@) could not be found: %@", identifier, error.localizedDescription ?: @"unknown error"], nil);
        return;
    }

    NSData *body = [NSJSONSerialization dataWithJSONObject:json options:0 error:&error];
    if (body == nil) {
        completion(NO, @"The request for the JIT helper could not be encoded.", nil);
        return;
    }

    static dispatch_once_t once;
    dispatch_once(&once, ^{ sRunningExtensions = [NSMutableArray new]; });
    @synchronized (sRunningExtensions) {
        [sRunningExtensions addObject:helper];
    }

    // Exactly one of the completion, cancellation and interruption blocks reports the result.
    __block BOOL finished = NO;
    void (^finish)(BOOL, NSString *, NSNumber *) = ^(BOOL success, NSString *message, NSNumber *txm) {
        @synchronized (sRunningExtensions) {
            if (finished) {
                return;
            }
            finished = YES;
            [sRunningExtensions removeObject:helper];
        }
        completion(success, message, txm);
    };

    void (*setBlock)(id, SEL, id) = (void *)objc_msgSend;
    setBlock(helper, NSSelectorFromString(@"setRequestCompletionBlock:"), ^(NSUUID *uuid, NSArray *items) {
        NSExtensionItem *item = items.firstObject;
        NSData *payload = [item.userInfo[kResponseKey] isKindOfClass:NSData.class] ? item.userInfo[kResponseKey] : nil;
        NSDictionary *response = payload ? [NSJSONSerialization JSONObjectWithData:payload options:0 error:nil] : nil;
        if (![response isKindOfClass:NSDictionary.class]) {
            finish(NO, @"The JIT helper returned no result.", nil);
            return;
        }
        NSNumber *txm = [response[@"txmPresent"] isKindOfClass:NSNumber.class] ? response[@"txmPresent"] : nil;
        finish([response[@"success"] boolValue], [response[@"message"] isKindOfClass:NSString.class] ? response[@"message"] : @"", txm);
    });
    setBlock(helper, NSSelectorFromString(@"setRequestCancellationBlock:"), ^(NSUUID *uuid, NSError *cancelError) {
        finish(NO, [NSString stringWithFormat:@"The JIT helper stopped: %@", cancelError.localizedDescription ?: @"the request was cancelled"], nil);
    });
    setBlock(helper, NSSelectorFromString(@"setRequestInterruptionBlock:"), ^(NSUUID *uuid) {
        finish(NO, @"The JIT helper stopped unexpectedly. Try again.", nil);
    });

    NSExtensionItem *item = [NSExtensionItem new];
    item.userInfo = @{kRequestKey: body};
    void (*begin)(id, SEL, NSArray *, id) = (void *)objc_msgSend;
    begin(helper, NSSelectorFromString(@"beginExtensionRequestWithInputItems:completion:"), @[item], ^(NSUUID *uuid) {
        if (uuid == nil) {
            finish(NO, @"iOS refused to start the JIT helper.", nil);
        }
    });
}

+ (void)runOperation:(NSString *)operation targetPID:(NSNumber *)targetPID script:(NSData *)script forceScript:(BOOL)forceScript completion:(AMEJITHelperCompletion)completion {
    NSMutableDictionary *json = [NSMutableDictionary dictionaryWithObject:operation forKey:@"operation"];
    if (targetPID != nil) {
        json[@"targetPID"] = targetPID;
    }
    if (script.length > 0) {
        json[@"scriptBase64"] = [script base64EncodedStringWithOptions:0];
    }
    if (forceScript) {
        json[@"forceScript"] = @YES;
    }
    if (![operation isEqualToString:@"resetDDI"]) {
        // Pairing data is sent to the helper and never logged.
        NSData *pairing = [NSData dataWithContentsOfURL:self.pairingFileURL];
        if (pairing.length == 0) {
            completion(NO, @"Import a valid pairing file before enabling JIT.", nil);
            return;
        }
        json[@"pairingData"] = [pairing base64EncodedStringWithOptions:0];
    }
    [self sendRequest:json completion:completion];
}

+ (void)prepareDeviceWithCompletion:(AMEJITHelperCompletion)completion {
    [self runOperation:@"prepare" targetPID:nil script:nil forceScript:NO completion:completion];
}

+ (void)enableJITWithScript:(NSData *)script forceScript:(BOOL)forceScript completion:(AMEJITHelperCompletion)completion {
    [self runOperation:@"enable" targetPID:@(getpid()) script:script forceScript:forceScript completion:completion];
}

+ (void)resetDDIWithCompletion:(AMEJITHelperCompletion)completion {
    [self runOperation:@"resetDDI" targetPID:nil script:nil forceScript:NO completion:completion];
}

@end
