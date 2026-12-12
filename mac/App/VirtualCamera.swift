import CoreImage
import CoreMediaIO
import Foundation

/// Feeds decoded phone frames into a virtual camera's *sink* stream, so video apps can pick it as a
/// webcam. Prefers PhoneCam's own camera extension; falls back to OBS Virtual Camera (already
/// signed by OBS, so it works without disabling SIP — it only has to be approved once).
final class VirtualCamera: ObservableObject {
    static let ownName = "PhoneCam"
    static let obsName = "OBS Virtual Camera"

    @Published private(set) var target: String?        // device name being fed, nil = none found
    @Published var installMessage: String?
    @Published var installing = false

    var rotation = 0   // clockwise degrees to turn frames upright
    private var device: CMIODeviceID = 0
    private var sinkStream: CMIOStreamID = 0
    private var sourceStream: CMIOStreamID = 0
    private var queue: CMSimpleQueue?
    private var outSize = CGSize(width: 1920, height: 1080)
    private var outFormat = kCVPixelFormatType_32BGRA
    private var pool: CVPixelBufferPool?
    private let ci = CIContext(options: [.workingColorSpace: NSNull(), .cacheIntermediates: false])
    private let work = DispatchQueue(label: "phonecam.vcam", qos: .userInteractive)
    private var busy = false

    init() {
        Timer.scheduledTimer(withTimeInterval: 2, repeats: true) { [weak self] _ in self?.scan() }
        scan()
    }

    // MARK: - frames

    func send(_ frame: CVPixelBuffer) {
        work.async { [self] in
            guard let queue, !busy else { return }
            guard CMSimpleQueueGetCount(queue) < CMSimpleQueueGetCapacity(queue) else { return } // consumer is behind: drop
            busy = true
            defer { busy = false }
            guard let out = render(frame), let sb = Self.sample(out) else { return }
            CMSimpleQueueEnqueue(queue, element: Unmanaged.passRetained(sb).toOpaque())
        }
    }

    /// Scale to the format the video app picked (letterboxed if aspect differs), turn if needed. One GPU pass.
    private func render(_ src: CVPixelBuffer) -> CVPixelBuffer? {
        if pool == nil {
            let attrs: [CFString: Any] = [kCVPixelBufferWidthKey: Int(outSize.width), kCVPixelBufferHeightKey: Int(outSize.height),
                                          kCVPixelBufferPixelFormatTypeKey: outFormat, kCVPixelBufferIOSurfacePropertiesKey: [:] as CFDictionary]
            CVPixelBufferPoolCreate(nil, nil, attrs as CFDictionary, &pool)
        }
        guard let pool else { return nil }
        var out: CVPixelBuffer?
        CVPixelBufferPoolCreatePixelBuffer(nil, pool, &out)
        guard let out else { return nil }
        var img = CIImage(cvPixelBuffer: src)
        switch rotation {
        case 90: img = img.oriented(.right)
        case 180: img = img.oriented(.down)
        case 270: img = img.oriented(.left)
        default: break
        }
        let e = img.extent
        let s = min(outSize.width / e.width, outSize.height / e.height)
        img = img.transformed(by: CGAffineTransform(translationX: -e.minX, y: -e.minY))
            .transformed(by: CGAffineTransform(scaleX: s, y: s))
            .transformed(by: CGAffineTransform(translationX: (outSize.width - e.width * s) / 2, y: (outSize.height - e.height * s) / 2))
        let canvas = CGRect(origin: .zero, size: outSize)
        if img.extent.integral != canvas { img = img.composited(over: CIImage(color: .black).cropped(to: canvas)) }
        ci.render(img, to: out, bounds: canvas, colorSpace: nil)
        return out
    }

    private static func sample(_ pb: CVPixelBuffer) -> CMSampleBuffer? {
        var fd: CMFormatDescription?
        CMVideoFormatDescriptionCreateForImageBuffer(allocator: nil, imageBuffer: pb, formatDescriptionOut: &fd)
        guard let fd else { return nil }
        var timing = CMSampleTimingInfo(duration: .invalid, presentationTimeStamp: CMClockGetTime(CMClockGetHostTimeClock()), decodeTimeStamp: .invalid)
        var sb: CMSampleBuffer?
        CMSampleBufferCreateReadyWithImageBuffer(allocator: nil, imageBuffer: pb, formatDescription: fd, sampleTiming: &timing, sampleBufferOut: &sb)
        return sb
    }

    // MARK: - finding the device (CoreMediaIO C API)

    private func scan() {
        work.async { [self] in
            let devices = Self.devices()
            let own = devices.first { $0.1 == Self.ownName }
            let pick = own ?? devices.first { $0.1 == Self.obsName }
            if let pick, pick.0 == device {
                refreshFormat()
                return
            }
            if pick == nil && device == 0 { return }
            detach()
            if let pick { attach(pick.0, name: pick.1) }
        }
    }

    private func attach(_ dev: CMIODeviceID, name: String) {
        let streams: [CMIOStreamID] = Self.array(dev, CMIOObjectPropertySelector(kCMIODevicePropertyStreams))
        guard streams.count >= 2 else { return }
        // The sink is the stream we send frames into: direction 0 ("output" from the Mac's side). Direction 1 is the
        // camera stream video apps read; feeding that one sends nothing (it's how OBS Virtual Camera stayed empty).
        let sink = streams.first { Self.value(UInt32.self, $0, CMIOObjectPropertySelector(kCMIOStreamPropertyDirection)) == 0 } ?? streams[1]
        let source = streams.first { $0 != sink } ?? streams[0]
        var q: Unmanaged<CMSimpleQueue>?
        guard CMIOStreamCopyBufferQueue(sink, { _, _, _ in }, nil, &q) == noErr, let q else { return }
        queue = q.takeRetainedValue()
        guard CMIODeviceStartStream(dev, sink) == noErr else { queue = nil; return }
        device = dev; sinkStream = sink; sourceStream = source
        refreshFormat()
        DispatchQueue.main.async { self.target = name; self.installMessage = nil }
    }

    private func detach() {
        if device != 0 { CMIODeviceStopStream(device, sinkStream) }
        device = 0; queue = nil
        DispatchQueue.main.async { self.target = nil }
    }

    /// Match whatever resolution/pixel format the video app selected on the camera.
    private func refreshFormat() {
        var addr = Self.address(CMIOObjectPropertySelector(kCMIOStreamPropertyFormatDescription))
        var fd: Unmanaged<CMFormatDescription>?
        var used: UInt32 = 0
        let size = UInt32(MemoryLayout<Unmanaged<CMFormatDescription>?>.size)
        guard CMIOObjectGetPropertyData(sourceStream, &addr, 0, nil, size, &used, &fd) == noErr, let f = fd?.takeRetainedValue() else { return }
        let dims = CMVideoFormatDescriptionGetDimensions(f)
        let newSize = CGSize(width: Int(dims.width), height: Int(dims.height))
        let newFormat = CMFormatDescriptionGetMediaSubType(f)
        if newSize != outSize || newFormat != outFormat {
            outSize = newSize; outFormat = newFormat; pool = nil
        }
    }

    private static func devices() -> [(CMIODeviceID, String)] {
        let ids: [CMIODeviceID] = array(CMIOObjectID(kCMIOObjectSystemObject), CMIOObjectPropertySelector(kCMIOHardwarePropertyDevices))
        return ids.map { ($0, name($0)) }
    }

    private static func name(_ obj: CMIOObjectID) -> String {
        var addr = address(CMIOObjectPropertySelector(kCMIOObjectPropertyName))
        var name: Unmanaged<CFString>?
        var used: UInt32 = 0
        guard CMIOObjectGetPropertyData(obj, &addr, 0, nil, UInt32(MemoryLayout<Unmanaged<CFString>?>.size), &used, &name) == noErr,
              let n = name?.takeRetainedValue() else { return "" }
        return n as String
    }

    private static func array<T: FixedWidthInteger>(_ obj: CMIOObjectID, _ sel: CMIOObjectPropertySelector) -> [T] {
        var addr = address(sel)
        var size: UInt32 = 0
        guard CMIOObjectGetPropertyDataSize(obj, &addr, 0, nil, &size) == noErr, size > 0 else { return [] }
        var out = [T](repeating: 0, count: Int(size) / MemoryLayout<T>.size)
        var used: UInt32 = 0
        guard CMIOObjectGetPropertyData(obj, &addr, 0, nil, size, &used, &out) == noErr else { return [] }
        return out
    }

    private static func value<T: FixedWidthInteger>(_: T.Type, _ obj: CMIOObjectID, _ sel: CMIOObjectPropertySelector) -> T? {
        var addr = address(sel)
        var v: T = 0
        var used: UInt32 = 0
        return CMIOObjectGetPropertyData(obj, &addr, 0, nil, UInt32(MemoryLayout<T>.size), &used, &v) == noErr ? v : nil
    }

    private static func address(_ sel: CMIOObjectPropertySelector) -> CMIOObjectPropertyAddress {
        CMIOObjectPropertyAddress(mSelector: sel, mScope: CMIOObjectPropertyScope(kCMIOObjectPropertyScopeGlobal),
                                  mElement: CMIOObjectPropertyElement(kCMIOObjectPropertyElementMain))
    }

    // MARK: - installing PhoneCam's own camera extension

    func install(remove: Bool = false) {
        guard let helper = Bundle.main.url(forAuxiliaryExecutable: "phonecam-camera-installer") else { return }
        installing = true
        installMessage = remove ? "Removing…" : "Installing…"
        DispatchQueue.global().async {
            let p = Process()
            p.executableURL = helper
            if remove { p.arguments = ["--remove"] }
            let pipe = Pipe()
            p.standardOutput = pipe
            p.standardError = pipe
            pipe.fileHandleForReading.readabilityHandler = { h in
                let line = String(decoding: h.availableData, as: UTF8.self).trimmingCharacters(in: .whitespacesAndNewlines)
                if !line.isEmpty { DispatchQueue.main.async { self.installMessage = Self.explain(line, remove: remove) } }
            }
            do { try p.run() } catch {
                DispatchQueue.main.async { self.installMessage = "Couldn't start the installer: \(error.localizedDescription)" }
            }
            p.waitUntilExit()
            pipe.fileHandleForReading.readabilityHandler = nil
            if p.terminationReason == .uncaughtSignal || p.terminationStatus == 9 || p.terminationStatus == 137 {
                DispatchQueue.main.async { self.installMessage = Self.explain("killed", remove: remove) }
            }
            DispatchQueue.main.async { self.installing = false }
        }
    }

    private static func explain(_ line: String, remove: Bool) -> String {
        if line == "ok" { return remove ? "Removed." : "Installed. Pick “PhoneCam” as the camera in your video app." }
        if line == "approve" { return "Almost done: open System Settings → General → Login Items & Extensions → Camera Extensions and turn on PhoneCam." }
        if line == "reboot" { return "Restart your Mac to finish." }
        if line == "killed" || ["(2)", "(8)", "(9)", "(10)"].contains(where: line.contains) {
            return "macOS refused the camera extension because PhoneCam isn't signed by an Apple developer account. See “Virtual camera” in the README: disable SIP once, or use OBS Virtual Camera."
        }
        if line.contains("(3)") { return "Move PhoneCam to the Applications folder first, then try again." }
        if line.contains("(4)") { return "The camera extension is missing from this build of PhoneCam." }
        return line.replacingOccurrences(of: "error: ", with: "")
    }
}
