import AppKit

// Draws the PhoneCam icon (same lens as the Android icon) into an .iconset folder.
let dir = CommandLine.arguments.dropFirst().first ?? "AppIcon.iconset"
try? FileManager.default.createDirectory(atPath: dir, withIntermediateDirectories: true)

func draw(_ px: Int) -> Data {
    let rep = NSBitmapImageRep(bitmapDataPlanes: nil, pixelsWide: px, pixelsHigh: px, bitsPerSample: 8, samplesPerPixel: 4,
                               hasAlpha: true, isPlanar: false, colorSpaceName: .deviceRGB, bytesPerRow: 0, bitsPerPixel: 0)!
    NSGraphicsContext.saveGraphicsState()
    NSGraphicsContext.current = NSGraphicsContext(bitmapImageRep: rep)
    let s = CGFloat(px) / 1024
    // macOS icon grid: 824pt body centered in 1024 with ~185pt corner radius.
    let body = NSRect(x: 100 * s, y: 100 * s, width: 824 * s, height: 824 * s)
    let shape = NSBezierPath(roundedRect: body, xRadius: 185 * s, yRadius: 185 * s)
    NSGradient(starting: NSColor(red: 0.17, green: 0.155, blue: 0.14, alpha: 1),
               ending: NSColor(red: 0.07, green: 0.066, blue: 0.06, alpha: 1))!.draw(in: shape, angle: -90)
    let c = NSPoint(x: 512 * s, y: 512 * s)
    let ring = NSBezierPath(ovalIn: NSRect(x: c.x - 250 * s, y: c.y - 250 * s, width: 500 * s, height: 500 * s))
    ring.lineWidth = 40 * s
    NSColor(red: 0.953, green: 0.933, blue: 0.902, alpha: 1).setStroke()
    ring.stroke()
    NSColor(red: 1, green: 0.725, blue: 0.22, alpha: 1).setFill()
    NSBezierPath(ovalIn: NSRect(x: c.x - 125 * s, y: c.y - 125 * s, width: 250 * s, height: 250 * s)).fill()
    NSColor(red: 0.953, green: 0.933, blue: 0.902, alpha: 1).setFill()
    NSBezierPath(ovalIn: NSRect(x: c.x + 15 * s, y: c.y + 15 * s, width: 62 * s, height: 62 * s)).fill()
    NSGraphicsContext.restoreGraphicsState()
    return rep.representation(using: .png, properties: [:])!
}

for size in [16, 32, 128, 256, 512] {
    for scale in [1, 2] {
        let name = scale == 1 ? "icon_\(size)x\(size).png" : "icon_\(size)x\(size)@2x.png"
        try! draw(size * scale).write(to: URL(fileURLWithPath: "\(dir)/\(name)"))
    }
}
