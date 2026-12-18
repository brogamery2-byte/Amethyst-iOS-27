#import <UniformTypeIdentifiers/UniformTypeIdentifiers.h>
#import <arpa/inet.h>
#import <ifaddrs.h>
#include <string.h>
#include <sys/socket.h>

#import "StikJITCoordinator.h"
#import "StikJITSetupViewController.h"

typedef NS_ENUM(NSInteger, SJState) {
    SJStateUnknown,
    SJStateOK,
    SJStateFail,
    SJStateBusy,
};

// LocalDevVPN routes 10.7.0.1 through its tunnel. Ask the kernel which local address it would
// use to reach that host, and check whether that address belongs to a tunnel (utun) interface.
// This is a hint only: another VPN that captures all traffic also passes, and Prepare JIT is the real test.
static BOOL SJLocalDevVPNDetected(void) {
    int fd = socket(AF_INET, SOCK_DGRAM, 0);
    if (fd < 0) {
        return NO;
    }

    struct sockaddr_in peer;
    memset(&peer, 0, sizeof(peer));
    peer.sin_len = sizeof(peer);
    peer.sin_family = AF_INET;
    peer.sin_port = htons(9);
    inet_pton(AF_INET, "10.7.0.1", &peer.sin_addr);

    BOOL viaTunnel = NO;
    struct sockaddr_in local;
    socklen_t length = sizeof(local);
    // connect() on a UDP socket only selects a route; it sends nothing.
    if (connect(fd, (struct sockaddr *)&peer, sizeof(peer)) == 0 &&
        getsockname(fd, (struct sockaddr *)&local, &length) == 0) {
        struct ifaddrs *list = NULL;
        if (getifaddrs(&list) == 0) {
            for (struct ifaddrs *entry = list; entry != NULL; entry = entry->ifa_next) {
                if (entry->ifa_addr == NULL || entry->ifa_addr->sa_family != AF_INET) {
                    continue;
                }
                if (((struct sockaddr_in *)entry->ifa_addr)->sin_addr.s_addr == local.sin_addr.s_addr) {
                    viaTunnel = strncmp(entry->ifa_name, "utun", 4) == 0;
                    break;
                }
            }
            freeifaddrs(list);
        }
    }
    close(fd);
    return viaTunnel;
}

@interface StikJITSetupViewController () <UIDocumentPickerDelegate>
@property(nonatomic) SJState prepareState;
@property(nonatomic, copy) NSString *prepareDetail;
@property(nonatomic, strong) NSNumber *txmPresent;
@property(nonatomic) BOOL busy;
@property(nonatomic, strong) NSNumber *lastVPN;
@end

@implementation StikJITSetupViewController

- (instancetype)init {
    return [super initWithStyle:UITableViewStyleInsetGrouped];
}

- (void)viewDidLoad {
    [super viewDidLoad];
    self.title = @"Built-in JIT setup";
    self.navigationItem.rightBarButtonItem = [[UIBarButtonItem alloc] initWithBarButtonSystemItem:UIBarButtonSystemItemDone target:self action:@selector(dismissSelf)];
    [NSNotificationCenter.defaultCenter addObserver:self selector:@selector(reloadStatus) name:UIApplicationDidBecomeActiveNotification object:nil];
}

- (void)dealloc {
    [NSNotificationCenter.defaultCenter removeObserver:self];
}

- (void)dismissSelf {
    [self dismissViewControllerAnimated:YES completion:nil];
}

- (void)reloadStatus {
    [self.tableView reloadData];
}

#pragma mark - Status rows

- (NSArray<NSDictionary *> *)requirements {
    BOOL osOK = [NSProcessInfo.processInfo isOperatingSystemAtLeastVersion:(NSOperatingSystemVersion){17, 4, 0}];
    BOOL taskAllow = [StikJITCoordinator hasGetTaskAllow];
    BOOL paired = [StikJITCoordinator hasPairingFile];
    BOOL vpnDetected = SJLocalDevVPNDetected();
    // A Prepare JIT result is only valid while the tunnel state is the one it ran under.
    if (self.lastVPN != nil && self.lastVPN.boolValue != vpnDetected && self.prepareState != SJStateBusy) {
        self.prepareState = SJStateUnknown;
        self.prepareDetail = nil;
    }
    self.lastVPN = @(vpnDetected);
    BOOL vpnConfirmed = self.prepareState == SJStateOK;

    SJState txmState = SJStateUnknown;
    NSString *txmDetail = @"Run Prepare JIT to find out.";
    if (self.txmPresent != nil) {
        txmState = SJStateOK;
        txmDetail = self.txmPresent.boolValue ? @"Present: the JIT script will be used." : @"Not present.";
    }

    return @[
        @{@"title": @"iOS 17.4 or later",
          @"detail": osOK ? @"Supported." : @"Built-in StikJIT needs iOS 17.4 or later.",
          @"state": @(osOK ? SJStateOK : SJStateFail)},
        @{@"title": @"Signed with get-task-allow",
          @"detail": taskAllow ? @"Present." : @"Missing. Reinstall Amethyst with a signing method that keeps this entitlement.",
          @"state": @(taskAllow ? SJStateOK : SJStateFail)},
        @{@"title": @"Developer Mode",
          @"detail": @"The app can't check this. Turn it on in Settings > Privacy & Security.",
          @"state": @(SJStateUnknown)},
        @{@"title": @"Pairing file",
          @"detail": paired ? @"Imported." : @"Not imported. Use Import pairing file below.",
          @"state": @(paired ? SJStateOK : SJStateFail)},
        @{@"title": @"LocalDevVPN",
          @"detail": vpnDetected ? @"Detected." : (vpnConfirmed ? @"Reachable (confirmed by Prepare JIT)." : @"Not detected. Open LocalDevVPN and connect."),
          @"state": @((vpnDetected || vpnConfirmed) ? SJStateOK : SJStateFail)},
        @{@"title": @"Device and developer disk image",
          @"detail": self.prepareDetail ?: @"Not checked yet. Run Prepare JIT.",
          @"state": @(self.prepareState)},
        @{@"title": @"TXM/SPTM",
          @"detail": txmDetail,
          @"state": @(txmState)},
    ];
}

- (UIView *)accessoryForState:(SJState)state {
    if (state == SJStateBusy) {
        UIActivityIndicatorView *spinner = [[UIActivityIndicatorView alloc] initWithActivityIndicatorStyle:UIActivityIndicatorViewStyleMedium];
        [spinner startAnimating];
        return spinner;
    }
    NSString *name = @"questionmark.circle";
    UIColor *color = UIColor.secondaryLabelColor;
    if (state == SJStateOK) {
        name = @"checkmark.circle.fill";
        color = UIColor.systemGreenColor;
    } else if (state == SJStateFail) {
        name = @"xmark.circle.fill";
        color = UIColor.systemRedColor;
    }
    UIImageSymbolConfiguration *config = [UIImageSymbolConfiguration configurationWithScale:UIImageSymbolScaleLarge];
    UIImageView *view = [[UIImageView alloc] initWithImage:[UIImage systemImageNamed:name withConfiguration:config]];
    view.tintColor = color;
    return view;
}

#pragma mark - Table view

- (NSInteger)numberOfSectionsInTableView:(UITableView *)tableView {
    return 2;
}

- (NSInteger)tableView:(UITableView *)tableView numberOfRowsInSection:(NSInteger)section {
    return section == 0 ? self.requirements.count : 3;
}

- (NSString *)tableView:(UITableView *)tableView titleForHeaderInSection:(NSInteger)section {
    return section == 0 ? @"Requirements" : @"Actions";
}

- (NSString *)tableView:(UITableView *)tableView titleForFooterInSection:(NSInteger)section {
    if (section == 0) {
        return nil;
    }
    return @"Before the first use: turn on Developer Mode, connect LocalDevVPN, and import a pairing file made with a tool such as idevice_pair. Prepare JIT downloads and mounts the developer disk image, which lasts until the device restarts.";
}

- (UITableViewCell *)tableView:(UITableView *)tableView cellForRowAtIndexPath:(NSIndexPath *)indexPath {
    UITableViewCell *cell = [[UITableViewCell alloc] initWithStyle:UITableViewCellStyleSubtitle reuseIdentifier:nil];
    cell.detailTextLabel.numberOfLines = 0;
    cell.detailTextLabel.textColor = UIColor.secondaryLabelColor;

    if (indexPath.section == 0) {
        NSDictionary *row = self.requirements[indexPath.row];
        cell.textLabel.text = row[@"title"];
        cell.detailTextLabel.text = row[@"detail"];
        cell.accessoryView = [self accessoryForState:[row[@"state"] integerValue]];
        cell.selectionStyle = UITableViewCellSelectionStyleNone;
        return cell;
    }

    NSArray<NSString *> *titles = @[@"Import pairing file...", @"Prepare JIT", @"Reset developer disk image"];
    cell.textLabel.text = titles[indexPath.row];
    BOOL destructive = indexPath.row == 2;
    cell.textLabel.textColor = self.busy ? UIColor.tertiaryLabelColor : (destructive ? UIColor.systemRedColor : self.view.tintColor);
    cell.userInteractionEnabled = !self.busy;
    return cell;
}

- (void)tableView:(UITableView *)tableView didSelectRowAtIndexPath:(NSIndexPath *)indexPath {
    [tableView deselectRowAtIndexPath:indexPath animated:YES];
    if (indexPath.section != 1 || self.busy) {
        return;
    }
    switch (indexPath.row) {
        case 0: [self importPairingFile]; break;
        case 1: [self prepareJIT]; break;
        case 2: [self confirmResetDDI]; break;
    }
}

#pragma mark - Actions

- (void)showMessage:(NSString *)title message:(NSString *)message {
    UIAlertController *alert = [UIAlertController alertControllerWithTitle:title message:message preferredStyle:UIAlertControllerStyleAlert];
    [alert addAction:[UIAlertAction actionWithTitle:@"OK" style:UIAlertActionStyleDefault handler:nil]];
    [self presentViewController:alert animated:YES completion:nil];
}

- (void)importPairingFile {
    UIDocumentPickerViewController *picker = [[UIDocumentPickerViewController alloc] initForOpeningContentTypes:@[UTTypeItem] asCopy:YES];
    picker.delegate = self;
    picker.allowsMultipleSelection = NO;
    [self presentViewController:picker animated:YES completion:nil];
}

- (void)documentPicker:(UIDocumentPickerViewController *)controller didPickDocumentsAtURLs:(NSArray<NSURL *> *)urls {
    NSError *error = nil;
    if ([StikJITCoordinator importPairingFileFromURL:urls.firstObject error:&error]) {
        // A new pairing file invalidates whatever Prepare JIT reported before.
        self.prepareState = SJStateUnknown;
        self.prepareDetail = nil;
        self.txmPresent = nil;
        [self.tableView reloadData];
    } else {
        [self showMessage:@"Could not import pairing file" message:error.localizedDescription ?: @"Unknown error."];
    }
}

- (void)setBusy:(BOOL)busy {
    _busy = busy;
    [self.tableView reloadData];
}

- (void)prepareJIT {
    NSString *reason = [StikJITCoordinator preflightErrorForMethod:AMEJITMethodBuiltInStikJIT];
    if (reason == nil) {
        reason = [StikJITCoordinator helperUnavailableReason];
    }
    if (reason != nil) {
        self.prepareState = SJStateFail;
        self.prepareDetail = reason;
        [self.tableView reloadData];
        return;
    }

    self.prepareState = SJStateBusy;
    self.prepareDetail = @"Connecting to the device and preparing the developer disk image...";
    self.busy = YES;
    [StikJITCoordinator prepareDeviceWithCompletion:^(BOOL success, NSString *message, NSNumber *txmPresent) {
        dispatch_async(dispatch_get_main_queue(), ^{
            self.prepareState = success ? SJStateOK : SJStateFail;
            self.prepareDetail = message.length > 0 ? message : (success ? @"Ready." : @"Failed.");
            if (txmPresent != nil) {
                self.txmPresent = txmPresent;
            }
            self.busy = NO;
        });
    }];
}

- (void)confirmResetDDI {
    UIAlertController *alert = [UIAlertController alertControllerWithTitle:@"Reset developer disk image?" message:@"The cached files are deleted and downloaded again the next time you prepare JIT." preferredStyle:UIAlertControllerStyleAlert];
    [alert addAction:[UIAlertAction actionWithTitle:@"Cancel" style:UIAlertActionStyleCancel handler:nil]];
    [alert addAction:[UIAlertAction actionWithTitle:@"Reset" style:UIAlertActionStyleDestructive handler:^(UIAlertAction *action) {
        [self resetDDI];
    }]];
    [self presentViewController:alert animated:YES completion:nil];
}

- (void)resetDDI {
    NSString *reason = [StikJITCoordinator helperUnavailableReason];
    if (reason != nil) {
        [self showMessage:@"Could not reset" message:reason];
        return;
    }
    self.busy = YES;
    [StikJITCoordinator resetDDIWithCompletion:^(BOOL success, NSString *message, NSNumber *txmPresent) {
        dispatch_async(dispatch_get_main_queue(), ^{
            self.busy = NO;
            if (success) {
                self.prepareState = SJStateUnknown;
                self.prepareDetail = nil;
                [self.tableView reloadData];
            }
            [self showMessage:success ? @"Done" : @"Could not reset" message:message];
        });
    }];
}

@end
