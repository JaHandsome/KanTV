# -*- coding: utf-8 -*-
"""Cross-language monorepo parity guard between `server/app/urlkey.py` and Android test vectors.

Verifies that every vector in `app/src/test/resources/urlkey_vectors.json` (which Android's
`UrlKeyTest` asserts byte-for-byte against `UrlKey.kt`) matches `server/app/urlkey.py` 100%,
and that `tools/generate_urlkey_vectors.py` delegates to `server/app/urlkey.py` without drift.

This strengthens CI parity without replacing the live `/tmp` authoritative vector gate
(`-Dkantv.urlkey.vectors` + `-Dkantv.hub.payload`).
"""
import importlib.util
import json
from pathlib import Path
import sys
import unittest

REPO_ROOT = Path(__file__).resolve().parents[2]
SERVER_ROOT = REPO_ROOT / 'server'
if str(SERVER_ROOT) not in sys.path:
    sys.path.insert(0, str(SERVER_ROOT))

from app import urlkey  # noqa: E402

ANDROID_VECTORS = REPO_ROOT / 'app/src/test/resources/urlkey_vectors.json'
ANDROID_SIGNED_PARAMS = REPO_ROOT / 'app/src/test/resources/urlkey_signed_params.json'
GENERATOR_SCRIPT = REPO_ROOT / 'tools/generate_urlkey_vectors.py'


def _load_generator():
    spec = importlib.util.spec_from_file_location('generate_urlkey_vectors', GENERATOR_SCRIPT)
    module = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)
    return module


class UrlKeyMonorepoParityTests(unittest.TestCase):
    def test_android_regression_vectors_match_server_urlkey_byte_for_byte(self):
        self.assertTrue(ANDROID_VECTORS.is_file(), f'Missing {ANDROID_VECTORS}')
        self.assertTrue(ANDROID_SIGNED_PARAMS.is_file(), f'Missing {ANDROID_SIGNED_PARAMS}')

        vectors = json.loads(ANDROID_VECTORS.read_text(encoding='utf-8'))
        signed_params = json.loads(ANDROID_SIGNED_PARAMS.read_text(encoding='utf-8'))
        self.assertGreaterEqual(len(vectors), 40, 'HUB CONTRACT v1.1 §2.5 requires >= 40 vectors')

        settings = {
            'signed_url_params': signed_params.get('global', []),
            'signed_url_params_by_host': signed_params.get('by_host', {}),
        }
        mismatches = []
        for idx, row in enumerate(vectors):
            url = row['url']
            expected = row['url_key']
            resolved = urlkey.resolve_signed_params(url, settings)
            actual = urlkey.url_key(url, resolved)
            if actual != expected:
                mismatches.append(f'vector #{idx}: expected {expected}, got {actual}')
        self.assertEqual([], mismatches, '\n'.join(mismatches))

    def test_vector_generator_delegates_to_server_urlkey(self):
        gen = _load_generator()
        self.assertIs(gen._server_urlkey, urlkey)
        settings = {
            'signed_url_params': gen.SIGNED_PARAMS['global'],
            'signed_url_params_by_host': gen.SIGNED_PARAMS['by_host'],
        }
        generated = gen.build_vectors(gen.SIGNED_PARAMS)
        self.assertGreaterEqual(len(generated), 40)
        for idx, row in enumerate(generated):
            resolved = urlkey.resolve_signed_params(row['url'], settings)
            self.assertEqual(
                urlkey.url_key(row['url'], resolved),
                row['url_key'],
                f'generator vector #{idx} diverged from server/app/urlkey.py',
            )


if __name__ == '__main__':
    unittest.main()
