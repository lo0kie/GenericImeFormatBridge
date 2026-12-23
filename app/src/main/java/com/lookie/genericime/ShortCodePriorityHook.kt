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
 * The SPACE/RETURN default commit is rewritten to the first visible candidate so the
 * committed word always matches the re-ordered list shown to the user.
 */
internal object ShortCodePriorityHook {
    private const val FIELD = "shortCodePriority"

    @Volatile
    private var ranks: Map<String, List<String>> = emptyMap()

    /** First visible candidate per code, recorded when a re-ordered list is published to the UI. */
    private val lastVisibleFirst = java.util.concurrent.ConcurrentHashMap<String, String>()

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
            if (label.startsWith("postValue")) {
                sorted.firstOrNull()?.let { first -> textOf(first) }?.let { first ->
                    lastVisibleFirst[code] = first
                }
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

        installSpaceCommitHook(loader, kernelClass, kernelInstance, candidateTextField)
        GenericLog.i("$FIELD: installed $installed methods enabled=${isEnabled()} codes=${ranks.size}")
    }

    /**
     * The host native engine keeps its own candidate order and index-based selection.
     * The SPACE/RETURN default-commit path (`KernelInputProcessor.processCommitKeyOnly$2`)
     * stores `Engine.getCommit()` into `KernelInputProcessor.commitText` BEFORE our re-order
     * of the visible candidate list. Rewrite that commit text to the first visible
     * (re-ordered) candidate when it differs, so SPACE commits what the user actually sees.
     *
     * `KernelInputProcessor.setCommitText(String)` is only called from the commit-key coroutine
     * (`processCommitKeyOnly$2`), so the rewrite is scoped to SPACE/RETURN default commits.
     *
     * A fifth key on a 4-letter code (五码顶屏) auto-commits through the normal key-processing
     * path (`processAndGetLocalCandidates`), which assigns `this.commitText` directly without
     * calling the setter. `getCommitText()` is therefore hooked as well: for any non-empty
     * commit whose pre-process composition is a short code, the returned text is replaced by
     * the first candidate that was actually shown for that code.
     */
    @Suppress("UNCHECKED_CAST")
    private fun installSpaceCommitHook(
        loader: ClassLoader,
        kernelClass: Class<*>,
        kernelInstance: Any,
        candidateTextField: java.lang.reflect.Field?,
    ) {
        val processorClass = runCatching {
            Class.forName("com.oplus.keyboard.kernel.KernelInput\$KernelInputProcessor", false, loader)
        }.getOrNull() ?: return
        val composingBeforeField = runCatching {
            processorClass.getDeclaredField("composingBeforeProcess").apply { isAccessible = true }
        }.getOrNull()

        fun visibleFirst(): String? = runCatching {
            val liveData = kernelClass.getMethod("getCandidatesLiveData").invoke(kernelInstance)
            val list = liveData.javaClass.getMethod("getValue").invoke(liveData) as? List<Any?>
            val firstCandidate = list?.firstOrNull() ?: return@runCatching null
            val textField = candidateTextField ?: return@runCatching null
            if (firstCandidate.javaClass.name == "com.oplus.keyboard.kernel.Candidate") {
                textField.get(firstCandidate) as? String
            } else null
        }.getOrNull()

        val setCommitText = runCatching {
            processorClass.getDeclaredMethod("setCommitText", String::class.java)
        }.getOrNull()
        if (setCommitText != null) {
            YukiHookBridge.classicHook(setCommitText) {
                before {
                    val original = args.getOrNull(0) as? String ?: return@before
                    if (original.isEmpty()) return@before
                    val code = runCatching { composingBeforeField?.get(instance)?.toString() }.getOrNull()
                        ?: return@before
                    val order = ranks[code.lowercase()] ?: return@before
                    if (order.size < 2) return@before
                    // Only trust the live list when its first item belongs to this code's
                    // re-ordered candidates; otherwise fall back to the last list shown for it.
                    val live = visibleFirst()?.takeIf { it in order }
                    val target = live ?: lastVisibleFirst[code.lowercase()] ?: order.firstOrNull()
                    if (!target.isNullOrEmpty() && target != original) {
                        GenericLog.i("$FIELD: spaceRewrite code=$code commit [$original] -> [$target]")
                        args[0] = target
                    }
                }
            }
        }

        val getCommitText = runCatching {
            processorClass.getDeclaredMethod("getCommitText")
        }.getOrNull()
        if (getCommitText != null) {
            YukiHookBridge.classicHook(getCommitText) {
                after {
                    val current = result as? String ?: return@after
                    if (current.isEmpty() || !isEnabled()) return@after
                    val code = runCatching { composingBeforeField?.get(instance)?.toString() }.getOrNull()
                        ?: return@after
                    val order = ranks[code.lowercase()] ?: return@after
                    if (order.size < 2) return@after
                    val live = visibleFirst()
                    val remembered = lastVisibleFirst[code.lowercase()]
                    // On a fifth-key top-screen the live list may already belong to the new
                    // composition (the 5th key's own candidates). Only accept it if its first
                    // item is one of this code's re-ordered candidates.
                    val liveValid = live?.takeIf { it in order }
                    val target = liveValid ?: remembered ?: order.firstOrNull()
                    GenericLog.d(
                        "$FIELD: commitTextHook code=$code current=[$current] live=[$live] " +
                            "remembered=[$remembered] target=[$target]",
                    )
                    if (!target.isNullOrEmpty() && target != current) {
                        GenericLog.i("$FIELD: autoCommitRewrite code=$code commit [$current] -> [$target]")
                        result = target
                    }
                }
            }
        }
        GenericLog.i(
            "$FIELD: installed commit hooks setCommitText=$setCommitText getCommitText=$getCommitText",
        )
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
            lastVisibleFirst.clear()
            GenericLog.i("$FIELD: loaded ${built.size} short-code orders from ${table.name}")
        }.onFailure { GenericLog.e("$FIELD: load ranks failed", it) }
    }

    fun dispose() = Unit
}
