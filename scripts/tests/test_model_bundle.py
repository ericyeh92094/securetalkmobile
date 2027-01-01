import hashlib
import importlib.util
from pathlib import Path
import tempfile
import unittest
import zipfile

ROOT = Path(__file__).resolve().parents[2]


def load_module(name, relative_path):
    spec = importlib.util.spec_from_file_location(name, ROOT / relative_path)
    module = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)
    return module


packer = load_module('pack_model_bundle', 'scripts/pack-model-bundle.py')
installer = load_module('install_model_bundle', 'scripts/install-model-bundle.py')


class ModelBundleTests(unittest.TestCase):
    def test_split_file_is_ordered_and_bounded(self):
        with tempfile.TemporaryDirectory() as temp:
            root = Path(temp)
            source = root / 'bundle.zip'
            source.write_bytes(b'0123456789abcdef')
            output = root / 'parts'
            output.mkdir()
            original_size = packer.PART_SIZE
            packer.PART_SIZE = 6
            try:
                parts = packer.split_file(source, output, 'test')
            finally:
                packer.PART_SIZE = original_size
            self.assertEqual([p['size'] for p in parts], [6, 6, 4])
            self.assertEqual([p['name'] for p in parts], [
                'securetalk-models-test.zip.001',
                'securetalk-models-test.zip.002',
                'securetalk-models-test.zip.003',
            ])
            self.assertEqual(b''.join((output / p['name']).read_bytes() for p in parts),
                             source.read_bytes())
            for part in parts:
                self.assertEqual(part['sha256'], hashlib.sha256(
                    (output / part['name']).read_bytes()).hexdigest())

    def test_safe_extract_verifies_payload_digest(self):
        payload = b'test model bytes'
        digest = hashlib.sha256(payload).hexdigest()
        manifest = {'files': [{
            'path': 'model.int8.onnx', 'size': len(payload), 'sha256': digest,
        }]}
        with tempfile.TemporaryDirectory() as temp:
            root = Path(temp)
            archive_path = root / 'bundle.zip'
            with zipfile.ZipFile(archive_path, 'w') as archive:
                archive.writestr('model.int8.onnx', payload)
            output = root / 'out'
            output.mkdir()
            installer.safe_extract(archive_path, output, manifest)
            self.assertEqual((output / 'model.int8.onnx').read_bytes(), payload)

    def test_safe_extract_rejects_path_traversal(self):
        payload = b'bad path'
        manifest = {'files': [{
            'path': '../outside.txt', 'size': len(payload),
            'sha256': hashlib.sha256(payload).hexdigest(),
        }]}
        with tempfile.TemporaryDirectory() as temp:
            root = Path(temp)
            archive_path = root / 'bundle.zip'
            with zipfile.ZipFile(archive_path, 'w') as archive:
                archive.writestr('../outside.txt', payload)
            output = root / 'out'
            output.mkdir()
            with self.assertRaisesRegex(ValueError, 'Unsafe archive entry'):
                installer.safe_extract(archive_path, output, manifest)
            self.assertFalse((root / 'outside.txt').exists())

    def test_bundle_hashes_must_match_source_manifest(self):
        import json
        expected = json.loads((ROOT / 'docs/models.json').read_text())['files']
        records = {item['name']: item for item in expected}
        notice_path = ROOT / 'docs/MODEL-BUNDLE-NOTICE.txt'
        manifest = {'files': [
            {'path': name, 'sha256': item['sha256'], 'size': item['size']}
            for name, item in records.items()
        ] + [{
            'path': installer.NOTICE_NAME,
            'sha256': installer.sha256(notice_path),
            'size': notice_path.stat().st_size,
        }]}
        installer.verify_model_records(manifest)
        manifest['files'][0]['sha256'] = '0' * 64
        with self.assertRaisesRegex(ValueError, 'not pinned'):
            installer.verify_model_records(manifest)


if __name__ == '__main__':
    unittest.main()

