package moe.lolosia.keel.plugins.basic.biz.crypto

/**
 * OpenBSD 风格 Blowfish 口令哈希（bcrypt）。
 *
 * Native 走 `crypt_blowfish`（C，静态链接；见 `keel-thirdparty` 的 `bcrypt` 库），
 * JVM 调试回路走 at.favre.lib 的纯 Java 实现；两边都固定 `$2a$` 输出，
 * 库里既有的 `$2a$` / `$2b$` / `$2y$` 哈希都能校验。
 *
 * bcrypt 的 cost 10 是 2^10 轮 Eksblowfish，用 Kotlin 实现即便 release 也要数秒，
 * 所以两端都落到专用实现上。
 */
object BCrypt {

    /**
     * 用给定成本生成哈希。
     *
     * @param rounds 成本的 log2（有效范围 4..31，默认 10）
     */
    fun hash(password: String, rounds: Int = 10): String = bcryptHash(password, rounds)

    /** 校验明文与既有哈希是否匹配；比较过程不提前退出，格式非法返回 false。 */
    fun verify(password: String, hash: String): Boolean = bcryptVerify(password, hash)
}

internal expect fun bcryptHash(password: String, rounds: Int): String

internal expect fun bcryptVerify(password: String, hash: String): Boolean
