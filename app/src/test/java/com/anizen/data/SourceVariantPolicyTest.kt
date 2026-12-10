package com.anizen.data

import com.anizen.data.model.Category
import com.anizen.data.model.SourceVariant
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class SourceVariantPolicyTest {
    @Test
    fun routeKeysPreserveExactSubtitleChoiceAcrossHistoryAndNotifications() {
        assertEquals(SourceVariant.HARD_SUB, SourceVariant.fromRoute("hsub"))
        assertEquals(SourceVariant.SOFT_SUB, SourceVariant.fromRoute("ssub"))
        assertEquals(SourceVariant.DUB, SourceVariant.fromRoute("dub"))
        assertEquals(SourceVariant.GENERIC_SUB, SourceVariant.fromRoute("sub"))
        assertEquals("sub", SourceVariant.HARD_SUB.api)
        assertEquals("ssub", SourceVariant.SOFT_SUB.api)
    }

    @Test
    fun activeProvidersUseGenericSubtitleAndDubRoutes() {
        for (provider in listOf("animeav1", "animetosho", "tsukihime")) {
            assertEquals(listOf(SourceVariant.GENERIC_SUB), ProviderCatalog.sourceVariants(provider, Category.SUB))
            assertEquals(listOf(SourceVariant.DUB), ProviderCatalog.sourceVariants(provider, Category.DUB))
        }
    }
}