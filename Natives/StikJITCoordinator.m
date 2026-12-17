#import "StikJITCoordinator.h"

#include <stdlib.h>

// Security framework SPI (not in the public iOS headers).
extern void *SecTaskCreateFromSelf(CFAllocatorRef allocator);
extern CFTypeRef SecTaskCopyValueForEntitlement(void *task, CFStringRef entitlement, CFErrorRef *error);

static NSString *const kStikJITErrorDomain = @"AmethystStikJIT";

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

@end
