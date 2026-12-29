import java.util.Properties
import java.util.zip.ZipFile

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
    id("com.google.devtools.ksp")
}

val keystorePropsFile = rootProject.file("keystore.properties")
val keystoreProps = Properties().apply {
    if (keystorePropsFile.exists()) keystorePropsFile.inputStream().use { load(it) }
}

android {
    sourceSets.getByName("test") {
        resources.srcDir(layout.buildDirectory.dir("generated/pdfbox-test-assets"))
    }
    namespace = "com.lokesh.tally"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.lokesh.tally"
        minSdk = 26
        targetSdk = 35
        versionCode = 1
        versionName = "1.0.0"
    }

    signingConfigs {
        create("release") {
            val sf = keystoreProps.getProperty("storeFile")
            if (!sf.isNullOrBlank() && rootProject.file(sf).exists()) {
                storeFile = rootProject.file(sf)
                storePassword = keystoreProps.getProperty("storePassword")
                keyAlias = keystoreProps.getProperty("keyAlias")
                keyPassword = keystoreProps.getProperty("keyPassword")
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            val releaseSigning = signingConfigs.getByName("release")
            signingConfig = if (releaseSigning.storeFile != null) releaseSigning else signingConfigs.getByName("debug")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
    buildFeatures { compose = true }
    dependenciesInfo {
        includeInApk = false
        includeInBundle = false
    }
    androidResources {
        // INVARIANT (DO NOT REMOVE — keeps release APK at ~3.53 MB instead of >10 MB):
        // Trim unused East Asian CJK CMap tables (~1.1 MB) while keeping Identity-H/V, glyphlist.txt, AFM & TTF fonts
        // required by PdfBox-Android for Indian Bank & Credit Card PDF statements.
        ignoreAssetsPattern = "!.svn:!.git:!.ds_store:!*.scc:.*:!CVS:!thumbs.db:!picasa.ini:!*~:UniCNS-*:UniGB-*:UniJIS-*:UniKS-*:Adobe-CNS*:Adobe-GB*:Adobe-Japan*:Adobe-Korea*:GBK*:KSC*:HKscs*:ETen*:CNS-*:Ext-RKSJ*:Add-RKSJ*"
    }
    packaging {
        resources {
            excludes += listOf(
                "org/bouncycastle/pqc/**",
                "org/bouncycastle/x509/**",
                "META-INF/versions/**",
            )
        }
    }
    testOptions {
        unitTests.isReturnDefaultValues = true
    }
}

ksp {
    arg("room.schemaLocation", "$projectDir/schemas")
    arg("room.incremental", "true")
    arg("room.generateKotlin", "true")
}

tasks.matching { it.name == "kspReleaseKotlin" }.configureEach {
    mustRunAfter("kspDebugKotlin")
}

// Expose PdfBox-Android's bundled AAR assets on the JVM unit-test classpath (already packaged automatically in APKs)
val pdfboxTestAssetsDir = layout.buildDirectory.dir("generated/pdfbox-test-assets")
val extractPdfBoxTestAssets by tasks.registering {
    outputs.dir(pdfboxTestAssetsDir)
    doLast {
        val out = pdfboxTestAssetsDir.get().asFile
        out.mkdirs()
        val aar = configurations.getByName("debugRuntimeClasspath")
            .resolvedConfiguration.resolvedArtifacts
            .firstOrNull { it.name == "pdfbox-android" }?.file
        if (aar != null && aar.exists()) {
            ZipFile(aar).use { zf ->
                zf.entries().asSequence()
                    .filter { !it.isDirectory && it.name.startsWith("assets/com/tom_roush/") }
                    .forEach { entry ->
                        val rel = entry.name.removePrefix("assets/")
                        val target = File(out, rel)
                        target.parentFile?.mkdirs()
                        zf.getInputStream(entry).use { inp -> target.outputStream().use { inp.copyTo(it) } }
                    }
            }
        }
    }
}
tasks.withType<Test>().configureEach {
    dependsOn(extractPdfBoxTestAssets)
}
tasks.matching { it.name == "processDebugUnitTestJavaRes" || it.name == "processReleaseUnitTestJavaRes" }.configureEach {
    dependsOn(extractPdfBoxTestAssets)
}

dependencies {
    val composeBom = platform("androidx.compose:compose-bom:2024.12.01")
    implementation(composeBom)
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.ui:ui-graphics")
    implementation("androidx.compose.foundation:foundation")
    implementation("androidx.compose.animation:animation")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.material:material-icons-extended")
    debugImplementation("androidx.compose.ui:ui-tooling")

    implementation("androidx.core:core-ktx:1.15.0")
    implementation("androidx.activity:activity-compose:1.9.3")
    implementation("androidx.lifecycle:lifecycle-viewmodel-compose:2.8.7")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.8.7")

    implementation("androidx.room:room-runtime:2.6.1")
    implementation("androidx.room:room-ktx:2.6.1")
    ksp("androidx.room:room-compiler:2.6.1")

    implementation("androidx.datastore:datastore-preferences:1.1.1")
    implementation("sh.calvin.reorderable:reorderable:2.4.3")
    implementation("com.tom-roush:pdfbox-android:2.0.27.0")

    testImplementation("junit:junit:4.13.2")
}
