package org.example.patchwork.shell.profile

import org.example.patchwork.shell.member.MemberApi
import org.json.JSONObject

private const val PREFERENCES_PATH = "/account/preferences"
val AUDIENCES = listOf("public", "authenticated", "hidden")
val LANGUAGES = listOf("en", "es")
val LOCATION_SHARING = listOf("approximate", "hidden")

/** The preferences this screen edits. Notification channels are left as they are. */
data class PreferenceValues(val audience: String, val language: String, val sharing: String, val noPermanentAddress: Boolean)

/** Only what the member changed. */
data class PreferenceChanges(val audience: String? = null, val language: String? = null,
    val sharing: String? = null, val noPermanentAddress: Boolean? = null)

fun preferenceValues(preferences: JSONObject): PreferenceValues = decoding {
    val location = preferences.getJSONObject("location")
    PreferenceValues(preferences.getString("audience"), preferences.getString("language"),
        location.getString("sharing"), location.getBoolean("noPermanentAddress"))
}

/** [current] with [changes] applied and everything else, known to this app or not, untouched. */
fun changedPreferences(current: JSONObject, changes: PreferenceChanges): JSONObject = current.copy().also { next ->
    changes.audience?.let { next.put("audience", it) }
    changes.language?.let { next.put("language", it) }
    decoding {
        val location = next.getJSONObject("location")
        changes.sharing?.let { location.put("sharing", it) }
        changes.noPermanentAddress?.let { location.put("noPermanentAddress", it) }
    }
}

fun loadPreferences(api: MemberApi): JSONObject = decoding {
    api.get(PREFERENCES_PATH).getJSONObject("preferences").also { preferenceValues(it) }
}

fun savePreferences(api: MemberApi, body: JSONObject, key: String): PreferenceValues = decoding {
    preferenceValues(api.send("PUT", PREFERENCES_PATH, body, key).getJSONObject("preferences"))
}
