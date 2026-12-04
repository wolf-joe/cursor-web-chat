package ltd.yooo.cursorwebchat

import android.content.Context
import android.content.SharedPreferences
import ltd.yooo.cursorwebchat.run.RunWatchService
import org.json.JSONArray
import org.json.JSONObject

private val ORIGIN_SEPARATOR = Regex("""^-{3,}$""")

/**
 * 决策·server-origin / 决策·url-only: WebView 与 OkHttp 共用当前 origin。
 * 决策·origin-text: 列表真源是多行文本(每行一个 URL,# 后为显示名,--- 为分组线)。
 * 无内置默认主机,新装为空。
 */
object AppSettings {
    private const val PREFS = "cwc_shell"
    private const val KEY_ORIGIN = "server_origin"
    private const val KEY_ORIGINS = "server_origins"
    private const val KEY_ORIGINS_TEXT = "server_origins_text"
    // 决策·app-level-user-settings: 网页 persist 整包写入;无键=包装器内从未做过设置动作。
    private const val KEY_USER_SETTINGS = "user_settings"

    fun origin(context: Context): String {
        ensureConsistent(context)
        return prefs(context).getString(KEY_ORIGIN, "")!!.let { normalize(it) }
    }

    fun origins(context: Context): List<String> {
        ensureConsistent(context)
        return urlsFromStored(prefs(context))
    }

    /** 编辑框原文。已规范化:地址无末尾斜杠,分组线写成 ---。 */
    fun originsText(context: Context): String {
        ensureConsistent(context)
        return prefs(context).getString(KEY_ORIGINS_TEXT, "") ?: ""
    }

    fun originRows(context: Context): List<OriginRow> {
        ensureConsistent(context)
        return when (val parsed = parseOriginsText(prefs(context).getString(KEY_ORIGINS_TEXT, "") ?: "")) {
            is ParsedOrigins.Ok -> parsed.rows
            else -> emptyList()
        }
    }

    fun setCurrent(context: Context, raw: String): SetCurrentResult {
        val next = normalize(raw)
        if (!isValidOrigin(next)) return SetCurrentResult.Invalid
        ensureConsistent(context)
        val current = origin(context)
        if (next == current) return SetCurrentResult.Ok
        if (next !in urlsFromStored(prefs(context))) return SetCurrentResult.NotInList
        // 决策·busy-gate: 真正改当前项前当场查朗读,不用打开设置那一刻的缓存。
        if (ShellBusy.isBusy()) return SetCurrentResult.Busy
        // 决策·drop-watch-on-switch: 先拆掉旧站长连接,再写新 origin,避免重连打到新站。
        RunWatchService.abandonForOriginSwitch()
        prefs(context).edit().putString(KEY_ORIGIN, next).apply()
        return SetCurrentResult.Ok
    }

    /**
     * 整份替换列表文本。当前地址还在新文本里则不动它;
     * 被去掉且正在朗读则整份不写;否则当前项改到剩下的第一项(或清空)。
     * 当前项因此变更时,同样先拆掉旧站长连接。
     */
    fun saveOriginsText(context: Context, raw: String): SaveOriginsResult {
        val parsed = when (val result = parseOriginsText(raw)) {
            is ParsedOrigins.Invalid -> return SaveOriginsResult.Invalid(result.line)
            is ParsedOrigins.Duplicate -> return SaveOriginsResult.Duplicate(result.url)
            is ParsedOrigins.Ok -> result
        }
        ensureConsistent(context)
        val p = prefs(context)
        val current = p.getString(KEY_ORIGIN, "")!!.let { normalize(it) }
        val kept = current.isNotEmpty() && current in parsed.urls
        if (current.isNotEmpty() && !kept && ShellBusy.isBusy()) return SaveOriginsResult.Busy
        val next = if (kept) current else parsed.urls.firstOrNull().orEmpty()
        val switched = next != current
        if (switched) RunWatchService.abandonForOriginSwitch()
        val editor = p.edit().putString(KEY_ORIGINS_TEXT, parsed.text)
        if (switched) editor.putString(KEY_ORIGIN, next)
        editor.apply()
        return if (switched) SaveOriginsResult.Switched else SaveOriginsResult.Ok
    }

    /** 空字符串表示从未 set;非法 JSON 不在这里出现(写入时已拒)。 */
    fun userSettingsJson(context: Context): String =
        prefs(context).getString(KEY_USER_SETTINGS, "") ?: ""

    /**
     * 只接受 JSON 对象。空串/非法/数组忽略且不抹掉已有值——坏 payload 不能把真源清掉。
     */
    fun setUserSettingsJson(context: Context, raw: String) {
        val trimmed = raw.trim()
        if (trimmed.isEmpty() || !trimmed.startsWith("{")) return
        try {
            JSONObject(trimmed)
        } catch (_: Exception) {
            return
        }
        prefs(context).edit().putString(KEY_USER_SETTINGS, trimmed).apply()
    }

    fun isValidOrigin(raw: String): Boolean {
        val o = raw.trim()
        if (o.startsWith("http://127.0.0.1", ignoreCase = true)) return false
        if (o.startsWith("https://127.0.0.1", ignoreCase = true)) return false
        return o.startsWith("https://") || o.startsWith("http://")
    }

    fun normalize(raw: String): String = raw.trim().trimEnd('/')

    private fun ensureConsistent(context: Context) {
        val p = prefs(context)
        if (!p.contains(KEY_ORIGINS_TEXT)) {
            // 决策·migrate-single: 旧版 JSON 数组或单独 server_origin 收成多行文本。
            val existingList = if (p.contains(KEY_ORIGINS)) readJsonList(p) else null
            val fromLegacy = p.getString(KEY_ORIGIN, null)?.let { normalize(it) }.orEmpty()
            val seed = when {
                existingList != null -> null
                fromLegacy.isNotEmpty() && isValidOrigin(fromLegacy) -> fromLegacy
                else -> null
            }
            val list = (existingList ?: listOfNotNull(seed))
                .map { normalize(it) }
                .filter { isValidOrigin(it) }
                .distinct()
            p.edit().putString(KEY_ORIGINS_TEXT, list.joinToString("\n")).apply()
        }
        val parsed = parseOriginsText(p.getString(KEY_ORIGINS_TEXT, "") ?: "")
        if (parsed is ParsedOrigins.Ok) {
            val stored = p.getString(KEY_ORIGIN, null)?.let { normalize(it) }.orEmpty()
            val current = when {
                parsed.urls.isEmpty() -> ""
                stored.isEmpty() || stored !in parsed.urls -> parsed.urls.first()
                else -> stored
            }
            if (p.getString(KEY_ORIGIN, null) != current) {
                p.edit().putString(KEY_ORIGIN, current).apply()
            }
        }
        if (p.contains("http_basic_by_origin")) {
            // 旧版曾按 origin 存 Basic 密码;Mac 已改 cookie,启动时清掉残留。
            p.edit().remove("http_basic_by_origin").apply()
        }
    }

    private fun urlsFromStored(p: SharedPreferences): List<String> =
        when (val parsed = parseOriginsText(p.getString(KEY_ORIGINS_TEXT, "") ?: "")) {
            is ParsedOrigins.Ok -> parsed.urls
            else -> emptyList()
        }

    private fun readJsonList(p: SharedPreferences): List<String> {
        val raw = p.getString(KEY_ORIGINS, null) ?: return emptyList()
        return try {
            val arr = JSONArray(raw)
            buildList {
                for (i in 0 until arr.length()) {
                    val item = arr.optString(i, "").let { normalize(it) }
                    if (item.isNotEmpty()) add(item)
                }
            }
        } catch (_: Exception) {
            emptyList()
        }
    }

    private fun prefs(context: Context) =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
}

enum class SetCurrentResult { Ok, Busy, NotInList, Invalid }

sealed class OriginRow {
    data class Server(val url: String, val label: String) : OriginRow()
    data object Gap : OriginRow()
    data object Rule : OriginRow()
}

sealed class SaveOriginsResult {
    data object Ok : SaveOriginsResult()
    data object Switched : SaveOriginsResult()
    data object Busy : SaveOriginsResult()
    data class Invalid(val line: String) : SaveOriginsResult()
    data class Duplicate(val url: String) : SaveOriginsResult()
}

private sealed class ParsedOrigins {
    data class Ok(val text: String, val rows: List<OriginRow>, val urls: List<String>) : ParsedOrigins()
    data class Invalid(val line: String) : ParsedOrigins()
    data class Duplicate(val url: String) : ParsedOrigins()
}

private fun parseOriginsText(raw: String): ParsedOrigins {
    if (raw.isBlank()) return ParsedOrigins.Ok("", emptyList(), emptyList())
    val urls = mutableListOf<String>()
    val rows = mutableListOf<OriginRow>()
    val canonical = StringBuilder()
    val lines = raw.replace("\r\n", "\n").replace('\r', '\n').split('\n')
    for ((index, rawLine) in lines.withIndex()) {
        if (index > 0) canonical.append('\n')
        val line = rawLine.trim()
        when {
            line.isEmpty() -> rows.add(OriginRow.Gap)
            ORIGIN_SEPARATOR.matches(line) -> {
                rows.add(OriginRow.Rule)
                canonical.append("---")
            }
            else -> {
                val hash = line.indexOf('#')
                val urlPart = (if (hash >= 0) line.substring(0, hash) else line).trim()
                val label = if (hash >= 0) line.substring(hash + 1).trim() else ""
                val url = AppSettings.normalize(urlPart)
                if (!AppSettings.isValidOrigin(url)) return ParsedOrigins.Invalid(line)
                if (url in urls) return ParsedOrigins.Duplicate(url)
                urls.add(url)
                rows.add(OriginRow.Server(url, label))
                canonical.append(url)
                if (label.isNotEmpty()) canonical.append(" # ").append(label)
            }
        }
    }
    return ParsedOrigins.Ok(canonical.toString(), rows, urls)
}
