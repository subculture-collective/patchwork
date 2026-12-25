package org.example.patchwork.shell

import android.os.Bundle
import android.content.Intent
import androidx.activity.viewModels
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.app.AppCompatDelegate
import androidx.core.os.LocaleListCompat
import androidx.activity.enableEdgeToEdge
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.AccountCircle
import androidx.compose.material.icons.filled.Home
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import java.util.Locale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.xmlpull.v1.XmlPullParser
import org.example.patchwork.shell.about.Licenses
import org.example.patchwork.shell.discovery.NativeDiscoveryPanel
import org.example.patchwork.shell.auth.AuthPhase
import org.example.patchwork.shell.auth.AuthViewModel
import org.example.patchwork.shell.auth.NativeAuthPanel
import org.example.patchwork.shell.corrections.ReceiptCheckEntry
import org.example.patchwork.shell.home.CrisisLines
import org.example.patchwork.shell.home.HomeLink
import org.example.patchwork.shell.home.NativeHome
import org.example.patchwork.shell.inbox.inboxScreen
import org.example.patchwork.shell.links.Arrival
import org.example.patchwork.shell.links.Arrivals
import org.example.patchwork.shell.links.LinkTarget
import org.example.patchwork.shell.links.NOTIFICATION_ID
import org.example.patchwork.shell.member.LocalMemberLinks
import org.example.patchwork.shell.member.MemberArea
import org.example.patchwork.shell.member.MemberFailure
import org.example.patchwork.shell.member.MemberLinks
import org.example.patchwork.shell.member.MemberScreen
import org.example.patchwork.shell.member.memberScreens
import org.example.patchwork.shell.moderation.moderationScreen
import org.example.patchwork.shell.notifications.NotificationsApi
import org.example.patchwork.shell.notifications.PhoneStillOn
import org.example.patchwork.shell.notifications.notificationsModel
import org.example.patchwork.shell.notifications.notificationsScreen
import org.example.patchwork.shell.notifications.pushInstallation
import org.example.patchwork.shell.offers.offersScreen
import org.example.patchwork.shell.posting.PostingDraft
import org.example.patchwork.shell.posting.postDrafts
import org.example.patchwork.shell.posting.postingScreen
import org.example.patchwork.shell.privacy.closesAccount
import org.example.patchwork.shell.profile.volunteerProfileScreen
import org.example.patchwork.shell.safety.LocalRestrictions
import org.example.patchwork.shell.safety.LocalSafety
import org.example.patchwork.shell.safety.RestrictionNotices
import org.example.patchwork.shell.safety.Restrictions
import org.example.patchwork.shell.safety.SafetyHost
import org.example.patchwork.shell.safety.ServiceViewModel
import org.example.patchwork.shell.safety.safety
import org.example.patchwork.shell.saved.LocalSaveMember
import org.example.patchwork.shell.verification.verificationScreen

class MainActivity : AppCompatActivity() {
    private val auth: AuthViewModel by viewModels()
    private val service: ServiceViewModel by viewModels { viewModelFactory { initializer { ServiceViewModel() } } }
    private val arrivals: Arrivals by viewModels()
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        // A restored activity still has the intent it once started with.
        take(intent, fresh = savedInstanceState == null)
        setContent {
            val colors = if (isSystemInDarkTheme()) darkColorScheme(primary = Color(0xffbed2b1))
                else lightColorScheme(primary = Color(0xff45593b))
            // Who may save listings and searches, wherever the button appears.
            val member = auth.member.takeIf { auth.state.phase == AuthPhase.READY }
            MaterialTheme(colorScheme = colors) {
                // A refused change may be the first sign of a pause.
                LaunchedEffect(auth.pauses) { if (auth.pauses > 0) service.check() }
                CompositionLocalProvider(LocalSaveMember provides member, LocalSafety provides member?.let { safety(it) },
                    LocalRestrictions provides Restrictions(service.state, auth.state.phase == AuthPhase.CONSENT, service::check)) {
                    PatchworkShell()
                }
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        take(intent, fresh = true)
    }

    private fun take(intent: Intent, fresh: Boolean) {
        // An ordinary start brings nothing.
        if (intent.dataString == null && !intent.hasExtra(NOTIFICATION_ID)) return
        // Only the app's own address can finish a sign-in. A web link never reaches it.
        if (intent.scheme == BuildConfig.APPLICATION_ID + ".oauth") auth.callback(intent.dataString ?: return)
        else if (fresh) arrivals.take(this, intent, auth.member?.did) { pushInstallation(this).recipient() }
        // Drop the single-use callback, or the link, from activity recreation/task state immediately.
        setIntent(Intent(this, MainActivity::class.java))
    }

    override fun onResume() {
        super.onResume()
        auth.revalidateIfSignedIn()
        service.check()
    }
}

private enum class Tab(val label: Int, val icon: ImageVector) {
    BROWSE(R.string.home_tab, Icons.Default.Home),
    ACCOUNT(R.string.auth_title, Icons.Default.AccountCircle),
    SETTINGS(R.string.shell_settings, Icons.Default.Settings)
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun PatchworkShell(screens: List<MemberScreen> = memberScreens, arrivals: Arrivals = viewModel(),
    homeContent: @Composable (go: (HomeLink) -> Unit) -> Unit = { NativeHome(it) },
    discoveryContent: @Composable (ask: (PostingDraft) -> Unit) -> Unit = { NativeDiscoveryPanel(it) }) {
    var tab by rememberSaveable { mutableStateOf(Tab.BROWSE) }
    var about by rememberSaveable { mutableStateOf(false) }
    var openId by rememberSaveable { mutableStateOf<String?>(null) }
    // The first tab starts on the home screen; the directory is one step in.
    var directory by rememberSaveable { mutableStateOf(false) }
    // A post someone chose to answer. It is kept while they sign in.
    var answerTo by rememberSaveable { mutableStateOf<String?>(null) }
    // What a link or a notification leads to, until its screen has opened it. It is kept while they sign in.
    var arrival by rememberSaveable(stateSaver = Arrival.Saver) { mutableStateOf(null) }
    val auth: AuthViewModel = viewModel()
    val member = LocalSaveMember.current
    val context = LocalContext.current
    val phone = remember { pushInstallation(context) }
    val drafts = postDrafts(context)
    val ask = { draft: PostingDraft ->
        drafts.start(draft)
        openId = postingScreen.id
        tab = Tab.ACCOUNT
    }
    val openScreen = { screen: MemberScreen ->
        answerTo = null
        arrival = null
        openId = screen.id
    }
    val go = { next: Arrival ->
        about = false
        arrival = next
        val id = if (next.notification != null) notificationsScreen.id else when (next.target) {
            is LinkTarget.Listing, is LinkTarget.Request -> null
            is LinkTarget.Inbox, is LinkTarget.Scheduling, is LinkTarget.Chat -> inboxScreen.id
            is LinkTarget.Group, LinkTarget.Groups -> "groups"
            LinkTarget.Verification -> verificationScreen.id
            LinkTarget.Organizations -> "organizations"
            LinkTarget.Moderation -> moderationScreen.id
            LinkTarget.Settings, LinkTarget.Notifications, null -> notificationsScreen.id
        }
        openId = id
        directory = id == null
        tab = if (id == null) Tab.BROWSE else Tab.ACCOUNT
    }
    val links = MemberLinks(answerTo, { answerTo = null }, { uri ->
        answerTo = uri
        arrival = null
        openId = offersScreen.id
        tab = Tab.ACCOUNT
    }, openScreen, ask, arrival?.targetFor(member?.did), arrival?.takeIf { it.notification != null }, { arrival = null }, go)
    // Nothing that was for one member waits for the next one.
    LaunchedEffect(member?.did) {
        if (member != null && arrival?.did.let { it != null && it != member.did } && arrival?.notification == null) arrival = null
    }
    val notifications = member?.let { notificationsModel(it) }
    LifecycleResumeEffect(notifications) {
        notifications?.count()
        onPauseOrDispose {}
    }
    LaunchedEffect(phone.arrivals) { if (phone.arrivals > 0) notifications?.count() }
    // Tells the server this phone's token once each time the app starts, and when the phone gets a new one.
    LaunchedEffect(member, phone.renewals) {
        if (member != null) withContext(Dispatchers.IO) {
            try { phone.register(member.did, NotificationsApi(member.api)) } catch (_: MemberFailure) { /* The screen shows it. */ }
        }
    }
    // A screen someone may be writing on is not left without asking. The notifications screen keeps what is typed.
    val occupied = !about && when (tab) {
        Tab.BROWSE -> directory
        Tab.ACCOUNT -> if (openId == null) auth.state.phase != AuthPhase.READY else openId != notificationsScreen.id
        Tab.SETTINGS -> false
    }
    val next = arrivals.next
    LaunchedEffect(next, occupied) {
        if (next != null && !occupied) {
            arrivals.next = null
            go(next)
        }
    }
    if (next != null && occupied) AlertDialog(onDismissRequest = { arrivals.next = null },
        title = { Text(stringResource(R.string.links_leave_title)) },
        text = { Text(stringResource(R.string.links_leave_text)) },
        confirmButton = {
            TextButton(onClick = { arrivals.next = null; go(next) }, modifier = Modifier.testTag("links.open")) {
                Text(stringResource(R.string.links_leave_open))
            }
        },
        dismissButton = {
            TextButton(onClick = { arrivals.next = null }, modifier = Modifier.testTag("links.stay")) {
                Text(stringResource(R.string.links_leave_stay))
            }
        })
    val open = screens.find { it.id == openId }.takeIf { tab == Tab.ACCOUNT && !about }
    val browsing = tab == Tab.BROWSE && directory && !about
    val back = {
        if (about) about = false else {
            arrival = null
            if (open != null) openId = null else directory = false
        }
    }
    BackHandler(enabled = about || open != null || browsing) { back() }
    Scaffold(
        topBar = { TopAppBar(title = {
            Text(stringResource(if (about) R.string.shell_about else open?.title
                ?: if (tab != Tab.BROWSE) tab.label else if (directory) R.string.shell_browse else R.string.app_title))
        }, navigationIcon = {
            if (open != null || browsing) IconButton(onClick = back,
                modifier = Modifier.testTag(if (open != null) "member.back" else "directory.back")) {
                Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = stringResource(R.string.shell_back))
            }
        }) },
        bottomBar = {
            NavigationBar {
                Tab.entries.forEach { entry ->
                    // Choosing the open tab again returns to its first screen.
                    NavigationBarItem(selected = tab == entry,
                        onClick = { if (tab == entry) { openId = null; directory = false; arrival = null }; tab = entry; about = false },
                        icon = {
                            val unread = notifications?.state?.unread.takeIf { entry == Tab.ACCOUNT } ?: 0
                            if (unread == 0) Icon(entry.icon, contentDescription = null)
                            else {
                                val label = stringResource(R.string.notifications_unread, unread)
                                BadgedBox({
                                    Badge(Modifier.testTag("tab.unread").clearAndSetSemantics { contentDescription = label }) {
                                        Text(if (unread > 99) "99+" else unread.toString())
                                    }
                                }) { Icon(entry.icon, contentDescription = null) }
                            }
                        },
                        label = { Text(stringResource(entry.label)) },
                        modifier = Modifier.testTag("tab.${entry.name.lowercase()}"))
                }
            }
        }
    ) { padding ->
        // Each screen starts at its top instead of where the last one was scrolled to.
        val scroll = key(tab, about, open?.id, directory) { rememberScrollState() }
        Column(Modifier.fillMaxSize().padding(padding).verticalScroll(scroll).padding(24.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp)) {
            val restrictions = LocalRestrictions.current
            // The Account tab already asks for the consent itself.
            RestrictionNotices(restrictions, { openId = null; about = false; tab = Tab.ACCOUNT }.takeIf { tab != Tab.ACCOUNT || about })
            if (about) {
                Text(stringResource(R.string.shell_purpose), style = MaterialTheme.typography.headlineSmall)
                Text(stringResource(R.string.shell_environment, BuildConfig.ENVIRONMENT))
                Text(stringResource(R.string.shell_version, BuildConfig.VERSION_NAME, BuildConfig.VERSION_CODE))
                TextButton(onClick = { about = false }, modifier = Modifier.testTag("about.back")) {
                    Text(stringResource(R.string.shell_back))
                }
                Licenses()
            } else {
                CompositionLocalProvider(LocalMemberLinks provides links) { when (tab) {
                    Tab.BROWSE -> {
                        val account = { id: String -> openId = id; tab = Tab.ACCOUNT }
                        if (directory) {
                            discoveryContent(ask)
                            CrisisLines()
                        } else homeContent { link ->
                            when (link) {
                                is HomeLink.Directory -> directory = true
                                HomeLink.Ask -> account(postingScreen.id)
                                HomeLink.Volunteer -> account(volunteerProfileScreen.id)
                                HomeLink.Organizations -> account("organizations")
                            }
                        }
                    }
                    Tab.ACCOUNT -> {
                        // A closed account leaves its screen, so the next person does not start there.
                        LaunchedEffect(auth.state.code) {
                            if (closesAccount(auth.state.code)) { openId = null; arrival = null }
                        }
                        // As on the web, nothing is composed while it cannot be sent. The saved draft stays.
                        if (restrictions.paused && open?.id == postingScreen.id && auth.state.phase == AuthPhase.READY)
                            Text(stringResource(R.string.safety_posting_paused), Modifier.testTag("posting.paused"))
                        else MemberArea(auth.member, auth.state.phase == AuthPhase.READY, screens, open, openScreen) {
                            // After sign-in the composer opens by itself.
                            if (open != null && auth.state.phase == AuthPhase.SIGNED_OUT) {
                                if (open.id == postingScreen.id) {
                                    Text(stringResource(R.string.posting_sign_in), Modifier.testTag("posting.signIn"))
                                } else if (open.id == offersScreen.id && answerTo != null) {
                                    Text(stringResource(R.string.offers_sign_in), Modifier.testTag("offers.signIn"))
                                } else Text(stringResource(R.string.home_sign_in), Modifier.testTag("home.signIn"))
                            }
                            NativeAuthPanel(auth)
                            if (auth.state.phase == AuthPhase.SIGNED_OUT) PhoneStillOn(phone, auth::stopNotifications)
                            // Signed-in members find this with their reports.
                            if (auth.member == null || auth.state.phase != AuthPhase.READY) ReceiptCheckEntry(auth.member)
                        }
                    }
                    Tab.SETTINGS -> LanguagePicker()
                } }
                if (open == null) Button(onClick = { about = true }, modifier = Modifier.testTag("shell.about")) {
                    Text(stringResource(R.string.shell_about))
                }
            }
        }
    }
    org.example.patchwork.shell.listingeditor.ListingEditorHost()
    org.example.patchwork.shell.ownlistings.OwnListingHost()
    SafetyHost()
}

@Composable
private fun LanguagePicker() {
    val context = LocalContext.current
    val languages = remember(context) {
        buildList {
            context.resources.getXml(R.xml.locales_config).use { xml ->
                while (xml.next() != XmlPullParser.END_DOCUMENT) {
                    if (xml.eventType == XmlPullParser.START_TAG && xml.name == "locale") {
                        add(xml.getAttributeValue("http://schemas.android.com/apk/res/android", "name"))
                    }
                }
            }
        }
    }
    val selected = AppCompatDelegate.getApplicationLocales().toLanguageTags()
    Text(stringResource(R.string.settings_language), style = MaterialTheme.typography.titleMedium)
    Column(Modifier.selectableGroup()) {
        (listOf("") + languages).forEach { tag ->
            Row(
                Modifier.fillMaxWidth().testTag("language.${tag.ifEmpty { "system" }}")
                    .selectable(selected = selected == tag, role = Role.RadioButton, onClick = {
                        AppCompatDelegate.setApplicationLocales(LocaleListCompat.forLanguageTags(tag))
                    }).padding(vertical = 8.dp),
                verticalAlignment = androidx.compose.ui.Alignment.CenterVertically
            ) {
                RadioButton(selected = selected == tag, onClick = null)
                // Language self-names come from the OS locale registry, not translated sentence fragments.
                Text(if (tag.isEmpty()) stringResource(R.string.settings_language_system)
                    else Locale.forLanguageTag(tag).let { it.getDisplayName(it) },
                    modifier = Modifier.padding(start = 8.dp))
            }
        }
    }
    Text(stringResource(R.string.settings_language_help), Modifier.testTag("settings.languageHelp"),
        style = MaterialTheme.typography.bodySmall)
}
