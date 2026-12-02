package me.rerere.search

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test

class SearchServiceOptionsTypesTest {
    @Test
    fun everySubclassIsRegistered() {
        val missing = SearchServiceOptions::class.sealedSubclasses.filterNot { it in SearchServiceOptions.TYPES }
        assertEquals("not registered in SearchServiceOptions.TYPES", emptyList<Any>(), missing.map { it.simpleName })
    }

    @Test
    fun factoriesCreateTheirOwnTypeWithFreshIds() {
        SearchServiceOptions.TYPES.forEach { (type, entry) ->
            val first = entry.create()
            assertEquals(entry.displayName, type, first::class)
            assertEquals(entry.displayName, first.displayName)
            assertNotEquals(entry.displayName, first.id, entry.create().id)
        }
    }
}
