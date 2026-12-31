# Model assets

Model weights, tokenizers and templates are **not included in Git**. The
repository's Apache-2.0 license does not automatically license model weights.
The checksums in [models.json](models.json) describe the compatible files
present during restructuring; they do not establish provenance or a right
to redistribute those files.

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

Run `python3 scripts/prepare-assets.py --source /path/to/models --dry-run`
to validate without writing. Remove `--dry-run` to stage both platforms;
`--platform ios` or `--platform android` selects one platform. `--asr-only`
does not require Qwen files. Every selected file must match its manifest hash
before any asset is staged. The tool never bypasses a checksum mismatch.

The iOS files are staged into `ios-swift/SecureTalkiOS/`. Android ASR files
go into `asr_assets/src/main/assets/`; Qwen is split at 1,048,576,000 bytes
into the existing two asset packs, with tokenizer/templates in the first pack.
These are generated, ignored resources. Keep the external originals.

## Sources and unresolved provenance

- SenseVoice: start with the [upstream SenseVoice documentation](https://k2-fsa.github.io/sherpa/onnx/sense-voice/index.html).
  The existing local filename corresponds to a quantized model; confirm the
  chosen distribution's version, hash and license before using it.
- Silero: consult [silero-vad](https://github.com/snakers4/silero-vad) and sherpa-onnx
  model documentation. Different exported ONNX versions are not interchangeable
  merely because they share a filename.
- Qwen summary: this backend expects the custom `qwen3.c/runq.c` binary format,
  **not arbitrary Hugging Face Qwen weights or GGUF files**. The source/revision
  and redistribution rights of the supplied `small.bin` set have not been
  independently verified. Obtain a compatible set from its owner with the
  applicable license; no fabricated download URL is provided.

If adopting new models, deliberately update the manifest only after confirming
provenance, licensing, binary compatibility, and device inference. Record the
exact source revision and download URLs in a reviewed change.

Until that provenance is resolved, a public clone can build native code and
model-free Android code, but cannot reproduce a full summary-enabled app from
public downloads alone. Do not publish weights as GitHub Release assets merely
to work around Git file-size limits.
