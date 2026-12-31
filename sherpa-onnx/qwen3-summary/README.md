# Qwen3 Summary Module

This directory contains the first implementation phase of an independent C summary backend derived from `qwen3.c/runq.c`.

## What it provides

- A pure-C, library-style API in `qwen3-summary.h`
- A rewritten `runq.c` backend in `qwen3-summary.c` with no CLI `main()`
- Create / generate / streaming callback / cancel / reset / destroy functions
- Compatibility with manually bundled `small.bin`, `small.bin.tokenizer`, and `small.bin.template*` files

## Expected model file layout

The app or runner should provide colocated files such as:

```text
qwen3/
  small.bin
  small.bin.tokenizer
  small.bin.template
  small.bin.template.with-system
  small.bin.template.with-thinking
  small.bin.template.with-system-and-thinking
```

Passing `/path/to/qwen3/small.bin` is enough for this first phase; tokenizer and template paths are derived from the model path.

## Mobile builds

Build from the repository root using one of:

```bash
bash build-ios.sh
bash build-android-arm64-v8a.sh
```

Both enable `SHERPA_ONNX_ENABLE_QWEN3_SUMMARY`. Android's JNI bridge is in
`android/SherpaOnnx/app/src/main/cpp/`; iOS's bridge is inside
`ios-swift/SecureTalkiOS/Native/`. The upstream CLI example is not included
in this mobile-only repository. See [model preparation](../../docs/MODELS.md).

## Current limitations

The module inherits low-level loader behavior from `runq.c`; callers should
validate model, tokenizer, and template files before creating the handle.
Only the existing custom binary format is supported. Public weight provenance
and redistribution rights have not yet been verified.
