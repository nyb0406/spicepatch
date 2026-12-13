package com.nyb0406.spicepatch

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.os.Build
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow

object InstallStatusBus {
    private val _events = MutableSharedFlow<String>(
        replay = 0,
        extraBufferCapacity = 16,
        onBufferOverflow = BufferOverflow.DROP_OLDEST
    )
    val events: SharedFlow<String> = _events.asSharedFlow()

    fun post(message: String) {
        _events.tryEmit(message)
    }
}

class InstallResultReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val status = intent.getIntExtra(
            PackageInstaller.EXTRA_STATUS,
            PackageInstaller.STATUS_FAILURE
        )
        val statusMessage = intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE).orEmpty()

        when (status) {
            PackageInstaller.STATUS_PENDING_USER_ACTION -> {
                val confirmIntent = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    intent.getParcelableExtra(Intent.EXTRA_INTENT, Intent::class.java)
                } else {
                    @Suppress("DEPRECATION")
                    intent.getParcelableExtra(Intent.EXTRA_INTENT)
                }
                if (confirmIntent != null) {
                    confirmIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    runCatching {
                        context.startActivity(confirmIntent)
                        InstallStatusBus.post("Install prompt khul gaya — confirmation approve karein.")
                    }.onFailure { err ->
                        InstallStatusBus.post(
                            "Install prompt open nahi ho paya: ${err.message ?: "Unknown error"}"
                        )
                    }
                } else {
                    InstallStatusBus.post("Install confirmation intent missing.")
                }
            }

            PackageInstaller.STATUS_SUCCESS -> {
                InstallStatusBus.post("Patched app successfully installed!")
            }

            PackageInstaller.STATUS_FAILURE_ABORTED -> {
                InstallStatusBus.post("Install cancelled by user.")
            }

            PackageInstaller.STATUS_FAILURE_CONFLICT -> {
                InstallStatusBus.post(
                    "Install conflict: signature mismatch with existing app. " +
                        "Pehle '1. Uninstall Original' tap karein, phir install karein."
                )
            }

            PackageInstaller.STATUS_FAILURE_INCOMPATIBLE -> {
                InstallStatusBus.post(
                    "Install failed (incompatible APK/splits): ${statusMessage.ifBlank { "Device rejected package" }}"
                )
            }

            PackageInstaller.STATUS_FAILURE_STORAGE -> {
                InstallStatusBus.post(
                    "Install failed (insufficient storage): ${statusMessage.ifBlank { "Free up space and retry" }}"
                )
            }

            PackageInstaller.STATUS_FAILURE_INVALID -> {
                InstallStatusBus.post(
                    "Install failed (invalid APK): ${statusMessage.ifBlank { "Package verification failed" }}"
                )
            }

            PackageInstaller.STATUS_FAILURE_BLOCKED -> {
                InstallStatusBus.post(
                    "Install blocked by system/Play Protect: ${statusMessage.ifBlank { "Blocked" }}"
                )
            }

            else -> {
                InstallStatusBus.post(
                    "Install failed (status $status): ${statusMessage.ifBlank { "Unknown error" }}"
                )
            }
        }
    }
}
