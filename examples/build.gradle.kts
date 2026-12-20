plugins { kotlin("jvm"); application }
dependencies { implementation(project(":openai-agents")) }
application { mainClass.set("dev.oai.examples.TextKt") }
tasks.register<JavaExec>("chatgpt") {
    group = "application"
    description = "Sign in with ChatGPT and optionally send a prompt using the selected account's plan."
    classpath = sourceSets.main.get().runtimeClasspath
    mainClass.set("dev.oai.examples.ChatGPTKt")
    standardInput = System.`in`
}
for ((task, entry) in mapOf("voice" to "Voice", "smoke" to "Smoke")) {
    tasks.register<JavaExec>(task) {
        group = "application"
        description = "Calls OpenAI API (billable). Requires OPENAI_API_KEY."
        classpath = sourceSets.main.get().runtimeClasspath
        mainClass.set("dev.oai.examples.${entry}Kt")
        standardInput = System.`in`
    }
}
