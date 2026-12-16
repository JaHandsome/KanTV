# -*- coding: utf-8 -*-
"""AST guardrail: server/app/ and server/tools/ must use Python 3.12 stdlib + internal `app` only.

GitHub Actions ubuntu-24.04 runners preinstall third-party packages (requests, yaml, etc.)
that could accidentally pass `server-offline` and then crash inside `python:3.12-slim` Docker.
This test parses every `.py` file under `server/app/` and `server/tools/` via `ast` and rejects
any top-level import outside `sys.stdlib_module_names | {'app'}`.
"""
import ast
from pathlib import Path
import sys
import unittest

SERVER_ROOT = Path(__file__).resolve().parents[1]
SCAN_DIRS = (SERVER_ROOT / 'app', SERVER_ROOT / 'tools')
ALLOWED_TOP_LEVEL = frozenset(sys.stdlib_module_names) | frozenset(('app',))


def find_non_stdlib_imports(source_text, filename='<string>', allowed=ALLOWED_TOP_LEVEL):
    """Return list of (lineno, top_level_module) not in `allowed`."""
    tree = ast.parse(source_text, filename=str(filename))
    violations = []
    for node in ast.walk(tree):
        if isinstance(node, ast.Import):
            for alias in node.names:
                top = alias.name.split('.', 1)[0]
                if top not in allowed:
                    violations.append((node.lineno, top))
        elif isinstance(node, ast.ImportFrom):
            # Relative imports (from . import x) stay within the same package.
            if node.level == 0 and node.module:
                top = node.module.split('.', 1)[0]
                if top not in allowed:
                    violations.append((node.lineno, top))
    return sorted(violations)


class StdlibOnlyGuardTests(unittest.TestCase):
    def test_server_app_and_tools_have_zero_third_party_imports(self):
        py_files = []
        for directory in SCAN_DIRS:
            self.assertTrue(directory.is_dir(), f'Expected directory missing: {directory}')
            for path in sorted(directory.rglob('*.py')):
                if '__pycache__' in path.parts:
                    continue
                py_files.append(path)
        self.assertGreater(len(py_files), 0, 'No Python files found under server/app or server/tools')

        findings = []
        for path in py_files:
            rel = path.relative_to(SERVER_ROOT)
            for lineno, module in find_non_stdlib_imports(path.read_text(encoding='utf-8'), filename=rel):
                findings.append(f'{rel}:{lineno}: disallowed non-stdlib import `{module}`')
        self.assertEqual([], findings, '\n'.join(findings))

    def test_checker_rejects_third_party_and_allows_stdlib_and_internal_imports(self):
        sample = (
            'import json\n'
            'import urllib.request\n'
            'from app.urlkey import url_key\n'
            'from . import db\n'
            'import requests\n'
            'from yaml import safe_load\n'
        )
        self.assertEqual(
            [(5, 'requests'), (6, 'yaml')],
            find_non_stdlib_imports(sample),
        )


if __name__ == '__main__':
    unittest.main()
