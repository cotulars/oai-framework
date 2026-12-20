import org.jetbrains.kotlin.gradle.dsl.JvmTarget
import org.jetbrains.kotlin.gradle.dsl.KotlinJvmProjectExtension

plugins {
    kotlin("jvm") version "2.4.21" apply false
    kotlin("plugin.serialization") version "2.4.21" apply false
}

val excludedCredentials = listOf("**/.env*", "**/chatgpt.json", "**/chatgpt.lock", "**/.chatgpt-*.tmp")

subprojects {
    group = "dev.sphere-ecosystems"
    version = providers.gradleProperty("sdkVersion").get()
    apply(plugin = "org.jetbrains.kotlin.jvm")
    extensions.configure<KotlinJvmProjectExtension> {
        compilerOptions {
            jvmTarget.set(JvmTarget.JVM_17)
            freeCompilerArgs.add("-Xjdk-release=17")
        }
    }
    extensions.configure<JavaPluginExtension> {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    if (name != "examples") {
        apply(plugin = "java-library")
        apply(plugin = "maven-publish")
        extensions.configure<JavaPluginExtension> {
            withSourcesJar()
            withJavadocJar()
        }
        tasks.withType<Jar>().configureEach {
            exclude(excludedCredentials)
            from(rootProject.file("LICENSE")) { into("META-INF") }
        }
        tasks.named<Jar>("javadocJar") {
            from(rootProject.file("README.md"))
            from(rootProject.file("docs")) { into("docs") }
            from("api") { into("api") }
        }
        val artifact = name
        extensions.configure<PublishingExtension> {
            publications.create<MavenPublication>("sdk") {
                from(components["java"])
                pom {
                    name.set(artifact)
                    description.set(if (artifact == "openai-client")
                        "Kotlin/JVM client for the OpenAI API with SSE and WebSocket sessions"
                        else "Kotlin/JVM agent runner with tools, handoffs, tracing and voice sessions")
                    url.set("https://github.com/cotulars/oai-framework")
                    licenses { license {
                        name.set("MIT License")
                        url.set("https://opensource.org/licenses/MIT")
                    } }
                    developers { developer {
                        id.set("cotulars")
                        name.set("cotulars")
                        url.set("https://github.com/cotulars")
                    } }
                    scm {
                        url.set("https://github.com/cotulars/oai-framework")
                        connection.set("scm:git:https://github.com/cotulars/oai-framework.git")
                        developerConnection.set("scm:git:ssh://git@github.com/cotulars/oai-framework.git")
                    }
                }
            }
            repositories.maven { name = "localBuild"; url = rootProject.layout.buildDirectory.dir("maven").get().asFile.toURI() }
        }
        dependencies {
            "testImplementation"(kotlin("test-junit5"))
            "testRuntimeOnly"("org.junit.platform:junit-platform-launcher")
            "testImplementation"("com.squareup.okhttp3:mockwebserver:5.3.2")
        }
        tasks.withType<Test>().configureEach { useJUnitPlatform() }
    }
}

tasks.register<Zip>("sdkArchive") {
    group = "distribution"
    description = "Package the SDK sources, examples and local Maven repository without credentials."
    dependsOn(":openai-client:publish", ":openai-agents:publish")
    archiveFileName.set("oai-framework-${project(":openai-client").version}.zip")
    destinationDirectory.set(layout.buildDirectory.dir("distributions"))
    into("oai-framework") {
        from(rootDir) {
            include(".gitattributes", ".gitignore", ".github/workflows/*.yml", "LICENSE", "README.md", "*.gradle.kts", "gradle.properties")
            include("gradlew.bat", "gradle/wrapper/*", "docs/*.md", "docs/site/**", "spec/*", "tools/*.py", "tools/requirements.txt")
            for (module in subprojects) {
                include("${module.name}/build.gradle.kts", "${module.name}/api/*.api", "${module.name}/src/**")
            }
            exclude(excludedCredentials)
            exclude("**/.DS_Store")
        }
        from("gradlew") { filePermissions { unix("rwxr-xr-x") } }
        from(layout.buildDirectory.dir("maven")) {
            into("build/maven")
            include("dev/sphere-ecosystems/*/${project(":openai-client").version}/*")
        }
    }
}
