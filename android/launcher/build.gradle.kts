import java.security.MessageDigest
import java.util.Properties
import java.util.zip.ZipFile

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.hilt.android)
    alias(libs.plugins.ksp)
}

val vendorApk = providers.gradleProperty("legendDrasticApk").map { file(it) }
val vendorArm32Apk = providers.gradleProperty("legendDrasticArm32Apk").map { file(it) }
val melonApk = providers.gradleProperty("legendMelonApk").map { file(it) }
val melonFiles = layout.buildDirectory.dir("generated/melonds")
val prepareMelon = tasks.register("prepareMelon") {
    inputs.file(melonApk).optional()
    outputs.dir(melonFiles)
    doLast {
        val priorRelease = melonApk.orNull ?: error("Pass -PlegendMelonApk=<launcher v1.0.2 Android APK>.")
        val sha256 = MessageDigest.getInstance("SHA-256")
        priorRelease.inputStream().buffered().use { input ->
            val buffer = ByteArray(65536)
            while (true) {
                val count = input.read(buffer)
                if (count < 0) break
                sha256.update(buffer, 0, count)
            }
        }
        require(sha256.digest().joinToString("") { "%02x".format(it.toInt() and 0xff) } ==
                "065914e0b5605b6bcb73afa7ebeaa86a2fefbcf3e0d5fc3f69e40a7d116a9051") {
            "Unexpected melonDS source APK. Use the launcher Android v1.0.2 release."
        }
        ZipFile(priorRelease).use { apk ->
            for (abi in listOf("arm64-v8a", "armeabi-v7a")) {
                val name = "$abi/libmelonDS-android-frontend.so"
                val entry = apk.getEntry("lib/$name") ?: error("Missing melonDS library for $abi.")
                val target = melonFiles.get().file(name).asFile
                target.parentFile.mkdirs()
                apk.getInputStream(entry).use { input -> target.outputStream().use { input.copyTo(it) } }
            }
        }
    }
}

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
        // An already prepared dual-core release contains the patched native runtime.
        // Reuse only the pinned build, without applying the ARM64 timing patch twice.
        val priorHash = MessageDigest.getInstance("SHA-256").digest(vendor.readBytes())
            .joinToString("") { "%02x".format(it.toInt() and 0xff) }
        if (priorHash == "8ab3ec7ec9299c64a8f8bc57364c622b4483edc7e327cfb30be62cb4130a33ac") {
            ZipFile(vendor).use { prior ->
                fun copyEntry(src: String, dst: String) {
                    prior.getInputStream(requireNotNull(prior.getEntry(src))).use { write(dst, it.readBytes()) }
                }
                for (name in firmwareFiles) copyEntry("assets/drastic-system/$name", "assets/drastic-system/$name")
                for (path in listOf("arm64-v8a/libdrastic_arm64.so", "armeabi-v7a/libdrastic.so"))
                    copyEntry("lib/$path", "jniLibs/$path")
            }
            return@doLast
        }
        fun installLibrary(apk: ZipFile, path: String, expected: String) {
            val library = apk.getEntry("lib/$path")
                ?: error("Missing lib/$path. Supply the matching input with -PlegendDrasticApk and -PlegendDrasticArm32Apk.")
            val binary = apk.getInputStream(library).use { it.readBytes() }
            val digest = MessageDigest.getInstance("SHA-256").digest(binary)
                .joinToString("") { "%02x".format(it.toInt() and 0xff) }
            require(digest == expected) { "Unexpected DraStic r2.6.0.4a binary for $path." }
            if (path == "arm64-v8a/libdrastic_arm64.so") {
                // DraStic r2.6.0.4a forces six skipped frames at 2x/3x in both timing branches.
                // Keep the native limiter and render every frame the device can produce.
                val skipSix = byteArrayOf(0xd9.toByte(), 0x00, 0x80.toByte(), 0x52) // MOV W25, #6
                for (offset in intArrayOf(0x1b878, 0x1ba28)) {
                    require(binary.copyOfRange(offset, offset + skipSix.size).contentEquals(skipSix)) {
                        "Unexpected DraStic ARM64 fast-forward opcode at hex offset " + offset.toString(16)
                    }
                    binary[offset] = 0x19 // MOV W25, #0
                }
            }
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
tasks.named("preBuild").configure { dependsOn(prepareDraStic, prepareMelon) }

val signing = Properties().apply {
    rootProject.file("local.properties").takeIf { it.isFile }?.inputStream()?.use { load(it) }
}

android {
    namespace = "me.magnum.melonds.launcher"
    compileSdk = AppConfig.compileSdkVersion
    defaultConfig {
        applicationId = "com.legendblack2.app"
        minSdk = AppConfig.minSdkVersion
        targetSdk = AppConfig.targetSdkVersion
        versionCode = 54
        versionName = "1.0.13"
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
        jniLibs.directories.add(melonFiles.get().asFile.absolutePath)
        jniLibs.directories.add(embeddedFiles.get().dir("jniLibs").asFile.absolutePath)
        assets.directories.add(rootProject.file("../assets/languages").absolutePath)
        assets.directories.add(embeddedFiles.get().dir("assets").asFile.absolutePath)
    }
    packaging.jniLibs.useLegacyPackaging = true
}

dependencies {
    implementation(projects.app)
    implementation(libs.androidx.hilt.work)
    implementation(libs.hilt)
    ksp(libs.hilt.compiler.android)
    implementation(libs.androidx.activity)
    implementation(libs.androidx.appcompat)
    implementation(libs.androidx.core)
    implementation(libs.androidx.preference)
    implementation(libs.androidx.work)
}
