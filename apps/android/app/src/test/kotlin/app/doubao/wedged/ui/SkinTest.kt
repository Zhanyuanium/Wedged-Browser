package app.doubao.wedged.ui

import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.ui.graphics.luminance
import app.doubao.wedged.core.SettingDescriptor
import app.doubao.wedged.core.SettingItemKind
import app.doubao.wedged.ffi.siteOrigin
import kotlinx.serialization.json.Json
import org.junit.Assert.*
import org.junit.Test

class SkinTest {
    private val base = """{"version":1,"id":"sea.1","name":"Sea"}"""

    @Test fun strictImportRejectsIncompatibleOrNonVisualData() {
        val valid = decodeSkin(base)!!
        assertEquals(defaultSkin.components, valid.components)
        assertEquals(valid, decodeSkin(Json.encodeToString(valid)))
        assertNull(decodeSkin("{"))
        assertNull(decodeSkin(base.replace(":1,", ":2,")))
        assertNull(decodeSkin(base.replace("sea.1", "../file")))
        for (extra in listOf(
            "\"layout\":1",
            "\"script\":\"run\"",
            "\"menu\":[]",
            "\"wording\":{}",
            "\"pressScale\":5",
            "\"dialogBlur\":-1",
            "\"floatingAlpha\":0.2",
            "\"panelAlpha\":1.5",
            "\"specularAlpha\":-0.1",
            "\"corners\":{\"joint\":32}",
            "\"components\":{\"button\":\"unknown\"}",
            "\"light\":{}",
        )) assertNull(extra, decodeSkin(base.dropLast(1) + "," + extra + "}"))
    }

    @Test fun translucentFrostedAndExpressiveTonalLadderParametersAreWellSeparated() {
        val customFrosted = decodeSkin(
            """{"version":1,"id":"frost.v1","name":"Frost","floatingAlpha":0.75,"panelAlpha":0.85,"specularAlpha":0.35,"dialogBlur":28}""",
        )!!
        assertEquals(0.75f, customFrosted.floatingAlpha, 0.001f)
        assertEquals(0.85f, customFrosted.panelAlpha, 0.001f)
        assertEquals(0.35f, customFrosted.specularAlpha, 0.001f)
        assertEquals(28, customFrosted.dialogBlur)
        assertTrue(defaultSkin.floatingAlpha in 0.70f..0.92f)
        assertTrue(defaultSkin.panelAlpha in 0.80f..0.95f)

        val lightLadder = enhanceExpressiveTonalLadder(lightColorScheme(), dark = false)
        val darkLadder = enhanceExpressiveTonalLadder(darkColorScheme(), dark = true)
        assertTrue(
            "Light M3E card must stay brighter than panel base",
            lightLadder.surfaceContainer.luminance() > lightLadder.surfaceContainerLow.luminance() + 0.04f,
        )
        assertTrue(
            "Light M3E rail must stay deeper than panel base",
            lightLadder.surfaceContainerLow.luminance() > lightLadder.surfaceContainerHighest.luminance() + 0.04f,
        )
        assertTrue(
            "Dark M3E card must stand out clearly above panel base",
            darkLadder.surfaceContainer.luminance() > darkLadder.surfaceContainerLow.luminance() + 0.008f,
        )
        assertTrue(
            "Dark M3E raised capsule must stand out above card",
            darkLadder.surfaceContainerHigh.luminance() > darkLadder.surfaceContainer.luminance() + 0.008f,
        )
    }

    @Test fun memorySlidersKeepRustOrderLabelsAndValues() {
        val item = SettingDescriptor(
            "memory.suspendAfterSeconds", "", "", "", SettingItemKind.Choice, false,
            "300", listOf("60", "300", "900", "1800"), listOf("a", "b", "c", "d"),
        )
        assertTrue(item.isMemoryDelay)
        assertEquals("b", item.choiceLabel(item.choices.indexOf(item.stringValue)))
        val dispose = item.copy(key = "memory.disposeAfterSeconds", choices = listOf("900", "1800", "3600", "7200"))
        assertTrue(dispose.isMemoryDelay)
        assertEquals("7200", dispose.copy(choiceLabels = emptyList()).choiceLabel(3))
        assertFalse(item.copy(key = SKIN_KEY).isMemoryDelay)
        assertFalse(item.copy(key = ADDRESS_BAR_POSITION_KEY).isMemoryDelay)
    }

    @Test fun sampleProfileLoadsWithBothPalettes() {
        val file = listOf("..", ".", "apps/android").map { java.io.File(it, "sea.json") }.first { it.isFile }
        val profile = decodeSkin(file.readText())!!
        assertEquals("sea", profile.id)
        assertNotEquals(profile.light!!.surface, profile.dark!!.surface)
        assertEquals(Tone.Primary, profile.components.button)
    }

    @Test fun pairedPalettesAndRoleOverridesRoundTrip() {
        val palette = Palette("#445566", "#FFFFFF", "#BBCCDD", "#111111", "#FFFFFF",
            "#FFFFFF", "#FFFFFF", "#FFFFFF", "#000000", "#555555")
        val skin = decodeSkin(base)!!.copy(light = palette, dark = palette.copy(surface = "#111111"),
            components = Components(choice = Tone.Primary), expressiveMotion = false)
        assertEquals(skin, decodeSkin(Json.encodeToString(skin)))
        assertThrows(IllegalArgumentException::class.java) { skin.copy(dark = null) }
        assertThrows(IllegalArgumentException::class.java) { palette.copy(primary = "#ff") }
    }

    @Test fun protectionIsTranslucentMonotoneAndFlatAtBothEnds() {
        val levels = (0..16).map { protectionAlpha(it / 16f) }
        assertTrue(levels.first() in 0.5f..0.9f)
        assertEquals(0f, levels.last(), 0f)
        assertTrue(levels.zipWithNext().all { (a, b) -> a > b })
        assertTrue(levels[0] - levels[1] < levels[7] - levels[8])
        assertTrue(levels[15] < levels[7] - levels[8])
    }

    @Test fun iconsAreScopedToPublicWebOrigins() {
        assertEquals("https://example.org/", siteOrigin("https://Example.org:443/p?q=1#x"))
        assertEquals("https://example.org:8443/", siteOrigin("https://example.org:8443/"))
        for (url in listOf("about:blank", "file:///x", "https://devtools.wedged.local/",
            "https://a.local.androidplatform.net/", "https://user:pw@example.org/")) assertNull(siteOrigin(url))
    }
}
