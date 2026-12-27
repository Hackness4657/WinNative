package com.winlator.cmod.feature.library

import android.content.Context
import android.net.Uri
import com.winlator.cmod.feature.stores.steam.service.SteamService
import com.winlator.cmod.runtime.container.ContainerManager
import com.winlator.cmod.runtime.display.lsfg.LosslessScaling
import java.io.File

object LosslessAutoImport {
    const val STEAM_APP_ID = 993090

    const val RESULT_READY = 0
    const val RESULT_IMPORTED = 1
    const val RESULT_UPDATED = 2
    const val RESULT_NOT_OWNED = 3
    const val RESULT_NOT_FOUND = 4
    const val RESULT_FAILED = 5

    private const val DLL_NAME = "Lossless.dll"
    private const val DLL_NAME_V3_ALT = "lsfg-vk.dll"
    private const val INSTALL_DIR_NAME = "Lossless Scaling"

    class Outcome(val result: Int, val sourceName: String)

    fun isOwned(): Boolean {
        val licensed = runCatching { SteamService.getPkgInfoOf(STEAM_APP_ID) != null }.getOrDefault(false)
        if (licensed) return true
        return runCatching { SteamService.getInstalledApp(STEAM_APP_ID) != null }.getOrDefault(false)
    }

    private fun findAllDlls(context: Context): List<File> {
        val candidates = LinkedHashSet<File>()
        for (dir in steamCandidateDirs()) {
            for (fileName in arrayOf(DLL_NAME, DLL_NAME_V3_ALT)) {
                val dll = File(dir, fileName)
                if (dll.isFile && dll.canRead()) candidates += dll
            }
        }
        runCatching { LosslessScaling.findInContainers(ContainerManager(context).containers) }
            .getOrDefault(emptyList())
            .forEach { candidates += it }
        return candidates.sortedWith(
            compareByDescending<File> { LosslessScaling.variantRank(LosslessScaling.dllVariant(it)) }
                .thenByDescending { it.length() },
        )
    }

    fun findDll(context: Context): File? = findAllDlls(context).firstOrNull()

    private fun formatSourceLabel(context: Context, baseName: String): String {
        val summary = LosslessScaling.installedModelsSummary(context)
        if (summary.isEmpty()) return baseName
        if (baseName.isEmpty()) return summary
        return "$baseName ($summary)"
    }

    fun sync(context: Context): Outcome {
        if (!isOwned()) {
            return Outcome(
                if (LosslessScaling.isInstalled(context)) RESULT_READY else RESULT_NOT_OWNED,
                LosslessScaling.installedModelsSummary(context),
            )
        }

        val dlls = findAllDlls(context)
        if (dlls.isEmpty()) {
            return Outcome(
                if (LosslessScaling.isInstalled(context)) RESULT_READY else RESULT_NOT_FOUND,
                LosslessScaling.installedModelsSummary(context),
            )
        }

        val wasInstalled = LosslessScaling.isInstalled(context)
        var importedAny = false
        var primaryName = dlls.first().parentFile?.name.orEmpty()

        for (dll in dlls) {
            if (!LosslessScaling.isCacheStale(context, dll)) continue
            if (LosslessScaling.installFrom(context, dll) == LosslessScaling.STATUS_OK) {
                importedAny = true
                primaryName = dll.parentFile?.name.orEmpty()
            }
        }

        if (importedAny) {
            return Outcome(
                if (wasInstalled) RESULT_UPDATED else RESULT_IMPORTED,
                formatSourceLabel(context, primaryName),
            )
        }
        if (LosslessScaling.isInstalled(context)) {
            return Outcome(RESULT_READY, formatSourceLabel(context, primaryName))
        }
        return Outcome(RESULT_FAILED, primaryName)
    }

    fun importFrom(context: Context, uri: Uri): Outcome {
        if (!isOwned()) return Outcome(RESULT_NOT_OWNED, "")
        val status = LosslessScaling.installFrom(context, uri)
        if (status != LosslessScaling.STATUS_OK) return Outcome(RESULT_FAILED, "")
        val base = uri.lastPathSegment?.substringAfterLast('/').orEmpty()
        return Outcome(RESULT_IMPORTED, formatSourceLabel(context, base))
    }

    fun importFrom(context: Context, dll: File): Outcome {
        val name = dll.parentFile?.name?.takeIf { it.isNotBlank() } ?: dll.name
        if (!isOwned()) return Outcome(RESULT_NOT_OWNED, name)
        val status = LosslessScaling.installFrom(context, dll)
        if (status != LosslessScaling.STATUS_OK) return Outcome(RESULT_FAILED, name)
        return Outcome(RESULT_IMPORTED, formatSourceLabel(context, name))
    }

    private fun steamCandidateDirs(): List<File> {
        val dirs = LinkedHashSet<File>()

        runCatching { SteamService.getInstalledApp(STEAM_APP_ID)?.installPath }
            .getOrNull()
            ?.takeIf { it.isNotBlank() }
            ?.let { dirs += File(it) }

        runCatching { SteamService.getAppDirPath(STEAM_APP_ID) }
            .getOrNull()
            ?.takeIf { it.isNotBlank() }
            ?.let { dirs += File(it) }

        runCatching { SteamService.allInstallPaths }
            .getOrDefault(emptyList())
            .forEach { base -> if (base.isNotBlank()) dirs += File(base, INSTALL_DIR_NAME) }

        runCatching { SteamService.defaultAppInstallPath }
            .getOrNull()
            ?.takeIf { it.isNotBlank() }
            ?.let { dirs += File(it, INSTALL_DIR_NAME) }

        return dirs.toList()
    }
}
