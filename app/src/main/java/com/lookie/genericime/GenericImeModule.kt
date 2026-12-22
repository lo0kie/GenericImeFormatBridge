package com.lookie.genericime

import com.lookie.genericime.compat.KeyboardProfiles
import com.lookie.genericime.compat.TargetRuntime
import com.lookie.genericime.core.GenericLog
import com.lookie.genericime.core.NativeBridge
import io.github.libxposed.api.XposedModule
import io.github.libxposed.api.XposedModuleInterface

class GenericImeModule : XposedModule() {
    override fun onModuleLoaded(param: XposedModuleInterface.ModuleLoadedParam) {
        GenericLog.i(
            "GenericIme loaded, process=${param.processName}, api=$apiVersion, " +
                "framework=$frameworkName $frameworkVersion"
        )
    }

    override fun onPackageReady(param: XposedModuleInterface.PackageReadyParam) {
        if (param.packageName != TARGET) {
            GenericLog.d("skip package=${param.packageName}")
            return
        }
        GenericLog.i("onPackageReady target=${param.packageName}")
        val profile = KeyboardProfiles.detect(param.applicationInfo, param.classLoader)
        GenericLog.i("detected keyboard profile id=${profile.id}")
        TargetRuntime.install(profile)
        NativeBridge.configure(profile.nativeAbi)
        runCatching {
            KeyboardHookInstaller.install(this, param.classLoader)
            ResourceHookInstaller.install(this, param.classLoader)
        }.onFailure {
            GenericLog.e("install hook failed target=${param.packageName}", it)
        }
        runCatching {
            WubiSettingsHook.install(this, param.classLoader)
        }.onFailure {
            GenericLog.e("install wubiSettingsHook failed target=${param.packageName}", it)
        }
        runCatching {
            KeyboardSwitcherLabelHook.install(this, param.classLoader)
        }.onFailure {
            GenericLog.e("install keyboardSwitcherLabel failed target=${param.packageName}", it)
        }
    }
}

private const val TARGET = "com.oplus.keyboard"
