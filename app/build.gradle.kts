import java.awt.RenderingHints
import java.awt.image.BufferedImage
import javax.imageio.ImageIO

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.autoclick.app"
    compileSdk = 34

    defaultConfig {
        applicationId = "com.autoclick.app"
        minSdk = 29
        targetSdk = 34
        versionCode = 1
        versionName = "0.1"
    }

    buildTypes {
        release {
            isMinifyEnabled = false
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions {
        jvmTarget = "17"
    }
}

dependencies {
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.8.1")
    implementation("com.google.mlkit:text-recognition:16.0.0")

    testImplementation("junit:junit:4.13.2")
}

// ---- icons: Icons/*.png (1024 px) -> density-sized drawables named ic_* ----
val iconNames = listOf(
    "play", "stop", "record", "camera", "setting", "move", "false", "add", "add_file", "save",
    "folder", "modify-rename", "delete", "show", "image_file", "schedule", "terminal", "switch",
    "pin", "fit", "list"
)
val iconSource = rootProject.file("Icons")
val iconOutput = layout.buildDirectory.dir("generated/res/icons").get().asFile

fun shrink(source: BufferedImage, size: Int): BufferedImage {
    var current = source
    var width = source.width
    // halve step by step: one big jump would look jagged
    do {
        width = maxOf(size, width / 2)
        val next = BufferedImage(width, width, BufferedImage.TYPE_INT_ARGB_PRE)
        val g = next.createGraphics()
        g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BICUBIC)
        g.drawImage(current, 0, 0, width, width, null)
        g.dispose()
        current = next
    } while (width > size)
    return current
}

val generateIcons = tasks.register("generateIcons") {
    inputs.files(fileTree(iconSource) { include("*.png") })
    outputs.dir(iconOutput)
    doLast {
        iconOutput.deleteRecursively()
        val sizes = mapOf("mdpi" to 28, "hdpi" to 42, "xhdpi" to 56, "xxhdpi" to 84, "xxxhdpi" to 112)
        for (name in iconNames) {
            val file = iconSource.resolve("$name.png")
            if (!file.exists()) {
                logger.warn("icon missing: Icons/$name.png")
                continue
            }
            val image = ImageIO.read(file) ?: error("cannot read $file")
            // "modify-rename" becomes ic_modify_rename
            val resource = "ic_" + name.replace('-', '_') + ".png"
            for ((density, size) in sizes) {
                val dir = iconOutput.resolve("drawable-$density").apply { mkdirs() }
                ImageIO.write(shrink(image, size), "png", dir.resolve(resource))
            }
        }
    }
}

android.sourceSets.getByName("main").res.srcDir(iconOutput)
tasks.named("preBuild") { dependsOn(generateIcons) }

// print the assertion message of a failed test in the CI log
tasks.withType<Test>().configureEach {
    testLogging { exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL }
}
