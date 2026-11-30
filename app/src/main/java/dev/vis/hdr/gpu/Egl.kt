package dev.vis.hdr.gpu

import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLExt
import android.opengl.EGLSurface
import android.opengl.GLES20
import android.opengl.GLES30
import android.opengl.GLES31
import android.view.Surface

class GpuException(message: String) : RuntimeException(message)

/**
 * An OpenGL ES 3.1 context. With [tenBit] it uses an RGBA 10:10:10:2 config so window surfaces can be
 * handed to a video encoder as 10-bit BT.2020 PQ (HDR10); otherwise a plain 8-bit config for off-screen work.
 * Must be used from a single thread.
 */
class Egl(tenBit: Boolean, lowPriority: Boolean = false) {
    val display: EGLDisplay = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
    private val config: EGLConfig
    val context: EGLContext
    private val pbuffer: EGLSurface

    init {
        if (display == EGL14.EGL_NO_DISPLAY) throw GpuException("No EGL display")
        val v = IntArray(2)
        if (!EGL14.eglInitialize(display, v, 0, v, 1)) throw GpuException("eglInitialize failed")
        config = chooseConfig(tenBit) ?: throw GpuException(
            if (tenBit) "This GPU can't render 10-bit video frames" else "No suitable EGL config",
        )
        // Background conversions run at low GPU priority (where the driver supports it) so the UI stays smooth.
        val priority = lowPriority && EGL14.eglQueryString(display, EGL14.EGL_EXTENSIONS).orEmpty().contains("EGL_IMG_context_priority")
        val ctxAttrs = if (priority) {
            intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 3, EGL_CONTEXT_PRIORITY_LEVEL_IMG, EGL_CONTEXT_PRIORITY_LOW_IMG, EGL14.EGL_NONE)
        } else {
            intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 3, EGL14.EGL_NONE)
        }
        context = EGL14.eglCreateContext(display, config, EGL14.EGL_NO_CONTEXT, ctxAttrs, 0)
        if (context == EGL14.EGL_NO_CONTEXT) throw GpuException("Couldn't create an OpenGL ES 3 context")
        pbuffer = EGL14.eglCreatePbufferSurface(display, config, intArrayOf(EGL14.EGL_WIDTH, 1, EGL14.EGL_HEIGHT, 1, EGL14.EGL_NONE), 0)
        if (pbuffer == EGL14.EGL_NO_SURFACE) throw GpuException("Couldn't create a pbuffer surface")
        makeCurrent(pbuffer)
        val version = IntArray(2)
        GLES30.glGetIntegerv(GLES30.GL_MAJOR_VERSION, version, 0)
        GLES30.glGetIntegerv(GLES30.GL_MINOR_VERSION, version, 1)
        if (version[0] < 3 || (version[0] == 3 && version[1] < 1)) {
            release()
            throw GpuException("The GPU needs OpenGL ES 3.1 (this one has ${version[0]}.${version[1]})")
        }
    }

    val hasPqColorspace: Boolean
        get() = EGL14.eglQueryString(display, EGL14.EGL_EXTENSIONS).orEmpty().contains("EGL_EXT_gl_colorspace_bt2020_pq")

    val renderer: String get() = GLES20.glGetString(GLES20.GL_RENDERER).orEmpty()

    /** A window surface on [surface] (the encoder input) whose pixels are BT.2020 PQ code values. */
    fun createPqWindowSurface(surface: Surface): EGLSurface {
        if (!hasPqColorspace) throw GpuException("This phone's graphics driver can't output HDR10 (no BT.2020 PQ colour space)")
        val attrs = intArrayOf(EGL_GL_COLORSPACE_KHR, EGL_GL_COLORSPACE_BT2020_PQ_EXT, EGL14.EGL_NONE)
        val s = EGL14.eglCreateWindowSurface(display, config, surface, attrs, 0)
        if (s == EGL14.EGL_NO_SURFACE) throw GpuException("Couldn't attach the GPU to the video encoder (EGL error ${EGL14.eglGetError()})")
        return s
    }

    /** Untagged window surface (tests on devices without HDR output). */
    fun createWindowSurface(surface: Surface): EGLSurface =
        EGL14.eglCreateWindowSurface(display, config, surface, intArrayOf(EGL14.EGL_NONE), 0).also {
            if (it == EGL14.EGL_NO_SURFACE) throw GpuException("eglCreateWindowSurface failed (${EGL14.eglGetError()})")
        }

    fun makeCurrent(surface: EGLSurface = pbuffer) {
        if (!EGL14.eglMakeCurrent(display, surface, surface, context)) throw GpuException("eglMakeCurrent failed (${EGL14.eglGetError()})")
    }

    fun swap(surface: EGLSurface, presentationTimeNs: Long) {
        EGLExt.eglPresentationTimeANDROID(display, surface, presentationTimeNs)
        if (!EGL14.eglSwapBuffers(display, surface)) throw GpuException("eglSwapBuffers failed (${EGL14.eglGetError()})")
    }

    fun destroySurface(surface: EGLSurface) {
        makeCurrent(pbuffer)
        EGL14.eglDestroySurface(display, surface)
    }

    fun release() {
        EGL14.eglMakeCurrent(display, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
        EGL14.eglDestroySurface(display, pbuffer)
        EGL14.eglDestroyContext(display, context)
        EGL14.eglReleaseThread()
        EGL14.eglTerminate(display)
    }

    private fun chooseConfig(tenBit: Boolean): EGLConfig? {
        val bits = if (tenBit) intArrayOf(10, 10, 10, 2) else intArrayOf(8, 8, 8, 8)
        // Recordable lets the encoder consume the buffers directly; not every driver offers it with 10-bit.
        for (recordable in listOf(true, false)) {
            val attrs = mutableListOf(
                EGL14.EGL_RED_SIZE, bits[0], EGL14.EGL_GREEN_SIZE, bits[1], EGL14.EGL_BLUE_SIZE, bits[2], EGL14.EGL_ALPHA_SIZE, bits[3],
                EGL14.EGL_RENDERABLE_TYPE, EGLExt.EGL_OPENGL_ES3_BIT_KHR,
                EGL14.EGL_SURFACE_TYPE, EGL14.EGL_WINDOW_BIT or EGL14.EGL_PBUFFER_BIT,
            )
            if (recordable) attrs += listOf(EGL_RECORDABLE_ANDROID, 1)
            attrs += EGL14.EGL_NONE
            val configs = arrayOfNulls<EGLConfig>(32)
            val n = IntArray(1)
            if (!EGL14.eglChooseConfig(display, attrs.toIntArray(), 0, configs, 0, configs.size, n, 0)) continue
            // eglChooseConfig sorts deeper configs first; take an exact match.
            for (i in 0 until n[0]) {
                val c = configs[i] ?: continue
                if (attr(c, EGL14.EGL_RED_SIZE) == bits[0] && attr(c, EGL14.EGL_GREEN_SIZE) == bits[1] &&
                    attr(c, EGL14.EGL_BLUE_SIZE) == bits[2] && attr(c, EGL14.EGL_ALPHA_SIZE) == bits[3]
                ) return c
            }
        }
        return null
    }

    private fun attr(c: EGLConfig, a: Int): Int = IntArray(1).also { EGL14.eglGetConfigAttrib(display, c, a, it, 0) }[0]

    companion object {
        private const val EGL_RECORDABLE_ANDROID = 0x3142
        private const val EGL_CONTEXT_PRIORITY_LEVEL_IMG = 0x3100
        private const val EGL_CONTEXT_PRIORITY_LOW_IMG = 0x3103
        private const val EGL_GL_COLORSPACE_KHR = 0x309D
        private const val EGL_GL_COLORSPACE_BT2020_PQ_EXT = 0x3340
    }
}

object Gl {
    fun check(what: String) {
        val e = GLES20.glGetError()
        if (e != GLES20.GL_NO_ERROR) throw GpuException("$what failed (GL error 0x${Integer.toHexString(e)})")
    }

    private fun shader(type: Int, src: String): Int {
        val s = GLES20.glCreateShader(type)
        GLES20.glShaderSource(s, src)
        GLES20.glCompileShader(s)
        val ok = IntArray(1)
        GLES20.glGetShaderiv(s, GLES20.GL_COMPILE_STATUS, ok, 0)
        if (ok[0] == 0) {
            val log = GLES20.glGetShaderInfoLog(s)
            GLES20.glDeleteShader(s)
            throw GpuException("Shader didn't compile: $log")
        }
        return s
    }

    private fun link(vararg shaders: Int): Int {
        val p = GLES20.glCreateProgram()
        shaders.forEach { GLES20.glAttachShader(p, it) }
        GLES20.glLinkProgram(p)
        shaders.forEach { GLES20.glDeleteShader(it) }
        val ok = IntArray(1)
        GLES20.glGetProgramiv(p, GLES20.GL_LINK_STATUS, ok, 0)
        if (ok[0] == 0) {
            val log = GLES20.glGetProgramInfoLog(p)
            GLES20.glDeleteProgram(p)
            throw GpuException("Shader didn't link: $log")
        }
        return p
    }

    fun program(vertex: String, fragment: String) = link(shader(GLES20.GL_VERTEX_SHADER, vertex), shader(GLES20.GL_FRAGMENT_SHADER, fragment))
    fun compute(src: String) = link(shader(GLES31.GL_COMPUTE_SHADER, src))

    fun texture2D(internalFormat: Int, w: Int, h: Int, filter: Int): Int {
        val t = IntArray(1)
        GLES20.glGenTextures(1, t, 0)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, t[0])
        GLES30.glTexStorage2D(GLES20.GL_TEXTURE_2D, 1, internalFormat, w, h)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, filter)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, filter)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
        check("texture ${w}x$h")
        return t[0]
    }

    fun framebuffer(texture: Int): Int {
        val f = IntArray(1)
        GLES20.glGenFramebuffers(1, f, 0)
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, f[0])
        GLES20.glFramebufferTexture2D(GLES20.GL_FRAMEBUFFER, GLES20.GL_COLOR_ATTACHMENT0, GLES20.GL_TEXTURE_2D, texture, 0)
        val status = GLES20.glCheckFramebufferStatus(GLES20.GL_FRAMEBUFFER)
        if (status != GLES20.GL_FRAMEBUFFER_COMPLETE) throw GpuException("Framebuffer incomplete (0x${Integer.toHexString(status)})")
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0)
        return f[0]
    }

    fun buffer(target: Int, bytes: Int, usage: Int = GLES20.GL_DYNAMIC_DRAW): Int {
        val b = IntArray(1)
        GLES20.glGenBuffers(1, b, 0)
        GLES20.glBindBuffer(target, b[0])
        GLES20.glBufferData(target, bytes, null, usage)
        check("buffer of $bytes bytes")
        return b[0]
    }
}
