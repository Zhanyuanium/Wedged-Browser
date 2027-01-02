package app.doubao.wedged.core

import kotlinx.serialization.KSerializer
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.descriptors.PrimitiveKind
import kotlinx.serialization.descriptors.PrimitiveSerialDescriptor
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.Encoder

// Rust uses explicit i32 discriminants, never enum names or Kotlin ordinals.
private class NumericEnum<T : Enum<T>>(
    name: String,
    entries: List<T>,
    private val code: (T) -> Int,
) : KSerializer<T> {
    override val descriptor = PrimitiveSerialDescriptor(name, PrimitiveKind.INT)
    private val byCode = entries.associateBy(code)

    override fun serialize(encoder: Encoder, value: T) = encoder.encodeInt(code(value))
    override fun deserialize(decoder: Decoder): T {
        val value = decoder.decodeInt()
        return byCode[value] ?: throw SerializationException("Invalid enum discriminant $value")
    }
}

@Serializable(with = TabMemoryTier.Serializer::class)
enum class TabMemoryTier(val code: Int) {
    Active(0), Suspended(1), Disposed(2);

    object Serializer : KSerializer<TabMemoryTier> by
        NumericEnum("TabMemoryTier", TabMemoryTier.entries, { it.code })
}

@Serializable(with = OmniBarSuggestionKind.Serializer::class)
enum class OmniBarSuggestionKind(val code: Int) {
    NavigateUrl(0), WebSearch(1), OpenTab(2), History(3), Bookmark(4), Command(5), LocalProject(6);

    object Serializer : KSerializer<OmniBarSuggestionKind> by
        NumericEnum("OmniBarSuggestionKind", OmniBarSuggestionKind.entries, { it.code })
}

@Serializable(with = SettingItemKind.Serializer::class)
enum class SettingItemKind(val code: Int) {
    Section(0), Toggle(1), Choice(2), Text(3), Action(4);

    object Serializer : KSerializer<SettingItemKind> by
        NumericEnum("SettingItemKind", SettingItemKind.entries, { it.code })
}

@Serializable
data class NavigationHistoryEntry(val url: String, val title: String)

@Serializable
data class NavigationHistorySnapshot(
    val currentIndex: Int,
    val entries: List<NavigationHistoryEntry>,
    val scrollX: Double,
    val scrollY: Double,
)

@Serializable
data class TabNode(
    val id: String,
    val spaceId: String,
    val parentTabId: String? = null,
    val orderKey: String,
    val title: String,
    val url: String,
    val faviconUrl: String? = null,
    val isPinned: Boolean,
    val isActive: Boolean,
    val isLoading: Boolean,
    val canGoBack: Boolean,
    val canGoForward: Boolean,
    val isMuted: Boolean,
    val isAudible: Boolean,
    val memoryTier: TabMemoryTier,
    val blockedCount: Int,
    val isLocalProject: Boolean,
    val localOrigin: String? = null,
    val lastActiveUnixMs: Long,
    val depth: Int,
)

@Serializable
data class Space(
    val id: String,
    val name: String,
    val iconGlyph: String,
    val accentHex: String,
    val orderKey: String,
    val pinnedTabs: List<TabNode>,
    val treeTabs: List<TabNode>,
)

typealias TabNodeSnapshot = TabNode
typealias SpaceSnapshot = Space

@Serializable
data class OmniBarSuggestion(
    val id: String,
    val kind: OmniBarSuggestionKind,
    val title: String,
    val subtitle: String,
    val urlOrAction: String,
    val score: Int,
    val tabId: String? = null,
)

@OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)
@Serializable
data class SettingDescriptor(
    val key: String,
    val section: String,
    val title: String,
    val description: String,
    val kind: SettingItemKind,
    val boolValue: Boolean,
    val stringValue: String,
    val choices: List<String>,
    @kotlinx.serialization.EncodeDefault(kotlinx.serialization.EncodeDefault.Mode.NEVER)
    val choiceLabels: List<String> = emptyList(),
    @kotlinx.serialization.EncodeDefault(kotlinx.serialization.EncodeDefault.Mode.NEVER)
    val platforms: List<String>? = null,
)

@Serializable
data class ContextMenuItem(
    val actionId: String,
    val label: String,
    val accelerator: String? = null,
    val iconGlyph: String? = null,
    val isEnabled: Boolean,
    val isChecked: Boolean,
    val isSeparator: Boolean,
    val children: List<ContextMenuItem>,
)

@Serializable
data class InstalledExtensionInfo(
    val extensionId: String,
    val name: String,
    val version: String,
    val description: String,
    val enabled: Boolean,
    val unpackedDir: String,
    val defaultPopupPath: String? = null,
    val iconPath: String? = null,
    val hasBackground: Boolean,
    val targetProfile: String,
)

@Serializable
data class PwaAppInfo(
    val id: String,
    val name: String,
    val startUrl: String,
    val scope: String,
    val themeColor: String? = null,
    val iconPath: String,
    val shortcutPath: String? = null,
    val aumid: String,
)

@Serializable
data class LocalProjectInfo(
    val id: String,
    val folderPath: String,
    val folderHash: String,
    val virtualHost: String,
    val entryUrl: String,
    val displayName: String,
)

@Serializable
data class AdblockSummary(
    val enabled: Boolean,
    val totalBlockedCount: Long,
    val ruleCount: Int,
    val currentSiteAllowlisted: Boolean,
)

@Serializable
data class BrowserViewModel(
    val activeSpaceId: String,
    val activeTabId: String? = null,
    val spaces: List<Space>,
    val adblock: AdblockSummary,
    val extensions: List<InstalledExtensionInfo>,
    val pwaApps: List<PwaAppInfo>,
    val localProjects: List<LocalProjectInfo>,
    val syncPendingOpCount: Long,
    val deviceNodeId: String,
)

@Serializable
data class AdblockCheckResult(
    val blocked: Boolean,
    val matchedRule: String? = null,
    val redirectAsset: String? = null,
)

@Serializable
data class CosmeticFilterResult(val hideSelectors: List<String>, val injectedScript: String)

@Serializable
data class SyncStatus(val deviceNodeId: String, val pendingOps: Long, val hlc: String)

@Serializable
data class PwaManifestCandidate(
    val name: String,
    val startUrl: String,
    val scope: String,
    val themeColor: String? = null,
    val iconUrl: String? = null,
    val iconPngBytes: String? = null, // Standard base64 on the Rust wire.
    val icons: List<ManifestIcon> = emptyList(),
    val iconUrls: List<String> = emptyList(),
    val faviconCacheDir: String? = null,
)
