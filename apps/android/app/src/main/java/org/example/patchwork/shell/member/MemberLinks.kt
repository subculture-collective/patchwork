package org.example.patchwork.shell.member

import androidx.compose.runtime.staticCompositionLocalOf
import org.example.patchwork.shell.links.Arrival
import org.example.patchwork.shell.links.LinkTarget
import org.example.patchwork.shell.posting.PostingDraft

/** Ways from one feature's screen to another's. The shell provides them; without it they do nothing. */
class MemberLinks(
    /** The post the offers screen should open, until it calls [postOpened]. */
    val post: String? = null,
    val postOpened: () -> Unit = {},
    /** Opens a post's offers in the Account tab, after sign-in when nobody is signed in. */
    val openPost: (uri: String) -> Unit = {},
    val open: (MemberScreen) -> Unit = {},
    val ask: (PostingDraft) -> Unit = {},
    /** What a link or a notification leads to. The screen it is for opens it and then calls [arrived]. */
    val target: LinkTarget? = null,
    /** The notification the person tapped on the phone, for the notifications screen. */
    val notification: Arrival? = null,
    val arrived: () -> Unit = {},
    /** Opens the screen that one of the member's own notifications leads to. */
    val go: (Arrival) -> Unit = {})

val LocalMemberLinks = staticCompositionLocalOf { MemberLinks() }
