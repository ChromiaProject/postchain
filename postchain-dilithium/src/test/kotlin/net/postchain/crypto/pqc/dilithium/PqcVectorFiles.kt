package net.postchain.crypto.pqc.dilithium

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import net.postchain.common.hexStringToByteArray

/** Loads the JSON vector files under src/test/resources/pqc. */
internal object PqcVectorFiles {
    private val mapper = ObjectMapper()

    fun load(name: String): JsonNode {
        val url = PqcVectorFiles::class.java.getResource("/pqc/$name")
                ?: throw IllegalStateException("Missing test resource /pqc/$name")
        return url.openStream().use { mapper.readTree(it) }
    }

    fun JsonNode.bytes(field: String): ByteArray = get(field).asText().hexStringToByteArray()
    fun JsonNode.text(field: String): String = get(field).asText()
}
