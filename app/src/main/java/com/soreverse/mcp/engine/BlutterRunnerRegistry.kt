package com.soreverse.mcp.engine

import android.content.Context
import com.soreverse.mcp.core.ShellAssets
import com.soreverse.mcp.core.optNonBlankText
import java.io.File
import org.json.JSONArray
import org.json.JSONObject

internal data class BlutterRunnerRequirement(
    val engineRevision: String?,
    val dartVersion: String?,
    val abi: String,
    val compressedPointers: Boolean,
    val analysis: Boolean,
    val snapshotHash: String? = null
)

internal data class BlutterRunnerDescriptor(
    val runnerId: String,
    val dartVersion: String?,
    val engineRevision: String?,
    val abi: String,
    val compressedPointers: Boolean,
    val analysis: Boolean,
    val sha256: String,
    val source: String,
    val libraryName: String,
    val upstreamCommit: String = "",
    val dartRevision: String? = null,
    val snapshotAliases: List<String> = emptyList(),
    val engineRevisions: List<String> = emptyList(),
    val flutterVersions: List<String> = emptyList(),
    val snapshotHashes: Set<String> = emptySet()
) {
    fun toJson(): JSONObject = JSONObject()
        .put("runnerId", runnerId)
        .put("dartVersion", dartVersion ?: JSONObject.NULL)
        .put("engineRevision", engineRevision ?: JSONObject.NULL)
        .put("abi", abi)
        .put("compressedPointers", compressedPointers)
        .put("analysis", analysis)
        .put("sha256", sha256)
        .put("source", source)
        .put("libraryName", libraryName)
        .put("upstreamCommit", upstreamCommit)
        .put("dartRevision", dartRevision ?: JSONObject.NULL)
        .put("snapshotAliases", JSONArray(snapshotAliases))
        .put("engineRevisions", JSONArray(engineRevisions))
        .put("flutterVersions", JSONArray(flutterVersions))
        .put("snapshotHashes", JSONArray(snapshotHashes.toList().sorted()))
}

internal object BlutterRunnerMatcher {
    /**
     * Ranks candidates by how strong the compatibility evidence is:
     *
     *  4. snapshot hash — the key the Dart snapshot format is actually bound to.
     *     One snapshot hash is shared by several engine revisions (Flutter
     *     3.44.1–3.44.7 all hash to `ace65428…`), so this is the only key that
     *     survives an engine revision the manifest does not enumerate.
     *  3. engine revision, either the primary one or any entry of
     *     `engineRevisions` (the manifest lists five for the 3.44.x runner).
     *  1. Dart version, the loosest usable signal.
     *
     * A requirement that matches nothing returns null: the caller reports the
     * unsupported version rather than guessing a runner whose VM cannot
     * deserialize the snapshot.
     */
    fun select(requirement: BlutterRunnerRequirement, runners: List<BlutterRunnerDescriptor>): BlutterRunnerDescriptor? = runners
        .asSequence()
        .filter {
            it.abi == requirement.abi &&
                it.compressedPointers == requirement.compressedPointers &&
                (!requirement.analysis || it.analysis)
        }
        .mapNotNull { runner ->
            val score = score(requirement, runner)
            if (score == 0) null else score to runner
        }
        .sortedWith(
            compareByDescending<Pair<Int, BlutterRunnerDescriptor>> {
                it.first
            }.thenBy { it.second.runnerId }
        )
        .map { it.second }
        .firstOrNull()

    private fun score(requirement: BlutterRunnerRequirement, runner: BlutterRunnerDescriptor): Int = when {
        requirement.snapshotHash != null && requirement.snapshotHash in runner.snapshotHashes -> 4

        requirement.engineRevision != null &&
            (requirement.engineRevision == runner.engineRevision || requirement.engineRevision in runner.engineRevisions) -> 3

        requirement.dartVersion != null && runner.dartVersion == requirement.dartVersion -> 1

        else -> 0
    }
}

/**
 * Pure projection of `assets/blutter/runners.json` into descriptors.
 *
 * Split out of [BlutterRunnerRegistry] so the compatibility-key derivation can be
 * tested against a synthetic manifest without an Android `Context`.
 */
/**
 * runner 的"库定位串"：
 *
 *  - 内置 runner：库名 `blutter_<compatibilityKey>` —— 由 linker 在 namespace
 *    里搜索，命中 APK 的 native lib 目录；
 *  - 本地 runner：**绝对路径**（应用私有目录里按需下载的那个 .so）——
 *    见 [BlutterEngineStore]，native 侧见到 `/` 开头就走绝对路径 dlopen。
 *
 * 两处都要放行，否则本地 runner 会在解析 manifest 时被静默丢弃。
 */
internal fun validRunnerLibrary(value: String): Boolean = value.matches(Regex("^blutter_[A-Za-z0-9_]+$")) ||
    (value.startsWith("/") && value.endsWith(".so") && !value.contains(".."))

internal object BlutterRunnerManifest {
    /** Numeric-aware ordering so 3.44.10 sorts after 3.44.7. */
    val VERSION_ORDER: Comparator<String> = Comparator { left, right ->
        val leftParts = left.split('.', '-', '+')
        val rightParts = right.split('.', '-', '+')
        val size = maxOf(leftParts.size, rightParts.size)
        for (index in 0 until size) {
            val a = leftParts.getOrNull(index)?.toIntOrNull()
            val b = rightParts.getOrNull(index)?.toIntOrNull()
            if (a != null && b != null) {
                if (a != b) return@Comparator a.compareTo(b)
            } else {
                val result = leftParts.getOrNull(index).orEmpty().compareTo(rightParts.getOrNull(index).orEmpty())
                if (result != 0) return@Comparator result
            }
        }
        0
    }

    fun runners(manifest: JSONObject, source: String): List<BlutterRunnerDescriptor> {
        val array = manifest.optJSONArray("runners") ?: return emptyList()
        val coverageHashes = coverageSnapshotHashes(manifest)
        return (0 until array.length()).mapNotNull { index ->
            val item = array.optJSONObject(index) ?: return@mapNotNull null
            val id = item.optString("runnerId")
            val abi = item.optString("abi")
            val sha256 = item.optString("sha256")
            if (id.isBlank() ||
                abi.isBlank() ||
                !sha256.matches(Regex("[a-f0-9]{64}"))
            ) {
                return@mapNotNull null
            }
            val libraryName = item.optString("libraryName")
            if (!validRunnerLibrary(libraryName)) return@mapNotNull null
            val aliases = stringList(item.optJSONArray("snapshotAliases"))
            val engineRevisions = (
                stringList(item.optJSONArray("engineRevisions")) +
                    listOfNotNull(item.optNonBlankText("engineRevision"))
                ).distinct()
            BlutterRunnerDescriptor(
                id,
                item.optNonBlankText("dartVersion"),
                item.optNonBlankText("engineRevision"),
                abi,
                item.optBoolean(
                    "compressedPointers"
                ),
                item.optBoolean(
                    "analysis",
                    true
                ),
                sha256, source, libraryName, manifest.optString("upstreamCommit"),
                item.optNonBlankText("dartRevision"),
                aliases,
                engineRevisions,
                stringList(item.optJSONArray("flutterVersions")),
                (aliases + engineRevisions.mapNotNull { coverageHashes[it] }).toSet()
            )
        }
    }

    /**
     * Engine revision -> snapshot hash, taken from the coverage table.
     *
     * The coverage table is the only place that records which snapshot hash a
     * given engine revision ships, and the runner entry itself only carries the
     * aliases its builder curated. Unioning both means a snapshot-compatible
     * engine revision is recognised even when nobody added it to the alias list.
     */
    fun coverageSnapshotHashes(manifest: JSONObject): Map<String, String> {
        val coverage = manifest.optJSONArray("coverage") ?: return emptyMap()
        val map = mutableMapOf<String, String>()
        for (index in 0 until coverage.length()) {
            val item = coverage.optJSONObject(index) ?: continue
            val engineRevision = item.optNonBlankText("engineRevision") ?: continue
            val snapshotHash = item.optNonBlankText("snapshotHash") ?: continue
            map.putIfAbsent(engineRevision, snapshotHash)
        }
        return map
    }

    /** Versions the given runners actually claim, for error messages. */
    fun supportedSummary(runners: List<BlutterRunnerDescriptor>): JSONObject = JSONObject()
        .put("flutterVersions", JSONArray(runners.flatMap { it.flutterVersions }.distinct().sortedWith(VERSION_ORDER)))
        .put("dartVersions", JSONArray(runners.mapNotNull { it.dartVersion }.distinct().sortedWith(VERSION_ORDER)))
        .put("abis", JSONArray(runners.map { it.abi }.distinct().sorted()))

    /**
     * Coverage rows that explain a rejected fingerprint, so the caller can say
     * *which* Flutter build to rebuild with instead of only "unsupported".
     */
    fun coverageHints(manifest: JSONObject, requirement: BlutterRunnerRequirement, limit: Int = 3): JSONArray {
        val coverage = manifest.optJSONArray("coverage") ?: return JSONArray()
        val hints = JSONArray()
        for (index in 0 until coverage.length()) {
            if (hints.length() >= limit) break
            val item = coverage.optJSONObject(index) ?: continue
            // 【修复 B4】optString 对 JSONObject.NULL 会返回字符串 "null"，
            // 之前的 .ifBlank { null } 兜底永远不触发，于是 "null" 会被当成真实
            // 版本号写进提示里。
            val engineRevision = item.optNonBlankText("engineRevision")
            val snapshotHash = item.optNonBlankText("snapshotHash")
            val dartVersion = item.optNonBlankText("dartVersion")
            val matched = (requirement.engineRevision != null && engineRevision == requirement.engineRevision) ||
                (requirement.snapshotHash != null && snapshotHash == requirement.snapshotHash) ||
                (requirement.dartVersion != null && dartVersion == requirement.dartVersion)
            if (!matched) continue
            hints.put(
                JSONObject()
                    .put("flutterVersion", item.optString("flutterVersion"))
                    .put("dartVersion", dartVersion ?: JSONObject.NULL)
                    .put("engineRevision", engineRevision ?: JSONObject.NULL)
                    .put("snapshotHash", snapshotHash ?: JSONObject.NULL)
                    .put("status", item.optString("status"))
                    .put("supported", item.optBoolean("supported", false))
                    .put("reason", item.optNonBlankText("reason") ?: JSONObject.NULL)
            )
        }
        return hints
    }

    private fun stringList(array: JSONArray?): List<String> {
        if (array == null) return emptyList()
        return (0 until array.length()).mapNotNull { array.optNonBlankText(it) }
    }
}

internal class BlutterRunnerRegistry(private val context: Context) {
    private companion object {
        /** fler 引擎的 .so 文件名（jniLibs 下是 lib<name>.so）。 */
        const val FLER_RUNNER_LIBRARY = "blutter_fler3107"

        /** 该 .so 的 sha256，构建产物变了要同步更新。 */
        const val FLER_RUNNER_SHA256 = "813638a465905e082b5f56dc9e8c0de656bfba45c59089d0e935416e63c9075f"

        /** Dart 3.10.x 全系列共用的 AOT 快照哈希。 */
        const val FLER_RUNNER_SNAPSHOT = "1ce86630892e2dca9a8543fdb8ed8e22"
    }

    private val manifest by lazy { loadManifest() }
    val upstreamCommit: String get() = manifest.optString("upstreamCommit")

    /**
     * 内置 runner（APK 的 jniLibs）+ 本地 runner（应用私有目录里按需下载的）。
     *
     * 两者都参与 `BlutterRunnerMatcher` 打分；`runnerId` 撞车时**内置优先**
     * （内置经过构建流水线校验，可信度更高）。本地 runner 只在需要某个内置
     * 未覆盖的 Dart 版本时才会被选中。
     *
     * 【修复】原来是 `by lazy`，进程内只算一次 —— 用户在设置页下载/删除了一个
     * 引擎后这个列表不会变，分析时永远选不到刚下的那个。
     *
     * 现在缓存键绑定到引擎目录的 mtime + 文件数：目录一有增删（包括同名文件
     * 被 rename 覆盖）键就变，自动重扫。用目录状态而不是显式通知，是因为
     * `BlutterCoordinator` 和设置页各持有一个实例，彼此看不到对方的 invalidate。
     */
    private var cacheKey: String? = null
    private var cachedRunners: List<BlutterRunnerDescriptor>? = null

    val runners: List<BlutterRunnerDescriptor>
        get() {
            val dir = File(context.filesDir, BlutterEngineStore.DIR_NAME)
            val key = if (dir.isDirectory) {
                "${dir.lastModified()}:${dir.list()?.size ?: 0}"
            } else {
                "absent"
            }
            val cached = cachedRunners
            if (cached != null && cacheKey == key) return cached
            val built = buildRunners()
            cachedRunners = built
            cacheKey = key
            return built
        }

    /** 目录内容已变化但 mtime 恰好没变时（极少见）可强制重扫。 */
    fun invalidate() {
        cacheKey = null
        cachedRunners = null
    }

    private fun buildRunners(): List<BlutterRunnerDescriptor> {
        val declared = BlutterRunnerManifest.runners(manifest, "embedded")
        val embedded = declared + builtinFallback(declared)
        val local = runCatching { BlutterEngineStore(context).localRunners() }.getOrDefault(emptyList())
        if (local.isEmpty()) return embedded
        return embedded + local.filter { candidate -> embedded.none { it.runnerId == candidate.runnerId } }
    }

    /**
     * 清单里没写、但确实打进 APK 的 runner。
     *
     * `release.yml` 的「Build Blutter runners」会用自己编出来的矩阵**整体覆盖**
     * `assets/blutter/runners.json`，手写的条目会被冲掉；而
     * `jniLibs/arm64-v8a/libblutter_fler3107.so` 是随 APK 走的。这里补一条，
     * 让「清单」和「实际打包的 .so」始终对得上 —— 否则那 13 MB 会变成既不
     * 能被选中、也不会报错的死重量。
     *
     * 这个引擎来自 fler-dart，只导出 `blutter_analyze(libapp, db, outDir)`，
     * native 桥见到没有 `blutter_run_fd` 时会自动走适配路径。
     */
    private fun builtinFallback(declared: List<BlutterRunnerDescriptor>): List<BlutterRunnerDescriptor> {
        if (declared.any { it.libraryName == FLER_RUNNER_LIBRARY }) return emptyList()
        return listOf(
            BlutterRunnerDescriptor(
                runnerId = "dart-3_10_7-fler3107",
                dartVersion = "3.10.7",
                engineRevision = null,
                abi = "arm64-v8a",
                compressedPointers = true,
                analysis = true,
                sha256 = FLER_RUNNER_SHA256,
                source = "embedded",
                libraryName = FLER_RUNNER_LIBRARY,
                upstreamCommit = "fler-dart-v0.4.6",
                snapshotAliases = listOf(FLER_RUNNER_SNAPSHOT),
                engineRevisions = emptyList(),
                flutterVersions = (0..10).map { "3.38.$it" },
                snapshotHashes = setOf(FLER_RUNNER_SNAPSHOT)
            )
        )
    }

    fun select(requirement: BlutterRunnerRequirement): BlutterRunnerDescriptor? = BlutterRunnerMatcher.select(requirement, runners)

    fun capabilities(): JSONObject = JSONObject()
        .put("schemaVersion", manifest.optInt("schemaVersion", 2))
        .put("matrixVersion", manifest.optString("matrixVersion"))
        .put("protocolVersion", manifest.optInt("protocolVersion", 1))
        .put("upstreamCommit", upstreamCommit)
        .put("embedded", JSONArray(runners.map { it.toJson() }))
        .put("coverage", manifest.optJSONArray("coverage") ?: JSONArray())
        .put("execution", "all_in_one_apk")
        .put("fullyOffline", true)
        .put("runnerCount", runners.size)
        .put("embeddedRunnerCount", runners.count { it.source == "embedded" })
        .put("localRunnerCount", runners.count { it.source == BlutterEngineStore.SOURCE_LOCAL })
        .put("supportedVersions", supportedSummary())

    fun supportedSummary(): JSONObject = BlutterRunnerManifest.supportedSummary(runners)

    fun coverageHints(requirement: BlutterRunnerRequirement, limit: Int = 3): JSONArray = BlutterRunnerManifest.coverageHints(manifest, requirement, limit)

    private fun loadManifest(): JSONObject = JSONObject(ShellAssets.readText(context, "blutter/runners.json"))
}
