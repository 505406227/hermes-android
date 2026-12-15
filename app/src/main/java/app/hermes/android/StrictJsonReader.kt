package app.hermes.android

import org.json.JSONArray
import org.json.JSONObject

// Android JSONTokener accepts JavaScript syntax and silently overwrites duplicate keys.
internal class StrictJsonReader(
    private val source: String,
    private val maxDepth: Int = 64,
    private val maxKeys: Int = Int.MAX_VALUE,
    private val maxItems: Int = Int.MAX_VALUE,
    private val allowScalars: Boolean = true,
    private val skipKeys: Set<String> = emptySet(),
) {
    private var index = 0

    fun read(): Any {
        val root = value(0)
        spaces()
        require(index == source.length)
        return root
    }

    private fun spaces() {
        while (index < source.length && source[index] in " \t\r\n") index++
    }

    private fun take(char: Char): Boolean {
        if (source.getOrNull(index) != char) return false
        index++
        return true
    }

    private fun value(depth: Int): Any {
        spaces()
        require(depth <= maxDepth)
        return when {
            take('"') -> string()
            take('{') -> {
                val obj = JSONObject()
                val seenKeys = if (skipKeys.isNotEmpty()) HashSet<String>() else null
                var count = 0
                spaces()
                if (!take('}')) {
                    do {
                        spaces()
                        require(count < maxKeys && take('"'))
                        val key = string()
                        spaces()
                        val unique = if (seenKeys != null) seenKeys.add(key) else !obj.has(key)
                        require(unique && take(':'))
                        count++
                        if (key in skipKeys) {
                            skipValue(depth + 1)
                        } else {
                            obj.put(key, value(depth + 1))
                        }
                        spaces()
                    } while (take(','))
                    require(take('}'))
                }
                obj
            }
            take('[') -> {
                val array = JSONArray()
                spaces()
                if (!take(']')) {
                    do {
                        require(array.length() < maxItems)
                        array.put(value(depth + 1))
                        spaces()
                    } while (take(','))
                    require(take(']'))
                }
                array
            }
            allowScalars -> scalar()
            else -> throw IllegalArgumentException()
        }
    }

    private fun skipValue(depth: Int) {
        spaces()
        require(depth <= maxDepth)
        when {
            take('"') -> skipString()
            take('{') -> {
                val seenKeys = HashSet<String>()
                spaces()
                if (!take('}')) {
                    do {
                        spaces()
                        require(seenKeys.size < maxKeys && take('"'))
                        val key = string()
                        spaces()
                        require(seenKeys.add(key) && take(':'))
                        skipValue(depth + 1)
                        spaces()
                    } while (take(','))
                    require(take('}'))
                }
            }
            take('[') -> {
                var count = 0
                spaces()
                if (!take(']')) {
                    do {
                        require(count < maxItems)
                        skipValue(depth + 1)
                        count++
                        spaces()
                    } while (take(','))
                    require(take(']'))
                }
            }
            allowScalars -> skipScalar()
            else -> throw IllegalArgumentException()
        }
    }

    private fun skipScalar() {
        val start = index
        while (index < source.length && source[index] !in " \t\r\n,]}") index++
        when (val token = source.substring(start, index)) {
            "true", "false", "null" -> Unit
            else -> {
                require(jsonNumber.matches(token))
                if (token.toLongOrNull() == null) {
                    require(token.toDouble().isFinite())
                }
            }
        }
    }

    private fun skipString() {
        while (index < source.length) {
            val char = source[index++]
            if (char == '"') return
            require(char.code >= 0x20)
            if (char == '\\') {
                require(index < source.length)
                when (source[index++]) {
                    '"', '\\', '/', 'b', 'f', 'n', 'r', 't' -> Unit
                    'u' -> {
                        require(index + 4 <= source.length)
                        repeat(4) {
                            val digit = source[index++]
                            require(digit in '0'..'9' || digit in 'a'..'f' || digit in 'A'..'F')
                        }
                    }
                    else -> throw IllegalArgumentException()
                }
            }
        }
        throw IllegalArgumentException()
    }

    private fun scalar(): Any {
        val start = index
        while (index < source.length && source[index] !in " \t\r\n,]}") index++
        return when (val token = source.substring(start, index)) {
            "true" -> true
            "false" -> false
            "null" -> JSONObject.NULL
            else -> {
                require(jsonNumber.matches(token))
                val integer = token.toLongOrNull()
                when {
                    integer == null -> token.toDouble().also { require(it.isFinite()) }
                    integer.toInt().toLong() == integer -> integer.toInt()
                    else -> integer
                }
            }
        }
    }

    private fun string(): String {
        val result = StringBuilder()
        while (index < source.length) {
            val char = source[index++]
            if (char == '"') return result.toString()
            require(char.code >= 0x20)
            if (char != '\\') {
                result.append(char)
            } else {
                require(index < source.length)
                val escaped = source[index++]
                result.append(
                    when (escaped) {
                        '"', '\\', '/' -> escaped
                        'b' -> '\b'
                        'f' -> '\u000c'
                        'n' -> '\n'
                        'r' -> '\r'
                        't' -> '\t'
                        'u' -> {
                            require(index + 4 <= source.length)
                            var unicode = 0
                            repeat(4) {
                                val digit = source[index++]
                                require(digit in '0'..'9' || digit in 'a'..'f' || digit in 'A'..'F')
                                unicode = 16 * unicode + digit.digitToInt(16)
                            }
                            unicode.toChar()
                        }
                        else -> throw IllegalArgumentException()
                    },
                )
            }
        }
        throw IllegalArgumentException()
    }
}

private val jsonNumber = Regex("""-?(0|[1-9][0-9]*)(\.[0-9]+)?([eE][+-]?[0-9]+)?""")
