package com.nielsync.forge.install

import android.content.Context
import android.net.Uri
import com.nielsync.forge.util.ForgeLog
import kotlinx.coroutines.CancellationException
import ru.solrudev.ackpine.installer.PackageInstaller
import ru.solrudev.ackpine.installer.createSession
import ru.solrudev.ackpine.session.Session
import ru.solrudev.ackpine.session.await
import ru.solrudev.ackpine.session.parameters.Confirmation

/**
 * Installs the generated pack APK through Ackpine (same library the
 * Alembicons fork uses; IMEDIATE confirmation shows the system install
 * prompt, which on MIUI/HyperOS also involves the per-source install gate).
 */
class ApkInstaller(context: Context) {
    private val packageInstaller = PackageInstaller.getInstance(context)

    suspend fun install(apk: Uri): Boolean {
        val session = packageInstaller.createSession(apk) {
            confirmation = Confirmation.IMMEDIATE
        }

        return try {
            when (val result = session.await()) {
                is Session.State.Succeeded -> {
                    ForgeLog.debug("Pack install succeeded")
                    true
                }
                is Session.State.Failed -> {
                    ForgeLog.error("Pack install failed: ${result.failure.message}")
                    false
                }
            }
        } catch (_: CancellationException) {
            ForgeLog.debug("Pack install cancelled")
            false
        } catch (exception: Exception) {
            ForgeLog.error("Pack install crashed", exception)
            false
        }
    }
}
