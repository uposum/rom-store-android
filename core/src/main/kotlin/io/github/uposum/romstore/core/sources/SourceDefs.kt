package io.github.uposum.romstore.core.sources

import io.github.uposum.romstore.core.net.HttpClient

/**
 * Every site the app has a reader for. The app ships no addresses: the user
 * enters where each site is (Settings → Sources), and a source without an
 * address is never asked.
 */
object SourceDefs {
    class Def(
        val id: String,
        val label: String,
        /** The reader's own site, used by the live self-test only. */
        val homepage: String,
        val supportsBrowse: Boolean,
        val create: (HttpClient, SourceOptions) -> Source,
    )

    val ALL: List<Def> = listOf(
        Def("romspedia", "Romspedia", "https://www.romspedia.com", true) { h, o -> RomspediaSource(h, o) },
        Def("retrostic", "Retrostic", "https://www.retrostic.com", true) { h, o -> RetrosticSource(h, o) },
        Def("romsdl", "RomsDL", "https://romsdl.com", true) { h, o -> RetrosticSource(h, o) },
        Def("romsfun", "RomsFun", "https://romsfun.com", true) { h, o -> RomsFunSource(h, o) },
        Def("myabandonware", "My Abandonware", "https://www.myabandonware.com", false) { h, o -> MyAbandonwareSource(h, o) },
        Def("homebrewhub", "Homebrew Hub", "https://hh3.gbdev.io", true) { h, o -> HomebrewHubSource(h, o) },
        Def("romsns", "ROMsNS", "https://romsns.net", true) { h, o -> RomsNsSource(h, o) },
        Def("nswitchroms", "Nswitchroms", "https://nswitchroms.net", true) { h, o -> NSwitchRomsSource(h, o) },
        Def("archiveorg", "Internet Archive", "https://archive.org", false) { h, o -> ArchiveOrgSource(h, o) },
    )

    /*
     * Readers kept but not offered (Nov 2026):
     * - SwitchRomsSource: nintendo-switch-roms.com no longer resolves; ROMsNS (same
     *   file server) took its place. Its parser and cleanTitle() are still used and tested.
     * - SwitchsRomSource (app.switchsrom.com, files on DataDock): the site answers the
     *   app's requests with HTTP 429 while serving browsers. Add its Def back if that ends;
     *   the app is never disguised as a browser to get in.
     *
     * Looked at and left out (Nov 2026): yuumijungle.com (each file behind a "keep this
     * page visible" ad countdown, 3 downloads per 12 hours, pop-up ad networks).
     */

    /** A site that blocks the app's own requests but serves a real browser: browsed in-app, not searched. */
    data class BrowseSite(val id: String, val label: String, val homepage: String, val system: String)

    val BROWSE_SITES: List<BrowseSite> = listOf(
        BrowseSite("switchsrom", "Switch ROMs", "https://app.switchsrom.com", "switch"),
    )

    fun browseSite(id: String): BrowseSite? = BROWSE_SITES.firstOrNull { it.id == id }

    val IDS: List<String> = ALL.map { it.id }

    /**
     * Sources whose own pictures are flat front covers, usable when nothing
     * better is found. The others are never covers: RomsFun's are 3D case
     * renders, Retrostic's and RomsDL's wide thumbnails, Switch ROMs', ROMsNS' and Nswitchroms' banners, the Internet Archive has none.
     */
    private val FLAT_COVERS = setOf("romspedia", "myabandonware", "homebrewhub", "switchsrom")

    fun flatCovers(id: String): Boolean = id in FLAT_COVERS

    /** Hosts of those pictures, for covers saved before they were left out (shelves, downloads). */
    private val NOT_COVER_HOSTS = listOf("romsfun.com", "retrostic.com", "romsdl.com", "nintendo-switch-roms.com", "blogger.googleusercontent.com", "bp.blogspot.com")

    fun notACover(url: String): Boolean {
        val host = url.substringAfter("://").substringBefore('/').lowercase()
        return NOT_COVER_HOSTS.any { host == it || host.endsWith(".$it") }
    }

    fun get(id: String): Def? = ALL.firstOrNull { it.id == id }

    fun label(id: String): String = get(id)?.label ?: id

    /** "example.com/" -> "https://example.com"; blank stays blank. */
    fun normalizeAddress(value: String?): String {
        var v = (value ?: "").trim()
        if (v.isEmpty()) return ""
        if ("://" !in v) v = "https://$v"
        return v.trimEnd('/')
    }

    /** What a pasted list of addresses gives: the readers it sets up, and what has no reader. */
    data class Import(val matched: Map<String, String>, val unknown: List<String>)

    /**
     * Addresses pasted in any form — "https://romsns.net/", "www.retrostic.com",
     * "app.switchsrom.com/roms/" — one per line or separated by spaces or
     * commas, matched to a reader by host (with or without "www.", or a
     * subdomain of the reader's site). Each reader gets the site's root.
     */
    fun parseAddresses(text: String): Import {
        val matched = LinkedHashMap<String, String>()
        val unknown = mutableListOf<String>()
        for (raw in text.split(Regex("""[\s,;]+"""))) {
            val token = raw.trim().trim('<', '>', '"', '\'', '(', ')')
            if (token.isEmpty() || !token.contains('.')) continue
            val url = if ("://" in token) token else "https://$token"
            val scheme = url.substringBefore("://").lowercase()
            val host = url.substringAfter("://").substringBefore('/').substringBefore('?').substringBefore('#').lowercase()
            if (host.isEmpty() || '.' !in host) continue
            val bare = host.removePrefix("www.")
            val def = ALL.firstOrNull { d ->
                val own = d.homepage.substringAfter("://").substringBefore('/').lowercase().removePrefix("www.")
                bare == own || bare.endsWith(".$own") || own.endsWith(".$bare")
            }
            if (def == null) { if (bare !in unknown) unknown += bare; continue }
            matched.putIfAbsent(def.id, "${if (scheme == "http") "http" else "https"}://$host")
        }
        return Import(matched, unknown)
    }

    fun build(id: String, http: HttpClient, address: String): Source? {
        val def = get(id) ?: return null
        val base = normalizeAddress(address).ifEmpty { return null }
        return def.create(http, SourceOptions(id, def.label, base))
    }
}
