#include <jni.h>
#include <dlfcn.h>
#include <fcntl.h>
#include <android/log.h>
#include <sys/mman.h>
#include <unistd.h>

#include <cstdint>
#include <cstddef>
#include <cerrno>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <string>
#include <vector>
#include <atomic>
#include <mutex>
#include <unordered_map>
#include <sys/system_properties.h>

#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, "GenericImeNative", __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, "GenericImeNative", __VA_ARGS__)

/** Debug-only heavy diagnostics; default off. Enabled via system property = "1". */
static bool native_debug_enabled() {
    static const bool enabled = []() {
        char value[16] = {0};
        const int n = __system_property_get("persist.genericime.native.debug", value);
        return n > 0 && strcmp(value, "1") == 0;
    }();
    return enabled;
}

using ResWubiBuilderCtor = void *(*)(void *, void *, void *);
using ResWubiBuilderBuild = int32_t (*)(void *, const char *, const char *, const char *);

struct SharedPtr {
    void *ptr;
    void *ctl;

    SharedPtr() : ptr(nullptr), ctl(nullptr) {}
    SharedPtr(const SharedPtr &o) : ptr(o.ptr), ctl(o.ctl) {}
    ~SharedPtr() {}
};

using AcquireFst = SharedPtr (*)(void *, int);
using ResWubiOpen = int32_t (*)(void *, const uint8_t *, size_t, bool);
using ResWubiGetCode = uint32_t (*)(void *, const void *, int32_t);
using GetBestIncodes = uint32_t (*)(void *, void *, const void *);

struct BufferRefU8 {
    const uint8_t *ptr;
    size_t len;
};

struct BufferRefU16 {
    const uint16_t *ptr;
    size_t len;
};

struct BufferFixU16_64 {
    alignas(8) uint16_t data[64];
    uint8_t pad[8];
    uint64_t len;
};

struct AbiConfig {
    uintptr_t getEngine = 0;
    uintptr_t engineSdk = 0;
    uintptr_t getSession = 0;
    uintptr_t sessionResourceModule = 0;
    uintptr_t acquireFst = 0;
    uintptr_t builderCtor = 0;
    uintptr_t getBestIncodes = 0;
    uintptr_t resWubiOpen = 0;
    uintptr_t resWubiGetCode = 0;
    uintptr_t builderBuild = 0;
    uintptr_t builderOutPtr = 0;
    uintptr_t builderOutLen = 0;
    uintptr_t builderOutCap = 0;
    size_t builderAllocSize = 0;
    std::vector<int> fstIds;
    uintptr_t zOffsets[2] = {0, 0};
    uint8_t zEnabled[8] = {0};
    uint8_t zDisabled[8] = {0};
    std::string engineLibrary;
    std::string okimLibrary;
    bool configured = false;
};

static AbiConfig gAbi;

static_assert(offsetof(BufferFixU16_64, data) == 0x00, "BufferFix data offset");
static_assert(offsetof(BufferFixU16_64, len) == 0x88, "BufferFix len offset");
static_assert(sizeof(BufferFixU16_64) == 0x90, "BufferFix size");

static uintptr_t loaded_base_uncached(const char *name) {
    FILE *f = fopen("/proc/self/maps", "r");
    if (!f) return 0;
    char line[1024];
    while (fgets(line, sizeof(line), f)) {
        if (!strstr(line, name)) continue;
        uintptr_t start = 0;
        if (sscanf(line, "%lx-", &start) != 1) continue;
        fclose(f);
        LOGI("found loaded %s base=%p", name, (void *)start);
        return start;
    }
    fclose(f);
    return 0;
}

/** /proc/self/maps is read at most once per library name until the ABI is reconfigured. */
static std::mutex gBaseCacheMutex;
static std::unordered_map<std::string, uintptr_t> gBaseCache;

static uintptr_t loaded_base(const char *name) {
    {
        std::lock_guard<std::mutex> lock(gBaseCacheMutex);
        auto it = gBaseCache.find(name);
        if (it != gBaseCache.end()) return it->second;
    }
    const uintptr_t base = loaded_base_uncached(name);
    std::lock_guard<std::mutex> lock(gBaseCacheMutex);
    // Only cache a resolved base; a transient 0 (library not mapped yet) is retried.
    if (base != 0) gBaseCache[name] = base;
    return base;
}

static void invalidate_base_cache() {
    std::lock_guard<std::mutex> lock(gBaseCacheMutex);
    gBaseCache.clear();
}

static void *okim_sym(uintptr_t base, uintptr_t offset) {
    return reinterpret_cast<void *>(base + offset);
}
static void *existing_resource_module() {
    if (!gAbi.configured) {
        LOGE("native ABI not configured");
        return nullptr;
    }
    uintptr_t engineBase = loaded_base(gAbi.engineLibrary.c_str());
    if (!engineBase) return nullptr;

    using GetEngine = void *(*)();
    auto getEngine = reinterpret_cast<GetEngine>(okim_sym(engineBase, gAbi.getEngine));
    void *engine = getEngine();
    if (!engine) return nullptr;
    LOGI("engine=%p", engine);

    void *sdk = *reinterpret_cast<void **>(reinterpret_cast<char *>(engine) + gAbi.engineSdk);
    if (!sdk) return nullptr;
    LOGI("sdk=%p", sdk);

    uintptr_t okimBase = loaded_base(gAbi.okimLibrary.c_str());
    using GetSession = void *(*)(void *, int);
    auto getSession = reinterpret_cast<GetSession>(okim_sym(okimBase, gAbi.getSession));
    for (int id = 0; id < 8; ++id) {
        void *session = getSession(sdk, id);
        if (!session) continue;
        LOGI("session id=%d ptr=%p", id, session);
        void *module = *reinterpret_cast<void **>(reinterpret_cast<char *>(session) + gAbi.sessionResourceModule);
        LOGI("resource module=%p", module);
        return module;
    }
    LOGE("no OKIM session found");
    return nullptr;
}

static void *sym(void *h, const char *name) {
    void *p = dlsym(h, name);
    if (!p) LOGE("dlsym %s: %s", name, dlerror());
    return p;
}

extern "C" JNIEXPORT jboolean JNICALL
Java_com_lookie_genericime_core_NativeBridge_configureAbi(
        JNIEnv *env,
        jclass,
        jintArray jOffsets,
        jintArray jFstIds,
        jintArray jZOffsets,
        jbyteArray jZEnabled,
        jbyteArray jZDisabled,
        jstring jEngineLibrary,
        jstring jOkimLibrary) {
    if (!jOffsets || !jFstIds || !jZOffsets || !jZEnabled || !jZDisabled ||
        !jEngineLibrary || !jOkimLibrary) {
        LOGE("configure ABI: null argument");
        return JNI_FALSE;
    }
    const jsize offsetsLen = env->GetArrayLength(jOffsets);
    const jsize fstLen = env->GetArrayLength(jFstIds);
    const jsize zOffsetsLen = env->GetArrayLength(jZOffsets);
    const jsize zEnabledLen = env->GetArrayLength(jZEnabled);
    const jsize zDisabledLen = env->GetArrayLength(jZDisabled);
    if (offsetsLen != 14 || fstLen < 2 || zOffsetsLen != 2 ||
        zEnabledLen != 8 || zDisabledLen != 8) {
        LOGE("configure ABI: bad array lengths offsets=%d fst=%d zOffsets=%d zEnabled=%d zDisabled=%d",
             (int)offsetsLen, (int)fstLen, (int)zOffsetsLen, (int)zEnabledLen, (int)zDisabledLen);
        return JNI_FALSE;
    }

    jint *offsets = env->GetIntArrayElements(jOffsets, nullptr);
    jint *fstIds = env->GetIntArrayElements(jFstIds, nullptr);
    jint *zOffsets = env->GetIntArrayElements(jZOffsets, nullptr);
    jbyte *zEnabled = env->GetByteArrayElements(jZEnabled, nullptr);
    jbyte *zDisabled = env->GetByteArrayElements(jZDisabled, nullptr);
    const char *engineLibrary = env->GetStringUTFChars(jEngineLibrary, nullptr);
    const char *okimLibrary = env->GetStringUTFChars(jOkimLibrary, nullptr);
    if (!offsets || !fstIds || !zOffsets || !zEnabled || !zDisabled ||
        !engineLibrary || !okimLibrary) {
        LOGE("configure ABI: JNI element access failed");
        if (offsets) env->ReleaseIntArrayElements(jOffsets, offsets, JNI_ABORT);
        if (fstIds) env->ReleaseIntArrayElements(jFstIds, fstIds, JNI_ABORT);
        if (zOffsets) env->ReleaseIntArrayElements(jZOffsets, zOffsets, JNI_ABORT);
        if (zEnabled) env->ReleaseByteArrayElements(jZEnabled, zEnabled, JNI_ABORT);
        if (zDisabled) env->ReleaseByteArrayElements(jZDisabled, zDisabled, JNI_ABORT);
        if (engineLibrary) env->ReleaseStringUTFChars(jEngineLibrary, engineLibrary);
        if (okimLibrary) env->ReleaseStringUTFChars(jOkimLibrary, okimLibrary);
        return JNI_FALSE;
    }

    AbiConfig next;
    next.getEngine = static_cast<uintptr_t>(offsets[0]);
    next.engineSdk = static_cast<uintptr_t>(offsets[1]);
    next.getSession = static_cast<uintptr_t>(offsets[2]);
    next.sessionResourceModule = static_cast<uintptr_t>(offsets[3]);
    next.acquireFst = static_cast<uintptr_t>(offsets[4]);
    next.builderCtor = static_cast<uintptr_t>(offsets[5]);
    next.getBestIncodes = static_cast<uintptr_t>(offsets[6]);
    next.resWubiOpen = static_cast<uintptr_t>(offsets[7]);
    next.resWubiGetCode = static_cast<uintptr_t>(offsets[8]);
    next.builderBuild = static_cast<uintptr_t>(offsets[9]);
    next.builderOutPtr = static_cast<uintptr_t>(offsets[10]);
    next.builderOutLen = static_cast<uintptr_t>(offsets[11]);
    next.builderOutCap = static_cast<uintptr_t>(offsets[12]);
    next.builderAllocSize = static_cast<size_t>(offsets[13]);
    next.fstIds.assign(fstIds, fstIds + fstLen);
    next.zOffsets[0] = static_cast<uintptr_t>(zOffsets[0]);
    next.zOffsets[1] = static_cast<uintptr_t>(zOffsets[1]);
    memcpy(next.zEnabled, zEnabled, 8);
    memcpy(next.zDisabled, zDisabled, 8);
    next.engineLibrary = engineLibrary;
    next.okimLibrary = okimLibrary;
    next.configured = true;
    gAbi = next;
    // A new ABI may point at different libraries/offsets; drop cached map bases.
    invalidate_base_cache();

    env->ReleaseIntArrayElements(jOffsets, offsets, JNI_ABORT);
    env->ReleaseIntArrayElements(jFstIds, fstIds, JNI_ABORT);
    env->ReleaseIntArrayElements(jZOffsets, zOffsets, JNI_ABORT);
    env->ReleaseByteArrayElements(jZEnabled, zEnabled, JNI_ABORT);
    env->ReleaseByteArrayElements(jZDisabled, zDisabled, JNI_ABORT);
    env->ReleaseStringUTFChars(jEngineLibrary, engineLibrary);
    env->ReleaseStringUTFChars(jOkimLibrary, okimLibrary);
    LOGI("configured ABI engine=%s okim=%s fstCount=%d zOffsets=[0x%lx,0x%lx] " \
         "zEnabled=%02x%02x%02x%02x,%02x%02x%02x%02x " \
         "zDisabled=%02x%02x%02x%02x,%02x%02x%02x%02x",
         gAbi.engineLibrary.c_str(), gAbi.okimLibrary.c_str(), (int)gAbi.fstIds.size(),
         (unsigned long)gAbi.zOffsets[0], (unsigned long)gAbi.zOffsets[1],
         gAbi.zEnabled[0], gAbi.zEnabled[1], gAbi.zEnabled[2], gAbi.zEnabled[3],
         gAbi.zEnabled[4], gAbi.zEnabled[5], gAbi.zEnabled[6], gAbi.zEnabled[7],
         gAbi.zDisabled[0], gAbi.zDisabled[1], gAbi.zDisabled[2], gAbi.zDisabled[3],
         gAbi.zDisabled[4], gAbi.zDisabled[5], gAbi.zDisabled[6], gAbi.zDisabled[7]);
    return JNI_TRUE;
}

static std::string decode_packed_code(uint32_t packed) {
    std::string out;
    for (int shift : {0, 8, 16, 24}) {
        uint32_t v = (packed >> shift) & 0x7f;
        if (v == 0) break;
        if (v >= 0x20 && v < 0x7f) out.push_back(static_cast<char>(v));
        else out.push_back('?');
    }
    return out;
}

static void scan_fst_pairs(void *module, uintptr_t base) {
    // Pure diagnostics: O(n^2) builder probes that never affect the caller's result.
    // Run at most once per process; the flag is never reset on ABI reconfigure.
    static std::atomic<bool> scanned{false};
    if (scanned.exchange(true)) return;
    auto acquire = reinterpret_cast<AcquireFst>(okim_sym(base, gAbi.acquireFst));
    auto ctor = reinterpret_cast<ResWubiBuilderCtor>(okim_sym(base, gAbi.builderCtor));
    auto getBest = reinterpret_cast<GetBestIncodes>(okim_sym(base, gAbi.getBestIncodes));
    const char *word = "的";
    BufferRefU8 ref{reinterpret_cast<const uint8_t *>(word), strlen(word)};
    const size_t count = gAbi.fstIds.size();
    for (size_t i = 0; i < count; ++i) {
        for (size_t j = i + 1; j < count; ++j) {
            SharedPtr a = acquire(module, gAbi.fstIds[i]);
            SharedPtr b = acquire(module, gAbi.fstIds[j]);
            if (!a.ptr || !b.ptr) continue;
            void *builder = calloc(1, gAbi.builderAllocSize);
            ctor(builder, a.ptr, b.ptr);
            BufferFixU16_64 incodes;
            memset(&incodes, 0, sizeof(incodes));
            uint32_t score = getBest(builder, incodes.data, &ref);
            LOGI("fst pair %d,%d score=%u incodeLen=%llu", gAbi.fstIds[i], gAbi.fstIds[j], score,
                 (unsigned long long)incodes.len);
            free(builder);
        }
    }
}

static void verify_wubi_dictionary(uintptr_t base, const std::string &path, void *builder) {
    FILE *f = fopen(path.c_str(), "rb");
    if (!f) {
        LOGE("verify open failed: %s", path.c_str());
        return;
    }
    fseek(f, 0, SEEK_END);
    long size = ftell(f);
    fseek(f, 0, SEEK_SET);
    if (size <= 0) {
        fclose(f);
        return;
    }
    std::vector<unsigned char> data(static_cast<size_t>(size));
    size_t got = fread(data.data(), 1, data.size(), f);
    fclose(f);
    if (got != data.size()) return;

    auto open = reinterpret_cast<ResWubiOpen>(okim_sym(base, gAbi.resWubiOpen));
    auto getCode = reinterpret_cast<ResWubiGetCode>(okim_sym(base, gAbi.resWubiGetCode));
    auto getBest = reinterpret_cast<GetBestIncodes>(okim_sym(base, gAbi.getBestIncodes));
    void *res = calloc(1, gAbi.builderAllocSize);
    int32_t rc = open(res, data.data(), data.size(), false);
    LOGI("verify open rc=%d size=%zu", rc, data.size());
    if (rc != 0) {
        free(res);
        return;
    }

    const char *words[] = {"的", "一", "我", "是", "不"};
    for (const char *word : words) {
        BufferRefU8 wordRef{reinterpret_cast<const uint8_t *>(word), strlen(word)};
        BufferFixU16_64 incodes;
        memset(&incodes, 0, sizeof(incodes));
        uint32_t score = getBest(builder, &incodes, &wordRef);
        if (score == 0xffffu || incodes.len == 0 || incodes.len > 64) {
            LOGE("verify word=%s bad incodes score=%u incodeLen=%llu",
                 word, score, (unsigned long long)incodes.len);
            continue;
        }
        BufferRefU16 incodeRef{incodes.data, static_cast<size_t>(incodes.len)};
        uint32_t packed = getCode(res, &incodeRef, 2);
        LOGI("verify word=%s score=%u incodeLen=%llu code=%s packed=%08x",
             word, score, (unsigned long long)incodes.len,
             decode_packed_code(packed).c_str(), packed);
    }
    free(res);
}

extern "C" JNIEXPORT jboolean JNICALL
Java_com_lookie_genericime_core_NativeBridge_setZWildcardEnabled(
        JNIEnv *,
        jclass,
        jboolean enabled) {
    if (!gAbi.configured) {
        LOGE("Z wildcard: native ABI not configured");
        return JNI_FALSE;
    }

    const uintptr_t base = loaded_base(gAbi.okimLibrary.c_str());
    if (!base) {
        LOGE("Z wildcard: %s not mapped", gAbi.okimLibrary.c_str());
        return JNI_FALSE;
    }

    uint8_t *addr[2];
    const uint8_t *target = enabled ? gAbi.zEnabled : gAbi.zDisabled;
    const uint8_t *opposite = enabled ? gAbi.zDisabled : gAbi.zEnabled;
    bool changed = false;
    for (int i = 0; i < 2; ++i) {
        addr[i] = reinterpret_cast<uint8_t *>(base + gAbi.zOffsets[i]);
        const uint8_t *expected = target + i * 4;
        const uint8_t *alternative = opposite + i * 4;
        if (memcmp(addr[i], expected, 4) == 0) continue;
        if (memcmp(addr[i], alternative, 4) != 0) {
            LOGE("Z wildcard: unexpected bytes at +0x%lx: %02x %02x %02x %02x",
                 (unsigned long)gAbi.zOffsets[i], addr[i][0], addr[i][1], addr[i][2], addr[i][3]);
            return JNI_FALSE;
        }
        changed = true;
    }
    if (!changed) {
        LOGI("Z wildcard already enabled=%d base=%p", (int)enabled, (void *)base);
        return JNI_TRUE;
    }
    LOGI("Z wildcard patch enabled=%d base=%p offsets=[0x%lx,0x%lx]",
         (int)enabled, (void *)base,
         (unsigned long)gAbi.zOffsets[0], (unsigned long)gAbi.zOffsets[1]);

    static const auto write_code = [](uint8_t *where, const uint8_t data[4]) -> bool {
        int fd = open("/proc/self/mem", O_RDWR | O_CLOEXEC);
        if (fd >= 0) {
            const off_t off = static_cast<off_t>(reinterpret_cast<uintptr_t>(where));
            const bool ok = lseek(fd, off, SEEK_SET) == off && write(fd, data, 4) == 4;
            const int err = errno;
            close(fd);
            if (ok) {
                __builtin___clear_cache(reinterpret_cast<char *>(where),
                                        reinterpret_cast<char *>(where + 4));
                LOGI("Z wildcard: wrote via /proc/self/mem at %p", where);
                return true;
            }
            LOGI("Z wildcard: /proc/self/mem write failed errno=%d", err);
        }
        const long page_size = sysconf(_SC_PAGESIZE);
        if (page_size <= 0) return false;
        const uintptr_t page = reinterpret_cast<uintptr_t>(where) &
                               ~static_cast<uintptr_t>(page_size - 1);
        if (mprotect(reinterpret_cast<void *>(page), static_cast<size_t>(page_size),
                     PROT_READ | PROT_WRITE | PROT_EXEC) != 0) {
            LOGE("Z wildcard: mprotect RWX failed errno=%d", errno);
            return false;
        }
        memcpy(where, data, 4);
        __builtin___clear_cache(reinterpret_cast<char *>(where),
                                reinterpret_cast<char *>(where + 4));
        if (mprotect(reinterpret_cast<void *>(page), static_cast<size_t>(page_size),
                     PROT_READ | PROT_EXEC) != 0) {
            LOGE("Z wildcard: mprotect RX restore failed errno=%d", errno);
        }
        LOGI("Z wildcard: wrote via mprotect at %p", where);
        return true;
    };

    uint8_t backup[2][4];
    for (int i = 0; i < 2; ++i) memcpy(backup[i], addr[i], 4);
    for (int i = 0; i < 2; ++i) {
        const uint8_t *expected = target + i * 4;
        if (memcmp(addr[i], expected, 4) == 0) continue;
        if (!write_code(addr[i], expected)) {
            for (int j = 0; j < i; ++j) write_code(addr[j], backup[j]);
            LOGE("Z wildcard: patch failed at index=%d enabled=%d", i, (int)enabled);
            return JNI_FALSE;
        }
    }
    LOGI("Z wildcard enabled=%d base=%p bytes=%02x%02x%02x%02x,%02x%02x%02x%02x",
         (int)enabled, (void *)base,
         addr[0][0], addr[0][1], addr[0][2], addr[0][3],
         addr[1][0], addr[1][1], addr[1][2], addr[1][3]);
    return JNI_TRUE;
}

static std::string jstring_to_std(JNIEnv *env, jstring s) {
    const char *c = env->GetStringUTFChars(s, nullptr);
    std::string v = c ? c : "";
    if (c) env->ReleaseStringUTFChars(s, c);
    return v;
}

/** Shared OKIM builder pipeline; all ABI offsets come from the configured gAbi. */
static jint build_tables_common(JNIEnv *env,
                                const std::vector<std::string> &inputs,
                                const std::string &out,
                                jint fst1,
                                jint fst2) {
    (void)env;
    const std::string &in0 = inputs[0];
    const std::string &in1 = inputs[1];
    const std::string &in2 = inputs[2];

    if (!gAbi.configured) {
        LOGE("build: native ABI not configured");
        return 3;
    }
    uintptr_t base = loaded_base(gAbi.okimLibrary.c_str());
    if (!base) return 3;

    auto acquire = reinterpret_cast<AcquireFst>(okim_sym(base, gAbi.acquireFst));
    auto builderCtor = reinterpret_cast<ResWubiBuilderCtor>(okim_sym(base, gAbi.builderCtor));
    auto builderBuild = reinterpret_cast<ResWubiBuilderBuild>(okim_sym(base, gAbi.builderBuild));
    if (!acquire || !builderCtor || !builderBuild) return 4;

    void *module = existing_resource_module();
    if (!module) {
        LOGE("existing resource module not found");
        return 5;
    }
    scan_fst_pairs(module, base);
    SharedPtr fst1v = acquire(module, fst1);
    SharedPtr fst2v = acquire(module, fst2);
    if (!fst1v.ptr || !fst2v.ptr) {
        LOGE("acquire fst failed: %d=%p %d=%p", fst1, fst1v.ptr, fst2, fst2v.ptr);
        return 6;
    }

    void *builder = calloc(1, gAbi.builderAllocSize);
    builderCtor(builder, fst1v.ptr, fst2v.ptr);
    int32_t rc = builderBuild(builder, in0.c_str(), in1.c_str(), in2.c_str());
    bool ok = (rc == 0);
    if (!ok) {
        // No pre-flight fopen: the OKIM builder is the single source of truth.
        // A nonzero rc here means it could not consume the inputs (e.g. missing file).
        LOGE("builder rejected inputs rc=%d (missing/unreadable input file): %s,%s,%s",
             rc, in0.c_str(), in1.c_str(), in2.c_str());
        free(builder);
        return 7;
    }
    void *outPtr = *reinterpret_cast<void **>(reinterpret_cast<char *>(builder) + gAbi.builderOutPtr);
    size_t outLen = *reinterpret_cast<size_t *>(reinterpret_cast<char *>(builder) + gAbi.builderOutLen);
    size_t outCap = *reinterpret_cast<size_t *>(reinterpret_cast<char *>(builder) + gAbi.builderOutCap);
    LOGI("build rc=%d ok=%d inputs=%s,%s,%s ptr=%p len=%zu cap=%zu", rc, ok,
         in0.c_str(), in1.c_str(), in2.c_str(), outPtr, outLen, outCap);

    if (ok && out.size() > 0 && outPtr && outLen > 0) {
        FILE *f = fopen(out.c_str(), "wb");
        if (f) {
            size_t written = fwrite(outPtr, 1, outLen, f);
            fclose(f);
            LOGI("wrote %zu bytes to %s", written, out.c_str());
            // verify_wubi_dictionary reads back the whole (~9.7MB) product and runs
            // ResWubiOpen parsing; keep it strictly opt-in, never on the build path.
            if (native_debug_enabled()) verify_wubi_dictionary(base, out.c_str(), builder);
        } else {
            LOGE("open output failed: %s", out.c_str());
            ok = false;
        }
    } else {
        LOGE("no builder output");
        ok = false;
    }

    free(builder);
    return ok ? 0 : 7;
}

extern "C" JNIEXPORT jint JNICALL
Java_com_lookie_genericime_core_NativeBridge_buildTables(
        JNIEnv *env,
        jclass,
        jobjectArray inputs,
        jstring jout,
        jstring jadapter,
        jintArray jresources) {
    static const char *const ADAPTER = "okim.res-wubi-builder/3-stream";
    const std::string adapter = jstring_to_std(env, jadapter);
    if (adapter != ADAPTER) {
        LOGE("buildTables: unsupported adapter=%s", adapter.c_str());
        return 8;
    }
    const jsize inputCount = env->GetArrayLength(inputs);
    const jsize resourceCount = env->GetArrayLength(jresources);
    if (inputCount != 3 || resourceCount != 2) {
        LOGE("buildTables: bad shape inputs=%d resources=%d", (int)inputCount, (int)resourceCount);
        return 8;
    }
    std::vector<std::string> paths;
    paths.reserve((size_t)inputCount);
    for (jsize i = 0; i < inputCount; ++i) {
        jstring item = static_cast<jstring>(env->GetObjectArrayElement(inputs, i));
        paths.push_back(item ? jstring_to_std(env, item) : std::string());
        if (item) env->DeleteLocalRef(item);
    }
    jint *resources = env->GetIntArrayElements(jresources, nullptr);
    if (!resources) {
        LOGE("buildTables: cannot read resources");
        return 8;
    }
    const jint fst1 = resources[0];
    const jint fst2 = resources[1];
    env->ReleaseIntArrayElements(jresources, resources, JNI_ABORT);
    return build_tables_common(env, paths, jstring_to_std(env, jout), fst1, fst2);
}

extern "C" JNIEXPORT jint JNICALL
Java_com_lookie_genericime_core_NativeBridge_build(
        JNIEnv *env,
        jclass,
        jstring jinput0,
        jstring jinput1,
        jstring jinput2,
        jstring jout,
        jint fst1,
        jint fst2) {
    // Legacy entry point delegates to the generic builder path.
    jclass stringClass = env->FindClass("java/lang/String");
    if (!stringClass) return 8;
    jobjectArray inputs = env->NewObjectArray(3, stringClass, nullptr);
    jintArray resources = env->NewIntArray(2);
    jstring adapter = env->NewStringUTF("okim.res-wubi-builder/3-stream");
    if (!inputs || !resources || !adapter) return 8;
    const jint pair[2] = {fst1, fst2};
    env->SetObjectArrayElement(inputs, 0, jinput0);
    env->SetObjectArrayElement(inputs, 1, jinput1);
    env->SetObjectArrayElement(inputs, 2, jinput2);
    env->SetIntArrayRegion(resources, 0, 2, pair);
    const jint rc = Java_com_lookie_genericime_core_NativeBridge_buildTables(
        env, nullptr, inputs, jout, adapter, resources);
    env->DeleteLocalRef(inputs);
    env->DeleteLocalRef(resources);
    env->DeleteLocalRef(adapter);
    env->DeleteLocalRef(stringClass);
    return rc;
}

extern "C" JNIEXPORT jint JNICALL
Java_com_lookie_genericime_core_NativeBridge_verifyAbi(
        JNIEnv *,
        jclass) {
    // 0: unconfigured, 1: okim library not mapped yet, 2: ok, 3: mismatch
    if (!gAbi.configured) {
        LOGE("verify ABI: native ABI not configured");
        return 0;
    }
    const uintptr_t base = loaded_base(gAbi.okimLibrary.c_str());
    if (!base) {
        LOGI("verify ABI: %s not mapped yet", gAbi.okimLibrary.c_str());
        return 1;
    }
    for (int i = 0; i < 2; ++i) {
        const uint8_t *addr = reinterpret_cast<const uint8_t *>(base + gAbi.zOffsets[i]);
        const uint8_t *on = gAbi.zEnabled + i * 4;
        const uint8_t *off = gAbi.zDisabled + i * 4;
        if (memcmp(addr, on, 4) != 0 && memcmp(addr, off, 4) != 0) {
            LOGE("verify ABI: unexpected Z wildcard bytes at +0x%lx: %02x %02x %02x %02x",
                 (unsigned long)gAbi.zOffsets[i], addr[0], addr[1], addr[2], addr[3]);
            return 3;
        }
    }
    LOGI("verify ABI: ok base=%p okim=%s", (void *)base, gAbi.okimLibrary.c_str());
    return 2;
}
