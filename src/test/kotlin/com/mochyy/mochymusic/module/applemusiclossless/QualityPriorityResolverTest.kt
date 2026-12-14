package com.mochyy.mochymusic.module.applemusiclossless

import kotlin.test.Test
import kotlin.test.assertEquals

class QualityPriorityResolverTest {

    @Test
    fun `custom order atmos then hi-res then lossless then none`() {
        val result = QualityPriorityResolver.resolveOrder(
            listOf("atmos", "hi_res_lossless", "lossless", "none", "none")
        )
        assertEquals(
            listOf(QualityTier.ATMOS, QualityTier.HI_RES_LOSSLESS, QualityTier.LOSSLESS),
            result
        )
    }

    @Test
    fun `atmos only`() {
        val result = QualityPriorityResolver.resolveOrder(
            listOf("atmos", "none", "none", "none", "none")
        )
        assertEquals(listOf(QualityTier.ATMOS), result)
    }

    @Test
    fun `aac he only`() {
        val result = QualityPriorityResolver.resolveOrder(
            listOf("aac_he", "none", "none", "none", "none")
        )
        assertEquals(listOf(QualityTier.AAC_HE), result)
    }

    @Test
    fun `deduplicates repeated tiers while preserving first occurrence`() {
        val result = QualityPriorityResolver.resolveOrder(
            listOf("lossless", "atmos", "lossless", "aac_hq", "atmos")
        )
        assertEquals(
            listOf(QualityTier.LOSSLESS, QualityTier.ATMOS, QualityTier.AAC_HQ),
            result
        )
    }
}
