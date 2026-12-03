// SPDX-License-Identifier: AGPL-3.0-or-later
package com.soreverse.mcp.core

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.security.MessageDigest

/**
 * 可复用的 Frida hook 脚本库。
 *
 * 动机：frida_hook / frida_script 每次都要求把 JS 源码内联进参数，用过即丢。
 * 实际调试里同一段 SSL pinning bypass、dlopen 记录、文件访问记录脚本会反复
 * 使用，所以把它们当资产存到 filesDir/hook_scripts/，按名字取用。
 *
 * 刻意不引 Room：只有几十条元数据，JSON 足够，也避免为一个附属功能引入
 * 注解处理器和 schema 迁移。所有写入都是 tmp + rename，中途被杀不会留下
 * 半截 index。
 */
class HookScriptStore(private val context: Context) {

    private val dir = File(context.filesDir, "hook_scripts")
    private val indexFile = File(dir, "index.json")
    private val lock = Any()

    /** 只接受安全文件名，杜绝 `../` 和路径分隔符进入文件系统调用。 */
    private val allowedName = Regex("^[A-Za-z0-9._-]{1,64}$")

    /**
     * 首次使用时把 assets 里的示例脚本铺到私有目录。
     *
     * 放在 assets 而不是 Kotlin 字符串常量里：JS 里的 `$`、反引号、模板串
     * 在 Kotlin 字符串里要逐个转义，改一个字符都可能编译失败；assets 文件
     * 可以原样保存，也方便以后直接替换。
     */
    fun ensureSeeded() {
        synchronized(lock) {
            if (indexFile.isFile) return
            val manifest = runCatching {
                context.assets.open("hook_scripts/index.json")
                    .bufferedReader().use { it.readText() }
            }.getOrNull() ?: return
            val seeds = runCatching {
                JSONObject(manifest).optJSONArray("scripts")
            }.getOrNull() ?: return
            if (!dir.exists()) dir.mkdirs()
            val entries = JSONArray()
            val now = System.currentTimeMillis()
            for (i in 0 until seeds.length()) {
                val seed = seeds.optJSONObject(i) ?: continue
                val fileName = seed.optString("file")
                if (fileName.isBlank()) continue
                val body = runCatching {
                    context.assets.open("hook_scripts/$fileName")
                        .bufferedReader().use { it.readText() }
                }.getOrNull() ?: continue
                File(dir, fileName).writeText(body)
                entries.put(
                    JSONObject()
                        .put("name", seed.optString("name", fileName.removeSuffix(".js")))
                        .put("file", fileName)
                        .put("tags", seed.optString("tags"))
                        .put("description", seed.optString("description"))
                        .put("size", body.toByteArray().size)
                        .put("sha256", sha256Of(body))
                        .put("createdAt", now)
                        .put("updatedAt", now)
                )
            }
            if (entries.length() > 0) writeIndex(JSONObject().put("scripts", entries))
        }
    }

    fun save(name: String, source: String, tags: String): JSONObject {
        val clean = name.trim()
        require(allowedName.matches(clean)) { "script name must match [A-Za-z0-9._-]{1,64}" }
        require(source.isNotBlank()) { "script source is empty" }
        synchronized(lock) {
            if (!dir.exists()) dir.mkdirs()
            val body = File(dir, "$clean.js")
            val tmp = File(dir, "$clean.js.tmp")
            tmp.writeText(source)
            if (!tmp.renameTo(body)) {
                tmp.delete()
                throw IllegalStateException("cannot write $clean.js")
            }
            val now = System.currentTimeMillis()
            val entry = JSONObject()
                .put("name", clean)
                .put("file", body.name)
                .put("tags", tags.trim())
                .put("size", source.toByteArray().size)
                .put("sha256", sha256Of(source))
                .put("updatedAt", now)
            val previous = readIndex().optJSONArray("scripts") ?: JSONArray()
            val out = JSONArray()
            var replaced = false
            for (i in 0 until previous.length()) {
                val old = previous.optJSONObject(i) ?: continue
                if (old.optString("name") == clean) {
                    entry.put("createdAt", old.optLong("createdAt", now))
                    out.put(entry)
                    replaced = true
                } else {
                    out.put(old)
                }
            }
            if (!replaced) {
                entry.put("createdAt", now)
                out.put(entry)
            }
            writeIndex(JSONObject().put("scripts", out))
            return entry
        }
    }

    fun list(includeSource: Boolean): JSONArray {
        ensureSeeded()
        synchronized(lock) {
            val scripts = readIndex().optJSONArray("scripts") ?: return JSONArray()
            val out = JSONArray()
            for (i in 0 until scripts.length()) {
                val item = scripts.optJSONObject(i) ?: continue
                val copy = JSONObject(item.toString())
                if (includeSource) {
                    val file = File(dir, item.optString("file"))
                    if (file.isFile) copy.put("source", file.readText())
                }
                out.put(copy)
            }
            return out
        }
    }

    fun get(name: String): JSONObject? {
        val clean = name.trim()
        if (!allowedName.matches(clean)) return null
        synchronized(lock) {
            val scripts = readIndex().optJSONArray("scripts") ?: return null
            for (i in 0 until scripts.length()) {
                val item = scripts.optJSONObject(i) ?: continue
                if (item.optString("name") != clean) continue
                val copy = JSONObject(item.toString())
                val file = File(dir, item.optString("file"))
                if (file.isFile) copy.put("source", file.readText())
                return copy
            }
            return null
        }
    }

    fun readSource(name: String): String? {
        val clean = name.trim()
        if (!allowedName.matches(clean)) return null
        synchronized(lock) {
            val file = File(dir, "$clean.js")
            return if (file.isFile) file.readText() else null
        }
    }

    fun delete(name: String): Boolean {
        val clean = name.trim()
        if (!allowedName.matches(clean)) return false
        synchronized(lock) {
            val scripts = readIndex().optJSONArray("scripts") ?: return false
            val out = JSONArray()
            var removed = false
            for (i in 0 until scripts.length()) {
                val item = scripts.optJSONObject(i) ?: continue
                if (item.optString("name") == clean) {
                    File(dir, item.optString("file")).delete()
                    removed = true
                } else {
                    out.put(item)
                }
            }
            if (removed) writeIndex(JSONObject().put("scripts", out))
            return removed
        }
    }

    private fun readIndex(): JSONObject {
        if (!indexFile.isFile) return JSONObject().put("scripts", JSONArray())
        return runCatching { JSONObject(indexFile.readText()) }
            .getOrElse { JSONObject().put("scripts", JSONArray()) }
    }

    private fun writeIndex(index: JSONObject) {
        if (!dir.exists()) dir.mkdirs()
        val tmp = File(dir, "index.json.tmp")
        tmp.writeText(index.toString())
        if (!tmp.renameTo(indexFile)) {
            tmp.delete()
        }
    }

    private fun sha256Of(text: String): String =
        MessageDigest.getInstance("SHA-256").digest(text.toByteArray())
            .joinToString("") { "%02x".format(it) }
}
