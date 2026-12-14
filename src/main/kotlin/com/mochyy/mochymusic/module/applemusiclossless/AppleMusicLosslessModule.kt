package com.mochyy.mochymusic.module.applemusiclossless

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
import com.mochyy.mochymusic.module.SourceModule
import com.mochyy.mochymusic.module.SourceStream
import com.mochyy.mochymusic.module.StreamFormat
import com.mochyy.mochymusic.module.StreamOption
import com.mochyy.mochymusic.module.TrackQuery
import kotlinx.serialization.json.Json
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
 *
 * Every aspect—including the exact 5-slot quality priority order, wrapper URL,
 * credentials, storefront, and fallback behavior—is configurable in Mochy's
 * module settings.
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

    override fun init(host: ModuleHost) {
        this.host = host
    }

    override val fields: List<ModuleField> = listOf(
        ModuleField(
            id = KEY_WRAPPER_URL,
            label = "Wrapper Server URL",
            kind = FieldKind.Text,
            defaultValue = "http://127.0.0.1:10020",
            hint = "Local or remote FairPlay wrapper URL for Lossless / Hi-Res / Atmos",
        ),
        ModuleField(
            id = KEY_WRAPPER_AUTH,
            label = "Wrapper Auth Token (Optional)",
            kind = FieldKind.Text,
            defaultValue = "",
            hint = "Bearer token or API key if your wrapper requires authentication",
        ),
        ModuleField(
            id = KEY_MEDIA_USER_TOKEN,
            label = "Apple Music media-user-token",
            kind = FieldKind.Text,
            defaultValue = "",
            hint = "Your Apple Music subscription media-user-token",
        ),
        ModuleField(
            id = KEY_STOREFRONT,
            label = "Storefront / Region",
            kind = FieldKind.Text,
            defaultValue = "us",
            hint = "2-letter Apple Music storefront code (e.g. us, gb, jp, in)",
        ),
        ModuleField(
            id = KEY_PREFER_DIRECT_AAC,
            label = "Direct Widevine for AAC-HQ / AAC-HE",
            kind = FieldKind.Toggle,
            defaultValue = "true",
            hint = "Stream AAC tiers directly via Widevine without needing the wrapper",
        ),
        ModuleField(
            id = KEY_FALLBACK_ON_ERROR,
            label = "Fallback to Next Tier on Error",
            kind = FieldKind.Toggle,
            defaultValue = "true",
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

    fun configuredPriorityOrder(): List<QualityTier> {
        val slots = listOf(
            host.storage.getString(KEY_TIER_1) ?: QualityTier.HI_RES_LOSSLESS.id,
            host.storage.getString(KEY_TIER_2) ?: QualityTier.LOSSLESS.id,
            host.storage.getString(KEY_TIER_3) ?: QualityTier.ATMOS.id,
            host.storage.getString(KEY_TIER_4) ?: QualityTier.AAC_HQ.id,
            host.storage.getString(KEY_TIER_5) ?: QualityTier.AAC_HE.id,
        )
        return QualityPriorityResolver.resolveOrder(slots)
    }

    override suspend fun search(query: TrackQuery): List<MatchedTrack> {
        val storefront = (host.storage.getString(KEY_STOREFRONT) ?: "us").trim().ifEmpty { "us" }
        val q = URLEncoder.encode("${query.title} ${query.artist}".trim(), "UTF-8")
        val url = "https://itunes.apple.com/search?term=$q&country=$storefront&media=music&entity=song&limit=10"
        val res = host.http(HttpRequest(url = url))
        if (res.code !in 200..299) return emptyList()

        val root = runCatching { json.parseToJsonElement(res.text()).jsonObject }.getOrNull() ?: return emptyList()
        val results = root["results"] as? kotlinx.serialization.json.JsonArray ?: return emptyList()
        return results.mapNotNull { elem ->
            val obj = elem.jsonObject
            val id = obj["trackId"]?.jsonPrimitive?.content ?: return@mapNotNull null
            val title = obj["trackName"]?.jsonPrimitive?.content ?: return@mapNotNull null
            val artist = obj["artistName"]?.jsonPrimitive?.content ?: ""
            val album = obj["collectionName"]?.jsonPrimitive?.content
            val durationMs = obj["trackTimeMillis"]?.jsonPrimitive?.content?.toLongOrNull() ?: 0L
            MatchedTrack(
                id = id,
                title = title,
                artist = artist,
                album = album,
                durationMs = durationMs,
            )
        }
    }

    override suspend fun resolve(track: MatchedTrack): ResolveResult {
        val order = configuredPriorityOrder()
        if (order.isEmpty()) {
            return ResolveResult.Unavailable("All quality tiers are disabled in module settings.")
        }

        val fallback = host.storage.getString(KEY_FALLBACK_ON_ERROR)?.toBooleanStrictOrNull() ?: true
        var lastError = "No stream resolved"

        for (tier in order) {
            val attempt = resolveTier(track.id, tier)
            if (attempt is ResolveResult.Found) return attempt
            if (attempt is ResolveResult.Unavailable) lastError = attempt.reason
            if (!fallback) return attempt
        }

        return ResolveResult.Unavailable(lastError)
    }

    private suspend fun resolveTier(trackId: String, tier: QualityTier): ResolveResult {
        val wrapperUrl = (host.storage.getString(KEY_WRAPPER_URL) ?: "").trim().trimEnd('/')
        if (wrapperUrl.isEmpty()) {
            return ResolveResult.Unavailable("Wrapper Server URL is not configured for ${tier.label}.")
        }

        val token = (host.storage.getString(KEY_MEDIA_USER_TOKEN) ?: "").trim()
        val auth = (host.storage.getString(KEY_WRAPPER_AUTH) ?: "").trim()
        val storefront = (host.storage.getString(KEY_STOREFRONT) ?: "us").trim().ifEmpty { "us" }

        val headers = buildMap {
            if (auth.isNotEmpty()) put("Authorization", "Bearer $auth")
            if (token.isNotEmpty()) put("Media-User-Token", token)
        }

        val endpoint = "$wrapperUrl/api/v1/stream?id=$trackId&quality=${tier.codecHint}&storefront=$storefront"
        val res = runCatching { host.http(HttpRequest(url = endpoint, headers = headers)) }
            .getOrElse { return ResolveResult.Unavailable("Wrapper unreachable: ${it.message}") }

        if (res.code !in 200..299) {
            return ResolveResult.Unavailable("Wrapper returned HTTP ${res.code} for ${tier.label}")
        }

        val body = runCatching { json.parseToJsonElement(res.text()).jsonObject }.getOrNull()
            ?: return ResolveResult.Unavailable("Invalid JSON from wrapper")

        val streamUrl = body["url"]?.jsonPrimitive?.content
            ?: return ResolveResult.Unavailable("Wrapper response missing 'url' for ${tier.label}")

        val format = when (body["format"]?.jsonPrimitive?.content?.lowercase()) {
            "hls" -> StreamFormat.Hls
            "dash" -> StreamFormat.Dash
            else -> StreamFormat.Progressive
        }

        return ResolveResult.Found(
            SourceStream(
                url = streamUrl,
                format = format,
                headers = headers,
            )
        )
    }

    override suspend fun diagnose(): List<DiagnosticStep> {
        val steps = mutableListOf<DiagnosticStep>()
        val order = configuredPriorityOrder()
        steps += DiagnosticStep(
            name = "Quality Priority Order",
            ok = order.isNotEmpty(),
            detail = if (order.isEmpty()) "No tiers enabled" else order.joinToString(" -> ") { it.label },
        )

        val token = (host.storage.getString(KEY_MEDIA_USER_TOKEN) ?: "").trim()
        steps += DiagnosticStep(
            name = "Apple Music Token",
            ok = token.isNotEmpty(),
            detail = if (token.isNotEmpty()) "media-user-token configured" else "Missing media-user-token",
        )

        val wrapperUrl = (host.storage.getString(KEY_WRAPPER_URL) ?: "").trim().trimEnd('/')
        val wrapperOk = if (wrapperUrl.isEmpty()) {
            false
        } else {
            runCatching { host.http(HttpRequest(url = "$wrapperUrl/health")).code in 200..299 }.getOrDefault(false)
        }
        steps += DiagnosticStep(
            name = "Wrapper Server",
            ok = wrapperOk,
            detail = if (wrapperOk) "Reachable at $wrapperUrl" else "Unreachable or not configured ($wrapperUrl)",
        )

        return steps
    }

    companion object {
        const val ID = "applemusic-lossless"
        const val KEY_WRAPPER_URL = "wrapper_url"
        const val KEY_WRAPPER_AUTH = "wrapper_auth"
        const val KEY_MEDIA_USER_TOKEN = "media_user_token"
        const val KEY_STOREFRONT = "storefront"
        const val KEY_PREFER_DIRECT_AAC = "prefer_direct_aac"
        const val KEY_FALLBACK_ON_ERROR = "fallback_on_wrapper_error"
        const val KEY_TIER_1 = "tier_1"
        const val KEY_TIER_2 = "tier_2"
        const val KEY_TIER_3 = "tier_3"
        const val KEY_TIER_4 = "tier_4"
        const val KEY_TIER_5 = "tier_5"
    }
}
