package com.shilapi.xcertplay.mfi

import android.content.Context
import java.io.File
import java.io.IOException

class LocalMfiAssetsMissingException : IllegalStateException("Local identity assets are missing from the application package")

/** Installs the host application's explicitly packaged local identity, without choosing a target. */
object LocalMfiAssetInstaller {
    fun installFromAssets(
        context: Context,
        validateDirectory: (File) -> Unit = { LocalMfiAuthenticationClient.load(it) },
    ): File {
        val target = LocalMfiAuthenticationClient.directory(context)
        val base = target.parentFile ?: throw IllegalStateException("Local identity parent is unavailable")
        val staging = File(base, "offline-mfi-staging")
        if (target.isDirectory) {
            validateDirectory(target)
            return target
        }
        staging.deleteRecursively()
        check(staging.mkdirs()) { "Could not prepare local authentication" }
        staging.setReadable(false, false); staging.setReadable(true, true)
        staging.setExecutable(false, false); staging.setExecutable(true, true)
        try {
            for (name in listOf("identity.pk8", "certificate.p7b")) {
                val file = File(staging, name)
                val asset = try {
                    context.assets.open("offline-mfi/$name")
                } catch (error: IOException) {
                    throw LocalMfiAssetsMissingException()
                }
                asset.use { input ->
                    file.outputStream().use { output ->
                        val buffer = ByteArray(1024)
                        var size = 0
                        while (true) {
                            val count = input.read(buffer)
                            if (count < 0) break
                            size += count
                            require(size <= LocalMfiAuthenticationClient.MAX_FILE_BYTES) {
                                "Local identity asset $name is too large"
                            }
                            output.write(buffer, 0, count)
                        }
                        require(size > 0) { "Local identity asset $name is missing or empty" }
                    }
                }
                file.setReadable(false, false); file.setReadable(true, true)
                file.setWritable(false, false); file.setWritable(true, true)
            }
            validateDirectory(staging)
            check(staging.renameTo(target)) { "Could not install local authentication" }
            return target
        } finally {
            staging.deleteRecursively()
        }
    }
}
