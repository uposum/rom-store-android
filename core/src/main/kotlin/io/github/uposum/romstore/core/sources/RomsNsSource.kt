package io.github.uposum.romstore.core.sources

import io.github.uposum.romstore.core.model.RomEntry
import io.github.uposum.romstore.core.model.RomFile
import io.github.uposum.romstore.core.model.extractRegion
import io.github.uposum.romstore.core.net.FileHosts
import io.github.uposum.romstore.core.net.Html
import io.github.uposum.romstore.core.net.HttpClient
import io.github.uposum.romstore.core.net.HttpError
import io.github.uposum.romstore.core.net.LinkCheck
import io.github.uposum.romstore.core.net.findAllFast
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import java.net.URLDecoder

/**
 * ROMsNS: Switch games, each post with direct links to its files (the base
 * game, an update, DLC) on the site's own file server, no host in between.
 *
 *     <address>/?s=<words>           search (WordPress), /page/N/?s= for more
 *     <address>/page/N/              the newest posts (the catalogue)
 *     <address>/<slug>/              a game's post: "Download NSP File",
 *                                    "Download Update File", "Download DLC File"
 *
 * The posts' pictures are wide banners, never covers.
 */
open class RomsNsSource(http: HttpClient, options: SourceOptions) : Source(http, options) {
    override val supportsBrowse: Boolean = true

    override fun browseSystems(): Set<String> = setOf("switch")

    override suspend fun search(query: String, limit: Int, page: Int): List<RomEntry> {
        val url = if (page > 1) "$base/page/$page/?s=${Html.quotePlus(query)}" else "$base/?s=${Html.quotePlus(query)}"
        val html = http.getText(url)
        lastPageCount = PAGE.findAllFast(html).mapNotNull { it.groupValues[1].toIntOrNull() }.maxOrNull() ?: 1
        return parseArticles(html).take(limit)
    }

    override suspend fun browse(system: String, limit: Int): List<RomEntry> {
        if (system != "switch") return emptyList()
        return pagedCatalogue({ n -> if (n == 1) "$base/" else "$base/page/$n/" }, limit, maxPages = 8) { parseArticles(it) }
    }

    open fun parseArticles(html: String): List<RomEntry> {
        val entries = mutableListOf<RomEntry>()
        for (m in ARTICLE.findAllFast(html)) {
            val url = Html.unescape(m.groupValues[1])
            if (hostOf(url) != hostOf(base) || entries.any { it.url == url }) continue
            val title = SwitchRomsSource.cleanTitle(Html.unescape(Html.stripTags(m.groupValues[2])))
            if (title.isBlank()) continue
            entries += RomEntry(
                source = id, sourceId = url.trimEnd('/').substringAfterLast('/'), title = title, system = "switch", url = url,
                region = extractRegion(title), rank = entries.size,
            )
        }
        return entries
    }

    override suspend fun resolve(entry: RomEntry): List<RomFile> {
        val files = parseFiles(http.getText(entry.url), entry)
        // A post whose link has expired or whose file is gone offers nothing (and says so).
        val alive = files.filterNot { LinkCheck.expired(it.url) }
        if (files.isNotEmpty() && alive.isEmpty()) throw HttpError(LinkCheck.expiredMessage(files.first().url), 410, files.first().url, retry = false)
        // Sizes from the file server (the post does not give them).
        return coroutineScope {
            alive.map { f -> async { if (FileHosts.needsBrowser(f.url)) f else f.copy(size = remoteSize(f.url, entry.url)) } }.awaitAll()
        }
    }

    fun parseFiles(html: String, entry: RomEntry): List<RomFile> {
        val files = mutableListOf<RomFile>()
        for (m in LINK.findAllFast(html)) {
            val url = Html.unescape(m.groupValues[1]).replace("&amp;", "&")
            if (files.any { it.url == url }) continue
            val text = Html.collapseWs(Html.unescape(Html.stripTags(m.groupValues[2]))).replace(Regex("""[^\p{L}\p{N}\s'’/&+().-]"""), "").trim()
            // A direct file, or (a few posts) a file host's page, which opens in the browser.
            val name = filenameOf(url) ?: if (FileHosts.needsBrowser(url) || FileHosts.resolvesLate(url)) {
                val what = when {
                    Regex("""\bdlc""", RegexOption.IGNORE_CASE).containsMatchIn(text) -> " DLC"
                    Regex("""\bupdate""", RegexOption.IGNORE_CASE).containsMatchIn(text) -> " Update"
                    else -> ""
                }
                Html.safeFilename(entry.title + what, "game") + ".nsp"
            } else continue
            files += RomFile(
                id = "${entry.sourceId}-${files.size}",
                filename = name,
                url = url,
                region = entry.region,
                label = text.removePrefix("Download").trim().ifEmpty { null },
                sourceUrl = entry.url,
            )
        }
        return files
    }

    private suspend fun remoteSize(url: String, referer: String): Long? = try {
        val r = http.request(url, "HEAD", headers = mapOf("Referer" to referer), maxBytes = 1024, retries = 1)
        r.header("content-length").toLongOrNull()
    } catch (e: kotlinx.coroutines.CancellationException) {
        throw e
    } catch (_: Exception) {
        null
    }

    companion object {
        private val ARTICLE = Regex("""<h2 class="entry-title"[^>]*>\s*<a href="([^"]+)"[^>]*>(.*?)</a>""", RegexOption.DOT_MATCHES_ALL)
        private val PAGE = Regex("""/page/(\d+)/""")
        private val LINK = Regex("""<a[^>]+href="(https?://[^"]+)"[^>]*>(.*?)</a>""", RegexOption.DOT_MATCHES_ALL)
        private val GAME_FILE = Regex("""\.(nsp|xci|nsz|xcz|zip|rar|7z)$""", RegexOption.IGNORE_CASE)

        /** The file a link serves: its `filename=` when given, else the last part of its path; null for pages. */
        fun filenameOf(url: String): String? {
            val param = url.substringAfter('?', "").split('&').firstOrNull { it.startsWith("filename=") }?.substringAfter('=')
            val raw = param ?: url.substringBefore('?').substringAfterLast('/')
            val name = runCatching { URLDecoder.decode(raw, "UTF-8") }.getOrNull()?.trim() ?: return null
            if (!GAME_FILE.containsMatchIn(name.substringBefore('?'))) return null
            // The site's own tags around the name ("[ROMsNS] …", "… ROMSNS.COM").
            return name.replace(Regex("""^\[[^\]]*]\s*"""), "").replace(Regex("""\s+ROMSNS\.COM(?=\.\w+$)""", RegexOption.IGNORE_CASE), "")
        }
    }
}
