package legalaid.support

import kotlinx.serialization.json.Json
import java.security.MessageDigest

/**
 * Single JSON configuration used for both the HTTP layer and for computing content/snapshot
 * hashes. `encodeDefaults = true` so hashes are stable regardless of default values, and a
 * fixed class-discriminator keeps serialized shapes deterministic across runs.
 */
object AppJson {
    val instance: Json = Json {
        prettyPrint = false
        encodeDefaults = true
        ignoreUnknownKeys = false
        explicitNulls = true
    }
}

/** SHA-256 hex hashing used for content hashes, facts hashes and policy-set hashes. */
object Hashing {
    fun sha256(input: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(input.toByteArray(Charsets.UTF_8))
        return digest.joinToString("") { "%02x".format(it) }
    }
}
