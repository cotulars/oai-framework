"""Compile user-facing Kotlin snippets against packaged artifacts. No example requests are executed."""
import argparse
import csv
from html import unescape
from pathlib import Path
import re
import subprocess
from tempfile import TemporaryDirectory
from textwrap import indent

ROOT = Path(__file__).resolve().parents[1]
KOTLIN = re.search(r'kotlin\("jvm"\) version "([^"]+)"', (ROOT / "build.gradle.kts").read_text())[1]
BLOCK = re.compile(r'<pre><code class="language-kotlin">(.*?)</code></pre>', re.S)


def consumer(project, version, central):
    (project / "settings.gradle.kts").write_text('''pluginManagement { repositories { mavenCentral(); gradlePluginPortal() } }
rootProject.name = "sdk-docs-check"
''')
    local = "" if central else '''
    exclusiveContent {
        forRepository { maven { url = uri("../maven") } }
        filter { includeGroup("dev.sphere-ecosystems") }
    }'''
    (project / "build.gradle.kts").write_text(f'''plugins {{
    kotlin("jvm") version "{KOTLIN}"
    kotlin("plugin.serialization") version "{KOTLIN}"
    application
}}
application {{ mainClass.set("check.CheckKt") }}
repositories {{{local}
    mavenCentral()
}}
dependencies {{
    implementation("dev.sphere-ecosystems:openai-agents:{version}")
}}
''')
    (project / "gradle.properties").write_text((ROOT / "gradle.properties").read_text())
    sources = project / "src/main/kotlin"
    sources.mkdir(parents=True)
    (sources / "Check.kt").write_text('''package check

import dev.oai.agents.Tracing
import dev.oai.client.OpenAIClient
import dev.oai.client.bufferedAudioInput
import dev.oai.client.chatgpt.ChatGPTWebLogin
import java.net.URI

fun main() {
    check(Tracing.disabled().processors.isEmpty())
    check(bufferedAudioInput("clip", "test").json.toString().contains("content_part_buffer_reference"))
    OpenAIClient(apiKey = "", baseUrl = "https://api.openai.com/v1").use { it.decisions }
    val callback = URI.create("https://example.org/callback")
    ChatGPTWebLogin.publicClient("oaiapp_example", callback).use { login ->
        check(login.begin("offline").authorizationUri.host == "auth.openai.com")
    }
    Class.forName("com.nimbusds.jwt.SignedJWT")
    println("Runtime classpath and local SDK initialization verified")
}
''')
    return sources


def guides(sources):
    count = 0
    for page in [ROOT / "README.md", *sorted((ROOT / "docs/site").glob("*.md"))]:
        for number, block in enumerate(re.findall(r"```kotlin\n(.*?)\n```", page.read_text(), re.S)):
            if block.startswith("repositories {"):
                continue
            name = f"{page.stem}{number}"
            (sources / f"{name}.kt").write_text(f"package docs.{name}\n\n{block}\n")
            count += 1
    return count


def reference(sources, site, family):
    entries = 0
    for html in sorted(site.glob(f"{family}-*.html")):
        blocks = [unescape(s) for s in BLOCK.findall(html.read_text())]
        name = html.stem.replace("-", "_")
        if family == "api":
            # Each operation has a call block and a signatures block, preceded by the shared setup.
            setup, examples = blocks[0], blocks[1::2]
            parameters = "client: OpenAIClient"
        else:
            setup = "import dev.oai.client.models.*\nimport kotlinx.serialization.json.*"
            examples = blocks[::2]
            parameters = "payload: JsonElement"
        declarations = [f'@file:Suppress("UNUSED_VARIABLE", "DEPRECATION")\npackage docs.{name}', setup]
        for i, block in enumerate(examples):
            declarations.append(f"suspend fun example{i}({parameters}) {{\n{indent(block, '    ')}\n}}")
        (sources / f"{name}.kt").write_text("\n\n".join(declarations) + "\n")
        entries += len(examples)
    return entries


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--site", type=Path, default=ROOT / "build/docs-site")
    parser.add_argument("--central", action="store_true", help="Resolve both SDK modules from Maven Central")
    args = parser.parse_args()
    version = re.search(r'class="version">v(\d+\.\d+\.\d+)<', (args.site / "index.html").read_text())[1]
    with TemporaryDirectory(prefix="consumer-", dir=ROOT / "build") as tmp:
        project = Path(tmp)
        sources = consumer(project, version, args.central)
        snippets = guides(sources)
        api = reference(sources, args.site, "api")
        models = reference(sources, args.site, "models")
        with (ROOT / "spec/operations.tsv").open() as table:
            if api != len(list(csv.DictReader(table, delimiter="\t"))):
                raise ValueError("Unexpected number of HTTP examples")
        if not snippets or not models or f"{models:,} generated" not in (args.site / "models.html").read_text():
            raise ValueError("Missing guide or model examples")
        print(f"Checking {snippets} guide snippets, {api} calls and {models} model examples against {version}", flush=True)
        subprocess.run([str(ROOT / "gradlew"), "-p", str(project), "run", "--console=plain"], check=True)


if __name__ == "__main__":
    main()
