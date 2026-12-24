package org.example.patchwork.shell.listing

/** Something the listing asks the phone to do. */
sealed interface ListingAction {
    /** A `tel:`, `geo:`, `http:` or `https:` link built by [Listing]. */
    data class Open(val link: String) : ListingAction
    data class Share(val title: String, val url: String) : ListingAction
    data class Print(val page: ListingPage) : ListingAction
}

data class ListingParagraph(val text: String, val heading: String? = null)

/** The listing as a printed page. All text is escaped; none of it is read as markup. */
data class ListingPage(val title: String, val paragraphs: List<ListingParagraph>) {
    fun html(): String = buildString {
        append("<!doctype html><html><head><meta charset=\"utf-8\"><title>").append(escape(title)).append("</title>")
        append("<style>@page{margin:16mm}body{font-family:sans-serif;font-size:11pt;line-height:1.4;overflow-wrap:anywhere}")
        append("h1{font-size:18pt}h2{font-size:12pt;margin-bottom:0}p{white-space:pre-wrap;margin:6pt 0}</style></head><body>")
        append("<h1>").append(escape(title)).append("</h1>")
        paragraphs.forEach {
            it.heading?.let { heading -> append("<h2>").append(escape(heading)).append("</h2>") }
            append("<p>").append(escape(it.text)).append("</p>")
        }
        append("</body></html>")
    }

    private fun escape(value: String) = value.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
        .replace("\"", "&quot;").replace("'", "&#39;")
}
