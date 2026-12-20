#import "LauncherPreferences.h"
#import "PLProfiles.h"
#import "utils.h"

static PLProfiles* current;

@interface PLProfiles()
- (BOOL)normalizeProfileKeys;
@end

@implementation PLProfiles

+ (id)defaultProfiles {
    return @{
        @"profiles": @{
            @"(Default)": @{
                @"name": @"(Default)",
                @"lastVersionId": @"latest-release"
            }
        },
        @"selectedProfile": @"(Default)"
    }.mutableCopy;
}

+ (PLProfiles *)current {
    if (!current) {
        [self updateCurrent];
    }
    return current;
}

+ (void)updateCurrent {
    current = [[PLProfiles alloc] initWithCurrentInstance];
}

+ (id)profile:(NSMutableDictionary *)profile resolveKey:(id)key {
    NSString *value = profile[key];
    if (value.length > 0) {
        //NSDebugLog(@"[PLProfiles] Applying %@: \"%@\"", key, value);
        return value;
    }

    NSDictionary *valueDefaults = @{
        @"javaVersion": @"0",
        @"gameDir": @"."
    };
    if (valueDefaults[key]) {
        return valueDefaults[key];
    }

    NSDictionary *prefDefaults = @{
        @"defaultTouchCtrl": @"control.default_ctrl",
        @"defaultGamepadCtrl": @"control.default_gamepad_ctrl",
        @"javaArgs": @"java.java_args",
        @"renderer": @"video.renderer"
    };
    return getPrefObject(prefDefaults[key]);
}

+ (id)resolveKeyForCurrentProfile:(id)key {
    return [self profile:self.current.selectedProfile resolveKey:key];
}

- (id)initWithCurrentInstance {
    self = [super init];
    self.profilePath = [@(getenv("GAME_DIR")) stringByAppendingPathComponent:@"launcher_profiles.json"];
    self.profileDict = parseJSONFromFile(self.profilePath);
    if (self.profileDict[@"NSErrorObject"]) {
        self.profileDict = PLProfiles.defaultProfiles;
        [self save];
    } else if ([self normalizeProfileKeys]) {
        [self save];
    }

    return self;
}

// The version picker shows a profile's name and then looks the profile up by that text, so a
// profile whose key differs from its name cannot be launched. Re-key those profiles by name.
- (BOOL)normalizeProfileKeys {
    NSMutableDictionary *profiles = self.profileDict[@"profiles"];
    if (![profiles isKindOfClass:NSMutableDictionary.class]) {
        return NO;
    }

    BOOL changed = NO;
    for (NSString *key in profiles.allKeys) {
        NSMutableDictionary *profile = profiles[key];
        NSString *name = [profile isKindOfClass:NSDictionary.class] ? profile[@"name"] : nil;
        if (![name isKindOfClass:NSString.class] || name.length == 0 || [name isEqualToString:key]) {
            continue;
        }
        if (profiles[name] != nil) {
            continue; // renaming would overwrite another profile
        }
        profiles[name] = profile;
        [profiles removeObjectForKey:key];
        if ([self.profileDict[@"selectedProfile"] isEqual:key]) {
            self.profileDict[@"selectedProfile"] = name;
        }
        changed = YES;
    }
    return changed;
}

- (id)profiles {
    return self.profileDict[@"profiles"];
}

- (id)selectedProfile {
    return self.profiles[self.selectedProfileName];
}

- (NSString *)selectedProfileName {
    return (id)self.profileDict[@"selectedProfile"];
}

- (void)setSelectedProfileName:(NSString *)name {
    self.profileDict[@"selectedProfile"] = (id)name;
    [self save];
}

- (void)save {
    saveJSONToFile(self.profileDict, self.profilePath);
}

@end
