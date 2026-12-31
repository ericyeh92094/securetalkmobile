import contextlib
import hashlib
import importlib.util
import io
import json
from pathlib import Path
import tempfile
import unittest
from unittest.mock import patch

SPEC = importlib.util.spec_from_file_location(
    'prepare_assets', Path(__file__).resolve().parents[1] / 'prepare-assets.py')
assets = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(assets)


class AssetTests(unittest.TestCase):
    def test_split_is_bounded_and_lossless(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            source = root / 'small.bin'
            source.write_bytes(b'abcdefghijk')
            with patch.object(assets, 'PART_SIZE', 8):
                assets.split_model(source, root / 'android')
            a = root / 'android/qwen3_assets_1/src/main/assets/qwen3/small.bin.part_aa'
            b = root / 'android/qwen3_assets_2/src/main/assets/qwen3/small.bin.part_ab'
            self.assertEqual(a.read_bytes(), b'abcdefgh')
            self.assertEqual(a.read_bytes() + b.read_bytes(), source.read_bytes())

    def test_invalid_split_does_not_write(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            source = root / 'small.bin'
            source.write_bytes(b'abc')
            with patch.object(assets, 'PART_SIZE', 8), self.assertRaises(ValueError):
                assets.split_model(source, root / 'android')
            self.assertFalse((root / 'android').exists())

    def test_checksum_failure_and_dry_run_do_not_stage(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            (root / 'docs').mkdir()
            source = root / 'source'
            source.mkdir()
            model = source / 'model.int8.onnx'
            model.write_bytes(b'test')
            manifest = {'files': [{'name': model.name, 'group': 'asr',
                                  'sha256': hashlib.sha256(b'test').hexdigest()}]}
            (root / 'docs/models.json').write_text(json.dumps(manifest))
            with patch.object(assets, 'ROOT', root), patch('sys.argv', [
                    'prepare-assets.py', '--source', str(source), '--asr-only', '--dry-run']):
                with contextlib.redirect_stdout(io.StringIO()):
                    assets.main()
                self.assertFalse((root / 'android').exists())
                model.write_bytes(b'wrong')
                with self.assertRaisesRegex(ValueError, 'SHA-256 mismatch'):
                    assets.main()
                self.assertFalse((root / 'ios-swift').exists())


if __name__ == '__main__':
    unittest.main()
