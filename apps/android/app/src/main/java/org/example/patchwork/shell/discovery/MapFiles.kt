package org.example.patchwork.shell.discovery

import okhttp3.CookieJar
import okhttp3.HttpUrl
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody

/** Where the site keeps the base map and the boundary files today. An installed app outlives both names. */
data class MapFiles(val archive: HttpUrl, val boundaries: HttpUrl) {
    /** `states`, or `17-county` and `17-zip` for one state. */
    fun boundary(file: String): HttpUrl = boundaries.newBuilder().addPathSegment("$file.json").build()

    companion object {
        /** Reads `/map-files.json` from the web app's own site and accepts only paths on that site. */
        fun load(webOrigin: String): MapFiles {
            val api = PublicApi(webOrigin)
            val json = api.get(api.url("/map-files.json").build())
            fun file(key: String): HttpUrl {
                val path = json.opt(key) as? String ?: throw DiscoveryFailure("INVALID_RESPONSE")
                // One leading slash: `//host/file` and `https://host/file` are addresses of other sites.
                if (!Regex("(/[A-Za-z0-9_-][A-Za-z0-9._-]*)+").matches(path)) throw DiscoveryFailure("INVALID_RESPONSE")
                return api.url(path).build()
            }
            return MapFiles(file("archive"), file("boundaries"))
        }
    }
}

/**
 * The map SDK's only way to the network. It sends no cookies and no details of the phone, follows no redirect,
 * and reads only [files]. [result] hears whether each file could be read.
 */
internal fun mapClient(files: MapFiles, result: (file: HttpUrl, read: Boolean) -> Unit) = OkHttpClient.Builder()
    .cookieJar(CookieJar.NO_COOKIES).followRedirects(false).followSslRedirects(false)
    .addInterceptor(Interceptor { chain ->
        val url = chain.request().url
        val archive = url == files.archive
        val boundary = url.newBuilder().removePathSegment(url.pathSize - 1).build() == files.boundaries
        if (!archive && !boundary) return@Interceptor refused(chain)
        val response = try {
            chain.proceed(chain.request().newBuilder().removeHeader("User-Agent").build())
        } catch (failure: Exception) {
            if (!chain.call().isCanceled()) result(url, false)
            throw failure
        }
        // A server that ignores ranges would send the whole country, and the SDK would download all of it.
        val read = response.code == 304 || response.code == if (archive) 206 else 200
        result(url, read)
        if (archive && response.isSuccessful && !read) response.use { refused(chain) } else response
    }).build()

private fun refused(chain: Interceptor.Chain) = Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1)
    .code(404).message("Refused").body("".toResponseBody()).build()
