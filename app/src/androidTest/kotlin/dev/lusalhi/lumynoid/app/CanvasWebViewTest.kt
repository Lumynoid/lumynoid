package dev.lusalhi.lumynoid.app

import android.view.View.MeasureSpec
import android.view.ViewGroup
import android.webkit.WebView
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.InetAddress
import java.net.ServerSocket
import java.net.SocketException
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit.MILLISECONDS
import java.util.concurrent.TimeUnit.SECONDS
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread

/** The canvas page on a real WebView (AD-36): its messages arrive, and nothing else leaves it. */
class CanvasWebViewTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext

    @Test
    fun aMessageOfThePageArrivesUnderTheSandbox() {
        assertTrue("This WebView has no message listener", canvasCanSend())
        withCanvas("<script>lumynoid.postMessage(JSON.stringify({plan: 'B', origin: location.origin}))</script>") { id, messages ->
            assertEquals("{\"plan\":\"B\",\"origin\":\"https://$id.lumynoid-canvas.invalid\"}", messages.next())
        }
    }

    @Test
    fun onlyTheMainFrameCanSend() {
        val page = """
            <iframe srcdoc="<script>try { parent.lumynoid.length; lumynoid.postMessage('frame') } catch (e) {}</script>"></iframe>
            <iframe src="data:text/html,<script>lumynoid.postMessage('data')</script>"></iframe>
            <script>setTimeout(() => lumynoid.postMessage('main'), 1500)</script>
        """.trimIndent()
        withCanvas(page) { _, messages ->
            assertEquals("main", messages.next())
            assertNull(messages.poll(500, MILLISECONDS))
        }
    }

    @Test
    fun aPageThatOnlyExplainsHasNoWayToSend() {
        lateinit var view: WebView
        instrumentation.runOnMainSync {
            view = createCanvasWebView(
                context, UUID.randomUUID().toString(), "<script>document.title = 'bridge ' + typeof lumynoid</script>",
                onMessage = null, onUnavailable = {},
            )
        }
        val titles = LinkedBlockingQueue<String>()
        val deadline = System.nanoTime() + SECONDS.toNanos(15)
        do {
            instrumentation.runOnMainSync { view.title?.takeIf { it.startsWith("bridge") }?.let(titles::add) }
        } while (titles.poll(100, MILLISECONDS)?.also { assertEquals("bridge undefined", it) } == null && System.nanoTime() < deadline)
        instrumentation.runOnMainSync {
            assertEquals("bridge undefined", view.title)
            view.destroy()
        }
    }

    /** Compose adds the view to a plain ViewGroup, which makes a child without layout params WRAP_CONTENT: `100vh` was 0 then. */
    @Test
    fun aFullHeightPageFillsTheView() {
        val page = """
            <div id="full" style="height: 100vh"></div>
            <script>
              const tell = () => { if (innerHeight > 0) lumynoid.postMessage('missing ' + (innerHeight - full.offsetHeight)) };
              tell();
              addEventListener('resize', tell);
            </script>
        """.trimIndent()
        withCanvas(page, size = 1080 to 1920) { _, messages -> assertEquals("missing 0", messages.next()) }
    }

    @Test
    fun aSubmittedFormCanBeReadByThePageAndGoesNowhere() {
        val page = """
            <form id="f"><input name="plan" value="C"></form>
            <script>
              f.addEventListener('submit', e => { e.preventDefault(); lumynoid.postMessage(new FormData(f).get('plan')) });
              f.requestSubmit();
            </script>
        """.trimIndent()
        withCanvas(page) { _, messages -> assertEquals("C", messages.next()) }
    }

    @Test
    fun nothingReachesTheNetworkAndNoNavigationLeavesThePage() {
        val connections = AtomicInteger()
        ServerSocket(0, 10, InetAddress.getByName("127.0.0.1")).use { server ->
            thread(isDaemon = true) {
                try {
                    while (true) server.accept().use { connections.incrementAndGet() }
                } catch (_: SocketException) {
                    // The test closed the server.
                }
            }
            val base = "http://127.0.0.1:${server.localPort}"
            val page = """
                <link rel="stylesheet" href="$base/a.css"><img src="$base/a.png"><script src="$base/a.js"></script>
                <iframe src="$base/frame"></iframe><a id="out" href="$base/link">out</a><a id="app" href="intent://x#Intent;end">app</a>
                <form id="f" action="$base/form" method="post"></form>
                <script>
                  const said = [];
                  fetch('$base/fetch').then(() => said.push('fetch'), () => {});
                  try { new WebSocket('ws://127.0.0.1:${server.localPort}/').onopen = () => said.push('ws') } catch (e) {}
                  try { new EventSource('$base/events') } catch (e) {}
                  try { navigator.sendBeacon('$base/beacon', 'x') } catch (e) {}
                  try { new Worker('$base/worker.js') } catch (e) {}
                  window.open('$base/window');
                  f.submit(); out.click(); app.click();
                  setTimeout(() => { location.href = '$base/location' }, 300);
                  setTimeout(() => lumynoid.postMessage('still here ' + said.length), 2000);
                </script>
            """.trimIndent()
            val blocked = CopyOnWriteArrayList<String>()
            withCanvas(page, onNavigationBlocked = blocked::add) { _, messages ->
                assertEquals("still here 0", messages.next())
                assertTrue("Navigation was not offered to the guard: $blocked", blocked.contains("$base/location"))
            }
        }
        assertEquals(0, connections.get())
    }

    @Test
    fun aCanvasCannotReadWhatAnotherOneStored() {
        val store = """
            <script>
              document.cookie = 'kept=1; max-age=9999';
              const open = indexedDB.open('kept', 1);
              open.onsuccess = () => lumynoid.postMessage('stored');
              open.onerror = () => lumynoid.postMessage('refused');
            </script>
        """.trimIndent()
        val read = """
            <script>
              indexedDB.databases().then(
                all => lumynoid.postMessage(JSON.stringify([all.map(d => d.name), document.cookie])),
                () => lumynoid.postMessage('refused'));
            </script>
        """.trimIndent()
        withCanvas(store) { _, messages -> assertTrue(messages.next() in setOf("stored", "refused")) }
        withCanvas(read) { _, messages -> assertTrue(messages.next() in setOf("[[],\"\"]", "refused")) }
    }

    private fun LinkedBlockingQueue<String>.next(): String? = poll(15, SECONDS)

    private fun WebView.layOutInPlainGroup(width: Int, height: Int) {
        object : ViewGroup(context) {
            override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) = Unit
        }.addView(this)
        measure(MeasureSpec.makeMeasureSpec(width, MeasureSpec.EXACTLY), MeasureSpec.makeMeasureSpec(height, MeasureSpec.EXACTLY))
        layout(0, 0, width, height)
    }

    private fun withCanvas(
        html: String,
        onNavigationBlocked: ((String) -> Unit)? = null,
        size: Pair<Int, Int>? = null,
        action: (String, LinkedBlockingQueue<String>) -> Unit,
    ) {
        val id = UUID.randomUUID().toString()
        val messages = LinkedBlockingQueue<String>()
        lateinit var view: WebView
        instrumentation.runOnMainSync {
            view = createCanvasWebView(
                context, id, html, onMessage = { messages.add(it ?: "not text") }, onNavigationBlocked,
                onUnavailable = { messages.add("unavailable") },
            )
            size?.let { (width, height) -> view.layOutInPlainGroup(width, height) }
        }
        try {
            action(id, messages)
        } finally {
            instrumentation.runOnMainSync { view.destroy() }
        }
    }
}
