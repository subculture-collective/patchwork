package org.example.patchwork.shell.attachments

import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.ImageBitmapConfig
import androidx.compose.ui.graphics.colorspace.ColorSpaces
import androidx.lifecycle.ViewModelStore
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okhttp3.mockwebserver.SocketPolicy
import okio.Buffer
import org.example.patchwork.shell.R
import org.example.patchwork.shell.member.MemberApi
import org.example.patchwork.shell.member.MemberFailure
import org.example.patchwork.shell.posting.contract
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Test

private class FakeFile(override val pages: Int = 2) : OpenFile {
    var closed = false
    override fun page(index: Int): ImageBitmap { check(!closed); return Blank }
    override fun close() { closed = true }
}

private object Blank : ImageBitmap {
    override val width = 1
    override val height = 1
    override val colorSpace = ColorSpaces.Srgb
    override val hasAlpha = false
    override val config = ImageBitmapConfig.Argb8888
    override fun readPixels(buffer: IntArray, startX: Int, startY: Int, width: Int, height: Int, bufferOffset: Int, stride: Int) = Unit
    override fun prepareToDraw() = Unit
}

class AttachmentsTest {
    private val server = MockWebServer()
    private val session = "s".repeat(43)
    private var token: String? = session
    private val api = AttachmentsApi(MemberApi("http://127.0.0.1:${server.port}/api", { token }, {}))
    private val uri = contract("authoring-post").getString("uri")
    private var file = FakeFile()
    private var received: ByteArray? = null
    // Unconfined runs every step, requests included, before the action returns.
    private val model = model { received = it; FakeFile().also { opened -> file = opened } }
    private fun model(view: (ByteArray) -> OpenFile) =
        AttachmentsViewModel(api, uri, view, CoroutineScope(Dispatchers.Unconfined), Dispatchers.Unconfined)

    private val authorized = contract("attachment-authorized")
    private val grantId = authorized.getJSONObject("attachment").getString("id")
    private val ready = contract("attachment-access").getJSONObject("attachment").getString("id")
    private val png = ("\u0089PNG\r\n\u001a\n" + "\u0000\u0000\u0000\u0009IDATfictionalCRC.\u0000\u0000\u0000\u0000IENDCRC.")
        .toByteArray(Charsets.ISO_8859_1)
    private val pdf = "%PDF-fictional".toByteArray()

    @After fun stop() = server.shutdown()

    private fun answer(body: JSONObject, status: Int = 200) = server.enqueue(MockResponse().setResponseCode(status).setBody(body.toString()))
    private fun refuse(name: String) = contract("attachment-refusals").getJSONObject(name).let {
        answer(JSONObject().put("error", JSONObject().put("code", it.getString("code")).put("message", "private canary")), it.getInt("status"))
    }
    private fun drop() = server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AFTER_REQUEST))
    /** The list, with the file being uploaded in it when [status] is given. */
    private fun answerList(status: String? = null) = answer(contract("attachment-list").apply {
        if (status != null) getJSONArray("attachments").put(contract("attachment-uploaded").getJSONObject("attachment").put("status", status))
    })
    private fun requests(): List<RecordedRequest> = generateSequence { server.takeRequest(50, TimeUnit.MILLISECONDS) }.toList()
    private fun List<RecordedRequest>.lines() = map { "${it.method} ${it.requestUrl!!.encodedPath.removePrefix("/api/attachments")}" }
    private fun choose(bytes: ByteArray = png, name: String? = "fictional-flyer.png", open: () -> InputStream = { bytes.inputStream() }) {
        model.choosing()
        model.chosen { PickedFile.inspect(name, open) }
    }
    private fun failure(call: () -> Unit) = assertThrows(MemberFailure::class.java) { call() }
    private val statusesOfPost get() = model.state.list!!.map { it.status }

    @Test fun theLimitsAreTheServersOwn() {
        val schema = File(System.getProperty("patchwork.services")!!).resolveSibling("schemas.ts").readText()
        assertTrue(schema.contains("ATTACHMENT_MAX_SIZE_BYTES = 10 * 1024 * 1024;"))
        assertEquals(10 * 1024 * 1024L, MAX_FILE_BYTES)
        assertTrue(schema.contains("ATTACHMENT_MAX_PER_POST = $MAX_FILES_PER_POST;"))
        val types = Regex("ATTACHMENT_ALLOWED_MIME_TYPES = \\[(.*?)]", RegexOption.DOT_MATCHES_ALL).find(schema)!!.groupValues[1]
        val starts = listOf("\u00ff\u00d8\u00ff\u00e0", "\u0089PNG\r\n\u001a\n", "GIF89a", "RIFF0000WEBP", "%PDF-1.7")
        assertEquals(Regex("'([^']+)'").findAll(types).map { it.groupValues[1] }.toSet(),
            starts.map { contentType(it.toByteArray(Charsets.ISO_8859_1)) }.toSet())
    }

    @Test fun aFileIsJudgedByItsContentAndSizeBeforeAnythingIsSent() {
        for ((bytes, reason) in listOf(
            "MZ fictional program".toByteArray() to R.string.attachments_wrong_type,
            "\u0000\u0000\u0000\u0018ftypheic".toByteArray(Charsets.ISO_8859_1) to R.string.attachments_wrong_type,
            ByteArray(0) to R.string.attachments_empty_file,
            png + ByteArray(MAX_FILE_BYTES.toInt()) to R.string.attachments_too_large,
            // A picture whose notes cannot be found is not sent with them.
            png.copyOf(20) to R.string.attachments_unreadable)) {
            choose(bytes, "photo.png")
            assertEquals(reason, model.state.notice)
            assertNull(model.state.upload)
        }
        choose { throw SecurityException("content://private canary") }
        assertEquals(R.string.attachments_unreadable, model.state.notice)
        assertEquals(0, server.requestCount)
        // The ending is wrong, the content is fine.
        choose(name = "notes\u0000\n.exe")
        val picked = model.state.upload!!.file
        assertEquals(listOf("notes.exe", "image/png", png.size.toLong()), listOf(picked.name, picked.type, picked.size))
        assertEquals(MAX_FILE_BYTES, PickedFile.inspect(null) { (pdf + ByteArray(MAX_FILE_BYTES.toInt() - pdf.size)).inputStream() }.size)
    }

    @Test fun aPickNobodyHereAskedForIsDropped() {
        model.chosen { throw AssertionError("must not be read") }
        assertEquals(AttachmentsState(), model.state)
        model.choosing()
        model.chosen(null)
        assertEquals(AttachmentsState(), model.state)
    }

    @Test fun everyServerStateIsDistinctAndOnlyReadyFilesOpen() {
        answerList()
        model.reload()
        assertEquals(listOf(FileStatus.NOT_UPLOADED, FileStatus.EXPIRED, FileStatus.WAITING, FileStatus.SCANNING, FileStatus.RETRY,
            FileStatus.READY, FileStatus.QUARANTINED), statusesOfPost)
        assertEquals(FileStatus.entries.size, FileStatus.entries.map { it.label }.toSet().size)
        assertTrue(model.state.full)
        model.state.list!!.filter { it.status != FileStatus.READY }.forEach(model::open)
        assertEquals(1, server.requestCount)
        answer(contract("attachment-list").apply { getJSONArray("attachments").getJSONObject(5).put("status", "future") })
        model.reload()
        assertEquals(FileStatus.UNKNOWN, statusesOfPost[5])
        drop()
        model.reload()
        assertNull(model.state.list)
        assertEquals(R.string.member_offline, model.state.loadFailure)
        answer(JSONObject().put("error", JSONObject().put("code", "ATTACHMENT_SERVICE_UNAVAILABLE")), 503)
        model.reload()
        assertEquals(R.string.attachments_unavailable, model.state.loadFailure)
    }

    @Test fun anUploadIsAuthorizedForThePostAndStreamed() {
        choose()
        assertEquals(0, server.requestCount)
        answer(authorized, 201)
        answer(contract("attachment-uploaded"))
        answerList("uploaded")
        model.upload()
        val (permission, content, list) = requests()
        val body = JSONObject(permission.body.readUtf8())
        assertEquals(setOf("filename", "declaredMime", "byteSize", "purpose", "subjectRef"), body.keys().asSequence().toSet())
        assertEquals(listOf("image/png", png.size, "aid-post", uri),
            listOf("declaredMime", "byteSize", "purpose", "subjectRef").map(body::get))
        assertEquals("PUT /api/attachments/uploads/$grantId HTTP/1.1", content.requestLine)
        val uploadToken = authorized.getJSONObject("upload").getString("token")
        assertEquals(uploadToken, content.getHeader("x-patchwork-upload-token"))
        assertEquals("image/png", content.getHeader("Content-Type"))
        assertEquals("${png.size}", content.getHeader("Content-Length"))
        assertArrayEquals(png, content.body.readByteArray())
        assertEquals("/api/attachments", list.path)
        assertNull(model.state.upload)
        assertEquals(R.string.attachments_uploaded, model.state.notice)
        assertEquals(FileStatus.WAITING, statusesOfPost.last())
    }

    @Test fun aLostAnswerIsSettledByAskingTheServer() {
        choose()
        answer(authorized, 201)
        drop()
        answerList("scanning")
        answerList("scanning")
        model.upload()
        assertEquals(listOf("POST /uploads", "PUT /uploads/$grantId", "GET ", "GET "), requests().lines())
        assertNull(model.state.upload)
        assertEquals(R.string.attachments_uploaded, model.state.notice)
    }

    @Test fun anUnconfirmedUploadNeverLooksDoneAndIsNotAddedTwice() {
        choose()
        answer(authorized, 201)
        drop()
        drop()
        model.upload()
        assertEquals(UploadStep.UNCONFIRMED, model.state.upload?.step)
        assertNull(model.state.notice)
        requests()
        // It had not arrived: the same permission is used again, so at most one of the two counts.
        answerList("authorized")
        answer(JSONObject(), 502)
        answerList("authorized")
        model.upload()
        assertEquals(listOf("GET ", "PUT /uploads/$grantId", "GET "), requests().lines())
        assertEquals(UploadStep.UNCONFIRMED, model.state.upload?.step)
        // The first try got there after all.
        answerList("authorized")
        refuse("expired")
        answerList("uploaded")
        answerList("uploaded")
        model.upload()
        assertFalse(requests().lines().contains("POST /uploads"))
        assertNull(model.state.upload)
        assertEquals(R.string.attachments_uploaded, model.state.notice)
    }

    @Test fun anExpiredPermissionIsAskedForAgain() {
        choose()
        answer(authorized, 201)
        refuse("expired")
        answerList("authorized")
        model.upload()
        assertEquals(UploadStep.CHOSEN, model.state.upload?.step)
        assertEquals(R.string.attachments_upload_expired, model.state.upload?.problem)
        requests()
        answer(authorized, 201)
        answer(contract("attachment-uploaded"))
        answerList("uploaded")
        model.upload()
        assertEquals("POST /uploads", requests().lines().first())
        assertNull(model.state.upload)
    }

    @Test fun theServersRefusalHasTheLastWord() {
        for ((name, step, text) in listOf(
            Triple("quota", UploadStep.CHOSEN, R.string.attachments_quota),
            Triple("postClosed", UploadStep.CHOSEN, R.string.attachments_post_closed),
            Triple("invalid", UploadStep.REJECTED, R.string.attachments_rejected))) {
            choose()
            refuse(name)
            model.upload()
            assertEquals(step to text, model.state.upload?.run { this.step to problem })
            model.dropUpload()
            assertNull(model.state.upload)
        }
        for (name in listOf("content", "size")) {
            choose()
            answer(authorized, 201)
            refuse(name)
            model.upload()
            assertEquals(UploadStep.REJECTED to R.string.attachments_rejected, model.state.upload?.run { step to problem })
            requests()
            model.upload()
            assertEquals(0, requests().size)
            model.dropUpload()
        }
    }

    @Test fun aFileThatChangedOrWentAwayIsNotSent() {
        for (later in listOf<() -> InputStream>({ (pdf + 1).inputStream() }, { pdf.copyOf(9).inputStream() }, { throw IOException("private canary") })) {
            var reads = 0
            choose(name = "fictional.pdf") { if (reads++ == 0) pdf.inputStream() else later() }
            answer(authorized, 201)
            server.enqueue(MockResponse())
            model.upload()
            assertEquals(R.string.attachments_unreadable, model.state.notice)
            assertNull(model.state.upload)
            // Whatever is left of the cut-off request must not meet the next answer.
            requests()
            server.dispatcher = okhttp3.mockwebserver.QueueDispatcher()
        }
    }

    @Test fun openingAsksForAccessEveryTimeAndOnlyTalksToTheAppsServer() {
        answerList()
        model.reload()
        requests()
        val target = model.state.list!!.first { it.id == ready }
        repeat(2) {
            answer(contract("attachment-access"))
            server.enqueue(MockResponse().setBody(Buffer().write(png)))
            model.open(target)
            // The fixture's address names another host. The session must not go there.
            val (access, content) = requests()
            assertEquals("POST /api/attachments/access HTTP/1.1", access.requestLine)
            assertEquals("/api/attachments/content/$ready", content.requestUrl!!.encodedPath)
            assertEquals(setOf("expires", "signature"), content.requestUrl!!.queryParameterNames)
            assertEquals("Bearer $session", content.getHeader("Authorization"))
            assertArrayEquals(png, received)
            assertEquals(target.name, model.state.shown?.name)
        }
        model.page(1)
        assertEquals(1, model.state.shown?.page)
        model.page(2)
        assertEquals(1, model.state.shown?.page)
        model.closeFile()
        assertNull(model.state.shown)
        assertTrue(file.closed)
    }

    @Test fun aFileThatIsNoLongerCleanOrAccessibleDoesNotOpen() {
        answerList()
        model.reload()
        val target = model.state.list!!.first { it.id == ready }
        refuse("notClean")
        answerList()
        model.open(target)
        assertEquals(R.string.attachments_not_ready, model.state.notice)
        answer(contract("attachment-access"))
        refuse("accessExpired")
        answerList()
        model.open(target)
        assertEquals(R.string.attachments_access_expired, model.state.notice)
        for (change in listOf<JSONObject.() -> Unit>(
            { getJSONObject("attachment").put("status", "quarantined") },
            { getJSONObject("access").put("url", "https://patchwork.example/api/attachments/content/other?expires=1&signature=a") },
            { getJSONObject("access").put("url", "private canary") })) {
            answer(contract("attachment-access").apply(change))
            val invalid = failure { api.read(ready) }
            assertEquals("INVALID_RESPONSE", invalid.code)
            assertFalse("$invalid ${invalid.cause}".contains("canary"))
        }
        assertNull(model.state.shown)
        assertNull(received)
    }

    /** Someone else's file, opened by a reviewer: a new link each time, and never this person's own list. */
    @Test fun aReviewerOpensAFileWithoutAList() {
        val files = AttachmentsViewModel(api, null, { FakeFile().also { opened -> file = opened } }, CoroutineScope(Dispatchers.Unconfined),
            Dispatchers.Unconfined, VERIFICATION_EVIDENCE, listed = false)
        val evidence = Attachment(ready, "Fictional letter", 0, FileStatus.READY)
        repeat(2) {
            answer(contract("attachment-access"))
            server.enqueue(MockResponse().setBody("fictional"))
            files.open(evidence)
            assertEquals("Fictional letter", files.state.shown!!.name)
            files.closeFile()
            assertTrue(file.closed && files.state.shown == null)
        }
        refuse("notClean")
        files.open(evidence)
        assertEquals(R.string.attachments_not_ready, files.state.notice)
        assertEquals(List(2) { listOf("POST /access", "GET /content/$ready") }.flatten() + "POST /access", requests().lines())
    }

    @Test fun aFileThePhoneCannotShowIsClosed() {
        val broken = object : OpenFile {
            var closed = false
            override val pages = 1
            override fun page(index: Int): ImageBitmap = throw IOException("private canary")
            override fun close() { closed = true }
        }
        val model = model { broken }
        answer(contract("attachment-access"))
        server.enqueue(MockResponse().setBody("not a file"))
        model.open(Attachment(ready, "fictional.pdf", 1, FileStatus.READY))
        assertEquals(R.string.attachments_cannot_show, model.state.notice)
        assertNull(model.state.shown)
        assertTrue(broken.closed)
    }

    @Test fun aDeletionIsShownOnlyOnceTheServerConfirmsIt() {
        val target = Attachment(ready, "fictional.pdf", 1, FileStatus.READY)
        fun without() = contract("attachment-list").apply { getJSONArray("attachments").remove(5) }
        answer(contract("attachment-deleted"), 202)
        answer(without())
        model.delete(target)
        assertEquals(R.string.attachments_deleted, model.state.notice)
        assertEquals(listOf("DELETE /$ready", "GET "), requests().lines())
        // The answer was lost, and the list settles it either way.
        drop()
        answerList()
        model.delete(target)
        assertEquals(R.string.attachments_delete_failed, model.state.notice)
        drop()
        answer(without())
        model.delete(target)
        assertEquals(R.string.attachments_deleted, model.state.notice)
        drop()
        drop()
        model.delete(target)
        assertEquals(R.string.attachments_delete_unconfirmed, model.state.notice)
        refuse("gone")
        answer(without())
        model.delete(target)
        assertEquals(R.string.attachments_deleted, model.state.notice)
        refuse("notTheOwner")
        answerList()
        model.delete(target)
        assertEquals(R.string.attachments_forbidden, model.state.notice)
    }

    @Test fun signingOutStopsARunningUploadAndForgetsEverything() {
        val store = ViewModelStore()
        val started = CountDownLatch(1)
        val stopped = CountDownLatch(1)
        val model = AttachmentsViewModel(api, uri, { file }, CoroutineScope(Dispatchers.Unconfined), Dispatchers.IO)
        store.put("files", model)
        var opened = 0
        model.choosing()
        model.chosen {
            PickedFile.inspect("fictional.pdf") {
                if (opened++ == 0) pdf.inputStream() else object : InputStream() {
                    override fun read() = error("unused")
                    override fun read(buffer: ByteArray): Int {
                        started.countDown()
                        try { Thread.sleep(30_000) } catch (interrupted: InterruptedException) { stopped.countDown(); throw interrupted }
                        return -1
                    }
                }
            }
        }
        val limit = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
        while (model.state.upload == null && System.nanoTime() < limit) Thread.sleep(10)
        answer(authorized, 201)
        model.upload()
        assertTrue(started.await(10, TimeUnit.SECONDS))
        store.clear()
        assertTrue(stopped.await(10, TimeUnit.SECONDS))
        assertEquals(AttachmentsState(), model.state)
    }

    @Test fun signingOutClosesAnOpenFile() {
        val store = ViewModelStore().apply { put("files", model) }
        answer(contract("attachment-access"))
        server.enqueue(MockResponse().setBody(Buffer().write(png)))
        model.open(Attachment(ready, "fictional.pdf", 1, FileStatus.READY))
        assertNotNull(model.state.shown)
        store.clear()
        assertTrue(file.closed)
        assertEquals(AttachmentsState(), model.state)
        token = null
        assertEquals("SESSION_EXPIRED", failure { api.read(ready) }.code)
    }

    @Test fun nothingPrivateIsInTextThatCouldReachALog() {
        choose(name = "canary.png")
        answer(authorized, 201)
        val grant = api.authorize(model.state.upload!!.file, AID_POST, uri)
        answerList()
        model.reload()
        val text = "${model.state} ${model.state.list} ${model.state.upload!!.file} $grant"
        for (secret in listOf("canary", "fictional", grant.token, ready, uri)) assertFalse(secret, text.contains(secret))
    }
}
