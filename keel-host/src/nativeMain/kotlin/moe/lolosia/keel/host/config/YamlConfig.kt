package moe.lolosia.keel.host.config

import kotlinx.serialization.KSerializer
import kotlinx.serialization.json.*
import moe.lolosia.keel.api.config.Config

/**
 * 文件级 [Config]：读走 [YamlDocument]，写合并后按原文编辑再原子落盘。
 *
 * 缺失路径的语义与接口约定一致：目标类型可空返回 null，否则抛 [NoSuchElementException]。
 */
internal class YamlConfig(private val file: String) : Config {

    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    private var document: YamlDocument? = null

    override fun <T> read(serializer: KSerializer<T>, path: String): T {
        val node = resolve(document().root, path)
        if (node == null) {
            if (serializer.descriptor.isNullable) {
                @Suppress("UNCHECKED_CAST")
                return null as T
            }
            throw NoSuchElementException("配置缺少路径：$file:$path")
        }
        return json.decodeFromJsonElement(serializer, node)
    }

    override fun <T> write(serializer: KSerializer<T>, value: T, path: String) {
        val incoming = json.encodeToJsonElement(serializer, value)
        val current = document()
        val merged = mergeAt(current.root, path.split('.').filter { it.isNotEmpty() }, incoming)
        val text = dedupeTopLevelKeys(current.render(merged))
        ConfigFs.writeText(file, text)
        document = YamlDocument.parse(text)
    }

    /** 写入即落盘，没有待提交的缓冲。 */
    override fun save() = Unit

    override fun reload() {
        document = null
    }

    private fun document(): YamlDocument {
        document?.let { return it }
        val raw = ConfigFs.readTextOrNull(file) ?: ""
        val cleaned = dedupeTopLevelKeys(raw)
        if (cleaned != raw) {
            // 历史写入可能留下重复顶层配置节（如 translate:），KAML 会抛 Duplicate key；保留最后一段并修复落盘。
            ConfigFs.writeText(file, cleaned)
        }
        return YamlDocument.parse(cleaned).also { document = it }
    }

    private fun resolve(root: JsonElement, path: String): JsonElement? {
        if (path.isBlank()) return root
        var current = root
        for (segment in path.split('.')) {
            if (segment.isEmpty()) continue
            current = (current as? JsonObject)?.get(segment) ?: return null
        }
        return current
    }

    private fun mergeAt(root: JsonElement, path: List<String>, value: JsonElement): JsonElement {
        if (path.isEmpty()) return merge(root, value)
        val obj = root as? JsonObject ?: JsonObject(emptyMap())
        val key = path.first()
        val updated = obj.toMutableMap().apply {
            put(key, mergeAt(obj[key] ?: JsonNull, path.drop(1), value))
        }
        return JsonObject(updated)
    }

    /** 对象逐键合并，标量 / 序列整体替换；未出现在新值里的键保持原样。 */
    private fun merge(old: JsonElement?, incoming: JsonElement): JsonElement {
        if (old is JsonObject && incoming is JsonObject) {
            val result = old.toMutableMap()
            incoming.forEach { (key, value) -> result[key] = merge(old[key], value) }
            return JsonObject(result)
        }
        return incoming
    }
}

/** 修复 YAML 文本中的重复顶层键：同名的多个顶层块只保留最后一段，避免 KAML 解析抛 Duplicate key。 */
private fun dedupeTopLevelKeys(text: String): String {
    if (text.isBlank()) return text
    val lines = text.split('\n').toMutableList()
    val trailingNewline = lines.isNotEmpty() && lines.last().isEmpty()
    if (trailingNewline) lines.removeAt(lines.lastIndex)

    val firstContent = lines.indexOfFirst {
        val t = it.trim()
        t.isNotEmpty() && !t.startsWith("#") && t != "---"
    }
    if (firstContent < 0) return text
    val topIndent = lines[firstContent].indexOfFirst { it != ' ' && it != '\t' }

    data class Block(val key: String, val start: Int)
    val blocks = mutableListOf<Block>()
    for (i in firstContent until lines.size) {
        val line = lines[i]
        val t = line.trim()
        if (t.isEmpty() || t.startsWith("#")) continue
        val indent = line.indexOfFirst { it != ' ' && it != '\t' }
        if (indent != topIndent || t.startsWith("-")) continue
        val colon = t.indexOf(':')
        if (colon <= 0) continue
        val key = t.substring(0, colon).trim().trim('"').trim('\'')
        if (key.isNotEmpty()) blocks += Block(key, i)
    }
    if (blocks.isEmpty()) return text

    val lastIndex = mutableMapOf<String, Int>()
    blocks.forEachIndexed { index, block -> lastIndex[block.key] = index }
    val drop = BooleanArray(lines.size)
    for (index in blocks.indices) {
        val block = blocks[index]
        if (lastIndex[block.key] == index) continue
        val end = if (index + 1 < blocks.size) blocks[index + 1].start else lines.size
        for (j in block.start until end) drop[j] = true
    }
    if (drop.none { it }) return text
    val kept = lines.filterIndexed { index, _ -> !drop[index] }
    return kept.joinToString("\n") + if (trailingNewline) "\n" else ""
}
