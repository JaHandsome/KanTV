import importlib.util
from pathlib import Path
import unittest

spec = importlib.util.spec_from_file_location("prepare_release", Path(__file__).with_name("prepare_release.py"))
release = importlib.util.module_from_spec(spec)
spec.loader.exec_module(release)


class PublicBuildBoundaryTests(unittest.TestCase):
    def test_pairing_is_removed_even_when_invoking_shell_is_paired(self):
        signing = {key: "synthetic-signing-input" for key in release.SIGNING}
        environment = dict(signing, PATH="tool-path", KANTV_HUB_ENDPOINT="private-pairing",
                           KANTV_UPDATE_TOKEN="private-token", KANTV_BUILD_GIT_REVISION="old")
        result = release.public_environment(environment, "reviewed-revision", 123)
        self.assertNotIn("KANTV_HUB_ENDPOINT", result)
        self.assertNotIn("KANTV_UPDATE_TOKEN", result)
        self.assertEqual(result["KANTV_BUILD_GIT_REVISION"], "reviewed-revision")
        self.assertEqual(result["KANTV_BUILD_EPOCH_MS"], "123")
        self.assertEqual(result["PATH"], "tool-path")
        self.assertTrue(all(result[key] == signing[key] for key in signing))

    def test_missing_signing_fails_before_build(self):
        with self.assertRaisesRegex(ValueError, "Missing signing environment"):
            release.public_environment({}, "revision", 0)

    def test_generated_config_requires_all_public_defaults_to_be_empty(self):
        names = ("DEV_PLAYLIST_URL", "UPDATE_DEFAULT_ENDPOINT", "UPDATE_DEFAULT_TOKEN",
                 "HUB_DEFAULT_ENDPOINT", "HUB_DEFAULT_TOKEN")
        self.assertCountEqual(names, release.EMPTY_DEFAULTS)
        safe = "\n".join(f'public static final String {name} = "";' for name in names)
        release.check_build_config(safe)
        for name in names:
            for invalid in (safe.replace(name, "MISSING"), safe.replace(f'{name} = ""', f'{name} = "paired"')):
                with self.subTest(name=name), self.assertRaises(ValueError):
                    release.check_build_config(invalid)

    def test_generated_config_rejects_even_disabled_or_empty_diagnostic_fields(self):
        safe = "\n".join(f'public static final String {name} = "";' for name in release.EMPTY_DEFAULTS)
        for field in (
            "boolean KANTV_DIAGNOSTICS = false",
            "boolean KANTV_DIAGNOSTICS = true",
            'String DIAGNOSTIC_DEFAULT_ENDPOINT = ""',
            'String DIAGNOSTIC_DEFAULT_TOKEN = ""',
            'String DIAGNOSTIC_DEFAULT_OTHER = "enabled"',
        ):
            with self.subTest(field=field), self.assertRaisesRegex(ValueError, "Diagnostic fields"):
                release.check_build_config(safe + f"\npublic static final {field};")


if __name__ == "__main__":
    unittest.main()
