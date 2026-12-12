import com.google.gms.googleservices.GoogleServicesPlugin.MissingGoogleServicesStrategy
import java.util.zip.ZipFile

plugins {
  alias(libs.plugins.android.application)
  alias(libs.plugins.kotlin.compose)
  alias(libs.plugins.google.devtools.ksp)
  alias(libs.plugins.secrets)
  alias(libs.plugins.google.services)
}

android {
  namespace = "com.example"
  compileSdk { version = release(36) { minorApiLevel = 1 } }

  defaultConfig {
    applicationId = "com.aistudio.xrpatcher.vnk4tr"
    minSdk = 24
    targetSdk = 36
    versionCode = 1
    versionName = "1.0"

    testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
  }

  // Do not remove or modify these signingConfigs. They are necessary for building, installing,
  // and updating Android apps in AI Studio.
  signingConfigs {
    create("release") {
      val keystorePath = System.getenv("KEYSTORE_PATH") ?: "${rootDir}/my-upload-key.jks"
      storeFile = file(keystorePath)
      storePassword = System.getenv("STORE_PASSWORD")
      keyAlias = "upload"
      keyPassword = System.getenv("KEY_PASSWORD")
    }
    create("debugConfig") {
      storeFile = file("${rootDir}/debug.keystore")
      storePassword = "android"
      keyAlias = "androiddebugkey"
      keyPassword = "android"
    }
  }

  buildTypes {
    release {
      isCrunchPngs = false
      isMinifyEnabled = false
      proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
      // Do not remove or modify this signingConfig assignment. It is necessary for Android apps in
      // AI Studio.
      signingConfig = signingConfigs.getByName("release")
    }
    debug {
      // Do not remove or modify this signingConfig assignment. It is necessary for Android apps in
      // AI Studio.
      signingConfig = signingConfigs.getByName("debugConfig")
    }
  }
  compileOptions {
    sourceCompatibility = JavaVersion.VERSION_11
    targetCompatibility = JavaVersion.VERSION_11
  }
  buildFeatures {
    compose = true
    buildConfig = true
  }
  testOptions { unitTests { isIncludeAndroidResources = true } }
  dependenciesInfo {
    includeInApk = false
    includeInBundle = true
  }
}

// Configure the Secrets Gradle Plugin to use .env and .env.example files
// to match the convention used in Web projects.
secrets {
  propertiesFileName = ".env"
  defaultPropertiesFileName = ".env.example"
  ignoreList.add("FIREBASE_APPCHECK_DEBUG_TOKEN")
}

googleServices { missingGoogleServicesStrategy = MissingGoogleServicesStrategy.WARN }

// Some unused dependencies are commented out below instead of being removed.
// This makes it easy to add them back in the future if needed.
dependencies {
  implementation(platform(libs.androidx.compose.bom))
  // implementation(platform(libs.firebase.bom))
  // implementation(libs.accompanist.permissions)
  implementation(libs.androidx.activity.compose)
  // implementation(libs.androidx.camera.camera2)
  // implementation(libs.androidx.camera.core)
  // implementation(libs.androidx.camera.lifecycle)
  // implementation(libs.androidx.camera.view)
  implementation(libs.androidx.compose.material.icons.core)
  implementation(libs.androidx.compose.material.icons.extended)
  implementation(libs.androidx.compose.material3)
  implementation(libs.androidx.compose.ui)
  implementation(libs.androidx.compose.ui.graphics)
  implementation(libs.androidx.compose.ui.tooling.preview)
  implementation(libs.androidx.core.ktx)
  implementation(libs.androidx.datastore.preferences)
  implementation(libs.androidx.lifecycle.runtime.compose)
  implementation(libs.androidx.lifecycle.runtime.ktx)
  implementation(libs.androidx.lifecycle.viewmodel.compose)
  // implementation(libs.androidx.navigation.compose)
  // implementation(libs.androidx.room.ktx)
  // implementation(libs.androidx.room.runtime)
  // implementation(libs.coil.compose)
  // implementation(libs.converter.moshi)
  // implementation(libs.firebase.ai)
  // Uncomment to use Firestore:
  // implementation(libs.firebase.firestore)

  // Uncomment ALL FOUR of the following dependencies together to use Firebase Auth and Google
  // Sign-In via Credential Manager:
  // implementation(libs.firebase.auth)
  // implementation(libs.androidx.credentials)
  // implementation(libs.androidx.credentials.play.services)
  // implementation(libs.googleid)
  // implementation(libs.firebase.appcheck.recaptcha)
  // implementation(libs.firebase.appcheck.debug)
  implementation(libs.kotlinx.coroutines.android)
  implementation(libs.kotlinx.coroutines.core)
  // implementation(libs.logging.interceptor)
  // implementation(libs.moshi.kotlin)
  // implementation(libs.okhttp)
  // implementation(libs.play.services.location)
  // implementation(libs.retrofit)
  testImplementation(libs.androidx.compose.ui.test.junit4)
  testImplementation(libs.androidx.core)
  testImplementation(libs.androidx.junit)
  testImplementation(libs.junit)
  testImplementation(libs.kotlinx.coroutines.test)
  testImplementation(libs.robolectric)
  androidTestImplementation(platform(libs.androidx.compose.bom))
  androidTestImplementation(libs.androidx.compose.ui.test.junit4)
  androidTestImplementation(libs.androidx.espresso.core)
  androidTestImplementation(libs.androidx.junit)
  androidTestImplementation(libs.androidx.runner)
  debugImplementation(libs.androidx.compose.ui.test.manifest)
  debugImplementation(libs.androidx.compose.ui.tooling)
  // "ksp"(libs.androidx.room.compiler)
  // "ksp"(libs.moshi.kotlin.codegen)
}

abstract class CopyDebugApkTask : DefaultTask() {
  @get:Internal
  abstract val sourceDir: DirectoryProperty

  @get:Internal
  abstract val destDir: DirectoryProperty

  @TaskAction
  fun copyApks() {
    val fromDir = sourceDir.get().asFile
    val toDir = destDir.get().asFile
    fromDir
      .listFiles { file -> file.isFile && file.extension == "apk" }
      ?.forEach { apk ->
        apk.copyTo(toDir.resolve(apk.name), overwrite = true)
      }
  }
}

val copyDebugApk = tasks.register<CopyDebugApkTask>("copyDebugApk") {
  sourceDir.set(layout.buildDirectory.dir("outputs/apk/debug"))
  destDir.set(rootProject.layout.projectDirectory)
}

tasks.matching { it.name == "assembleDebug" }.configureEach {
  finalizedBy(copyDebugApk)
}

// Detached configuration to extract official Khronos libopenxr_loader.so (arm64-v8a + armeabi-v7a)
// as patchable APK assets without altering XR Patcher's own native ABI surface.
val openXrLoaderAar by configurations.creating {
  isCanBeConsumed = false
  isCanBeResolved = true
  isTransitive = false
}

dependencies {
  openXrLoaderAar("org.khronos.openxr:openxr_loader_for_android:1.1.63@aar")
}

abstract class ExtractOpenXrLoadersTask : DefaultTask() {
  @get:InputFiles
  abstract val aarFiles: ConfigurableFileCollection

  @get:OutputDirectory
  abstract val outputAssetsDir: DirectoryProperty

  @TaskAction
  fun extract() {
    val outRoot = outputAssetsDir.get().asFile
    outRoot.mkdirs()
    val targetAbis = setOf("arm64-v8a", "armeabi-v7a")
    val extracted = mutableSetOf<String>()
    aarFiles.files.forEach { aar ->
      if (!aar.exists()) return@forEach
      ZipFile(aar).use { zip ->
        val entries = zip.entries()
        while (entries.hasMoreElements()) {
          val entry = entries.nextElement()
          if (entry.isDirectory || !entry.name.endsWith("/libopenxr_loader.so")) continue
          val abi = targetAbis.firstOrNull { candidate ->
            entry.name.contains("/$candidate/") || entry.name.contains("/android.$candidate/")
          } ?: continue
          if (extracted.add(abi)) {
            val dest = File(outRoot, "openxr_loaders/$abi/libopenxr_loader.so")
            dest.parentFile?.mkdirs()
            zip.getInputStream(entry).use { input ->
              dest.outputStream().use { output -> input.copyTo(output) }
            }
          }
        }
      }
    }
    check(extracted.containsAll(targetAbis)) {
      "Expected Khronos libopenxr_loader.so for $targetAbis, extracted only: $extracted"
    }
  }
}

val extractOpenXrLoaders = tasks.register<ExtractOpenXrLoadersTask>("extractOpenXrLoaders") {
  aarFiles.from(openXrLoaderAar)
  outputAssetsDir.set(layout.buildDirectory.dir("generated/openxr_loader_assets"))
}

androidComponents {
  onVariants { variant ->
    variant.sources.assets?.addGeneratedSourceDirectory(
      extractOpenXrLoaders,
      ExtractOpenXrLoadersTask::outputAssetsDir,
    )
  }
}




// ---------------------------------------------------------------------------------------------
// MediaPipe Hand Landmarker (bundled INTO patched games, not into this app).
// `./gradlew :app:extractMediaPipe` resolves tasks-vision + its transitive deps and unpacks:
//   build/mediapipe/jars/*.jar          (classes, compiled into the injected bridge dex files)
//   build/mediapipe/jni/<abi>/*.so      (native libs injected into the patched APK)
// ---------------------------------------------------------------------------------------------
val mediaPipeRuntime by configurations.creating {
  isCanBeConsumed = false
  isCanBeResolved = true
  attributes {
    attribute(Usage.USAGE_ATTRIBUTE, objects.named(Usage.JAVA_RUNTIME))
  }
}

dependencies {
  mediaPipeRuntime("com.google.mediapipe:tasks-vision:0.10.21")
}

abstract class ExtractMediaPipeTask : DefaultTask() {
  @get:InputFiles
  abstract val deps: ConfigurableFileCollection

  @get:OutputDirectory
  abstract val outDir: DirectoryProperty

  @TaskAction
  fun extract() {
    val root = outDir.get().asFile
    root.deleteRecursively()
    val jars = File(root, "jars").also { it.mkdirs() }
    var n = 0
    deps.files.forEach { f ->
      when (f.extension.lowercase()) {
        "jar" -> f.copyTo(File(jars, "${n++}_${f.name}"), overwrite = true)
        "aar" -> ZipFile(f).use { zip ->
          val entries = zip.entries()
          while (entries.hasMoreElements()) {
            val e = entries.nextElement()
            if (e.isDirectory) continue
            val dest: File? = when {
              e.name == "classes.jar" -> File(jars, "${n++}_${f.nameWithoutExtension}.jar")
              e.name.startsWith("jni/") && e.name.endsWith(".so") -> {
                val parts = e.name.split("/")
                if (parts.size == 3) File(root, "jni/${parts[1]}/${parts[2]}") else null
              }
              else -> null
            }
            if (dest != null) {
              dest.parentFile?.mkdirs()
              zip.getInputStream(e).use { input -> dest.outputStream().use { input.copyTo(it) } }
            }
          }
        }
      }
    }
    check(File(root, "jni/arm64-v8a").listFiles()?.any { it.name.endsWith(".so") } == true) {
      "MediaPipe native libraries were not found in the resolved dependencies"
    }
  }
}

tasks.register<ExtractMediaPipeTask>("extractMediaPipe") {
  deps.from(mediaPipeRuntime)
  outDir.set(layout.buildDirectory.dir("mediapipe"))
}
