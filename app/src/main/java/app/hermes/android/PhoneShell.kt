package app.hermes.android

import android.annotation.SuppressLint
import android.content.Context
import android.net.Uri
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebMessage
import android.webkit.WebMessagePort
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean

/** No Android JS interface. A disposable worker sees only a manifest, numeric handles and a virtual Bash filesystem. */
internal class PhoneShell(
    context: Context,
    private val folder: PhoneFolder,
    request: PhoneFileRequest,
    private val allowed: () -> Boolean,
    private val mountedRoots: List<PhoneMountedRoot> = emptyList(),
    private val approve: suspend (PhoneWrite) -> Boolean,
) {
    private val app = context.applicationContext
    private val closed = AtomicBoolean()
    private val messages = Channel<String>(64)
    private val mutex = Mutex()
    private val tree =
        PhoneTree(app.contentResolver, folder, request, PhoneBackupRecords(app), mountedRoots) {
            !closed.get() && allowed()
        }
    private var view: WebView? = null
    private var port: WebMessagePort? = null

    suspend fun exec(
        command: String,
        cwd: String?,
        stdin: String?,
        seconds: Int,
    ): JSONObject =
        mutex.withLock {
            require(command.length <= 2 * 1024 * 1024 && (stdin?.length ?: 0) <= 2 * 1024 * 1024)
            withContext(Dispatchers.IO) {
                try {
                    val result =
                        withTimeout(seconds.coerceIn(1, 90) * 1000L) {
                            guard()
                            val job = JSONObject().put("command", command).put("cwd", cwd).put("stdin", stdin)
                            if (view == null) {
                                val script =
                                    app.assets
                                        .open("phone-shell/worker.js")
                                        .bufferedReader()
                                        .use { it.readText() }
                                job
                                    .put(
                                        "arch",
                                        android.system.Os
                                            .uname()
                                            .machine,
                                    ).put("files", runInterruptible { tree.manifest() })
                                guard()
                                withContext(Dispatchers.Main.immediate) { start(script) }
                                check(messages.receive() == "ready")
                            }
                            send(job)
                            readResult()
                        }
                    guard()
                    val writes = result.optJSONArray("writes") ?: error("Missing change set")
                    if (writes.length() > 0) {
                        check(result.getInt("exit_code") == 0)
                        val change = runInterruptible { tree.prepare(writes) }
                        guard()
                        if (!approve(change)) throw FolderProblem("未保存", "The user declined this change")
                        currentCoroutineContext().ensureActive()
                        guard()
                        tree.save(change)
                    }
                    guard()
                    deviceOutput(result.getString("output"), result.getInt("exit_code"), result.getBoolean("truncated"))
                } catch (e: Throwable) {
                    dispose()
                    throw e
                }
            }
        }

    private suspend fun readResult(): JSONObject {
        while (true) {
            val data = messages.receive()
            guard()
            check(data.length <= 16 * 1024 * 1024)
            val frame = JSONObject(data)
            when (frame.getString("kind")) {
                "read" -> {
                    val body = runInterruptible { tree.read(frame.getInt("index")) }
                    send(JSONObject().put("kind", "file").put("id", frame.getInt("id")).put("body", body))
                }
                "result" -> return frame
                else -> throw FolderProblem("无法在这里完成这项操作", "Operation unavailable in the phone folder")
            }
        }
    }

    private fun guard() {
        if (closed.get() || !allowed()) throw FolderProblem("已停止共享", "Folder access ended")
    }

    private suspend fun send(value: JSONObject) {
        guard()
        val message = WebMessage(value.toString())
        withContext(Dispatchers.Main.immediate) {
            guard()
            checkNotNull(port).postMessage(message)
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun start(script: String) {
        guard()
        val origin = Uri.parse("https://${UUID.randomUUID()}.invalid")
        val browser = WebView(app)
        view = browser
        browser.settings.apply {
            allowFileAccess = false
            allowContentAccess = false
            blockNetworkLoads = true
            blockNetworkImage = true
            domStorageEnabled = false
            javaScriptCanOpenWindowsAutomatically = false
            javaScriptEnabled = true
        }
        browser.webViewClient =
            object : WebViewClient() {
                override fun shouldOverrideUrlLoading(
                    view: WebView,
                    request: WebResourceRequest,
                ) = true

                override fun shouldInterceptRequest(
                    view: WebView,
                    request: WebResourceRequest,
                ) = WebResourceResponse("text/plain", "utf-8", ByteArrayInputStream(ByteArray(0)))

                override fun onRenderProcessGone(
                    view: WebView,
                    detail: RenderProcessGoneDetail,
                ): Boolean {
                    messages.close()
                    return true
                }

                override fun onPageFinished(
                    view: WebView,
                    url: String?,
                ) {
                    if (port != null || closed.get() || url != "$origin/") return
                    val ports = view.createWebMessageChannel()
                    port = ports[0]
                    ports[0].setWebMessageCallback(
                        object : WebMessagePort.WebMessageCallback() {
                            override fun onMessage(
                                port: WebMessagePort,
                                message: WebMessage,
                            ) {
                                if (messages.trySend(message.data.orEmpty()).isFailure) messages.close()
                            }
                        },
                    )
                    view.postWebMessage(WebMessage(script, arrayOf(ports[1])), origin)
                }
            }
        browser.loadDataWithBaseURL("$origin/", HOST, "text/html", "UTF-8", null)
    }

    suspend fun dispose() {
        if (!closed.compareAndSet(false, true)) return
        messages.close()
        withContext(NonCancellable + Dispatchers.Main.immediate) {
            runCatching { port?.close() }
            port = null
            view?.destroy()
            view = null
        }
    }

    private companion object {
        const val HOST = """<!doctype html><meta http-equiv="Content-Security-Policy"
            content="default-src 'none'; connect-src 'none'; script-src 'unsafe-inline'; worker-src blob:; base-uri 'none'; form-action 'none'">
            <script>
            addEventListener('message',e=>{
              const port=e.ports[0];
              const fail=()=>port.postMessage('{"kind":"failed"}');
              try {
                const src=URL.createObjectURL(new Blob([e.data],{type:'text/javascript'}));
                const worker=new Worker(src);
                URL.revokeObjectURL(src);
                worker.onmessage=e=>port.postMessage(JSON.stringify(e.data));
                worker.onerror=fail;
                port.onmessage=e=>worker.postMessage(JSON.parse(e.data));
                port.postMessage('ready');
              } catch (_) {fail()}
            },{once:true});
            </script>"""
    }
}

internal fun deviceOutput(
    text: String,
    code: Int,
    truncated: Boolean,
): JSONObject {
    val bytes = text.toByteArray()
    var offset = (bytes.size - 1_048_576).coerceAtLeast(0)
    while (offset in 1 until bytes.size && bytes[offset].toInt() and 0xc0 == 0x80) offset++
    return JSONObject()
        .put("output", if (offset > 0) bytes.decodeToString(offset) else text)
        .put("exit_code", code)
        .put("truncated", truncated || offset > 0)
}
