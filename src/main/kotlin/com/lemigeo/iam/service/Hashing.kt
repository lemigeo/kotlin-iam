package com.lemigeo.iam.service

import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64

fun sha256Hex(raw: String): String =
    MessageDigest.getInstance("SHA-256").digest(raw.toByteArray()).joinToString("") { "%02x".format(it) }

/** URL 에 그대로 넣을 수 있는 256비트 랜덤 토큰 */
fun randomToken(random: SecureRandom): String {
    val bytes = ByteArray(32).also { random.nextBytes(it) }
    return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
}
