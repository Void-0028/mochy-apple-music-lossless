package com.mochyy.mochymusic.module.applemusiclossless

import com.mochyy.mochymusic.module.AccountState
import com.mochyy.mochymusic.module.DiagnosticStep
import com.mochyy.mochymusic.module.FieldKind
import com.mochyy.mochymusic.module.HttpRequest
import com.mochyy.mochymusic.module.LicenseServer
import com.mochyy.mochymusic.module.MatchedTrack
import com.mochyy.mochymusic.module.ModuleArt
import com.mochyy.mochymusic.module.ModuleChoice
import com.mochyy.mochymusic.module.ModuleFeature
import com.mochyy.mochymusic.module.ModuleField
import com.mochyy.mochymusic.module.ModuleFields
import com.mochyy.mochymusic.module.ModuleHost
import com.mochyy.mochymusic.module.ModuleIdentity
import com.mochyy.mochymusic.module.ModuleInfo
import com.mochyy.mochymusic.module.ResolveResult
import com.mochyy.mochymusic.module.SignInSpec
import com.mochyy.mochymusic.module.SourceModule
import com.mochyy.mochymusic.module.SourceStream
import com.mochyy.mochymusic.module.StreamDrm
import com.mochyy.mochymusic.module.StreamFormat
import com.mochyy.mochymusic.module.StreamOption
import com.mochyy.mochymusic.module.TrackQuery
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.net.URLEncoder
import java.util.Base64

/**
 * Standalone Mochy Music source module for Apple Music supporting:
 * - Hi-Res Lossless (ALAC up to 24-bit/192kHz)
 * - Lossless (ALAC 16-bit/44.1kHz - 24-bit/48kHz)
 * - Dolby Atmos (EC-3 / AC-4)
 * - AAC High Quality (256 kbps)
 * - AAC High Efficiency / Low Quality (64 kbps)
 */
open class AppleMusicLosslessModule(
    private val moduleId: String = ID,
    private val moduleName: String = "Apple Music",
    private val isHead: Boolean = true,
    private val iconUrl: String = "$ICON_BASE/apple-music-1.png",
) : SourceModule, ModuleFields, ModuleIdentity, ModuleArt {

    override val icon: String? = iconUrl

    override val info = ModuleInfo(
        id = moduleId,
        name = moduleName,
        version = "1.5.2",
        description = "Configurable Apple Music source supporting Hi-Res Lossless, Lossless, Dolby Atmos, AAC-HQ, and AAC-HE.",
    )

    override val adds: Set<ModuleFeature> = setOf(ModuleFeature.AudioSource)
    override val category: String = "integrations"
    override val flairs: List<String> = listOf("Lossless", "Atmos", "Configurable")

    private lateinit var host: ModuleHost
    private val json = Json { ignoreUnknownKeys = true; isLenient = true }
    @Volatile
    private var fieldValues: Map<String, String> = emptyMap()

    override fun attach(host: ModuleHost) {
        this.host = host
        setting(KEY_MEDIA_USER_TOKEN).takeIf { it.isNotBlank() }?.let { AppleTokenBridge.saveUserToken(host, it) }
        setting(KEY_DEV_TOKEN).takeIf { it.isNotBlank() }?.let { AppleTokenBridge.devToken = it }
        setting(KEY_WRAPPER_AUTH).takeIf { it.isNotBlank() }?.let { AppleTokenBridge.saveWrapperAuth(host, it) }
        setting(KEY_WRAPPER_URL).takeIf { it.isNotBlank() }?.let { AppleTokenBridge.saveWrapperUrl(host, it) }
    }

    override fun onFields(values: Map<String, String>) {
        fieldValues = values
        if (::host.isInitialized) {
            values[KEY_MEDIA_USER_TOKEN]?.takeIf { it.isNotBlank() }?.let { AppleTokenBridge.saveUserToken(host, it) }
            values[KEY_WRAPPER_AUTH]?.takeIf { it.isNotBlank() }?.let { AppleTokenBridge.saveWrapperAuth(host, it) }
            values[KEY_WRAPPER_URL]?.takeIf { it.isNotBlank() }?.let { AppleTokenBridge.saveWrapperUrl(host, it) }
        }
    }

    private fun setting(key: String, fallback: String = ""): String =
        fieldValues[key]?.takeIf { it.isNotBlank() }
            ?: host.storage.get(key)?.takeIf { it.isNotBlank() }
            ?: fallback

    override val signIn: SignInSpec? = if (isHead) {
        SignInSpec(
            startUrl = "https://music.apple.com/library/playlists",
            origins = listOf("https://music.apple.com", "https://idmsa.apple.com", "https://authorize.music.apple.com", "https://www.apple.com"),
            sessionOrigins = setOf("https://music.apple.com"),
            desktopSite = false,
            title = "Sign in to Apple Music",
            subtitle = "Sign in with your Apple ID to capture your media-user-token automatically.",
        )
    } else null

    override fun accountState(): AccountState {
        if (!isHead) return super<SourceModule>.accountState()
        val token = setting(KEY_MEDIA_USER_TOKEN).trim().ifEmpty { AppleTokenBridge.loadUserToken(host) }
        return if (token.isNotEmpty()) AccountState.SignedIn("Apple Music Connected") else AccountState.SignedOut
    }

    override suspend fun verifyAccount(): AccountState {
        val cacheInfo = fetchCacheSummary()
        if (!isHead) {
            return AccountState.SignedIn(cacheInfo ?: "Ready")
        }
        val token = setting(KEY_MEDIA_USER_TOKEN).trim().ifEmpty { AppleTokenBridge.loadUserToken(host) }
        if (token.isEmpty()) return AccountState.SignedOut
        val label = if (cacheInfo != null) "Connected · $cacheInfo" else "Apple Music Connected"
        return AccountState.SignedIn(label)
    }

    private fun fetchCacheSummary(): String? {
        val wrapperUrl = setting(KEY_WRAPPER_URL)
            .ifEmpty { AppleTokenBridge.loadWrapperUrl(host) }
            .ifEmpty { DEFAULT_WRAPPER_URL }
            .trim()
            .trimEnd('/')
        if (wrapperUrl.isEmpty()) return null
        val auth = setting(KEY_WRAPPER_AUTH).trim().ifEmpty { AppleTokenBridge.loadWrapperAuth(host) }
        val h = buildMap {
            put("User-Agent", BROWSER_UA)
            if (auth.isNotEmpty()) put("Authorization", "Bearer $auth")
        }
        val statsRes = runCatching { host.http(HttpRequest(url = "$wrapperUrl/cache/stats", headers = h)) }.getOrNull() ?: return null
        if (statsRes.code !in 200..299) return null
        val statsJson = runCatching { json.parseToJsonElement(statsRes.text).jsonObject }.getOrNull() ?: return null
        val count = statsJson["cached_entries"]?.jsonPrimitive?.content ?: return null
        val usedGb = statsJson["used_gb"]?.jsonPrimitive?.content ?: return null
        val capGb = statsJson["cap_gb"]?.jsonPrimitive?.content ?: "40.0"
        return "$count tracks ($usedGb/$capGb GB)"
    }

    override fun onSignInHeader(name: String, value: String, url: String): Boolean {
        if (name.equals("authorization", ignoreCase = true)) {
            val token = value.trim().removePrefix("Bearer ").removePrefix("bearer ").trim()
            if (token.startsWith("eyJ")) {
                host.storage.set(KEY_DEV_TOKEN, token)
                AppleTokenBridge.devToken = token
            }
        }
        if (name.equals("media-user-token", ignoreCase = true) && value.isNotBlank()) {
            val t = value.trim()
            host.storage.set(KEY_MEDIA_USER_TOKEN, t)
            AppleTokenBridge.saveUserToken(host, t)
            return true
        }
        if (name.equals("cookie", ignoreCase = true)) {
            val match = Regex("""media-user-token=([^;\s]+)""").find(value)
            val token = match?.groupValues?.getOrNull(1)?.trim()
            if (!token.isNullOrEmpty()) {
                host.storage.set(KEY_MEDIA_USER_TOKEN, token)
                AppleTokenBridge.saveUserToken(host, token)
                return true
            }
        }
        return false
    }

    override fun signOut() {
        host.storage.set(KEY_MEDIA_USER_TOKEN, null)
    }

    override val fields: List<ModuleField> = listOf(
        ModuleField(
            id = KEY_WRAPPER_URL,
            label = "Wrapper Server URL",
            kind = FieldKind.Text,
            default = DEFAULT_WRAPPER_URL,
            hint = "Cloudflare Worker or Hugging Face wrapper URL",
        ),
        ModuleField(
            id = KEY_WRAPPER_AUTH,
            label = "Wrapper Auth Token (Optional)",
            kind = FieldKind.Text,
            default = "",
            hint = "Bearer token or API key if your wrapper requires authentication",
        ),
        ModuleField(
            id = KEY_MEDIA_USER_TOKEN,
            label = "Apple Music media-user-token",
            kind = FieldKind.Text,
            default = "",
            hint = "Your Apple Music subscription media-user-token",
        ),
        ModuleField(
            id = KEY_STOREFRONT,
            label = "Storefront / Region",
            kind = FieldKind.Text,
            default = "in",
            hint = "2-letter Apple Music storefront code (e.g. in, us, gb, jp)",
        ),
        ModuleField(
            id = KEY_FALLBACK_ON_ERROR,
            label = "Fallback to Next Tier on Error",
            kind = FieldKind.Toggle,
            default = "true",
            hint = "If a tier fails or wrapper is offline, try the next configured priority",
        ),
    )

    private val tierOptions: List<StreamOption> =
        QualityTier.entries.map { StreamOption(it.id, it.label, it.description) } +
            StreamOption(QualityTier.NONE_ID, "Disabled (None)", "Skip this priority slot")

    override val choices: List<ModuleChoice> = listOf(
        ModuleChoice(KEY_TIER_1, "Priority 1 (Primary)", tierOptions),
        ModuleChoice(KEY_TIER_2, "Priority 2 (Fallback 1)", tierOptions),
        ModuleChoice(KEY_TIER_3, "Priority 3 (Fallback 2)", tierOptions),
        ModuleChoice(KEY_TIER_4, "Priority 4 (Fallback 3)", tierOptions),
        ModuleChoice(KEY_TIER_5, "Priority 5 (Fallback 4)", tierOptions),
    )

    fun configuredPriorityOrder(picks: Map<String, String> = emptyMap()): List<QualityTier> {
        val slots = listOf(
            picks[KEY_TIER_1] ?: setting(KEY_TIER_1, QualityTier.HI_RES_LOSSLESS.id),
            picks[KEY_TIER_2] ?: setting(KEY_TIER_2, QualityTier.LOSSLESS.id),
            picks[KEY_TIER_3] ?: setting(KEY_TIER_3, QualityTier.ATMOS.id),
            picks[KEY_TIER_4] ?: setting(KEY_TIER_4, QualityTier.AAC_HQ.id),
            picks[KEY_TIER_5] ?: setting(KEY_TIER_5, QualityTier.AAC_HE.id),
        )
        return QualityPriorityResolver.resolveOrder(slots)
    }

    private data class Candidate(val track: MatchedTrack, val traits: Set<String>)

    private fun searchCandidates(query: TrackQuery): List<Candidate> {
        val storefront = setting(KEY_STOREFRONT, "in").trim().ifEmpty { "in" }
        val devToken = AppleTokenBridge.getDevToken(host)

        // 1. Exact ISRC lookup (100% exact recording & language version)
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
                val songs = root?.get("data")?.jsonArray
                if (songs != null && songs.isNotEmpty()) {
                    val exact = songs.mapNotNull { elem ->
                        val obj = elem.jsonObject
                        val id = obj["id"]?.jsonPrimitive?.content ?: return@mapNotNull null
                        val attrs = obj["attributes"]?.jsonObject ?: return@mapNotNull null
                        val title = attrs["name"]?.jsonPrimitive?.content ?: return@mapNotNull null
                        val artist = attrs["artistName"]?.jsonPrimitive?.content ?: ""
                        val album = attrs["albumName"]?.jsonPrimitive?.content
                        val durationMs = attrs["durationInMillis"]?.jsonPrimitive?.content?.toLongOrNull() ?: 0L
                        val traits = attrs["audioTraits"]?.jsonArray?.mapNotNull { it.jsonPrimitive.content }?.toSet() ?: emptySet()
                        Candidate(
                            track = MatchedTrack(id, title, artist, album, durationMs, 1.0f),
                            traits = traits,
                        )
                    }
                    if (exact.isNotEmpty()) return exact.take(3)
                }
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
            val found = runSearchQuery(qStr, query.title, query.artists, query.album, query.durationMs)
            if (found.isNotEmpty()) return found
        }
        return emptyList()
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

    private fun albumScore(candidateAlbum: String?, targetAlbum: String?): Int {
        if (targetAlbum.isNullOrBlank() || candidateAlbum.isNullOrBlank()) return 0
        val c = normalize(candidateAlbum)
        val t = normalize(targetAlbum)
        if (c.isEmpty() || t.isEmpty()) return 0
        return if (c == t || c.contains(t) || t.contains(c)) 6 else -4
    }

    private fun runSearchQuery(
        rawQuery: String,
        originalTitle: String,
        targetArtists: List<String>,
        targetAlbum: String?,
        targetDurationMs: Long?,
    ): List<Candidate> {
        val storefront = setting(KEY_STOREFRONT, "in").trim().ifEmpty { "in" }
        val devToken = AppleTokenBridge.getDevToken(host)
        val q = URLEncoder.encode(rawQuery, "UTF-8")
        val titleNorm = originalTitle.lowercase().trim()

        if (devToken.isNotEmpty()) {
            val ampUrl = "https://amp-api.music.apple.com/v1/catalog/$storefront/search?term=$q&types=songs&limit=8"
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
                        if (!titleMatches(title, originalTitle) || !artistMatches(artist, targetArtists)) return@mapNotNull null
                        val album = attrs["albumName"]?.jsonPrimitive?.content
                        val durationMs = attrs["durationInMillis"]?.jsonPrimitive?.content?.toLongOrNull() ?: 0L
                        val explicit = attrs["contentRating"]?.jsonPrimitive?.content == "explicit"
                        val traits = attrs["audioTraits"]?.jsonArray?.mapNotNull { it.jsonPrimitive.content }?.toSet() ?: emptySet()
                        val durationBonus = if (targetDurationMs != null && durationMs > 0 && kotlin.math.abs(durationMs - targetDurationMs) <= 10_000) 2 else 0
                        val score = (if (title.lowercase().trim() == titleNorm) 4 else 0) +
                            (if (explicit) 3 else 0) +
                            albumScore(album, targetAlbum) +
                            durationBonus +
                            (if ("atmos" in traits) 2 else 0) +
                            (if ("hi-res-lossless" in traits) 1 else 0)
                        score to Candidate(
                            track = MatchedTrack(
                                id = id,
                                title = title,
                                artist = artist,
                                album = album,
                                durationMs = durationMs,
                                confidence = 0.95f,
                            ),
                            traits = traits,
                        )
                    }.sortedByDescending { it.first }.map { it.second }.take(3)
                }
            }
        }

        // Fallback to iTunes Search if amp-api unavailable
        val url = "https://itunes.apple.com/search?term=$q&country=$storefront&media=music&entity=song&explicit=Yes&limit=6"
        val res = runCatching { host.http(HttpRequest(url = url)) }.getOrNull() ?: return emptyList()
        if (res.code !in 200..299) return emptyList()

        val root = runCatching { json.parseToJsonElement(res.text).jsonObject }.getOrNull() ?: return emptyList()
        val results = root["results"] as? JsonArray ?: return emptyList()
        return results.mapNotNull { elem ->
            val obj = elem.jsonObject
            val id = obj["trackId"]?.jsonPrimitive?.content ?: return@mapNotNull null
            val title = obj["trackName"]?.jsonPrimitive?.content ?: return@mapNotNull null
            val artist = obj["artistName"]?.jsonPrimitive?.content ?: ""
            if (!titleMatches(title, originalTitle) || !artistMatches(artist, targetArtists)) return@mapNotNull null
            val album = obj["collectionName"]?.jsonPrimitive?.content
            val durationMs = obj["trackTimeMillis"]?.jsonPrimitive?.content?.toLongOrNull() ?: 0L
            val explicit = obj["trackExplicitness"]?.jsonPrimitive?.content == "explicit"
            val score = (if (title.lowercase().trim() == titleNorm) 2 else 0) +
                (if (explicit) 1 else 0) +
                albumScore(album, targetAlbum)
            score to Candidate(
                track = MatchedTrack(
                    id = id,
                    title = title,
                    artist = artist,
                    album = album,
                    durationMs = durationMs,
                    confidence = 0.9f,
                ),
                traits = emptySet(),
            )
        }.sortedByDescending { it.first }.map { it.second }.take(3)
    }

    override suspend fun resolve(track: TrackQuery, picks: Map<String, String>): ResolveResult =
        resolveInternal(track, picks, report = null)

    private suspend fun resolveInternal(
        track: TrackQuery,
        picks: Map<String, String>,
        report: ((DiagnosticStep) -> Unit)?,
    ): ResolveResult {
        val order = configuredPriorityOrder(picks)
        if (order.isEmpty()) {
            report?.invoke(DiagnosticStep("Resolved Quality", false, "All quality tiers are disabled"))
            return ResolveResult.Unavailable("All quality tiers are disabled in module settings.")
        }

        val candidates = searchCandidates(track)
        if (candidates.isEmpty()) {
            report?.invoke(DiagnosticStep("Resolved Quality", false, "Track not found on Apple Music"))
            return ResolveResult.NotFound("No matching Apple Music track found for '${track.title}'.")
        }

        val fallback = setting(KEY_FALLBACK_ON_ERROR, "true").toBooleanStrictOrNull() ?: true
        var lastError = "No stream resolved"
        val tried = mutableListOf<String>()

        for (tier in order) {
            val eligible = candidates.filter { c ->
                c.traits.isEmpty() || when (tier) {
                    QualityTier.ATMOS -> "atmos" in c.traits
                    QualityTier.HI_RES_LOSSLESS -> "hi-res-lossless" in c.traits
                    QualityTier.LOSSLESS -> "lossless" in c.traits || "hi-res-lossless" in c.traits
                    QualityTier.AAC_HQ, QualityTier.AAC_HE -> true
                }
            }
            if (eligible.isEmpty()) {
                tried += "${tier.label}: Not available on Apple Music"
                continue
            }
            val results = coroutineScope {
                eligible.map { c -> async(Dispatchers.IO) { resolveTier(c.track, tier) } }.awaitAll()
            }
            val tierSuccess = results.filterIsInstance<ResolveResult.Found>().firstOrNull()
            val tierReason = results.filterIsInstance<ResolveResult.Unavailable>().firstOrNull()?.reason ?: "Unavailable"
            if (tierSuccess != null) {
                val label = tierSuccess.stream.qualityLabel
                val summary = if (tried.isEmpty()) {
                    "$label (primary)"
                } else {
                    "$label (fallback after: ${tried.joinToString("; ")})"
                }
                report?.invoke(DiagnosticStep("Resolved Quality", true, summary))
                return tierSuccess
            }
            tried += "${tier.label}: $tierReason"
            lastError = tierReason
            if (!fallback) {
                report?.invoke(DiagnosticStep("Resolved Quality", false, "${tier.label} failed: $tierReason"))
                return ResolveResult.Unavailable(tierReason)
            }
        }

        report?.invoke(DiagnosticStep("Resolved Quality", false, tried.joinToString(" | ")))
        return ResolveResult.Unavailable(lastError)
    }

    private fun resolveTier(matched: MatchedTrack, tier: QualityTier): ResolveResult {
        val wrapperUrl = setting(KEY_WRAPPER_URL)
            .ifEmpty { AppleTokenBridge.loadWrapperUrl(host) }
            .ifEmpty { DEFAULT_WRAPPER_URL }
            .trim()
            .trimEnd('/')
        val token = setting(KEY_MEDIA_USER_TOKEN).trim().ifEmpty { AppleTokenBridge.loadUserToken(host) }
        val auth = setting(KEY_WRAPPER_AUTH).trim().ifEmpty { AppleTokenBridge.loadWrapperAuth(host) }
        val storefront = setting(KEY_STOREFRONT, "in").trim().ifEmpty { "in" }

        if (wrapperUrl.isNotEmpty()) {
            val headers = buildMap {
                put("User-Agent", BROWSER_UA)
                if (auth.isNotEmpty()) put("Authorization", "Bearer $auth")
                if (token.isNotEmpty()) put("Media-User-Token", token)
            }
            val endpoint = "$wrapperUrl/api/v1/stream?id=${matched.id}&quality=${tier.codecHint}&storefront=$storefront"
            val req = HttpRequest(url = endpoint, headers = headers)
            val res = runCatching { host.http(req) }.getOrNull()
                ?: runCatching { host.http(req) }.getOrNull()
            if (res != null && res.code in 200..299) {
                val body = runCatching { json.parseToJsonElement(res.text).jsonObject }.getOrNull()
                val streamUrl = body?.get("url")?.jsonPrimitive?.content
                if (streamUrl != null) {
                    val format = when (body["format"]?.jsonPrimitive?.content?.lowercase()) {
                        "hls" -> StreamFormat.Hls
                        "dash" -> StreamFormat.Dash
                        else -> StreamFormat.Progressive
                    }
                    val actualSampleRate = body["sample_rate_hz"]?.jsonPrimitive?.intOrNull
                    val actualQualityLabel = body["quality_label"]?.jsonPrimitive?.content ?: tier.label
                    val actualCodec = body["codec"]?.jsonPrimitive?.content ?: when (tier) {
                        QualityTier.HI_RES_LOSSLESS, QualityTier.LOSSLESS -> "ALAC"
                        QualityTier.ATMOS -> "Atmos"
                        QualityTier.AAC_HQ -> "AAC"
                        QualityTier.AAC_HE -> "HE-AAC"
                    }
                    // Apple Music standard: Hi-Res Lossless is strictly > 48 kHz
                    if (tier == QualityTier.HI_RES_LOSSLESS && actualSampleRate != null && actualSampleRate <= 48000) {
                        return ResolveResult.Unavailable("Track is ${actualSampleRate / 1000} kHz (not Hi-Res > 48 kHz)")
                    }
                    return ResolveResult.Found(
                        SourceStream(
                            url = streamUrl,
                            format = format,
                            headers = headers,
                            sourceLabel = "Apple Music",
                            qualityLabel = actualQualityLabel,
                            matched = matched,
                            codec = actualCodec,
                            sampleRateHz = actualSampleRate,
                        )
                    )
                }
            }
        }

        if (tier == QualityTier.AAC_HQ || tier == QualityTier.AAC_HE) {
            return resolveDirectWidevineAac(matched, tier, token)
        }

        return ResolveResult.Unavailable("Wrapper unavailable for ${tier.label} (requires FairPlay upstream)")
    }

    private fun resolveDirectWidevineAac(
        matched: MatchedTrack,
        tier: QualityTier,
        userToken: String,
    ): ResolveResult {
        if (userToken.isEmpty()) {
            return ResolveResult.Unavailable("Missing media-user-token for ${tier.label}")
        }
        val devToken = setting(KEY_DEV_TOKEN).trim().ifEmpty { fetchPublicDevToken() }
        if (devToken.isEmpty()) {
            return ResolveResult.Unavailable("Could not obtain Apple Music developer token for ${tier.label}")
        }
        val headers = buildMap {
            put("Media-User-Token", userToken)
            put("Origin", "https://music.apple.com")
            put("Referer", "https://music.apple.com/")
            put("Authorization", "Bearer $devToken")
        }
        val payload = buildJsonObject {
            put("salableAdamId", matched.id)
        }.toString().toByteArray()

        val res = runCatching {
            host.http(
                HttpRequest(
                    url = "https://play.music.apple.com/WebObjects/MZPlay.woa/wa/webPlayback",
                    method = "POST",
                    headers = headers,
                    body = payload,
                    contentType = "application/json",
                )
            )
        }.getOrElse { return ResolveResult.Unavailable("webPlayback failed: ${it.message}") }

        if (res.code !in 200..299) {
            return ResolveResult.Unavailable("webPlayback HTTP ${res.code} for ${tier.label}")
        }

        val root = runCatching { json.parseToJsonElement(res.text).jsonObject }.getOrNull()
            ?: return ResolveResult.Unavailable("Invalid webPlayback JSON")
        val songList = root["songList"]?.jsonArray ?: return ResolveResult.Unavailable("No songList in webPlayback")
        val song = songList.firstOrNull()?.jsonObject ?: return ResolveResult.Unavailable("Empty songList")
        val assets = song["assets"]?.jsonArray ?: return ResolveResult.Unavailable("No assets in webPlayback")

        val preferredFlavor = if (tier == QualityTier.AAC_HE) "28:ctrp64" else "28:ctrp256"
        val asset = assets.firstOrNull {
            it.jsonObject["flavor"]?.jsonPrimitive?.content == preferredFlavor
        }?.jsonObject ?: assets.firstOrNull()?.jsonObject
            ?: return ResolveResult.Unavailable("No matching AAC asset")

        val hlsUrl = asset["URL"]?.jsonPrimitive?.content
            ?: return ResolveResult.Unavailable("No HLS URL in asset")

        val mediaRes = runCatching { host.http(HttpRequest(url = hlsUrl, headers = headers)) }.getOrNull()
        val mediaText = mediaRes?.text ?: ""
        val keyPair = AppleHlsHelper.legacyKey(mediaText)
        val (streamUrl, keyUri, initDataList) = if (keyPair != null) {
            val (kUri, keyId) = keyPair
            val pssh = AppleHlsHelper.psshFor(keyId)
            val rewritten = AppleHlsHelper.rewriteLegacy(mediaText, hlsUrl, kUri, pssh)
            val dataUri = "data:application/vnd.apple.mpegurl;base64," +
                Base64.getEncoder().encodeToString(rewritten.toByteArray())
            Triple(dataUri, kUri, listOf(pssh))
        } else {
            Triple(hlsUrl, hlsUrl, emptyList())
        }

        val license = LicenseServer { challenge ->
            val licBody = buildJsonObject {
                put("adamId", matched.id)
                put("challenge", Base64.getEncoder().encodeToString(challenge))
                put("isLibrary", false)
                put("key-system", "com.widevine.alpha")
                put("streaming-request-type", 1)
                put("uri", keyUri)
            }.toString().toByteArray()
            val licRes = host.http(
                HttpRequest(
                    url = "https://play.itunes.apple.com/WebObjects/MZPlay.woa/wa/acquireWebPlaybackLicense",
                    method = "POST",
                    headers = headers,
                    body = licBody,
                    contentType = "application/json",
                )
            )
            val licJson = json.parseToJsonElement(licRes.text).jsonObject
            val b64 = licJson["license"]?.jsonPrimitive?.content ?: ""
            Base64.getDecoder().decode(b64)
        }

        return ResolveResult.Found(
            SourceStream(
                url = streamUrl,
                format = StreamFormat.Hls,
                headers = headers,
                drm = StreamDrm.Widevine(license = license, initData = initDataList),
                sourceLabel = "Apple Music",
                qualityLabel = tier.label,
                matched = matched,
                codec = if (tier == QualityTier.AAC_HE) "HE-AAC" else "AAC",
            )
        )
    }

    private fun fetchPublicDevToken(): String = AppleTokenBridge.getDevToken(host)

    override suspend fun diagnose(
        track: TrackQuery,
        picks: Map<String, String>,
        report: (DiagnosticStep) -> Unit,
    ): ResolveResult {
        val order = configuredPriorityOrder(picks)
        report(
            DiagnosticStep(
                name = "Quality Priority Order",
                ok = order.isNotEmpty(),
                detail = if (order.isEmpty()) "No tiers enabled" else order.joinToString(" -> ") { it.label },
            )
        )

        val token = setting(KEY_MEDIA_USER_TOKEN).trim().ifEmpty { AppleTokenBridge.loadUserToken(host) }
        report(
            DiagnosticStep(
                name = "Apple Music Token",
                ok = token.isNotEmpty(),
                detail = if (token.isNotEmpty()) "media-user-token configured" else "Missing media-user-token",
            )
        )

        val wrapperUrl = setting(KEY_WRAPPER_URL)
            .ifEmpty { AppleTokenBridge.loadWrapperUrl(host) }
            .ifEmpty { DEFAULT_WRAPPER_URL }
            .trim()
            .trimEnd('/')
        val auth = setting(KEY_WRAPPER_AUTH).trim().ifEmpty { AppleTokenBridge.loadWrapperAuth(host) }
        var wrapperDetail = "Not configured"
        val wrapperOk = if (wrapperUrl.isEmpty()) {
            false
        } else {
            val h = buildMap {
                put("User-Agent", BROWSER_UA)
                if (auth.isNotEmpty()) put("Authorization", "Bearer $auth")
            }
            val healthReq = HttpRequest(url = "$wrapperUrl/health", headers = h)
            val attempt = runCatching { host.http(healthReq) }.recoverCatching { host.http(healthReq) }
            attempt.fold(
                onSuccess = { r ->
                    if (r.code in 200..299) {
                        wrapperDetail = "Reachable at $wrapperUrl"
                        true
                    } else {
                        wrapperDetail = "HTTP ${r.code} from $wrapperUrl"
                        false
                    }
                },
                onFailure = { e ->
                    wrapperDetail = "Error reaching $wrapperUrl: ${e.message ?: e::class.simpleName}"
                    false
                }
            )
        }
        report(
            DiagnosticStep(
                name = "Wrapper Server",
                ok = wrapperOk,
                detail = wrapperDetail,
            )
        )

        if (wrapperOk) {
            val h = buildMap {
                put("User-Agent", BROWSER_UA)
                if (auth.isNotEmpty()) put("Authorization", "Bearer $auth")
            }
            val statsRes = runCatching { host.http(HttpRequest(url = "$wrapperUrl/cache/stats", headers = h)) }.getOrNull()
            if (statsRes != null && statsRes.code in 200..299) {
                val statsJson = runCatching { json.parseToJsonElement(statsRes.text).jsonObject }.getOrNull()
                if (statsJson != null) {
                    val count = statsJson["cached_entries"]?.jsonPrimitive?.content ?: "?"
                    val usedGb = statsJson["used_gb"]?.jsonPrimitive?.content ?: "?"
                    val capGb = statsJson["cap_gb"]?.jsonPrimitive?.content ?: "40.0"
                    report(
                        DiagnosticStep(
                            name = "Server Cache",
                            ok = true,
                            detail = "$count tracks · $usedGb GB / $capGb GB",
                        )
                    )
                }
            }
        }

        return resolveInternal(track, picks, report)
    }

    companion object {
        const val ID = "applemusic-lossless"
        const val ICON_BASE = "https://raw.githubusercontent.com/Void-0028/mochy-apple-music-lossless/main/icons"
        const val BROWSER_UA = "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Mobile Safari/537.36"
        const val DEFAULT_WRAPPER_URL = "https://mochy-apple-music-wrapper.dash-cloudflare-com-capillary047.workers.dev"
        const val KEY_WRAPPER_URL = "wrapper_url"
        const val KEY_WRAPPER_AUTH = "wrapper_auth"
        const val KEY_MEDIA_USER_TOKEN = "media_user_token"
        const val KEY_DEV_TOKEN = "apple_dev_token"
        const val KEY_STOREFRONT = "storefront"
        const val KEY_FALLBACK_ON_ERROR = "fallback_on_wrapper_error"
        const val KEY_TIER_1 = "tier_1"
        const val KEY_TIER_2 = "tier_2"
        const val KEY_TIER_3 = "tier_3"
        const val KEY_TIER_4 = "tier_4"
        const val KEY_TIER_5 = "tier_5"
    }
}

private object AppleHlsHelper {
    private const val WIDEVINE_KEY_FORMAT = "urn:uuid:edef8ba9-79d6-4ace-a3c8-27dcd51d21ed"
    private val WIDEVINE_SYSTEM_ID = byteArrayOf(
        0xed.toByte(), 0xef.toByte(), 0x8b.toByte(), 0xa9.toByte(), 0x79, 0xd6.toByte(), 0x4a, 0xce.toByte(),
        0xa3.toByte(), 0xc8.toByte(), 0x27, 0xdc.toByte(), 0xd5.toByte(), 0x1d, 0x21, 0xed.toByte(),
    )

    fun legacyKey(media: String): Pair<String, ByteArray>? {
        val line = media.lines().firstOrNull { l ->
            l.startsWith("#EXT-X-KEY") &&
                (attribute(l, "KEYFORMAT") == WIDEVINE_KEY_FORMAT || attribute(l, "URI")?.startsWith("data:") == true)
        } ?: return null
        val uri = attribute(line, "URI") ?: return null
        val payload = runCatching { Base64.getDecoder().decode(uri.substringAfter(',')) }.getOrNull() ?: return null
        val keyId = when {
            payload.size == 16 -> payload
            payload.size > 32 -> keyIdOf(payload)
            else -> return null
        }
        return uri to keyId
    }

    fun psshFor(keyId: ByteArray): ByteArray {
        val data = byteArrayOf(0x08, 0x01, 0x12, keyId.size.toByte()) + keyId
        val size = 32 + data.size
        return java.nio.ByteBuffer.allocate(size)
            .putInt(size)
            .put("pssh".toByteArray())
            .putInt(0)
            .put(WIDEVINE_SYSTEM_ID)
            .putInt(data.size)
            .put(data)
            .array()
    }

    fun rewriteLegacy(media: String, base: String, keyUri: String, pssh: ByteArray): String {
        val psshUri = "data:text/plain;base64," + Base64.getEncoder().encodeToString(pssh)
        return media.lines().mapNotNull { line ->
            when {
                line.startsWith("#EXT-X-KEY") -> {
                    if (attribute(line, "URI") != keyUri) null
                    else """#EXT-X-KEY:METHOD=${playerMethod(attribute(line, "METHOD"))},URI="$psshUri",KEYFORMAT="$WIDEVINE_KEY_FORMAT",KEYFORMATVERSIONS="1""""
                }
                line.startsWith("#EXT-X-MAP") -> {
                    val uri = attribute(line, "URI")
                    if (uri == null) line else line.replace("URI=\"$uri\"", "URI=\"${resolve(base, uri)}\"")
                }
                line.isNotBlank() && !line.startsWith("#") -> resolve(base, line.trim())
                else -> line
            }
        }.joinToString("\n")
    }

    private fun playerMethod(method: String?): String = when (method) {
        "SAMPLE-AES", "SAMPLE-AES-CENC", "SAMPLE-AES-CTR" -> method
        else -> "SAMPLE-AES-CTR"
    }

    private fun keyIdOf(pssh: ByteArray): ByteArray {
        val dataStart = 32
        for (i in dataStart until pssh.size - 17) {
            if (pssh[i] == 0x12.toByte() && pssh[i + 1] == 0x10.toByte()) return pssh.copyOfRange(i + 2, i + 18)
        }
        return pssh.copyOfRange(minOf(dataStart, pssh.size), pssh.size)
    }

    private fun attribute(line: String, name: String): String? {
        val match = Regex("""(?:^|[:,])$name=("([^"]*)"|[^,]*)""").find(line) ?: return null
        return match.groupValues[2].ifEmpty { match.groupValues[1] }
    }

    private fun resolve(base: String, uri: String): String =
        if (uri.startsWith("http")) uri else base.substringBeforeLast('/') + "/" + uri
}
