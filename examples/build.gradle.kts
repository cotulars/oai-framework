plugins { kotlin("jvm"); application }
dependencies { implementation(project(":openai-agents")) }
application { mainClass.set("dev.oai.examples.TextKt") }
for ((task, entry) in mapOf("voice" to "Voice", "smoke" to "Smoke")) {
    tasks.register<JavaExec>(task) {
        group = "application"
        description = "Calls OpenAI API (billable). Requires OPENAI_API_KEY."
        classpath = sourceSets.main.get().runtimeClasspath
        mainClass.set("dev.oai.examples.${entry}Kt")
        standardInput = System.`in`
    }
}
