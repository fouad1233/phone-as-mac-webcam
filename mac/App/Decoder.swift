import Foundation
import VideoToolbox

/// Hardware H.264/HEVC decoder. Input: Annex-B access units from the phone. Output: IOSurface-backed
/// NV12 pixel buffers, which both the window and the virtual camera use without copying.
final class Decoder {
    var onImage: (CVPixelBuffer) -> Void = { _ in }

    private var session: VTDecompressionSession?
    private var format: CMVideoFormatDescription?
    private var hevc = false

    func configure(_ parameterSets: Data, hevc: Bool) {
        self.hevc = hevc
        let sets = Decoder.nalUnits(parameterSets).filter { isParameterSet($0) }
        guard let fmt = makeFormat(sets) else { NSLog("PhoneCam: bad parameter sets"); return }
        if let format, CMFormatDescriptionEqual(format, otherFormatDescription: fmt), session != nil { return }
        invalidate()
        format = fmt
        let attrs: [CFString: Any] = [
            kCVPixelBufferPixelFormatTypeKey: kCVPixelFormatType_420YpCbCr8BiPlanarVideoRange,
            kCVPixelBufferIOSurfacePropertiesKey: [:] as CFDictionary,
            kCVPixelBufferMetalCompatibilityKey: true,
        ]
        let spec: [CFString: Any] = [kVTVideoDecoderSpecification_EnableHardwareAcceleratedVideoDecoder: true]
        var s: VTDecompressionSession?
        let err = VTDecompressionSessionCreate(allocator: nil, formatDescription: fmt, decoderSpecification: spec as CFDictionary,
                                               imageBufferAttributes: attrs as CFDictionary, outputCallback: nil, decompressionSessionOut: &s)
        guard err == noErr, let s else { NSLog("PhoneCam: decoder create failed \(err)"); return }
        VTSessionSetProperty(s, key: kVTDecompressionPropertyKey_RealTime, value: kCFBooleanTrue)
        session = s
    }

    func decode(_ accessUnit: Data) {
        guard let session, let format else { return }
        // Annex-B start codes → 4-byte big-endian lengths (what VideoToolbox expects).
        var avcc = Data(capacity: accessUnit.count + 16)
        for nal in Decoder.nalUnits(accessUnit) where !isParameterSet(nal) {
            var n = UInt32(nal.count).bigEndian
            avcc.append(Data(bytes: &n, count: 4))
            avcc.append(nal)
        }
        guard !avcc.isEmpty else { return }
        var block: CMBlockBuffer?
        let len = avcc.count
        guard CMBlockBufferCreateWithMemoryBlock(allocator: nil, memoryBlock: nil, blockLength: len, blockAllocator: nil,
                                                 customBlockSource: nil, offsetToData: 0, dataLength: len,
                                                 flags: kCMBlockBufferAssureMemoryNowFlag, blockBufferOut: &block) == noErr,
              let block else { return }
        avcc.withUnsafeBytes { _ = CMBlockBufferReplaceDataBytes(with: $0.baseAddress!, blockBuffer: block, offsetIntoDestination: 0, dataLength: len) }
        var sample: CMSampleBuffer?
        var size = len
        guard CMSampleBufferCreateReady(allocator: nil, dataBuffer: block, formatDescription: format, sampleCount: 1,
                                        sampleTimingEntryCount: 0, sampleTimingArray: nil, sampleSizeEntryCount: 1,
                                        sampleSizeArray: &size, sampleBufferOut: &sample) == noErr, let sample else { return }
        // Synchronous decode: the frame comes out before this returns, nothing waits in a queue.
        VTDecompressionSessionDecodeFrame(session, sampleBuffer: sample, flags: [._1xRealTimePlayback], infoFlagsOut: nil) { [weak self] status, _, image, _, _ in
            if status == noErr, let image, let self { self.onImage(self.fullRange(image)) }
        }
    }

    // Samsung cameras feed the encoder full-range YUV, but the encoder's SPS says limited range (it ignores
    // MediaFormat.KEY_COLOR_RANGE) and VideoToolbox decodes by the SPS, so the picture gets crushed blacks and
    // oversaturated color. VideoToolbox outputs the bytes untouched, so copy them into a buffer labeled full
    // range: the Mac then shows what the phone screen shows. ≈3 MB memcpy per 1080p frame, well under 1 ms.
    private var pool: CVPixelBufferPool?
    private var poolSize = (0, 0)

    private func fullRange(_ src: CVPixelBuffer) -> CVPixelBuffer {
        let w = CVPixelBufferGetWidth(src), h = CVPixelBufferGetHeight(src)
        guard CVPixelBufferGetPixelFormatType(src) == kCVPixelFormatType_420YpCbCr8BiPlanarVideoRange else { return src }
        if pool == nil || poolSize != (w, h) {
            let attrs: [CFString: Any] = [kCVPixelBufferWidthKey: w, kCVPixelBufferHeightKey: h,
                                          kCVPixelBufferPixelFormatTypeKey: kCVPixelFormatType_420YpCbCr8BiPlanarFullRange,
                                          kCVPixelBufferIOSurfacePropertiesKey: [:] as CFDictionary, kCVPixelBufferMetalCompatibilityKey: true]
            pool = nil
            CVPixelBufferPoolCreate(nil, nil, attrs as CFDictionary, &pool)
            poolSize = (w, h)
        }
        var out: CVPixelBuffer?
        guard let pool, CVPixelBufferPoolCreatePixelBuffer(nil, pool, &out) == kCVReturnSuccess, let dst = out else { return src }
        CVPixelBufferLockBaseAddress(src, .readOnly); CVPixelBufferLockBaseAddress(dst, [])
        for plane in 0..<2 {
            let s = CVPixelBufferGetBaseAddressOfPlane(src, plane)!, d = CVPixelBufferGetBaseAddressOfPlane(dst, plane)!
            let sb = CVPixelBufferGetBytesPerRowOfPlane(src, plane), db = CVPixelBufferGetBytesPerRowOfPlane(dst, plane)
            let rows = CVPixelBufferGetHeightOfPlane(src, plane), n = min(sb, db)
            if sb == db { memcpy(d, s, sb * rows) } else { for r in 0..<rows { memcpy(d + r * db, s + r * sb, n) } }
        }
        CVPixelBufferUnlockBaseAddress(dst, []); CVPixelBufferUnlockBaseAddress(src, .readOnly)
        CVBufferPropagateAttachments(src, dst)   // keep the BT.709 matrix/primaries
        return dst
    }

    func invalidate() {
        if let session { VTDecompressionSessionInvalidate(session) }
        session = nil
        format = nil
    }

    // MARK: - NAL helpers

    private func isParameterSet(_ nal: Data) -> Bool {
        guard let b = nal.first else { return false }
        if hevc { let t = (b >> 1) & 0x3F; return t >= 32 && t <= 34 }   // VPS, SPS, PPS
        let t = b & 0x1F; return t == 7 || t == 8                         // SPS, PPS
    }

    private func makeFormat(_ sets: [Data]) -> CMVideoFormatDescription? {
        guard !sets.isEmpty else { return nil }
        // Copy into stable buffers: CoreMedia wants an array of raw pointers.
        let ptrs = sets.map { d -> UnsafeMutablePointer<UInt8> in
            let p = UnsafeMutablePointer<UInt8>.allocate(capacity: d.count)
            d.copyBytes(to: p, count: d.count)
            return p
        }
        defer { ptrs.forEach { $0.deallocate() } }
        let constPtrs = ptrs.map { UnsafePointer($0) }
        let sizes = sets.map { $0.count }
        var fmt: CMVideoFormatDescription?
        let err: OSStatus
        if hevc {
            err = CMVideoFormatDescriptionCreateFromHEVCParameterSets(allocator: nil, parameterSetCount: sets.count, parameterSetPointers: constPtrs,
                                                                      parameterSetSizes: sizes, nalUnitHeaderLength: 4, extensions: nil, formatDescriptionOut: &fmt)
        } else {
            err = CMVideoFormatDescriptionCreateFromH264ParameterSets(allocator: nil, parameterSetCount: sets.count, parameterSetPointers: constPtrs,
                                                                      parameterSetSizes: sizes, nalUnitHeaderLength: 4, formatDescriptionOut: &fmt)
        }
        return err == noErr ? fmt : nil
    }

    /// Splits an Annex-B byte stream on 00 00 01 / 00 00 00 01 start codes.
    static func nalUnits(_ d: Data) -> [Data] {
        let b = [UInt8](d)
        var out: [Data] = []
        var i = 0, start = -1
        while i + 2 < b.count {
            if b[i] == 0, b[i + 1] == 0, b[i + 2] == 1 {
                if start >= 0 {
                    var end = i
                    if end > start, b[end - 1] == 0 { end -= 1 } // 4-byte start code
                    if end > start { out.append(Data(b[start..<end])) }
                }
                i += 3
                start = i
            } else {
                i += 1
            }
        }
        if start >= 0, start < b.count { out.append(Data(b[start...])) }
        return out
    }
}
