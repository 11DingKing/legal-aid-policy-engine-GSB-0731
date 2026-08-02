package legalaid.support

import kotlinx.serialization.json.Json
import java.security.MessageDigest

/** Canonical JSON used for persistence and hashing (stable key order, defaults encoded). */
object AppJson {
    val instance: Json = Json {
        encodeDefaults = true
        explicitNulls = false
        ignoreUnknownKeys = false
        prettyPrint = false
    }
}

object Hashing {
    fun sha256(text: String): String =
        MessageDigest.getInstance("SHA-256")
            .digest(text.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
}
