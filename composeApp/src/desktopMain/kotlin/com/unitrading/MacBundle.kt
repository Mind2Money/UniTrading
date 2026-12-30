package com.unitrading

import com.unitrading.app.UpdateFailure
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermissions
import java.util.concurrent.TimeUnit
import java.util.zip.ZipFile

/** macOS uses a second, private .app outside the running bundle. Never re-sign or remove quarantine. */
internal object MacBundle {
    const val helperArgument = "--unitrading-update-helper"

    fun platform(architecture: String = System.getProperty("os.arch")): String? = when (architecture.lowercase()) {
        "arm64", "aarch64" -> "macos-arm64"
        "x86_64", "amd64" -> "macos-x64"
        else -> null
    }

    fun current(): UpdateLayout? {
        val launcher = System.getProperty("jpackage.app-path")
            ?: ProcessHandle.current().info().command().orElse(null)
        return UpdateLayout.macBundle(launcher)
    }

    fun writable(layout: UpdateLayout): Boolean {
        val app = layout.target
        return platform() != null &&
            app.isDirectory && app.parentFile.canWrite() && app.canWrite() &&
            !Files.isSymbolicLink(app.toPath()) && !app.path.contains("/AppTranslocation/") &&
            layout.program.canExecute()
    }

    fun createStaging(layout: UpdateLayout) {
        Files.createDirectory(layout.staging.toPath(),
            PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")))
    }

    private fun command(vararg args: String) {
        val process = ProcessBuilder(*args).redirectOutput(ProcessBuilder.Redirect.DISCARD)
            .redirectError(ProcessBuilder.Redirect.DISCARD).start()
        if (!process.waitFor(120, TimeUnit.SECONDS)) {
            process.destroyForcibly()
            throw IOException("Timed out running ${args.first()}")
        }
        if (process.exitValue() != 0) throw IOException("Failed to run ${args.first()}")
    }

    fun unpack(archive: File, layout: UpdateLayout) {
        // ditto restores the executable bits of all the signed native helpers and the bundled JRE.
        ZipFile(archive).use { zip ->
            var size = 0L
            if (zip.size() !in 1..20_000) throw UpdateFailure("UPDATE_PACKAGE", "Invalid bundle size")
            for (entry in zip.entries()) {
                val path = entry.name
                if ((!path.startsWith("UniTrading.app/") && !path.startsWith("__MACOSX/")) ||
                    '\\' in path || path.removeSuffix("/").split('/').any { it.isBlank() || it == "." || it == ".." } ||
                    entry.size !in 0..((4L shl 30) - size))
                    throw UpdateFailure("UPDATE_PACKAGE", "Invalid application bundle")
                size += entry.size
            }
        }
        command("/usr/bin/ditto", "-x", "-k", archive.path, layout.payload.parent)
        copyHelper(layout)
    }

    fun copyHelper(layout: UpdateLayout) {
        if (!layout.payload.resolve("Contents/MacOS/UniTrading").canExecute() ||
            !layout.payload.resolve("Contents/Info.plist").isFile)
            throw UpdateFailure("UPDATE_PACKAGE", "Incomplete application bundle")
        verify(layout.payload)
        val helper = layout.helper.resolve("UniTrading.app")
        Files.createDirectories(layout.helper.toPath())
        command("/usr/bin/ditto", layout.payload.path, helper.path)
        verify(helper)
    }

    fun verify(bundle: File) {
        try {
            command("/usr/bin/codesign", "--verify", "--deep", "--strict", bundle.path)
        } catch (failure: IOException) {
            throw UpdateFailure("UPDATE_PACKAGE", "Bundle signature check failed", failure)
        }
    }

    fun open(file: File) {
        val app = UpdateLayout.macBundle(file.path) ?: throw IOException("Invalid launcher")
        if (SelfUpdate.pendingJob(app.program) != null) {
            ProcessBuilder(app.program.path, helperArgument)
                .redirectOutput(ProcessBuilder.Redirect.DISCARD).redirectError(ProcessBuilder.Redirect.DISCARD)
                .start().outputStream.close()
        } else {
            command("/usr/bin/open", "-n", app.target.path)
        }
    }
}
