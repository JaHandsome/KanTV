"""Keep the client and server channel-name character maps identical."""

import json
import re
import unittest
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
CATALOG = ROOT / "app/src/main/java/com/kantv/app/catalog"


class TraditionalToSimplifiedParityTest(unittest.TestCase):
    def test_channel_character_maps_match_exactly(self):
        source = (CATALOG / "TraditionalToSimplified.kt").read_text(encoding="utf-8")
        block = source.split("private val PAIRS:", 1)[1].split("listOf(", 1)[1].split(").flatMap", 1)[0]
        client = {}
        for line in block.strip().splitlines():
            row = re.fullmatch(r'\s*"([^"]+)",?\s*', line)
            self.assertIsNotNone(row, line)
            for pair in row[1].split(" "):
                self.assertEqual(len(pair), 2, pair)
                trad, simp = pair
                self.assertNotIn(trad, client)
                self.assertNotEqual(trad, simp)
                client[trad] = simp

        config = (ROOT / "server/config/channels.json").read_text(encoding="utf-8")
        # Preserve duplicate keys until they have been checked.
        tables = [value for key, value in json.loads(config, object_pairs_hook=tuple) if key == "t2s_map"]
        self.assertEqual(len(tables), 1)
        self.assertIsInstance(tables[0], tuple, "t2s_map must be a JSON object")
        server = dict(tables[0])
        self.assertEqual(len(server), len(tables[0]), "duplicate server character")
        self.assertGreaterEqual(len(server), 60)
        self.assertLessEqual(len(server), 400)
        self.assertDictEqual(client, server)


if __name__ == "__main__":
    unittest.main()
