package org.example.patchwork.shell.profile

import androidx.appcompat.app.AppCompatDelegate
import androidx.compose.ui.platform.LocalContext
import androidx.core.os.LocaleListCompat
import androidx.lifecycle.viewmodel.compose.viewModel
import org.example.patchwork.shell.R
import org.example.patchwork.shell.discovery.bundledGeography
import org.example.patchwork.shell.member.MemberScreen

val profileScreens = listOf(
    MemberScreen("volunteer-profile", R.string.volunteer_title) { member ->
        val context = LocalContext.current.applicationContext
        val model: VolunteerProfileModel = viewModel {
            VolunteerProfileModel(member.api, member.did, { bundledGeography(context.assets) })
        }
        VolunteerProfilePanel(model.state, model::edit, model::searchArea, model::useArea, model::removeArea,
            model::save, model::delete, model::loadCurrent, model::load)
    },
    MemberScreen("preferences", R.string.preferences_title) { member ->
        val model: PreferencesModel = viewModel {
            PreferencesModel(member.api, { AppCompatDelegate.setApplicationLocales(LocaleListCompat.forLanguageTags(it)) })
        }
        PreferencesPanel(model.state, model::edit, model::chooseLanguage, model::save, model::load)
    },
)
