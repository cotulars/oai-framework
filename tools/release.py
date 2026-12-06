"""Create immutable, signed Maven releases from the tested SDK archive."""
import base64
from datetime import datetime, timezone
import hashlib
import json
import os
from pathlib import Path
import re
import subprocess
import sys
import tempfile
import time
from urllib.error import HTTPError
from urllib.request import urlopen
from uuid import UUID
from zipfile import ZipFile, ZIP_DEFLATED

GROUP = "dev.sphere-ecosystems"
PREFIX = GROUP.replace(".", "/")
MODULES = ("openai-client", "openai-agents")
HASHES = ("md5", "sha1", "sha256", "sha512")
SEMVER = r"(0|[1-9][0-9]*)\.(0|[1-9][0-9]*)\.(0|[1-9][0-9]*)"
FINGERPRINT = "EC8AE4B61368AA2BD72DE5FE311960619F697571"


def capture(*args, **kwargs):
    return subprocess.check_output(args, **kwargs).decode().strip()


def numbers(version):
    if not re.fullmatch(SEMVER, version):
        raise ValueError(f"Invalid version: {version!r}")
    return tuple(map(int, version.split(".")))


def select_version(base, tags, current):
    released = {t[1:] for t in tags if re.fullmatch("v" + SEMVER, t)}
    same = {t[1:] for t in current if t.startswith("v")} & released
    if same:
        if len(same) != 1:
            raise ValueError("Ambiguous release tags")
        return same.pop()
    latest = max(map(numbers, released), default=(-1, 0, 0))
    if numbers(base) > latest:
        return base
    major, minor, patch = latest
    return f"{major}.{minor}.{patch+1}"


def ci_only(tag):
    """An infrastructure-only push can redeploy the existing signed release."""
    if subprocess.call(["git", "merge-base", "--is-ancestor", tag, "HEAD"]) != 0:
        return False
    changed = capture("git", "diff", "--name-only", "--no-renames", tag, "HEAD").splitlines()
    infrastructure = {"README.md", ".github/workflows/test.yml", ".github/workflows/release.yml",
                      "tools/release.py", "tools/test_release.py", "tools/build_docs.py"}
    return all(path in infrastructure or path.startswith("docs/site/") for path in changed)


def version_from_git():
    base = re.search(r"^sdkVersion=(.+)$", Path("gradle.properties").read_text(), re.M)[1]
    tags = [t for t in capture("git", "tag").splitlines() if re.fullmatch("v" + SEMVER, t)]
    current = capture("git", "tag", "--points-at", "HEAD").splitlines()
    if tags and not set(current).intersection(tags):
        latest = max(tags, key=lambda t: numbers(t[1:]))
        if ci_only(latest):
            return latest[1:]
    return select_version(base, tags, current)


def artifacts(version, group=GROUP):
    numbers(version)
    for artifact in MODULES:
        for ext in (".jar", ".module", ".pom", "-sources.jar", "-javadoc.jar"):
            yield f"{group.replace(chr(46), chr(47))}/{artifact}/{version}/{artifact}-{version}{ext}"


def checksums(data):
    return {alg: hashlib.new(alg, data).hexdigest().encode() for alg in HASHES}


def bundle(version):
    # Read only the exact publication files. Never unpack inputs to arbitrary paths.
    with tempfile.TemporaryDirectory() as temp, ZipFile(f"oai-framework-{version}.zip") as sdk:
        gpg = ["gpg", "--homedir", temp, "--batch", "--yes"]
        capture(*gpg, "--import", input=os.environ.pop("SIGNING_KEY").encode())
        password = os.environ.pop("SIGNING_PASSWORD").encode()
        with ZipFile(f"maven-{version}.zip", "w", ZIP_DEFLATED) as out:
            for path in artifacts(version):
                data = sdk.read("oai-framework/build/maven/" + path)
                local = Path(temp) / "artifact"
                local.write_bytes(data)
                signature = capture(*gpg, "--local-user", FINGERPRINT, "--armor", "--digest-algo", "SHA256",
                                    "--pinentry-mode", "loopback", "--passphrase-fd", "0",
                                    "--output", "-", "--detach-sign", local, input=password)
                out.writestr(path, data)
                out.writestr(path + ".asc", signature + "\n")
                for algorithm, digest in checksums(data).items():
                    out.writestr(path + "." + algorithm, digest)


def pages(version):
    root = Path("site")
    releases = capture("gh", "api", "--paginate", f"repos/{os.environ['GITHUB_REPOSITORY']}/releases",
                       "--jq", ".[] | select(.draft == false and .prerelease == false) | .tag_name").splitlines()
    versions = sorted({tag[1:] for tag in releases if re.fullmatch("v" + SEMVER, tag)}, key=numbers)
    if version not in versions:
        raise RuntimeError("Current release is missing")
    groups = {}
    for v in versions:
        name = f"maven-{v}.zip"
        capture("gh", "release", "download", "v" + v, "--pattern", name, "--clobber")
        with ZipFile(name) as z:
            group = "io.github.cotulars" if v == "0.1.0" else GROUP
            groups.setdefault(group, []).append(v)
            for path in artifacts(v, group):
                file = root / path
                file.parent.mkdir(exist_ok=True, parents=True)
                data = z.read(path)
                if z.read(path + ".sha256") != checksums(data)["sha256"]:
                    raise ValueError(f"Checksum mismatch: {path}")
                file.write_bytes(data)
                for ext in (*HASHES, "asc"):
                    (root / f"{path}.{ext}").write_bytes(z.read(f"{path}.{ext}"))
    latest = versions[-1]
    updated = datetime.now(timezone.utc).strftime("%Y%m%d%H%M%S")
    for group, group_versions in groups.items():
        entries = "".join(f"<version>{v}</version>" for v in group_versions)
        for module in MODULES:
            newest = group_versions[-1]
            metadata = (f"<metadata><groupId>{group}</groupId><artifactId>{module}</artifactId>"
                        f"<versioning><latest>{newest}</latest><release>{newest}</release>"
                        f"<versions>{entries}</versions><lastUpdated>{updated}</lastUpdated>"
                        "</versioning></metadata>\n").encode()
            file = root / group.replace(".", "/") / module / "maven-metadata.xml"
            file.write_bytes(metadata)
            for alg, digest in checksums(metadata).items():
                file.with_name(file.name + "." + alg).write_bytes(digest)
    (root / "index.html").write_text(
        f'<!doctype html><title>oai-framework Maven</title><h1>oai-framework {latest}</h1>'
        '<a href="https://github.com/cotulars/oai-framework">Documentation</a>'
        + "".join(f"<p><code>{GROUP}:{module}:{latest}</code></p>" for module in MODULES))


def central(version):
    archive = f"maven-{version}.zip"
    # Reruns must never replace a version or republish a partially propagated release.
    found = []
    with ZipFile(archive) as z:
        for path in artifacts(version):
            try:
                with urlopen("https://repo.maven.apache.org/maven2/" + path, timeout=30) as response:
                    if response.read() != z.read(path):
                        raise ValueError("Version already exists with different bytes")
                    found.append(path)
            except HTTPError as error:
                if error.code != 404:
                    raise
    if found:
        if len(found) != len(list(artifacts(version))):
            raise RuntimeError("Partial propagation. Check the portal before rerunning.")
        print("Version already on Maven Central")
        return

    if not os.getenv("CENTRAL_USERNAME") or not os.getenv("CENTRAL_PASSWORD"):
        raise RuntimeError("Not published. Configure the Sonatype User Token in maven-central.")
    token = os.environ.pop("CENTRAL_USERNAME") + ":" + os.environ.pop("CENTRAL_PASSWORD")
    auth = b"Authorization: Bearer " + base64.b64encode(token.encode())
    api = "https://central.sonatype.com/api/v1/publisher/"
    def post(path, *args):
        return capture("curl", "-fsS", "--max-time", "120", "-X", "POST", "-H", "@-",
                       api + path, *args, input=auth)

    deployment = UUID(post(f"upload?publishingType=AUTOMATIC&name=oai-framework-{version}",
                           "-F", "bundle=@" + archive))
    print(f"Central deployment {deployment}", flush=True)
    for _ in range(120):
        result = json.loads(post(f"status?id={deployment}"))
        if result["deploymentState"] == "PUBLISHED":
            print("Published to Maven Central")
            return
        if result["deploymentState"] == "FAILED":
            raise RuntimeError(result.get("errors"))
        time.sleep(15)
    raise TimeoutError(f"Check deployment {deployment} before retrying")


if __name__ == "__main__":
    if sys.argv[1] == "version":
        print(version_from_git())
    else:
        version = sys.argv[2]
        numbers(version)
        {"bundle": bundle, "pages": pages, "central": central}[sys.argv[1]](version)
