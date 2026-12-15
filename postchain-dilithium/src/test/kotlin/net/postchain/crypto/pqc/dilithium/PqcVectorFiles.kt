package net.postchain.crypto.pqc.dilithium

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import net.postchain.common.hexStringToByteArray
import java.util.zip.GZIPInputStream

/** Loads the JSON vector files under src/test/resources/pqc (gzip when the name ends in `.gz`). */
internal object PqcVectorFiles {
    private val mapper = ObjectMapper()

    fun load(name: String): JsonNode {
        val url = PqcVectorFiles::class.java.getResource("/pqc/$name")
                ?: throw IllegalStateException("Missing test resource /pqc/$name")
        return url.openStream().use { raw ->
            if (name.endsWith(".gz")) GZIPInputStream(raw).use { mapper.readTree(it) } else mapper.readTree(raw)
        }
    }

    fun JsonNode.bytes(field: String): ByteArray = get(field).asText().hexStringToByteArray()
    fun JsonNode.text(field: String): String = get(field).asText()
}
