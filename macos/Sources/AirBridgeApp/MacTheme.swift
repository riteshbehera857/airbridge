import AppKit
import SwiftUI

/// Adaptive light/dark Sonoma & Sequoia visual tokens aligned with Android's Material 3 palette.
enum MacTheme {
    static let brandTeal = dynamic(light: 0x006B58, dark: 0x7ADBC1)
    static let brandTealContainer = dynamic(light: 0xA6F2DC, dark: 0x005142)

    static let cardBackground = dynamic(
        light: 0xFFFFFF, lightAlpha: 0.72,
        dark: 0xFFFFFF, darkAlpha: 0.06
    )
    static let cardBorder = dynamic(
        light: 0x000000, lightAlpha: 0.08,
        dark: 0xFFFFFF, darkAlpha: 0.11
    )
    static let subtleFill = dynamic(
        light: 0x000000, lightAlpha: 0.045,
        dark: 0xFFFFFF, darkAlpha: 0.075
    )

    static func transportColors(for transport: ActiveTransport) -> (container: Color, content: Color) {
        switch transport {
        case .lan:
            return (
                container: dynamic(light: 0xDDF5EC, dark: 0x0B3D31),
                content: dynamic(light: 0x006B58, dark: 0x7ADBC1)
            )
        case .relay:
            return (
                container: dynamic(light: 0xE8E7FF, dark: 0x262152),
                content: dynamic(light: 0x4F46E5, dark: 0xA5B4FC)
            )
        case .bluetooth:
            return (
                container: dynamic(light: 0xE0EEFF, dark: 0x102E52),
                content: dynamic(light: 0x1D4ED8, dark: 0x93C5FD)
            )
        }
    }

    private static func dynamic(
        light: UInt32,
        lightAlpha: CGFloat = 1.0,
        dark: UInt32,
        darkAlpha: CGFloat = 1.0
    ) -> Color {
        let color = NSColor(name: nil) { appearance in
            let isDark = appearance.bestMatch(from: [.darkAqua, .aqua]) == .darkAqua
            let hex = isDark ? dark : light
            let alpha = isDark ? darkAlpha : lightAlpha
            let r = CGFloat((hex >> 16) & 0xFF) / 255.0
            let g = CGFloat((hex >> 8) & 0xFF) / 255.0
            let b = CGFloat(hex & 0xFF) / 255.0
            return NSColor(srgbRed: r, green: g, blue: b, alpha: alpha)
        }
        return Color(nsColor: color)
    }
}
