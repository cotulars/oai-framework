plugins { kotlin("jvm"); kotlin("plugin.serialization"); `java-library` }
dependencies {
    api(project(":openai-client"))
    api("io.modelcontextprotocol:kotlin-sdk-client:0.16.0")
    implementation("io.ktor:ktor-client-okhttp:3.5.2")
    testRuntimeOnly("org.xerial:sqlite-jdbc:3.51.3.0")
}
kotlin { @OptIn(org.jetbrains.kotlin.gradle.dsl.abi.ExperimentalAbiValidation::class) abiValidation() }
