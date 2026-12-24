package org.example.patchwork.shell

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import org.junit.Rule
import org.junit.Test

class ShellSmokeTest {
    @get:Rule val compose = createAndroidComposeRule<MainActivity>()
    @Test fun theAppOpensOnCrisisLinesAndTheDirectoryIsOneStepIn() {
        compose.onNodeWithTag("crisis.911").assertIsDisplayed()
        compose.onNodeWithTag("crisis.988").performScrollTo().assertIsDisplayed()
        compose.onNodeWithTag("crisis.211").performScrollTo().assertIsDisplayed()
        compose.onNodeWithTag("home.directory").performScrollTo().performClick()
        compose.waitUntil(10_000) { compose.onAllNodesWithTag("discovery.apply").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithTag("crisis.911").performScrollTo().assertIsDisplayed()
        compose.onNodeWithTag("directory.back").performClick()
        compose.onNodeWithTag("discovery.apply").assertDoesNotExist()
        compose.onNodeWithTag("home.directory").assertExists()
    }

    @Test fun launchAndNavigateBetweenTabsAndAbout() {
        compose.onNodeWithTag("shell.about").performScrollTo().assertIsDisplayed().performClick()
        compose.onNodeWithTag("about.back").assertIsDisplayed().performClick()
        compose.onNodeWithTag("tab.settings").performClick()
        compose.onNodeWithTag("shell.about").performScrollTo().performClick()
        compose.onNodeWithTag("about.back").assertIsDisplayed().performClick()
        compose.onNodeWithTag("tab.account").performClick()
        compose.waitUntil(10_000) { compose.onAllNodesWithTag("auth.start").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithTag("tab.browse").performClick()
        // The home screen above it can fill the screen.
        compose.onNodeWithTag("shell.about").performScrollTo().assertIsDisplayed()
    }
}
