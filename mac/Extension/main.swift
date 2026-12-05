import CoreMediaIO
import CoreText
import Foundation
import os.log

// PhoneCam virtual camera (CoreMediaIO camera extension).
// Two streams on one device: a *source* that Zoom/Meet/FaceTime read, and a *sink* that the PhoneCam
// app writes decoded phone frames into. Frames go sink → source untouched (IOSurfaces, no copies).
// With no frames arriving, a "connect your phone" slate is shown instead of a frozen picture.

let log = Logger(subsystem: "com.phonecam.mac.camera", category: "extension")

let sizes: [(Int32, Int32)] = [(1920, 1080), (1280, 720), (3840, 2160)]
let pixelFormat = kCVPixelFormatType_32BGRA

final class Device: NSObject, CMIOExtensionDeviceSource {
    private(set) var device: CMIOExtensionDevice!
    private(set) var source: Stream!
    private(set) var sink: Stream!
    let formats: [CMIOExtensionStreamFormat]
    var activeFormat = 0
    var lastSinkFrame = DispatchTime(uptimeNanoseconds: 0)
    private var slateTimer: DispatchSourceTimer?
    private var slateCache: (Int, CVPixelBuffer)?
    private let queue = DispatchQueue(label: "phonecam.camera", qos: .userInteractive)

    init(name: String) {
        formats = sizes.map { w, h in
            var fd: CMFormatDescription?
            CMVideoFormatDescriptionCreate(allocator: kCFAllocatorDefault, codecType: pixelFormat, width: w, height: h, extensions: nil, formatDescriptionOut: &fd)
            return CMIOExtensionStreamFormat(formatDescription: fd!, maxFrameDuration: CMTime(value: 1, timescale: 15),
                                             minFrameDuration: CMTime(value: 1, timescale: 60), validFrameDurations: nil)
        }
        super.init()
        device = CMIOExtensionDevice(localizedName: name, deviceID: UUID(uuidString: "6A1B4E2C-7D3F-4B8A-9C5E-0F1D2A3B4C5D")!,
                                     legacyDeviceID: nil, source: self)
        source = Stream(name: "PhoneCam", id: UUID(uuidString: "6A1B4E2C-7D3F-4B8A-9C5E-0F1D2A3B4C5E")!, direction: .source, device: self)
        sink = Stream(name: "PhoneCam Input", id: UUID(uuidString: "6A1B4E2C-7D3F-4B8A-9C5E-0F1D2A3B4C5F")!, direction: .sink, device: self)
        try! device.addStream(source.stream)
        try! device.addStream(sink.stream)
    }

    var availableProperties: Set<CMIOExtensionProperty> { [.deviceTransportType, .deviceModel] }

    func deviceProperties(forProperties properties: Set<CMIOExtensionProperty>) throws -> CMIOExtensionDeviceProperties {
        let p = CMIOExtensionDeviceProperties(dictionary: [:])
        if properties.contains(.deviceTransportType) { p.transportType = 0x76697274 } // 'virt'
        if properties.contains(.deviceModel) { p.model = "PhoneCam" }
        return p
    }

    func setDeviceProperties(_ deviceProperties: CMIOExtensionDeviceProperties) throws {}

    // MARK: sink → source

    func startConsuming(_ client: CMIOExtensionClient) {
        // Poll the sink often: a frame waits at most ~4 ms before going out.
        let t = DispatchSource.makeTimerSource(queue: queue)
        t.schedule(deadline: .now(), repeating: .milliseconds(4), leeway: .milliseconds(1))
        var busy = false
        t.setEventHandler { [weak self] in
            guard let self, !busy else { return }
            busy = true
            self.sink.stream.consumeSampleBuffer(from: client) { buffer, sequence, _, _, _ in
                self.queue.async {
                    busy = false
                    guard let buffer else { return }
                    let now = DispatchTime.now()
                    self.lastSinkFrame = now
                    if self.source.streaming {
                        self.source.stream.send(buffer, discontinuity: [], hostTimeInNanoseconds: now.uptimeNanoseconds)
                    }
                    self.sink.stream.notifyScheduledOutputChanged(
                        CMIOExtensionScheduledOutput(sequenceNumber: sequence, hostTimeInNanoseconds: now.uptimeNanoseconds))
                }
            }
        }
        t.resume()
        sink.timer = t
    }

    // MARK: slate when no phone frames arrive

    func startSlate() {
        let t = DispatchSource.makeTimerSource(queue: queue)
        t.schedule(deadline: .now(), repeating: .milliseconds(100))
        t.setEventHandler { [weak self] in
            guard let self, self.source.streaming else { return }
            let now = DispatchTime.now()
            guard now.uptimeNanoseconds - self.lastSinkFrame.uptimeNanoseconds > 1_000_000_000 else { return }
            guard let pb = self.slate(), let sb = sample(pb) else { return }
            self.source.stream.send(sb, discontinuity: [], hostTimeInNanoseconds: now.uptimeNanoseconds)
        }
        t.resume()
        slateTimer = t
    }

    func stopSlate() { slateTimer?.cancel(); slateTimer = nil }

    private func slate() -> CVPixelBuffer? {
        if let (i, pb) = slateCache, i == activeFormat { return pb }
        let (w, h) = sizes[activeFormat]
        var pb: CVPixelBuffer?
        CVPixelBufferCreate(nil, Int(w), Int(h), pixelFormat, [kCVPixelBufferIOSurfacePropertiesKey: [:]] as CFDictionary, &pb)
        guard let pb else { return nil }
        CVPixelBufferLockBaseAddress(pb, [])
        defer { CVPixelBufferUnlockBaseAddress(pb, []) }
        guard let ctx = CGContext(data: CVPixelBufferGetBaseAddress(pb), width: Int(w), height: Int(h), bitsPerComponent: 8,
                                  bytesPerRow: CVPixelBufferGetBytesPerRow(pb), space: CGColorSpaceCreateDeviceRGB(),
                                  bitmapInfo: CGImageAlphaInfo.premultipliedFirst.rawValue | CGBitmapInfo.byteOrder32Little.rawValue) else { return nil }
        let s = CGFloat(h) / 1080
        ctx.setFillColor(CGColor(red: 0.07, green: 0.066, blue: 0.06, alpha: 1))
        ctx.fill(CGRect(x: 0, y: 0, width: Int(w), height: Int(h)))
        let cx = CGFloat(w) / 2, cy = CGFloat(h) / 2 + 60 * s
        ctx.setStrokeColor(CGColor(red: 0.953, green: 0.933, blue: 0.902, alpha: 0.9))
        ctx.setLineWidth(6 * s)
        ctx.strokeEllipse(in: CGRect(x: cx - 70 * s, y: cy - 70 * s, width: 140 * s, height: 140 * s))
        ctx.setFillColor(CGColor(red: 1, green: 0.725, blue: 0.22, alpha: 1))
        ctx.fillEllipse(in: CGRect(x: cx - 30 * s, y: cy - 30 * s, width: 60 * s, height: 60 * s))
        text(ctx, "Waiting for your phone", size: 44 * s, alpha: 1, centerX: cx, y: cy - 150 * s)
        text(ctx, "Open PhoneCam on your Mac and connect the phone with a USB cable", size: 26 * s, alpha: 0.6, centerX: cx, y: cy - 200 * s)
        slateCache = (activeFormat, pb)
        return pb
    }

    private func text(_ ctx: CGContext, _ s: String, size: CGFloat, alpha: CGFloat, centerX: CGFloat, y: CGFloat) {
        let font = CTFontCreateWithName("Helvetica Neue" as CFString, size, nil)
        let attrs: [NSAttributedString.Key: Any] = [.init(kCTFontAttributeName as String): font,
                                                     .init(kCTForegroundColorAttributeName as String): CGColor(red: 0.953, green: 0.933, blue: 0.902, alpha: alpha)]
        let line = CTLineCreateWithAttributedString(NSAttributedString(string: s, attributes: attrs))
        let width = CTLineGetTypographicBounds(line, nil, nil, nil)
        ctx.textPosition = CGPoint(x: centerX - CGFloat(width) / 2, y: y)
        CTLineDraw(line, ctx)
    }
}

func sample(_ pb: CVPixelBuffer) -> CMSampleBuffer? {
    var fd: CMFormatDescription?
    CMVideoFormatDescriptionCreateForImageBuffer(allocator: nil, imageBuffer: pb, formatDescriptionOut: &fd)
    guard let fd else { return nil }
    var timing = CMSampleTimingInfo(duration: .invalid, presentationTimeStamp: CMClockGetTime(CMClockGetHostTimeClock()), decodeTimeStamp: .invalid)
    var sb: CMSampleBuffer?
    CMSampleBufferCreateReadyWithImageBuffer(allocator: nil, imageBuffer: pb, formatDescription: fd, sampleTiming: &timing, sampleBufferOut: &sb)
    return sb
}

final class Stream: NSObject, CMIOExtensionStreamSource {
    private(set) var stream: CMIOExtensionStream!
    unowned let device: Device
    let direction: CMIOExtensionStream.Direction
    var streaming = false
    var timer: DispatchSourceTimer?
    private var client: CMIOExtensionClient?

    init(name: String, id: UUID, direction: CMIOExtensionStream.Direction, device: Device) {
        self.device = device
        self.direction = direction
        super.init()
        stream = CMIOExtensionStream(localizedName: name, streamID: id, direction: direction, clockType: .hostTime, source: self)
    }

    var formats: [CMIOExtensionStreamFormat] { device.formats }

    var availableProperties: Set<CMIOExtensionProperty> {
        var p: Set<CMIOExtensionProperty> = [.streamActiveFormatIndex, .streamFrameDuration]
        if direction == .sink { p.formUnion([.streamSinkBufferQueueSize, .streamSinkBuffersRequiredForStartup, .streamSinkBufferUnderrunCount, .streamSinkEndOfData]) }
        return p
    }

    func streamProperties(forProperties properties: Set<CMIOExtensionProperty>) throws -> CMIOExtensionStreamProperties {
        let p = CMIOExtensionStreamProperties(dictionary: [:])
        if properties.contains(.streamActiveFormatIndex) { p.activeFormatIndex = device.activeFormat }
        if properties.contains(.streamFrameDuration) { p.frameDuration = CMTime(value: 1, timescale: 30) }
        if properties.contains(.streamSinkBufferQueueSize) { p.setPropertyState(CMIOExtensionPropertyState(value: NSNumber(value: 4)), forProperty: .streamSinkBufferQueueSize) }
        if properties.contains(.streamSinkBuffersRequiredForStartup) { p.setPropertyState(CMIOExtensionPropertyState(value: NSNumber(value: 1)), forProperty: .streamSinkBuffersRequiredForStartup) }
        if properties.contains(.streamSinkBufferUnderrunCount) { p.setPropertyState(CMIOExtensionPropertyState(value: NSNumber(value: 0)), forProperty: .streamSinkBufferUnderrunCount) }
        if properties.contains(.streamSinkEndOfData) { p.setPropertyState(CMIOExtensionPropertyState(value: NSNumber(value: 0)), forProperty: .streamSinkEndOfData) }
        return p
    }

    func setStreamProperties(_ p: CMIOExtensionStreamProperties) throws {
        if let i = p.activeFormatIndex, i >= 0, i < sizes.count { device.activeFormat = i }
    }

    func authorizedToStartStream(for client: CMIOExtensionClient) -> Bool {
        self.client = client
        return true
    }

    func startStream() throws {
        streaming = true
        if direction == .sink, let client { device.startConsuming(client) } else { device.startSlate() }
        log.info("start \(self.direction == .sink ? "sink" : "source")")
    }

    func stopStream() throws {
        streaming = false
        timer?.cancel(); timer = nil
        if direction == .source { device.stopSlate() }
    }
}

final class Provider: NSObject, CMIOExtensionProviderSource {
    private(set) var provider: CMIOExtensionProvider!
    private var device: Device!

    override init() {
        super.init()
        provider = CMIOExtensionProvider(source: self, clientQueue: nil)
        device = Device(name: "PhoneCam")
        try! provider.addDevice(device.device)
    }

    func connect(to client: CMIOExtensionClient) throws {}
    func disconnect(from client: CMIOExtensionClient) {}
    var availableProperties: Set<CMIOExtensionProperty> { [.providerManufacturer] }

    func providerProperties(forProperties properties: Set<CMIOExtensionProperty>) throws -> CMIOExtensionProviderProperties {
        let p = CMIOExtensionProviderProperties(dictionary: [:])
        if properties.contains(.providerManufacturer) { p.manufacturer = "PhoneCam" }
        return p
    }

    func setProviderProperties(_ providerProperties: CMIOExtensionProviderProperties) throws {}
}

let provider = Provider()
CMIOExtensionProvider.startService(provider: provider.provider)
CFRunLoopRun()
