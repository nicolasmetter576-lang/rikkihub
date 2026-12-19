package me.rerere.rikkihub.data.creator

import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Test

class CreatorCanonicalizerTest {

    @Test
    fun `digest is canonical and order-insensitive`() {
        val a = buildJsonObject { put("b", 1); put("a", "x") }
        val b = buildJsonObject { put("a", "x"); put("b", 1) }
        assertEquals(
            me.rerere.rikkihub.data.creator.session.CreatorCanonicalizer.canonicalDigest(a),
            me.rerere.rikkihub.data.creator.session.CreatorCanonicalizer.canonicalDigest(b),
        )
    }
}
