# Model assets

Model weights, tokenizers and templates are **not stored in Git**. The
maintainer declares the model files in the downloadable bundle MIT-licensed;
the bundle includes that notice. The repository's Apache-2.0 license is
separate from model licensing. Checksums in [models.json](models.json) pin the
compatible model payloads and protect installation against substitutions.

## External source directory

Supply a directory outside the checkout containing:

```text
models/
├── model.int8.onnx
├── silero_vad.onnx
├── tokens.txt                      # tokens 2.txt is accepted as an alias
└── qwen3/
    ├── small.bin
    ├── small.bin.tokenizer
    ├── small.bin.template
    ├── small.bin.template.with-system
    ├── small.bin.template.with-thinking
    └── small.bin.template.with-system-and-thinking
```

## Download from GitHub Releases

Public model bundles are published as versioned release assets rather than
Git objects. After a release is published, download and install its exact
version from the repository root:

Current bundle: [models-v1.0.0](https://github.com/ericyeh92094/securetalkmobile/releases/tag/models-v1.0.0)

```sh
python3 scripts/install-model-bundle.py --version 1.0.0
```

This downloads the manifest and all ordered ZIP parts, verifies part, archive
and per-file SHA-256 values, compares model hashes against the checked-in
`models.json`, safely extracts to a temporary directory, and stages files for
both platforms. It needs no GitHub account while the repository is public.
To select one platform, add `--platform ios` or `--platform android`; use
`--dry-run` to verify without staging. Verified downloads are cached under
`.model-cache/`; use `--offline` to reinstall from that cache.

The ZIP is split into parts smaller than 1 GiB for reliable GitHub Release
uploads. Do not fetch or extract individual parts by hand. Keep each release
immutable: update the source manifest and publish a new version/tag when
payloads change.

## Install from externally obtained files

The existing local path is still available. Run
`python3 scripts/prepare-assets.py --source /path/to/models --dry-run` to
validate without writing; remove `--dry-run` to stage. `--asr-only` does not
require Qwen files. Every selected file must match its manifest hash before
any assets are staged. The tool never bypasses a checksum mismatch.

The iOS files are staged into `ios-swift/SecureTalkiOS/`. Android ASR files
go into `asr_assets/src/main/assets/`; Qwen is split at 1,048,576,000 bytes
into the existing two asset packs, with tokenizer/templates in the first pack.
These are generated, ignored resources. Keep the external originals.

## Sources and payload identity

- SenseVoice: see the [upstream SenseVoice documentation](https://k2-fsa.github.io/sherpa/onnx/sense-voice/index.html).
  The local file is quantized; the exact exporter revision is not recorded here.
- Silero: consult [silero-vad](https://github.com/snakers4/silero-vad) and sherpa-onnx
  model documentation. Different exported ONNX versions are not interchangeable
  merely because they share a filename.
- Qwen summary: this backend expects the custom `qwen3.c/runq.c` binary format,
  **not arbitrary Hugging Face Qwen weights or GGUF files**. The exact upstream
  weight revision is not recorded here; the release notice records the
  maintainer's MIT licensing declaration for the supplied set.

If adopting new model payloads, deliberately update the manifest only after
confirming licensing, binary compatibility, and device inference. Record exact
source revision and download URLs in a reviewed change. Do not replace hashes
in the manifest simply to make a downloaded payload pass validation.
