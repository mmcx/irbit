package io.github.aroum.launcher

import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.os.Build
import io.github.aroum.android.common.SfntFonts
import io.github.aroum.android.common.ThemeColors
import io.github.aroum.android.common.ThemeJson
import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONTokener
import java.io.File
import java.util.Locale

internal class CustomTheme private constructor(
    val json: JSONObject,
    val dark: Boolean,
    private val ansiColors: JSONObject? = null,
) {
    private val mode = if (dark) "dark" else "light"
    val name = json.getString("name")
    private val colors = ansiColors ?: json.getJSONObject("colors")
    val id: String = if (ansiColors == null) json.getString("id") else java.util.UUID.nameUUIDFromBytes(
        (listOf(mode, name) + ThemeColors.ANSI_SLOTS.map(colors::getString)).joinToString("\u0000").toByteArray(),
    ).toString()
    val storageKey get() = "$id:$mode"
    private val colorCache = HashMap<String, Int>(10)

    fun color(role: String): Int = colorCache.getOrPut(role) {
        Color.parseColor(colors.getString(if (ansiColors == null) role else roleSlots.getValue(role)))
    }

    companion object {
        private val roleSlots = mapOf(
            "background" to "black",
            "surface" to "bright_black",
            "text" to "bright_white",
            "secondaryText" to "white",
            "accent" to "bright_blue",
            "error" to "bright_red",
            "selection" to "yellow",
            "divider" to "magenta",
            "link" to "bright_blue",
            "checkbox" to "bright_green",
        )
        private val darkColors = listOf(
            "#282828", "#cc241d", "#98971a", "#504945", "#458588", "#504945", "#689d6a", "#a89984",
            "#3c3836", "#fb4934", "#b8bb26", "#fabd2f", "#83a598", "#d3869b", "#8ec07c", "#ebdbb2",
        )
        private val lightColors = listOf(
            "#fbf1c7", "#cc241d", "#98971a", "#d5c4a1", "#458588", "#d5c4a1", "#689d6a", "#7c6f64",
            "#ebdbb2", "#9d0006", "#79740e", "#b57614", "#076678", "#8f3f71", "#427b58", "#3c3836",
        )

        private val oldIdPattern = Regex("[a-z0-9][a-z0-9_-]{0,63}")

        fun parse(text: String): CustomTheme = parseAll(text).single()

        fun parseAll(text: String, fallbackName: String = "Custom theme"): List<CustomTheme> {
            val normalizedText = text.trimStart('\uFEFF')
            return when (val source = JSONTokener(normalizedText).nextValue()) {
                is JSONArray -> {
                    require(source.length() in 1..16)
                    List(source.length()) { readRoleTheme(source.getJSONObject(it)) }
                }
                is JSONObject -> if (source.has("schemaVersion") && isRoleTheme(source)) {
                    readRoleThemes(source)
                } else {
                    val ansi = ThemeJson.normalizeAnsi(source, fallbackName)
                    ThemeJson.readVariants(ansi).map { variant ->
                        fromColors(ansi.getString("name"), variant == ThemeJson.Variant.DARK,
                            ansi.getJSONObject(variant.key()))
                    }
                }
                else -> error("Invalid theme JSON")
            }
        }

        private fun isRoleTheme(source: JSONObject): Boolean =
            source.has("variant") || source.has("colors") || listOf("light", "dark").any {
                source.optJSONObject(it)?.let { variant -> variant.has("colors") || variant.has("background") } == true
            }

        private fun readRoleThemes(source: JSONObject): List<CustomTheme> {
            require(source.get("schemaVersion") == 1)
            val variants = ThemeJson.readVariants(source)
            if (variants.isEmpty()) return listOf(readRoleTheme(source))

            val baseId = (source.opt("id") as? String)?.takeIf(oldIdPattern::matches) ?: "custom"
            val name = (source.opt("name") as? String)?.trim()?.takeIf { it.length in 1..80 } ?: baseId
            return variants.map { variant ->
                val key = variant.key()
                val node = source.getJSONObject(key)
                val theme = if (node.has("colors")) JSONObject(node.toString())
                    else JSONObject().put("colors", node)
                if (!theme.has("schemaVersion")) theme.put("schemaVersion", 1)
                if (!theme.has("id")) theme.put("id", "${baseId.take(57)}-$key")
                if (!theme.has("name")) theme.put("name", name)
                readRoleTheme(theme.put("variant", key))
            }
        }

        private fun readRoleTheme(source: JSONObject): CustomTheme {
            require(source.get("schemaVersion") == 1)
            val id = source.get("id")
            require(id is String && oldIdPattern.matches(id))
            val name = source.get("name")
            require(name is String && name.isNotBlank() && name.length <= 80)
            val variant = source.get("variant")
            require(variant == "dark" || variant == "light")
            ThemeJson.validateRoles(source.getJSONObject("colors"), roleSlots.keys)
            return CustomTheme(source, variant == "dark")
        }

        private fun fromColors(name: String, dark: Boolean, colors: JSONObject): CustomTheme =
            CustomTheme(JSONObject().put("name", name).put(if (dark) "dark" else "light", colors), dark, colors)

        private fun defaultColors(dark: Boolean) =
            JSONObject(ThemeColors.ANSI_SLOTS.zip(if (dark) darkColors else lightColors).toMap())

        fun builtIn(dark: Boolean): CustomTheme = fromColors("Gruvbox", dark, defaultColors(dark))

        fun exportPair(dark: CustomTheme, light: CustomTheme): JSONObject {
            val export = JSONObject().put("name", if (dark.name == light.name) dark.name else "Irbit")
            return if (dark.ansiColors != null && light.ansiColors != null) {
                export.put("dark", dark.ansiColors).put("light", light.ansiColors)
            } else {
                export.put("schemaVersion", 1).put("dark", dark.asRoleTheme()).put("light", light.asRoleTheme())
            }
        }

        private fun CustomTheme.asRoleTheme(): JSONObject {
            if (ansiColors == null) return json
            val roles = JSONObject(roleSlots.mapValues { (_, slot) -> colors.getString(slot) })
            return JSONObject().put("schemaVersion", 1).put("id", id)
                .put("name", name).put("variant", mode).put("colors", roles)
        }

        fun materialYou(context: Context, dark: Boolean): CustomTheme {
            fun hex(resId: Int): String {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    return String.format(Locale.ROOT, "#%06X", context.getColor(resId) and 0xFFFFFF)
                }
                return when (resId) {
                    android.R.color.system_neutral1_900 -> if (dark) "#141218" else "#1D1B20"
                    android.R.color.system_neutral1_800 -> "#211F26"
                    android.R.color.system_neutral1_100 -> if (dark) "#E6E0E9" else "#F3EDF7"
                    android.R.color.system_neutral1_50 -> "#FEF7FF"
                    android.R.color.system_neutral2_700 -> "#49454F"
                    android.R.color.system_neutral2_200 -> if (dark) "#CCC2DC" else "#E7E0EC"
                    android.R.color.system_accent1_600 -> "#6750A4"
                    android.R.color.system_accent1_200 -> "#D0BCFF"
                    android.R.color.system_accent2_700 -> "#4A4458"
                    android.R.color.system_accent2_100 -> "#E8DEF8"
                    android.R.color.system_accent3_600 -> "#7D5260"
                    else -> "#EFB8C8" // system_accent3_200
                }
            }
            val values = if (dark) {
                listOf(
                    hex(android.R.color.system_neutral1_900),
                    hex(android.R.color.system_neutral1_800),
                    hex(android.R.color.system_neutral1_100),
                    hex(android.R.color.system_neutral2_200),
                    hex(android.R.color.system_accent1_200),
                    "#F2B8B5",
                    hex(android.R.color.system_accent2_700),
                    hex(android.R.color.system_neutral2_700),
                    hex(android.R.color.system_accent1_200),
                    hex(android.R.color.system_accent3_200),
                )
            } else {
                listOf(
                    hex(android.R.color.system_neutral1_50),
                    hex(android.R.color.system_neutral1_100),
                    hex(android.R.color.system_neutral1_900),
                    hex(android.R.color.system_neutral2_700),
                    hex(android.R.color.system_accent1_600),
                    "#B3261E",
                    hex(android.R.color.system_accent2_100),
                    hex(android.R.color.system_neutral2_200),
                    hex(android.R.color.system_accent1_600),
                    hex(android.R.color.system_accent3_600),
                )
            }
            val colors = defaultColors(dark)
            roleSlots.values.zip(values).forEach { (slot, value) -> colors.put(slot, value) }
            return fromColors("Material You", dark, colors)
        }
    }
}

internal fun loadFontFile(file: File): Typeface =
    Typeface.Builder(file).build() ?: error("Invalid font")

internal fun fontExtension(bytes: ByteArray): String =
    SfntFonts.detect(bytes)?.takeIf { it in SfntFonts.STANDARD_FORMATS }?.extension()
        ?: error("Unsupported font")

internal fun fontDisplayName(read: (SfntFonts.NameReader) -> Unit): String? = runCatching {
    val selector = SfntFonts.NameSelector(
        { record ->
            val priority = when (record.id()) {
                4 -> 10
                1 -> 5
                else -> 0
            }
            if (priority == 0) 0 else priority + when (record.platform()) {
                3 -> 4
                0 -> 2
                else -> 0
            }
        },
        { record -> record.decodeStandard()?.trim()?.takeIf { it.length in 1..80 } },
    )
    read(selector)
    selector.name()
}.getOrNull()
