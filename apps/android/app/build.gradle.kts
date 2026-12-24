import java.net.URI
import org.gradle.api.artifacts.component.ModuleComponentIdentifier

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
}

val configuredId = providers.gradleProperty("patchworkApplicationId")
val configuredApi = providers.gradleProperty("patchworkApiBaseUrl")
// The public web app's origin, used for the addresses people share.
val configuredWeb = providers.gradleProperty("patchworkWebOrigin")
configuredId.orNull?.let { require(Regex("[a-zA-Z][a-zA-Z0-9_]*([.][a-zA-Z][a-zA-Z0-9_]*)+").matches(it)) }
configuredApi.orNull?.let { value ->
    val uri = URI(value)
    require(uri.scheme in listOf("http", "https") && uri.host != null && uri.userInfo == null && uri.fragment == null)
}
configuredWeb.orNull?.let { value ->
    val uri = URI(value)
    require(uri.scheme in listOf("http", "https") && uri.host != null && uri.userInfo == null && uri.fragment == null &&
        uri.query == null && uri.path in listOf("", "/"))
}
// The app's settings from the Firebase console, for phone notifications. They ship in every copy of the app, so they
// are not secrets. All or none; without them this build cannot receive notifications and never contacts Google.
val firebaseSettings = listOf("ProjectId", "ApplicationId", "ApiKey", "SenderId").associateWith {
    providers.gradleProperty("patchworkFirebase$it").getOrElse("")
}
require(firebaseSettings.values.all { it.isEmpty() } || firebaseSettings.values.all { Regex("[A-Za-z0-9:_-]+").matches(it) }) {
    "Set all four patchworkFirebase… properties or none."
}
/** The web address whose links may open the app. Without one, an address that cannot exist. */
fun com.android.build.api.dsl.ApplicationBuildType.linksFrom(origin: String) {
    val uri = URI(origin.ifEmpty { "https://patchwork.invalid" })
    manifestPlaceholders["linkScheme"] = uri.scheme
    manifestPlaceholders["linkHost"] = uri.host
}
android {
    namespace = "org.example.patchwork.shell"
    compileSdk = 36
    defaultConfig {
        // Reserved test namespace, not a claim to an owned store identifier.
        applicationId = configuredId.getOrElse("org.example.patchwork.shell")
        minSdk = 29
        targetSdk = 36
        versionCode = 1
        versionName = "0.1.0"
        buildConfigField("String", "FIREBASE_PROJECT_ID", "\"${firebaseSettings.getValue("ProjectId")}\"")
        buildConfigField("String", "FIREBASE_APPLICATION_ID", "\"${firebaseSettings.getValue("ApplicationId")}\"")
        buildConfigField("String", "FIREBASE_API_KEY", "\"${firebaseSettings.getValue("ApiKey")}\"")
        buildConfigField("String", "FIREBASE_SENDER_ID", "\"${firebaseSettings.getValue("SenderId")}\"")
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }
    buildTypes {
        debug {
            isPseudoLocalesEnabled = true
            applicationIdSuffix = ".development"
            buildConfigField("String", "ENVIRONMENT", "\"development\"")
            buildConfigField("String", "API_BASE_URL", "\"${configuredApi.getOrElse("http://10.0.2.2:4000")}\"")
            buildConfigField("String", "WEB_ORIGIN", "\"${configuredWeb.getOrElse("http://10.0.2.2:5173")}\"")
            linksFrom(configuredWeb.getOrElse("http://10.0.2.2:5173"))
            manifestPlaceholders["cleartextAllowed"] = "true"
        }
        create("staging") {
            initWith(getByName("debug"))
            isPseudoLocalesEnabled = false
            applicationIdSuffix = ".staging"
            matchingFallbacks += listOf("debug")
            buildConfigField("String", "ENVIRONMENT", "\"staging\"")
            buildConfigField("String", "API_BASE_URL", "\"${configuredApi.getOrElse("https://staging.patchwork.invalid/api")}\"")
            buildConfigField("String", "WEB_ORIGIN", "\"${configuredWeb.getOrElse("https://staging.patchwork.invalid")}\"")
            linksFrom(configuredWeb.getOrElse("https://staging.patchwork.invalid"))
            manifestPlaceholders["cleartextAllowed"] = "false"
        }
        release {
            buildConfigField("String", "ENVIRONMENT", "\"release\"")
            buildConfigField("String", "API_BASE_URL", "\"${configuredApi.getOrElse("")}\"")
            buildConfigField("String", "WEB_ORIGIN", "\"${configuredWeb.getOrElse("")}\"")
            linksFrom(configuredWeb.getOrElse(""))
            manifestPlaceholders["cleartextAllowed"] = "false"
        }
    }
    buildFeatures { compose = true; buildConfig = true }
    compileOptions { sourceCompatibility = JavaVersion.VERSION_17; targetCompatibility = JavaVersion.VERSION_17 }
    kotlinOptions { jvmTarget = "17" }
    sourceSets.getByName("main").assets.srcDir(layout.buildDirectory.dir("generated/public-geography"))
    // Map styles, their fonts and licenses, shared with the iOS app.
    sourceSets.getByName("main").assets.srcDir(rootProject.file("../../packages/mobile-map/assets"))
    // Interface journeys decode the same server fixtures the unit tests do.
    sourceSets.getByName("androidTest").assets.srcDir(rootProject.file("../../packages/mobile-contracts/fixtures"))
    testOptions.unitTests.all {
        it.systemProperty("patchwork.contracts", rootProject.file("../../packages/mobile-contracts/fixtures").absolutePath)
        it.systemProperty("patchwork.geography", rootProject.file("../../packages/at-lexicons/src").absolutePath)
        val map = rootProject.file("../../packages/mobile-map/assets/map")
        it.inputs.dir(map)
        it.systemProperty("patchwork.map", map.absolutePath)
        // The service and program lists the app copies; a test fails when they differ.
        val services = rootProject.file("../../packages/shared/src/resource-services.ts")
        it.inputs.file(services)
        it.systemProperty("patchwork.services", services.absolutePath)
        // What the release build packages; a test fails when the About screen has no license for one of them.
        val libraries = provider {
            configurations.getByName("releaseRuntimeClasspath").incoming.resolutionResult.allComponents
                .mapNotNull { component -> component.id as? ModuleComponentIdentifier }
                .map { id -> "${id.group}:${id.module}:${id.version}" }.sorted().joinToString(",")
        }
        it.inputs.property("patchwork.libraries", libraries)
        it.jvmArgumentProviders.add(CommandLineArgumentProvider { listOf("-Dpatchwork.libraries=${libraries.get()}") })
    }
}

val bundlePublicGeography by tasks.registering(Copy::class) {
    from(rootProject.file("../../packages/at-lexicons/src")) {
        include("postal-index.json", "county-index.json", "geography-names.json")
    }
    into(layout.buildDirectory.dir("generated/public-geography"))
}
tasks.named("preBuild") { dependsOn(bundlePublicGeography) }

gradle.taskGraph.whenReady {
    if (allTasks.any { it.project == project && it.name.contains("Release") }) {
        require(configuredId.isPresent && !configuredId.get().startsWith("org.example.")) {
            "Release requires an explicitly owned -PpatchworkApplicationId."
        }
        require(configuredApi.isPresent && URI(configuredApi.get()).let {
            it.scheme == "https" && it.host != null && it.userInfo == null
        }) { "Release requires an explicit HTTPS -PpatchworkApiBaseUrl." }
        require(configuredWeb.isPresent && URI(configuredWeb.get()).scheme == "https") {
            "Release requires an explicit HTTPS -PpatchworkWebOrigin."
        }
    }
}

dependencies {
    val composeBom = platform("androidx.compose:compose-bom:2024.12.01")
    implementation(composeBom)
    androidTestImplementation(composeBom)
    implementation("androidx.activity:activity-compose:1.9.3")
    implementation("androidx.appcompat:appcompat:1.7.1")
    implementation("androidx.lifecycle:lifecycle-viewmodel-compose:2.8.3")
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    // Phone notifications. README.md, "Notifications and links", says what it adds and what it sends to Google.
    implementation("com.google.firebase:firebase-messaging:26.0.3")
    // Checked against gradle/verification-metadata.xml. Its version and checksum change together.
    implementation("io.github.webrtc-sdk:android-prefixed-stripped:150.7871.10")
    // The OpenGL ES build: the default one needs Vulkan. See docs/architecture/adr/0006-native-map-rendering.md.
    implementation("org.maplibre.gl:android-sdk-opengl:13.8.1")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.material:material-icons-core")
    implementation("androidx.compose.ui:ui-tooling-preview")
    debugImplementation("androidx.compose.ui:ui-tooling")
    debugImplementation("androidx.compose.ui:ui-test-manifest")
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20240303")
    testImplementation("com.squareup.okhttp3:mockwebserver:4.12.0")
    androidTestImplementation("androidx.test.ext:junit:1.2.1")
    androidTestImplementation("androidx.test:runner:1.6.2")
    androidTestImplementation("androidx.compose.ui:ui-test-junit4")
    androidTestImplementation("com.squareup.okhttp3:mockwebserver:4.12.0")
}
