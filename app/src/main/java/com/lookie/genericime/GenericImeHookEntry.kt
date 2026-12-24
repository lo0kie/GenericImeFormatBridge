package com.lookie.genericime

import com.highcapable.yukihookapi.annotation.xposed.YukiHookLibXposedEntry
import com.highcapable.yukihookapi.hook.factory.configure
import com.highcapable.yukihookapi.hook.factory.encase
import com.highcapable.yukihookapi.hook.xposed.YukiHookXposedModule
import com.highcapable.yukihookapi.hook.xposed.reload.lifecycle.registerModuleLifecycle
import com.lookie.genericime.compat.KeyboardProfiles
import com.lookie.genericime.compat.TargetRuntime
import com.lookie.genericime.core.GenericLog
import com.lookie.genericime.core.NativeBridge

private const val TARGET = "com.oplus.keyboard"

/**
 * YukiHook 1.5 entry (libxposed API 102) with hot reload enabled.
 * All hook installers use YukiHook's chain hook API via [YukiHookBridge].
 */
@YukiHookLibXposedEntry(
    targetApiVersion = 102,
    scope = [TARGET],
    staticScope = true,
    hotReload = YukiHookLibXposedEntry.HotReload.AUTO,
)
object GenericImeHookEntry : YukiHookXposedModule {
    override fun onInit() {
        configure { debug = BuildConfig.DEBUG }
        registerModuleLifecycle {
            onDispose { disposeGenerationalState() }
        }
    }

    override fun onHook() = encase {
        loadApp(TARGET) {
            YukiHookBridge.bind(this)
            GenericLog.i("YukiHook onHook target=$TARGET")
            val loader = hostClassLoader ?: error("target classloader unavailable for $TARGET")
            val profile = KeyboardProfiles.detect(appInfo, loader)
            GenericLog.i("detected keyboard profile id=${profile.id}")
            TargetRuntime.install(profile)
            NativeBridge.configure(profile.nativeAbi)
            runCatching {
                RuntimeShadowHook.install(loader)
            }.onFailure {
                GenericLog.e("install runtimeShadowHook failed target=$TARGET", it)
            }
            runCatching {
                KeyboardHookInstaller.install(loader)
            }.onFailure {
                GenericLog.e("install keyboardHookInstaller failed target=$TARGET", it)
            }
            runCatching {
                ResourceHookInstaller.install(loader)
            }.onFailure {
                GenericLog.e("install resourceHookInstaller failed target=$TARGET", it)
            }
            runCatching {
                WubiSettingsHook.install(loader)
            }.onFailure {
                GenericLog.e("install wubiSettingsHook failed target=$TARGET", it)
            }
            runCatching {
                KeyboardSwitcherLabelHook.install(loader)
            }.onFailure {
                GenericLog.e("install keyboardSwitcherLabelHook failed target=$TARGET", it)
            }
            runCatching {
                ClipboardCapacityHook.install(loader)
            }.onFailure {
                GenericLog.e("install clipboardCapacityHook failed target=$TARGET", it)
            }
            runCatching {
                ShortCodePriorityHook.install(loader)
            }.onFailure {
                GenericLog.e("install shortCodePriorityHook failed target=$TARGET", it)
            }
        }
    }

    private fun disposeGenerationalState() {
        KeyboardHookInstaller.dispose()
        WubiSettingsHook.dispose()
        KeyboardSwitcherLabelHook.dispose()
        ClipboardCapacityHook.dispose()
        ShortCodePriorityHook.dispose()
        YukiHookBridge.dispose()
        GenericLog.i("YukiHook generational state disposed")
    }
}
