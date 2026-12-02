import com.android.build.api.artifact.SingleArtifact
import org.gradle.api.DefaultTask
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.file.RegularFileProperty
import org.gradle.api.tasks.InputDirectory
import org.gradle.api.tasks.OutputFile
import org.gradle.api.tasks.TaskAction
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

plugins {
    alias(libs.plugins.android.application)
}

android {
    namespace = "com.usbmirror.server"
    compileSdk = 37

    defaultConfig {
        applicationId = "com.usbmirror.server"
        minSdk = 26
        targetSdk = 36
        versionCode = 1
        versionName = "1.0"
    }

    buildTypes {
        release {
            isMinifyEnabled = false
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_11
        targetCompatibility = JavaVersion.VERSION_11
    }
}

abstract class PackageServerJarTask : DefaultTask() {
    @get:InputDirectory
    abstract val apkDir: DirectoryProperty

    @get:OutputFile
    abstract val outputJar: RegularFileProperty

    @TaskAction
    fun extractDex() {
        val apkFile = apkDir.get().asFile.walkTopDown().firstOrNull { it.extension == "apk" }
            ?: error("No APK found in ${apkDir.get().asFile}")
        val outFile = outputJar.get().asFile
        outFile.parentFile.mkdirs()
        ZipInputStream(apkFile.inputStream().buffered()).use { zin ->
            ZipOutputStream(outFile.outputStream().buffered()).use { zout ->
                var entry = zin.nextEntry
                while (entry != null) {
                    if (entry.name.startsWith("classes") && entry.name.endsWith(".dex")) {
                        zout.putNextEntry(ZipEntry(entry.name))
                        zin.copyTo(zout)
                        zout.closeEntry()
                    }
                    entry = zin.nextEntry
                }
            }
        }
    }
}

val mirrorServerJar by configurations.creating {
    isCanBeConsumed = true
    isCanBeResolved = false
}

androidComponents {
    onVariants(selector().withBuildType("debug")) { variant ->
        val packageTask = tasks.register<PackageServerJarTask>("packageMirrorServerJar") {
            apkDir.set(variant.artifacts.get(SingleArtifact.APK))
            outputJar.set(layout.buildDirectory.file("outputs/mirror-server/mirror-server.jar"))
        }
        artifacts.add(mirrorServerJar.name, packageTask.flatMap { it.outputJar }) {
            builtBy(packageTask)
        }
    }
}
