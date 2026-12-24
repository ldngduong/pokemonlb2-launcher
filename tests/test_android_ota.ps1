param(
    [Parameter(Mandatory)] [string] $Base,
    [Parameter(Mandatory)] [string] $Target,
    [Parameter(Mandatory)] [string] $Folder,
    [Parameter(Mandatory)] [string] $JsonJar,
    [string] $Java = "java"
)
$ErrorActionPreference = "Stop"
$src = "android/launcher/src/main/java/me/magnum/melonds/legend"
$legacy = git show "4cb10bd258720ccb33b9a884bf67790c64a47f17:$src/ReleaseClient.kt"
if ($LASTEXITCODE) { throw "Fetch launcher history including 1.0.9" }
$legacy.Replace("package me.magnum.melonds.legend","package legacy") | Set-Content "$Folder/Legacy.kt" -Encoding utf8
@"
package android.os
object Build {
    object VERSION { const val SDK_INT = 34 }
    object VERSION_CODES { const val N = 24 }
}
"@ | Set-Content "$Folder/Build.kt" -Encoding utf8
$libs = Get-ChildItem "$env:USERPROFILE/.gradle/caches/modules-2/files-2.1" -Recurse -Filter *.jar |
    Where-Object Name -Match '^(kotlin-compiler-embeddable-2.4.10|kotlin-stdlib-2.4.10|kotlin-script-runtime-2.4.10|kotlin-reflect-2.4.0|annotations-13|kotlinx-coroutines-core-jvm-1.11.0)'
$cp = ($libs.FullName -join ";") + ";$JsonJar"
& $Java -cp $cp org.jetbrains.kotlin.cli.jvm.K2JVMCompiler -no-stdlib -no-reflect -cp $cp -d "$Folder/ota-tests.jar" "$src/ReleaseClient.kt" "$src/RomDelta.kt" "$src/Translation.kt" "$Folder/Legacy.kt" "$Folder/Build.kt" tests/Compatibility.kt tests/DeltaQA.kt
if ($LASTEXITCODE) { throw "Kotlin compilation failed" }
foreach ($case in "CompatibilityKt","DeltaQAKt") {
    & $Java -Xmx48m -cp "$cp;$Folder/ota-tests.jar" "me.magnum.melonds.legend.$case" $Base $Target $Folder
    if ($LASTEXITCODE) { throw "$case failed" }
}
