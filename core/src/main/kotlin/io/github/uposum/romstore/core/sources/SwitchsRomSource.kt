package io.github.uposum.romstore.core.sources

import io.github.uposum.romstore.core.model.RomEntry
import io.github.uposum.romstore.core.model.RomFile
import io.github.uposum.romstore.core.model.extractRegion
import io.github.uposum.romstore.core.net.Html
import io.github.uposum.romstore.core.net.HttpClient
import io.github.uposum.romstore.core.net.HttpError
import io.github.uposum.romstore.core.net.findAllFast

/**
 * Switch ROMs (switchsrom): Switch games with every file listed on the
 * game's page — "Base Game 7.01 GB", "v3.0.4 4.7 GB", "DLC Booster Course
 * Pass 120 KB" — each behind a short countdown page whose button is a
 * DataDock link (`FileHosts`: a token, then the file, no captcha).
 *
 *     <address>/?s=<words>                 search
 *     <address>/roms/?paged=N              the catalogue, 24 games a page
 *     <address>/<slug>/                    a game's page with its files
 *     <address>/download/<slug>/<n>/       the countdown page of one file
 *
 * The catalogue's pictures are flat front covers (300x490).
 */
class SwitchsRomSource(http: HttpClient, options: SourceOptions) : Source(http, options) {
    override val supportsBrowse: Boolean = true

    override fun browseSystems(): Set<String> = setOf("switch")

    override suspend fun search(query: String, limit: Int, page: Int): List<RomEntry> {
        val url = if (page > 1) "$base/page/$page/?s=${Html.quotePlus(query)}" else "$base/?s=${Html.quotePlus(query)}"
        val html = http.getText(url)
        lastPageCount = PAGE.findAllFast(html).mapNotNull { it.groupValues[1].toIntOrNull() }.maxOrNull() ?: 1
        return parseResults(html).take(limit)
    }

    override suspend fun browse(system: String, limit: Int): List<RomEntry> {
        if (system != "switch") return emptyList()
        return pagedCatalogue({ n -> if (n == 1) "$base/roms/" else "$base/roms/?paged=$n" }, limit, maxPages = 10) { parseCards(it) }
    }

    /** Search results: title, link, a small cover and the size. */
    fun parseResults(html: String): List<RomEntry> {
        val entries = mutableListOf<RomEntry>()
        for (m in RESULT.findAllFast(html)) {
            val block = m.value
            val link = RESULT_LINK.find(block) ?: continue
            val url = Html.unescape(link.groupValues[1])
            val title = SwitchRomsSource.cleanTitle(Html.unescape(Html.stripTags(link.groupValues[2])))
            if (title.isBlank() || entries.any { it.url == url }) continue
            // "…-150x150.webp" is a square crop of the cover; the file without it is the whole cover.
            val cover = IMG.find(block)?.groupValues?.get(1)?.let { THUMB_SIZE.replace(it, "") }
            entries += entry(url, title, cover, SIZE_CHIP.find(block)?.groupValues?.get(1), entries.size)
        }
        return entries
    }

    /** Catalogue cards. */
    fun parseCards(html: String): List<RomEntry> {
        val entries = mutableListOf<RomEntry>()
        for (m in CARD.findAllFast(html)) {
            val block = m.groupValues[1]
            val url = HREF.find(block)?.groupValues?.get(1)?.let(Html::unescape) ?: continue
            val title = CARD_TITLE.find(block)?.groupValues?.get(1)?.let { SwitchRomsSource.cleanTitle(Html.unescape(Html.stripTags(it))) } ?: continue
            if (title.isBlank() || entries.any { it.url == url }) continue
            entries += entry(url, title, IMG.find(block)?.groupValues?.get(1), CARD_SIZE.find(block)?.groupValues?.get(1), entries.size)
        }
        return entries
    }

    private fun entry(url: String, rawTitle: String, cover: String?, size: String?, rank: Int): RomEntry {
        // "Minecraft Dungeons II Nintendo Switch 2", "… switch v3.0.5": the game, without the console and version.
        val title = rawTitle.replace(Regex("""\s+(?:nintendo\s+)?switch(?:\s+2)?\b.*$""", RegexOption.IGNORE_CASE), "")
            .replace(Regex("""\s+v\d+(?:\.\d+)+.*$""", RegexOption.IGNORE_CASE), "").trim().ifEmpty { rawTitle }
        return RomEntry(
            source = id, sourceId = url.trimEnd('/').substringAfterLast('/'), title = title, system = "switch", url = url,
            cover = cover, coverFull = cover, size = size?.let(::parseSize), region = extractRegion(rawTitle), rank = rank,
        )
    }

    /** The files on a game's page; each link is its countdown page, read when the download starts. */
    override suspend fun resolve(entry: RomEntry): List<RomFile> = parseFiles(http.getText(entry.url), entry)

    fun parseFiles(html: String, entry: RomEntry): List<RomFile> {
        val files = mutableListOf<RomFile>()
        for (m in DL_BUTTON.findAllFast(html)) {
            val url = Html.unescape(m.groupValues[1])
            if (files.any { it.url == url }) continue
            val label = Html.collapseWs(Html.unescape(m.groupValues[2])).ifEmpty { "File" }
            val size = parseSize(m.groupValues[3])
            files += RomFile(
                id = "${entry.sourceId}-${files.size}",
                filename = fileName(entry.title, label),
                url = url,
                size = size,
                label = label,
                sourceUrl = entry.url,
            )
        }
        return files
    }

    /** The countdown page holds the file host's link in its (hidden) button. */
    override suspend fun resolveDownload(file: RomFile): String {
        if (!file.url.contains("/download/")) return file.url
        val page = http.getText(file.url, headers = mapOf("Referer" to (file.sourceUrl ?: base)))
        return COUNTDOWN_LINK.find(page)?.groupValues?.get(1)?.let(Html::unescape)
            ?: throw HttpError("The download page did not offer a link", 502, file.url, retry = false)
    }

    companion object {
        private val S = RegexOption.DOT_MATCHES_ALL
        private val I = RegexOption.IGNORE_CASE
        private val PAGE = Regex("""/page/(\d+)/""")
        private val RESULT = Regex("""<div class="srp-result">.*?</h3>.*?srp-result__chips.*?</div>""", S)
        private val RESULT_LINK = Regex("""<h3 class="srp-result__title">\s*<a href="([^"]+)">(.*?)</a>""", S)
        private val SIZE_CHIP = Regex("""<span class="srp-result__chip">\s*([\d.]+\s*[KMGT]B)\s*</span>""", I)
        private val CARD = Regex("""<article class="rom-card">(.*?)</article>""", S)
        private val HREF = Regex("""<a href="([^"]+)" class="rom-card__link"""")
        private val CARD_TITLE = Regex("""<h3 class="rom-card__title">(.*?)</h3>""", S)
        private val CARD_SIZE = Regex("""<span class="rom-card__size">\s*([^<]+?)\s*</span>""")
        private val IMG = Regex("""<img[^>]+src="([^"]+)"""")
        private val THUMB_SIZE = Regex("""-\d+x\d+(?=\.\w+$)""")
        private val DL_BUTTON = Regex(
            """<a href="([^"]+/download/[^"]+)" class="rom-dl-btn">.*?<span class="rom-dl-btn__label">(.*?)</span>\s*<span class="rom-dl-btn__size">(.*?)</span>""",
            S,
        )
        private val COUNTDOWN_LINK = Regex("""<a href="([^"]+)"[^>]*id="rdl-btn"""")

        fun parseSize(text: String): Long? {
            val m = Regex("""([\d.]+)\s*([KMGT]?B)""", I).find(text) ?: return null
            val n = m.groupValues[1].toDoubleOrNull() ?: return null
            val mult = when (m.groupValues[2].uppercase()) { "KB" -> 1L shl 10; "MB" -> 1L shl 20; "GB" -> 1L shl 30; "TB" -> 1L shl 40; else -> 1L }
            return (n * mult).toLong()
        }

        /** A name that says what the file is: "Game.nsp", "Game Update v3.0.4.nsp", "Game DLC Booster Course Pass.nsp". */
        fun fileName(title: String, label: String): String {
            val what = when {
                label.equals("base game", true) || label.equals("base", true) -> ""
                Regex("""^v?\d+(\.\d+)+""").containsMatchIn(label.trim()) -> " Update ${label.trim()}"
                else -> " " + label.trim()
            }
            val ext = if (Regex("""\bxci\b""", I).containsMatchIn(label)) ".xci" else ".nsp"
            return Html.safeFilename("$title$what", "game") + ext
        }
    }
}
