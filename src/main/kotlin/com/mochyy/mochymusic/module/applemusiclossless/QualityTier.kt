package com.mochyy.mochymusic.module.applemusiclossless

/**
 * Supported Apple Music audio quality tiers.
 *
 * - [HI_RES_LOSSLESS]: ALAC up to 24-bit / 192 kHz (requires FairPlay wrapper).
 * - [LOSSLESS]: ALAC 16-bit / 44.1 kHz – 24-bit / 48 kHz (requires FairPlay wrapper).
 * - [ATMOS]: Dolby Atmos EC-3 / AC-4 Spatial Audio (requires FairPlay wrapper).
 * - [AAC_HQ]: AAC 256 kbps (playable via direct Widevine or wrapper).
 * - [AAC_HE]: HE-AAC 64 kbps low-bandwidth stream (playable via direct Widevine or wrapper).
 */
enum class QualityTier(
    val id: String,
    val label: String,
    val description: String,
    val requiresWrapper: Boolean,
    val codecHint: String,
) {
    HI_RES_LOSSLESS(
        id = "hi_res_lossless",
        label = "Hi-Res Lossless (ALAC 24/192)",
        description = "Up to 24-bit / 192 kHz ALAC via wrapper",
        requiresWrapper = true,
        codecHint = "alac-hires",
    ),
    LOSSLESS(
        id = "lossless",
        label = "Lossless (ALAC 16/44.1 - 24/48)",
        description = "CD-quality / 24-bit ALAC via wrapper",
        requiresWrapper = true,
        codecHint = "alac",
    ),
    ATMOS(
        id = "atmos",
        label = "Dolby Atmos (Spatial Audio)",
        description = "EC-3 / AC-4 Dolby Atmos via wrapper",
        requiresWrapper = true,
        codecHint = "ec3",
    ),
    AAC_HQ(
        id = "aac_hq",
        label = "AAC High Quality (256 kbps)",
        description = "256 kbps AAC (direct Widevine or wrapper)",
        requiresWrapper = false,
        codecHint = "aac-lc",
    ),
    AAC_HE(
        id = "aac_he",
        label = "AAC Low Quality / HE (64 kbps)",
        description = "64 kbps HE-AAC (direct Widevine or wrapper)",
        requiresWrapper = false,
        codecHint = "he-aac",
    );

    companion object {
        const val NONE_ID = "none"

        fun fromId(id: String?): QualityTier? =
            entries.firstOrNull { it.id == id }
    }
}

/**
 * Resolves the ordered list of [QualityTier]s from the 5 configurable priority slots.
 * Duplicate selections and disabled ("none") slots are ignored, preserving order.
 */
object QualityPriorityResolver {
    fun resolveOrder(slotIds: List<String?>): List<QualityTier> {
        val seen = LinkedHashSet<QualityTier>()
        for (id in slotIds) {
            val tier = QualityTier.fromId(id) ?: continue
            seen.add(tier)
        }
        return seen.toList()
    }
}
