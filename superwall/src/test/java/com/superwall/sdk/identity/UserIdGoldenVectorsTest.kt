package com.superwall.sdk.identity

import com.superwall.sdk.misc.sha256MappedToRange
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Golden vectors shared with the iOS SDK (`Tests/SuperwallKitTests/Identity/Resources`), generated
 * from iOS. A user who signs in on both platforms must get the same `appUserId` and `seed`, so
 * the same audience buckets.
 */
class UserIdGoldenVectorsTest {
    private fun vectors(name: String) =
        Json
            .parseToJsonElement(
                requireNotNull(javaClass.getResource("/identity/$name")).readText(),
            ).jsonArray
            .map { it.jsonObject }

    @Test
    fun `seeds derived from user ids match iOS`() {
        val mismatches =
            vectors("user_id_seed_vectors.json").mapNotNull { vector ->
                val id = vector.getValue("id").jsonPrimitive.content
                val expected = vector.getValue("seed").jsonPrimitive.int
                val actual = id.sha256MappedToRange()
                if (actual == expected) null else "${Json.encodeToString(String.serializer(), id)}: expected $expected, got $actual"
            }
        assertEquals(emptyList<String>(), mismatches)
    }

    @Test
    fun `known seeds match iOS`() {
        assertEquals(48, "user".sha256MappedToRange())
        assertEquals(71, "supabase-user-123".sha256MappedToRange())
        assertEquals(98, "user-1".sha256MappedToRange())
    }

    @Test
    fun `user ids are sanitized as on iOS`() {
        val mismatches =
            vectors("user_id_sanitize_vectors.json").mapNotNull { vector ->
                val input = vector.getValue("input").jsonPrimitive.content
                val sanitized = vector.getValue("sanitized")
                val expected = if (sanitized is JsonNull) null else sanitized.jsonPrimitive.content
                val actual = IdentityLogic.sanitize(input)
                if (actual == expected) null else "${Json.encodeToString(String.serializer(), input)}: expected $expected, got $actual"
            }
        assertEquals(emptyList<String>(), mismatches)
    }
}
