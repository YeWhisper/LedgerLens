import base64
import json
from pathlib import Path
import runpy
import tempfile
import unittest

execute = runpy.run_path(str(Path(__file__).resolve().parents[2]/"main/resources/sandbox/workspace.py"))["execute"]


class WorkspaceTest(unittest.TestCase):
    def test_unrounded_value_and_snapshot_cleanup(self):
        with tempfile.TemporaryDirectory() as directory:
            for amount, expected in [("300.04", True), ("300.00", False)]:
                data = json.dumps(dict(amount=amount, total="1000", limit="30")).encode()
                files = {"positions.json": base64.b64encode(data).decode()}
                answer = execute(dict(operation="limits", file="positions.json", files=files), Path(directory))
                self.assertEqual((answer["weightPct"], answer["overLimit"]), ("30.00", expected))
            self.assertEqual([p.name for p in Path(directory).iterdir()], [".alive"])

    def test_only_session_filenames_are_allowed(self):
        with tempfile.TemporaryDirectory() as directory:
            with self.assertRaises(ValueError):
                execute(dict(operation="sync", files={"../input.txt": ""}), Path(directory))


if __name__ == "__main__":
    unittest.main()
