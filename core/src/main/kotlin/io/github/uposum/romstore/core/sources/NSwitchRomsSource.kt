package io.github.uposum.romstore.core.sources

import io.github.uposum.romstore.core.model.Content
import io.github.uposum.romstore.core.model.ContentKind
import io.github.uposum.romstore.core.model.RomEntry
import io.github.uposum.romstore.core.model.RomFile
import io.github.uposum.romstore.core.model.extractRegion
import io.github.uposum.romstore.core.net.FileHosts
import io.github.uposum.romstore.core.net.Html
import io.github.uposum.romstore.core.net.HttpClient
import io.github.uposum.romstore.core.net.findAllFast
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope

/**
 * Nswitchroms: Switch games. Most posts link straight to the same file server
 * as ROMsNS (berkasdrive); some to file hosts: share.zip (a captcha, gone
 * through in the in-app browser) or vikingfile (the device's browser).
 *
 *     <address>/?s=<words>                       search, /page/N/?s= for more
 *     <address>/category/switch-roms/page/N/     the catalogue
 *     <address>/<slug>/                          a game's post: "⇩ Download ROM",
 *                                                "⇩ Download Update", "⇩ Base NSP : (2.9GB)"
 *
 * The post pages are read like ROMsNS' (same kind of links). The pictures are
 * wide banners, never covers.
 */
class NSwitchRomsSource(http: HttpClient, options: SourceOptions) : RomsNsSource(http, options) {
    override suspend fun browse(system: String, limit: Int): List<RomEntry> {
        if (system != "switch") return emptyList()
        return pagedCatalogue(
            { n -> if (n == 1) "$base/category/switch-roms/" else "$base/category/switch-roms/page/$n/" },
            limit, maxPages = 8,
        ) { parseArticles(it) }
    }

    override fun parseArticles(html: String): List<RomEntry> {
        val entries = mutableListOf<RomEntry>()
        for (m in CARD.findAllFast(html)) {
            val url = Html.unescape(m.groupValues[1])
            if (hostOf(url) != hostOf(base) || entries.any { it.url == url }) continue
            val title = cleanTitle(Html.unescape(Html.stripTags(m.groupValues[2])))
            if (title.isBlank()) continue
            entries += RomEntry(
                source = id, sourceId = url.trimEnd('/').substringAfterLast('/'), title = title, system = "switch", url = url,
                region = extractRegion(title), rank = entries.size,
            )
        }
        return entries
    }

    override suspend fun resolve(entry: RomEntry): List<RomFile> {
        val files = super.resolve(entry)
        // share.zip's link only says ".nsp"; the host's public details name the file and give its size.
        val named = coroutineScope {
            files.map { f ->
                async {
                    if (!FileHosts.inAppBrowser(f.url)) return@async f
                    val (name, size) = FileHosts.shareZip(http, f.url) ?: return@async f
                    f.copy(filename = Html.safeFilename(name, f.filename), size = size ?: f.size)
                }
            }.awaitAll()
        }
        return named.map { f -> markUpdate(f, named, entry.title) }
    }

    companion object {
        private val CARD = Regex(
            """<a class="bypass-cat-card" href="([^"]+)"[^>]*>\s*<h2 class="bypass-cat-card-title">(.*?)</h2>""",
            RegexOption.DOT_MATCHES_ALL,
        )

        /** "… Switch NSP XCI Guide – Files", "… NSP XCI File Details and Specs": the article's tail after the formats. */
        private val TAIL = Regex("""\b(NSP|XCI|ROMs?)\s+(?:Guide|File\s+Details|Details|Specs)\b.*$""", RegexOption.IGNORE_CASE)

        /** A game's name without the site's words around it ("Download …", "Switch NSP XCI", "Guide", "+ Update"). */
        fun cleanTitle(title: String): String = SwitchRomsSource.cleanTitle(TAIL.replace(Html.collapseWs(title), "$1"))

        /**
         * share.zip names an update like its game ("Super Mario Bros Wonder v1.2.0", 147 MB, next to
         * the 7.7 GB game). A versioned .nsp from that host, much smaller than the post's largest file,
         * is the update: labelled so, it goes where updates go.
         */
        fun markUpdate(file: RomFile, all: List<RomFile>, title: String): RomFile {
            if (!FileHosts.inAppBrowser(file.url) || !file.filename.endsWith(".nsp", ignoreCase = true)) return file
            val size = file.size ?: return file
            val largest = all.maxOfOrNull { it.size ?: 0L } ?: 0L
            if (size <= 0 || largest < size * 5) return file
            val info = Content.classifyFile(file.filename, file.label, title)
            if (info.kind != ContentKind.BASE || !info.includesUpdate) return file
            return file.copy(label = "Update" + (info.version?.let { " v$it" } ?: ""))
        }
    }
}
