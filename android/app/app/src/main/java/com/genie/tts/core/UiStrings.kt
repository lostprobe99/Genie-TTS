package com.genie.tts.core

import com.genie.tts.R
import android.content.Context
import java.io.File
import java.util.Locale

/**
 * 界面句子的唯一读取口。
 * 正式运行时走 Context；单元测试没有 Android 资源，就从 strings.xml 按名字取同一份文字。
 */
internal object UiStrings {
    @Volatile
    private var reader: ((Int, Array<out Any>) -> String)? = null

    fun install(context: Context) {
        val app = context.applicationContext
        reader = { id, args ->
            if (args.isEmpty()) app.getString(id) else app.getString(id, *args)
        }
    }

    fun get(id: Int, vararg args: Any): String {
        reader?.let { return it(id, args) }
        synchronized(this) {
            reader?.let { return it(id, args) }
            val loaded = loadFromXml()
            reader = loaded
            return loaded(id, args)
        }
    }

    private fun loadFromXml(): (Int, Array<out Any>) -> String {
        val file = stringsFile()
        val byName = parseStrings(file.readText())
        val names = R.string::class.java.fields.associate { it.getInt(null) to it.name }
        return { id, args ->
            val name = names[id] ?: error("没有界面文字 $id")
            val template = byName[name] ?: error("strings.xml 缺少 $name")
            if (args.isEmpty()) template else String.format(Locale.getDefault(), template, *args)
        }
    }

    private fun stringsFile(): File {
        var dir = File(System.getProperty("user.dir") ?: ".").absoluteFile
        repeat(8) {
            val direct = File(dir, "src/main/res/values/strings.xml")
            if (direct.isFile) return direct
            val nested = File(dir, "app/src/main/res/values/strings.xml")
            if (nested.isFile) return nested
            dir = dir.parentFile ?: return@repeat
        }
        error("找不到 strings.xml")
    }

    private fun parseStrings(xml: String): Map<String, String> {
        val found = mutableMapOf<String, String>()
        val pattern = Regex("""<string\s+name="([^"]+)"[^>]*>(.*?)</string>""", RegexOption.DOT_MATCHES_ALL)
        pattern.findAll(xml).forEach { match ->
            found[match.groupValues[1]] = unescape(match.groupValues[2])
        }
        return found
    }

    private fun unescape(raw: String): String {
        val body = raw.trim().let { text ->
            if (text.startsWith("<![CDATA[") && text.endsWith("]]>")) {
                text.removePrefix("<![CDATA[").removeSuffix("]]>")
            } else {
                text
            }
        }
        val out = StringBuilder()
        var index = 0
        while (index < body.length) {
            val char = body[index]
            if (char == '\\' && index + 1 < body.length) {
                when (val next = body[index + 1]) {
                    'n' -> out.append('\n')
                    't' -> out.append('\t')
                    '\'' -> out.append('\'')
                    '"' -> out.append('"')
                    '\\' -> out.append('\\')
                    else -> out.append(next)
                }
                index += 2
                continue
            }
            if (char == '&') {
                val end = body.indexOf(';', index)
                if (end > index) {
                    when (val entity = body.substring(index + 1, end)) {
                        "amp" -> out.append('&')
                        "lt" -> out.append('<')
                        "gt" -> out.append('>')
                        "quot" -> out.append('"')
                        "apos" -> out.append('\'')
                        else -> if (entity.startsWith("#")) {
                            val code = if (entity.startsWith("#x") || entity.startsWith("#X")) {
                                entity.substring(2).toInt(16)
                            } else {
                                entity.substring(1).toInt()
                            }
                            out.append(code.toChar())
                        } else {
                            out.append(body.substring(index, end + 1))
                        }
                    }
                    index = end + 1
                    continue
                }
            }
            out.append(char)
            index += 1
        }
        return out.toString()
    }
}

/** 底层只抛失败种类，界面句子由 [UiStrings] 取出。日志仍用自己的中文，不读界面资源。 */
internal fun shown(copy: Int, log: String, vararg args: Any): Nothing {
    throw AppFailure.Shown(copy, args.toList(), log)
}

internal fun shown(copy: Int, log: String, cause: Throwable, vararg args: Any): Nothing {
    throw AppFailure.Shown(copy, args.toList(), log, cause)
}
