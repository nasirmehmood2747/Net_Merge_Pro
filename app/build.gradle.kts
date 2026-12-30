import com.google.gms.googleservices.GoogleServicesPlugin.MissingGoogleServicesStrategy
import java.security.MessageDigest
import java.util.zip.ZipFile

plugins {
  alias(libs.plugins.android.application)
  alias(libs.plugins.kotlin.compose)
  alias(libs.plugins.google.devtools.ksp)
  alias(libs.plugins.secrets)
  alias(libs.plugins.google.services)
}

android {
  namespace = "com.nextgenfix.netmergepro"
  compileSdk { version = release(37) { minorApiLevel = 0 } }

  defaultConfig {
    applicationId = "com.nextgenfix.netmergepro"
    minSdk = 29
    targetSdk = 37
    versionCode = 1
    versionName = "1.0.0"

    buildConfigField("boolean", "GO_ENGINE_ENABLED", "false")

    ndk {
      abiFilters += listOf("arm64-v8a", "x86_64")
    }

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
      buildConfigField("boolean", "GO_ENGINE_ENABLED", "false")
      proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
      // Do not remove or modify this signingConfig assignment. It is necessary for Android apps in
      // AI Studio.
      signingConfig = signingConfigs.getByName("release")
    }
    debug {
      // Dedicated debug diagnostic build: enables Phase B1/B2 Go native-loading probe only.
      // Forwarding stays disabled; Go always stops and falls back safely to the Kotlin engine.
      buildConfigField("boolean", "GO_ENGINE_ENABLED", "true")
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

// Phase B1: Optional Go/gVisor native engine AAR integration (arm64-v8a & x86_64).
// Supports either:
//  1) A single combined multi-ABI archive: app/libs/netmergeengine.aar
//  2) Separate per-ABI gomobile archives: app/libs/netmergeengine-arm64-v8a.aar and/or
//     app/libs/netmergeengine-x86_64.aar (deduplicates classes.jar and verifies SHA-256 parity).
// No placeholder/fake AARs are created when Phase A1.4 artifacts are absent; runtime falls back cleanly.
val goEngineLibsDir = layout.projectDirectory.dir("libs")
val combinedGoEngineAar = goEngineLibsDir.file("netmergeengine.aar").asFile
val arm64GoEngineAar = goEngineLibsDir.file("netmergeengine-arm64-v8a.aar").asFile
val x8664GoEngineAar = goEngineLibsDir.file("netmergeengine-x86_64.aar").asFile
val perAbiGoAars = buildList {
  if (arm64GoEngineAar.isFile) add("arm64-v8a" to arm64GoEngineAar)
  if (x8664GoEngineAar.isFile) add("x86_64" to x8664GoEngineAar)
}

val goEngineOutputDir = layout.buildDirectory.dir("generated/goEngine")
val goEngineJniLibsDir = goEngineOutputDir.map { it.dir("jniLibs") }
val goEngineClassesJar = goEngineOutputDir.map { it.file("classes/netmergeengine-classes.jar") }

val unpackGoEngineAars = if (!combinedGoEngineAar.isFile && perAbiGoAars.isNotEmpty()) {
  val aarEntries: List<Pair<String, File>> = perAbiGoAars.toList()
  val jniRootDir: File = goEngineJniLibsDir.get().asFile
  val outClassesJar: File = goEngineClassesJar.get().asFile
  tasks.register("unpackNetMergeGoEngineAars") {
    group = "build setup"
    description = "Deduplicates classes.jar and merges per-ABI native libraries from Go engine AARs."
    inputs.files(aarEntries.map { it.second })
    outputs.dir(jniRootDir)
    outputs.file(outClassesJar)
    doLast {
      val jniRoot = jniRootDir
      val outJar = outClassesJar
      jniRoot.deleteRecursively()
      jniRoot.mkdirs()
      outJar.parentFile.mkdirs()

      fun sha256Hex(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256")
          .digest(bytes)
          .joinToString("") { "%02x".format(it) }

      var referenceClassesHash: String? = null
      var referenceAbi: String? = null
      aarEntries.forEach { (abi, aarFile) ->
        ZipFile(aarFile).use { zip ->
          val classesEntry = zip.getEntry("classes.jar")
            ?: throw GradleException("Go engine AAR '${aarFile.name}' is missing classes.jar")
          val classesBytes = zip.getInputStream(classesEntry).use { it.readBytes() }
          val hash = sha256Hex(classesBytes)
          if (referenceClassesHash == null) {
            referenceClassesHash = hash
            referenceAbi = abi
            outJar.writeBytes(classesBytes)
          } else if (referenceClassesHash != hash) {
            throw GradleException(
              "Go engine AAR classes.jar mismatch between $referenceAbi ($referenceClassesHash) and $abi ($hash)."
            )
          }

          val abiPrefix = "jni/$abi/"
          var copiedSo = false
          val entries = zip.entries()
          while (entries.hasMoreElements()) {
            val entry = entries.nextElement()
            if (!entry.isDirectory && entry.name.startsWith(abiPrefix) && entry.name.endsWith(".so")) {
              val dest = File(jniRoot, entry.name.removePrefix("jni/"))
              dest.parentFile.mkdirs()
              zip.getInputStream(entry).use { input ->
                dest.outputStream().use { output -> input.copyTo(output) }
              }
              copiedSo = true
            }
          }
          if (!copiedSo) {
            throw GradleException("Go engine AAR '${aarFile.name}' contained no .so under $abiPrefix")
          }
        }
      }
    }
  }
} else {
  null
}

if (unpackGoEngineAars != null) {
  android.sourceSets.named("main") {
    jniLibs.directories.add(goEngineJniLibsDir.get().asFile.absolutePath)
  }
  tasks.matching { it.name == "preBuild" }.configureEach {
    dependsOn(unpackGoEngineAars)
  }
}

// Some unused dependencies are commented out below instead of being removed.
// This makes it easy to add them back in the future if needed.
dependencies {
  if (combinedGoEngineAar.isFile) {
    logger.lifecycle("NetMergePro Go engine: using combined AAR ${combinedGoEngineAar.name}")
    implementation(files(combinedGoEngineAar))
  } else if (unpackGoEngineAars != null) {
    logger.lifecycle(
      "NetMergePro Go engine: merging per-ABI AARs ${perAbiGoAars.joinToString { "${it.first}:${it.second.name}" }}"
    )
    implementation(files(goEngineClassesJar) { builtBy(unpackGoEngineAars) })
  } else {
    logger.lifecycle("NetMergePro Go engine: no Phase A1.4 AARs found in app/libs/; building with reflective fallback.")
  }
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
  implementation(libs.androidx.navigation.compose)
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
