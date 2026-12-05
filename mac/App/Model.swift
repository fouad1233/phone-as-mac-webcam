import AVFoundation
import SwiftUI

/// One control as described by the phone (see CameraEngine.buildControls).
struct Control: Identifiable {
    let key, label, group, type, format: String
    let options: [(v: String, l: String)]
    let min, max, step: Double
    let log: Bool
    let raw: [String: Any]
    let condition: [String: String]
    var id: String { key }

    init?(_ d: [String: Any]) {
        guard let key = d["key"] as? String, let type = d["type"] as? String else { return nil }
        self.key = key
        self.type = type
        label = d["label"] as? String ?? key
        group = d["group"] as? String ?? ""
        format = d["format"] as? String ?? ""
        options = (d["options"] as? [[String: Any]] ?? []).map { (v: "\($0["v"] ?? "")", l: "\($0["l"] ?? "")") }
        min = (d["min"] as? NSNumber)?.doubleValue ?? 0
        max = (d["max"] as? NSNumber)?.doubleValue ?? 1
        step = (d["step"] as? NSNumber)?.doubleValue ?? 0
        log = d["log"] as? Bool ?? false
        condition = (d["if"] as? [String: Any] ?? [:]).mapValues { "\($0)" }
        raw = d
    }

    func visible(_ settings: [String: Any]) -> Bool {
        condition.allSatisfy { k, v in settings[k].map { "\($0)" } == v }
    }

    // Slider position 0...1 ↔ value (logarithmic for ISO, shutter, zoom), same math as the phone.
    func position(_ v: Double) -> Double {
        guard max > min else { return 0 }
        if log, min > 0 { return Foundation.log(v / min) / Foundation.log(max / min) }
        return (v - min) / (max - min)
    }

    func value(_ p: Double) -> Double {
        var v = log && min > 0 ? min * pow(max / min, p) : min + p * (max - min)
        if step > 0 { v = (v / step).rounded() * step }
        return Swift.min(max, Swift.max(min, v))
    }

    func text(_ v: Double) -> String {
        switch format {
        case "ev":
            let ev = v * ((raw["evStep"] as? NSNumber)?.doubleValue ?? 1.0 / 3)
            return abs(ev) < 0.05 ? "0" : String(format: "%+.1f", ev)
        case "iso": return "\(Int(v.rounded()))"
        case "shutter": return Control.shutter(v)
        case "focus":
            let diopters = v * ((raw["minFocus"] as? NSNumber)?.doubleValue ?? 10)
            if diopters < 0.05 { return "∞" }
            let m = 1 / diopters
            return m < 1 ? "\(Int((m * 100).rounded())) cm" : String(format: "%.1f m", m)
        case "zoom": return String(format: "%.1f×", v)
        case "kelvin": return "\(Int((v / 50).rounded()) * 50) K"
        case "mbps": return "\(Int(v.rounded())) Mbps"
        default: return String(format: "%.2f", v)
        }
    }

    static func shutter(_ ns: Double) -> String {
        ns >= 5e8 ? String(format: "%.1fs", ns / 1e9) : "1/\(Int((1e9 / ns).rounded()))"
    }
}

/// Everything the window shows. The phone owns the settings; we mirror them and send edits back.
final class Model: ObservableObject {
    @Published var status = "Starting…"
    @Published var streaming = false
    @Published var device: String?
    @Published var controls: [Control] = []
    @Published var settings: [String: Any] = [:]
    @Published var live: [String: Any] = [:]
    @Published var frontCamera = false
    @Published var rotation = 0          // clockwise turn that makes the picture upright (0/90/180/270)
    @Published var flipPreview = false
    @Published var videoSize = CGSize(width: 1920, height: 1080)
    @Published var fps = 0
    @Published var mbps = 0.0
    /// Sensor → USB (measured on the phone) + receive → decoded frame (measured here), in ms.
    @Published var delay: Double?
    private var decodeMs = 0.0

    let display = AVSampleBufferDisplayLayer()
    let camera = VirtualCamera()

    private let link = Link()
    private let decoder = Decoder()
    private var edited: [String: Date] = [:]
    private let counterLock = NSLock()
    private var frameCount = 0, byteCount = 0

    var mirrored: Bool { frontCamera != flipPreview }

    init() {
        display.videoGravity = .resizeAspect
        display.backgroundColor = .black
        link.onStatus = { [weak self] msg, on in DispatchQueue.main.async { self?.status = msg; self?.streaming = on } }
        link.onDevice = { [weak self] name in DispatchQueue.main.async { self?.device = name } }
        link.onConfig = { [weak self] data, hevc in self?.decoder.configure(data, hevc: hevc) }
        link.onFrame = { [weak self] data, _ in
            guard let self else { return }
            let t = CACurrentMediaTime()
            decoder.decode(data)
            decodeMs = decodeMs * 0.9 + (CACurrentMediaTime() - t) * 100   // EMA, in ms
        }
        link.onState = { [weak self] s in DispatchQueue.main.async { self?.apply(state: s) } }
        link.onLive = { [weak self] l in
            DispatchQueue.main.async {
                guard let self else { return }
                self.live = l
                if let phone = (l["latency"] as? NSNumber)?.doubleValue { self.delay = phone + self.decodeMs }
            }
        }
        link.onBytes = { [weak self] n in
            guard let self else { return }
            counterLock.lock(); byteCount += n; counterLock.unlock()
        }
        decoder.onImage = { [weak self] image in self?.show(image) }
        link.start()
        Timer.scheduledTimer(withTimeInterval: 1, repeats: true) { [weak self] _ in self?.tick() }
    }

    // MARK: - edits

    func set(_ key: String, _ value: Any) {
        settings[key] = value
        edited[key] = Date()
        link.send(["set": [key: value]])
    }

    /// `p` is where the user clicked, normalized to the picture as shown; the phone wants stream coordinates.
    func focus(at p: CGPoint) {
        let x = mirrored ? 1 - p.x : p.x, y = p.y
        let s: (CGFloat, CGFloat)
        switch rotation {
        case 90: s = (y, 1 - x)
        case 180: s = (1 - x, 1 - y)
        case 270: s = (1 - y, x)
        default: s = (x, y)
        }
        link.send(["tap": [Double(s.0), Double(s.1)]])
    }

    /// Turns the picture a further 90° clockwise (stored on the phone, so both sides agree).
    func rotateClockwise() { set("turn", String(((Int(string("turn")) ?? 0) + 90) % 360)) }

    /// Size of the picture as shown, i.e. after turning it upright.
    var displaySize: CGSize { rotation % 180 == 0 ? videoSize : CGSize(width: videoSize.height, height: videoSize.width) }

    func string(_ key: String) -> String { settings[key].map { "\($0)" } ?? "" }
    func double(_ key: String) -> Double { (settings[key] as? NSNumber)?.doubleValue ?? Double(string(key)) ?? 0 }
    func bool(_ key: String) -> Bool { settings[key] as? Bool ?? false }
    func control(_ key: String) -> Control? { controls.first { $0.key == key } }

    // MARK: - incoming

    private func apply(state: [String: Any]) {
        if let c = state["controls"] as? [[String: Any]] { controls = c.compactMap(Control.init) }
        frontCamera = state["mirror"] as? Bool ?? false
        rotation = (state["rotation"] as? NSNumber)?.intValue ?? 0
        camera.rotation = rotation
        guard let incoming = state["settings"] as? [String: Any] else { return }
        // Don't let a slightly stale echo yank a slider the user is dragging right now.
        let now = Date()
        var merged = incoming
        for (k, t) in edited where now.timeIntervalSince(t) < 0.6 { merged[k] = settings[k] }
        settings = merged
    }

    private func show(_ image: CVPixelBuffer) {
        counterLock.lock(); frameCount += 1; counterLock.unlock()
        camera.send(image)
        let size = CGSize(width: CVPixelBufferGetWidth(image), height: CVPixelBufferGetHeight(image))
        if size != videoSize { DispatchQueue.main.async { self.videoSize = size } }
        var format: CMVideoFormatDescription?
        CMVideoFormatDescriptionCreateForImageBuffer(allocator: nil, imageBuffer: image, formatDescriptionOut: &format)
        guard let format else { return }
        var timing = CMSampleTimingInfo(duration: .invalid, presentationTimeStamp: CMClockGetTime(CMClockGetHostTimeClock()), decodeTimeStamp: .invalid)
        var sample: CMSampleBuffer?
        CMSampleBufferCreateReadyWithImageBuffer(allocator: nil, imageBuffer: image, formatDescription: format, sampleTiming: &timing, sampleBufferOut: &sample)
        guard let sample else { return }
        if let att = CMSampleBufferGetSampleAttachmentsArray(sample, createIfNecessary: true), CFArrayGetCount(att) > 0 {
            let dict = unsafeBitCast(CFArrayGetValueAtIndex(att, 0), to: CFMutableDictionary.self)
            CFDictionarySetValue(dict, Unmanaged.passUnretained(kCMSampleAttachmentKey_DisplayImmediately).toOpaque(),
                                 Unmanaged.passUnretained(kCFBooleanTrue).toOpaque())
        }
        if display.status == .failed { display.flush() }
        display.enqueue(sample)
    }

    private func tick() {
        counterLock.lock()
        let f = frameCount, b = byteCount
        frameCount = 0; byteCount = 0
        counterLock.unlock()
        fps = f
        mbps = Double(b) * 8 / 1e6
    }
}
