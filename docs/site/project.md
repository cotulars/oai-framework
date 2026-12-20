# Project and releases

See [API updates and migration](updates.html) for the 0.2.0 reference versions, coverage, and changes to generated Kotlin signatures.

The project has two JVM modules, a runnable examples application, and Python tools for generating and checking the compatibility fixtures. Application code does not require Python. The Kotlin SDK is independent of OpenAI's official SDKs.

## Local checks

```sh
./gradlew build checkKotlinAbi
python3 tools/check_agents.py --strict
python3 tools/check_helpers.py --strict
```

The tests use local HTTP and WebSocket fixtures. The Python comparisons require Python 3.13 and `tools/requirements.txt`. Version pins and coverage live in [the repository's spec directory](https://github.com/cotulars/oai-framework/tree/release/spec). The fixture suite verifies representative wire requests and workflows, so service availability and all possible payload combinations still depend on the API.

## Preview the documentation

```sh
python3 -m venv .venv
source .venv/bin/activate
pip install -r docs/site/requirements.txt
python tools/build_docs.py --output build/docs-site
python -m http.server 8000 --directory build/docs-site
```

Open [localhost:8000](http://localhost:8000). Maven metadata links resolve once the documentation is combined with the Maven mirror during deployment. Guides live under `docs/site`. Reference pages are built from the schema, Kotlin signatures, test examples, and compatibility registries.

## Check the published surface

Compile the README and guide examples, HTTP calls and model snippets in a separate JVM project. This check uses the packaged artifacts and runs without credentials. It does not execute any example requests.

```sh
./gradlew publish
python tools/build_docs.py
python tools/check_docs.py
```

After publication, use `python tools/check_docs.py --central` to repeat the check with Maven Central as the only SDK source. To exercise the project-key API explicitly, use `./gradlew :examples:smoke --args="decisions audio-input audio-buffer live"`. This last command is billable and uses synthetic audio.

## Publish

Use `dev` for development, `beta` for candidates, and `release` for stable builds. The release workflow runs verification and publishes new signed modules to Maven Central. GitHub Pages serves the documentation and the signed Maven mirror. Documentation-only pushes to `release` redeploy the site against the existing release tag.

Use `./gradlew publish` to populate `build/maven` or `./gradlew sdkArchive` to assemble a distribution for local use. Release signing and Sonatype credentials are managed in the `maven-central` GitHub environment. See [GitHub Releases](https://github.com/cotulars/oai-framework/releases) for signed bundles.
