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
import androidx.compose.ui.unit.dp
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import java.util.Locale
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
import org.example.patchwork.shell.member.LocalMemberLinks
import org.example.patchwork.shell.member.MemberArea
import org.example.patchwork.shell.member.MemberLinks
import org.example.patchwork.shell.member.MemberScreen
import org.example.patchwork.shell.member.memberScreens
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

class MainActivity : AppCompatActivity() {
    private val auth: AuthViewModel by viewModels()
    private val service: ServiceViewModel by viewModels { viewModelFactory { initializer { ServiceViewModel() } } }
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        takeCallback(intent)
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
        takeCallback(intent)
    }

    private fun takeCallback(intent: Intent) {
        auth.callback(intent.dataString ?: return)
        // Drop the single-use callback from activity recreation/task state immediately.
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
fun PatchworkShell(screens: List<MemberScreen> = memberScreens,
    homeContent: @Composable (go: (HomeLink) -> Unit) -> Unit = { NativeHome(it) },
    discoveryContent: @Composable (ask: (PostingDraft) -> Unit) -> Unit = { NativeDiscoveryPanel(it) }) {
    var tab by rememberSaveable { mutableStateOf(Tab.BROWSE) }
    var about by rememberSaveable { mutableStateOf(false) }
    var openId by rememberSaveable { mutableStateOf<String?>(null) }
    // The first tab starts on the home screen; the directory is one step in.
    var directory by rememberSaveable { mutableStateOf(false) }
    // A post someone chose to answer. It is kept while they sign in.
    var answerTo by rememberSaveable { mutableStateOf<String?>(null) }
    val drafts = postDrafts(LocalContext.current)
    val ask = { draft: PostingDraft ->
        drafts.start(draft)
        openId = postingScreen.id
        tab = Tab.ACCOUNT
    }
    val openScreen = { screen: MemberScreen ->
        answerTo = null
        openId = screen.id
    }
    val links = MemberLinks(answerTo, { answerTo = null }, { uri ->
        answerTo = uri
        openId = offersScreen.id
        tab = Tab.ACCOUNT
    }, openScreen, ask)
    val open = screens.find { it.id == openId }.takeIf { tab == Tab.ACCOUNT && !about }
    val browsing = tab == Tab.BROWSE && directory && !about
    val back = { if (about) about = false else if (open != null) openId = null else directory = false }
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
                        onClick = { if (tab == entry) { openId = null; directory = false }; tab = entry; about = false },
                        icon = { Icon(entry.icon, contentDescription = null) },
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
                        val auth: AuthViewModel = viewModel()
                        // A closed account leaves its screen, so the next person does not start there.
                        LaunchedEffect(auth.state.code) { if (closesAccount(auth.state.code)) openId = null }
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
}
