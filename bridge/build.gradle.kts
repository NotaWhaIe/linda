plugins { alias(libs.plugins.android.application) }

val shared = layout.buildDirectory.dir("generated/bridge").get().asFile
val prepareBridge = tasks.register<Sync>("prepareBridge") {
    into(shared)
    from("../app/src/main/java/com/skycatslab/angelika/WifiTls.kt") { into("java") }
    val pin = providers.gradleProperty("bridgeClientCert")
    if (pin.isPresent) from(pin.get()) { into("assets"); rename { "client.der" } }
}

android {
    namespace = "com.skycatslab.bridge"
    compileSdk = 37
    defaultConfig {
        applicationId = "com.skycatslab.bridge"
        minSdk = 29
        targetSdk = 29
        versionCode = 1
        versionName = "1.0"
    }
    sourceSets.getByName("main") {
        kotlin.srcDir(shared.resolve("java"))
        assets.srcDir(shared.resolve("assets"))
    }
    buildTypes.getByName("release") { signingConfig = signingConfigs.getByName("debug") }
}
tasks.named("preBuild") { dependsOn(prepareBridge) }
