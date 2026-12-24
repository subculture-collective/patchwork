package org.example.patchwork.shell.links

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.net.Uri
import java.net.URI
import java.net.URLDecoder
import org.example.patchwork.shell.listing.CATALOG
import org.example.patchwork.shell.listing.listingId

/** Every screen a link or a notification can open. Nothing else in the app reads a path. */
sealed interface LinkTarget {
    /** A public listing's address in the directory. */
    data class Listing(val uri: String) : LinkTarget
    data class Request(val uri: String) : LinkTarget
    data class Group(val id: String) : LinkTarget
    data class Inbox(val connection: String? = null) : LinkTarget
    data class Scheduling(val connection: String) : LinkTarget
    data class Chat(val conversation: String) : LinkTarget
    data object Groups : LinkTarget
    data object Verification : LinkTarget
    data object Organizations : LinkTarget
    data object Moderation : LinkTarget
    /** On the website these notifications lead to giving, which the app does not have. */
    data object Settings : LinkTarget
    data object Notifications : LinkTarget
}

private val uuid = Regex("[0-9a-fA-F]{8}(-[0-9a-fA-F]{4}){3}-[0-9a-fA-F]{12}")
private val aidPost = Regex("at://did:[a-z]+:[A-Za-z0-9._:%-]+/app\\.patchwork\\.aid\\.post/[A-Za-z0-9._:~-]+")

fun isId(value: String) = uuid.matches(value)

/** What a link from outside the app opens: a screen anyone may see, or nothing. The caller has checked the web address. */
fun publicTarget(path: String): LinkTarget? {
    val address = Address.of(path) ?: return null
    return when {
        address.path.startsWith("/places/") -> address.path.removePrefix("/places/").takeIf(listingId::matches)
            ?.let { LinkTarget.Listing(CATALOG + it) }
        address.path == "/requests/view" -> address.query("uri")?.takeIf(aidPost::matches)?.let(LinkTarget::Request)
        address.path == "/groups" -> address.query("group")?.takeIf(::isId)?.let { LinkTarget.Group(it.lowercase()) }
        else -> null
    }
}

/** What the path in one of the member's own notifications opens, or nothing when this version does not know it. */
fun notificationTarget(path: String): LinkTarget? {
    val address = Address.of(path) ?: return null
    fun id(name: String) = address.query(name)?.takeIf(::isId)
    return when (address.path) {
        "/inbox" -> if (address.has("connection")) id("connection")?.let(LinkTarget::Inbox) else LinkTarget.Inbox()
        "/activity" -> LinkTarget.Inbox()
        "/scheduling" -> id("connection")?.let(LinkTarget::Scheduling)
        "/chat" -> id("conversation")?.let(LinkTarget::Chat)
        "/groups" -> if (address.has("group")) publicTarget(path) else LinkTarget.Groups
        "/verification" -> LinkTarget.Verification
        "/organizations" -> LinkTarget.Organizations
        "/moderation" -> LinkTarget.Moderation
        "/settings" -> LinkTarget.Settings
        "/notifications" -> LinkTarget.Notifications
        else -> publicTarget(path)
    }
}

/** The path and query of [url] when it is on [webOrigin] exactly: same scheme, host and port, and no sign-in part. */
fun pathOn(webOrigin: String, url: String): String? = try {
    val own = URI(webOrigin)
    val uri = URI(url)
    if (own.host == null || uri.userInfo != null || uri.scheme?.lowercase() != own.scheme ||
        uri.host?.lowercase() != own.host.lowercase() || uri.port() != own.port()) null
    else uri.rawPath.ifEmpty { "/" } + (uri.rawQuery?.let { "?$it" } ?: "")
} catch (_: Exception) { null }

private fun URI.port() = if (port != -1) port else if (scheme.lowercase() == "https") 443 else 80

/**
 * Opens a page of the website in a browser. The selector keeps the phone from giving the link back to this app.
 * False when the address is not on the website or the phone has no browser.
 */
fun openWebsite(context: Context, webOrigin: String, path: String): Boolean {
    val url = webOrigin.trimEnd('/') + path
    if (!path.startsWith("/") || pathOn(webOrigin, url) == null) return false
    val browser = Intent(Intent.ACTION_VIEW, Uri.fromParts("http", "", null)).addCategory(Intent.CATEGORY_BROWSABLE)
    return try {
        context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)).apply { selector = browser })
        true
    } catch (_: ActivityNotFoundException) { false }
}

/** One path with its query, read strictly: anything unclear is no address. */
private class Address(val path: String, private val values: Map<String, List<String>>) {
    fun has(name: String) = name in values
    /** The value of a name that is there exactly once. */
    fun query(name: String) = values[name]?.singleOrNull()

    companion object {
        fun of(value: String): Address? = try {
            require(value.length <= 2000 && value.startsWith("/") && !value.startsWith("//"))
            val uri = URI(value)
            require(uri.scheme == null && uri.rawAuthority == null)
            val pairs = uri.rawQuery.orEmpty().split("&").filter(String::isNotEmpty).map {
                val pair = it.split("=", limit = 2)
                URLDecoder.decode(pair[0], "UTF-8") to URLDecoder.decode(pair.getOrElse(1) { "" }, "UTF-8")
            }
            Address(uri.rawPath, pairs.groupBy({ it.first }, { it.second }))
        } catch (_: Exception) { null }
    }
}
