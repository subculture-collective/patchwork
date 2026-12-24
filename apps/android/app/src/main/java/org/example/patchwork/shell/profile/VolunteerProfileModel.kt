package org.example.patchwork.shell.profile

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import java.util.UUID
import kotlin.math.ceil
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.example.patchwork.shell.discovery.PublicGeography
import org.example.patchwork.shell.member.MemberApi
import org.example.patchwork.shell.member.MemberFailure
import org.json.JSONObject

enum class ProfileNotice { PUBLISHED, UPDATED, DELETED, REMOVED }
enum class ProfileWork { LOADING, SAVING, DELETING }

/** Refusals meaning the server's profile is no longer the one on screen. */
private val CONFLICTS = setOf("REVISION_CONFLICT", "NOT_FOUND", "IDEMPOTENCY_KEY_REUSED")

data class VolunteerState(
    val form: VolunteerForm? = null,
    val published: Boolean = false,
    val areaSearch: String = "",
    val areaUnknown: Boolean = false,
    val work: ProfileWork? = null,
    val problems: Set<ProfileField> = emptySet(),
    val failure: String? = null,
    val conflict: Boolean = false,
    val notice: ProfileNotice? = null,
)

/**
 * Belongs to the signed-in member: signing out cancels [scope], so a late answer is never applied.
 * What was typed lives only here.
 */
class VolunteerProfileModel(
    private val api: MemberApi,
    private val did: String,
    private val geography: () -> PublicGeography,
    scope: CoroutineScope = MainScope(),
    private val io: CoroutineDispatcher = Dispatchers.IO,
) : ViewModel(scope) {
    var state by mutableStateOf(VolunteerState())
        private set
    private var saved: SavedProfile? = null
    private var attempt: Pair<String, String>? = null

    init { load() }

    fun load() = run(ProfileWork.LOADING, { findOwnProfile(api, did) }) { found ->
        saved = found
        state = VolunteerState(found?.form ?: VolunteerForm(), published = found != null)
    }

    /** Replaces what is on screen with the server's version. Without one, what was typed stays. */
    fun loadCurrent() {
        val uri = saved?.uri
        run(ProfileWork.LOADING, { uri?.let { loadProfile(api, it) } ?: findOwnProfile(api, did) }) { found ->
            saved = found
            state = if (found != null) VolunteerState(found.form, published = true)
                else state.copy(published = false, work = null, conflict = false, notice = ProfileNotice.REMOVED)
        }
    }

    fun edit(form: VolunteerForm) {
        if (state.work == null) state = state.copy(form = form, problems = emptySet(), notice = null, areaUnknown = false)
    }

    fun searchArea(value: String) { state = state.copy(areaSearch = value, areaUnknown = false) }

    /** Takes a public ZIP or county point for what was typed. The device's location is never read. */
    fun useArea() {
        val form = state.form ?: return
        val search = state.areaSearch.trim()
        val zip = Regex("[0-9]{5}").matches(search)
        run(ProfileWork.LOADING, {
            val places = geography()
            runCatching { places.selected(if (zip) search else "", if (zip) "" else search) }.getOrNull()
        }) { area ->
            state = if (area == null) state.copy(work = null, areaUnknown = true) else state.copy(work = null,
                areaSearch = "", problems = emptySet(), form = form.copy(areaLabel = area.label,
                    areaPoint = AreaPoint(area.latitude, area.longitude),
                    precisionKm = ceil(area.radiusKm).coerceIn(1.0, 50.0).toInt().toString()))
        }
    }

    fun removeArea() {
        val form = state.form ?: return
        edit(form.copy(areaLabel = "", areaPoint = null, precisionKm = "", noPermanentAddress = false))
    }

    fun save() {
        val form = state.form ?: return
        if (state.work != null) return
        val problems = profileProblems(form)
        if (problems.isNotEmpty()) {
            state = state.copy(problems = problems, notice = null, failure = null)
            return
        }
        val current = saved
        val body = profileRequest(form, current)
        val key = keyFor(body)
        run(ProfileWork.SAVING, {
            // A profile published since this screen opened would otherwise become a second one.
            if (current == null && findOwnProfile(api, did) != null) throw MemberFailure("REVISION_CONFLICT")
            saveProfile(api, body, current == null, key)
        }) { result ->
            saved = result
            attempt = null
            state = VolunteerState(result.form, published = true,
                notice = if (current == null) ProfileNotice.PUBLISHED else ProfileNotice.UPDATED)
        }
    }

    fun delete() {
        val current = saved ?: return
        if (state.work != null) return
        val body = JSONObject().put("uri", current.uri).put("expectedCid", current.cid)
        val key = keyFor(body)
        run(ProfileWork.DELETING, { deleteProfile(api, body, key) }) {
            saved = null
            attempt = null
            state = VolunteerState(VolunteerForm(), notice = ProfileNotice.DELETED)
        }
    }

    /** The same change keeps its key so it applies once. An edited one is a new change and is checked again. */
    private fun keyFor(body: JSONObject): String {
        val text = body.toString()
        return attempt?.takeIf { it.first == text }?.second
            ?: UUID.randomUUID().toString().also { attempt = text to it }
    }

    private fun <T> run(work: ProfileWork, call: () -> T, done: (T) -> Unit) {
        state = state.copy(work = work, problems = emptySet(), failure = null, notice = null)
        viewModelScope.launch {
            try { done(withContext(io) { call() }) }
            catch (failure: MemberFailure) {
                state = state.copy(work = null, failure = failure.code, conflict = state.conflict || failure.code in CONFLICTS)
            }
        }
    }
}
