package com.lookie.genericime

import com.lookie.genericime.compat.TargetRuntime
import com.lookie.genericime.core.GenericLog
import java.io.File

/**
 * Tiger-code official order: candidates are ordered by word frequency (descending)
 * in the source table, ties broken by line order. The host native builder instead
 * ranks candidates by its OEM 1gram LM score, which puts "没有" ahead of the 1-letter
 * 简码 "能" for code `k`.
 *
 * When enabled, this hook re-orders short-code (1..4 letter) candidates according to
 * the active schema's canonical TSV line order; unlisted host candidates stay after.
 */
internal object ShortCodePriorityHook {
    private const val FIELD = "shortCodePriority"

    @Volatile
    private var ranks: Map<String, List<String>> = emptyMap()

    private val stateFile: File get() = File("${TargetRuntime.current.shortCodePriorityStateFile}")

    fun isEnabled(): Boolean = runCatching {
        val enabled = if (!stateFile.exists()) true else stateFile.readText().trim() == "1"
        GenericLog.d("$FIELD: read enabled=$enabled")
        enabled
    }.onFailure {
        GenericLog.e("$FIELD: read state failed", it)
    }.getOrDefault(true)

    fun setEnabled(enabled: Boolean): Boolean = runCatching {
        stateFile.parentFile?.mkdirs()
        stateFile.writeText(if (enabled) "1\n" else "0\n")
        GenericLog.i("$FIELD: state changed enabled=$enabled")
        true
    }.onFailure {
        GenericLog.e("$FIELD: write state failed enabled=$enabled", it)
    }.getOrDefault(false)

    @Suppress("UNCHECKED_CAST")
    fun install(loader: ClassLoader) {
        loadRanks()
        val kernelClass = Class.forName("com.oplus.keyboard.kernel.Kernel", false, loader)
        val composingField = kernelClass.declaredFields.firstOrNull { it.name == "composition" }?.apply {
            isAccessible = true
        }
        val textField = Class.forName("com.oplus.keyboard.kernel.LocalCandidate", false, loader)
            .declaredFields.firstOrNull { it.name == "text" }?.apply { isAccessible = true }
        val candidateTextField = Class.forName("com.oplus.keyboard.kernel.Candidate", false, loader)
            .declaredFields.firstOrNull { it.name == "text" }?.apply { isAccessible = true }
        val kernelInstance = runCatching {
            kernelClass.getField("INSTANCE").get(null)
        }.getOrNull()
        if (composingField == null || textField == null || kernelInstance == null) {
            GenericLog.e("$FIELD: required fields not found")
            return
        }
        fun textOf(item: Any?): String? = runCatching {
            when (item?.javaClass?.name) {
                "com.oplus.keyboard.kernel.LocalCandidate" -> textField.get(item) as? String
                "com.oplus.keyboard.kernel.Candidate" -> candidateTextField?.get(item) as? String
                else -> null
            }
        }.getOrNull()

        fun reorder(list: MutableList<Any?>, label: String) {
            if (!isEnabled() || list.size < 2) return
            val code = runCatching {
                composingField.get(kernelInstance)?.toString()?.lowercase()
            }.getOrNull() ?: return
            val order = ranks[code]?.takeIf { it.size >= 2 } ?: return
            val texts = list.map { item -> textOf(item) }
            val sorted = ArrayList<Any?>(list.size)
            val used = BooleanArray(list.size)
            for (word in order) {
                val index = list.indices.firstOrNull { i -> texts[i] == word && !used[i] }
                if (index != null) {
                    used[index] = true
                    sorted.add(list[index])
                }
            }
            for (i in list.indices) {
                if (!used[i]) sorted.add(list[i])
            }
            if (sorted != list) {
                for (i in list.indices) list[i] = sorted[i]
                GenericLog.i(
                    "$FIELD: $label code=$code reordered ${texts.take(4)} -> " +
                        sorted.take(4).map { textOf(it) },
                )
            }
        }

        val targets = listOf(
            "getLocalCandidates",
            "getLocalCandidateList",
            "getProcessedLocalCandidateList",
            "processCandidateWithShiftState",
        )
        var installed = 0
        for (method in kernelClass.declaredMethods) {
            if (method.name !in targets) continue
            val name = method.name
            YukiHookBridge.classicHook(method) {
                after {
                    val list = result as? MutableList<Any?> ?: return@after
                    reorder(list, name)
                }
            }
            installed++
        }

        val liveDataClass = Class.forName("com.oplus.keyboard.kernel.CandidatesLivaData", false, loader)
        for (method in liveDataClass.declaredMethods) {
            if (method.name != "postValue" && method.name != "appendPostValue") continue
            if (method.parameterTypes.firstOrNull() != List::class.java) continue
            val name = method.name
            YukiHookBridge.classicHook(method) {
                before {
                    // Must reorder before the host builds filteredCandidates and posts
                    // CandidatesData; SafeLivedata dispatches synchronously on the main thread.
                    for (index in 0..1) {
                        val list = args.getOrNull(index) as? MutableList<Any?> ?: continue
                        reorder(list, "$name#$index")
                    }
                }
            }
            installed++
        }

        for (method in liveDataClass.declaredMethods) {
            if (method.name != "filterCandidate") continue
            if (method.parameterTypes.size != 1 || method.parameterTypes[0] != List::class.java) continue
            if (method.returnType != List::class.java) continue
            YukiHookBridge.classicHook(method) {
                after {
                    val list = result as? MutableList<Any?> ?: return@after
                    reorder(list, "filterCandidate")
                }
            }
            installed++
        }
        GenericLog.i("$FIELD: installed $installed methods enabled=${isEnabled()} codes=${ranks.size}")
    }

    fun reload() = loadRanks()

    private fun loadRanks() {
        val activeSlot = runCatching {
            Regex("\"activeSlot\"\\s*:\\s*(\\d+)")
                .find(File("${TargetRuntime.current.schemesDir}/registry.json").readText())
                ?.groupValues?.get(1)?.toInt() ?: 1
        }.getOrDefault(1)
        val table = File("${TargetRuntime.current.schemesDir}/slot$activeSlot/tables/primary.txt")
        val built = HashMap<String, ArrayList<String>>()
        runCatching {
            table.useLines { lines ->
                for (line in lines) {
                    val parts = line.split('\t')
                    if (parts.size != 2) continue
                    val code = parts[1].trim().lowercase()
                    val word = parts[0].trim()
                    if (code.isEmpty() || code.length > 4 || word.isEmpty()) continue
                    val list = built.getOrPut(code) { ArrayList() }
                    if (list.size < 16 && word !in list) list.add(word)
                }
            }
            ranks = built
            GenericLog.i("$FIELD: loaded ${built.size} short-code orders from ${table.name}")
        }.onFailure { GenericLog.e("$FIELD: load ranks failed", it) }
    }

    fun dispose() = Unit
}
