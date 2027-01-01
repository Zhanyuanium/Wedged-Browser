package app.doubao.wedged.ffi

import app.doubao.wedged.core.*
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class ChromeWireTest {
    @Test fun localeRefreshesProjectionAndMenuTreeOnWorker() = runBlocking {
        val original = Ui.catalog
        val caller = Thread.currentThread()
        var selected = ""
        val client = object : WedgedEngineClient by StubEngineClient() {
            override fun setLocale(tag: String): String {
                assertNotSame(caller, Thread.currentThread())
                selected = tag
                return "zh-CN"
            }

            override fun getUiStrings(): ByteArray {
                assertEquals("zh-Hans-CN", selected)
                return Wire.encode(UiStrings("zh-CN", mapOf("test" to "{name} [{value}]")))
            }

            override fun getViewModel() = Wire.encode(StubEngineClient.emptyView.copy(deviceNodeId = selected))
            override fun getChromeMenus(context: ByteArray): ByteArray {
                assertEquals("android", Wire.decode<ChromeContext>(context).platform)
                val page = MenuEntry("tab.pin", "pin", false, true, false, emptyList())
                return Wire.encode(ChromeMenus(listOf(page), listOf(page.copy(
                    id = "more.thisPage", children = listOf(page)))))
            }
        }
        val core = EngineCoreService(client, StubEngineClient.emptyView)
        try {
            core.setLocale("zh-Hans-CN")
            assertEquals("zh-CN", Ui.locale)
            assertEquals("{value} [42]", Ui.format("test", "name" to "{value}", "value" to 42))
            assertEquals(selected, core.viewModel.value.deviceNodeId)
            val menus = core.chromeMenus(ChromeContext(
                wide = true, sidebarOpen = false, liftedOpen = true, sidebarCollapsible = true,
                hasTab = true, isPinned = false, hasUrl = true, canShare = true, canInstallPwa = true,
                canDevtools = true, directDist = true, hasExtensions = true, hasPwaApps = true,
            ))
            assertEquals(menus.pageMenu, menus.moreMenu.single().children)
            assertFalse(menus.pageMenu.single().enabled)
        } finally {
            Ui.catalog = original
            core.close()
        }
    }
}
