package dev.vis.hdr.gpu

/**
 * GLSL for the whole pipeline. Everything per pixel runs here, on the GPU:
 *
 *  1. [downscale]   frame -> 1/4-size condition image (fragment)
 *  2. [convPool]    condition network: 1x1 conv + 3x3/2 average pool + LeakyReLU, per layer (compute)
 *  3. [stats]       instance-norm statistics per channel / final global average (compute)
 *  4. [main]        per-pixel AGCM MLP (3 -> 64 -> 64 -> 3) + the "look" grade, PQ out (fragment)
 *  5. [histogram]   maxRGB histogram of the result for HDR10+ dynamic metadata (compute)
 *  6. [copy]        result -> encoder surface (fragment)
 */
object Shaders {

    /** Full-screen triangle; [uTexMatrix] is the SurfaceTexture transform (identity for bitmaps). */
    const val vertex = """#version 310 es
uniform mat4 uTexMatrix;
uniform int uFlipY;
out vec2 vUv;
void main() {
    vec2 p = vec2(float((gl_VertexID << 1) & 2), float(gl_VertexID & 2));
    gl_Position = vec4(p * 2.0 - 1.0, 0.0, 1.0);
    vec2 uv = uFlipY == 1 ? vec2(p.x, 1.0 - p.y) : p;
    vUv = (uTexMatrix * vec4(uv, 0.0, 1.0)).xy;
}
"""

    private fun samplerHeader(external: Boolean) = if (external) {
        "#extension GL_OES_EGL_image_external_essl3 : require\nuniform highp samplerExternalOES uTex;\n"
    } else {
        "uniform highp sampler2D uTex;\n"
    }

    /** 4 bilinear taps a quarter block from the centre = exact box average of each 4x4 block. */
    fun downscale(external: Boolean) = """#version 310 es
${samplerHeader(external)}
precision highp float;
uniform vec2 uOffset; // a quarter of the source block size, in texture coordinates
in vec2 vUv;
out vec4 outColor;
void main() {
    vec3 c = texture(uTex, vUv + vec2(-uOffset.x, -uOffset.y)).rgb
           + texture(uTex, vUv + vec2( uOffset.x, -uOffset.y)).rgb
           + texture(uTex, vUv + vec2(-uOffset.x,  uOffset.y)).rgb
           + texture(uTex, vUv + vec2( uOffset.x,  uOffset.y)).rgb;
    outColor = vec4(clamp(c * 0.25, 0.0, 1.0), 1.0);
}
"""

    const val LOCAL = 8

    /**
     * One condition block: out = LeakyReLU(AvgPool3x3s2(conv1x1(norm(in)))), zero padding counted in
     * the average (count_include_pad). The first layer reads the condition texture instead of a buffer.
     */
    fun convPool(first: Boolean) = """#version 310 es
precision highp float;
layout(local_size_x = $LOCAL, local_size_y = $LOCAL) in;
layout(std430, binding = 0) readonly buffer Weights { float w[]; };
layout(std430, binding = 2) writeonly buffer Out { float xout[]; };
layout(std430, binding = 3) readonly buffer Norm { vec2 nrm[]; };
${if (first) "uniform highp sampler2D uTex;" else "layout(std430, binding = 1) readonly buffer In { float xin[]; };"}
uniform ivec2 uIn;
uniform ivec2 uOut;
uniform int uCin;
uniform int uWOff;
uniform int uBOff;
uniform int uUseNorm;
void main() {
    ivec2 o = ivec2(gl_GlobalInvocationID.xy);
    int co = int(gl_GlobalInvocationID.z);
    if (o.x >= uOut.x || o.y >= uOut.y) return;
    float bias = w[uBOff + co];
    float acc = 0.0;
    for (int ky = -1; ky <= 1; ky++) {
        for (int kx = -1; kx <= 1; kx++) {
            ivec2 p = o * 2 + ivec2(kx, ky);
            if (p.x < 0 || p.y < 0 || p.x >= uIn.x || p.y >= uIn.y) continue;
            float s = bias;
${if (first) """
            vec3 c = texelFetch(uTex, p, 0).rgb;
            int wo = uWOff + co * 3;
            s += w[wo] * c.r + w[wo + 1] * c.g + w[wo + 2] * c.b;
""" else """
            int plane = uIn.x * uIn.y;
            int base = p.y * uIn.x + p.x;
            int wo = uWOff + co * uCin;
            for (int ci = 0; ci < uCin; ci++) {
                float v = xin[ci * plane + base];
                if (uUseNorm == 1) { vec2 n = nrm[ci]; v = v * n.x + n.y; }
                s += w[wo + ci] * v;
            }
"""}
            acc += s;
        }
    }
    acc /= 9.0;
    acc = acc >= 0.0 ? acc : 0.2 * acc;
    xout[co * uOut.x * uOut.y + o.y * uOut.x + o.x] = acc;
}
"""

    /**
     * One work group per channel. Mode 0: instance-norm (biased variance, eps 1e-5) folded with the
     * affine weights into (a, b) so the next layer computes x * a + b. Mode 1: spatial mean only.
     */
    const val stats = """#version 310 es
precision highp float;
layout(local_size_x = 256) in;
layout(std430, binding = 0) readonly buffer Weights { float w[]; };
layout(std430, binding = 1) readonly buffer In { float xin[]; };
layout(std430, binding = 3) writeonly buffer Norm { vec2 nrm[]; };
uniform int uPlane;
uniform int uGOff;
uniform int uBetaOff;
uniform int uMode;
shared float s1[256];
shared float s2[256];
void main() {
    int c = int(gl_WorkGroupID.x);
    int t = int(gl_LocalInvocationIndex);
    float a = 0.0;
    float b = 0.0;
    for (int i = t; i < uPlane; i += 256) {
        float v = xin[c * uPlane + i];
        a += v;
        b += v * v;
    }
    s1[t] = a;
    s2[t] = b;
    barrier();
    for (int s = 128; s > 0; s >>= 1) {
        if (t < s) { s1[t] += s1[t + s]; s2[t] += s2[t + s]; }
        barrier();
    }
    if (t == 0) {
        float mean = s1[0] / float(uPlane);
        if (uMode == 1) {
            nrm[c] = vec2(mean, 0.0);
        } else {
            float v = max(s2[0] / float(uPlane) - mean * mean, 0.0);
            float k = w[uGOff + c] * inversesqrt(v + 1e-5);
            nrm[c] = vec2(k, w[uBetaOff + c] - mean * k);
        }
    }
}
"""

    private const val pqFunctions = """
const float M1 = 0.1593017578125;
const float M2 = 78.84375;
const float C1 = 0.8359375;
const float C2 = 18.8515625;
const float C3 = 18.6875;
// PQ code value -> nits
vec3 pqToNits(vec3 e) {
    vec3 p = pow(clamp(e, 0.0, 1.0), vec3(1.0 / M2));
    return pow(max(p - C1, 0.0) / (C2 - C3 * p), vec3(1.0 / M1)) * 10000.0;
}
// nits -> PQ code value
vec3 nitsToPq(vec3 n) {
    vec3 y = pow(clamp(n / 10000.0, 0.0, 1.0), vec3(M1));
    return pow((C1 + C2 * y) / (1.0 + C3 * y), vec3(M2));
}
"""

    /**
     * The per-pixel network and the grade. The folded MLP weights live in two uniform blocks
     * (see [dev.vis.hdr.ai.Agcm.fold]); 4,600 multiply-adds per pixel, all highp.
     *
     * Grade, in linear BT.2020 nits: exposure gain -> highlight expansion above 150 nits ->
     * vibrance in ICtCp (hue-preserving, lifts muted colours most) -> smooth roll-off of maxRGB
     * into the target peak, so nothing clips hard.
     */
    /**
     * The per-pixel MLP written out as straight-line code: no local arrays and no loops. Mobile shader
     * compilers (Adreno especially) spill dynamically indexed local arrays to slow scratch memory, which made the
     * network 100x slower and could hit the GPU's watchdog. Only constant indices into the weight blocks remain.
     */
    private val mlp: String = buildString {
        append("// SDR colour -> HDR10 (PQ) code values: the AGCM per-pixel network, then the look.\n")
        append("vec3 hdrify(vec3 rgb) {\n")
        append("    vec4 x = vec4(clamp(rgb, 0.0, 1.0), 1.0);\n")
        for (j in 0 until 16) append("    vec4 h$j = max(W1[$j] * x, 0.0);\n")
        append("    vec4 o = B3;\n")
        for (i in 0 until 16) {
            append("    o += W3[$i] * max(B2[$i]")
            for (j in 0 until 16) append(" + W2[${i * 16 + j}] * h$j")
            append(", 0.0);\n")
        }
        append("    return grade(clamp(o.rgb, 0.0, 1.0));\n")
        append("}\n")
    }

    private val network = """
layout(std140) uniform Hidden { mat4 W2[256]; };
layout(std140) uniform Net { mat4 W1[16]; vec4 B2[16]; mat4 W3[16]; vec4 B3; };
uniform float uGain;
uniform float uHighlights;
uniform float uVibrance;
uniform float uPeak;
uniform float uKnee;
$pqFunctions
const vec3 LUMA = vec3(0.2627, 0.6780, 0.0593);
// BT.2100 ICtCp. GLSL matrices are column-major, so these are written transposed.
const mat3 RGB_TO_LMS = transpose(mat3(1688.0, 2146.0, 262.0, 683.0, 2951.0, 462.0, 99.0, 309.0, 3688.0)) / 4096.0;
const mat3 LMS_TO_ICTCP = transpose(mat3(2048.0, 2048.0, 0.0, 6610.0, -13613.0, 7003.0, 17933.0, -17390.0, -543.0)) / 4096.0;
const mat3 LMS_TO_RGB = transpose(mat3(3.4366066943, -2.5064521187, 0.0698454243, -0.7913295556, 1.9836004518, -0.1922708962, -0.0259498997, -0.0989137147, 1.1248636144));
const mat3 ICTCP_TO_LMS = transpose(mat3(1.0, 0.0086090370, 0.1110296250, 1.0, -0.0086090370, -0.1110296250, 1.0, 0.5600313357, -0.3206271750));

vec3 grade(vec3 pq) {
    vec3 L = pqToNits(pq) * uGain;
    float Y = max(dot(L, LUMA), 1e-6);
    if (uHighlights > 0.0 && Y > 150.0) {
        L *= 150.0 * pow(Y / 150.0, 1.0 + uHighlights) / Y;
    }
    if (uVibrance != 0.0) {
        vec3 ict = LMS_TO_ICTCP * nitsToPq(RGB_TO_LMS * L);
        float chroma = length(ict.yz);
        ict.yz *= 1.0 + uVibrance * clamp(1.0 - chroma / 0.25, 0.0, 1.0);
        L = max(LMS_TO_RGB * pqToNits(ICTCP_TO_LMS * ict), 0.0);
    }
    float m = max(max(L.r, L.g), max(L.b, 1e-6));
    if (m > uKnee) {
        float r = uPeak - uKnee;
        L *= (uKnee + r * (1.0 - exp(-(m - uKnee) / r))) / m;
    }
    return nitsToPq(L);
}

$mlp
"""

    const val LUT_SIZE = 97
    const val LUT_LOCAL = 4

    /**
     * The per-pixel network only depends on a pixel's colour (the scene condition is folded into its weights),
     * so it is evaluated once per entry of a 65x65x65 colour cube instead of once per pixel: ~275k evaluations
     * instead of 8.3 million at 4K. Rebuilt whenever the scene condition or the look changes.
     */
    val lut = """#version 310 es
precision highp float;
precision highp image3D;
layout(local_size_x = $LUT_LOCAL, local_size_y = $LUT_LOCAL, local_size_z = $LUT_LOCAL) in;
layout(rgba16f, binding = 0) writeonly uniform highp image3D uLut;
$network
void main() {
    ivec3 g = ivec3(gl_GlobalInvocationID);
    if (any(greaterThanEqual(g, ivec3($LUT_SIZE)))) return;
    imageStore(uLut, g, vec4(hdrify(vec3(g) / float($LUT_SIZE - 1)), 1.0));
}
"""

    /** Small frames (previews, 720p): the network per pixel is cheaper than filling the cube. */
    fun direct(external: Boolean) = """#version 310 es
${samplerHeader(external)}
precision highp float;
in vec2 vUv;
out vec4 outColor;
$network
void main() { outColor = vec4(hdrify(texture(uTex, vUv).rgb), 1.0); }
"""

    /** Per pixel: one trilinear lookup in the colour cube. */
    fun apply(external: Boolean) = """#version 310 es
${samplerHeader(external)}
precision highp float;
precision highp sampler3D;
uniform highp sampler3D uLut;
in vec2 vUv;
out vec4 outColor;
void main() {
    vec3 c = clamp(texture(uTex, vUv).rgb, 0.0, 1.0);
    // Map [0, 1] onto texel centres so 0 and 1 hit the first and last entries exactly.
    outColor = vec4(texture(uLut, c * ${(LUT_SIZE - 1).toFloat() / LUT_SIZE} + ${0.5f / LUT_SIZE}).rgb, 1.0);
}
"""

    /**
     * Live player view: original on the left of [uSplit], the AI result on the right, rounded corners.
     * [uPqOut] = 1: the window is a BT.2020 PQ surface, so HDR goes out as real HDR and the SDR side is
     * placed at 203 nits. Otherwise the HDR side is tone-mapped (extended Reinhard, white = uWhite) to sRGB.
     * [uRotation] (quarter turns) turns the unrotated decoder frame upright.
     */
    const val display = """#version 310 es
#extension GL_OES_EGL_image_external_essl3 : require
precision highp float;
uniform highp samplerExternalOES uSrc;
uniform highp sampler2D uHdr;
uniform mat4 uSrcMatrix;
uniform float uSplit;
uniform int uPqOut;
uniform float uWhite;
uniform int uRotation;
uniform vec2 uSize;
uniform float uRadius;
uniform vec3 uBackground;
in vec2 vUv;
out vec4 outColor;
$pqFunctions
vec3 srgbToLinear(vec3 c) { return mix(c / 12.92, pow((c + 0.055) / 1.055, vec3(2.4)), step(0.04045, c)); }
vec3 linearToSrgb(vec3 c) { c = clamp(c, 0.0, 1.0); return mix(c * 12.92, 1.055 * pow(c, vec3(1.0 / 2.4)) - 0.055, step(0.0031308, c)); }
const mat3 BT709_TO_BT2020 = transpose(mat3(0.6274, 0.3293, 0.0433, 0.0691, 0.9195, 0.0114, 0.0164, 0.0880, 0.8956));
const mat3 BT2020_TO_BT709 = transpose(mat3(1.6605, -0.5876, -0.0728, -0.1246, 1.1329, -0.0083, -0.0182, -0.1006, 1.1187));
void main() {
    // Rounded corners: paint the card background outside them (a SurfaceView can't be clipped by Compose).
    vec2 px = vec2(vUv.x, 1.0 - vUv.y) * uSize;
    vec2 q = abs(px - uSize * 0.5) - (uSize * 0.5 - uRadius);
    float outside = length(max(q, 0.0)) - uRadius;
    // Upright frame coordinates, then into the decoder's (unrotated) frame.
    vec2 uv = vUv;
    vec2 f = uv;
    // Rotation metadata means "turn clockwise to display", so sample counter-clockwise.
    if (uRotation == 1) f = vec2(1.0 - uv.y, uv.x);
    else if (uRotation == 2) f = vec2(1.0 - uv.x, 1.0 - uv.y);
    else if (uRotation == 3) f = vec2(uv.y, 1.0 - uv.x);
    vec3 c;
    if (uv.x < uSplit) {
        vec3 sdr = clamp(texture(uSrc, (uSrcMatrix * vec4(f, 0.0, 1.0)).xy).rgb, 0.0, 1.0);
        c = uPqOut == 1 ? nitsToPq(BT709_TO_BT2020 * srgbToLinear(sdr) * 203.0) : sdr;
    } else {
        vec3 pq = texture(uHdr, f).rgb;
        if (uPqOut == 1) {
            c = pq;
        } else {
            vec3 l = max(BT2020_TO_BT709 * (pqToNits(pq) / 203.0), 0.0);
            float m = max(max(l.r, l.g), max(l.b, 1e-6));
            l *= (1.0 + m / (uWhite * uWhite)) / (1.0 + m);
            c = linearToSrgb(l);
        }
    }
    // The split line
    float line = 1.0 - smoothstep(0.0, 1.5, abs(px.x - uSplit * uSize.x) - 1.0);
    vec3 white = uPqOut == 1 ? nitsToPq(vec3(203.0)) : vec3(1.0);
    c = mix(c, white, line);
    vec3 bg = uPqOut == 1 ? nitsToPq(BT709_TO_BT2020 * srgbToLinear(uBackground) * 203.0) : uBackground;
    outColor = vec4(mix(c, bg, clamp(outside + 0.5, 0.0, 1.0)), 1.0);
}
"""

    /** Copies a decoder frame (OES) as-is, for grabbing still frames. */
    const val grab = """#version 310 es
#extension GL_OES_EGL_image_external_essl3 : require
precision highp float;
uniform highp samplerExternalOES uTex;
in vec2 vUv;
out vec4 outColor;
void main() { outColor = vec4(clamp(texture(uTex, vUv).rgb, 0.0, 1.0), 1.0); }
"""

    /** Plain texture copy (the PQ result to the encoder's input surface). */
    const val copy = """#version 310 es
precision highp float;
uniform highp sampler2D uTex;
in vec2 vUv;
out vec4 outColor;
void main() { outColor = vec4(texture(uTex, vUv).rgb, 1.0); }
"""

    const val HIST_BINS = 1024

    /** maxRGB histogram of the PQ result (10-bit codes) plus the per-channel maxima. */
    const val histogram = """#version 310 es
precision highp float;
layout(local_size_x = 16, local_size_y = 16) in;
uniform highp sampler2D uTex;
uniform ivec2 uSize;
uniform int uStep;
layout(std430, binding = 4) buffer Hist { uint maxc[4]; uint hist[1024]; };
shared uint lh[1024];
void main() {
    uint t = gl_LocalInvocationIndex;
    for (uint i = t; i < 1024u; i += 256u) lh[i] = 0u;
    barrier();
    ivec2 p = ivec2(gl_GlobalInvocationID.xy) * uStep;
    if (p.x < uSize.x && p.y < uSize.y) {
        uvec3 q = uvec3(round(clamp(texelFetch(uTex, p, 0).rgb, 0.0, 1.0) * 1023.0));
        atomicMax(maxc[0], q.r);
        atomicMax(maxc[1], q.g);
        atomicMax(maxc[2], q.b);
        atomicAdd(lh[max(q.r, max(q.g, q.b))], 1u);
    }
    barrier();
    for (uint i = t; i < 1024u; i += 256u) if (lh[i] > 0u) atomicAdd(hist[i], lh[i]);
}
"""
}
