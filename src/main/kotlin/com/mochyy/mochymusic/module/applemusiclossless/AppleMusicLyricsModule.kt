package com.mochyy.mochymusic.module.applemusiclossless

import com.mochyy.mochymusic.module.FieldKind
import com.mochyy.mochymusic.module.HttpRequest
import com.mochyy.mochymusic.module.LyricsModule
import com.mochyy.mochymusic.module.ModuleArt
import com.mochyy.mochymusic.module.ModuleFeature
import com.mochyy.mochymusic.module.ModuleField
import com.mochyy.mochymusic.module.ModuleFields
import com.mochyy.mochymusic.module.ModuleHost
import com.mochyy.mochymusic.module.ModuleIdentity
import com.mochyy.mochymusic.module.ModuleInfo
import com.mochyy.mochymusic.module.TrackQuery
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.net.URLEncoder
import java.util.Locale

/**
 * Apple Music Lyrics module for Mochy Music.
 * Priority:
 * 1. Syllable-synced lyrics (Enhanced LRC with word timestamps)
 * 2. Line-synced lyrics (Standard LRC)
 * 3. Plain lyrics
 */
class AppleMusicLyricsModule : LyricsModule, ModuleFields, ModuleIdentity, ModuleArt {

    override val icon: String? = "${AppleMusicLosslessModule.ICON_BASE}/apple-music-lyrics.png"

    override val info = ModuleInfo(
        id = ID,
        name = "Apple Music Lyrics",
        version = "1.1.0",
        description = "Fetches syllable-synced, line-synced, or plain lyrics from Apple Music.",
    )

    override val adds: Set<ModuleFeature> = setOf(ModuleFeature.Lyrics)
    override val category: String = "lyrics"
    override val flairs: List<String> = listOf("Syllable-Synced", "LRC")

    private lateinit var host: ModuleHost
    private val json = Json { ignoreUnknownKeys = true; isLenient = true }
    @Volatile
    private var fieldValues: Map<String, String> = emptyMap()

    override fun attach(host: ModuleHost) {
        this.host = host
    }

    override fun onFields(values: Map<String, String>) {
        fieldValues = values
    }

    private fun setting(key: String, fallback: String = ""): String =
        fieldValues[key]?.takeIf { it.isNotBlank() }
            ?: host.storage.get(key)?.takeIf { it.isNotBlank() }
            ?: fallback

    override val fields: List<ModuleField> = listOf(
        ModuleField(
            id = AppleMusicLosslessModule.KEY_MEDIA_USER_TOKEN,
            label = "Apple Music media-user-token",
            kind = FieldKind.Text,
            default = "",
            hint = "Your Apple Music subscription media-user-token",
        ),
        ModuleField(
            id = AppleMusicLosslessModule.KEY_STOREFRONT,
            label = "Storefront / Region",
            kind = FieldKind.Text,
            default = "in",
            hint = "2-letter Apple Music storefront code (e.g. in, us, gb)",
        ),
    )

    override suspend fun lyrics(track: TrackQuery): String? {
        val userToken = setting(AppleMusicLosslessModule.KEY_MEDIA_USER_TOKEN).trim()
            .ifEmpty { AppleTokenBridge.userToken }
        if (userToken.isEmpty()) return null

        val devToken = setting(AppleMusicLosslessModule.KEY_DEV_TOKEN).trim()
            .ifEmpty { AppleTokenBridge.devToken }
            .ifEmpty { fetchPublicDevToken() }
        if (devToken.isEmpty()) return null

        val storefront = setting(AppleMusicLosslessModule.KEY_STOREFRONT, "in").trim().ifEmpty { "in" }
        val trackIds = findTrackIds(track, storefront)
        if (trackIds.isEmpty()) return null

        val headers = mapOf(
            "Authorization" to "Bearer $devToken",
            "Media-User-Token" to userToken,
            "Origin" to "https://music.apple.com",
            "Referer" to "https://music.apple.com/",
        )

        // 1. Try syllable-synced lyrics across all matching track IDs in parallel
        val syllable = coroutineScope {
            trackIds.map { trackId ->
                async(Dispatchers.IO) {
                    fetchTtml("https://amp-api.music.apple.com/v1/catalog/$storefront/songs/$trackId/syllable-lyrics", headers)
                        ?.let { ttml -> TtmlParser.toLrc(ttml, syllable = true) }
                        ?.takeIf { it.contains('<') && it.isNotBlank() }
                }
            }.awaitAll().firstOrNull { it != null }
        }
        if (syllable != null) return syllable

        // 2. Fallback to line-synced / plain lyrics in parallel
        return coroutineScope {
            trackIds.map { trackId ->
                async(Dispatchers.IO) {
                    fetchTtml("https://amp-api.music.apple.com/v1/catalog/$storefront/songs/$trackId/lyrics", headers)
                        ?.let { ttml -> TtmlParser.toLrc(ttml, syllable = false) }
                        ?.takeIf { it.isNotBlank() }
                }
            }.awaitAll().firstOrNull { it != null }
        }
    }

    private fun fetchTtml(url: String, headers: Map<String, String>): String? {
        val res = runCatching { host.http(HttpRequest(url = url, headers = headers)) }.getOrNull() ?: return null
        if (res.code !in 200..299) return null
        val root = runCatching { json.parseToJsonElement(res.text).jsonObject }.getOrNull() ?: return null
        val data = root["data"]?.jsonArray?.firstOrNull()?.jsonObject ?: return null
        return data["attributes"]?.jsonObject?.get("ttml")?.jsonPrimitive?.content
    }

    private fun findTrackIds(query: TrackQuery, storefront: String): List<String> {
        val devToken = AppleTokenBridge.getDevToken(host)

        // 1. Exact ISRC lookup first (matches exact language & recording version)
        val isrc = query.isrc?.trim().orEmpty()
        if (isrc.isNotEmpty() && devToken.isNotEmpty()) {
            val isrcUrl = "https://amp-api.music.apple.com/v1/catalog/$storefront/songs?filter[isrc]=$isrc"
            val isrcRes = runCatching {
                host.http(
                    HttpRequest(
                        url = isrcUrl,
                        headers = mapOf(
                            "Authorization" to "Bearer $devToken",
                            "Origin" to "https://music.apple.com",
                        ),
                    )
                )
            }.getOrNull()
            if (isrcRes != null && isrcRes.code in 200..299) {
                val root = runCatching { json.parseToJsonElement(isrcRes.text).jsonObject }.getOrNull()
                val exact = root?.get("data")?.jsonArray?.mapNotNull { it.jsonObject["id"]?.jsonPrimitive?.content }
                if (!exact.isNullOrEmpty()) return exact.take(4)
            }
        }

        val cleanTitle = query.title.substringBefore(" - ").substringBefore(" (feat.").trim()
        val firstArtist = query.artists.firstOrNull()?.trim().orEmpty()
        val albumHint = query.album?.substringBefore(" (")?.trim().orEmpty()
        val queries = listOf(
            "${query.title} ${query.artists.joinToString(" ")} $albumHint".trim(),
            "${query.title} ${query.artists.joinToString(" ")}".trim(),
            "$cleanTitle $firstArtist $albumHint".trim(),
            "$cleanTitle $firstArtist".trim(),
            cleanTitle,
        ).distinct().filter { it.isNotEmpty() }

        for (qStr in queries) {
            val found = runLyricsSearch(qStr, storefront, query.title, query.artists, query.album)
            if (found.isNotEmpty()) return found
        }
        return emptyList()
    }

    private fun albumScore(candidateAlbum: String?, targetAlbum: String?): Int {
        if (targetAlbum.isNullOrBlank() || candidateAlbum.isNullOrBlank()) return 0
        val c = normalize(candidateAlbum)
        val t = normalize(targetAlbum)
        if (c.isEmpty() || t.isEmpty()) return 0
        return if (c == t || c.contains(t) || t.contains(c)) 6 else -4
    }

    private fun normalize(s: String): String =
        s.lowercase().replace(Regex("""[^a-z0-9\p{L}\s]"""), " ").replace(Regex("""\s+"""), " ").trim()

    private fun titleMatches(candidate: String, target: String): Boolean {
        val c = normalize(candidate.substringBefore(" - ").substringBefore(" (feat."))
        val t = normalize(target.substringBefore(" - ").substringBefore(" (feat."))
        if (c.isEmpty() || t.isEmpty()) return false
        return c == t || c.contains(t) || t.contains(c)
    }

    private fun artistMatches(candidateArtist: String, targetArtists: List<String>): Boolean {
        if (targetArtists.isEmpty()) return true
        val c = normalize(candidateArtist)
        return targetArtists.any { a ->
            val na = normalize(a)
            na.isNotEmpty() && (c.contains(na) || na.contains(c))
        }
    }

    private fun runLyricsSearch(
        rawQuery: String,
        storefront: String,
        originalTitle: String,
        targetArtists: List<String>,
        targetAlbum: String?,
    ): List<String> {
        val q = URLEncoder.encode(rawQuery, "UTF-8")
        val devToken = AppleTokenBridge.getDevToken(host)
        if (devToken.isNotEmpty()) {
            val ampUrl = "https://amp-api.music.apple.com/v1/catalog/$storefront/search?term=$q&types=songs&limit=6"
            val ampRes = runCatching {
                host.http(
                    HttpRequest(
                        url = ampUrl,
                        headers = mapOf(
                            "Authorization" to "Bearer $devToken",
                            "Origin" to "https://music.apple.com",
                        ),
                    )
                )
            }.getOrNull()
            if (ampRes != null && ampRes.code in 200..299) {
                val root = runCatching { json.parseToJsonElement(ampRes.text).jsonObject }.getOrNull()
                val songs = root?.get("results")?.jsonObject?.get("songs")?.jsonObject?.get("data")?.jsonArray
                if (songs != null && songs.isNotEmpty()) {
                    return songs.mapNotNull { elem ->
                        val obj = elem.jsonObject
                        val id = obj["id"]?.jsonPrimitive?.content ?: return@mapNotNull null
                        val attrs = obj["attributes"]?.jsonObject ?: return@mapNotNull null
                        val title = attrs["name"]?.jsonPrimitive?.content ?: return@mapNotNull null
                        val artist = attrs["artistName"]?.jsonPrimitive?.content ?: ""
                        val album = attrs["albumName"]?.jsonPrimitive?.content
                        if (!titleMatches(title, originalTitle) || !artistMatches(artist, targetArtists)) return@mapNotNull null
                        albumScore(album, targetAlbum) to id
                    }.sortedByDescending { it.first }.map { it.second }.take(4)
                }
            }
        }
        val url = "https://itunes.apple.com/search?term=$q&country=$storefront&media=music&entity=song&limit=5"
        val res = runCatching { host.http(HttpRequest(url = url)) }.getOrNull() ?: return emptyList()
        if (res.code !in 200..299) return emptyList()
        val root = runCatching { json.parseToJsonElement(res.text).jsonObject }.getOrNull() ?: return emptyList()
        val results = root["results"]?.jsonArray ?: return emptyList()
        return results.mapNotNull { elem ->
            val obj = elem.jsonObject
            val id = obj["trackId"]?.jsonPrimitive?.content ?: return@mapNotNull null
            val title = obj["trackName"]?.jsonPrimitive?.content ?: return@mapNotNull null
            val artist = obj["artistName"]?.jsonPrimitive?.content ?: ""
            if (!titleMatches(title, originalTitle) || !artistMatches(artist, targetArtists)) return@mapNotNull null
            id
        }.take(3)
    }

    private fun fetchPublicDevToken(): String = AppleTokenBridge.getDevToken(host)

    companion object {
        const val ID = "applemusic-lyrics"
    }
}

private object TtmlParser {
    private val pRegex = Regex("""<p\b([^>]*)>(.*?)</p>""", setOf(RegexOption.DOT_MATCHES_ALL, RegexOption.IGNORE_CASE))
    private val spanRegex = Regex("""<span\b([^>]*)>(.*?)</span>""", setOf(RegexOption.DOT_MATCHES_ALL, RegexOption.IGNORE_CASE))
    private val beginRegex = Regex("""\bbegin="([^"]+)"""")
    private val tagRegex = Regex("""<[^>]+>""")

    fun toLrc(ttml: String, syllable: Boolean): String {
        val lines = mutableListOf<String>()
        for (pMatch in pRegex.findAll(ttml)) {
            val pAttrs = pMatch.groupValues[1]
            val pBody = pMatch.groupValues[2]
            val lineBegin = beginRegex.find(pAttrs)?.groupValues?.get(1)?.let(::formatTime)

            if (syllable) {
                val spans = spanRegex.findAll(pBody).toList()
                if (spans.isNotEmpty() && lineBegin != null) {
                    val sb = StringBuilder("[$lineBegin] ")
                    for (sp in spans) {
                        val spBegin = beginRegex.find(sp.groupValues[1])?.groupValues?.get(1)?.let(::formatTime)
                        val word = unescape(tagRegex.replace(sp.groupValues[2], ""))
                        if (spBegin != null) sb.append("<$spBegin>$word ")
                        else sb.append("$word ")
                    }
                    lines += sb.toString().trim()
                    continue
                }
            }

            val text = unescape(tagRegex.replace(pBody, "")).trim()
            if (text.isEmpty()) continue
            lines += if (lineBegin != null) "[$lineBegin] $text" else text
        }
        return lines.joinToString("\n")
    }

    private fun formatTime(raw: String): String? {
        val parts = raw.trim().split(":")
        val totalSec = when (parts.size) {
            3 -> (parts[0].toDoubleOrNull() ?: 0.0) * 3600 + (parts[1].toDoubleOrNull() ?: 0.0) * 60 + (parts[2].toDoubleOrNull() ?: 0.0)
            2 -> (parts[0].toDoubleOrNull() ?: 0.0) * 60 + (parts[1].toDoubleOrNull() ?: 0.0)
            1 -> parts[0].removeSuffix("s").toDoubleOrNull() ?: return null
            else -> return null
        }
        val mins = (totalSec / 60).toInt()
        val secs = totalSec - mins * 60
        return String.format(Locale.US, "%02d:%05.2f", mins, secs)
    }

    private fun unescape(s: String): String = s
        .replace("&amp;", "&")
        .replace("&lt;", "<")
        .replace("&gt;", ">")
        .replace("&quot;", "\"")
        .replace("&#39;", "'")
        .replace("&apos;", "'")
}
