#!/usr/bin/env swift

import CoreGraphics
import Foundation
import ImageIO
import UniformTypeIdentifiers

struct RGBA {
    let r: CGFloat
    let g: CGFloat
    let b: CGFloat
    let a: CGFloat

    init(hex: UInt32, alpha: CGFloat = 1.0) {
        self.r = CGFloat((hex >> 16) & 0xFF) / 255.0
        self.g = CGFloat((hex >> 8) & 0xFF) / 255.0
        self.b = CGFloat(hex & 0xFF) / 255.0
        self.a = alpha
    }

    var cgColor: CGColor {
        CGColor(colorSpace: sRGBColorSpace, components: [r, g, b, a])!
    }
}

let sRGBColorSpace = CGColorSpace(name: CGColorSpace.sRGB)!

func makeGradient(colors: [RGBA], locations: [CGFloat]) -> CGGradient {
    let cfColors = colors.map { $0.cgColor } as CFArray
    return CGGradient(colorsSpace: sRGBColorSpace, colors: cfColors, locations: locations)!
}

func roundedSquirclePath(rect: CGRect, cornerRadius: CGFloat) -> CGPath {
    CGPath(roundedRect: rect, cornerWidth: cornerRadius, cornerHeight: cornerRadius, transform: nil)
}

func makePlayWedgePath(center: CGPoint, outerRadius: CGFloat) -> CGPath {
    let px = center.x + outerRadius * 0.04
    let cy = center.y

    let topLeft = CGPoint(x: px - outerRadius * 0.28, y: cy - outerRadius * 0.33)
    let bottomLeft = CGPoint(x: px - outerRadius * 0.28, y: cy + outerRadius * 0.33)
    let rightTip = CGPoint(x: px + outerRadius * 0.36, y: cy)
    let leftMid = CGPoint(x: topLeft.x, y: cy)

    let cornerRadius = outerRadius * 0.085
    let path = CGMutablePath()
    path.move(to: leftMid)
    path.addArc(tangent1End: topLeft, tangent2End: rightTip, radius: cornerRadius)
    path.addArc(tangent1End: rightTip, tangent2End: bottomLeft, radius: cornerRadius)
    path.addArc(tangent1End: bottomLeft, tangent2End: topLeft, radius: cornerRadius)
    path.closeSubpath()
    return path
}

func strokeLinearGradient(
    in ctx: CGContext,
    path: CGPath,
    lineWidth: CGFloat,
    colors: [RGBA],
    locations: [CGFloat],
    start: CGPoint,
    end: CGPoint,
    shadowColor: RGBA? = nil,
    shadowOffset: CGSize = .zero,
    shadowBlur: CGFloat = 0
) {
    guard let stroked = path.copy(
        strokingWithWidth: lineWidth,
        lineCap: .round,
        lineJoin: .round,
        miterLimit: 10
    ) as CGPath? else { return }

    ctx.saveGState()
    if let shadowColor {
        ctx.setShadow(offset: shadowOffset, blur: shadowBlur, color: shadowColor.cgColor)
    }
    ctx.beginTransparencyLayer(auxiliaryInfo: nil)
    ctx.addPath(stroked)
    ctx.clip()
    let gradient = makeGradient(colors: colors, locations: locations)
    ctx.drawLinearGradient(
        gradient,
        start: start,
        end: end,
        options: [.drawsBeforeStartLocation, .drawsAfterEndLocation]
    )
    ctx.endTransparencyLayer()
    ctx.restoreGState()
}

func fillLinearGradient(
    in ctx: CGContext,
    path: CGPath,
    colors: [RGBA],
    locations: [CGFloat],
    start: CGPoint,
    end: CGPoint,
    shadowColor: RGBA? = nil,
    shadowOffset: CGSize = .zero,
    shadowBlur: CGFloat = 0
) {
    ctx.saveGState()
    if let shadowColor {
        ctx.setShadow(offset: shadowOffset, blur: shadowBlur, color: shadowColor.cgColor)
    }
    ctx.beginTransparencyLayer(auxiliaryInfo: nil)
    ctx.addPath(path)
    ctx.clip()
    let gradient = makeGradient(colors: colors, locations: locations)
    ctx.drawLinearGradient(
        gradient,
        start: start,
        end: end,
        options: [.drawsBeforeStartLocation, .drawsAfterEndLocation]
    )
    ctx.endTransparencyLayer()
    ctx.restoreGState()
}

func paintBackground(in ctx: CGContext, rect: CGRect) {
    let w = rect.width
    let h = rect.height
    let x0 = rect.minX
    let y0 = rect.minY

    ctx.saveGState()
    ctx.clip(to: rect)

    let bgGradient = makeGradient(
        colors: [
            RGBA(hex: 0x132238),
            RGBA(hex: 0x0B1322),
            RGBA(hex: 0x060A12),
        ],
        locations: [0.0, 0.52, 1.0]
    )
    ctx.drawLinearGradient(
        bgGradient,
        start: CGPoint(x: x0 + 0.12 * w, y: y0 + 0.06 * h),
        end: CGPoint(x: x0 + 0.88 * w, y: y0 + 0.96 * h),
        options: [.drawsBeforeStartLocation, .drawsAfterEndLocation]
    )

    let glowCenter = CGPoint(x: x0 + 0.48 * w, y: y0 + 0.44 * h)
    let glowGradient = makeGradient(
        colors: [
            RGBA(hex: 0x1F5499, alpha: 0.36),
            RGBA(hex: 0x1F5499, alpha: 0.0),
        ],
        locations: [0.0, 1.0]
    )
    ctx.drawRadialGradient(
        glowGradient,
        startCenter: glowCenter,
        startRadius: 0,
        endCenter: glowCenter,
        endRadius: 0.56 * w,
        options: [.drawsAfterEndLocation]
    )

    ctx.restoreGState()
}

func paintEmblem(in ctx: CGContext, center: CGPoint, outerRadius: CGFloat, monochrome: Bool) {
    let ringRadius = outerRadius * 0.84
    let strokeWidth = outerRadius * 0.24
    let deg = CGFloat.pi / 180.0

    // Left/Main C-arc: 256 deg around left side, leaving 104 deg opening on the right (+x).
    let cPath = CGMutablePath()
    cPath.addArc(
        center: center,
        radius: ringRadius,
        startAngle: 52.0 * deg,
        endAngle: 308.0 * deg,
        clockwise: false
    )

    // Right Wireless Pulse arc: 56 deg centered on +x (-28 deg to +28 deg).
    let pulsePath = CGMutablePath()
    pulsePath.addArc(
        center: center,
        radius: ringRadius,
        startAngle: -28.0 * deg,
        endAngle: 28.0 * deg,
        clockwise: false
    )

    let playPath = makePlayWedgePath(center: center, outerRadius: outerRadius)

    if monochrome {
        ctx.saveGState()
        ctx.setFillColor(RGBA(hex: 0xFFFFFF).cgColor)
        ctx.setStrokeColor(RGBA(hex: 0xFFFFFF).cgColor)
        ctx.setLineCap(.round)
        ctx.setLineJoin(.round)

        ctx.setLineWidth(strokeWidth)
        ctx.addPath(cPath)
        ctx.strokePath()

        ctx.setLineWidth(strokeWidth * 0.86)
        ctx.addPath(pulsePath)
        ctx.strokePath()

        ctx.addPath(playPath)
        ctx.fillPath()
        ctx.restoreGState()
        return
    }

    let arcTop = CGPoint(x: center.x, y: center.y - outerRadius)
    let arcBottom = CGPoint(x: center.x, y: center.y + outerRadius)

    strokeLinearGradient(
        in: ctx,
        path: cPath,
        lineWidth: strokeWidth,
        colors: [
            RGBA(hex: 0xFFFFFF),
            RGBA(hex: 0xD4E8FF),
            RGBA(hex: 0x85B8FF),
        ],
        locations: [0.0, 0.55, 1.0],
        start: arcTop,
        end: arcBottom,
        shadowColor: RGBA(hex: 0x3985F5, alpha: 0.32),
        shadowOffset: .zero,
        shadowBlur: outerRadius * 0.08
    )

    let pulseHalfH = ringRadius * sin(28.0 * deg) + strokeWidth * 0.43
    strokeLinearGradient(
        in: ctx,
        path: pulsePath,
        lineWidth: strokeWidth * 0.86,
        colors: [
            RGBA(hex: 0x6CC6FF),
            RGBA(hex: 0x3985F5),
            RGBA(hex: 0x2568D8),
        ],
        locations: [0.0, 0.5, 1.0],
        start: CGPoint(x: center.x + ringRadius, y: center.y - pulseHalfH),
        end: CGPoint(x: center.x + ringRadius, y: center.y + pulseHalfH),
        shadowColor: RGBA(hex: 0x3985F5, alpha: 0.42),
        shadowOffset: .zero,
        shadowBlur: outerRadius * 0.09
    )

    let playTopLeft = CGPoint(x: center.x - outerRadius * 0.24, y: center.y - outerRadius * 0.33)
    let playBottomRight = CGPoint(x: center.x + outerRadius * 0.40, y: center.y + outerRadius * 0.33)
    fillLinearGradient(
        in: ctx,
        path: playPath,
        colors: [
            RGBA(hex: 0xFFFFFF),
            RGBA(hex: 0xDCEBFF),
        ],
        locations: [0.0, 1.0],
        start: playTopLeft,
        end: playBottomRight,
        shadowColor: RGBA(hex: 0x040812, alpha: 0.45),
        shadowOffset: CGSize(width: 0, height: outerRadius * 0.03),
        shadowBlur: outerRadius * 0.06
    )
}

func paintBorder(in ctx: CGContext, path: CGPath, bounds: CGRect, strokeWidth: CGFloat) {
    // Stroke inside the clipped badge by doubling line width around the clipped boundary.
    strokeLinearGradient(
        in: ctx,
        path: path,
        lineWidth: strokeWidth * 2.0,
        colors: [
            RGBA(hex: 0x79ACF1, alpha: 0.30),
            RGBA(hex: 0x28374A, alpha: 0.14),
        ],
        locations: [0.0, 1.0],
        start: CGPoint(x: bounds.midX, y: bounds.minY),
        end: CGPoint(x: bounds.midX, y: bounds.maxY)
    )
}

func paintSquircleBadge(
    in ctx: CGContext,
    size: CGFloat,
    insetRatio: CGFloat,
    cornerRadiusRatio: CGFloat,
    emblemScale: CGFloat
) {
    let margin = size * insetRatio
    let badgeSize = size - 2.0 * margin
    let badgeRect = CGRect(x: margin, y: margin, width: badgeSize, height: badgeSize)
    let badgePath = roundedSquirclePath(rect: badgeRect, cornerRadius: badgeSize * cornerRadiusRatio)

    ctx.saveGState()
    ctx.addPath(badgePath)
    ctx.clip()
    paintBackground(in: ctx, rect: badgeRect)
    paintBorder(in: ctx, path: badgePath, bounds: badgeRect, strokeWidth: max(1.0, size * 0.012))
    paintEmblem(
        in: ctx,
        center: CGPoint(x: size * 0.5, y: size * 0.5),
        outerRadius: badgeSize * emblemScale,
        monochrome: false
    )
    ctx.restoreGState()
}

func paintRoundBadge(in ctx: CGContext, size: CGFloat) {
    let margin = size * 0.015
    let badgeSize = size - 2.0 * margin
    let badgeRect = CGRect(x: margin, y: margin, width: badgeSize, height: badgeSize)
    let badgePath = CGPath(ellipseIn: badgeRect, transform: nil)

    ctx.saveGState()
    ctx.addPath(badgePath)
    ctx.clip()
    paintBackground(in: ctx, rect: badgeRect)
    paintBorder(in: ctx, path: badgePath, bounds: badgeRect, strokeWidth: max(1.0, size * 0.012))
    paintEmblem(
        in: ctx,
        center: CGPoint(x: size * 0.5, y: size * 0.5),
        outerRadius: badgeSize * 0.35,
        monochrome: false
    )
    ctx.restoreGState()
}

func renderPNG(
    to relativePath: String,
    pixelSize: Int,
    opaque: Bool = false,
    root: URL,
    draw: (CGContext, CGFloat) -> Void
) throws {
    let url = root.appendingPathComponent(relativePath)
    try FileManager.default.createDirectory(
        at: url.deletingLastPathComponent(),
        withIntermediateDirectories: true
    )

    let alphaInfo: CGImageAlphaInfo = opaque ? .noneSkipLast : .premultipliedLast
    let bitmapInfo = alphaInfo.rawValue | CGBitmapInfo.byteOrder32Big.rawValue

    guard let ctx = CGContext(
        data: nil,
        width: pixelSize,
        height: pixelSize,
        bitsPerComponent: 8,
        bytesPerRow: pixelSize * 4,
        space: sRGBColorSpace,
        bitmapInfo: bitmapInfo
    ) else {
        fatalError("Failed to create CGContext for \(relativePath)")
    }

    let size = CGFloat(pixelSize)
    ctx.setAllowsAntialiasing(true)
    ctx.setShouldAntialias(true)
    ctx.interpolationQuality = .high
    ctx.clear(CGRect(x: 0, y: 0, width: size, height: size))

    // Top-left coordinate system (origin top-left, +y down).
    ctx.translateBy(x: 0, y: size)
    ctx.scaleBy(x: 1, y: -1)

    draw(ctx, size)

    guard let image = ctx.makeImage() else {
        fatalError("Failed to create CGImage for \(relativePath)")
    }
    guard let destination = CGImageDestinationCreateWithURL(
        url as CFURL,
        UTType.png.identifier as CFString,
        1,
        nil
    ) else {
        fatalError("Failed to create PNG destination at \(url.path)")
    }
    CGImageDestinationAddImage(destination, image, nil)
    guard CGImageDestinationFinalize(destination) else {
        fatalError("Failed to write PNG to \(url.path)")
    }
}

let scriptURL = URL(fileURLWithPath: CommandLine.arguments[0]).resolvingSymlinksInPath()
let repoRoot = scriptURL.deletingLastPathComponent().deletingLastPathComponent()

// 1. Master HD, Play Store, in-app, and website icons.
try renderPNG(to: "asset/app_icon_hd.png", pixelSize: 2048, root: repoRoot) { ctx, size in
    paintSquircleBadge(in: ctx, size: size, insetRatio: 0.015, cornerRadiusRatio: 0.215, emblemScale: 0.36)
}

try renderPNG(to: "shared/src/main/ic_launcher-playstore.png", pixelSize: 512, opaque: true, root: repoRoot) { ctx, size in
    paintBackground(in: ctx, rect: CGRect(x: 0, y: 0, width: size, height: size))
    paintEmblem(in: ctx, center: CGPoint(x: size * 0.5, y: size * 0.5), outerRadius: size * 0.35, monochrome: false)
}

for path in ["common/src/main/res/drawable/ic_carplay.png"] {
    try renderPNG(to: path, pixelSize: 512, root: repoRoot) { ctx, size in
        paintSquircleBadge(in: ctx, size: size, insetRatio: 0.015, cornerRadiusRatio: 0.215, emblemScale: 0.36)
    }
}

// 2. :shared adaptive + legacy mipmap densities.
let densities: [(name: String, legacyPx: Int, adaptivePx: Int, ntda3Px: Int)] = [
    ("mdpi", 48, 108, 120),
    ("hdpi", 72, 162, 180),
    ("xhdpi", 96, 216, 240),
    ("xxhdpi", 144, 324, 360),
    ("xxxhdpi", 192, 432, 480),
]

for d in densities {
    let sharedDir = "shared/src/main/res/mipmap-\(d.name)"

    try renderPNG(to: "\(sharedDir)/ic_launcher_background.png", pixelSize: d.adaptivePx, opaque: true, root: repoRoot) { ctx, size in
        paintBackground(in: ctx, rect: CGRect(x: 0, y: 0, width: size, height: size))
    }

    try renderPNG(to: "\(sharedDir)/ic_launcher_foreground.png", pixelSize: d.adaptivePx, root: repoRoot) { ctx, size in
        paintEmblem(in: ctx, center: CGPoint(x: size * 0.5, y: size * 0.5), outerRadius: size * 0.265, monochrome: false)
    }

    try renderPNG(to: "\(sharedDir)/ic_launcher_monochrome.png", pixelSize: d.adaptivePx, root: repoRoot) { ctx, size in
        paintEmblem(in: ctx, center: CGPoint(x: size * 0.5, y: size * 0.5), outerRadius: size * 0.265, monochrome: true)
    }

    try renderPNG(to: "\(sharedDir)/ic_launcher.png", pixelSize: d.legacyPx, root: repoRoot) { ctx, size in
        paintSquircleBadge(in: ctx, size: size, insetRatio: 0.015, cornerRadiusRatio: 0.215, emblemScale: 0.36)
    }

    try renderPNG(to: "\(sharedDir)/ic_launcher_round.png", pixelSize: d.legacyPx, root: repoRoot) { ctx, size in
        paintRoundBadge(in: ctx, size: size)
    }

    // 3. :ntda3 car-launcher high-res BitmapDrawable mipmaps (matches 25/120 = 20.83% corner mask).
    try renderPNG(to: "ntda3/src/main/res/mipmap-\(d.name)/ic_launcher.png", pixelSize: d.ntda3Px, root: repoRoot) { ctx, size in
        paintSquircleBadge(in: ctx, size: size, insetRatio: 0.0, cornerRadiusRatio: 25.0 / 120.0, emblemScale: 0.36)
    }
}

print("Generated HD app icons for :shared, :ntda3, :common, :site, and asset/app_icon_hd.png.")
