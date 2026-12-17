package org.example.patchwork.shell

import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.File

class MemberDecoderTest {
    private fun read(endpoint: MemberEndpoint, name: String, code: Int = 200,
                     edit: (JSONObject.() -> Unit)? = null): MemberRead {
        val raw = File(System.getProperty("patchwork.contracts"), "$name.json").readText()
        val body = if (edit == null) raw else JSONObject(raw).apply(edit).toString()
        return decodeMember(endpoint, Response.Builder()
            .request(Request.Builder().url("https://example.invalid/").build())
            .protocol(Protocol.HTTP_1_1).message("").code(code).body(body.toResponseBody()).build())
    }

    @Test fun publicationStatesAndDeletion() {
        for (state in listOf("projected", "sync_pending", "indexing", "failed", "conflict")) {
            val name = "publication-" + state.replace('_', '-')
            val page = read(MemberEndpoint.PUBLICATIONS, name) as MemberRead.Publications
            val item = page.requests.single()
            assertEquals(state, item.state)
            assertEquals(if (state == "projected") "projected" else "pending", item.publication)
            assertFalse(page.hasNextPage)
        }
        assertTrue((read(MemberEndpoint.PUBLICATIONS, "publication-deleted") as MemberRead.Publications).requests.isEmpty())
    }

    @Test fun activeAndCompletedConnections() {
        val active = (read(MemberEndpoint.CONNECTIONS, "connection-mine") as MemberRead.Connections).connections.single()
        assertEquals("active", active.status)
        assertNull(active.completedAt)
        val closed = (read(MemberEndpoint.CONNECTIONS, "connection-closed") as MemberRead.Connections).connections.single()
        assertEquals("completed", closed.status)
        assertNotNull(closed.completedAt)
    }

    @Test fun nullableMessageFields() {
        val page = read(MemberEndpoint.MESSAGES, "connection-messages") as MemberRead.Messages
        assertEquals(2L, page.nextCursor)
        assertNull(page.messages.single().deliveryState)
        assertNull(page.messages.single().redactedAt)
    }

    @Test fun deniedReads() {
        assertSame(MemberRead.AuthenticationRequired, read(MemberEndpoint.CONNECTIONS, "error-auth", 401))
        assertSame(MemberRead.Inaccessible, read(MemberEndpoint.MESSAGES, "connection-inaccessible", 409))
    }

    @Test fun unfamiliarStatesAndLegacyPostType() {
        val page = read(MemberEndpoint.PUBLICATIONS, "publication-projected") {
            getJSONArray("requests").getJSONObject(0).put("publicationState", "future").put("publication", "future")
        } as MemberRead.Publications
        assertEquals("unknown", page.requests.single().state)
        assertEquals("unknown", page.requests.single().publication)
        val mine = read(MemberEndpoint.CONNECTIONS, "connection-mine") {
            getJSONArray("connections").getJSONObject(0).put("status", "future").remove("postType")
        } as MemberRead.Connections
        assertEquals("unknown", mine.connections.single().status)
        assertEquals("request", mine.connections.single().postType)
    }

    @Test fun missingRequiredFieldsReturnOnlyInvalid() {
        assertSame(MemberRead.Invalid, read(MemberEndpoint.MESSAGES, "connection-messages") {
            getJSONArray("messages").getJSONObject(0).remove("id")
        })
        assertSame(MemberRead.Invalid, read(MemberEndpoint.PUBLICATIONS, "publication-projected") {
            getJSONArray("requests").getJSONObject(0).remove("uri")
        })
    }
}
