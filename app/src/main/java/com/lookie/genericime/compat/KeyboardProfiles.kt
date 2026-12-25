package com.lookie.genericime.compat

import android.content.pm.ApplicationInfo
import android.util.Log
import com.lookie.genericime.format.FormatIds

internal data class EngineHookProfile(
    val engineClass: String,
    val startUpMethod: String,
    val startUpMinArgs: Int,
    val startUpMaxArgs: Int,
    val stringOnlyArgs: Boolean,
    val inputTypeArgIndex: Int,
)

internal data class ResourceHookProfile(
    val resourceUtilClasses: List<String>,
    val resourceRefreshMethods: List<String>,
    val resourceRefreshSync: Boolean = false,
    val kernelClass: String,
    val kernelRestartMethods: List<String>,
    val vocabularyClass: String,
    val vocabularyRestoreMethod: String,
    val vocabularyDeleteMethod: String,
)

internal data class SettingsHookProfile(
    val fragmentClass: String,
    val androidXFragmentClass: String,
    val onCreatePreferencesMethod: String,
    val onActivityResultMethod: String,
    val preferenceClass: String,
    val cardPreferenceClass: String,
    val preferenceCategoryClass: String,
    val preferenceGroupClass: String,
    val builtInSchemeKeys: List<String>,
    val twoStatePreferenceClass: String,
    val switchPreferenceClass: String,
    val fallbackSwitchPreferenceClass: String,
    val schemeCategoryKey: String,
    val settingsCategoryKey: String,
)

internal data class NativeAbiProfile(
    val engineLibrary: String,
    val okimLibrary: String,
    val getEngineOffset: Int,
    val engineSdkOffset: Int,
    val getSessionOffset: Int,
    val sessionResourceModuleOffset: Int,
    val acquireFstOffset: Int,
    val builderCtorOffset: Int,
    val getBestIncodesOffset: Int,
    val resWubiOpenOffset: Int,
    val resWubiGetCodeOffset: Int,
    val builderBuildOffset: Int,
    val builderOutPtrOffset: Int,
    val builderOutLenOffset: Int,
    val builderOutCapOffset: Int,
    val builderAllocSize: Int,
    val fstScanIds: IntArray,
    val zWildcardOffsets: IntArray,
    val zWildcardEnabledBytes: ByteArray,
    val zWildcardDisabledBytes: ByteArray,
) {
    fun abiInts(): IntArray = intArrayOf(
        getEngineOffset,
        engineSdkOffset,
        getSessionOffset,
        sessionResourceModuleOffset,
        acquireFstOffset,
        builderCtorOffset,
        getBestIncodesOffset,
        resWubiOpenOffset,
        resWubiGetCodeOffset,
        builderBuildOffset,
        builderOutPtrOffset,
        builderOutLenOffset,
        builderOutCapOffset,
        builderAllocSize,
    )
}

internal data class KeyboardProfile(
    val id: String,
    val versionNamePrefixes: Set<String>,
    val versionNameBelow: String?,
    val versionCode: Long?,
    val versionCodeBelow: Long?,
    val targetPackage: String,
    val appDataRoot: String,
    val dictionaryNames: Set<String>,
    val stagingName: String,
    val sourceTableFile: String? = null,
    val defaultFstPair: Pair<Int, Int>,
    val formatId: String = FormatIds.GENERIC,
    val legacyFormatId: String = FormatIds.LEGACY,
    val builderAdapter: String = FormatIds.BUILDER_OKIM_3,
    val outputFormat: String = FormatIds.VALIDATOR_OWBD,
    val tableRoles: List<String> = listOf(FormatIds.ROLE_PRIMARY, FormatIds.ROLE_SECONDARY, FormatIds.ROLE_AUX),
    val defaultTableRole: String = FormatIds.ROLE_PRIMARY,
    val targetIds: List<String> = listOf(FormatIds.TARGET_PRIMARY, FormatIds.TARGET_SECONDARY),
    val defaultBuilderResources: List<Int> = listOf(3, 4),
    val defaultAsset: String? = null,
    val defaultOemAsset: String = "assets/resources/wb.bin",
    val legacyTableKeys: Map<String, String> = mapOf(
        FormatIds.ROLE_PRIMARY to "wb86",
        FormatIds.ROLE_SECONDARY to "wb98",
        FormatIds.ROLE_AUX to "wbnew",
    ),
    val legacyTargetIds: Map<String, String> = mapOf(
        "wb.bin" to FormatIds.TARGET_PRIMARY,
        "wb_down.bin" to FormatIds.TARGET_SECONDARY,
    ),
    val engine: EngineHookProfile,
    val resources: ResourceHookProfile,
    val settings: SettingsHookProfile,
    val nativeAbi: NativeAbiProfile,
    val keyboardNameMethod: String = "y",
) {
    val filesDir: String get() = "$appDataRoot/files"
    val resourcesDir: String get() = "$filesDir/resources"
    val genericimeDir: String get() = "$filesDir/genericime"
    val schemesDir: String get() = "$genericimeDir/schemes"
    val stateFile: String get() = "$genericimeDir/schema_state.json"
    val zWildcardStateFile: String get() = "$filesDir/genericime_settings/z_wildcard_enabled"
    val shortCodePriorityStateFile: String get() = "$filesDir/genericime_settings/short_code_priority_enabled"
    val nativeLibraryDir: String get() = "$filesDir/native"
    val stagingDir: String get() = "$genericimeDir/staging"
    val stagingFile: String get() = "$stagingDir/$stagingName"
    val formatParams: Map<String, String>
        get() = mapOf(
            "builderAdapter" to builderAdapter,
            "outputFormat" to outputFormat,
            "resources" to defaultBuilderResources.joinToString("/"),
            "asset" to (defaultAsset ?: "oem:$defaultOemAsset"),
        )
}

internal object KeyboardProfiles {
    const val TAG = "GenericIme"

    private const val V1_10_23_17_VERSION_CODE = 1520023L
    private const val V1_9_25_17_VERSION_CODE = 1519025L

    val V1_9_25_17 = KeyboardProfile(
        id = "oplus-keyboard-1.9.25.17",
        versionNamePrefixes = setOf("1.9.25.17"),
        versionNameBelow = null,
        versionCode = V1_9_25_17_VERSION_CODE,
        versionCodeBelow = null,
        targetPackage = "com.oplus.keyboard",
        appDataRoot = "/data/user/0/com.oplus.keyboard",
        dictionaryNames = setOf("wb.bin", "wb_down.bin"),
        stagingName = "wb_custom.bin",
        defaultFstPair = 3 to 4,
        engine = EngineHookProfile(
            engineClass = "com.oplus.keyboard.kernel.Engine",
            startUpMethod = "startUp",
            startUpMinArgs = 2,
            startUpMaxArgs = 3,
            stringOnlyArgs = true,
            inputTypeArgIndex = 0,
        ),
        resources = ResourceHookProfile(
            resourceUtilClasses = listOf("com.oplus.keyboard.base.util.e"),
            resourceRefreshMethods = listOf("d"),
            kernelClass = "com.oplus.keyboard.kernel.Kernel",
            kernelRestartMethods = listOf("restartForVocabulary", "restartEngine", "tryStartUpAfterStop"),
            vocabularyClass = "com.oplus.keyboard.settings.vocabulary.G",
            vocabularyRestoreMethod = "I",
            vocabularyDeleteMethod = "K",
        ),
        settings = SettingsHookProfile(
            fragmentClass = "com.oplus.keyboard.settings.WubiInputFragment",
            androidXFragmentClass = "androidx.fragment.app.Fragment",
            onCreatePreferencesMethod = "onCreatePreferences",
            onActivityResultMethod = "onActivityResult",
            preferenceClass = "androidx.preference.Preference",
            cardPreferenceClass = "com.coui.appcompat.preference.COUIPreference",
            preferenceCategoryClass = "androidx.preference.PreferenceCategory",
            preferenceGroupClass = "androidx.preference.PreferenceGroup",
            builtInSchemeKeys = listOf("wubi86", "wubi98", "wubi06"),
            twoStatePreferenceClass = "androidx.preference.TwoStatePreference",
            switchPreferenceClass = "com.coui.appcompat.preference.COUISwitchPreference",
            fallbackSwitchPreferenceClass = "androidx.preference.SwitchPreference",
            schemeCategoryKey = "key_wubi_scheme",
            settingsCategoryKey = "key_wubi_setting",
        ),
        nativeAbi = NativeAbiProfile(
            engineLibrary = "libengine_jni.so",
            okimLibrary = "libokim_shared.so",
            getEngineOffset = 0x11a04,
            engineSdkOffset = 0x8,
            getSessionOffset = 0x25cdf8,
            sessionResourceModuleOffset = 0x10,
            acquireFstOffset = 0x2364b8,
            builderCtorOffset = 0x21f488,
            getBestIncodesOffset = 0x2208f8,
            resWubiOpenOffset = 0x2210c0,
            resWubiGetCodeOffset = 0x221300,
            builderBuildOffset = 0x21f5b4,
            builderOutPtrOffset = 0x150,
            builderOutLenOffset = 0x158,
            builderOutCapOffset = 0x160,
            builderAllocSize = 0x200,
            fstScanIds = intArrayOf(3, 4, 6, 7, 17, 20),
            zWildcardOffsets = intArrayOf(0x241ba4, 0x241fc8),
            zWildcardEnabledBytes = byteArrayOf(
                0x42.toByte(), 0x0f.toByte(), 0x80.toByte(), 0x52.toByte(),
                0xc0.toByte(), 0x04.toByte(), 0x00.toByte(), 0x54.toByte(),
            ),
            zWildcardDisabledBytes = byteArrayOf(
                0x62.toByte(), 0x0f.toByte(), 0x80.toByte(), 0x52.toByte(),
                0x1f.toByte(), 0x20.toByte(), 0x03.toByte(), 0xd5.toByte(),
            ),
        ),
    )

    /** 旧版本资源链保留；FST 9/11 只作为旧 profile 的默认值，不用于当前 so。 */
    val LEGACY = V1_9_25_17.copy(
        id = "oplus-keyboard-legacy",
        versionNamePrefixes = emptySet(),
        versionNameBelow = "1.9.25.17",
        versionCode = null,
        versionCodeBelow = V1_9_25_17_VERSION_CODE,
        defaultFstPair = 9 to 11,
    )

    /**
     * 1.10.23.17 native/obfuscation differences from 1.9.25.17:
     * - AssetsUtils#d(Context,boolean,Continuation) -> #c(Context,boolean)
     * - WubiExtVocabularyDownloadManager G -> F
     * - libokim_shared.so / libengine_jni.so rebuilt; ABI offsets re-resolved by ELF symbols
     *   and Z-wildcard patch sites re-aligned in RetrieverWubi::itn_traverse_wubi.
     */
    val CURRENT = V1_9_25_17.copy(
        id = "oplus-keyboard-1.10.23.17",
        versionNamePrefixes = setOf("1.10.23.17"),
        versionCode = V1_10_23_17_VERSION_CODE,
        keyboardNameMethod = "E",
        resources = V1_9_25_17.resources.copy(
            resourceRefreshMethods = listOf("c"),
            resourceRefreshSync = true,
            vocabularyClass = "com.oplus.keyboard.settings.vocabulary.F",
        ),
        nativeAbi = NativeAbiProfile(
            engineLibrary = "libengine_jni.so",
            okimLibrary = "libokim_shared.so",
            getEngineOffset = 0x1219c,
            engineSdkOffset = 0x8,
            getSessionOffset = 0x1ebee8,
            sessionResourceModuleOffset = 0x10,
            acquireFstOffset = 0x1c4f18,
            builderCtorOffset = 0x1ad3ec,
            getBestIncodesOffset = 0x1ae98c,
            resWubiOpenOffset = 0x1af174,
            resWubiGetCodeOffset = 0x1af3d4,
            builderBuildOffset = 0x1ad520,
            builderOutPtrOffset = 0x150,
            builderOutLenOffset = 0x158,
            builderOutCapOffset = 0x160,
            builderAllocSize = 0x200,
            fstScanIds = intArrayOf(3, 4, 6, 7, 17, 20),
            zWildcardOffsets = intArrayOf(0x1d06fc, 0x1d0a9c),
            zWildcardEnabledBytes = byteArrayOf(
                0x42.toByte(), 0x0f.toByte(), 0x80.toByte(), 0x52.toByte(),
                0x81.toByte(), 0x0a.toByte(), 0x00.toByte(), 0x54.toByte(),
            ),
            zWildcardDisabledBytes = byteArrayOf(
                0x62.toByte(), 0x0f.toByte(), 0x80.toByte(), 0x52.toByte(),
                0x54.toByte(), 0x00.toByte(), 0x00.toByte(), 0x14.toByte(),
            ),
        ),
    )

    private val ALL = listOf(CURRENT, V1_9_25_17, LEGACY)

    fun detect(info: ApplicationInfo, loader: ClassLoader): KeyboardProfile {
        val versionName = readString(info, "versionName")
        val versionCode = readLong(info, "longVersionCode") ?: readInt(info, "versionCode")?.toLong()
        Log.i(TAG, "target version detected name=$versionName code=$versionCode")

        val matched = ALL.firstOrNull { profile ->
            val nameMatch = profile.versionNamePrefixes.any { prefix ->
                versionName?.startsWith(prefix) == true
            }
            val codeMatch = profile.versionCode != null && profile.versionCode == versionCode
            val nameBelowMatch = profile.versionNameBelow != null &&
                isVersionBelow(versionName, profile.versionNameBelow)
            val belowMatch = profile.versionCodeBelow != null && versionCode != null &&
                versionCode < profile.versionCodeBelow
            nameMatch || codeMatch || nameBelowMatch || belowMatch
        }
        if (matched != null) {
            Log.i(TAG, "target profile selected=${matched.id}")
            return matched
        }

        val fallback = if (canLoad(loader, LEGACY.resources.resourceUtilClasses.firstOrNull() ?: "") &&
            !canLoad(loader, CURRENT.settings.fragmentClass)) LEGACY else CURRENT
        Log.w(
            TAG,
            "target profile fallback=${fallback.id} reason=version-unknown " +
                "name=$versionName code=$versionCode " +
                "ACTION: verify hooks and NativeAbiProfile, add new KeyboardProfile if changed",
        )
        return fallback
    }

    private fun isVersionBelow(actual: String?, reference: String): Boolean {
        if (actual == null) return false
        val left = versionTuple(actual) ?: return false
        val right = versionTuple(reference) ?: return false
        for (index in 0 until maxOf(left.size, right.size)) {
            val a = left.getOrElse(index) { 0 }
            val b = right.getOrElse(index) { 0 }
            if (a != b) return a < b
        }
        return false
    }

    private fun versionTuple(raw: String): List<Int>? {
        val match = Regex("^(\\d+(?:\\.\\d+)*)").find(raw) ?: return null
        return match.groupValues[1].split('.').mapNotNull { it.toIntOrNull() }
    }

    private fun readString(info: ApplicationInfo, name: String): String? = runCatching {
        info.javaClass.getField(name).get(info) as? String
    }.getOrNull()

    private fun readInt(info: ApplicationInfo, name: String): Int? = runCatching {
        info.javaClass.getField(name).get(info) as? Int
    }.getOrNull()

    private fun readLong(info: ApplicationInfo, name: String): Long? = runCatching {
        info.javaClass.getField(name).get(info) as? Long
    }.getOrNull()

    private fun canLoad(loader: ClassLoader, name: String): Boolean = runCatching {
        Class.forName(name, false, loader)
        true
    }.getOrDefault(false)
}

internal object TargetRuntime {
    @Volatile
    private var profile: KeyboardProfile = KeyboardProfiles.CURRENT

    val current: KeyboardProfile get() = profile

    fun install(profile: KeyboardProfile) {
        this.profile = profile
        Log.i(KeyboardProfiles.TAG, "target runtime installed profile=${profile.id}")
    }
}
