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
