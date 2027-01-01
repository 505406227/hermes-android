package app.hermes.android

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeout
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.json.JSONArray
import org.json.JSONObject
import java.io.Closeable
import java.io.File
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.TimeUnit

internal const val SAMPLE_FILE = "/work/report.md"

internal fun sampleStat(
    body: String,
    stamp: String = "1",
    path: String = SAMPLE_FILE,
): String =
    JSONObject()
        .put("path", path)
        .put("size", body.encodeToByteArray().size)
        .put("stamp", stamp)
        .toString()

internal fun sampleText(
    body: String,
    path: String = SAMPLE_FILE,
    partial: Boolean = false,
): String =
    JSONObject()
        .put("path", path)
        .put("byteSize", body.encodeToByteArray().size)
        .put("text", body)
        .put("binary", false)
        .put("truncated", partial)
        .toString()

internal fun sampleDirectory(
    dir: String,
    names: List<String> = listOf("report.md"),
    folders: Boolean = false,
): String =
    JSONObject()
        .put(
            "entries",
            JSONArray().apply {
                for (name in names) put(JSONObject().put("path", "$dir/$name").put("name", name).put("isDirectory", folders))
            },
        ).toString()

internal fun sampleEntry(
    path: String,
    size: Int,
    mtime: Double = 100.042,
) = JSONObject()
    .put("path", path)
    .put("name", workspaceFileBasename(path))
    .put("size", size)
    .put("mtime", mtime)
    .put("mime_type", "text/markdown")
    .put("is_directory", false)

internal fun sampleManaged(
    dir: String,
    vararg entries: JSONObject,
): String =
    JSONObject()
        .put("path", dir)
        .put("can_change_path", false)
        .put("root", "/work")
        .put("locked_root", "/work")
        .put("entries", JSONArray().apply { entries.forEach { put(it) } })
        .toString()

internal fun sampleReceipt(
    body: String,
    output: String = "/work/report-export/report.md",
): String =
    JSONObject()
        .put("ok", true)
        .put("out_dir", "/work/report-export")
        .put("snapshot_sha256", phoneTextDigest(body))
        .put("requested", JSONArray().put("md"))
        .put("formats", JSONObject().put("md", JSONObject().put("available", true)))
        .put("outputs", JSONObject().put("md", JSONObject().put("path", output).put("verified", true).put("images", 0)))
        .toString()

internal const val SAMPLE_FORMATS =
    """{"formats":{"md":{"available":true},"pdf":{"available":false,"reason":"libreoffice_missing"}}}"""

internal class WorkspaceFixture : Closeable {
    val server = MockWebServer()
    private val responses = ConcurrentLinkedQueue<MockResponse>()

    init {
        server.dispatcher =
            object : Dispatcher() {
                override fun dispatch(request: RecordedRequest) = responses.poll() ?: MockResponse().setResponseCode(422)
            }
        server.start()
    }

    private val http =
        OkHttpClient
            .Builder()
            .addInterceptor { chain ->
                verifyNativeWriteGuard(chain.request())
                chain.proceed(chain.request())
            }.build()

    val owner = TaskOwner(server.url("/").toString().trimEnd('/'), "fixture", 1, 1L, "rose", 2L, 1L to 1L)
    val source = owner.artifactScope("s1")
    val discoveryPrefs = ChatReadingPositionStoreTest.InMemoryReadingPrefs()
    val tracker = ArtifactDiscoveryTracker(discoveryPrefs, owner.account)

    @Volatile var access = true

    @Volatile var network = 1L
    var drafts = mutableListOf<String>()
    var exitCount = 0
    val client = WorkspaceFileClient(server.url("/"), http, "合成", stillAllowed = { access })
    private val records = mutableMapOf<String, String?>()
    private val ledger =
        ReportLedger(records::get) { key, value ->
            records[key] = value
            true
        }
    var message: ExpandedMessageResult = ExpandedMessageResult.NotFound

    private suspend fun original(
        profile: String,
        session: String,
        row: Long,
        guard: () -> Unit,
    ): ExpandedMessageResult {
        guard()
        check(profile == owner.profile && session == source.sessionId && row > 0)
        return message
    }

    val files = WorkspaceFileOperations(client, owner, "合成", ledger, expand = ::original)
    private val versions = mutableMapOf<String, String>()
    val delivery =
        ServerDeliveryClient(
            server.url("/"),
            http,
            ::original,
            { _, _ -> { access } },
            DeliveryVersions(versions::get) { key, value ->
                versions[key] = value
                true
            },
        )

    fun reportClient(cache: File) = ReportExports(delivery, ledger, cache)

    fun queueDelivery(content: String) {
        enqueue(sampleManaged("/work"), sampleStat(content))
        add(
            MockResponse()
                .setHeader("Content-Disposition", "attachment; filename=report.md")
                .setHeader("Content-Type", "text/markdown")
                .setBody(content),
        )
        enqueue(sampleStat(content))
    }

    suspend fun readDelivery(
        item: SafeLibraryArtifact,
        content: String,
    ): ByteArray {
        queueDelivery(content)
        return delivery.download(item) { access }
    }

    fun fromLibrary(
        item: SafeLibraryArtifact,
        grant: DeliveryPermission,
    ) = WorkspaceFileOperations(
        client,
        owner,
        "合成",
        ledger,
        LibraryEditProof(item, delivery, grant),
        expand = ::original,
    )

    fun controller(scope: CoroutineScope): WorkspaceFileController =
        WorkspaceFileController(
            scope,
            owner,
            "Rose",
            "合成",
            source,
            tracker,
            files,
            { access },
            { network },
            { false },
            insertDraft = { drafts.add(it) },
            leave = { exitCount++ },
        )

    fun enqueue(vararg bodies: String) {
        bodies.forEach { responses.add(MockResponse().setHeader("Content-Type", "application/json").setBody(it)) }
    }

    fun add(response: MockResponse) {
        responses.add(response)
    }

    fun requests(): List<RecordedRequest> =
        List(server.requestCount) {
            requireNotNull(server.takeRequest(2, TimeUnit.SECONDS))
        }

    fun botDocument(
        body: String = "old",
        partial: Boolean = false,
    ) {
        enqueue(sampleStat(body), sampleText(body, partial = partial), sampleStat(body))
    }

    fun save(
        previous: String,
        fresh: String,
    ) {
        enqueue(
            sampleStat(previous),
            sampleText(previous),
            sampleStat(previous),
            JSONObject()
                .put("ok", true)
                .put("path", SAMPLE_FILE)
                .put("byteSize", fresh.encodeToByteArray().size)
                .toString(),
            sampleStat(fresh, "2"),
            sampleText(fresh),
            sampleStat(fresh, "2"),
        )
    }

    fun preflight(
        text: String,
        stamp: String = "2",
    ) = enqueue(sampleStat(text, stamp), SAMPLE_FORMATS)

    fun export(
        text: String,
        result: String,
        stamp: String = "2",
    ) {
        preflight(text, stamp)
        enqueue(sampleStat(text, stamp), sampleText(text), sampleStat(text, stamp), result)
    }

    override fun close() {
        http.dispatcher.executorService.shutdown()
        http.connectionPool.evictAll()
        server.shutdown()
    }
}

internal suspend fun WorkspaceFileController.awaitIdle() {
    withTimeout(8_000) { while (busy) delay(5L) }
}
