package org.example.patchwork.shell.listing

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.print.PrintAttributes
import android.print.PrintManager
import android.webkit.WebView
import android.webkit.WebViewClient

/**
 * Hands a listing to the phone's own apps and print dialog. It starts intents without asking which
 * apps exist, so the manifest needs no package-visibility queries.
 */
class PhoneApps(private val context: Context) {
    /** Held while the print dialog reads the page. */
    private var printing: WebView? = null

    /** False when nothing on this phone can do it. */
    fun perform(action: ListingAction): Boolean = runCatching {
        when (action) {
            is ListingAction.Open -> {
                val dial = action.link.startsWith("tel:")
                context.startActivity(Intent(if (dial) Intent.ACTION_DIAL else Intent.ACTION_VIEW, Uri.parse(action.link)))
            }
            is ListingAction.Share -> context.startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND)
                .setType("text/plain").putExtra(Intent.EXTRA_TITLE, action.title)
                .putExtra(Intent.EXTRA_SUBJECT, action.title).putExtra(Intent.EXTRA_TEXT, action.url), null))
            is ListingAction.Print -> print(action.page)
        }
    }.isSuccess

    private fun print(page: ListingPage) {
        val manager = checkNotNull(context.getSystemService(PrintManager::class.java))
        printing = WebView(context).apply {
            settings.blockNetworkLoads = true
            webViewClient = object : WebViewClient() {
                override fun onPageFinished(view: WebView, url: String?) {
                    runCatching {
                        manager.print(page.title, view.createPrintDocumentAdapter(page.title), PrintAttributes.Builder().build())
                    }
                }
            }
            loadDataWithBaseURL(null, page.html(), "text/html", "utf-8", null)
        }
    }
}
