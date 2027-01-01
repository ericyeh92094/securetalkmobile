# Maintaining the bundled sherpa-onnx source

[Repository home](../README.md) · [Source architecture](ARCHITECTURE.md)

## Recorded baseline

- Upstream: https://github.com/k2-fsa/sherpa-onnx
- Baseline release: **v1.13.1**
- Baseline commit: `f3b1a9da8d6e0e6cdb21387d41d25f8c8e10d3cc`
- SecureTalk repository: https://github.com/ericyeh92094/securetalkmobile
- Integration: ordinary tracked source, with upstream ancestry preserved;
  no `.gitmodules` and no submodule initialization required.

This is a provenance baseline, not a claim that every file still matches
upstream or that this is upstream's latest release. SecureTalk has changed
native build integration, added its independent Qwen summary backend, and
removed non-mobile bindings, examples and tooling. The app version and
ONNX Runtime versions are separate from the sherpa engine version.

## Git remotes versus build dependencies

Maintainers normally use `origin` for SecureTalk and `upstream` for k2-fsa.
Remote configuration is local Git metadata and is not transferred by cloning.
A fresh SecureTalk clone has `origin`; add `upstream` explicitly if needed:

```sh
git remote add upstream https://github.com/k2-fsa/sherpa-onnx.git
git fetch upstream --tags
```

If `upstream` already exists, verify its URL instead of adding it again.
Fetching does not alter the worktree. Neither fetching nor pushing SecureTalk
automatically changes the bundled engine; the platform scripts compile the
source already checked out in this repository.

## Updating the engine

1. Start with a clean worktree and a dedicated update branch. Preserve any
   unrelated application changes first. Fetch upstream and select an explicit
   release/commit, rather than implicitly tracking a moving branch.
2. Review changes since the recorded baseline. Prioritize `sherpa-onnx/csrc/`,
   C/JNI interfaces and required `cmake/` dependency changes. Use targeted
   cherry-picks for self-contained fixes, or manually port reviewed changes
   when commits depend on removed upstream paths.
3. Keep SecureTalk's root CMake defaults, mobile scripts, Qwen summary backend,
   platform apps and CI contract. Do not blindly merge upstream's full tree or
   replace `sherpa-onnx/` with a submodule. This can restore deleted platforms
   or discard local additions.
4. Review API changes together: C structs and Swift wrappers/bridging headers;
   JNI methods/reflected fields and Android Kotlin APIs/shrinker rules. Update
   both platforms when common native source or headers change.
5. Review ONNX Runtime requirements separately. Android and iOS currently use
   different pinned runtime releases; updating sherpa does not automatically
   update either runtime. Reconcile required runtime APIs before building.
6. Run source checks, native builds, app builds and relevant device tests using
   [CONTRIBUTING.md](../CONTRIBUTING.md). Compile success alone does not prove
   model compatibility or inference correctness.
7. Record the imported commits, files/features changed, runtime impact and
   validation results in the update PR. Advance the baseline above only after
   a deliberate baseline upgrade; record selective fixes without claiming a
   full release upgrade. Keep attribution/license notices intact.

## Publishing source changes

Review `git status --short` and `git diff --stat` before staging. Stage only
intended source/configuration/docs changes, then inspect `git diff --cached`
and run `python3 scripts/check-repository.py`. Native outputs and models should
remain ignored. The checker examines tracked/nonignored worktree files; it is
not a complete secret scan of Git history.

Push reviewed commits to your SecureTalk branch and open a PR. Do not push to
k2-fsa's repository as part of a mobile release. Publishing a new GitHub repo
does not itself make it an official GitHub fork; the build works independently
of that UI relationship.

Pruning the current source tree does not remove historical files from old
commits. Before making a repository public, audit history for credentials,
model redistribution rights and large artifacts. Ignoring or deleting a file
today does not sanitize existing history. Any history rewrite requires a
separate coordinated decision, not an ordinary upstream update.
