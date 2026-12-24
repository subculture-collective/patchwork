package org.example.patchwork.shell

import java.net.URI
import org.junit.Assert.*
import org.junit.Test

class BuildConfigurationTest {
    @Test fun buildHasExplicitEnvironmentAndApi() {
        val expectedEnvironment = when (BuildConfig.BUILD_TYPE) {
            "debug" -> "development"
            "staging" -> "staging"
            "release" -> "release"
            else -> error("Unqualified build variant: ${BuildConfig.BUILD_TYPE}")
        }
        assertEquals(expectedEnvironment, BuildConfig.ENVIRONMENT)
        if (BuildConfig.BUILD_TYPE != "release") {
            assertTrue(BuildConfig.APPLICATION_ID.endsWith(".$expectedEnvironment"))
        }
        val api = URI(BuildConfig.API_BASE_URL)
        if (BuildConfig.BUILD_TYPE == "debug") {
            assertTrue(api.scheme in listOf("http", "https"))
        } else {
            assertEquals("https", api.scheme)
        }
        assertNotNull(api.host)
        assertNull(api.userInfo)
        val web = URI(BuildConfig.WEB_ORIGIN)
        assertTrue(web.scheme in if (BuildConfig.BUILD_TYPE == "debug") listOf("http", "https") else listOf("https"))
        assertNotNull(web.host)
        assertNull(web.userInfo)
        assertNull(web.query)
        // All four or none. A build without them never contacts Google.
        assertEquals(1, listOf(BuildConfig.FIREBASE_PROJECT_ID, BuildConfig.FIREBASE_APPLICATION_ID, BuildConfig.FIREBASE_API_KEY,
            BuildConfig.FIREBASE_SENDER_ID).map(String::isEmpty).distinct().size)
    }
}
