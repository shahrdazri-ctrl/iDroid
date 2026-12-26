// SPDX-License-Identifier: GPL-3.0-or-later
// Build-time artwork only. iOS applies the Home Screen icon mask.
import Foundation
import CoreGraphics
import ImageIO
import UniformTypeIdentifiers

@main
struct FinderIcon {
    static func main() {
        let directory = URL(fileURLWithPath: CommandLine.arguments[1], isDirectory: true)
        let color = CGColorSpaceCreateDeviceRGB()
        let dark = CGColor(red: 0.15, green: 0.09, blue: 0.48, alpha: 1)
        let light = CGColor(red: 0.32, green: 0.44, blue: 1, alpha: 1)
        let white = CGColor(red: 1, green: 1, blue: 1, alpha: 1)
        let mint = CGColor(red: 0.35, green: 1, blue: 0.83, alpha: 1)
        let gradient = CGGradient(colorsSpace: color, colors: [dark, light] as CFArray, locations: [0, 1])!
        for scale in [2, 3] {
            let size = 60 * scale
            let canvas = CGContext(data: nil, width: size, height: size, bitsPerComponent: 8, bytesPerRow: 0,
                                   space: color, bitmapInfo: CGImageAlphaInfo.noneSkipLast.rawValue)!
            canvas.scaleBy(x: CGFloat(scale), y: CGFloat(scale))
            canvas.drawLinearGradient(gradient, start: CGPoint(x: 56, y: 0), end: CGPoint(x: 5, y: 60),
                                      options: [.drawsBeforeStartLocation, .drawsAfterEndLocation])
            canvas.setStrokeColor(white)
            canvas.setLineWidth(4.5)
            canvas.setLineCap(.round)
            canvas.strokeEllipse(in: CGRect(x: 11, y: 17, width: 32, height: 32))
            canvas.move(to: CGPoint(x: 38.3, y: 21.7))
            canvas.addLine(to: CGPoint(x: 48.5, y: 11.5))
            canvas.strokePath()
            for index in 0..<4 {
                let rect = CGRect(x: 19.5 + 9 * CGFloat(index % 2), y: 25.5 + 9 * CGFloat(index / 2),
                                  width: 6, height: 6)
                canvas.setFillColor(index == 3 ? mint : white)
                canvas.addPath(CGPath(roundedRect: rect, cornerWidth: 1.8, cornerHeight: 1.8, transform: nil))
                canvas.fillPath()
            }
            let file = directory.appendingPathComponent("Finder60@\(scale)x.png")
            let output = CGImageDestinationCreateWithURL(file as CFURL, UTType.png.identifier as CFString, 1, nil)!
            CGImageDestinationAddImage(output, canvas.makeImage()!, nil)
            precondition(CGImageDestinationFinalize(output))
        }
    }
}
