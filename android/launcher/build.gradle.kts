import java.security.MessageDigest
import java.util.Properties
import java.util.zip.ZipFile

plugins {
    alias(libs.plugins.android.application)
}

val vendorApk = providers.gradleProperty("legendDrasticApk").map { file(it) }
val embeddedFiles = layout.buildDirectory.dir("generated/drastic")
val nativePath = "jniLibs/arm64-v8a/libdrastic_arm64.so"
val firmwareFiles = listOf("game_database.xml", "LC_default.dat", "drastic_bios_arm7.bin", "drastic_bios_arm9.bin")
val prepareDraStic = tasks.register("prepareDraStic") {
    inputs.file(vendorApk).optional()
    outputs.dir(embeddedFiles)
    doLast {
        val vendor = vendorApk.orNull ?: error("Pass -PlegendDrasticApk=<local DraStic ARM64 APK>.")
        val output = embeddedFiles.get().asFile
        ZipFile(vendor).use { apk ->
            val library = apk.getEntry("lib/arm64-v8a/libdrastic_arm64.so")
                ?: error("DraStic r2.6.0.4a ARM64 is required.")
            val binary = apk.getInputStream(library).use { it.readBytes() }
            val digest = MessageDigest.getInstance("SHA-256").digest(binary)
                .joinToString("") { "%02x".format(it.toInt() and 0xff) }
            require(digest == "3b27eee0c480df818e5adfde227f4b92ce57bc468562f7f7f079a121b8dcd902") {
                "DraStic library differs from the QA-tested ARM64 binary."
            }
            val assets = firmwareFiles.associateWith { name ->
                val entry = apk.getEntry("assets/$name") ?: error("Missing DraStic asset $name.")
                apk.getInputStream(entry).use { it.readBytes() }
            }
            fun write(path: String, data: ByteArray) {
                val file = output.resolve(path)
                file.parentFile.mkdirs()
                file.writeBytes(data)
            }
            write(nativePath, binary)
            for ((name, data) in assets) write("assets/drastic-system/$name", data)
        }
    }
}
tasks.named("preBuild").configure { dependsOn(prepareDraStic) }

val signing = Properties().apply {
    rootProject.file("local.properties").takeIf { it.isFile }?.inputStream()?.use { load(it) }
}

android {
    namespace = "me.magnum.melonds"
    compileSdk = AppConfig.compileSdkVersion
    defaultConfig {
        applicationId = "com.legendblack2.app"
        minSdk = AppConfig.minSdkVersion
        targetSdk = AppConfig.targetSdkVersion
        versionCode = 44
        versionName = "1.0.3"
        ndk { abiFilters.add("arm64-v8a") }
    }
    signingConfigs {
        signing.getProperty("MELONDS_KEYSTORE")?.takeIf { it.isNotBlank() }?.let { path ->
            create("publishedLauncher") {
                storeFile = file(path)
                storePassword = signing.getProperty("MELONDS_KEYSTORE_PASSWORD")
                keyAlias = signing.getProperty("MELONDS_KEY_ALIAS")
                keyPassword = signing.getProperty("MELONDS_KEY_PASSWORD")
            }
        }
    }
    buildTypes {
        named("debug") { applicationIdSuffix = ".qa" }
        named("release") {
            signingConfig = signingConfigs.findByName("publishedLauncher")
            isMinifyEnabled = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
        }
    }
    sourceSets.named("main") {
        jniLibs.directories.add(embeddedFiles.get().dir("jniLibs").asFile.absolutePath)
        assets.directories.add(embeddedFiles.get().dir("assets").asFile.absolutePath)
    }
    packaging.jniLibs.useLegacyPackaging = true
}

dependencies {
    implementation(libs.androidx.activity)
    implementation(libs.androidx.appcompat)
    implementation(libs.androidx.core)
    implementation(libs.androidx.preference)
}
