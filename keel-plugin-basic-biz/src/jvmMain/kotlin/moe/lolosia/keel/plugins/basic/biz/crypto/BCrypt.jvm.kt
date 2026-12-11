package moe.lolosia.keel.plugins.basic.biz.crypto

import at.favre.lib.crypto.bcrypt.BCrypt as FavreBCrypt

/**
 * JVM bcrypt：用 at.favre.lib 的纯 Java 实现（与 Native 的 crypt_blowfish 同为 OpenBSD bcrypt）。
 *
 * 默认输出 `$2a$`；校验时接受 `$2a$` / `$2b$` / `$2y$`。
 */
internal actual fun bcryptHash(password: String, rounds: Int): String {
    require(rounds in 4..31) { "log_rounds out of range (4..31): $rounds" }
    return FavreBCrypt.withDefaults().hashToString(rounds, password.toCharArray())
}

internal actual fun bcryptVerify(password: String, hash: String): Boolean = runCatching {
    FavreBCrypt.verifyer().verify(password.toCharArray(), hash.toCharArray()).verified
}.getOrDefault(false)
