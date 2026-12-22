package com.lookie.genericime

import com.highcapable.yukihookapi.hook.param.HookChain
import com.highcapable.yukihookapi.hook.param.PackageParam
import com.highcapable.yukihookapi.hook.core.YukiHookCreator
import java.lang.reflect.Member

internal typealias YukiChain = HookChain

internal val YukiChain.thisObject: Any
    get() = instance

/**
 * YukiHook 1.5 runtime bridge shared by all hook installers.
 * The active [PackageParam] is bound once per `onHook` generation and cleared on hot reload dispose.
 */
internal object YukiHookBridge {
    @Volatile
    private var boundParam: PackageParam? = null

    fun bind(param: PackageParam) {
        boundParam = param
    }

    fun dispose() {
        boundParam = null
    }

    val moduleApkPath: String?
        get() = boundParam?.module?.sourceDir

    /** Preferred YukiHook chain hook over a reflected JDK Member. */
    fun hook(member: Member, handler: (YukiChain) -> Any?) {
        val param = boundParam
            ?: throw IllegalStateException("YukiHook PackageParam is not bound")
        with(param) {
            member.intercept { handler(this) }
        }
    }

    /** Classic YukiHook hook when argument or return-value rewriting is required. */
    fun classicHook(
        member: Member,
        block: YukiHookCreator.ClassicMemberHooker.() -> Unit,
    ) {
        val param = boundParam
            ?: throw IllegalStateException("YukiHook PackageParam is not bound")
        with(param) {
            member.hook(hooker = block)
        }
    }
}
