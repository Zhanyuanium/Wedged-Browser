package app.doubao.wedged

import java.io.File
import javax.imageio.ImageIO
import kotlin.math.hypot
import org.junit.Assert.*
import org.junit.Test

class LauncherAssetsTest {
    private fun checkImage(path: String, pixels: Int, adaptiveLayer: Boolean = false) {
        val image = ImageIO.read(File("src/main/$path"))
        assertEquals(path, pixels, image.width)
        assertEquals(path, pixels, image.height)
        if (!adaptiveLayer) return

        var radius = 0.0
        for (y in 0 until pixels) {
            for (x in 0 until pixels) {
                if (image.getRGB(x, y) ushr 24 == 0) continue
                val distance = hypot(x + 0.5 - pixels / 2.0, y + 0.5 - pixels / 2.0)
                radius = maxOf(radius, distance * 108 / pixels)
            }
        }
        assertTrue("$path has ink radius $radius dp", radius > 0 && radius <= 33)
    }

    @Test fun densitySetsAndSafeCircle() {
        val densities = mapOf("mdpi" to 1.0, "hdpi" to 1.5, "xhdpi" to 2.0, "xxhdpi" to 3.0, "xxxhdpi" to 4.0)
        for ((name, scale) in densities) {
            checkImage("res/mipmap-$name/ic_launcher.png", (48 * scale).toInt())
            checkImage("res/drawable-$name/ic_launcher_monochrome.png", (108 * scale).toInt(), true)
            checkImage("res/drawable-$name/ic_stat_wedged.png", (24 * scale).toInt())
        }
        checkImage("res/drawable-nodpi/ic_launcher_foreground.png", 432, true)
        checkImage("res/drawable-nodpi/ic_launcher_background.png", 432)
        checkImage("ic_launcher-playstore.png", 512)
    }
}
