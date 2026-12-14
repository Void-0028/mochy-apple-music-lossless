package com.mochyy.mochymusic.module.applemusiclossless

import com.mochyy.mochymusic.module.AccountState
import com.mochyy.mochymusic.module.DiagnosticStep
import com.mochyy.mochymusic.module.FieldKind
import com.mochyy.mochymusic.module.HttpRequest
import com.mochyy.mochymusic.module.MatchedTrack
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
import com.mochyy.mochymusic.module.StreamFormat
import com.mochyy.mochymusic.module.StreamOption
import com.mochyy.mochymusic.module.TrackQuery
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.net.URLEncoder

/**
 * Standalone Mochy Music source module for Apple Music supporting:
 * - Hi-Res Lossless (ALAC up to 24-bit/192kHz)
 * - Lossless (ALAC 16-bit/44.1kHz - 24-bit/48kHz)
 * - Dolby Atmos (EC-3 / AC-4)
 * - AAC High Quality (256 kbps)
 * - AAC High Efficiency / Low Quality (64 kbps)
 */
class AppleMusicLosslessModule : SourceModule, ModuleFields, ModuleIdentity {

    override val info = ModuleInfo(
        id = ID,
        name = "Apple Music (Lossless & Atmos)",
        version = "1.0.0",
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
    }

    override fun onFields(values: Map<String, String>) {
        fieldValues = values
    }

    private fun setting(key: String, fallback: String = ""): String =
        fieldValues[key]?.takeIf { it.isNotBlank() }
            ?: host.storage.get(key)?.takeIf { it.isNotBlank() }
            ?: fallback

    override val signIn = SignInSpec(
        startUrl = "https://music.apple.com/library/playlists",
        origins = listOf("https://music.apple.com", "https://idmsa.apple.com", "https://authorize.music.apple.com", "https://www.apple.com"),
        sessionOrigins = setOf("https://music.apple.com"),
        desktopSite = false,
        title = "Sign in to Apple Music",
        subtitle = "Sign in with your Apple ID to capture your media-user-token automatically.",
    )

    override fun accountState(): AccountState {
        val token = setting(KEY_MEDIA_USER_TOKEN).trim()
        return if (token.isNotEmpty()) AccountState.SignedIn("Apple Music Connected") else AccountState.SignedOut
    }

    override fun onSignInHeader(name: String, value: String, url: String): Boolean {
        if (name.equals("media-user-token", ignoreCase = true) && value.isNotBlank()) {
            host.storage.set(KEY_MEDIA_USER_TOKEN, value.trim())
            return true
        }
        if (name.equals("cookie", ignoreCase = true)) {
            val match = Regex("""media-user-token=([^;\s]+)""").find(value)
            val token = match?.groupValues?.getOrNull(1)?.trim()
            if (!token.isNullOrEmpty()) {
                host.storage.set(KEY_MEDIA_USER_TOKEN, token)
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
            default = "https://g61-nuvio-beta.hf.space",
            hint = "Local or remote FairPlay wrapper URL for Lossless / Hi-Res / Atmos",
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
            default = "us",
            hint = "2-letter Apple Music storefront code (e.g. us, gb, jp, in)",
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

    private fun searchFirstTrack(query: TrackQuery): MatchedTrack? {
        val storefront = setting(KEY_STOREFRONT, "us").trim().ifEmpty { "us" }
        val q = URLEncoder.encode("${query.title} ${query.artists.joinToString(" ")}".trim(), "UTF-8")
        val url = "https://itunes.apple.com/search?term=$q&country=$storefront&media=music&entity=song&limit=5"
        val res = runCatching { host.http(HttpRequest(url = url)) }.getOrNull() ?: return null
        if (res.code !in 200..299) return null

        val root = runCatching { json.parseToJsonElement(res.text).jsonObject }.getOrNull() ?: return null
        val results = root["results"] as? JsonArray ?: return null
        val obj = results.firstOrNull()?.jsonObject ?: return null
        val id = obj["trackId"]?.jsonPrimitive?.content ?: return null
        val title = obj["trackName"]?.jsonPrimitive?.content ?: return null
        val artist = obj["artistName"]?.jsonPrimitive?.content ?: ""
        val album = obj["collectionName"]?.jsonPrimitive?.content
        val durationMs = obj["trackTimeMillis"]?.jsonPrimitive?.content?.toLongOrNull() ?: 0L
        return MatchedTrack(
            id = id,
            title = title,
            artist = artist,
            album = album,
            durationMs = durationMs,
            confidence = 0.9f,
        )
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

        val matched = searchFirstTrack(track)
        if (matched == null) {
            report?.invoke(DiagnosticStep("Resolved Quality", false, "Track not found on Apple Music"))
            return ResolveResult.NotFound("No matching Apple Music track found for '${track.title}'.")
        }

        val fallback = setting(KEY_FALLBACK_ON_ERROR, "true").toBooleanStrictOrNull() ?: true
        var lastError = "No stream resolved"
        val tried = mutableListOf<String>()

        for (tier in order) {
            val attempt = resolveTier(matched, tier)
            if (attempt is ResolveResult.Found) {
                val summary = if (tried.isEmpty()) {
                    "${tier.label} (primary)"
                } else {
                    "${tier.label} (fallback after: ${tried.joinToString("; ")})"
                }
                report?.invoke(DiagnosticStep("Resolved Quality", true, summary))
                return attempt
            }
            val reason = (attempt as? ResolveResult.Unavailable)?.reason ?: "Unavailable"
            tried += "${tier.label}: $reason"
            lastError = reason
            if (!fallback) {
                report?.invoke(DiagnosticStep("Resolved Quality", false, "${tier.label} failed: $reason"))
                return attempt
            }
        }

        report?.invoke(DiagnosticStep("Resolved Quality", false, tried.joinToString(" | ")))
        return ResolveResult.Unavailable(lastError)
    }

    private fun resolveTier(matched: MatchedTrack, tier: QualityTier): ResolveResult {
        val wrapperUrl = setting(KEY_WRAPPER_URL).trim().trimEnd('/')
        if (wrapperUrl.isEmpty()) {
            return ResolveResult.Unavailable("Wrapper Server URL is not configured for ${tier.label}.")
        }

        val token = setting(KEY_MEDIA_USER_TOKEN).trim()
        val auth = setting(KEY_WRAPPER_AUTH).trim()
        val storefront = setting(KEY_STOREFRONT, "us").trim().ifEmpty { "us" }

        val headers = buildMap {
            if (auth.isNotEmpty()) put("Authorization", "Bearer $auth")
            if (token.isNotEmpty()) put("Media-User-Token", token)
        }

        val endpoint = "$wrapperUrl/api/v1/stream?id=${matched.id}&quality=${tier.codecHint}&storefront=$storefront"
        val res = runCatching { host.http(HttpRequest(url = endpoint, headers = headers)) }
            .getOrElse { return ResolveResult.Unavailable("Wrapper unreachable: ${it.message}") }

        if (res.code !in 200..299) {
            return ResolveResult.Unavailable("Wrapper returned HTTP ${res.code} for ${tier.label}")
        }

        val body = runCatching { json.parseToJsonElement(res.text).jsonObject }.getOrNull()
            ?: return ResolveResult.Unavailable("Invalid JSON from wrapper")

        val streamUrl = body["url"]?.jsonPrimitive?.content
            ?: return ResolveResult.Unavailable("Wrapper response missing 'url' for ${tier.label}")

        val format = when (body["format"]?.jsonPrimitive?.content?.lowercase()) {
            "hls" -> StreamFormat.Hls
            "dash" -> StreamFormat.Dash
            else -> StreamFormat.Progressive
        }

        val codec = when (tier) {
            QualityTier.HI_RES_LOSSLESS, QualityTier.LOSSLESS -> "ALAC"
            QualityTier.ATMOS -> "Atmos"
            QualityTier.AAC_HQ -> "AAC"
            QualityTier.AAC_HE -> "HE-AAC"
        }

        return ResolveResult.Found(
            SourceStream(
                url = streamUrl,
                format = format,
                headers = headers,
                sourceLabel = "Apple Music",
                qualityLabel = tier.label,
                matched = matched,
                codec = codec,
            )
        )
    }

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

        val token = setting(KEY_MEDIA_USER_TOKEN).trim()
        report(
            DiagnosticStep(
                name = "Apple Music Token",
                ok = token.isNotEmpty(),
                detail = if (token.isNotEmpty()) "media-user-token configured" else "Missing media-user-token",
            )
        )

        val wrapperUrl = setting(KEY_WRAPPER_URL).trim().trimEnd('/')
        val wrapperOk = if (wrapperUrl.isEmpty()) {
            false
        } else {
            runCatching { host.http(HttpRequest(url = "$wrapperUrl/health")).code in 200..299 }.getOrDefault(false)
        }
        report(
            DiagnosticStep(
                name = "Wrapper Server",
                ok = wrapperOk,
                detail = if (wrapperOk) "Reachable at $wrapperUrl" else "Unreachable or not configured ($wrapperUrl)",
            )
        )

        return resolveInternal(track, picks, report)
    }

    companion object {
        const val ID = "applemusic-lossless"
        const val KEY_WRAPPER_URL = "wrapper_url"
        const val KEY_WRAPPER_AUTH = "wrapper_auth"
        const val KEY_MEDIA_USER_TOKEN = "media_user_token"
        const val KEY_STOREFRONT = "storefront"
        const val KEY_FALLBACK_ON_ERROR = "fallback_on_wrapper_error"
        const val KEY_TIER_1 = "tier_1"
        const val KEY_TIER_2 = "tier_2"
        const val KEY_TIER_3 = "tier_3"
        const val KEY_TIER_4 = "tier_4"
        const val KEY_TIER_5 = "tier_5"
    }
}
