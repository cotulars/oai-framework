"""Build the English SDK website from guides, SDK sources and compatibility fixtures."""

import argparse
from collections import defaultdict
import csv
from html import escape
from html.parser import HTMLParser
import json
from pathlib import Path
import re
import shutil
from textwrap import dedent
from urllib.parse import urlsplit

from markdown_it import MarkdownIt

from resources import ROOT, SPEC, camel, methods, operations


SOURCE = ROOT / "docs/site"
GITHUB = "https://github.com/cotulars/oai-framework"
MARKDOWN = MarkdownIt("commonmark").enable("table")
GUIDES = {
    "index": "Overview",
    "start": "Quickstart",
    "chatgpt": "Sign in with ChatGPT",
    "updates": "API updates",
    "http": "HTTP client",
    "agents": "Agents",
    "integrations": "MCP and tracing",
    "voice": "WebSockets and voice",
    "project": "Project and releases",
}
REFERENCES = {
    "api": "API operations",
    "helpers": "SDK helpers",
    "capabilities": "Agent capabilities",
    "models": "Data models",
}


def registry(name):
    with (ROOT / f"spec/{name}.tsv").open() as table:
        return list(csv.DictReader(table, delimiter="\t"))


def slug(text):
    return re.sub(r"[^a-z0-9-]+", "-", text.lower()).strip("-")


def code(text, language="kotlin"):
    return f'<pre><code class="language-{language}">{escape(text)}</code></pre>'


def kotlin_string(value):
    return json.dumps(value, ensure_ascii=False).replace("$", r"\$")


def request_example(row, route, signature, action=None):
    """Render the same wire inputs used by ResourceParityTest as a public SDK call."""
    args = [kotlin_string("sample_" + name) for name in re.findall(r"{(\w+)}", row["path"])]
    body = route.get("body", {})
    kotlin = row["kotlin"] if action is None else row["kotlin"].rsplit(".", 1)[0] + "." + action
    variable = action or "result"
    if "sdp: String" in signature:
        args.append("sdp = " + kotlin_string(body))
    elif "body: JsonObject" in signature:
        if isinstance(body, str):
            body = {"sdp": body}
        args.append("body = jsonObject(" + kotlin_string(json.dumps(body, separators=(",", ":"), ensure_ascii=False)) + ")")
    if route.get("parts"):
        parts = []
        for name, filename, media, content in route["parts"]:
            fields = [kotlin_string(name), kotlin_string(filename),
                      kotlin_string(content) + ".encodeToByteArray()", kotlin_string(media)]
            parts.append("FilePart(" + ", ".join(fields) + ")")
        args.append("files = listOf(" + ", ".join(parts) + ")")
    query = {k: v for k, v in route.get("query", {}).items() if k != "beta"}
    if query:
        args.append("query = jsonObject(" + kotlin_string(json.dumps(query, ensure_ascii=False)) + ")")
    call = "client." + kotlin + "("
    return f"val {variable} = " + (call + "\n    " + ",\n    ".join(args) + ",\n)" if args else call + ")")


def example_sections(refs, test_files):
    sections = []
    for example in refs.split(","):
        cls, function = example.split(".")
        path = test_files[cls]
        text = path.read_text()
        start = re.search(rf"(?m)^    (?:@Test\s+)?fun {re.escape(function)}\(", text)
        if not start:
            raise ValueError(f"Example not found: {example}")
        end = re.search(r"(?m)^    }", text[start.start():])
        if not end:
            raise ValueError(f"Example has no closing brace: {example}")
        snippet = text[start.start():start.start() + end.end()]
        number = text.count("\n", 0, start.start()) + 1
        url = f"{GITHUB}/blob/release/{path.relative_to(ROOT)}#L{number}"
        sections.append(f'<details><summary>{escape(example)}</summary>'
                        '<p>This test uses local fixtures. Open its source for imports and supporting code.</p>'
                        f'<p><a href="{url}">View complete example on GitHub</a></p>'
                        + code(dedent(snippet)) + '</details>')
    return "".join(sections)


class PageLinks(HTMLParser):
    def __init__(self):
        super().__init__()
        self.ids = set()
        self.links = []

    def handle_starttag(self, tag, attrs):
        attributes = dict(attrs)
        if "id" in attributes:
            anchor = attributes["id"]
            if anchor in self.ids:
                raise ValueError(f"Duplicate HTML anchor: {anchor}")
            self.ids.add(anchor)
        self.links.extend(attributes[key] for key in ("href", "src") if key in attributes)


def validate_links(output, search_index):
    pages = {}
    for file in output.glob("*.html"):
        parser = PageLinks()
        parser.feed(file.read_text(encoding="utf-8"))
        pages[file.name] = parser
    links = [(page, url) for page, parser in pages.items() for url in parser.links]
    links.extend(("index.html", entry["url"]) for entry in search_index)
    for page, url in links:
        target = urlsplit(url)
        if target.scheme or target.netloc:
            continue
        name = target.path or page
        if name.endswith("maven-metadata.xml"):
            # The Pages workflow supplies Maven metadata before overlaying the HTML.
            continue
        if not (output / name).is_file() or (target.fragment and target.fragment not in pages[name].ids):
            raise ValueError(f"Broken link in {page}: {url}")


class Website:
    def __init__(self, output, version):
        self.output = output
        self.version = version
        self.search_index = []

    def index(self, label, url, section, keywords=""):
        self.search_index.append({"label": label, "url": url, "section": section, "keywords": keywords})

    def page(self, name, title, body, active=None):
        def links(items):
            return "".join(
                f'<a href="{key}.html"{" aria-current=page" if key == (active or name) else ""}>{label}</a>'
                for key, label in items.items()
            )

        output = f"""<!doctype html>
<html lang="en">
<head>
<meta charset="utf-8"><meta name="viewport" content="width=device-width, initial-scale=1">
<title>{escape(title)} · OpenAI SDK for Kotlin/JVM</title>
<link rel="icon" href="assets/favicon.svg" type="image/svg+xml">
<link rel="stylesheet" href="assets/site.css">
<script defer src="assets/search.js"></script><script defer src="assets/site.js"></script>
</head>
<body>
<a class="skip" href="#main">Skip to content</a>
<header class="top"><a class="brand" href="index.html">OpenAI SDK <span>for Kotlin/JVM</span></a>
<span class="version">v{escape(self.version)}</span><a href="{GITHUB}">GitHub ↗</a></header>
<div class="layout">
<aside><nav aria-label="Documentation"><p>Guides</p>{links(GUIDES)}<p>Reference</p>{links(REFERENCES)}</nav></aside>
<main id="main">
<div class="search" role="search" hidden>
<label for="search">Find a guide, operation or type</label>
<input id="search" type="search" autocomplete="off" placeholder="Try responses.create or Runner">
<div id="results" aria-live="polite"></div>
</div>
{body}
<footer><a href="{GITHUB}/blob/release/LICENSE">MIT license</a> · Independent Kotlin/JVM library</footer>
</main>
</div>
</body>
</html>
"""
        (self.output / f"{name}.html").write_text(output, encoding="utf-8")

    def guides(self):
        for name, title in GUIDES.items():
            markdown = (SOURCE / f"{name}.md").read_text()
            markdown = re.sub(r"(dev\.sphere-ecosystems:openai-(?:client|agents):)\d+\.\d+\.\d+",
                              lambda match: match[1] + self.version, markdown)
            tokens = MARKDOWN.parse(markdown)
            self.index(title, f"{name}.html", "Guide")
            for i, token in enumerate(tokens):
                if token.type != "heading_open" or token.tag == "h1":
                    continue
                label = tokens[i + 1].content.replace("`", "")
                anchor = slug(label)
                token.attrSet("id", anchor)
                self.index(label, f"{name}.html#{anchor}", title)
            self.page(name, title, MARKDOWN.renderer.render(tokens, MARKDOWN.options, {}))

    def operations(self):
        routes = operations()
        by_method = {".".join(map(camel, name.split("."))): (name, route) for name, route in routes.items()}
        families = defaultdict(list)
        rows = registry("operations")
        for row in rows:
            kotlin = row["kotlin"]
            name, route = by_method[kotlin]
            source = "\n".join(methods(name, route))
            signatures = list(dict.fromkeys(re.findall(r"(?m)^    ((?:suspend )?fun .+?) =$", source)))
            method_name = kotlin.rsplit(".", 1)[-1]
            prefix = f"fun {method_name}("
            signature = next(sig for sig in signatures if prefix in sig)
            family = kotlin.split(".")[0]
            resource_page = f"api-{slug(family)}"
            anchor = slug(kotlin)
            self.index(kotlin, f"{resource_page}.html#{anchor}", "API", row["path"] + " " + name)
            description = SPEC["paths"][row["path"]][row["method"].lower()].get("description", "")
            summary = description.strip().split("\n\n")[0]
            sample = request_example(row, route, signature)
            extras = {}
            for sig in signatures:
                match = re.match(r"(?:suspend )?fun (\w+)\(", sig)
                if match and match[1] != method_name:
                    extras.setdefault(match[1], sig)
            if extras:
                sample += "\n\n// Other forms shown independently. Collect a Flow to send its request.\n"
                sample += "\n".join(request_example(row, route, sig, extra) for extra, sig in extras.items())
            auth = "Requires an OpenAI admin key." if route["admin"] else "Uses the client’s project credentials."
            if row["path"].startswith("/fine_tuning/"):
                auth += (' <strong>Legacy operation.</strong> OpenAI retired self-serve fine-tuning on '
                         'December 15, 2026. See the <a href="updates.html">migration notes</a>.')
            families[family].append(
                f'<section class="entry" id="{anchor}"><h2><code>{escape(kotlin)}</code></h2>'
                f'<p class="endpoint"><b>{row["method"]}</b> <code>{escape(row["path"])}</code></p>'
                f'<p>{escape(summary)}</p><p>{auth}</p>'
                f'<p>Python counterpart <code>{escape(name if row["python"] != "-" else "OpenAPI only")}</code></p>'
                + code(sample) + '<details><summary>Kotlin signatures</summary>'
                + code("\n".join(signatures)) + '</details></section>'
            )
        tiles = []
        setup = code(
            "import dev.oai.client.*\nimport dev.oai.client.models.*\nimport kotlinx.serialization.json.*\n\n"
            "fun jsonObject(value: String): JsonObject = Json.parseToJsonElement(value).jsonObject"
        )
        for family, cards in sorted(families.items()):
            target = f"api-{slug(family)}"
            tiles.append(f'<li><a href="{target}.html"><code>{family}</code></a> <span>{len(cards)} calls</span></li>')
            anchors = re.findall(r'id="([^"]+)"><h2><code>([^<]+)', "".join(cards))
            toc = "".join(f'<li><a href="#{anchor}">{label}</a></li>' for anchor, label in anchors)
            self.page(target, family, f'<h1><code>{family}</code></h1>'
                      '<p>Examples assume an open <code>OpenAIClient</code> in a suspending scope. Replace fixture values '
                      'with IDs, models, and payloads from your project. Some operations write or delete data.</p>'
                      f'<details><summary>Calls on this page</summary><ul>{toc}</ul></details>'
                      f'<details><summary>Imports and JSON helper</summary>{setup}</details>'
                      + "".join(cards), "api")
        count = len({(row["method"], row["path"]) for row in rows})
        self.page("api", "API operations", f"<h1>API operations</h1><p>{count} routes and {len(rows)} Kotlin calls "
                  f'including aliases. Select a resource or use search.</p><ul class="tiles">{"".join(tiles)}</ul>')

    def examples(self, registry_name, page, title, label_field, test_files):
        entries = []
        links = []
        for row in registry(registry_name):
            anchor = slug(row[label_field])
            self.index(row[label_field], f"{page}.html#{anchor}", title, row["kotlin"] + " " + row["python"])
            links.append(f'<li><a href="#{anchor}">{escape(row[label_field])}</a></li>')
            detail = (f'<p>{escape(row["limits"])}</p>' if row.get("limits") else "")
            examples = example_sections(row["test"], test_files) if row["test"] != "-" else ""
            entries.append(f'<section class="entry" id="{anchor}"><h2>{escape(row[label_field])}</h2>'
                           f'<p><code>{escape(row["kotlin"])}</code></p>{detail}{examples}</section>')
        self.page(page, title, f'<h1>{title}</h1><p>Find the corresponding Kotlin surface and expand a tested example.</p>'
                  f'<details><summary>On this page</summary><ul>{"".join(links)}</ul></details>' + "".join(entries))

    def models(self):
        catalog = []
        files = sorted(ROOT.glob("openai-client/src/main/kotlin/dev/oai/client/models/Generated*.kt"))
        total = 0
        for path in files:
            letter = path.stem.removeprefix("Generated")
            target = f"models-{letter.lower()}"
            entries = []
            declaration = re.compile(r"(?m)^class (\w+)\(json: (JsonObject|JsonElement)\).*?^}", re.S | re.M)
            for model in declaration.finditer(path.read_text()):
                name, arg = model.groups()
                full = model.group()
                members = re.findall(r"(?m)^    val (.+?)(?: get\(\).*| = .*)$", full)
                constructors = re.findall(r"(?m)^    constructor\(.*?(?= : this\()", full, re.S | re.M)
                methods = re.findall(r"(?m)^    (fun as\w+\(\): .+?) = ", full)
                factories = re.findall(r"(?m)^        fun (from\w+\(.+?\): \w+) = ", full)
                source_url = f"{GITHUB}/blob/release/{path.relative_to(ROOT)}"
                anchor = name.lower()
                self.index(name, f"{target}.html#{anchor}", "Model", "dev.oai.client.models")
                example = "val value = " + name + (
                    "(payload.jsonObject)" if arg == "JsonObject" else "(payload)") + "\nprintln(value.json)"
                entries.append(f'<section class="entry model" id="{anchor}"><h2><code>{name}</code></h2>'
                               f'{code(example)}<details><summary>Constructors, fields and methods</summary>'
                               + code("\n".join([f"{name}(json: {arg})", *[dedent(c).strip() for c in constructors],
                                                *[name + "." + f for f in factories], *["val " + m for m in members],
                                                *methods]))
                               + f'<p><a href="{source_url}">Generated Kotlin source</a></p></details></section>')
            total += len(entries)
            catalog.append(f'<li><a href="{target}.html">{letter}</a> <span>{len(entries)} types</span></li>')
            self.page(target, f"Models starting with {letter}", f"<h1>Models starting with {letter}</h1>"
                      "<p>Import <code>dev.oai.client.models.*</code> and <code>kotlinx.serialization.json.*</code>. "
                      "In the examples, <code>payload</code> is the parsed <code>JsonElement</code> for that type. "
                      "Use a typed constructor to create request data from individual fields.</p>" + "".join(entries), "models")
        self.page("models", "Data models", f"<h1>Data models</h1><p>{total:,} generated request, response, and event types. "
                  'Search by Kotlin class name or browse alphabetically.</p><ul class="tiles">'
                  + "".join(catalog) + "</ul>")

    def build(self):
        self.output.mkdir(parents=True, exist_ok=True)
        assets = self.output / "assets"
        assets.mkdir(exist_ok=True)
        for name in ("site.js", "site.css", "favicon.svg"):
            shutil.copyfile(SOURCE / "assets" / name, assets / name)
        self.guides()
        self.operations()
        tests = {p.stem: p for p in ROOT.glob("openai-*/src/test/kotlin/**/*.kt")}
        self.examples("helpers", "helpers", "SDK helpers", "python", tests)
        self.examples("agents", "capabilities", "Agent capabilities", "feature", tests)
        self.models()
        (self.output / "assets/search.js").write_text(
            "window.sdkSearch = " + json.dumps(self.search_index, ensure_ascii=True) + ";\n", encoding="utf-8"
        )
        validate_links(self.output, self.search_index)
        print(f"Built documentation with {len(self.search_index):,} searchable entries in {self.output}")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--output", type=Path, default=ROOT / "build/docs-site")
    version = re.search(r"^sdkVersion=(.+)$", (ROOT / "gradle.properties").read_text(), re.M)[1]
    parser.add_argument("--version", default=version)
    arguments = parser.parse_args()
    Website(arguments.output, arguments.version).build()
