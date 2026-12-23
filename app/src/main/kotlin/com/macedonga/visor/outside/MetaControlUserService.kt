package com.macedonga.visor.outside

import androidx.annotation.Keep
import kotlin.system.exitProcess

@Keep
class MetaControlUserService : IMetaControlService.Stub {

    @Keep
    constructor() : super()

    override fun destroy() {
        exitProcess(0)
    }

    override fun forceStopPackage(pkg: String?): Int {
        if (pkg != TARGET_PKG) return -1
        return runShell("am", "force-stop", TARGET_PKG)
    }

    override fun setPackageEnabled(pkg: String?, enabled: Boolean): Int {
        if (pkg != TARGET_PKG) return -1
        return if (enabled) {
            runShell("pm", "enable", TARGET_PKG)
        } else {
            runShell("pm", "disable-user", "--user", "0", TARGET_PKG)
        }
    }

    override fun isPackageEnabled(pkg: String?): Boolean {
        if (pkg != TARGET_PKG) return false
        return runCatching {
            val proc = ProcessBuilder("pm", "list", "packages", "-e", TARGET_PKG)
                .redirectErrorStream(true)
                .start()
            val out = proc.inputStream.bufferedReader().use { it.readText() }
            proc.waitFor()
            out.lineSequence().any { it.trim() == "package:$TARGET_PKG" }
        }.getOrDefault(false)
    }

    private fun runShell(vararg cmd: String): Int = runCatching {
        val proc = ProcessBuilder(*cmd)
            .redirectErrorStream(true)
            .start()
        proc.inputStream.bufferedReader().use { it.readText() }
        proc.waitFor()
    }.getOrDefault(-2)

    companion object {
        const val TARGET_PKG = "com.facebook.stella"
    }
}
