import java.security.MessageDigest
import java.util.Properties
import java.util.zip.ZipFile

plugins {
    alias(libs.plugins.android.application)
}

val vendorApk = providers.gradleProperty("legendDrasticApk").map { file(it) }
val vendorArm32Apk = providers.gradleProperty("legendDrasticArm32Apk").map { file(it) }
val embeddedFiles = layout.buildDirectory.dir("generated/drastic")
val firmwareFiles = listOf("game_database.xml", "LC_default.dat", "drastic_bios_arm7.bin", "drastic_bios_arm9.bin")
val prepareDraStic = tasks.register("prepareDraStic") {
    inputs.file(vendorApk).optional()
    inputs.file(vendorArm32Apk).optional()
    outputs.dir(embeddedFiles)
    doLast {
        val vendor = vendorApk.orNull ?: error("Pass -PlegendDrasticApk=<local DraStic ARM64 APK>.")
        val arm32Vendor = vendorArm32Apk.orNull ?: vendor
        val output = embeddedFiles.get().asFile
        fun write(path: String, data: ByteArray) {
            val file = output.resolve(path)
            file.parentFile.mkdirs()
            file.writeBytes(data)
        }
        fun installLibrary(apk: ZipFile, path: String, expected: String) {
            val library = apk.getEntry("lib/$path")
                ?: error("Missing lib/$path. Supply the matching input with -PlegendDrasticApk and -PlegendDrasticArm32Apk.")
            val binary = apk.getInputStream(library).use { it.readBytes() }
            val digest = MessageDigest.getInstance("SHA-256").digest(binary)
                .joinToString("") { "%02x".format(it.toInt() and 0xff) }
            require(digest == expected) { "Unexpected DraStic r2.6.0.4a binary for $path." }
            write("jniLibs/$path", binary)
        }
        ZipFile(vendor).use { apk ->
            installLibrary(apk, "arm64-v8a/libdrastic_arm64.so", "3b27eee0c480df818e5adfde227f4b92ce57bc468562f7f7f079a121b8dcd902")
            for (name in firmwareFiles) {
                val entry = apk.getEntry("assets/$name") ?: error("Missing DraStic asset $name.")
                write("assets/drastic-system/$name", apk.getInputStream(entry).use { it.readBytes() })
            }
        }
        ZipFile(arm32Vendor).use { apk ->
            installLibrary(apk, "armeabi-v7a/libdrastic.so", "c06ba3f969e51fafea21b85b8cd5f932abb7be195dc63a386e783c84efb64c3b")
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
        versionCode = 47
        versionName = "1.0.6"
        ndk { abiFilters.addAll(listOf("arm64-v8a", "armeabi-v7a")) }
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
    implementation(libs.androidx.work)
}
