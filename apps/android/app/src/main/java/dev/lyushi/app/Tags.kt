package dev.lyushi.app

import org.json.JSONObject
import java.security.MessageDigest

/** 补足 Android 的 Unicode 空白集合中缺少的 NEL，与服务器的名称校验一致。 */
internal fun String.trimTagName(): String = trim { it.isWhitespace() || it == '\u0085' }

/** 两级名称独立保存。箭头只用于显示，原标签中也可以正常使用该字符。 */
internal data class TaskTag(val primary: String = "", val child: String = "") {
    fun label(): String = when {
        primary.isEmpty() -> "无标签"
        child.isEmpty() -> primary
        else -> "$primary › $child"
    }

    fun write(target: JSONObject) {
        if (primary.isEmpty()) target.remove("tag") else target.put("tag", primary)
        if (primary.isEmpty() || child.isEmpty()) target.remove("childTag") else target.put("childTag", child)
    }

    companion object {
        fun read(target: JSONObject): TaskTag = TaskTag(target.optString("tag"), target.optString("childTag"))
    }
}

/** 一级标签保持历史散列，子级的命名空间、长度和 UTF-8 编码在三端及服务端一致。 */
internal fun tagIdentity(name: String, parentId: String): String {
    val content = if (parentId.isEmpty()) name else "${parentId.toByteArray(Charsets.UTF_8).size}:$parentId:$name"
    val hash = MessageDigest.getInstance("SHA-256").digest(content.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }
    return if (parentId.isEmpty()) hash else "sub-$hash"
}
