package com.example.system

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.hardware.Sensor
import android.hardware.SensorManager
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import com.example.model.PermissionReadiness
import java.io.File

object PermissionAndInstallManager {

    const val URL_KHRONOS_RUNTIME_BROKER =
        "https://play.google.com/store/apps/details?id=org.khronos.openxr.runtime_broker"
    const val URL_MONADO_ANDROID =
        "https://gitlab.freedesktop.org/monado/monado"

    fun checkReadiness(context: Context): PermissionReadiness {
        val pm = context.packageManager
        val sm = context.getSystemService(Context.SENSOR_SERVICE) as? SensorManager

        val canInstall = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            pm.canRequestPackageInstalls()
        } else {
            true
        }

        val hasCameraPerm = ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.CAMERA,
        ) == PackageManager.PERMISSION_GRANTED

        val hasGyro = sm?.getDefaultSensor(Sensor.TYPE_GYROSCOPE) != null ||
            pm.hasSystemFeature(PackageManager.FEATURE_SENSOR_GYROSCOPE)
        val hasRotVec = sm?.getDefaultSensor(Sensor.TYPE_ROTATION_VECTOR) != null ||
            sm?.getDefaultSensor(Sensor.TYPE_GAME_ROTATION_VECTOR) != null
        val hasCameraHw = pm.hasSystemFeature(PackageManager.FEATURE_CAMERA_ANY)
        val hasVrHeadtracking = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            pm.hasSystemFeature(PackageManager.FEATURE_VR_HEADTRACKING)
        } else {
            false
        }

        // Live check for OpenXR Runtime Broker (installable or system)
        val installableBroker = runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                pm.resolveContentProvider("org.khronos.openxr.runtime_broker", PackageManager.ComponentInfoFlags.of(0))
            } else {
                @Suppress("DEPRECATION")
                pm.resolveContentProvider("org.khronos.openxr.runtime_broker", 0)
            }
        }.getOrNull()

        val systemBroker = runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                pm.resolveContentProvider("org.khronos.openxr.system_runtime_broker", PackageManager.ComponentInfoFlags.of(0))
            } else {
                @Suppress("DEPRECATION")
                pm.resolveContentProvider("org.khronos.openxr.system_runtime_broker", 0)
            }
        }.getOrNull()

        val brokerPkg = installableBroker?.packageName ?: systemBroker?.packageName

        // Live check for installed OpenXR phone compositors / runtimes (e.g., Monado Android)
        val runtimeServices = runCatching {
            val intent = Intent("org.khronos.openxr.OpenXRRuntimeService")
            val resolved = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                pm.queryIntentServices(intent, PackageManager.ResolveInfoFlags.of(0))
            } else {
                @Suppress("DEPRECATION")
                pm.queryIntentServices(intent, 0)
            }
            resolved.mapNotNull { ri ->
                val pkg = ri.serviceInfo?.packageName ?: return@mapNotNull null
                val label = runCatching { ri.loadLabel(pm).toString() }.getOrNull()
                if (!label.isNullOrBlank() && label != pkg) "$label ($pkg)" else pkg
            }.distinct()
        }.getOrDefault(emptyList())

        val supportedAbis = runCatching { Build.SUPPORTED_ABIS?.toList().orEmpty() }.getOrDefault(emptyList())
        val supports32Bit = runCatching { Build.SUPPORTED_32_BIT_ABIS?.isNotEmpty() ?: false }.getOrDefault(false)

        return PermissionReadiness(
            canInstallPackages = canInstall,
            hasCameraPermission = hasCameraPerm,
            hasGyroscopeHardware = hasGyro,
            hasRotationVectorHardware = hasRotVec,
            hasCameraHardware = hasCameraHw,
            hasVrHeadtrackingFeature = hasVrHeadtracking,
            supportsHighRateSensors = Build.VERSION.SDK_INT >= Build.VERSION_CODES.S,
            hasOpenXrRuntimeBroker = brokerPkg != null,
            openXrBrokerPackage = brokerPkg,
            detectedOpenXrRuntimes = runtimeServices,
            supports32BitArm = supports32Bit,
            supportedAbis = supportedAbis,
        )
    }

    fun isSelfPackage(context: Context, packageName: String): Boolean =
        context.packageName == packageName

    fun createUnknownSourcesSettingsIntent(context: Context): Intent {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Intent(
                Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                Uri.parse("package:${context.packageName}"),
            ).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
        } else {
            Intent(Settings.ACTION_SECURITY_SETTINGS).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
        }
    }

    fun createUninstallPackageIntent(packageName: String): Intent {
        return Intent(Intent.ACTION_DELETE, Uri.parse("package:$packageName")).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
    }

    fun createLaunchPackageIntent(context: Context, packageName: String): Intent? {
        return context.packageManager.getLaunchIntentForPackage(packageName)?.apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
    }

    fun createOpenUrlIntent(url: String): Intent {
        return Intent(Intent.ACTION_VIEW, Uri.parse(url)).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
    }

    /**
     * Launches the Android system Package Installer for the given signed APK file using FileProvider.
     * Returns true if the installer intent was launched, or false if unknown-app-sources permission is needed first.
     */
    fun launchApkInstaller(context: Context, apkFile: File): Result<Boolean> {
        if (!apkFile.exists()) {
            return Result.failure(IllegalStateException("Patched APK file is missing."))
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && !context.packageManager.canRequestPackageInstalls()) {
            return Result.success(false)
        }
        return try {
            val authority = "${context.packageName}.fileprovider"
            val apkUri = FileProvider.getUriForFile(context, authority, apkFile)
            val installIntent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(apkUri, "application/vnd.android.package-archive")
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(installIntent)
            Result.success(true)
        } catch (ex: Exception) {
            Result.failure(ex)
        }
    }
}
