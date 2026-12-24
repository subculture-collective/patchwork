package org.example.patchwork.shell.posting

import android.content.Context
import java.time.Duration
import java.time.Instant
import org.example.patchwork.shell.auth.AccountData
import org.example.patchwork.shell.storage.ProtectedBytes
import org.example.patchwork.shell.storage.ProtectedFile
import org.json.JSONObject

private val LIFETIME: Duration = Duration.ofDays(7)

/**
 * One saved draft, owned by one account. The owner is inside the encrypted record. Nothing is
 * written or read unless that account is the one that last signed in, so a save still running
 * during a sign-out cannot bring the draft back. Every call blocks.
 */
class PostDraftStore(private val file: ProtectedBytes, private val now: () -> Instant = Instant::now) : AccountData {
    private var signedIn: String? = null

    @Synchronized override fun keepOnly(did: String) {
        signedIn = did
        load(did)
    }

    @Synchronized override fun forget() {
        signedIn = null
        remove()
    }

    @Synchronized fun load(did: String): PostingDraft? {
        if (did != signedIn) return null
        val (owner, draft) = saved() ?: return null
        if (owner == did) return draft
        remove()
        return null
    }

    /** False when [draft] is not on the phone now. An untouched form removes the saved draft. */
    @Synchronized fun save(did: String, draft: PostingDraft): Boolean {
        if (did != signedIn) return false
        return try {
            if (draft == PostingDraft()) file.delete()
            else file.write(JSONObject().put("owner", did).put("savedAt", now().toEpochMilli())
                .put("draft", draft.json()).toString().toByteArray(Charsets.UTF_8))
            true
        } catch (_: Exception) { false }
    }

    @Synchronized fun delete(did: String) { if (did == signedIn) remove() }

    /** Deletes a draft that is too old even when nobody signs in again. */
    @Synchronized fun removeExpired() { saved() }

    /** Whoever owns it. Anything expired, dated in the future or unreadable is deleted. */
    private fun saved(): Pair<String, PostingDraft>? = try {
        file.read()?.let { content ->
            val json = JSONObject(String(content, Charsets.UTF_8))
            val age = Duration.between(Instant.ofEpochMilli(json.getLong("savedAt")), now())
            require(!age.isNegative && age < LIFETIME)
            json.getString("owner") to PostingDraft.decode(json.getJSONObject("draft"))
        }
    } catch (_: Exception) {
        remove()
        null
    }

    private fun remove() { try { file.delete() } catch (_: Exception) { /* Nothing more can be done here. */ } }
}

private var shared: PostDraftStore? = null

/** Sign-in and the composer must use the same instance, or a sign-out could not stop a save. */
@Synchronized fun postDrafts(context: Context): PostDraftStore = shared
    ?: PostDraftStore(ProtectedFile(context.applicationContext, "member-post-draft-v1", 64 * 1024)).also { shared = it }
