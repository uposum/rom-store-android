package io.github.uposum.romstore.core.net

import kotlinx.coroutines.delay
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * File hosts that catalogue sites link to instead of serving files
 * themselves. Each is handled the way its own page works for a visitor:
 *
 * - 1fichier: the page counts down (about a minute), then a form hands out a
 *   one-time link. A guest gets one download every so often; when the host
 *   says to wait, that is reported, never worked around. The link is fetched
 *   when the download starts (`resolvesLate`), so a retry gets a fresh one.
 * - DataDock: its page asks its own API for the file's details, then for a
 *   one-time token, and the download address with that token redirects to the
 *   file (no wait, no captcha). Fetched as the download starts, like 1fichier.
 * - megaup, buzzheavier, send.now, vikingfile, datanodes, frdl and the like
 *   put a Cloudflare check or a captcha in front of the file: only a browser
 *   gets it (`needsBrowser`), so the app offers the site's page instead.
 * - share.zip: a 5-second wait, then a proof-of-work captcha (Cap) before every
 *   download. The app never solves it; its page works in the in-app browser
 *   (`inAppBrowser`), where the visitor does, and the file it then opens is saved
 *   like any other. The file's name and size are public (`shareZip`).
 */
object FileHosts {
    private val BROWSER_ONLY = listOf(
        "megaup.net", "buzzheavier.com", "send.now", "vikingfile.com", "vik1ngfile.site",
        "datanodes.to", "frdl.to", "freedlink", "mediafire.com", "gofile.io", "qiwi.gg",
        "ouo.io", "ouo.press", "shrinkme", "mega.nz", "drive.google.com", "uptobox", "rapidgator",
        "nitroflare", "katfile", "ddownload", "filecrypt", "share.zip",
    )

    /** Browser-only hosts whose page works in the in-app browser (the file lands in the ROM folder). */
    private val IN_APP_BROWSER = listOf("share.zip")

    private val HOST = Regex("""^[a-zA-Z][a-zA-Z0-9+.-]*://(?:[^/?#@]*@)?([^/?#:]+)""")

    /** The link's host without "www." (links carry "[", "]" and spaces that java.net.URI rejects). */
    fun host(url: String): String = HOST.find(url.trim())?.groupValues?.get(1)?.lowercase()?.removePrefix("www.") ?: ""

    /** A readable name for the host ("1fichier", "Megaup"). */
    fun label(url: String): String {
        val h = host(url)
        return when {
            h.endsWith("1fichier.com") -> "1fichier"
            isDataDock(h) -> "DataDock"
            isShareZip(h) -> "share.zip"
            h.isEmpty() -> "link"
            else -> h.substringBeforeLast('.').substringAfterLast('.').replaceFirstChar { it.uppercase() }
        }
    }

    fun needsBrowser(url: String): Boolean {
        val h = host(url)
        return BROWSER_ONLY.any { h == it || h.endsWith(".$it") || it in h }
    }

    /** A browser-only host whose own page the in-app browser can go through (no device browser needed). */
    fun inAppBrowser(url: String): Boolean {
        val h = host(url)
        return IN_APP_BROWSER.any { h == it || h.endsWith(".$it") }
    }

    private fun isShareZip(host: String) = host == "share.zip" || host.endsWith(".share.zip")

    fun resolvesLate(url: String): Boolean = host(url).let { it.endsWith("1fichier.com") || isDataDock(it) }

    private fun isDataDock(host: String) = host.startsWith("datadock") && !host.endsWith("workers.dev")

    /** A guest limit makes every link of this host precious (the speed test must not spend one). */
    fun limitsGuests(url: String): Boolean = host(url).endsWith("1fichier.com")

    /** The host can be downloaded from in the app (directly or after its wait). */
    fun inApp(url: String): Boolean = !needsBrowser(url)

    fun browserMessage(url: String): String =
        if (inAppBrowser(url)) "${label(url)} asks for a quick check (a captcha) before each download; finish it on its page"
        else "${label(url)} asks for a browser check (Cloudflare or a captcha); get this file from the site in a browser"

    private val SHARE_ZIP_ID = Regex("""share\.zip/file/([0-9a-fA-F-]{36})""")

    /**
     * A share.zip file's name (with its extension) and size, from the public
     * details its own page shows; null for a protected or private share, or
     * when the host does not answer. Never touches the download itself.
     */
    suspend fun shareZip(http: HttpClient, url: String): Pair<String, Long?>? {
        val id = SHARE_ZIP_ID.find(url)?.groupValues?.get(1) ?: return null
        val text = runCatching {
            http.request("https://api.share.zip/api/v1/public/files/$id", headers = mapOf("Accept" to "application/json"), polite = false, retries = 1).text
        }.getOrNull() ?: return null
        val obj = runCatching { Json.parseToJsonElement(text) as? JsonObject }.getOrNull() ?: return null
        fun str(key: String) = (obj[key] as? JsonPrimitive)?.takeIf { it.isString }?.content
        if (str("kind") == "PRIVATE" || (obj["protected"] as? JsonPrimitive)?.content == "true") return null
        val name = str("name")?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        val ext = str("extension")?.trim()?.trimStart('.')?.lowercase()
        val size = (obj["sizeBytes"] as? JsonPrimitive)?.content?.toLongOrNull()
        val full = if (ext.isNullOrEmpty() || name.endsWith(".$ext", ignoreCase = true)) name else "$name.$ext"
        return full to size
    }

    /**
     * The link that serves the bytes, fetched now (it works once).
     * `note` reports what is happening ("1fichier: 42 s").
     */
    private val DD_FILENAME = Regex(""""filename"\\s*:\\s*"([^"]+)"""")

    /** The file's own name, when the host says it (DataDock); null otherwise. */
    suspend fun fileName(http: HttpClient, url: String): String? {
        if (!isDataDock(host(url))) return null
        val origin = url.substringBefore("://") + "://" + url.substringAfter("://").substringBefore('/')
        val id = DATADOCK_ID.find(url)?.groupValues?.get(1) ?: return null
        val info = runCatching { http.request("$origin/api/f/$id", headers = mapOf("Referer" to "$origin/f/$id"), polite = false, retries = 1).text }.getOrNull() ?: return null
        return DD_FILENAME.find(info)?.groupValues?.get(1)?.let(Html::unescape)?.trim()
    }

    suspend fun resolve(http: HttpClient, url: String, note: (String) -> Unit = {}): String {
        if (!resolvesLate(url)) return url
        if (isDataDock(host(url))) return dataDock(http, url, note)
        return oneFichier(http, url, note)
    }

    private val WAIT_MINUTES = Regex("""must wait\s+(\d+)\s+minutes""", RegexOption.IGNORE_CASE)
    private val COUNTDOWN = Regex("""var\s+ct\s*=\s*(\d+)""")
    private val ADZ = Regex("""name="adz"\s+value="([^"]*)"""")
    private val LINK = Regex("""https://[a-z0-9-]+\.1fichier\.com/[A-Za-z0-9_-]{6,}""")

    private val DATADOCK_ID = Regex("""/f/([A-Za-z0-9_-]+)""")
    private val TOKEN = Regex(""""token"\s*:\s*"([^"]+)"""")

    private suspend fun dataDock(http: HttpClient, link: String, note: (String) -> Unit): String {
        val origin = link.substringBefore("://") + "://" + link.substringAfter("://").substringBefore('/')
        val id = DATADOCK_ID.find(link)?.groupValues?.get(1)
            ?: throw HttpError("Not a DataDock file link", 400, link, retry = false)
        val headers = mapOf("Referer" to "$origin/f/$id", "Accept" to "application/json")
        note("Asking DataDock for the file…")
        val info = try {
            http.request("$origin/api/f/$id", headers = headers, polite = false, retries = 1).text
        } catch (e: HttpError) {
            if (e.status == 404 || e.status == 410) throw HttpError("DataDock no longer has this file", 404, link, retry = false)
            throw e
        }
        if ("\"share_id\"" !in info) throw HttpError("DataDock did not describe this file", 502, link, retry = false)
        val token = TOKEN.find(http.request("$origin/api/f/$id/token", "POST", ByteArray(0), headers, polite = false, retries = 1).text)
            ?.groupValues?.get(1) ?: throw HttpError("DataDock did not hand out a download token (its daily limit may be reached)", 429, link, retry = false)
        val download = "$origin/api/f/$id/download?token=$token"
        // The address redirects to the file on DataDock's CDN; ask without following so the token is not spent twice.
        val answer = http.request(download, headers = headers, allowRedirects = false, maxBytes = 4096, polite = false, retries = 0)
        val location = answer.header("location")
        if (answer.status in 300..399 && location.isNotEmpty()) return if (location.startsWith("http")) location else origin + location
        // No redirect: the address itself serves the file; a fresh token for the real download.
        val again = TOKEN.find(http.request("$origin/api/f/$id/token", "POST", ByteArray(0), headers, polite = false, retries = 1).text)
            ?.groupValues?.get(1) ?: throw HttpError("DataDock did not hand out a download token", 429, link, retry = false)
        return "$origin/api/f/$id/download?token=$again"
    }

    private suspend fun oneFichier(http: HttpClient, link: String, note: (String) -> Unit): String {
        // "?<file id>&af=<uploader>": with the extra parameter the host answers a page that only sets a cookie.
        val url = link.replace("&amp;", "&").substringBefore('&')
        val page = http.request(url, polite = false).text
        WAIT_MINUTES.find(page)?.let {
            throw HttpError(
                "1fichier lets a guest download one file at a time and then asks to wait ${it.groupValues[1]} minutes; try later or another host",
                429, url, retry = false,
            )
        }
        if ("adz" !in page) throw HttpError("1fichier did not offer this file (it may have been removed)", 404, url, retry = false)
        val adz = ADZ.find(page)?.groupValues?.get(1) ?: ""
        val seconds = (COUNTDOWN.find(page)?.groupValues?.get(1)?.toIntOrNull() ?: 60).coerceIn(0, 180)
        for (left in seconds downTo 1) {
            note("Waiting for 1fichier… $left s")
            delay(1000)
        }
        note("Starting…")
        val answer = http.postForm(url, mapOf("adz" to adz), headers = mapOf("Referer" to url)).text
        WAIT_MINUTES.find(answer)?.let {
            throw HttpError("1fichier asks to wait ${it.groupValues[1]} minutes before the next guest download", 429, url, retry = false)
        }
        return LINK.findAllFast(answer).map { it.value }.firstOrNull { !it.startsWith("https://img.") }
            ?: throw HttpError("1fichier did not hand out the file", 502, url, retry = false)
    }
}
