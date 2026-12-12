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

        return PermissionReadiness(
            canInstallPackages = canInstall,
            hasCameraPermission = hasCameraPerm,
            hasGyroscopeHardware = hasGyro,
            hasRotationVectorHardware = hasRotVec,
            hasCameraHardware = hasCameraHw,
            hasVrHeadtrackingFeature = hasVrHeadtracking,
            supportsHighRateSensors = Build.VERSION.SDK_INT >= Build.VERSION_CODES.S,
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
