// SPDX-License-Identifier: GPL-3.0-or-later
//
// Amethyst's Built-in StikJIT helper: a classic app extension (PlugIns/AmethystJITHelper.appex)
// that the app starts by bundle ID. StikJIT attaches a debugger to the app, and a process cannot
// debug itself without deadlocking, so this work runs in its own process.
//
// One request per extension request: the JSON request is the "AmethystJITRequest" entry of the
// first input item's userInfo, and the JSON response goes back as "AmethystJITResponse".
// An enable request completes only once the JIT script has detached.

import Foundation
import StikJIT

enum AmethystJITKey {
    static let request = "AmethystJITRequest"
    static let response = "AmethystJITResponse"
}

struct AmethystJITRequest: Codable {
    enum Operation: String, Codable {
        case prepare
        case enable
        case resetDDI
    }

    let operation: Operation
    let targetPID: Int32?
    let pairingData: Data?
    let scriptBase64: String?
    let forceScript: Bool?
}

struct AmethystJITResponse: Codable {
    let success: Bool
    let message: String
    let txmPresent: Bool?
}

private enum AmethystJITWork {
    // StikJIT's calls are synchronous and blocking, so they all run on one serial queue.
    static let queue = DispatchQueue(label: "org.angelauramc.amethyst.jit-helper")

    static func failure(_ message: String) -> AmethystJITResponse {
        AmethystJITResponse(success: false, message: message, txmPresent: StikJIT.isTXMPresent)
    }

    static func handle(_ request: AmethystJITRequest) -> AmethystJITResponse {
        let manager = FileManager.default
        let root = manager.urls(for: .libraryDirectory, in: .userDomainMask)[0]
            .appendingPathComponent("StikJIT", isDirectory: true)
        let paths = DDIPaths.default(in: root)

        do {
            try manager.createDirectory(at: root, withIntermediateDirectories: true)

            if request.operation == .resetDDI {
                try StikJIT.resetCachedDDI(at: paths)
                return AmethystJITResponse(success: true,
                                           message: "Developer Disk Image cache reset.",
                                           txmPresent: StikJIT.isTXMPresent)
            }

            guard let pairingData = request.pairingData, !pairingData.isEmpty else {
                return failure("No pairing file was provided.")
            }
            // The pairing file only lives on disk for the duration of this call. Never log it.
            let pairingURL = root.appendingPathComponent("pairingFile-\(UUID().uuidString).plist")
            try pairingData.write(to: pairingURL, options: .atomic)
            defer { try? manager.removeItem(at: pairingURL) }

            switch request.operation {
            case .prepare:
                let readiness = StikJIT.prepareDevice(
                    pairingFile: pairingURL,
                    paths: paths,
                    progress: { NSLog("[AmethystJIT] prepare: %@", String(describing: $0)) })
                switch readiness {
                case .ready(let security):
                    return AmethystJITResponse(success: true,
                                               message: "LocalDevVPN is reachable and the Developer Disk Image is ready.",
                                               txmPresent: security.isTXMPresent)
                case .unreachable(let reason), .preparationFailed(let reason):
                    return failure(reason)
                @unknown default:
                    return failure("StikJIT returned an unknown preparation state.")
                }

            case .enable:
                guard let targetPID = request.targetPID,
                      let script = request.scriptBase64, !script.isEmpty else {
                    return failure("The target process or the JIT script was not provided.")
                }
                try StikJIT.enableJIT(
                    targetPID: targetPID,
                    pairingFile: pairingURL,
                    ddiPaths: paths,
                    script: .customBase64(script),
                    forceScript: request.forceScript ?? false,
                    preparationProgress: { NSLog("[AmethystJIT] prepare: %@", String(describing: $0)) },
                    progress: { NSLog("[AmethystJIT] %@", $0) })
                return AmethystJITResponse(success: true,
                                           message: "JIT is enabled and the helper has detached.",
                                           txmPresent: StikJIT.isTXMPresent)

            case .resetDDI:
                return failure("Unexpected request.")
            }
        } catch {
            return failure(error.localizedDescription)
        }
    }
}

/// NSExtensionPrincipalClass (see Info.plist).
@objc(AmethystJITHelperHandler)
final class AmethystJITHelperHandler: NSObject, NSExtensionRequestHandling {
    func beginRequest(with context: NSExtensionContext) {
        let item = context.inputItems.first as? NSExtensionItem
        let data = item?.userInfo?[AmethystJITKey.request] as? Data
        let request = data.flatMap { try? JSONDecoder().decode(AmethystJITRequest.self, from: $0) }

        AmethystJITWork.queue.async {
            let response: AmethystJITResponse
            if let request {
                response = AmethystJITWork.handle(request)
            } else {
                response = AmethystJITResponse(success: false,
                                               message: "The JIT helper received no valid request.",
                                               txmPresent: nil)
            }
            let reply = NSExtensionItem()
            reply.userInfo = [AmethystJITKey.response: (try? JSONEncoder().encode(response)) ?? Data()]
            context.completeRequest(returningItems: [reply], completionHandler: nil)
        }
    }
}
