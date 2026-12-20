plugins { kotlin("jvm"); kotlin("plugin.serialization"); `java-library` }
dependencies {
    api("org.jetbrains.kotlinx:kotlinx-serialization-json:1.11.0")
    api("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.11.0")
    implementation("io.ktor:ktor-client-okhttp:3.5.2")
    implementation("com.squareup.okhttp3:okhttp:5.3.2")
    implementation("com.nimbusds:nimbus-jose-jwt:10.11.1")
}
tasks.test {
    inputs.files(rootProject.file("spec/operations.tsv"), rootProject.file("spec/python.json"),
        rootProject.file("spec/openapi.json"))
}
kotlin { @OptIn(org.jetbrains.kotlin.gradle.dsl.abi.ExperimentalAbiValidation::class) abiValidation() }

