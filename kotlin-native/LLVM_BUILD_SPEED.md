# Speeding up the LLVM part of Kotlin/Native builds

Findings from reading how Kotlin/Native drives LLVM (IR generation, pass pipelines, object
emission, linking, the LLVM distribution build, the Gradle driver), plus measurements for the
items that could be measured on a Linux x86_64 host. LLVM is 21.1.6.

`B` below stands for
`kotlin-native/backend.native/compiler/ir/backend.native/src/org/jetbrains/kotlin/backend/konan`.

## Summary

| # | Finding | Mode | Status | Effect |
|---|---------|------|--------|--------|
| 1 | Two full O3 pipelines run over the same whole-program module | release | **changed on this branch, tests pending** | release link 23-25% faster |
| 2 | Clang re-verifies the optimized module | release | **changed on this branch, tests pending** | clang step 5-6% faster |
| 3 | Object emission is single-threaded | release | measured, not implemented | clang step 17 s -> about 5.5 s with 8 parts |
| 4 | arm64 Apple debug codegen is forced onto SelectionDAG | debug, caches | not measured (needs a Mac) | expected large for debug |
| 5 | dsymutil runs on every Apple link | debug | not measured (needs a Mac) | |
| 6 | LLVM distribution is built without PGO, LTO or BOLT | all | not measured | typically 20-30% of all LLVM time |
| 7-15 | Smaller items | various | not measured | see below |

Everything measured here is Linux x86_64 only, mostly single runs. The Apple-specific items
are from reading the code.

## Measurements

Two workloads, both linked with `-opt` for `linux_x64` on a 32-core machine:

- **ring**: the `kotlin-native/performance/ring` benchmarks compiled into one klib, with a
  generated `main` that calls 198 of them. Compiler: `kotlin-native/dist` built from this
  repository.
- **app**: a hand-written application on top of published `linux_x64` klibs: ktor server and
  client with websockets, kotlinx.serialization (JSON, CBOR, ProtoBuf), coroutines, datetime,
  kotlinx-io, okio, arrow, koin, kotest assertions (52 libraries plus cinterop klibs).
  Compiler: prebuilt 2.5.20-dev-6103, with the pipelines selected by flags. Its run time is
  dominated by local HTTP and websocket round trips, so it is a weak check of generated code
  speed; ring is the better one.

Phase times come from `-Xprofile-phases`. The pipeline variants were selected with
`-Xllvm-module-passes` and `-Xllvm-lto-passes`, for example LTO only is
`-Xllvm-module-passes=globaldce '-Xllvm-lto-passes=internalize,globaldce,lto<O3>'`.

### 1. One O3 pipeline instead of two

| | ring, today | ring, LTO only | app, today | app, LTO only |
|---|---|---|---|---|
| Total wall time | 26.2-26.8 s | 20.3 s | 86.0-86.8 s | 65.2 s |
| ModuleBitcodeOptimization (`default<O3>`) | 6.7 s | 0 | 23.5 s | 0.1 s |
| LTOBitcodeOptimization | 3.6 s | 4.5 s | 13.2 s | 16.8 s |
| ObjectFiles (clang) | 5.1 s | 4.9 s | 17.6 s | 16.4 s |
| Binary size | 9.93 MB | 9.86 MB | 8.59 MB | 8.42 MB |
| Run time | 6.05 s | 6.03 s | 1.71-1.78 s | 1.67-1.69 s |

Other variants tried on ring:

| Variant | Wall | Run time | Note |
|---|---|---|---|
| `default<O3>` only, no LTO pipeline | 20.1 s | 6.8 s | 11% slower code |
| `internalize,globaldce` first, then both pipelines | 24.8 s | same | |
| `lto-pre-link<O3>` then `lto<O3>` | 24.7 s | same | the "textbook" LTO split |
| `lto<O2>` only | 19.2 s | 6.27 s | 4% slower code |
| LTO only with `smallBinary` (`lto<Oz>`) | 18.5 s vs 25.6 s | 11.0-11.6 s vs 8.0-8.4 s | 35% slower code |

Why the first pipeline is redundant: `default<O3>` is the pipeline for a module that is not
going to be LTO'd. Kotlin/Native then runs `internalize,globaldce,lto<O3>` over the very same
module (`B/driver/phases/Bitcode.kt`, `runBitcodePostProcessing`). The setup is a one-to-one
port of the legacy pass manager configuration and was not revisited. On top of doing the work
twice, the first pipeline optimizes the whole C++ runtime, cinterop bitcode and all the code
that `internalize` and `globaldce` delete a moment later.

Why size-optimized builds are different: `llvmInlineThreshold = 100` from `konan.properties`
only reaches the `default` pipeline (`PTO.InlinerThreshold`); LLVM's LTO pipeline takes its
inline parameters from the optimization level alone. With `Oz` that is a very small threshold,
so without `default<Oz>` almost nothing gets inlined.

A consequence for release builds: `llvmInlineThreshold` no longer has any effect when the
first pipeline is skipped. The LTO inliner was already running with the LLVM default (250)
after it, and the binaries got slightly smaller, not larger, so the comment next to the
property ("default value leads to unreasonably bloated runtime code") does not hold any more.

### 2. Verification

- `-Xverify-compiler` is on for every `-opt` build, but the in-process `VerifyBitcode` phase
  costs only about 60 ms on ring. Not worth touching.
- The external `clang++ -cc1` verifies the module again. `-disable-llvm-verifier` took the
  clang step from 4.8 s to 4.55 s on ring and from 17.0 s to 15.9 s on app. The clang driver
  passes this flag itself in release builds of clang; the direct `-cc1` call never did.

### 3. Parallel object emission (not implemented)

Object emission is one out-of-process, single-threaded `clang++ -cc1 -emit-obj` over one
bitcode file (`B/BitcodeCompiler.kt`). It is the largest remaining LLVM step once the first
pipeline is gone. Simulation: split the optimized module with `llvm-split`, compile the parts
concurrently with the same clang flags.

| | Single | 4 parts | 8 parts | 16 parts |
|---|---|---|---|---|
| ring | 4.8 s | | 0.7 s split + 1.7 s | |
| app | 17.0 s | 2.7 s + 4.8 s | 2.7 s + 2.8 s | 3.3 s + 1.6 s |

On ring the resulting binary ran at the same speed and was 0.3% larger. The app parts were not
linked. Linking the ring parts needed `--allow-multiple-definition` because of duplicated
`linkonce_odr` C++ symbols (`std::__throw_length_error` against libstdc++); a real
implementation has to handle that, for example through `llvm::splitCodeGen`
(`llvm/CodeGen/ParallelCG.h`) with in-process emission. In-process emission would also remove
the bitcode write, the re-parse and a process start per module, which matters most for
per-file caches where one clang process is started per fragment.

Together with item 1 the estimate for app is about 86 s -> 55 s. It is an estimate from
separate measurements, not a measured build.

### Checked and found irrelevant

- `-O2` instead of `-O3` for the clang codegen step: no difference.
- Raising the inline threshold to 250: changes only the first pipeline.

## Changes on this branch

1. `B/OptimizationPipeline.kt`: `ModuleOptimizationPipeline` is empty when the module is the
   whole program (`internalize`), the level is O3 and no size optimization is requested.
   Debug builds, caches, the runtime `LinkAndOptimize` path, `smallBinary` and builds with
   custom `-Xllvm-module-passes` or `-Xllvm-lto-passes` behave as before.
2. `kotlin-native/konan/konan.properties`: `-disable-llvm-verifier` added to `clangOptFlags`
   of every target. Debug flags are untouched.

### Verification done

- The distribution builds with both changes (`:kotlin-native:dist`, `linux_x64` host).
- ring, `-opt`: 20.1 s instead of 26.2-26.8 s; `ModuleBitcodeOptimization` 0 ms; binary
  9.86 MB; run time 6.1 s. Same as the "LTO only" column above.
- ring, `-opt -Xbinary=smallBinary=true`: `ModuleBitcodeOptimization` still runs (6.3 s) and
  the binary is byte-for-byte the size of the one from the old pipeline (9,612,872).
- app: measured only through the flags on the prebuilt compiler, not with the patched one (the
  local distribution has no platform libraries).

### Verification still pending

- **Native test suites in OPT mode.** A run of
  `./gradlew -Pkotlin.native.enabled=true :native:native.tests:codegen-box:test
  -Pkotlin.internal.native.test.optimizationMode=OPT --continue` was started and stopped
  before it produced results. Nothing from `:nativeCompilerTest` has been run with these
  changes, in any mode.
- **`kotlin-native/performance`** on the full benchmark set, to catch regressions in generated
  code that the 198 ring benchmarks and the I/O-bound app do not show.
- **Other targets.** Everything was measured on `linux_x64`. Apple targets in particular: ObjC
  interop bitcode, `objc-arc-contract`, and `compileBitcodeWithXcodeLlvm` (Xcode's clang
  receives `-disable-llvm-verifier` too).
- **Other output kinds**: frameworks, static and dynamic libraries, and optimized builds on
  top of static caches. They take the same code path but only executables were linked.
- **Binary size on real projects**, since `llvmInlineThreshold` no longer applies to release
  builds.
- **Repeated runs.** Most numbers are single runs; the differences are far above the noise seen
  between the repeated ones, but they are not statistics.
- IDE inspections (`get_file_problems`) were not run on `OptimizationPipeline.kt`.

## Findings that were not measured

### Debug mode and caches

4. **arm64 Apple debug codegen is forced onto SelectionDAG.** Every Apple arm64 target has
   `clangDebugFlags = -O0 -mllvm -fast-isel=false -mllvm -global-isel=false`
   (`konan.properties`, 8 targets) because of a 2019 miscompile with LLVM 8
   (kotlin-native#3290). The macOS copy carries `# TODO: Is it still necessary?`.
   SelectionDAG is the slowest instruction selector at O0, and AArch64 defaults to GlobalISel
   there. This affects every debug compilation, every cache and every incremental fragment on
   Apple silicon. Re-test the original reproducer on LLVM 21 and drop the flags. Probably the
   cheapest real win for debug builds.
5. **dsymutil runs on every Apple link**, debug included
   (`native/utils/src/org/jetbrains/kotlin/konan/target/Linker.kt`). Xcode's own debug builds
   skip it and let lldb read the object files. Kotlin/Native cannot skip it today because the
   main object file lives in a temporary directory that is deleted. Options: keep the object
   next to the binary and skip dsymutil in debug; try `dsymutil --linker parallel`.
7. **One clang process per per-file cache fragment** (`B/driver/phases/TopLevelPhases.kt`):
   bitcode file, `clang++`, then an archiver. For incremental rebuilds of a few small files the
   process starts and file round trips dominate. In-process emission fixes it.
8. **Caches for different libraries are built one at a time** (`B/CacheBuilder.kt`). The CLI
   default for `-Xbackend-threads` is 1; Gradle passes 4.
9. **The runtime gets `default<O3>` on every uncached debug link**
   (`B/llvm/runtime/RuntimeLinkage.kt`, "Possibly slow" TODO). Matters for targets without
   caches and when caches are off. It could be optimized once when the distribution is built.
10. **Debug links still do dead-code work**: `-dead_strip` regardless of `-opt`
    (`B/Linker.kt`); `-ffunction-sections -fdata-sections` and `--gc-sections` on Linux and
    MinGW.

### All modes

6. **LLVM itself is a plain Release build**: no PGO, no BOLT, LTO is opt-in and not used for
   the current Linux artifact (`kotlin-native/tools/llvm_builder/package.py`). PGO with
   ThinLTO, plus BOLT on Linux, typically makes clang 20-30% faster. It would cover both the
   in-process passes and the clang codegen process. Pure build infrastructure work.
11. **Per-pass profiling is always on under Gradle**: `withLLVMPassesProfile(performanceManager
    != null || ...)` in `B/OptimizationPipeline.kt`, and Gradle always passes `-Xdump-perf`.
    Callbacks fire for every pass and analysis on every function
    (`kotlin-native/libllvmext/src/main/cpp/PassesProfileHandler.cpp`).
12. **Value names are never discarded** (`LLVMContextSetDiscardValueNames` is not called).
    Names cost JNI string marshalling, memory in passes and bytes in bitcode.
13. **Chatty IR generation over JNI**: several JNI calls per call-site attribute, arguments
    copied twice, `inlinedAt` chains rebuilt per expression. Only relevant if Codegen shows up
    in profiles (2.8 s of 86 s on app).
14. **The runtime is re-optimized on every release link**: built at `-O2`, linked raw, then
    sent through the release pipeline. Inherent to inlining the runtime into Kotlin code; item
    1 removes half of it.
15. **Gradle in-process runs** have JVM assertions on and ignore the `-Xmx` and JIT settings of
    the command-line runner. Affects the Kotlin side, not LLVM.

### Cleanup noticed on the way

- `dev-with-asserts` points at the same LLVM artifact as `dev` (`gradle.properties`).
- Dead typed-pointer branches in `B/llvm/ContextUtils.kt` and `B/llvm/objc/linkObjC.kt`.
- `debug.bc` is parsed twice in `-g` builds (`B/llvm/RTTIGenerator.kt`).

## Suggested order

1. Land the two changes on this branch after the performance suite and an Apple target confirm
   the Linux numbers.
2. Re-test the arm64 instruction selector flags on a Mac (item 4).
3. In-process, parallel object emission (item 3).
4. PGO/LTO build of the LLVM distribution (item 6).

## Reproducing

```bash
# Phase times for one release link
kotlinc-native -opt -Xinclude=app.klib -l <klibs> -o out/app -Xprofile-phases

# Today's pipelines on a compiler with the changes from this branch
... '-Xllvm-module-passes=default<O3>'

# LTO only on a compiler without them
... -Xllvm-module-passes=globaldce '-Xllvm-lto-passes=internalize,globaldce,lto<O3>'

# Parallel codegen simulation; -Xtemporary-files-dir keeps out.bc,
# -Xverbose-phases=ObjectFiles prints the clang command line
kotlinc-native ... -Xtemporary-files-dir=tmp -Xverbose-phases=ObjectFiles
llvm-split -j 8 tmp/out.bc -o tmp/part
ls tmp/part* | xargs -P 8 -I{} clang++ <same -cc1 flags> {} -o {}.o
```
