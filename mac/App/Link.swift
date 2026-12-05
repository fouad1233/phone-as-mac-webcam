import Foundation
import Darwin

/// Talks to the phone over the USB cable: finds adb, installs/launches PhoneCam on the phone,
/// forwards the port, then reads packets [type:1][len:4 BE][payload] (see Streamer.java).
final class Link {
    static let port: UInt16 = 27183

    var onStatus: (String, Bool) -> Void = { _, _ in }      // message, streaming
    var onDevice: (String?) -> Void = { _ in }
    var onConfig: (Data, Bool) -> Void = { _, _ in }        // parameter sets, hevc
    var onFrame: (Data, Bool) -> Void = { _, _ in }         // annex-b, keyframe
    var onState: ([String: Any]) -> Void = { _ in }
    var onLive: ([String: Any]) -> Void = { _ in }
    var onBytes: (Int) -> Void = { _ in }

    private var fd: Int32 = -1
    private let writeLock = NSLock()

    func start() {
        let t = Thread { [weak self] in self?.run() }
        t.name = "link"
        t.qualityOfService = .userInteractive
        t.start()
    }

    func send(_ message: [String: Any]) {
        guard let json = try? JSONSerialization.data(withJSONObject: message) else { return }
        var p = Data([UInt8(ascii: "J")])
        var n = UInt32(json.count).bigEndian
        p.append(Data(bytes: &n, count: 4))
        p.append(json)
        writeLock.lock(); defer { writeLock.unlock() }
        guard fd >= 0 else { return }
        p.withUnsafeBytes { _ = Darwin.send(fd, $0.baseAddress, p.count, 0) }
    }

    // MARK: - connection loop

    private func run() {
        var preparedSerial: String?
        var misses = 0
        while true {
            guard Adb.path != nil else {
                onStatus("adb wasn't found. Install it with: brew install android-platform-tools", false)
                sleep(3); continue
            }
            let (serial, problem) = Adb.device()
            guard let serial else {
                if preparedSerial != nil { onDevice(nil) }
                preparedSerial = nil
                onStatus(problem, false)
                sleep(1); continue
            }
            if preparedSerial != serial {
                onDevice(Adb.name(serial))
                onStatus("Opening PhoneCam on your phone…", false)
                if !Adb.prepare(serial) { sleep(2); continue }
                preparedSerial = serial
            }
            Adb.run(["-s", serial, "forward", "tcp:\(Link.port)", "tcp:\(Link.port)"])
            if serve() { misses = 0 } else { misses += 1 }
            usleep(400_000)
            // Phone app not answering for a few seconds (closed, or screen was off)? Bring it back.
            if misses % 8 == 7 { Adb.launch(serial) }
        }
    }

    /// One TCP session; returns whether anything was received before the phone disconnected.
    private func serve() -> Bool {
        let s = socket(AF_INET, SOCK_STREAM, 0)
        guard s >= 0 else { return false }
        var addr = sockaddr_in()
        addr.sin_family = sa_family_t(AF_INET)
        addr.sin_port = Link.port.bigEndian
        addr.sin_addr.s_addr = inet_addr("127.0.0.1")
        let ok = withUnsafePointer(to: &addr) {
            $0.withMemoryRebound(to: sockaddr.self, capacity: 1) { connect(s, $0, socklen_t(MemoryLayout<sockaddr_in>.size)) }
        }
        guard ok == 0 else { close(s); return false }
        var one: Int32 = 1
        setsockopt(s, IPPROTO_TCP, TCP_NODELAY, &one, socklen_t(MemoryLayout<Int32>.size))
        setsockopt(s, SOL_SOCKET, SO_NOSIGPIPE, &one, socklen_t(MemoryLayout<Int32>.size))
        var big: Int32 = 4 << 20
        setsockopt(s, SOL_SOCKET, SO_RCVBUF, &big, socklen_t(MemoryLayout<Int32>.size))
        writeLock.lock(); fd = s; writeLock.unlock()
        defer {
            writeLock.lock(); fd = -1; writeLock.unlock()
            close(s)
        }
        var streaming = false
        var header = [UInt8](repeating: 0, count: 5)
        while true {
            guard readExact(s, &header, 5) else { break }
            let len = Int(UInt32(header[1]) << 24 | UInt32(header[2]) << 16 | UInt32(header[3]) << 8 | UInt32(header[4]))
            guard len < 64 << 20 else { break }
            var body = [UInt8](repeating: 0, count: len)
            guard readExact(s, &body, len) else { break }
            onBytes(len + 5)
            if !streaming { streaming = true; onStatus("Live", true) }
            switch header[0] {
            case UInt8(ascii: "F") where len > 9:
                onFrame(Data(body[9...]), body[8] == 1)
            case UInt8(ascii: "C") where len > 1:
                onConfig(Data(body[1...]), body[0] == 1)
            case UInt8(ascii: "S"):
                if let o = try? JSONSerialization.jsonObject(with: Data(body)) as? [String: Any] { onState(o) }
            case UInt8(ascii: "L"):
                if let o = try? JSONSerialization.jsonObject(with: Data(body)) as? [String: Any] { onLive(o) }
            default: break
            }
        }
        if streaming { onStatus("Phone disconnected — reconnecting…", false) }
        return streaming
    }

    private func readExact(_ s: Int32, _ buf: inout [UInt8], _ n: Int) -> Bool {
        var got = 0
        while got < n {
            let r = buf.withUnsafeMutableBytes { recv(s, $0.baseAddress! + got, n - got, 0) }
            if r <= 0 { return false }
            got += r
        }
        return true
    }
}

/// Small wrapper around the adb command-line tool.
enum Adb {
    static let package = "com.phonecam"

    static let path: String? = {
        let bundled = Bundle.main.resourceURL?.appendingPathComponent("adb").path
        let candidates = [bundled, "/opt/homebrew/bin/adb", "/usr/local/bin/adb",
                          NSHomeDirectory() + "/Library/Android/sdk/platform-tools/adb"].compactMap { $0 }
        return candidates.first { FileManager.default.isExecutableFile(atPath: $0) }
    }()

    @discardableResult
    static func run(_ args: [String]) -> (Int32, String) {
        guard let path else { return (-1, "") }
        let p = Process()
        p.executableURL = URL(fileURLWithPath: path)
        p.arguments = args
        let pipe = Pipe()
        p.standardOutput = pipe
        p.standardError = pipe
        do { try p.run() } catch { return (-1, "") }
        let out = pipe.fileHandleForReading.readDataToEndOfFile()
        p.waitUntilExit()
        return (p.terminationStatus, String(decoding: out, as: UTF8.self))
    }

    /// First ready device, or a friendly explanation of why there is none.
    static func device() -> (String?, String) {
        let lines = run(["devices"]).1.split(separator: "\n").dropFirst()
        var unauthorized = false
        for line in lines {
            let parts = line.split(whereSeparator: { $0 == "\t" || $0 == " " })
            guard parts.count >= 2 else { continue }
            if parts[1] == "device" { return (String(parts[0]), "") }
            if parts[1] == "unauthorized" { unauthorized = true }
        }
        return (nil, unauthorized
            ? "Unlock your phone and tap Allow on the “Allow USB debugging?” prompt."
            : "Connect your phone with a USB cable.")
    }

    static func name(_ serial: String) -> String {
        let n = run(["-s", serial, "shell", "settings", "get", "global", "device_name"]).1.trimmingCharacters(in: .whitespacesAndNewlines)
        if !n.isEmpty, n != "null" { return n }
        return run(["-s", serial, "shell", "getprop", "ro.product.model"]).1.trimmingCharacters(in: .whitespacesAndNewlines)
    }

    /// Installs the bundled APK if the phone doesn't have it (or has an older one), then launches it.
    static func prepare(_ serial: String) -> Bool {
        if let apk = Bundle.main.url(forResource: "PhoneCam", withExtension: "apk") {
            let installed = run(["-s", serial, "shell", "dumpsys", "package", package]).1
            let bundledVersion = Bundle.main.object(forInfoDictionaryKey: "CFBundleShortVersionString") as? String ?? ""
            if !installed.contains("versionName=\(bundledVersion)") {
                let r = run(["-s", serial, "install", "-r", apk.path])
                if r.0 != 0 { NSLog("adb install failed: \(r.1)") }
            }
        }
        launch(serial)
        return true
    }

    static func launch(_ serial: String) {
        run(["-s", serial, "shell", "input", "keyevent", "KEYCODE_WAKEUP"])
        run(["-s", serial, "shell", "am", "start", "-n", "\(package)/.MainActivity"])
    }
}
