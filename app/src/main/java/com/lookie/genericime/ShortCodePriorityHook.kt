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
 * The SPACE default commit is rewritten to the first visible candidate so the committed
 * word always matches the re-ordered list shown to the user; RETURN (确定) keeps the
 * host's raw-composition commit.
 */
internal object ShortCodePriorityHook {
    private const val FIELD = "shortCodePriority"
    private val ACTIVE_SLOT = Regex("\"activeSlot\"\\s*:\\s*(\\d+)")

    @Volatile
    private var ranks: Map<String, List<String>> = emptyMap()

    /**
     * In-memory mirror of the settings switch. Candidate hooks fire several times per key
     * press, so the hot path must not read the state file or log once per call. Refreshed
     * at install/reload and updated by [setEnabled].
     */
    @Volatile
    private var enabledCache: Boolean? = null

    /** First visible candidate per code, recorded when a re-ordered list is published to the UI. */
    private val lastVisibleFirst = java.util.concurrent.ConcurrentHashMap<String, String>()
    private const val LAST_VISIBLE_CAP = 4096

    private fun rememberVisible(code: String, value: String?) {
        if (value == null) return
        if (lastVisibleFirst.size >= LAST_VISIBLE_CAP) lastVisibleFirst.clear()
        lastVisibleFirst[code] = value
    }

    private val stateFile: File get() = File("${TargetRuntime.current.shortCodePriorityStateFile}")

    fun isEnabled(): Boolean = enabledCache ?: refreshEnabled()

    private fun refreshEnabled(): Boolean {
        val enabled = runCatching {
            if (!stateFile.exists()) true else stateFile.readText().trim() == "1"
        }.onFailure {
            GenericLog.e("$FIELD: read state failed", it)
        }.getOrDefault(true)
        enabledCache = enabled
        GenericLog.i("$FIELD: state loaded enabled=$enabled")
        return enabled
    }

    fun setEnabled(enabled: Boolean): Boolean = runCatching {
        stateFile.parentFile?.mkdirs()
        stateFile.writeText(if (enabled) "1\n" else "0\n")
        enabledCache = enabled
        GenericLog.i("$FIELD: state changed enabled=$enabled")
        true
    }.onFailure {
        GenericLog.e("$FIELD: write state failed enabled=$enabled", it)
    }.getOrDefault(false)

    @Suppress("UNCHECKED_CAST")
    fun install(loader: ClassLoader) {
        loadRanks()
        refreshEnabled()
        val kernelClass = Class.forName(TargetRuntime.current.resources.kernelClass, false, loader)
        val composingField = kernelClass.declaredFields.firstOrNull { it.name == "composition" }?.apply {
            isAccessible = true
        }
        val localCandidateClass = runCatching {
            Class.forName("com.oplus.keyboard.kernel.LocalCandidate", false, loader)
        }.getOrNull()
        val candidateClass = runCatching {
            Class.forName("com.oplus.keyboard.kernel.Candidate", false, loader)
        }.getOrNull()
        val textField = localCandidateClass
            ?.declaredFields?.firstOrNull { it.name == "text" }?.apply { isAccessible = true }
        val candidateTextField = candidateClass
            ?.declaredFields?.firstOrNull { it.name == "text" }?.apply { isAccessible = true }
        val kernelInstance = runCatching {
            kernelClass.getField("INSTANCE").get(null)
        }.getOrNull()
        if (composingField == null || textField == null || kernelInstance == null) {
            GenericLog.e("$FIELD: required kernel/candidate fields not found profile=${TargetRuntime.current.id}")
            return
        }
        // The commit rewrite is an optional layer. A host without the Candidate wrapper or
        // the commit accessors keeps the pure candidate re-order instead of failing install.
        val getCandidatesLiveData = runCatching { kernelClass.getMethod("getCandidatesLiveData") }.getOrNull()
        val liveDataGetValue = runCatching {
            getCandidatesLiveData?.invoke(kernelInstance)?.javaClass?.getMethod("getValue")
        }.getOrNull() ?: runCatching {
            Class.forName("androidx.lifecycle.LiveData", false, loader).getMethod("getValue")
        }.getOrNull()
        GenericLog.i(
            "$FIELD: profile=${TargetRuntime.current.id} kernel=${kernelClass.name} " +
                "candidate=${candidateClass?.name ?: "missing"} liveData=${getCandidatesLiveData != null}",
        )

        fun textOf(item: Any?): String? = runCatching {
            val value = item ?: return@runCatching null
            when (value.javaClass) {
                localCandidateClass -> textField.get(value) as? String
                candidateClass -> candidateTextField?.get(value) as? String
                else -> null
            }
        }.getOrNull()

        fun reorder(list: MutableList<Any?>, label: String) {
            if (!isEnabled() || list.size < 2) return
            val code = runCatching {
                composingField.get(kernelInstance)?.toString()?.lowercase()
            }.getOrNull() ?: return
            // A code can have a single canonical entry (e.g. hpzd -> 分钟) while the host
            // candidate list also contains prefix candidates. The official order still has
            // to win, so accept single-entry orders too.
            val order = ranks[code] ?: return
            val size = list.size
            if (order.size == 1) {
                // Fast path for the common single-entry order: most codes have one
                // canonical word. Avoid the texts/used/sorted allocations; the top check
                // is O(1) and the otherwise rare move-to-front is one linear scan.
                val word = order[0]
                if (textOf(list[0]) == word) {
                    if (label.startsWith("postValue")) rememberVisible(code, word)
                    return
                }
                var match = -1
                for (i in 1 until size) {
                    if (textOf(list[i]) == word) {
                        match = i
                        break
                    }
                }
                if (match < 0) {
                    if (label.startsWith("postValue")) rememberVisible(code, textOf(list[0]))
                    return
                }
                val found = list.removeAt(match)
                list.add(0, found)
                if (label.startsWith("postValue")) rememberVisible(code, word)
                GenericLog.i("$FIELD: $label code=$code single-order move to front [${textOf(list[0])}] from=$match")
                return
            }
            // In-place stable selection: move each canonical word to the front in order.
            // No texts/used/sorted arrays and no HashMap allocation per candidate update.
            var out = 0
            var changed = false
            for (word in order) {
                var i = out
                while (i < size && textOf(list[i]) != word) i++
                if (i == size) continue
                if (i != out) {
                    val moved = list.removeAt(i)
                    list.add(out, moved)
                    changed = true
                }
                out++
            }
            if (label.startsWith("postValue")) {
                rememberVisible(code, textOf(list[0]))
            }
            if (changed) {
                GenericLog.i("$FIELD: $label code=$code reordered top=${(0 until minOf(4, size)).map { textOf(list[it]) }}")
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

        // Prefer the declared return type of Kernel.getCandidatesLiveData() over a hard-coded
        // obfuscated class name, so a renamed LiveData subclass in another host still hooks.
        val liveDataClass = getCandidatesLiveData?.returnType ?: runCatching {
            Class.forName("com.oplus.keyboard.kernel.CandidatesLivaData", false, loader)
        }.getOrNull()
        if (liveDataClass == null) {
            GenericLog.e("$FIELD: CandidatesLivaData not found profile=${TargetRuntime.current.id}")
        } else {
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
        }

        installSpaceCommitHook(
            loader = loader,
            kernelInstance = kernelInstance,
            candidateClass = candidateClass,
            candidateTextField = candidateTextField,
            getCandidatesLiveData = getCandidatesLiveData,
            liveDataGetValue = liveDataGetValue,
        )
        GenericLog.i("$FIELD: installed $installed methods enabled=${isEnabled()} codes=${ranks.size}")
    }

    /**
     * The host native engine keeps its own candidate order and index-based selection.
     * The SPACE default-commit path (`KernelInputProcessor.processCommitKeyOnly$2`)
     * stores `Engine.getCommit()` into `KernelInputProcessor.commitText` BEFORE our re-order
     * of the visible candidate list. Rewrite that commit text to the first visible
     * (re-ordered) candidate when it differs, so SPACE commits what the user actually sees.
     * RETURN (确定) is not re-ordered: the host's built-in behaviour is to commit the raw
     * composition, so the rewrite is gated on the processor's x11KeyCode being the SPACE
     * key code (the same comparison the host does in processCommitKeyOnly$2).
     *
     * `KernelInputProcessor.setCommitText(String)` is only called from the commit-key coroutine
     * (`processCommitKeyOnly$2`), so the rewrite is scoped to the default commit keys.
     * After a fifth-key top-screen the engine still carries the previous candidate in
     * `Kernel.getCommitText()` while the composition is only the leftover 5th letter;
     * on RETURN the raw `composingBeforeProcess` is therefore restored explicitly.
     *
     * A fifth key on a 4-letter code (五码顶屏) auto-commits through the normal key-processing
     * path (`processAndGetLocalCandidates`), which assigns `this.commitText` directly without
     * calling the setter. `getCommitText()` is therefore hooked as well: for any non-empty
     * commit whose pre-process composition is a short code, the returned text is replaced by
     * the first candidate that was actually shown for that code.
     *
     * Version adaptation: the processor class is discovered by known name with a fallback scan
     * of `KernelInput` nested classes, the pre-process composition is read through its public
     * getter (private field as fallback), and every accessor is optional. When a host version
     * lacks them, the hook logs availability and leaves the candidate re-order working.
     */
    @Suppress("UNCHECKED_CAST")
    private fun installSpaceCommitHook(
        loader: ClassLoader,
        kernelInstance: Any,
        candidateClass: Class<*>?,
        candidateTextField: java.lang.reflect.Field?,
        getCandidatesLiveData: java.lang.reflect.Method?,
        liveDataGetValue: java.lang.reflect.Method?,
    ) {
        val kernelClass = kernelInstance.javaClass
        val processorClass = runCatching {
            Class.forName("com.oplus.keyboard.kernel.KernelInput\$KernelInputProcessor", false, loader)
        }.getOrNull()
        val resolvedProcessor = processorClass ?: runCatching {
            Class.forName("com.oplus.keyboard.kernel.KernelInput", false, loader)
                .declaredClasses.firstOrNull { candidate ->
                    candidate.declaredMethods.any { it.name == "getCommitText" && it.parameterTypes.isEmpty() }
                }
        }.getOrNull()
        if (resolvedProcessor == null) {
            GenericLog.i("$FIELD: commit hooks unavailable (processor not found); candidate order only")
            return
        }
        val getComposingBefore = runCatching {
            resolvedProcessor.getMethod("getComposingBeforeProcess")
        }.getOrNull()
        val composingBeforeField = if (getComposingBefore == null) {
            runCatching {
                resolvedProcessor.getDeclaredField("composingBeforeProcess").apply { isAccessible = true }
            }.getOrNull()
        } else null

        fun composingBefore(target: Any?): String? = runCatching {
            if (target == null) return@runCatching null
            val value = if (getComposingBefore != null) {
                getComposingBefore.invoke(target)
            } else {
                composingBeforeField?.get(target)
            }
            value?.toString()
        }.getOrNull()

        // Host semantics differ by commit key: SPACE commits the first candidate, RETURN (确定)
        // commits the raw composition. The host itself compares the processor's x11KeyCode
        // with KernelInput.getSpaceKeyCode() in processCommitKeyOnly$2; mirror that predicate
        // so the re-order rewrite only applies to SPACE and RETURN keeps its original text.
        val getX11KeyCode = runCatching { resolvedProcessor.getMethod("getX11KeyCode") }.getOrNull()
        val x11KeyCodeField = if (getX11KeyCode == null) {
            runCatching { resolvedProcessor.getDeclaredField("x11KeyCode").apply { isAccessible = true } }.getOrNull()
        } else null
        fun x11KeyCode(target: Any?): Int? = runCatching {
            if (target == null) return@runCatching null
            val value = if (getX11KeyCode != null) getX11KeyCode.invoke(target) else x11KeyCodeField?.get(target)
            (value as? Number)?.toInt()
        }.getOrNull()
        val keyName2KeyCode = runCatching {
            kernelClass.getMethod("keyName2Keycode", String::class.java)
        }.getOrNull()
        fun keyCodeOf(name: String): Int? = runCatching {
            (keyName2KeyCode?.invoke(kernelInstance, name) as? Number)?.toInt()
        }.getOrNull()
        val spaceKeyCode = keyCodeOf("space")
        val returnKeyCode = keyCodeOf("Return")

        fun visibleFirst(): String? = runCatching {
            val getLive = getCandidatesLiveData ?: return@runCatching null
            val getValue = liveDataGetValue ?: return@runCatching null
            val liveData = getLive.invoke(kernelInstance) ?: return@runCatching null
            val list = getValue.invoke(liveData) as? List<*> ?: return@runCatching null
            val firstCandidate = list.firstOrNull() ?: return@runCatching null
            val textField = candidateTextField ?: return@runCatching null
            if (firstCandidate.javaClass == candidateClass) textField.get(firstCandidate) as? String else null
        }.getOrNull()

        val setCommitText = runCatching {
            resolvedProcessor.getDeclaredMethod("setCommitText", String::class.java)
        }.getOrNull()
        if (setCommitText != null) {
            YukiHookBridge.classicHook(setCommitText) {
                before {
                    val original = args.getOrNull(0) as? String ?: return@before
                    if (original.isEmpty()) return@before
                    val x11 = x11KeyCode(instance)
                    val composing = composingBefore(instance)
                    if (returnKeyCode != null && x11 == returnKeyCode) {
                        // RETURN (确定) must commit the raw composition. After a fifth-key
                        // top-screen the engine's commit text is still the previous candidate
                        // (e.g. 周杰伦) while the composition is the leftover letter (e.g. m).
                        if (!composing.isNullOrEmpty() && composing != original) {
                            GenericLog.i("$FIELD: returnRawRewrite commit [$original] -> [$composing]")
                            args[0] = composing
                        }
                        return@before
                    }
                    if (spaceKeyCode == null || x11 != spaceKeyCode) return@before
                    val key = composing?.lowercase() ?: return@before
                    val order = ranks[key] ?: return@before
                    val remembered = lastVisibleFirst[key]
                    if (remembered != null && original == remembered) return@before
                    // Only trust the live list when its first item belongs to this code's
                    // re-ordered candidates; otherwise fall back to the last list shown for it.
                    val live = visibleFirst()?.takeIf { it in order }
                    val target = live ?: remembered ?: order.firstOrNull()
                    if (!target.isNullOrEmpty() && target != original) {
                        GenericLog.i("$FIELD: spaceRewrite code=$key commit [$original] -> [$target]")
                        args[0] = target
                    }
                }
            }
        }

        val getCommitText = runCatching {
            resolvedProcessor.getDeclaredMethod("getCommitText")
        }.getOrNull()
        if (getCommitText != null) {
            YukiHookBridge.classicHook(getCommitText) {
                after {
                    val current = result as? String ?: return@after
                    if (current.isEmpty() || !isEnabled()) return@after
                    if (returnKeyCode != null && x11KeyCode(instance) == returnKeyCode) return@after
                    val key = composingBefore(instance)?.lowercase() ?: return@after
                    val order = ranks[key] ?: return@after
                    val remembered = lastVisibleFirst[key]
                    if (remembered != null && remembered == current) return@after
                    val live = visibleFirst()
                    // On a fifth-key top-screen the live list may already belong to the new
                    // composition (the 5th key's own candidates). Only accept it if its first
                    // item is one of this code's re-ordered candidates.
                    val liveValid = live?.takeIf { it in order }
                    val target = liveValid ?: remembered ?: order.firstOrNull()
                    if (!target.isNullOrEmpty() && target != current) {
                        GenericLog.d(
                            "$FIELD: commitTextHook code=$key current=[$current] live=[$live] " +
                                "remembered=[$remembered] target=[$target]",
                        )
                        GenericLog.i("$FIELD: autoCommitRewrite code=$key commit [$current] -> [$target]")
                        result = target
                    }
                }
            }
        }
        GenericLog.i(
            "$FIELD: commit hooks setCommitText=${setCommitText != null} getCommitText=${getCommitText != null} " +
                "composingBefore=${getComposingBefore != null || composingBeforeField != null} " +
                "keyCodes space=$spaceKeyCode return=$returnKeyCode x11=${getX11KeyCode != null || x11KeyCodeField != null}",
        )
    }

    fun reload() {
        enabledCache = null
        loadRanks()
    }

    private fun loadRanks() {
        val activeSlot = runCatching {
            ACTIVE_SLOT
                .find(File("${TargetRuntime.current.schemesDir}/registry.json").readText())
                ?.groupValues?.get(1)?.toInt() ?: 1
        }.getOrDefault(1)
        val table = File("${TargetRuntime.current.schemesDir}/slot$activeSlot/tables/primary.txt")
        val built = HashMap<String, ArrayList<String>>()
        runCatching {
            table.useLines { lines ->
                for (line in lines) {
                    val tab = line.indexOf('\t')
                    if (tab <= 0 || line.indexOf('\t', tab + 1) >= 0) continue
                    val word = line.substring(0, tab).trim()
                    val code = line.substring(tab + 1).trim().lowercase()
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

    fun dispose() {
        ranks = emptyMap()
        lastVisibleFirst.clear()
        enabledCache = null
    }
}
