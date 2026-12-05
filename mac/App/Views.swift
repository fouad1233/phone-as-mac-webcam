import AVFoundation
import SwiftUI

extension Color {
    static let amber = Color(red: 1, green: 0.725, blue: 0.22)
    static let ink = Color(red: 0.07, green: 0.066, blue: 0.06)
    static let panel = Color(red: 0.095, green: 0.088, blue: 0.08)
    static let card = Color(red: 0.13, green: 0.12, blue: 0.11)
    static let paper = Color(red: 0.953, green: 0.933, blue: 0.902)
    static let live = Color(red: 0.48, green: 0.85, blue: 0.56)
}

@main
struct PhoneCamApp: App {
    @NSApplicationDelegateAdaptor private var delegate: AppDelegate
    @StateObject private var model = Model()

    var body: some Scene {
        Window("PhoneCam", id: "main") {
            ContentView()
                .environmentObject(model)
                .preferredColorScheme(.dark)
                .tint(.amber)
                .frame(minWidth: 820, minHeight: 500)
        }
        .windowStyle(.hiddenTitleBar)
        .defaultSize(width: 1240, height: 700)
    }
}

final class AppDelegate: NSObject, NSApplicationDelegate {
    func applicationShouldTerminateAfterLastWindowClosed(_ app: NSApplication) -> Bool { true }

    /// `PHONECAM_SNAPSHOT=/path.png` saves a picture of the window every 3 s (for docs and debugging;
    /// an app may capture its own windows without screen-recording permission).
    func applicationDidFinishLaunching(_ n: Notification) {
        guard let path = ProcessInfo.processInfo.environment["PHONECAM_SNAPSHOT"] else { return }
        Timer.scheduledTimer(withTimeInterval: 3, repeats: true) { _ in
            guard let w = NSApp.windows.first(where: { $0.isVisible }),
                  let img = CGWindowListCreateImage(.null, .optionIncludingWindow, CGWindowID(w.windowNumber), [.boundsIgnoreFraming]) else { return }
            try? NSBitmapImageRep(cgImage: img).representation(using: .png, properties: [:])?.write(to: URL(fileURLWithPath: path))
        }
    }
}

struct ContentView: View {
    @EnvironmentObject var model: Model

    var body: some View {
        HStack(spacing: 0) {
            Stage()
            Sidebar().frame(width: 330)
        }
        .background(Color.ink)
        .ignoresSafeArea()
    }
}

// MARK: - video stage

struct Stage: View {
    @EnvironmentObject var model: Model

    var body: some View {
        GeometryReader { geo in
            let rect = fitted(model.displaySize, in: geo.size)
            ZStack(alignment: .topLeading) {
                Color.black
                VideoView(layer: model.display, mirrored: model.mirrored, rotation: model.rotation)
                    .frame(width: rect.width, height: rect.height)
                    .position(x: rect.midX, y: rect.midY)
                    .opacity(model.streaming ? 1 : 0)
                    .onTapGesture(coordinateSpace: .local) { p in
                        model.focus(at: CGPoint(x: p.x / rect.width, y: p.y / rect.height))
                    }
                if !model.streaming { EmptyState().frame(maxWidth: .infinity, maxHeight: .infinity) }
                if model.streaming {
                    StatusPill().padding(.top, 44).padding(.leading, 18)
                    LiveReadout()
                        .frame(maxWidth: .infinity, maxHeight: .infinity, alignment: .bottomLeading)
                        .padding(18)
                    HStack(spacing: 8) {
                        RoundButton(symbol: "rotate.right", help: "Rotate the picture 90° (here and in other apps)") { model.rotateClockwise() }
                        RoundButton(symbol: "arrow.left.and.right.righttriangle.left.righttriangle.right",
                                    help: "Mirror this preview (doesn't change what other apps see)") { model.flipPreview.toggle() }
                    }
                    .frame(maxWidth: .infinity, maxHeight: .infinity, alignment: .topTrailing)
                    .padding(.top, 40).padding(.trailing, 16)
                }
            }
        }
    }

    private func fitted(_ video: CGSize, in box: CGSize) -> CGRect {
        guard video.width > 0, video.height > 0 else { return CGRect(origin: .zero, size: box) }
        let s = min(box.width / video.width, box.height / video.height)
        let w = video.width * s, h = video.height * s
        return CGRect(x: (box.width - w) / 2, y: (box.height - h) / 2, width: w, height: h)
    }
}

struct RoundButton: View {
    let symbol: String
    let help: String
    let action: () -> Void

    var body: some View {
        Button(action: action) {
            Image(systemName: symbol)
                .font(.system(size: 13, weight: .medium))
                .frame(width: 32, height: 32)
                .background(.black.opacity(0.45), in: Circle())
        }
        .buttonStyle(.plain)
        .help(help)
    }
}

struct VideoView: NSViewRepresentable {
    let layer: AVSampleBufferDisplayLayer
    let mirrored: Bool
    let rotation: Int

    func makeNSView(context: Context) -> LayerHost {
        let v = LayerHost()
        v.wantsLayer = true
        v.layer?.addSublayer(layer)
        v.video = layer
        return v
    }

    func updateNSView(_ v: LayerHost, context: Context) {
        v.rotation = rotation
        v.mirrored = mirrored
        v.needsLayout = true
    }

    /// Turns the video layer upright: bounds take the sensor's shape, the transform rotates it into the view.
    final class LayerHost: NSView {
        weak var video: CALayer?
        var rotation = 0
        var mirrored = false

        override func layout() {
            super.layout()
            guard let video else { return }
            CATransaction.begin()
            CATransaction.setDisableActions(true)
            let sideways = rotation % 180 != 0
            video.setAffineTransform(.identity)
            video.bounds = CGRect(x: 0, y: 0, width: sideways ? bounds.height : bounds.width, height: sideways ? bounds.width : bounds.height)
            video.position = CGPoint(x: bounds.midX, y: bounds.midY)
            // Layer space is y-up, so a clockwise turn is a negative angle. Mirror happens on screen, after turning.
            video.setAffineTransform(CGAffineTransform(rotationAngle: -CGFloat(rotation) * .pi / 180)
                .concatenating(CGAffineTransform(scaleX: mirrored ? -1 : 1, y: 1)))
            CATransaction.commit()
        }
    }
}

struct StatusPill: View {
    @EnvironmentObject var model: Model

    var body: some View {
        HStack(spacing: 8) {
            Circle().fill(Color.live).frame(width: 7, height: 7)
            Text(model.device ?? "Phone").fontWeight(.semibold)
            Text("\(resolution) · \(model.fps) fps · \(String(format: "%.0f", model.mbps)) Mbps")
                .foregroundStyle(.secondary)
                .monospacedDigit()
            if let d = model.delay {
                Text("≈ \(Int(d.rounded())) ms")
                    .foregroundStyle(Color.amber)
                    .monospacedDigit()
                    .help("Time from the phone's sensor to a decoded frame on this Mac (exposure and display refresh not included).")
            }
        }
        .font(.system(size: 12))
        .padding(.horizontal, 12).padding(.vertical, 7)
        .background(.black.opacity(0.5), in: Capsule())
    }

    private var resolution: String {
        let h = Int(model.videoSize.height)
        return h >= 2160 ? "4K" : "\(h)p"
    }
}

struct LiveReadout: View {
    @EnvironmentObject var model: Model

    var body: some View {
        let iso = (model.live["iso"] as? NSNumber)?.intValue
        let shutter = (model.live["shutter"] as? NSNumber)?.doubleValue
        if iso != nil || shutter != nil {
            HStack(spacing: 14) {
                if let iso { Label("ISO \(iso)", systemImage: "camera.aperture") }
                if let shutter { Label(Control.shutter(shutter), systemImage: "timer") }
                if model.live["afLocked"] as? Bool == true { Label("Focused", systemImage: "scope").foregroundStyle(Color.amber) }
            }
            .labelStyle(.titleAndIcon)
            .font(.system(size: 11, weight: .medium))
            .monospacedDigit()
            .padding(.horizontal, 12).padding(.vertical, 7)
            .background(.black.opacity(0.5), in: Capsule())
        }
    }
}

struct EmptyState: View {
    @EnvironmentObject var model: Model

    var body: some View {
        VStack(spacing: 22) {
            ZStack {
                Circle().stroke(Color.paper.opacity(0.9), lineWidth: 3).frame(width: 78, height: 78)
                Circle().fill(Color.amber).frame(width: 34, height: 34)
                Circle().fill(Color.paper).frame(width: 8, height: 8).offset(x: 6, y: -6)
            }
            VStack(spacing: 8) {
                Text(model.device == nil ? "Plug in your phone" : "Connecting to \(model.device!)")
                    .font(.system(size: 22, weight: .semibold))
                Text(model.status)
                    .font(.system(size: 13))
                    .foregroundStyle(.secondary)
                    .multilineTextAlignment(.center)
                    .frame(maxWidth: 360)
            }
            if model.device == nil {
                VStack(alignment: .leading, spacing: 10) {
                    step(1, "On the phone, turn on Developer options → USB debugging.")
                    step(2, "Connect it to this Mac with a USB-C cable.")
                    step(3, "Tap Allow on the phone. PhoneCam opens by itself.")
                }
                .padding(18)
                .background(Color.card, in: RoundedRectangle(cornerRadius: 14))
            } else {
                ProgressView().controlSize(.small)
            }
        }
        .padding(40)
    }

    private func step(_ n: Int, _ text: String) -> some View {
        HStack(alignment: .firstTextBaseline, spacing: 10) {
            Text("\(n)")
                .font(.system(size: 11, weight: .bold))
                .foregroundStyle(Color.ink)
                .frame(width: 18, height: 18)
                .background(Color.amber, in: Circle())
            Text(text).font(.system(size: 13))
        }
    }
}

// MARK: - sidebar

struct Sidebar: View {
    @EnvironmentObject var model: Model

    var body: some View {
        ScrollView {
            VStack(alignment: .leading, spacing: 14) {
                VStack(alignment: .leading, spacing: 3) {
                    Text("PhoneCam").font(.system(size: 20, weight: .semibold))
                    Text(model.streaming ? "Controls apply instantly on the phone too." : "Waiting for your phone")
                        .font(.system(size: 12))
                        .foregroundStyle(.secondary)
                }
                .padding(.top, 34)
                .padding(.bottom, 4)

                VirtualCameraCard(camera: model.camera)

                ForEach(groups, id: \.self) { group in
                    let items = model.controls.filter { $0.group == group && $0.visible(model.settings) }
                    if !items.isEmpty {
                        VStack(alignment: .leading, spacing: 12) {
                            Text(group.uppercased())
                                .font(.system(size: 10.5, weight: .semibold))
                                .tracking(1.2)
                                .foregroundStyle(Color.amber)
                            ForEach(items) { ControlRow(control: $0) }
                        }
                        .disabled(!model.streaming)
                        .opacity(model.streaming ? 1 : 0.5)
                        .padding(14)
                        .frame(maxWidth: .infinity, alignment: .leading)
                        .background(Color.card, in: RoundedRectangle(cornerRadius: 14))
                    }
                }
            }
            .padding(.horizontal, 16)
            .padding(.bottom, 20)
        }
        .scrollIndicators(.never)
        .background(Color.panel)
    }

    private var groups: [String] {
        var seen: [String] = []
        for c in model.controls where !seen.contains(c.group) { seen.append(c.group) }
        return seen
    }
}

struct ControlRow: View {
    @EnvironmentObject var model: Model
    let control: Control

    var body: some View {
        switch control.type {
        case "choice": choice
        case "slider": slider
        default:
            Toggle(control.label, isOn: Binding(get: { model.bool(control.key) }, set: { model.set(control.key, $0) }))
                .toggleStyle(.switch)
                .controlSize(.small)
                .font(.system(size: 12.5))
        }
    }

    private var choice: some View {
        let binding = Binding(get: { model.string(control.key) }, set: { model.set(control.key, $0) })
        let compact = control.options.count <= 4 && control.options.reduce(0) { $0 + $1.l.count } <= 26
        return VStack(alignment: .leading, spacing: 6) {
            Text(control.label).font(.system(size: 12)).foregroundStyle(.secondary)
            Picker(control.label, selection: binding) {
                ForEach(control.options, id: \.v) { Text($0.l).tag($0.v) }
            }
            .labelsHidden()
            .modifier(PickerStyleFor(segmented: compact))
        }
    }

    private var slider: some View {
        let v = model.double(control.key)
        return VStack(alignment: .leading, spacing: 4) {
            HStack {
                Text(control.label).font(.system(size: 12)).foregroundStyle(.secondary)
                Spacer()
                Text(control.text(v)).font(.system(size: 12, weight: .medium)).monospacedDigit()
            }
            Slider(value: Binding(get: { control.position(model.double(control.key)) },
                                  set: { model.set(control.key, control.value($0)) }), in: 0...1)
                .controlSize(.small)
        }
    }
}

private struct PickerStyleFor: ViewModifier {
    let segmented: Bool
    func body(content: Content) -> some View {
        if segmented { content.pickerStyle(.segmented) } else { content.pickerStyle(.menu) }
    }
}

/// Where the picture goes besides this window: the virtual webcam other apps can choose.
struct VirtualCameraCard: View {
    @ObservedObject var camera: VirtualCamera

    var body: some View {
        VStack(alignment: .leading, spacing: 8) {
            HStack(spacing: 8) {
                Circle().fill(camera.target != nil ? Color.live : Color.paper.opacity(0.3)).frame(width: 8, height: 8)
                Text("Webcam for other apps").font(.system(size: 13, weight: .semibold))
            }
            if let target = camera.target {
                Text("Choose “\(target)” as the camera in Zoom, Meet, Teams, FaceTime or OBS.")
                    .font(.system(size: 12)).foregroundStyle(.secondary)
            } else {
                Text("Install the PhoneCam camera so video apps can use your phone. (Already have OBS? Approve its Virtual Camera in System Settings → Camera Extensions and PhoneCam uses it automatically.)")
                    .font(.system(size: 12)).foregroundStyle(.secondary)
            }
            if camera.target != VirtualCamera.ownName {
                Button(camera.installing ? "Installing…" : "Install PhoneCam camera") { camera.install() }
                    .disabled(camera.installing)
                    .controlSize(.small)
            }
            if let msg = camera.installMessage {
                Text(msg).font(.system(size: 11.5)).foregroundStyle(Color.amber).fixedSize(horizontal: false, vertical: true)
            }
        }
        .fixedSize(horizontal: false, vertical: true)
        .padding(14)
        .frame(maxWidth: .infinity, alignment: .leading)
        .background(Color.card, in: RoundedRectangle(cornerRadius: 14))
    }
}
