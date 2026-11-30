package dev.vis.hdr.video

/**
 * How the AI's HDR result is pushed further. All of it runs in the same GPU pass as the network.
 *
 * @param exposure brightness in stops (EV) on top of the AI's own mapping.
 * @param highlights how much brighter than diffuse white highlights get (0 = as the AI decided).
 * @param vibrance boost for muted colours, hue-preserving (ICtCp); saturated colours are left alone.
 * @param peakNits brightest level in the file; everything rolls off smoothly into it.
 */
data class Look(
    val exposure: Float,
    val highlights: Float,
    val vibrance: Float,
    val peakNits: Int,
)

enum class Preset(val label: String, val exposure: Float, val highlights: Float, val vibrance: Float) {
    NATURAL("Natural", 0f, 0f, 0f),
    VIVID("Vivid", 0.8f, 0.25f, 0.35f),
    PUNCHY("Punchy", 1.2f, 0.45f, 0.6f),
    CUSTOM("Custom", 0.8f, 0.25f, 0.35f);

    fun look(peakNits: Int) = Look(exposure, highlights, vibrance, peakNits)
}

enum class Quality(val label: String, val bitsPerPixel: Float, val jpegQuality: Int) {
    STANDARD("Standard", 0.09f, 88),
    HIGH("High", 0.15f, 94),
    MAX("Max", 0.24f, 98),
}

val PeakOptions = listOf(1000, 1600, 2000, 4000)
