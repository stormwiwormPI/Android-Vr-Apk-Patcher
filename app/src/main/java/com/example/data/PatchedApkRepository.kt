package com.example.data

import android.content.Context
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.floatPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.example.model.AbiCompatibilityMode
import com.example.model.GyroDofMode
import com.example.model.HandTrackingMode
import com.example.model.ManifestPatchDiff
import com.example.model.PatchedApkRecord
import com.example.model.VrCompatibilityMode
import com.example.model.VrPatchConfig
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

private val Context.xrPrefsDataStore by preferencesDataStore(name = "xr_patcher_prefs")

class PatchedApkRepository(private val context: Context) {

    private val indexFile: File
        get() = File(File(context.filesDir, "patched_apks").apply { mkdirs() }, "records.json")

    private object PrefKeys {
        val ENABLE_OPENXR = booleanPreferencesKey("enable_openxr")
        val EMBED_PHONE_OPENXR_RUNTIME = booleanPreferencesKey("embed_phone_openxr_runtime_v3")
        val SWAP_KHRONOS_LOADER = booleanPreferencesKey("swap_khronos_openxr_loader_v2")
        val COMPAT_MODE = stringPreferencesKey("compat_mode")
        val ABI_MODE = stringPreferencesKey("abi_mode")
        val FORCE_EXTRACT_LIBS = booleanPreferencesKey("force_extract_native_libs_v2")
        val BUMP_LEGACY_TARGET_SDK = booleanPreferencesKey("bump_legacy_target_sdk_32bit")
        val BYPASS_UNITY_XR_BOOT = booleanPreferencesKey("bypass_unity_xr_boot_v2")
        val ENABLE_HANDS = booleanPreferencesKey("enable_hands")
        val INJECT_CAMERA_PERM = booleanPreferencesKey("inject_camera_perm_v3")
        val DUAL_HAND_CONTROLLERS = booleanPreferencesKey("dual_hand_controllers")
        val HAND_MODE = stringPreferencesKey("hand_mode")
        val PINCH_CLICK = booleanPreferencesKey("pinch_click")
        val PINCH_THRESHOLD = floatPreferencesKey("pinch_threshold")
        val MIDDLE_PINCH_GRIP = booleanPreferencesKey("middle_pinch_grip")
        val ENABLE_GYRO = booleanPreferencesKey("enable_gyro")
        val GYRO_MODE = stringPreferencesKey("gyro_mode")
        val GYRO_SENS = floatPreferencesKey("gyro_sens")
        val DRIFT_FIX = booleanPreferencesKey("drift_fix")
        val ENABLE_SBS = booleanPreferencesKey("enable_sbs")
        val K1 = floatPreferencesKey("curvature_k1")
        val K2 = floatPreferencesKey("curvature_k2")
        val IPD = floatPreferencesKey("ipd_mm")
        val FOV = floatPreferencesKey("fov_deg")
        val CHROMATIC = booleanPreferencesKey("chromatic_fix")
        val FORCE_VR = booleanPreferencesKey("force_vr_only_v2")
        val TAP_TRIGGER = booleanPreferencesKey("tap_screen_trigger")
    }

    val configFlow: Flow<VrPatchConfig> = context.xrPrefsDataStore.data.map { p ->
        VrPatchConfig(
            enableOpenXr = p[PrefKeys.ENABLE_OPENXR] ?: true,
            embedPhoneOpenXrRuntime = p[PrefKeys.EMBED_PHONE_OPENXR_RUNTIME] ?: true,
            swapToKhronosOpenXrLoader = p[PrefKeys.SWAP_KHRONOS_LOADER] ?: false,
            compatibilityMode = p[PrefKeys.COMPAT_MODE]?.let { name ->
                VrCompatibilityMode.entries.find { it.name == name }
            } ?: VrCompatibilityMode.SAFE_UNIVERSAL,
            abiMode = p[PrefKeys.ABI_MODE]?.let { name ->
                AbiCompatibilityMode.entries.find { it.name == name }
            } ?: AbiCompatibilityMode.AUTO_ALL_ARM,
            forceExtractNativeLibs = p[PrefKeys.FORCE_EXTRACT_LIBS] ?: false,
            bumpLegacyTargetSdkFor32Bit = p[PrefKeys.BUMP_LEGACY_TARGET_SDK] ?: true,
            bypassUnityXrBootCrash = p[PrefKeys.BYPASS_UNITY_XR_BOOT] ?: false,
            enableHandTracking = p[PrefKeys.ENABLE_HANDS] ?: true,
            injectCameraPermission = p[PrefKeys.INJECT_CAMERA_PERM] ?: true,
            dualHandControllers = p[PrefKeys.DUAL_HAND_CONTROLLERS] ?: true,
            handTrackingMode = p[PrefKeys.HAND_MODE]?.let { name ->
                HandTrackingMode.entries.find { it.name == name }
            } ?: HandTrackingMode.HIGH,
            pinchToClick = p[PrefKeys.PINCH_CLICK] ?: true,
            pinchTriggerThreshold = p[PrefKeys.PINCH_THRESHOLD] ?: 0.72f,
            middlePinchGrip = p[PrefKeys.MIDDLE_PINCH_GRIP] ?: true,
            enableGyroscope = p[PrefKeys.ENABLE_GYRO] ?: true,
            gyroDofMode = p[PrefKeys.GYRO_MODE]?.let { name ->
                GyroDofMode.entries.find { it.name == name }
            } ?: GyroDofMode.NECK_MODEL_6DOF,
            gyroSensitivity = p[PrefKeys.GYRO_SENS] ?: 1.0f,
            driftCorrection = p[PrefKeys.DRIFT_FIX] ?: true,
            enableSplitScreen = p[PrefKeys.ENABLE_SBS] ?: true,
            curvatureK1 = p[PrefKeys.K1] ?: 0.24f,
            curvatureK2 = p[PrefKeys.K2] ?: 0.18f,
            ipdMm = p[PrefKeys.IPD] ?: 63.0f,
            fovDegrees = p[PrefKeys.FOV] ?: 96f,
            chromaticAberrationFix = p[PrefKeys.CHROMATIC] ?: true,
            forceVrOnlyMode = p[PrefKeys.FORCE_VR] ?: false,
            tapScreenToTrigger = p[PrefKeys.TAP_TRIGGER] ?: true,
        )
    }

    suspend fun saveConfig(config: VrPatchConfig) {
        context.xrPrefsDataStore.edit { p ->
            p[PrefKeys.ENABLE_OPENXR] = config.enableOpenXr
            p[PrefKeys.EMBED_PHONE_OPENXR_RUNTIME] = config.embedPhoneOpenXrRuntime
            p[PrefKeys.SWAP_KHRONOS_LOADER] = config.swapToKhronosOpenXrLoader
            p[PrefKeys.COMPAT_MODE] = config.compatibilityMode.name
            p[PrefKeys.ABI_MODE] = config.abiMode.name
            p[PrefKeys.FORCE_EXTRACT_LIBS] = config.forceExtractNativeLibs
            p[PrefKeys.BUMP_LEGACY_TARGET_SDK] = config.bumpLegacyTargetSdkFor32Bit
            p[PrefKeys.BYPASS_UNITY_XR_BOOT] = config.bypassUnityXrBootCrash
            p[PrefKeys.ENABLE_HANDS] = config.enableHandTracking
            p[PrefKeys.INJECT_CAMERA_PERM] = config.injectCameraPermission
            p[PrefKeys.DUAL_HAND_CONTROLLERS] = config.dualHandControllers
            p[PrefKeys.HAND_MODE] = config.handTrackingMode.name
            p[PrefKeys.PINCH_CLICK] = config.pinchToClick
            p[PrefKeys.PINCH_THRESHOLD] = config.pinchTriggerThreshold
            p[PrefKeys.MIDDLE_PINCH_GRIP] = config.middlePinchGrip
            p[PrefKeys.ENABLE_GYRO] = config.enableGyroscope
            p[PrefKeys.GYRO_MODE] = config.gyroDofMode.name
            p[PrefKeys.GYRO_SENS] = config.gyroSensitivity
            p[PrefKeys.DRIFT_FIX] = config.driftCorrection
            p[PrefKeys.ENABLE_SBS] = config.enableSplitScreen
            p[PrefKeys.K1] = config.curvatureK1
            p[PrefKeys.K2] = config.curvatureK2
            p[PrefKeys.IPD] = config.ipdMm
            p[PrefKeys.FOV] = config.fovDegrees
            p[PrefKeys.CHROMATIC] = config.chromaticAberrationFix
            p[PrefKeys.FORCE_VR] = config.forceVrOnlyMode
            p[PrefKeys.TAP_TRIGGER] = config.tapScreenToTrigger
        }
    }

    suspend fun loadRecords(): List<PatchedApkRecord> = withContext(Dispatchers.IO) {
        if (!indexFile.exists()) return@withContext emptyList()
        try {
            val arr = JSONArray(indexFile.readText())
            buildList {
                for (i in 0 until arr.length()) {
                    val obj = arr.getJSONObject(i)
                    val outPath = obj.getString("outputPath")
                    if (!File(outPath).exists()) continue
                    val diffObj = obj.optJSONObject("diff")
                    val diff = if (diffObj != null) {
                        ManifestPatchDiff(
                            addedPermissions = diffObj.optJSONArray("perms").toStringList(),
                            addedFeatures = diffObj.optJSONArray("features").toStringList(),
                            addedMetaData = diffObj.optJSONArray("meta").toPairList(),
                            injectedAssets = diffObj.optJSONArray("assets").toStringList(),
                            manifestBinaryModified = diffObj.optBoolean("modified", true),
                        )
                    } else ManifestPatchDiff()

                    add(
                        PatchedApkRecord(
                            id = obj.getString("id"),
                            appLabel = obj.getString("appLabel"),
                            packageName = obj.getString("packageName"),
                            versionName = obj.optString("versionName", "1.0"),
                            outputPath = outPath,
                            sizeBytes = File(outPath).length(),
                            createdAtEpochMs = obj.optLong("createdAt", System.currentTimeMillis()),
                            certSha256 = obj.optString("certSha256", ""),
                            configSummary = obj.optString("configSummary", ""),
                            diff = diff,
                        )
                    )
                }
            }.sortedByDescending { it.createdAtEpochMs }
        } catch (_: Exception) {
            emptyList()
        }
    }

    suspend fun addRecord(record: PatchedApkRecord): List<PatchedApkRecord> = withContext(Dispatchers.IO) {
        val current = loadRecords().filterNot { it.id == record.id }.toMutableList()
        current.add(0, record)
        writeRecords(current)
        current
    }

    suspend fun deleteRecord(recordId: String): List<PatchedApkRecord> = withContext(Dispatchers.IO) {
        val current = loadRecords()
        current.find { it.id == recordId }?.let { File(it.outputPath).delete() }
        val updated = current.filterNot { it.id == recordId }
        writeRecords(updated)
        updated
    }

    private fun writeRecords(records: List<PatchedApkRecord>) {
        val arr = JSONArray()
        for (r in records) {
            val diffObj = JSONObject().apply {
                put("perms", JSONArray(r.diff.addedPermissions))
                put("features", JSONArray(r.diff.addedFeatures))
                put("meta", JSONArray().apply {
                    r.diff.addedMetaData.forEach { (k, v) ->
                        put(JSONObject().apply {
                            put("k", k)
                            put("v", v)
                        })
                    }
                })
                put("assets", JSONArray(r.diff.injectedAssets))
                put("modified", r.diff.manifestBinaryModified)
            }
            arr.put(
                JSONObject().apply {
                    put("id", r.id)
                    put("appLabel", r.appLabel)
                    put("packageName", r.packageName)
                    put("versionName", r.versionName)
                    put("outputPath", r.outputPath)
                    put("sizeBytes", r.sizeBytes)
                    put("createdAt", r.createdAtEpochMs)
                    put("certSha256", r.certSha256)
                    put("configSummary", r.configSummary)
                    put("diff", diffObj)
                }
            )
        }
        indexFile.writeText(arr.toString(2))
    }

    private fun JSONArray?.toStringList(): List<String> {
        if (this == null) return emptyList()
        return List(length()) { optString(it) }.filter { it.isNotEmpty() }
    }

    private fun JSONArray?.toPairList(): List<Pair<String, String>> {
        if (this == null) return emptyList()
        return buildList {
            for (i in 0 until length()) {
                val o = optJSONObject(i) ?: continue
                add(o.optString("k") to o.optString("v"))
            }
        }
    }
}
