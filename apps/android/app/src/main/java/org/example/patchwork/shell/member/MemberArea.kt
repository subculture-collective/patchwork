package org.example.patchwork.shell.member

import androidx.annotation.StringRes
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.OutlinedCard
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.ViewModelStoreOwner
import androidx.lifecycle.viewmodel.compose.LocalViewModelStoreOwner
import java.time.Instant
import org.example.patchwork.shell.R
import org.example.patchwork.shell.auth.AccountSession
import org.example.patchwork.shell.auth.AuthPhase
import org.example.patchwork.shell.auth.AuthState

/**
 * The signed-in person. Member screens keep their view models here, so everything they
 * loaded or typed is cleared when that person signs out or someone else signs in.
 */
class Member(val did: String, val api: MemberApi, val session: AccountSession = object : AccountSession {},
    private val lasting: ViewModelStore = ViewModelStore()) : ViewModelStoreOwner {
    override val viewModelStore = ViewModelStore()

    /** The role the server last named for this person. It decides what is offered, never what is allowed. */
    var role by mutableStateOf<String?>(null)
        private set
    var signedInAt by mutableStateOf<Instant?>(null)
        private set
    val moderates get() = role in setOf("moderator", "admin", "super_admin")
    val administers get() = role in setOf("admin", "super_admin")

    internal fun told(role: String?, signedInAt: Instant?): Member {
        this.role = role
        this.signedInAt = signedInAt
        return this
    }

    /** Owns what must stay when this person's screens start over, such as the answer to a block. */
    val kept = object : ViewModelStoreOwner { override val viewModelStore get() = lasting }

    /** The same person with every screen cleared, so each one asks the server again. */
    fun renewed(): Member {
        viewModelStore.clear()
        return Member(did, api, session, lasting).told(role, signedInAt)
    }

    fun clear() {
        viewModelStore.clear()
        lasting.clear()
    }
}

/** Who [state] says is signed in. Anyone else's screens are cleared. */
fun Member?.after(state: AuthState, signIn: (String) -> Member): Member? {
    // A session that cannot be checked right now, for example offline, keeps its unsent text.
    if (state.phase == AuthPhase.UNAVAILABLE) return this
    // Until this person accepts the current policies, the server shows them none of what is on these screens.
    if (this != null && state.phase == AuthPhase.READY && state.did == did) return told(state.role, state.signedInAt)
    this?.clear()
    return if (state.phase == AuthPhase.READY && state.did != null) signIn(state.did).told(state.role, state.signedInAt) else null
}

/**
 * One entry in the Account tab. [id] is saved across restarts and names the test tag. The entry is listed for
 * members that are [shown] it; a screen that is already open decides for itself what to say.
 */
class MemberScreen(val id: String, @StringRes val title: Int, val shown: (Member) -> Boolean = { true },
    /** A line under the title in the Account tab, such as how much is unread. */
    val note: @Composable (Member) -> String? = { null }, val content: @Composable (Member) -> Unit)

/**
 * Add a member feature by putting its screen under its line below, with the package name
 * written out. Branches that add different features then merge without a conflict.
 */
val memberScreens: List<MemberScreen> = listOf(
    // Requests and offers
    org.example.patchwork.shell.posting.postingScreen,
    org.example.patchwork.shell.posting.myPostsScreen,
    org.example.patchwork.shell.offers.offersScreen,
    // Inbox
    org.example.patchwork.shell.inbox.inboxScreen,
    // Chat
    // Groups
    MemberScreen("groups", R.string.groups_title) { org.example.patchwork.shell.groups.GroupsScreen(it) },
    // Organizations
    MemberScreen("organizations", R.string.organizations_title) {
        org.example.patchwork.shell.organizations.OrganizationsScreen(it)
    },
    org.example.patchwork.shell.stewardship.stewardshipScreen,
    // Volunteer profile
    org.example.patchwork.shell.profile.volunteerProfileScreen,
    // Saved listings and searches
    MemberScreen("saved", R.string.saved_title) { org.example.patchwork.shell.saved.SavedScreen(it) },
    // Listing corrections
    org.example.patchwork.shell.corrections.correctionsScreen,
    // Verification
    org.example.patchwork.shell.verification.verificationScreen,
    // Giving
    org.example.patchwork.shell.giving.giftsScreen,
    // Notifications
    org.example.patchwork.shell.notifications.notificationsScreen,
    // Preferences
    org.example.patchwork.shell.profile.preferencesScreen,
    // Account data
    org.example.patchwork.shell.privacy.accountPrivacyScreen,
    // Safety
    org.example.patchwork.shell.safety.safetyScreen,
    // Moderation
    org.example.patchwork.shell.moderation.moderationScreen,
    org.example.patchwork.shell.listingreview.listingReviewScreen,
    org.example.patchwork.shell.listingreview.evidenceReviewScreen,
    org.example.patchwork.shell.admintools.donationsScreen,
    org.example.patchwork.shell.admintools.invitationsScreen,
)

/** Shows the open screen to a signed-in member, or [account] with the list of screens. */
@Composable
fun MemberArea(member: Member?, ready: Boolean, screens: List<MemberScreen>, open: MemberScreen?,
    onOpen: (MemberScreen) -> Unit, account: @Composable () -> Unit) {
    if (member != null && ready && open != null) {
        CompositionLocalProvider(LocalViewModelStoreOwner provides member) { key(member) { open.content(member) } }
        return
    }
    account()
    if (member != null && ready) screens.filter { it.shown(member) }.forEach { screen ->
        OutlinedCard(onClick = { onOpen(screen) }, modifier = Modifier.fillMaxWidth().testTag("member.${screen.id}")) {
            val note = screen.note(member)
            Text(stringResource(screen.title), Modifier.padding(16.dp))
            if (note != null) Text(note, Modifier.padding(start = 16.dp, end = 16.dp, bottom = 16.dp).testTag("member.${screen.id}.note"))
        }
    }
}

/** Plain-language text for failures any member request can have. Match a feature's own codes first. */
@StringRes
fun memberFailureText(code: String): Int = when (code) {
    "OFFLINE" -> R.string.member_offline
    "MAINTENANCE_MODE_ACTIVE" -> R.string.member_maintenance
    "ACCOUNT_MODERATED" -> R.string.safety_account_review
    "SESSION_EXPIRED", "AUTHENTICATION_REQUIRED", "ACCOUNT_DEACTIVATED" -> R.string.auth_expired
    "CURRENT_POLICY_CONSENT_REQUIRED" -> R.string.member_consent_required
    else -> R.string.member_failed
}
