package com.mochyy.mochymusic.module.applemusiclossless

import com.mochyy.mochymusic.module.DiagnosticStep
import com.mochyy.mochymusic.module.FieldKind
import com.mochyy.mochymusic.module.HttpRequest
import com.mochyy.mochymusic.module.ModuleFeature
import com.mochyy.mochymusic.module.ModuleField
import com.mochyy.mochymusic.module.ModuleFields
import com.mochyy.mochymusic.module.ModuleHost
import com.mochyy.mochymusic.module.ModuleIdentity
import com.mochyy.mochymusic.module.ModuleInfo
import com.mochyy.mochymusic.module.ResolveResult
import com.mochyy.mochymusic.module.SourceModule
import com.mochyy.mochymusic.module.TrackQuery

/**
 * Lightweight 64 kbps HE-AAC Apple Music source module using direct Widevine only (no Hiro/wrapper).
 * Shares authentication with the head [AppleMusicLosslessModule] via [AppleTokenBridge].
 */
class HeAppleMusicModule : SourceModule, ModuleFields, ModuleIdentity {

    override val info = ModuleInfo(
        id = ID,
        name = "HE Apple Music",
        version = "1.3.0",
        description = "Streams Apple Music in 64 kbps HE-AAC directly via Widevine (no wrapper).",
    )

    override val adds: Set<ModuleFeature> = setOf(ModuleFeature.AudioSource)
    override val category: String = "integrations"
    override val flairs: List<String> = listOf("HE-AAC", "64kbps", "Widevine")

    private lateinit var host: ModuleHost
    @Volatile
    private var fieldValues: Map<String, String> = emptyMap()

    private val delegate = AppleMusicLosslessModule(
        moduleId = ID,
        moduleName = "HE Apple Music",
        isHead = false,
    )

    override fun attach(host: ModuleHost) {
        this.host = host
        delegate.attach(host)
    }

    override fun onFields(values: Map<String, String>) {
        fieldValues = values
        delegate.onFields(
            values + mapOf(
                AppleMusicLosslessModule.KEY_WRAPPER_URL to "",
                AppleMusicLosslessModule.KEY_FALLBACK_ON_ERROR to "false",
                AppleMusicLosslessModule.KEY_TIER_1 to QualityTier.AAC_HE.id,
                AppleMusicLosslessModule.KEY_TIER_2 to QualityTier.NONE_ID,
                AppleMusicLosslessModule.KEY_TIER_3 to QualityTier.NONE_ID,
                AppleMusicLosslessModule.KEY_TIER_4 to QualityTier.NONE_ID,
                AppleMusicLosslessModule.KEY_TIER_5 to QualityTier.NONE_ID,
            )
        )
    }

    override val fields: List<ModuleField> = listOf(
        ModuleField(
            id = AppleMusicLosslessModule.KEY_MEDIA_USER_TOKEN,
            label = "Apple Music media-user-token (Optional)",
            kind = FieldKind.Text,
            default = "",
            hint = "Shared automatically from Apple Music",
        ),
        ModuleField(
            id = AppleMusicLosslessModule.KEY_STOREFRONT,
            label = "Storefront / Region",
            kind = FieldKind.Text,
            default = "in",
            hint = "2-letter Apple Music storefront code (e.g. in, us, gb)",
        ),
    )

    override suspend fun resolve(track: TrackQuery, picks: Map<String, String>): ResolveResult =
        delegate.resolve(
            track,
            mapOf(
                AppleMusicLosslessModule.KEY_TIER_1 to QualityTier.AAC_HE.id,
                AppleMusicLosslessModule.KEY_TIER_2 to QualityTier.NONE_ID,
                AppleMusicLosslessModule.KEY_TIER_3 to QualityTier.NONE_ID,
                AppleMusicLosslessModule.KEY_TIER_4 to QualityTier.NONE_ID,
                AppleMusicLosslessModule.KEY_TIER_5 to QualityTier.NONE_ID,
            ),
        )

    override suspend fun diagnose(
        track: TrackQuery,
        picks: Map<String, String>,
        report: (DiagnosticStep) -> Unit,
    ): ResolveResult {
        val token = (fieldValues[AppleMusicLosslessModule.KEY_MEDIA_USER_TOKEN]?.takeIf { it.isNotBlank() }
            ?: host.storage.get(AppleMusicLosslessModule.KEY_MEDIA_USER_TOKEN)?.takeIf { it.isNotBlank() }
            ?: AppleTokenBridge.userToken).trim()
        report(
            DiagnosticStep(
                name = "Apple Music Token",
                ok = token.isNotEmpty(),
                detail = if (token.isNotEmpty()) "Shared token available" else "Sign in on Apple Music first",
            )
        )
        return resolve(track, picks)
    }

    companion object {
        const val ID = "applemusic-he"
    }
}
