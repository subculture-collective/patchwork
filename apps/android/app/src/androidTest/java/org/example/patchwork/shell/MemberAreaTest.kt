package org.example.patchwork.shell

import androidx.compose.foundation.layout.Column
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewmodel.compose.viewModel
import org.example.patchwork.shell.member.*
import org.junit.Rule
import org.junit.Test

class MemberAreaTest {
    @get:Rule val compose = createComposeRule()
    private class Draft : ViewModel() { var text by mutableStateOf("empty") }
    private val screens = listOf(MemberScreen("fixture", R.string.shell_welcome) { member ->
        val draft: Draft = viewModel { Draft() }
        Text("${member.did} ${draft.text}", Modifier.testTag("fixture.text"))
        androidx.compose.material3.Button(onClick = { draft.text = "typed" }, Modifier.testTag("fixture.type")) { Text(member.did) }
    })
    private fun member(did: String) = Member(did, MemberApi("http://127.0.0.1:9", { null }, {}))

    @Test fun screensNeedASignedInMemberAndNeverShowAnotherPersonsText() {
        val first = member("did:example:one")
        var current by mutableStateOf<Member?>(null)
        var ready by mutableStateOf(false)
        var open by mutableStateOf<MemberScreen?>(null)
        compose.setContent {
            MaterialTheme {
                Column { MemberArea(current, ready, screens, open, { open = it }) { Text("fixture", Modifier.testTag("account")) } }
            }
        }
        compose.onNodeWithTag("account").assertIsDisplayed()
        compose.onNodeWithTag("member.fixture").assertDoesNotExist()
        compose.runOnIdle { current = first; ready = true }
        compose.onNodeWithTag("member.fixture").performClick()
        compose.onNodeWithTag("account").assertDoesNotExist()
        compose.onNodeWithTag("fixture.type").performClick()
        compose.onNodeWithTag("fixture.text").assertTextEquals("did:example:one typed")
        // An unchecked session hides the screen but keeps what was typed.
        compose.runOnIdle { ready = false }
        compose.onNodeWithTag("fixture.text").assertDoesNotExist()
        compose.runOnIdle { ready = true }
        compose.onNodeWithTag("fixture.text").assertTextEquals("did:example:one typed")
        compose.runOnIdle { current = member("did:example:two") }
        compose.onNodeWithTag("fixture.text").assertTextEquals("did:example:two empty")
    }
}
