package org.example.patchwork.shell.attachments

import androidx.lifecycle.ViewModelStore
import java.io.File
import java.io.FileNotFoundException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.example.patchwork.shell.R
import org.example.patchwork.shell.member.MemberApi
import org.example.patchwork.shell.posting.contract
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** A photo as evidence: one file, for one photo, for as short as possible. */
class PhotoInboxTest {
    @get:Rule val temporary = TemporaryFolder()
    private val folder by lazy { File(temporary.root, "camera") }
    private val inbox by lazy { PhotoInbox(folder) }
    private val jpeg = "\u00ff\u00d8\u00ff\u00da\u0000\u0002fictional\u00ff\u00d9".toByteArray(Charsets.ISO_8859_1)
    private val server = MockWebServer()
    private val model by lazy {
        AttachmentsViewModel(AttachmentsApi(MemberApi("http://127.0.0.1:${server.port}/api", { "s".repeat(43) }, {})), null,
            { error("unused") }, CoroutineScope(Dispatchers.Unconfined), Dispatchers.Unconfined, VERIFICATION_EVIDENCE, null, inbox)
    }

    @After fun stop() = server.shutdown()

    private fun write(name: String?, bytes: ByteArray = jpeg) = inbox.file(name) { it.writeBytes(bytes) }
    private fun shoot(bytes: ByteArray = jpeg) = write(model.photographing(), bytes)
    private fun assertNothingLeft() = assertFalse("a photo was left on the phone", folder.exists())

    @Test fun onlyTheExpectedPhotoHasAPlaceAndOnlyOnce() {
        for (name in listOf(null, "photo.jpg", "../photo.jpg")) assertThrows(FileNotFoundException::class.java) { write(name) }
        val first = inbox.open()
        write(first)
        val second = inbox.open()
        assertEquals(emptyList<String>(), folder.list()!!.toList())
        assertThrows(FileNotFoundException::class.java) { write(first) }
        write(second)
        assertEquals("image/jpeg", inbox.take().type)
        assertNothingLeft()
        // A camera app that is still writing after the answer finds nothing to write to.
        assertThrows(FileNotFoundException::class.java) { write(second) }
        assertNothingLeft()
    }

    @Test fun aPhotoMovesToMemoryAndIsSentFromThere() {
        shoot()
        model.photographed(true)
        assertNothingLeft()
        val file = model.state.upload!!.file
        assertTrue(file.name, Regex("photo-\\d{4}-\\d\\d-\\d\\d-\\d{6}\\.jpg").matches(file.name))
        assertEquals(0, server.requestCount)
        fun answer(body: JSONObject) = server.enqueue(MockResponse().setBody(body.toString()))
        answer(contract("attachment-authorized"))
        answer(contract("attachment-uploaded"))
        answer(contract("attachment-list"))
        model.upload()
        val permission = JSONObject(server.takeRequest().body.readUtf8())
        assertEquals("verification-evidence", permission.getString("purpose"))
        assertTrue(permission.isNull("subjectRef"))
        assertArrayEquals(jpeg, server.takeRequest().body.readByteArray())
        assertNull(model.state.upload)
        // The posts' files in the same answer stay out of this list, and only the account's own limit counts.
        assertEquals(listOf("fictional-evidence.pdf"), model.state.list!!.map { it.name })
        assertFalse(model.state.full)
        assertNothingLeft()
    }

    @Test fun nothingStaysWhenThereIsNoPhotoToUse() {
        shoot()
        model.photographed(false)
        assertNothingLeft()
        assertNull(model.state.upload)
        for ((bytes, reason) in listOf(ByteArray(0) to R.string.attachments_empty_file, "text".toByteArray() to R.string.attachments_wrong_type,
            jpeg + ByteArray(MAX_FILE_BYTES.toInt()) to R.string.attachments_too_large)) {
            shoot(bytes)
            model.photographed(true)
            assertEquals(reason, model.state.notice)
            assertNull(model.state.upload)
            assertNothingLeft()
        }
        // The camera said yes and wrote nothing.
        model.photographing()
        model.photographed(true)
        assertEquals(R.string.attachments_unreadable, model.state.notice)
        assertNothingLeft()
        model.photographing()
        model.cannotChoose(R.string.attachments_no_camera)
        assertEquals(R.string.attachments_no_camera, model.state.notice)
        assertNothingLeft()
    }

    @Test fun aPhotoNobodyHereAskedForIsDeletedUnread() {
        // Android can bring the answer after a restart, when someone else may be signed in.
        write(inbox.open())
        model.photographed(true)
        assertEquals(AttachmentsState(limit = null), model.state)
        assertNothingLeft()
    }

    @Test fun signingOutWhileTheCameraIsOpenLeavesNoPlaceForThePhoto() {
        val store = ViewModelStore().apply { put("files", model) }
        val name = model.photographing()
        write(name)
        store.clear()
        assertNothingLeft()
        assertThrows(FileNotFoundException::class.java) { write(name) }
        assertEquals(AttachmentsState(limit = null), model.state)
    }

    @Test fun aNewStartDeletesWhatACrashLeft() {
        write(inbox.open())
        assertTrue(folder.exists())
        // What the provider does when the app's process starts.
        PhotoInbox(folder).clear()
        assertNothingLeft()
    }
}
