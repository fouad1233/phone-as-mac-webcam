import Foundation
import SystemExtensions

// Tiny helper that asks macOS to install (or remove, with --remove) the PhoneCam camera extension.
// It lives inside PhoneCam.app and is the only binary carrying the system-extension entitlement,
// so if macOS refuses that entitlement (no Apple team signature, SIP on) only this helper is affected.
// Prints one line per event: "ok", "approve", or "error: …".

final class Delegate: NSObject, OSSystemExtensionRequestDelegate {
    func request(_ r: OSSystemExtensionRequest, actionForReplacingExtension existing: OSSystemExtensionProperties,
                 withExtension ext: OSSystemExtensionProperties) -> OSSystemExtensionRequest.ReplacementAction { .replace }

    func requestNeedsUserApproval(_ r: OSSystemExtensionRequest) {
        print("approve"); fflush(stdout)
    }

    func request(_ r: OSSystemExtensionRequest, didFinishWithResult result: OSSystemExtensionRequest.Result) {
        print(result == .completed ? "ok" : "reboot"); fflush(stdout)
        exit(0)
    }

    func request(_ r: OSSystemExtensionRequest, didFailWithError error: Error) {
        print("error: \(error.localizedDescription) (\((error as NSError).code))"); fflush(stdout)
        exit(1)
    }
}

let id = "com.phonecam.mac.camera"
let delegate = Delegate()
let request = CommandLine.arguments.contains("--remove")
    ? OSSystemExtensionRequest.deactivationRequest(forExtensionWithIdentifier: id, queue: .main)
    : OSSystemExtensionRequest.activationRequest(forExtensionWithIdentifier: id, queue: .main)
request.delegate = delegate
OSSystemExtensionManager.shared.submitRequest(request)
DispatchQueue.main.asyncAfter(deadline: .now() + 600) { print("error: timed out"); exit(1) }
dispatchMain()
