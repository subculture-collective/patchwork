package org.example.patchwork.shell

import android.content.pm.PackageManager
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.Paint
import android.graphics.pdf.PdfDocument
import android.media.ExifInterface
import android.net.Uri
import android.os.LocaleList
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.test.platform.app.InstrumentationRegistry
import java.io.ByteArrayOutputStream
import java.io.File
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okio.Buffer
import org.example.patchwork.shell.attachments.*
import org.example.patchwork.shell.member.MemberApi
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test

/** Private files on a member's own post, from the responses the server's tests check. */
class AttachmentsJourneyTest {
    @get:Rule val compose = createComposeRule()

    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private val server = MockWebServer()
    private val picked = File(context.cacheDir, "fictional-flyer.png")

    @After fun stop() {
        picked.delete()
        server.shutdown()
    }

    private fun fixture(name: String) = JSONObject(instrumentation.context.assets.open("$name.json").bufferedReader().use { it.readText() })
    private val uri = fixture("authoring-post").getString("uri")
    private val ready = fixture("attachment-access").getJSONObject("attachment").getString("id")

    private fun pdf(): ByteArray {
        val document = PdfDocument()
        for (color in listOf(Color.RED, Color.BLUE)) {
            val page = document.startPage(PdfDocument.PageInfo.Builder(200, 300, 1).create())
            page.canvas.drawRect(0f, 0f, 200f, 300f, Paint().apply { this.color = color })
            document.finishPage(page)
        }
        return ByteArrayOutputStream().also { document.writeTo(it); document.close() }.toByteArray()
    }
    private fun png() = ByteArrayOutputStream().also {
        Bitmap.createBitmap(40, 20, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.GREEN) }.compress(Bitmap.CompressFormat.PNG, 100, it)
    }.toByteArray()

    /** Everything the app could have written, except the picked file and AndroidX's own startup marker. */
    private fun files() = listOfNotNull(context.filesDir, context.noBackupFilesDir, context.cacheDir, context.externalCacheDir,
        context.getExternalFilesDir(null)).flatMap { it.walk().filter { file -> file.isFile && file != picked && !file.name.startsWith("profile") }.toList() }.toSet()

    private fun tag(name: String) = compose.onNodeWithTag("attachments.$name")
    private fun press(name: String) = tag(name).performScrollTo().performClick()
    private fun await(name: String) = compose.waitUntil(10_000) {
        compose.onAllNodesWithTag("attachments.$name").fetchSemanticsNodes().isNotEmpty()
    }

    private val nothing = object : AttachmentsActions {
        override fun reload() = Unit
        override fun upload() = Unit
        override fun dropUpload() = Unit
        override fun open(file: Attachment) = Unit
        override fun page(index: Int) = Unit
        override fun closeFile() = Unit
        override fun delete(file: Attachment) = Unit
    }

    @Test fun chooseUploadOpenAndDeleteAPrivateFile() {
        val listed = JSONArray()
        val bytes = pdf()
        var received: ByteArray? = null
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.requestUrl!!.encodedPath.removePrefix("/api/attachments")
                fun json(body: JSONObject, status: Int = 200) = MockResponse().setResponseCode(status).setBody(body.toString())
                return when {
                    request.method == "GET" && path == "" -> json(JSONObject().put("attachments", listed))
                    path == "/uploads" -> json(fixture("attachment-authorized"), 201)
                    request.method == "PUT" -> {
                        received = request.body.readByteArray()
                        listed.put(fixture("attachment-access").getJSONObject("attachment"))
                        json(fixture("attachment-uploaded"))
                    }
                    path == "/access" -> json(fixture("attachment-access"))
                    path.startsWith("/content/") -> MockResponse().setBody(Buffer().write(bytes))
                    request.method == "DELETE" -> { listed.remove(0); json(fixture("attachment-deleted"), 202) }
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }
        val address = "http://127.0.0.1:${server.port}/api"
        val model = AttachmentsViewModel(AttachmentsApi(MemberApi(address, { "s".repeat(43) }, {})), uri, { openFile(context, it) })
        picked.writeBytes(png())
        val before = files()
        compose.setContent {
            MaterialTheme {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    AttachmentsPanel(model.state, model, true, pickImage = {
                        model.choosing()
                        model.chosen { readPicked(context.contentResolver, Uri.fromFile(picked)) }
                    }, pickPdf = {})
                }
            }
        }
        tag("pickImage").assertDoesNotExist()
        compose.runOnIdle { model.reload() }
        await("empty")
        press("pickImage")
        await("notSent")
        assertNull(received)
        press("send")
        await("open.$ready")
        assertArrayEquals(picked.readBytes(), received)
        tag("upload").assertDoesNotExist()

        press("open.$ready")
        await("image")
        tag("image").performScrollTo().assertIsDisplayed()
        tag("previous").assertDoesNotExist()
        press("next")
        await("previous")
        tag("next").assertDoesNotExist()
        press("larger")
        press("smaller")
        assertEquals("a private file was written to the phone", before, files())
        press("close")
        await("open.$ready")

        press("delete.$ready")
        tag("delete.cancel").performClick()
        tag("open.$ready").assertExists()
        press("delete.$ready")
        tag("delete.confirm").performClick()
        await("empty")
        tag("notice").assertTextEquals(context.getString(R.string.attachments_deleted))
        assertEquals(before, files())
    }

    @Test fun pdfsAndImagesAreDrawnFromMemory() {
        openFile(context, pdf()).use { file ->
            assertEquals(2, file.pages)
            val second = file.page(1).asAndroidBitmap()
            assertEquals(Color.BLUE, second.getPixel(second.width / 2, second.height / 2))
        }
        openFile(context, png()).use { file ->
            val image = file.page(0)
            assertEquals(40 to 20, image.width to image.height)
        }
        for (broken in listOf("%PDF-1.7 fictional", "fictional")) {
            assertThrows(Exception::class.java) { openFile(context, broken.toByteArray()).close() }
        }
    }

    @Test fun everyStateLooksDifferentAndOnlyAReadyFileHasAnOpenButton() {
        val files = FileStatus.entries.map { Attachment("${it.ordinal}", "fictional-${it.name}.pdf", 2048, it) }
        var state by mutableStateOf(AttachmentsState(files))
        compose.setContent {
            MaterialTheme { Column(Modifier.verticalScroll(rememberScrollState())) { AttachmentsPanel(state, nothing, true, {}, {}) } }
        }
        for (file in files) {
            tag("status.${file.id}").performScrollTo().assertTextEquals(context.getString(file.status.label))
            if (file.status == FileStatus.READY) tag("open.${file.id}").assertIsEnabled() else tag("open.${file.id}").assertDoesNotExist()
        }
        // Seven of these are on the server already.
        tag("full").assertExists()
        tag("pickImage").assertDoesNotExist()

        val file = PickedFile.inspect("fictional.png") { png().inputStream() }
        fun step(step: UploadStep, problem: Int? = null) {
            compose.runOnIdle { state = AttachmentsState(emptyList(), upload = Upload(file, step, problem), busy = step == UploadStep.SENDING) }
        }
        step(UploadStep.SENDING)
        tag("sending").assertExists()
        for (name in listOf("send", "drop", "pickImage")) tag(name).assertDoesNotExist()
        step(UploadStep.UNCONFIRMED, R.string.member_offline)
        tag("unconfirmed").assertExists()
        tag("send").assertIsEnabled()
        step(UploadStep.REJECTED, R.string.attachments_rejected)
        tag("problem").assertTextEquals(context.getString(R.string.attachments_rejected))
        tag("send").assertDoesNotExist()
        tag("drop").assertExists()

        compose.runOnIdle { state = AttachmentsState(loadFailure = R.string.attachments_unavailable) }
        tag("error").assertExists()
        for (name in listOf("empty", "pickImage", "pickPdf")) tag(name).assertDoesNotExist()
        compose.runOnIdle { state = AttachmentsState(busy = true) }
        tag("loading").assertExists()
        tag("refresh").assertIsNotEnabled()
    }

    @Test fun theAppAsksForNoStorageOrMediaPermission() {
        val asked = context.packageManager.getPackageInfo(context.packageName, PackageManager.GET_PERMISSIONS).requestedPermissions.orEmpty()
        assertEquals(emptyList<String>(), asked.filter { "STORAGE" in it || "MEDIA" in it || "CAMERA" in it })
    }

    @Test fun everyControlIsReachableWithLargeSpanishTextOnANarrowPhone() {
        val configuration = Configuration(context.resources.configuration).apply {
            setLocales(LocaleList.forLanguageTags("es"))
            fontScale = 2f
        }
        val spanish = context.createConfigurationContext(configuration)
        val file = Attachment("1", "horario-ficticio-con-un-nombre-largo.pdf", 2048, FileStatus.READY)
        var state by mutableStateOf(AttachmentsState(listOf(file)))
        compose.setContent {
            CompositionLocalProvider(LocalContext provides spanish, LocalConfiguration provides configuration,
                LocalDensity provides Density(LocalDensity.current.density, 2f)) {
                MaterialTheme {
                    Box(Modifier.width(320.dp).fillMaxHeight()) {
                        Column(Modifier.verticalScroll(rememberScrollState()).padding(24.dp)) { AttachmentsPanel(state, nothing, true, {}, {}) }
                    }
                }
            }
        }
        for (name in listOf("refresh", "status.1", "open.1", "delete.1", "pickImage", "pickPdf")) tag(name).performScrollTo().assertIsDisplayed()
        press("delete.1")
        tag("delete.confirm").assertIsDisplayed()
        tag("delete.cancel").assertIsDisplayed().performClick()
        val picked = PickedFile.inspect("ficticio.png") { png().inputStream() }
        compose.runOnIdle { state = AttachmentsState(emptyList(), upload = Upload(picked, UploadStep.UNCONFIRMED, R.string.member_offline)) }
        for (name in listOf("problem", "unconfirmed", "send", "drop")) tag(name).performScrollTo().assertIsDisplayed()
        val opened = openFile(context, pdf())
        compose.runOnIdle { state = AttachmentsState(shown = ShownFile(file.name, opened, 0, opened.page(0))) }
        for (name in listOf("close", "page", "next", "larger", "image")) tag(name).performScrollTo().assertIsDisplayed()
        opened.close()
    }

    /** A photo with a place in it, read back with the phone's own decoder. */
    @Test fun aPictureIsSentWithoutItsPlaceAndLooksTheSame() {
        val drawn = Bitmap.createBitmap(40, 20, Bitmap.Config.ARGB_8888).apply {
            eraseColor(Color.GREEN)
            for (x in 0 until 20) setPixel(x, x, Color.RED)
        }
        val file = File.createTempFile("fictional", null, context.cacheDir)
        fun sent() = Buffer().also { PickedFile.inspect(null) { file.inputStream() }.Body().writeTo(it) }.readByteArray()
        fun shown(bytes: ByteArray) = BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
        try {
            @Suppress("DEPRECATION")
            for (format in listOf(Bitmap.CompressFormat.PNG, Bitmap.CompressFormat.WEBP, Bitmap.CompressFormat.JPEG)) {
                file.outputStream().use { drawn.compress(format, 90, it) }
                assertTrue("$format", shown(file.readBytes()).sameAs(shown(sent())))
            }
            ExifInterface(file).apply {
                setAttribute(ExifInterface.TAG_ORIENTATION, "6")
                setAttribute(ExifInterface.TAG_GPS_LATITUDE, "41/1,30/1,0/1")
                setAttribute(ExifInterface.TAG_GPS_LATITUDE_REF, "N")
                setAttribute(ExifInterface.TAG_GPS_LONGITUDE, "87/1,30/1,0/1")
                setAttribute(ExifInterface.TAG_GPS_LONGITUDE_REF, "W")
                saveAttributes()
            }
            assertTrue(ExifInterface(file).getLatLong(FloatArray(2)))
            val sent = sent()
            val left = ExifInterface(sent.inputStream())
            assertFalse(left.getLatLong(FloatArray(2)))
            assertEquals(6, left.getAttributeInt(ExifInterface.TAG_ORIENTATION, 0))
            assertTrue(shown(file.readBytes()).sameAs(shown(sent)))
        } finally { file.delete() }
    }
}
