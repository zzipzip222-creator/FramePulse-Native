package id.framepulse.nativeopt.ui

import android.content.Context
import android.opengl.GLES20
import android.opengl.GLSurfaceView
import android.os.Process
import android.os.SystemClock
import android.util.AttributeSet
import id.framepulse.nativeopt.nativecore.NativeEngine
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import javax.microedition.khronos.egl.EGLConfig
import javax.microedition.khronos.opengles.GL10
import kotlin.math.cos
import kotlin.math.sin

class StressTestGLView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : GLSurfaceView(context, attrs), GLSurfaceView.Renderer {

    @Volatile
    var useWarmPool: Boolean = true

    @Volatile
    var useAdpf: Boolean = true
        set(value) {
            field = value
            adpfDirty = true
        }

    @Volatile
    var workloadIntensity: Int = 4

    @Volatile
    var lastWorkMs: Double = 0.0
        private set

    @Volatile
    private var adpfDirty = true

    private var program = 0
    private var uTimeLoc = 0
    private var aPosLoc = 0
    private var vertexBuffer: FloatBuffer? = null
    private val vertexCount = 480
    private var lastFrameNs = 0L
    private var startMs = SystemClock.elapsedRealtime()
    private var renderTid = 0

    init {
        setEGLContextClientVersion(2)
        setRenderer(this)
        renderMode = RENDERMODE_CONTINUOUSLY
    }

    override fun onSurfaceCreated(gl: GL10?, config: EGLConfig?) {
        renderTid = Process.myTid()
        GLES20.glClearColor(0.043f, 0.059f, 0.078f, 1.0f)

        val vShader = loadShader(GLES20.GL_VERTEX_SHADER, VERTEX_SHADER)
        val fShader = loadShader(GLES20.GL_FRAGMENT_SHADER, FRAGMENT_SHADER)
        program = GLES20.glCreateProgram().also {
            GLES20.glAttachShader(it, vShader)
            GLES20.glAttachShader(it, fShader)
            GLES20.glLinkProgram(it)
        }
        aPosLoc = GLES20.glGetAttribLocation(program, "aPos")
        uTimeLoc = GLES20.glGetUniformLocation(program, "uTime")

        val coords = FloatArray(vertexCount * 2)
        for (i in 0 until vertexCount) {
            val t = i.toFloat() / vertexCount.toFloat()
            val angle = t * Math.PI.toFloat() * 16f
            val r = 0.12f + t * 0.78f
            coords[i * 2] = cos(angle) * r
            coords[i * 2 + 1] = sin(angle) * r
        }
        vertexBuffer = ByteBuffer.allocateDirect(coords.size * 4)
            .order(ByteOrder.nativeOrder())
            .asFloatBuffer()
            .apply {
                put(coords)
                position(0)
            }

        NativeEngine.resetFrameStats()
        if (useAdpf) {
            NativeEngine.enableAdpf(renderTid)
        }
        adpfDirty = false
    }

    override fun onSurfaceChanged(gl: GL10?, width: Int, height: Int) {
        GLES20.glViewport(0, 0, width, height)
    }

    override fun onDrawFrame(gl: GL10?) {
        val workStartNs = System.nanoTime()

        if (adpfDirty) {
            adpfDirty = false
            if (useAdpf) {
                NativeEngine.enableAdpf(renderTid)
            } else {
                NativeEngine.disableAdpf()
            }
        }

        // Execute real C++ native memory workload (pre-warmed mmap pool vs cold mmap page faults)
        NativeEngine.runFrameMemoryWorkload(workloadIntensity, useWarmPool)

        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)
        GLES20.glUseProgram(program)
        val elapsedSec = (SystemClock.elapsedRealtime() - startMs) / 1000.0f
        GLES20.glUniform1f(uTimeLoc, elapsedSec)

        vertexBuffer?.let { buf ->
            GLES20.glEnableVertexAttribArray(aPosLoc)
            GLES20.glVertexAttribPointer(aPosLoc, 2, GLES20.GL_FLOAT, false, 0, buf)
            GLES20.glDrawArrays(GLES20.GL_POINTS, 0, vertexCount)
            GLES20.glDisableVertexAttribArray(aPosLoc)
        }

        val nowNs = System.nanoTime()
        val workNs = nowNs - workStartNs
        lastWorkMs = workNs / 1_000_000.0
        if (lastFrameNs != 0L) {
            NativeEngine.recordFrame(nowNs - lastFrameNs, workNs)
        }
        lastFrameNs = nowNs
    }

    private fun loadShader(type: Int, code: String): Int {
        return GLES20.glCreateShader(type).also { shader ->
            GLES20.glShaderSource(shader, code)
            GLES20.glCompileShader(shader)
        }
    }

    companion object {
        private const val VERTEX_SHADER = """
            attribute vec2 aPos;
            uniform float uTime;
            varying float vHue;
            void main() {
                float c = cos(uTime * 0.9 + length(aPos) * 2.2);
                float s = sin(uTime * 0.9 + length(aPos) * 2.2);
                vec2 p = vec2(aPos.x * c - aPos.y * s, aPos.x * s + aPos.y * c);
                gl_Position = vec4(p, 0.0, 1.0);
                gl_PointSize = 10.0 + 6.0 * sin(uTime * 2.0 + length(aPos) * 8.0);
                vHue = length(aPos);
            }
        """

        private const val FRAGMENT_SHADER = """
            precision mediump float;
            varying float vHue;
            void main() {
                vec2 d = gl_PointCoord - vec2(0.5);
                if (dot(d, d) > 0.25) discard;
                vec3 col = mix(vec3(0.06, 0.73, 0.51), vec3(0.13, 0.83, 0.93), clamp(vHue, 0.0, 1.0));
                gl_FragColor = vec4(col, 0.92);
            }
        """
    }
}
