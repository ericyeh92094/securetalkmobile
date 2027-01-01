# Mobile repository restructuring

## Decisions

- Repository and outer checkout name: `securetalkmobile`.
- Supported applications: `android/SherpaOnnx/` and `ios-swift/SecureTalkiOS/`.
- `SecureTalkiOS` is the authoritative iOS source tree. Conflicting changes
  from the old `ios-swift/SherpaOnnx/` were not silently substituted into it.
- Keep the inner `sherpa-onnx/` namespace, CMake project name and library names
  to preserve native ABI, include paths and Android JNI compatibility.
- Keep engine source directly tracked in this repository, not as a submodule.
  The existing native/app paths remain the supported source layout; GitHub
  navigation is provided by the root and native READMEs, not by moving sources.
- Use [ARCHITECTURE.md](ARCHITECTURE.md) for source ownership and platform
  linkage, [BUILDING.md](BUILDING.md) for builds, and
  [UPSTREAM.md](UPSTREAM.md) for baseline/update maintenance.

## Removed from the active tree

Other platform/sample applications, Python/Rust/Pascal/Java binding directories,
upstream packaging/release tooling, non-mobile build entry points and CI jobs.
The necessary Swift bridge/wrapper formerly located in `swift-api-examples/`
now lives in `ios-swift/SecureTalkiOS/Native/` with updated Xcode references.

The shared `csrc/` sources and CMake dependency helpers are deliberately retained:
model factories and C/JNI interfaces reference more than SenseVoice alone.
TTS, speaker diarization, WebSocket, desktop binaries and Python are disabled
in the mobile build scripts rather than deleting their shared source dependencies.
Native tests may still be enabled separately; unrelated app platforms are not
supported by this fork.

## Preservation

Before pruning, Git status and both staged/unstaged binary diffs were saved
outside the checkout. Removed applications, old scripts and build caches were
moved to an external restructuring archive, not irreversibly deleted.
In particular, the old iOS modifications and Python web client modifications
remain in that archive. The user's original backup is independent of it.

No Git history is rewritten. Removing files from the new tree does not shrink
old commits or the existing `.git` directory. Historical upstream references
in `CHANGELOG.md` are intentionally retained. The `upstream` remote can remain
pointed at k2-fsa/sherpa-onnx, but merging a heavily pruned fork requires review.
The recorded upstream baseline is v1.13.1. Remote configuration is local and
must be added separately on a fresh clone; builds do not depend on that remote.

## Public development contract

- Source, wrappers, resource definitions, Gradle wrapper and build scripts are committed.
- Models, native outputs, SDK locations and signing material are ignored.
- Native source changes require the platform build script before the app build;
  Gradle/Xcode do not automatically rebuild the bundled engine.
- Model preparation verifies the recorded compatible asset checksums.
- Qwen model provenance/public distribution remains unresolved; no weights
  are uploaded by this restructuring. See [MODELS.md](MODELS.md).
- CI checks source policy, tooling and native/Android compilation; it does
  not certify device inference, Play delivery or signing.
