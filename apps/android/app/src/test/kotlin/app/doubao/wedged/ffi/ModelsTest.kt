package app.doubao.wedged.ffi

import app.doubao.wedged.core.*
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.*
import org.junit.Test

class ModelsTest {
    // Generated with CoreRuntime::in_memory(), schema.rs and wedged_adblock via serde_json.
    private val fixture = Json.parseToJsonElement(
        checkNotNull(javaClass.getResource("/rust-wire.json")).readText(),
    ).jsonObject

    private fun bytes(key: String) = fixture.getValue(key).toString().encodeToByteArray()

    private inline fun <reified T> roundTrip(key: String): T {
        val decoded = Wire.decode<T>(bytes(key))
        assertEquals(fixture.getValue(key), Json.parseToJsonElement(Wire.encode(decoded).decodeToString()))
        return decoded
    }

    @Test fun rustProjectionPreservesNullsUnicodeOrderingAndLongs() {
        val view = roundTrip<BrowserViewModel>("view")
        val active = roundTrip<TabNode>("tab")
        assertEquals(Long.MAX_VALUE, view.adblock.totalBlockedCount)
        val space = view.spaces.single { it.id == view.activeSpaceId }
        assertEquals("示例", space.name)
        assertEquals(active, space.treeTabs.single())
        assertTrue(space.pinnedTabs.single().isPinned)
        assertNull(active.faviconUrl)
        assertEquals(TabMemoryTier.Active, active.memoryTier)
        assertEquals("AndroidIsolated", view.extensions.single().targetProfile)
        assertNull(view.pwaApps.single().shortcutPath)
    }

    @Test fun semanticQueriesKeepActionsAndNumericKinds() {
        val menu = roundTrip<List<ContextMenuItem>>("menu")
        assertTrue(menu.single { it.actionId == "tab.move" }.children.single().actionId.startsWith("tab.move:"))
        assertFalse(menu.single { it.actionId == "tab.suspend" }.isEnabled)
        assertEquals(SettingItemKind.Toggle, roundTrip<List<SettingDescriptor>>("settings").first().kind)
        assertTrue(roundTrip<List<OmniBarSuggestion>>("suggestions").isNotEmpty())
        assertTrue(roundTrip<AdblockCheckResult>("adblock").blocked)
        assertEquals(listOf(".ad"), roundTrip<CosmeticFilterResult>("cosmetic").hideSelectors)
    }

    @Test fun allDiscriminantsAreNumbersAndUnknownValuesFail() {
        TabMemoryTier.entries.forEach { assertEquals(it.code.toString(), Wire.encode(it).decodeToString()) }
        SettingItemKind.entries.forEach { assertEquals(it.code.toString(), Wire.encode(it).decodeToString()) }
        OmniBarSuggestionKind.entries.forEach { assertEquals(it.code.toString(), Wire.encode(it).decodeToString()) }
        assertThrows(SerializationException::class.java) { Wire.decode<TabMemoryTier>("3".encodeToByteArray()) }
        assertThrows(SerializationException::class.java) { Wire.decode<SettingItemKind>("-1".encodeToByteArray()) }
        assertThrows(SerializationException::class.java) { Wire.decode<OmniBarSuggestionKind>("7".encodeToByteArray()) }
    }

    @Test fun nullableHistoryTupleAndStringTransports() {
        assertNull(roundTrip<NavigationHistorySnapshot?>("missing"))
        assertEquals(234.5, roundTrip<NavigationHistorySnapshot>("history").scrollY, 0.0)
        assertEquals(
            listOf(TabMemoryTier.Suspended, TabMemoryTier.Disposed),
            Wire.recommendations(bytes("tiers")).map { it.tier },
        )
        assertThrows(SerializationException::class.java) { Wire.recommendations("[[]]".encodeToByteArray()) }
        val status = fixture.getValue("sync").jsonPrimitive.content
        val decoded = Json.decodeFromString<SyncStatus>(status)
        assertEquals(roundTrip<BrowserViewModel>("view").deviceNodeId, decoded.deviceNodeId)
        assertEquals(Json.parseToJsonElement(status), Json.parseToJsonElement(Wire.encode(decoded).decodeToString()))
    }

    @Test fun recordMutationRefreshesAndFailedCallsRetainLastProjection() = runBlocking {
        val client = object : WedgedEngineClient by StubEngineClient() {
            override fun openTab(
                url: String, spaceId: String?, parentTabId: String?, activate: Boolean, pinned: Boolean,
            ) = bytes("tab")
            override fun getViewModel() = bytes("view")
        }
        val service = EngineCoreService(client, StubEngineClient.emptyView) { true }
        val tab = service.openTab("https://example.net/", null, null, true, false)
        val published = service.viewModel.value
        assertEquals(tab.id, published.activeTabId)
        assertTrue(runCatching { service.closeTab(tab.id) }.exceptionOrNull() is UnsupportedOperationException)
        assertSame(published, service.viewModel.value)
        assertThrows(IllegalStateException::class.java) { service.checkAdblockUrl("", "", "") }
        service.close()
    }
}
