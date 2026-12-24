package org.example.patchwork.shell.about

import java.io.File
import org.junit.Assert.*
import org.junit.Test

class LicensesTest {
    private val libraries = System.getProperty("patchwork.libraries")!!.split(",")
    private fun text(file: String) = listOf(
        File("src/main/assets/licenses/$file.txt"),
        File(System.getProperty("patchwork.map")!!, "../licenses/$file.txt")
    ).firstOrNull { it.isFile }?.readText()

    @Test fun everyLibraryInTheReleaseBuildHasALicenseOnTheScreen() {
        val uncovered = libraries.filter { library -> licenses.none { license -> license.libraries.any(library::startsWith) } }
        assertEquals(emptyList<String>(), uncovered)
    }

    @Test fun everyNameOnTheScreenHasItsText() {
        assertEquals(emptyList<String>(), licenses.map { it.file }.filter { text(it).isNullOrBlank() })
    }

    /** A new WebRTC version can build in other code. apps/android/README.md says how to renew the notices. */
    @Test fun theWebRtcNoticesAreForTheVersionThatIsBuilt() {
        val version = libraries.single { it.startsWith("io.github.webrtc-sdk:") }.substringAfterLast(':')
        assertEquals("WebRTC $version", licenses.single { it.file == "webrtc" }.name)
        val notices = text("webrtc")!!
        assertEquals("WebRTC $version", notices.lineSequence().first())
        assertTrue(notices.contains("io.github.webrtc-sdk:android-prefixed-stripped $version,"))
    }
}
