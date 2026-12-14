package dev.lusalhi.lumynoid.app

import android.animation.ValueAnimator
import android.content.res.Resources
import android.opengl.EGL14 as EGL
import android.opengl.GLES20 as GL
import android.util.Log
import android.view.Surface
import androidx.compose.foundation.AndroidEmbeddedExternalSurface
import androidx.compose.foundation.Image
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.unit.IntSize
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext

// Match the landing renderer's 1.5x backing store, independently of the phone's display density.
private val FlameSize = IntSize(540, 420)
private const val FrameIntervalNanos = 32_000_000L
private const val VertexSource = """
    attribute vec2 position;
    varying highp vec2 uv;
    void main() {
        uv = vec2(position.x, 1.0 - position.y);
        gl_Position = vec4(position * 2.0 - 1.0, 0.0, 1.0);
    }
"""

@Composable
internal fun LivingFlame(modifier: Modifier) {
    val resources = LocalResources.current
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    // Only the latest contact crosses threads; the render thread owns its wake history.
    val input = remember { AtomicReference<Offset>() }
    var visible by remember { mutableStateOf(true) }
    var failed by remember { mutableStateOf(false) }
    BoxWithConstraints(
        modifier.onGloballyPositioned { visible = !it.boundsInWindow().isEmpty },
        contentAlignment = Alignment.TopCenter,
    ) {
        if (failed) {
            Image(painterResource(R.drawable.lumynoid_mark), null, Modifier.align(Alignment.Center).fillMaxHeight(0.72f))
        } else if (visible) {
            var ready by remember { mutableStateOf(false) }
            // TextureView resets its buffer to its own layout size after backgrounding. Scale the
            // whole view, not just the buffer, so the viewport and visor stay aligned on resume.
            val density = LocalDensity.current
            val width = with(density) { FlameSize.width.toDp() }
            val height = with(density) { FlameSize.height.toDp() }
            val displayWidth = maxWidth
            val displayHeight = maxHeight
            AndroidEmbeddedExternalSurface(
                modifier = Modifier.align(Alignment.Center).requiredSize(width, height)
                    .graphicsLayer {
                        scaleX = displayWidth / width
                        scaleY = displayHeight / height
                    }
                    .flareOnTouch(input),
                isOpaque = false,
            ) {
                onSurface { surface, _, _ ->
                    try {
                        renderFlame(surface, resources, lifecycle, input) { ready = true }
                    } catch (error: IllegalStateException) {
                        currentCoroutineContext().ensureActive()
                        Log.e("LivingFlame", "Unable to render the welcome shader", error)
                        failed = true
                    }
                }
            }
            if (ready) {
                // The transparent visor stays fixed as the fire moves behind it.
                Image(
                    painterResource(R.drawable.lumy_visor), null,
                    Modifier.offset(y = maxHeight * (111f / 280f))
                        .size(maxWidth * (150f / 360f), maxHeight * (126f / 280f)),
                )
            }
        }
    }
}

/** Observe touches without consuming the parent's vertical scroll gestures. */
private fun Modifier.flareOnTouch(input: AtomicReference<Offset>) = pointerInput(input) {
    awaitEachGesture {
        val down = awaitFirstDown(requireUnconsumed = false)
        var last = down.position
        input.set(Offset(last.x / size.width, last.y / size.height))
        val spacing = size.width * 0.08f
        while (true) {
            val point = awaitPointerEvent().changes.firstOrNull { it.id == down.id } ?: break
            if (!point.pressed || point.isConsumed) break
            if ((point.position - last).getDistanceSquared() > spacing * spacing) {
                last = point.position
                input.set(Offset(last.x / size.width, last.y / size.height))
            }
        }
    }
}

private suspend fun renderFlame(
    surface: Surface,
    resources: Resources,
    lifecycle: Lifecycle,
    input: AtomicReference<Offset>,
    onReady: () -> Unit,
) {
    // An EGL context must stay on one OS thread, including across suspended frames.
    Executors.newSingleThreadExecutor { Thread(it, "LivingFlame") }.asCoroutineDispatcher().use { worker ->
        withContext(worker) {
            val source = resources.openRawResource(R.raw.living_flame).bufferedReader().use { it.readText() }
            withFlameContext(surface) { present ->
                val flame = FlameProgram(source)
                lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
                    val animate = ValueAnimator.areAnimatorsEnabled()
                    var previous = 0L
                    do {
                        val frame = withFrameNanos { it }
                        if (frame - previous < FrameIntervalNanos) continue
                        if (!surface.isValid) break
                        val dt = if (previous == 0L) 0f else (frame - previous) / 1_000_000_000f
                        flame.draw(dt, input.getAndSet(null))
                        check(present()) { "Could not present Living Flame" }
                        if (previous == 0L) onReady()
                        previous = frame
                    } while (animate && isActive)
                }
            }
        }
    }
}

private class FlameProgram(source: String) {
    private val program = GL.glCreateProgram()
    private val seconds: Int
    private val touches: Int
    private val history = FloatArray(12 * 3)
    private var time = 0f
    private val triangle = ByteBuffer.allocateDirect(6 * Float.SIZE_BYTES).order(ByteOrder.nativeOrder()).asFloatBuffer()

    init {
        val status = IntArray(1)
        fun attach(type: Int, code: String) {
            val shader = GL.glCreateShader(type)
            GL.glShaderSource(shader, code)
            GL.glCompileShader(shader)
            GL.glGetShaderiv(shader, GL.GL_COMPILE_STATUS, status, 0)
            check(status[0] != 0) { GL.glGetShaderInfoLog(shader) }
            GL.glAttachShader(program, shader)
            GL.glDeleteShader(shader)
        }
        attach(GL.GL_VERTEX_SHADER, VertexSource)
        attach(GL.GL_FRAGMENT_SHADER, source)
        GL.glBindAttribLocation(program, 0, "position")
        GL.glLinkProgram(program)
        GL.glGetProgramiv(program, GL.GL_LINK_STATUS, status, 0)
        check(status[0] != 0) { GL.glGetProgramInfoLog(program) }
        GL.glUseProgram(program)
        triangle.put(floatArrayOf(0f, 0f, 2f, 0f, 0f, 2f)).rewind()
        GL.glVertexAttribPointer(0, 2, GL.GL_FLOAT, false, 0, triangle)
        GL.glEnableVertexAttribArray(0)
        GL.glViewport(0, 0, FlameSize.width, FlameSize.height)
        val ink = LumynoidColors.Dark.signal
        GL.glUniform3f(GL.glGetUniformLocation(program, "tint"), ink.red, ink.green, ink.blue)
        seconds = GL.glGetUniformLocation(program, "seconds")
        touches = GL.glGetUniformLocation(program, "touches[0]")
    }

    fun draw(delta: Float, contact: Offset?) {
        time += delta
        if (contact != null) {
            history.copyInto(history, destinationOffset = 3, endIndex = history.size - 3)
            history[0] = contact.x
            history[1] = contact.y
            history[2] = 1f + time / 1.1f
            GL.glUniform3fv(touches, history.size / 3, history, 0)
        }
        GL.glUniform1f(seconds, time)
        GL.glDrawArrays(GL.GL_TRIANGLES, 0, 3)
    }
}

/** Context destruction releases the program and all attached shader objects on every exit path. */
private suspend fun withFlameContext(surface: Surface, render: suspend (present: () -> Boolean) -> Unit) {
    val display = EGL.eglGetDisplay(EGL.EGL_DEFAULT_DISPLAY)
    check(EGL.eglInitialize(display, null, 0, null, 0)) { "EGL unavailable" }
    var context = EGL.EGL_NO_CONTEXT
    var window = EGL.EGL_NO_SURFACE
    try {
        val attributes = intArrayOf(
            EGL.EGL_SURFACE_TYPE, EGL.EGL_WINDOW_BIT, EGL.EGL_RENDERABLE_TYPE, EGL.EGL_OPENGL_ES2_BIT,
            EGL.EGL_RED_SIZE, 8, EGL.EGL_GREEN_SIZE, 8, EGL.EGL_BLUE_SIZE, 8, EGL.EGL_ALPHA_SIZE, 8, EGL.EGL_NONE,
        )
        val configs = arrayOfNulls<android.opengl.EGLConfig>(1)
        val count = IntArray(1)
        check(EGL.eglChooseConfig(display, attributes, 0, configs, 0, 1, count, 0) && count[0] > 0) { "No RGBA EGL config" }
        val config = configs[0]
        val version = intArrayOf(EGL.EGL_CONTEXT_CLIENT_VERSION, 2, EGL.EGL_NONE)
        context = EGL.eglCreateContext(display, config, EGL.EGL_NO_CONTEXT, version, 0)
        check(context != EGL.EGL_NO_CONTEXT) { "No GLES context" }
        currentCoroutineContext().ensureActive()
        if (!surface.isValid) return
        window = try {
            EGL.eglCreateWindowSurface(display, config, surface, intArrayOf(EGL.EGL_NONE), 0)
        } catch (invalidSurface: IllegalArgumentException) {
            throw IllegalStateException("Invalid EGL window", invalidSurface)
        }
        check(window != EGL.EGL_NO_SURFACE && EGL.eglMakeCurrent(display, window, window, context)) { "No EGL surface" }
        render { EGL.eglSwapBuffers(display, window) }
    } finally {
        EGL.eglMakeCurrent(display, EGL.EGL_NO_SURFACE, EGL.EGL_NO_SURFACE, EGL.EGL_NO_CONTEXT)
        if (window != EGL.EGL_NO_SURFACE) EGL.eglDestroySurface(display, window)
        if (context != EGL.EGL_NO_CONTEXT) EGL.eglDestroyContext(display, context)
        EGL.eglTerminate(display)
        EGL.eglReleaseThread()
    }
}
