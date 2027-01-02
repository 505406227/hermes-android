package app.hermes.android

import android.content.Context
import android.content.ContextWrapper
import android.content.res.Configuration
import android.content.res.Resources
import org.w3c.dom.Element
import java.io.File
import java.lang.reflect.Modifier
import java.util.Locale
import javax.xml.parsers.DocumentBuilderFactory

/**
 * Test-only loader for Android XML string and plural resources under `app/src/main/res/values*`.
 * Provides single-locale lookup with English `values/` fallback for plain JVM unit tests.
 */
internal object TestXmlResources {
    val resDir: File by lazy {
        listOf(File("src/main/res"), File("app/src/main/res"))
            .firstOrNull { it.isDirectory }
            ?: error("Could not locate app/src/main/res from ${File(".").absolutePath}")
    }

    private val stringNamesById: Map<Int, String> by lazy { reflectResourceIds(R.string::class.java) }
    private val pluralNamesById: Map<Int, String> by lazy { reflectResourceIds(R.plurals::class.java) }

    private val englishCatalog: XmlCatalog by lazy { loadCatalog(File(resDir, "values")) }
    private val catalogsByDir = mutableMapOf<String, XmlCatalog>()
    private val resourcesByLocale = mutableMapOf<HermesLocale, Resources>()
    private val contextsByLocale = mutableMapOf<HermesLocale, Context>()

    private data class XmlCatalog(
        val strings: Map<String, String>,
        val plurals: Map<String, Map<String, String>>,
    )

    fun dirFor(locale: HermesLocale): String =
        when (locale) {
            HermesLocale.ZH_CN, HermesLocale.SYSTEM -> "values-b+zh+Hans"
            HermesLocale.EN -> "values-en"
            HermesLocale.AR -> "values-ar"
            HermesLocale.JA -> "values-ja"
            HermesLocale.KO -> "values-ko"
            HermesLocale.DE -> "values-de"
            HermesLocale.FR -> "values-fr"
            HermesLocale.ES -> "values-es"
            HermesLocale.PT_BR -> "values-pt-rBR"
        }

    fun getString(
        locale: HermesLocale,
        resId: Int,
        vararg args: Any,
    ): String {
        val name = checkNotNull(stringNamesById[resId]) { "Unknown R.string id: $resId" }
        return getStringByName(locale, name, *args)
    }

    fun getStringByName(
        locale: HermesLocale,
        name: String,
        vararg args: Any,
    ): String {
        val template =
            checkNotNull(catalogFor(locale).strings[name]) {
                "Missing XML string '$name' for locale $locale"
            }
        if (args.isEmpty()) return template
        val formatLocale = formatLocaleFor(locale)
        return String.format(formatLocale, template, *args)
    }

    fun getQuantityString(
        locale: HermesLocale,
        resId: Int,
        quantity: Int,
        vararg args: Any,
    ): String {
        val name = checkNotNull(pluralNamesById[resId]) { "Unknown R.plurals id: $resId" }
        val items =
            checkNotNull(catalogFor(locale).plurals[name]) {
                "Missing XML plurals '$name' for locale $locale"
            }
        val category = pluralCategory(locale, quantity)
        val template =
            items[category] ?: items["other"]
                ?: error("Missing plural item '$category'/'other' in '$name' for locale $locale")
        if (args.isEmpty()) return template
        return String.format(formatLocaleFor(locale), template, *args)
    }

    fun resourcesFor(locale: HermesLocale): Resources =
        synchronized(resourcesByLocale) {
            resourcesByLocale.getOrPut(locale) { XmlResources(locale) }
        }

    fun contextFor(locale: HermesLocale): Context =
        synchronized(contextsByLocale) {
            contextsByLocale.getOrPut(locale) { SingleLocaleContext(locale) }
        }

    /**
     * Context for JVM tests invoking production helpers that call `Context.forHermesLocale(...)`.
     * Reads `overrideConfiguration.locale` populated by `forHermesLocale` on JVM `android.jar` stubs
     * and falls back to [defaultLocale] when no override locale is set.
     */
    fun multiLocaleContext(defaultLocale: HermesLocale = HermesLocale.ZH_CN): Context = MultiLocaleContext { defaultLocale }

    fun multiLocaleContext(defaultLocaleProvider: () -> HermesLocale): Context = MultiLocaleContext(defaultLocaleProvider)

    internal fun formatLocaleFor(locale: HermesLocale): Locale =
        when (locale) {
            HermesLocale.SYSTEM -> Locale.SIMPLIFIED_CHINESE
            HermesLocale.AR -> Locale.forLanguageTag("ar-u-nu-arab")
            else -> locale.pinnedResourceLocale()
        }

    internal fun pluralCategory(
        locale: HermesLocale,
        quantity: Int,
    ): String =
        when (locale) {
            HermesLocale.ZH_CN, HermesLocale.SYSTEM, HermesLocale.JA, HermesLocale.KO -> "other"
            HermesLocale.AR -> {
                val n = kotlin.math.abs(quantity)
                val mod100 = n % 100
                when {
                    n == 0 -> "zero"
                    n == 1 -> "one"
                    n == 2 -> "two"
                    mod100 in 3..10 -> "few"
                    mod100 in 11..99 -> "many"
                    else -> "other"
                }
            }
            HermesLocale.FR, HermesLocale.PT_BR -> {
                val n = kotlin.math.abs(quantity)
                when {
                    n == 0 || n == 1 -> "one"
                    n != 0 && n % 1_000_000 == 0 -> "many"
                    else -> "other"
                }
            }
            HermesLocale.ES -> {
                val n = kotlin.math.abs(quantity)
                when {
                    n == 1 -> "one"
                    n != 0 && n % 1_000_000 == 0 -> "many"
                    else -> "other"
                }
            }
            else -> if (quantity == 1) "one" else "other"
        }

    private fun catalogFor(locale: HermesLocale): XmlCatalog {
        val dirName = dirFor(locale)
        return synchronized(catalogsByDir) {
            catalogsByDir.getOrPut(dirName) {
                val overlay = loadCatalog(File(resDir, dirName))
                XmlCatalog(
                    strings = englishCatalog.strings + overlay.strings,
                    plurals = englishCatalog.plurals + overlay.plurals,
                )
            }
        }
    }

    private fun loadCatalog(dir: File): XmlCatalog {
        if (!dir.isDirectory) return XmlCatalog(emptyMap(), emptyMap())
        val builder = DocumentBuilderFactory.newInstance().newDocumentBuilder()
        val strings = linkedMapOf<String, String>()
        val plurals = linkedMapOf<String, Map<String, String>>()
        val files = dir.listFiles { f -> f.isFile && f.extension == "xml" }.orEmpty().sortedBy { it.name }
        for (file in files) {
            val doc = builder.parse(file)
            val stringNodes = doc.getElementsByTagName("string")
            for (i in 0 until stringNodes.length) {
                val el = stringNodes.item(i) as Element
                strings[el.getAttribute("name")] = unescapeAndroidXml(el.textContent.orEmpty())
            }
            val pluralNodes = doc.getElementsByTagName("plurals")
            for (i in 0 until pluralNodes.length) {
                val el = pluralNodes.item(i) as Element
                val items = linkedMapOf<String, String>()
                val itemNodes = el.getElementsByTagName("item")
                for (j in 0 until itemNodes.length) {
                    val item = itemNodes.item(j) as Element
                    items[item.getAttribute("quantity")] = unescapeAndroidXml(item.textContent.orEmpty())
                }
                plurals[el.getAttribute("name")] = items
            }
        }
        return XmlCatalog(strings, plurals)
    }

    fun unescapeAndroidXml(value: String): String {
        val out = StringBuilder(value.length)
        var i = 0
        while (i < value.length) {
            val ch = value[i]
            if (ch == '\\' && i + 1 < value.length) {
                val nxt = value[i + 1]
                when (nxt) {
                    'n' -> out.append('\n')
                    't' -> out.append('\t')
                    '\'', '"', '@', '?', '\\' -> out.append(nxt)
                    else -> {
                        out.append('\\')
                        out.append(nxt)
                    }
                }
                i += 2
            } else {
                out.append(ch)
                i++
            }
        }
        return out.toString()
    }

    private fun reflectResourceIds(clazz: Class<*>): Map<Int, String> =
        buildMap {
            for (field in clazz.fields) {
                if (Modifier.isStatic(field.modifiers) && field.type == Int::class.javaPrimitiveType) {
                    put(field.getInt(null), field.name)
                }
            }
        }

    @Suppress("DEPRECATION")
    private class XmlResources(
        private val locale: HermesLocale,
    ) : Resources(null, null, null) {
        override fun getConfiguration(): Configuration = Configuration()

        override fun getString(id: Int): String = getString(locale, id)

        override fun getString(
            id: Int,
            vararg formatArgs: Any,
        ): String = getString(locale, id, *formatArgs)

        override fun getText(id: Int): CharSequence = getString(locale, id)

        override fun getText(
            id: Int,
            def: CharSequence?,
        ): CharSequence = if (stringNamesById.containsKey(id)) getString(locale, id) else def ?: ""

        override fun getQuantityString(
            id: Int,
            quantity: Int,
        ): String = getQuantityString(locale, id, quantity)

        override fun getQuantityString(
            id: Int,
            quantity: Int,
            vararg formatArgs: Any,
        ): String = getQuantityString(locale, id, quantity, *formatArgs)
    }

    private class SingleLocaleContext(
        private val locale: HermesLocale,
    ) : ContextWrapper(null) {
        override fun getApplicationContext(): Context = this

        override fun getResources(): Resources = resourcesFor(locale)

        override fun createConfigurationContext(overrideConfiguration: Configuration): Context {
            @Suppress("DEPRECATION")
            val requested = overrideConfiguration.locale
            return if (requested != null) {
                contextFor(resolveHermesLocale(requested.toLanguageTag()))
            } else {
                this
            }
        }
    }

    private class MultiLocaleContext(
        private val defaultLocaleProvider: () -> HermesLocale,
    ) : ContextWrapper(null) {
        override fun getApplicationContext(): Context = this

        override fun getResources(): Resources = resourcesFor(defaultLocaleProvider())

        override fun createConfigurationContext(overrideConfiguration: Configuration): Context {
            @Suppress("DEPRECATION")
            val requested = overrideConfiguration.locale
            return if (requested != null) {
                contextFor(resolveHermesLocale(requested.toLanguageTag()))
            } else {
                contextFor(defaultLocaleProvider())
            }
        }
    }
}
