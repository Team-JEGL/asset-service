package com.github.teamjegl.asset.domain

import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.ThreadLocalRandom

const val MAX_SAFE_INTEGER: Long = 9_007_199_254_740_991L

enum class PrincipalType { USER, GROUP, SYSTEM }

data class PrincipalRef(
    val type: PrincipalType,
    val id: UUID,
) {
    init {
        requireUuidV7(id)
    }
}

data class ResourceRef(
    val namespace: String,
    val type: String,
    val id: String,
) {
    init {
        valid(resourceNamePattern.matches(namespace))
        valid(resourceNamePattern.matches(type))
        valid(id.isNotEmpty() && id.length <= MAX_RESOURCE_ID_LENGTH)
    }

    private companion object {
        val resourceNamePattern = Regex("^[a-z][a-z0-9-]{1,39}$")
        const val MAX_RESOURCE_ID_LENGTH = 128
    }
}

class AssetFailure(
    val code: String,
) : RuntimeException(code)

fun valid(condition: Boolean) {
    if (!condition) throw AssetFailure("VALIDATION_FAILED")
}

private val uuid7Pattern = Regex("^[0-9a-f]{8}-[0-9a-f]{4}-7[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}$")
private val upperSnakeCodePattern = Regex("^[A-Z][A-Z0-9]*(_[A-Z0-9]+)+$")

fun isUuid7(value: String?): Boolean = value != null && uuid7Pattern.matches(value)

fun parseUuidV7(value: String?): UUID {
    valid(isUuid7(value))
    return UUID.fromString(requireNotNull(value))
}

fun requireUuidV7(id: UUID): UUID {
    valid(isUuid7(id.toString()))
    return id
}

fun isValidCode(value: String?): Boolean =
    value != null &&
        value.length <= MAX_CODE_LENGTH &&
        upperSnakeCodePattern.matches(value)

fun newId(): UUID {
    val random = ThreadLocalRandom.current()
    val high = (System.currentTimeMillis() shl 16) or 0x7000L or random.nextLong(0x1000)
    val low = random.nextLong().ushr(2) or Long.MIN_VALUE
    return UUID(high, low)
}

fun sha256Hex(input: String): String =
    MessageDigest
        .getInstance("SHA-256")
        .digest(input.toByteArray(Charsets.UTF_8))
        .joinToString("") { "%02x".format(it) }

private const val MAX_CODE_LENGTH = 64
