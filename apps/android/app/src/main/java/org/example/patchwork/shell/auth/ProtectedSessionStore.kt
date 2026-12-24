package org.example.patchwork.shell.auth

import android.content.Context
import org.example.patchwork.shell.storage.ProtectedFile
import org.json.JSONObject
import java.time.Instant

/** A non-exportable Android Keystore key protects the only persisted native credential. */
class ProtectedSessionStore(context: Context) : SessionStore {
    private val file = ProtectedFile(context, "native-session-v1", 4096)

    override fun read(): NativeSession? = try {
        file.read()?.let { content ->
            val json = JSONObject(String(content, Charsets.UTF_8))
            NativeSession(json.getString("token"), Instant.parse(json.getString("expiresAt")), json.getString("apiBase"),
                json.optBoolean("closing"))
        }
    } catch (_: Exception) {
        clear()
        null
    }

    override fun write(session: NativeSession) {
        file.write(JSONObject().put("token", session.token).put("expiresAt", session.expiresAt.toString())
            .put("apiBase", session.apiBase).put("closing", session.closing).toString().toByteArray(Charsets.UTF_8))
    }

    override fun clear() { file.delete() }
}
