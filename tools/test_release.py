import unittest
from release import select_version, artifacts


class ReleaseTest(unittest.TestCase):
    def test_versions(self):
        tags = ["v0.1.9", "v0.1.10", "beta"]
        self.assertEqual(select_version("0.1.0", [], []), "0.1.0")
        self.assertEqual(select_version("0.1.0", tags, []), "0.1.11")
        self.assertEqual(select_version("0.1.0", tags, ["v0.1.9"]), "0.1.9")
        self.assertEqual(select_version("1.0.0", tags, []), "1.0.0")

    def test_paths(self):
        self.assertEqual(len(set(artifacts("0.1.0"))), 10)
        for value in ["../hack", "0.1.0-beta", "01.2.3", "0.1.0\n"]:
            with self.assertRaises(ValueError):
                list(artifacts(value))

    def test_pages_preserves_previous_releases(self):
        import contextlib
        import os
        import tempfile
        from pathlib import Path
        from unittest.mock import patch
        from xml.etree import ElementTree
        from zipfile import ZipFile
        from release import pages, checksums, PREFIX, MODULES

        versions = ["0.1.9", "0.1.10"]
        with tempfile.TemporaryDirectory() as tmp, contextlib.chdir(tmp):
            for version in versions:
                with ZipFile(f"maven-{version}.zip", "w") as archive:
                    for path in artifacts(version):
                        data = path.encode()
                        archive.writestr(path, data)
                        archive.writestr(path + ".asc", b"test")
                        for name, digest in checksums(data).items():
                            archive.writestr(path + "." + name, digest)
            with patch("release.capture", return_value="v0.1.10\nv0.1.9"), patch.dict(
                os.environ, GITHUB_REPOSITORY="cotulars/oai-framework"
            ):
                pages(versions[0])  # Even a rerun of an older commit preserves the latest.
            for module in MODULES:
                metadata = ElementTree.parse(Path("site") / PREFIX / module / "maven-metadata.xml")
                self.assertEqual(metadata.findtext("versioning/latest"), versions[-1])
                self.assertEqual([v.text for v in metadata.findall(".//version")], versions)
            for version in versions:
                for path in artifacts(version):
                    self.assertEqual((Path("site") / path).read_bytes(), path.encode())

    def test_redeploy_only_when_sdk_unchanged(self):
        from unittest.mock import patch
        from release import ci_only

        with patch("release.subprocess.call", return_value=0), patch("release.capture") as diff:
            diff.return_value = "README.md\ntools/release.py"
            self.assertTrue(ci_only("v0.1.0"))
            diff.return_value += "\nopenai-client/src/main/kotlin/NewApi.kt"
            self.assertFalse(ci_only("v0.1.0"))
        with patch("release.subprocess.call", return_value=1):
            self.assertFalse(ci_only("v0.1.0"))
