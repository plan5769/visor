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
        setBluetoothOps(false)
        return runShell("am", "force-stop", TARGET_PKG)
    }

    override fun setPackageEnabled(pkg: String?, enabled: Boolean): Int {
        if (pkg != TARGET_PKG) return -1
        return if (enabled) {
            val enableCode = runShell("pm", "enable", TARGET_PKG)
            setBluetoothOps(true)
            enableCode
        } else {
            setBluetoothOps(false)
            runShell("am", "force-stop", TARGET_PKG)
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

    private fun setBluetoothOps(allow: Boolean) {
        val mode = if (allow) "allow" else "ignore"
        if (allow) {
            runShell("pm", "unsuspend", "--user", "0", TARGET_PKG)
            runShell("cmd", "appops", "set", "--user", "0", TARGET_PKG, "RUN_ANY_IN_BACKGROUND", "allow")
            runShell("pm", "grant", "--user", "0", TARGET_PKG, "android.permission.BLUETOOTH_CONNECT")
            runShell("pm", "grant", "--user", "0", TARGET_PKG, "android.permission.BLUETOOTH_SCAN")
        } else {
            runShell("pm", "revoke", "--user", "0", TARGET_PKG, "android.permission.BLUETOOTH_CONNECT")
            runShell("pm", "revoke", "--user", "0", TARGET_PKG, "android.permission.BLUETOOTH_SCAN")
            runShell("cmd", "appops", "set", "--user", "0", TARGET_PKG, "RUN_ANY_IN_BACKGROUND", "ignore")
            runShell("pm", "suspend", "--user", "0", TARGET_PKG)
        }
        runShell("cmd", "appops", "set", "--user", "0", TARGET_PKG, "BLUETOOTH_CONNECT", mode)
        runShell("cmd", "appops", "set", "--user", "0", TARGET_PKG, "BLUETOOTH_SCAN", mode)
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
