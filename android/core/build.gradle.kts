plugins {
    id("org.jetbrains.kotlin.jvm")
    id("org.jetbrains.kotlin.plugin.serialization")
}

// Bytecode level only, so any JDK from 17 up (Android Studio's own included) can build it.
kotlin { compilerOptions { jvmTarget = org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17 } }
java { sourceCompatibility = JavaVersion.VERSION_17; targetCompatibility = JavaVersion.VERSION_17 }

dependencies {
    api("org.jetbrains.kotlinx:kotlinx-serialization-json:1.11.0")
    testImplementation(kotlin("test"))
}

tasks.test {
    useJUnitPlatform()
    // Shared with the web app's tests (test/unit.test.js, test/app.test.js).
    val fixtures = rootDir.resolve("../test/fixtures/watch")
    inputs.dir(fixtures)
    systemProperty("fixtures", fixtures.path)
}
