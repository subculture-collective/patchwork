package org.example.patchwork.shell.ui

import java.text.DateFormat
import java.util.*
import org.example.patchwork.shell.discovery.miles
import org.junit.Assert.assertEquals
import org.junit.Test

class DisplayLocaleTest {
    private fun shown(app: String, phone: String) =
        displayLocale(Locale.forLanguageTag(app), Locale.forLanguageTag(phone)).toLanguageTag()

    @Test fun theAppsLanguageMeetsThePhonesRegionAndSettings() {
        assertEquals("es-US", shown("es", "en-US"))
        assertEquals("en-MX-u-hc-h23", shown("en", "es-MX-u-hc-h23"))
        // The same language: the phone's own choice, whole.
        assertEquals("es-MX", shown("es-US", "es-MX"))
        // A script belongs to the phone's language.
        assertEquals("en-TW", shown("en", "zh-Hant-TW"))
    }

    @Test fun datesAndNumbersFollowIt() {
        val day = Date(1_798_113_600_000)
        fun date(app: String, phone: String) = DateFormat.getDateInstance(DateFormat.LONG,
            displayLocale(Locale.forLanguageTag(app), Locale.forLanguageTag(phone)))
            .apply { timeZone = TimeZone.getTimeZone("UTC") }.format(day)
        assertEquals("December 24, 2026", date("en", "es-US"))
        assertEquals("24 de diciembre de 2026", date("es", "en-US"))
        assertEquals("1.6", miles(2.5, displayLocale(Locale.ENGLISH, Locale.forLanguageTag("es-US"))))
        assertEquals("1,6", miles(2.5, displayLocale(Locale.forLanguageTag("es"), Locale.GERMANY)))
    }
}
