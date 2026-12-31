# JB Blood 0.8.0

Blood and Vampiric language support for the JetBrains platform. Built and tested with RubyMine 2026.3 (RM-263.8311.191) on Linux with Blood 0.0.24 and 0.0.28. The plugin requires build 263 or newer with the language, execution, LSP, test runner and DAP modules. Other IDEs and operating systems are unverified.

## Install

Install [Blood](https://github.com/anomalyco/blood) separately. Download the plugin ZIP from [GitHub Releases](https://github.com/VampiricHQ/jb-blood/releases) or [build it locally](#build-and-test). In the IDE, choose **Settings → Plugins → gear → Install Plugin from Disk** and select the ZIP. Restart the IDE and open a trusted local Blood project.

Keep Blood Pro disabled. Both plugins register the Blood language and the `.blood` extension, so JB Blood declares them incompatible.

Choose **Settings → Languages & Frameworks → Blood** to set an absolute compiler path. With the setting blank the plugin checks `BLOOD_EXECUTABLE`, `~/.local/bin/blood`, `~/.blood/bin/blood` and finally `blood` on PATH. Set environment variables before starting the IDE.

Open a Blood file and select **Tools → Manage Blood Toolchains**. The dialog shows the executable, installed versions, default and manifest pin. Type a version such as `0.0.28` to install it, pin it in the enclosing workspace or standalone package, or change your user-wide default. Installation uses the official CLI and may require network access. Pinning saves the manifest as one undoable change. The IDE restarts Blood language servers after changes. If you set `BLOOD_TOOLCHAIN`, the CLI honors that override. After changing versions, review dependency updates with `blood pkg update`.

## Run, test and debug

Open the repository or workspace root so sibling packages are available. Run configurations use the real local project and require trust.

| Task | In the IDE |
| --- | --- |
| Run or build | Use the gutter beside a public `fn main()`, or add **Blood** under **Run → Edit Configurations**. Set the package directory relative to the project, e.g. `.` or `app`, and optionally a qualified entry. Choose `run` for program arguments or `build` for compiler flags. |
| Test | Use a named test's gutter or run a file, package directory, package manifest or workspace. A **Blood Tests** configuration also accepts an exact qualified test name. Seeded tests and `verify.property` inside a named test run through that test. |
| Investigate failures | The IDE's test tree shows passes, failures, skips and output when the compiler emits its final JSON report. Navigate to a test from the tree. **Rerun Failed Tests** uses that tab's failed names, so another run cannot change the selection. |
| Debug | Install `lldb-dap` on PATH or set `BLOOD_LLDB_DAP` to its absolute path. Set a line breakpoint and debug a Blood run configuration or choose **Tools → Debug Blood Package with LLDB**. JB Blood builds with `--dev --symbols` in a temporary directory. Inspect locals and step in the Debug window. Blood's debug info may expose limited detail for aggregate values. |
| Measure performance | Launch public `bench_*` functions taking a mutable `std.perf.Bencher` from the gutter. Or set the Blood configuration to `bench`, supply an optional name filter and flags such as `--samples 10`. For a runtime report choose `profile`. The Run console shows compiler output. |

## Interactive UI previews

With the bundled **Web Browser (JCEF)** plugin and LLVM 23 `wasm-ld` on PATH, open [the switch example](test/preview.blood) in a trusted project and choose **Tools → Preview Blood UI**. Click the switch, resize the window, reset its state, or edit the file and choose **Rebuild**. A failed compile leaves the previous view running. Close the preview to release the browser and local server.

The preview compiles one unsaved, standalone view in a temporary package. It expects a default-constructible `Model`, a `Msg`, and free `draw` and `on` functions with the signatures in the example. It adapts the namespace on the copy. Project helpers, custom dependencies and desktop entry points are outside this preview. It supports Blood 0.0.24 and 0.0.28 and asks before fetching the pinned UI packages if missing. The bundled [Wasm export wrapper](resources/preview/frame.blood) comes from [Blood's MIT-licensed UI preview](https://github.com/anomalyco/blood/tree/41b020de0f8213cccfbd1d538d937ca0eb4b9c1a/tools/ui-preview). The preview uses the matching `ui.web` host from the package cache and serves only the compiled module and its browser assets on a temporary loopback URL.

## Edit Blood

| Editor feature | How to use it |
| --- | --- |
| Navigation | Open a `.blood` file to start `blood lsp`. Use Go to Definition, Quick Documentation, symbols and folding where the IDE supports them. |
| Diagnostics | Syntax and type errors come from Blood LSP. After a short pause, the external annotator adds lint findings to the editor. Hover over the underline for the rule and message. |
| Quick fix | On an unused local, press **Alt+Enter** to prefix its name with an underscore. This is offered only for a unique, simple binding without a name conflict. |
| Completion | Type a dot or press **Ctrl+Space**. The editor shows declarations immediately. Blood checks the receiver in the background and refines the member list, including concrete generic signatures and trait methods. Explicit completion also shows inferred local types when the bundled checker has checked the function. |
| Inferred type | Place the caret on a binding or use, or select a whole expression. Choose **Tools → Show Inferred Blood Type** or the same action in the editor context menu. |
| Rename | Place the caret on a declaration or use and choose **Refactor → Rename** (**Shift+F6**). Review the proposed workspace edits by file and line. **Ctrl+Z** undoes the whole rename. |
| Find usages | Press **Alt+F7** on a workspace declaration, local binding or use. The compiler resolves references on an editor snapshot. |
| Type hierarchy | Press **Ctrl+H** on a trait or type declaration. The index follows named implementations and derives in the same workspace. |
| Parameters | Press **Ctrl+P** inside a call to see arguments. The popup follows the active argument and omits an implicit receiver. |
| Extract | Select one complete value expression in a function or test, then choose **Refactor → Extract Blood Function** or **Extract Blood Variable**. Captured locals become typed function parameters. |
| Change signature | On the name of a top-level non-generic function, choose **Refactor → Change Blood Signature**. Reorder ordinary parameters, remove unused ones, or supply a literal for a new slot, e.g. `enabled: bool = true`. The literal is inserted at direct call sites. |
| Safe delete | Choose **Refactor → Safe Delete Blood Function** on an unused top-level function. References, entry points, annotations and external declarations block deletion. |
| Formatting | **Code → Reformat Code** indents delimiters and normalizes common spacing. It preserves existing line breaks and literal contents. |
| Full CLI output | **Tools → Lint Blood File** saves the active file and opens the Run window. Click a current-file location to jump to the warning. |

These refactorings check a private workspace copy with the compiler, show a preview and apply the approved edits as one undoable command. For changes in argument order or count, calls with complex arguments require manual review to preserve evaluation order. Review consumers outside the declared workspace separately.

Shortcuts above use the standard Linux keymap. The editor also supports line comments, paired braces and syntax highlighting inside string interpolations.

For a Vampiric example, open the framework workspace. In a server function taking `req: http.Request`, try `req.hea`. In the same package, try `vamp_web.Req` for the adjacent web package's `RequestStatus`. In `server/api.blood`, ask for the inferred type of `result` in `api_schema`. To try the refactoring without modifying the project, start Rename on `request_status` in `web/request.blood`, enter a fresh name and cancel the preview.

## RubyMine MCP

Enable the bundled MCP Server plugin, install JB Blood and restart RubyMine. Open a trusted local project, wait for indexing and reconnect the client to refresh its tool list. Clients with a fixed tool allowlist must enable the Blood tools separately. The editor and native indexes also work with MCP disabled.

- `search_symbol` accepts short and qualified names such as `ready` and `effects.ready`. It indexes top-level declarations, including dotted function names and named tests.
- `get_symbol_info` returns Blood compiler hover documentation at a declaration or use, even when the file has no open editor. Pass the one-based line and column from the search result.
- `analyze_calls` supports `INCOMING_CALLS` and `OUTGOING_CALLS` for direct calls in the same Blood workspace. It matches names in source, so aliases, shadowing, receiver methods, indirect calls and interpolated expressions can produce incomplete or incorrect results. Use `blood_callers` for compiler-resolved incoming calls.

The optional tools below take an absolute IDE `projectPath` and a project-relative `file` such as `sample/main.blood`. The file selects the package or workspace. Compiler queries run on temporary snapshots with unsaved edits and offline dependencies.

| Tool | Additional arguments | Result |
| --- | --- | --- |
| `blood_show` | `symbol` such as `effects.ready` | Compiler signature and documentation |
| `blood_map` | None | Workspace signatures, visibility and call counts |
| `blood_callers` | `symbol` | Direct callers from `blood show --callers --kind calls` |
| `blood_diagnostics` | None | JSON reports from check and lint |
| `blood_type` | `offset` | Inferred type at a binding |
| `blood_references` | `offset` | Workspace-relative `file:offset` lines including the declaration of a workspace symbol or local binding |
| `blood_test` | Optional `filter` substring | Run package tests and return the CLI report |
| `blood_build` | Optional qualified `entry` | Check an executable build and discard the binary |
| `blood_run` | Optional qualified `entry` and string array `args` | Run the program and return output |

**Execution is off by default.** To allow the last three tools, enable MCP execution in **Settings → Languages & Frameworks → Blood**, or set `JB_BLOOD_MCP_EXECUTION=1` for an isolated headless server. Only enable this for trusted clients. Build tools, tests and programs can access the operating system with your user permissions. The temporary copy isolates edits and contains Blood sources, manifests, the lockfile and lint configuration. It is not a security sandbox. Execution closes stdin and limits each command to 120 seconds and 8 MiB of output.

**JB-savings** tracks the six compiler queries and three execution commands by project and command within RubyMine totals. The tracker runs separately and reads logged MCP calls. It does not count ordinary editing, direct CLI commands or Bloodshot video tools as JB Blood usage. Failed calls and empty responses receive no savings credit. Estimates use analogous IDE tools in the original model. The calibrated model requires command-specific data.

Offsets count UTF-16 code units from zero with LF line endings. References use the rename resolvers and do not apply edits. Use the Blood CLI directly when the client lacks these tools or when you need compiler options outside this list.

## Behavior and limits

- Live lint runs for trusted local files under the project root. It waits 300 ms, overlays unsaved Blood sources and configuration on a temporary copy of the package or workspace, and runs a frozen, offline lint with an isolated store. It reads cached dependencies, skips symlinks and removes the temporary copy afterward. Loose files use a temporary scratch package.
- One live lint process runs at a time. Stale results are dropped. A missing toolchain, uncached dependencies or exceeding a limit can leave the editor without lint findings. Limits are 20 seconds per process, 50,000 directory entries, 32 MiB of source and 8 MiB of output. Use the explicit lint action to diagnose a failing project.
- The formatter uses native JetBrains blocks and leaves ambiguous spacing alone. IDE features are independent of which operations an MCP client exposes.

### Compiler types

On Linux x86-64 with glibc 2.38 or newer and Blood 0.0.24 (store vintage `#e480e909`), JB Blood runs a bundled build of the Blood compiler against an unchanged snapshot of your editor buffers and project files. The helper exports expression and local types after Blood solves constraints, including contextual numeric types, closure parameters, conditional expressions and generic calls. Source ranges from the compiler use UTF-8 bytes. JB Blood converts them to the IDE’s UTF-16 offsets, including inside string interpolations.

**Show Inferred Blood Type**, completion and field rename use these results. For example, in Vampiric’s `server/api.blood`, the compiler reports `vamp_web.ApiSchema` for `result` and `std.Vec<vamp_web.ApiEndpoint>` for `result.endpoints`. Select the whole expression to inspect a call or chain.

If a function is incomplete, the helper is unavailable or the installed compiler version differs, the plugin can query the installed `blood check --json --all-errors` with a uniquely named probe in an isolated copy. Only the diagnostic tied to the probe supplies a type. Your files and the editor’s language server never receive these probes.

A new edit cancels the pending completion check. Incomplete syntax, a blocking error, a missing dependency or a change to the compiler's diagnostic format can prevent an answer. Show Inferred Blood Type reports when it has no result. Completion can still use the local declaration index and the toolchain's signature catalogs. The index covers the current package and direct dependencies with a limit of 512 files, 1 MB each and 16 MB total. Some members may be missing, particularly for generated code or dependencies without indexed signatures.

### Rename scope

The plugin follows references in the current Blood package or declared workspace members, including wildcard members, tests and string interpolations. Targets include functions, methods, constants, structs, enums, variants, fields and trait or service operations with their implementations. Renaming an entry function updates its exact package entry point. Comments and ordinary string contents stay intact.

A shorthand may represent two symbols. For `Row { price }`, renaming the field to `cost` produces `Row { cost: price }`. Renaming the value to `cost` instead produces `Row { price: cost }`. Local bindings, parameters, closures, loops, destructuring and guarded patterns use a function-scoped check without a workspace preview.

Project rename asks isolated Blood language servers to resolve the original and proposed references and runs a frozen, offline `blood check` on the proposed workspace. It requires a compiling project and locally available dependencies. Large projects can take tens of seconds. You can cancel during validation or in the preview. Changes to sources during preview, read-only targets, conflicting bindings or compiler failures abort the operation before edits are applied. The proposed edits go into IDE documents as one undoable command.

Rename does not update references in other repositories, undeclared packages, generated consumers or strings used as dynamic lookups. Escaped identifiers and references Blood cannot uniquely resolve may require manual review. Review public API changes with downstream callers in mind.

## License and support

Maplepreneur publishes JB Blood under the [MIT license](LICENSE). The bundled Blood checker includes the upstream license, third-party notices and Unicode license in the ZIP’s `native` directory.

[Report a problem](https://github.com/VampiricHQ/jb-blood/issues) or email [email@maplepreneur.com](mailto:email@maplepreneur.com). Include the IDE build, Blood version, operating system and a minimal example that is safe to share.

## Build and test

Use Linux, Bash, zip, Python 3 and RubyMine with its bundled Java compiler and MCP Server, test runner and JCEF plugin JARs. Set `IDE` to the RubyMine installation root if it differs from the default Toolbox location. The native build also uses Git, Blood 0.0.24 and a working native toolchain (tested with Clang).

The first Linux x86-64 build clones [Blood v0.0.24](https://github.com/anomalyco/blood/tree/41b020de0f8213cccfbd1d538d937ca0eb4b9c1a) under `build/blood-src`, verifies the revision, and runs `native/prepare.py` on that private copy. The added hooks collect final types and `native/insight.blood` exports them through the private checker. The helper needs its own matching standard library store. Both are packaged with the upstream license and third-party notices. Allow several minutes and about 5 GiB of free space for the first build. Subsequent builds reuse `build/native` while the helper sources are unchanged.

Use `JB_BLOOD_PORTABLE=1 ./build.sh` to skip the download and native build. This package uses the installed compiler’s diagnostic fallback and omits the native type table. Run `JB_BLOOD_PORTABLE=1 ./test.sh` to test that configuration.

Tests need Blood and a licensed RubyMine. They use a separate IDE profile, temporarily link the local RubyMine license into it and remove that link on exit. The test starter only goes into the sandbox JAR.

```sh
./build.sh
./test.sh
./test-mcp.sh
./test-gui.sh
VAMPIRIC_HOME=../vampiric-web ./test-gui.sh
```

`./test-mcp.sh` launches a temporary, tool-restricted RubyMine MCP server on a loopback port. It calls the three generic IDE tools and all nine dedicated Blood tools over SSE against a copy of the sample. To also verify per-command accounting against an installed JB-savings tracker, use `JB_SAVINGS_SCRIPT=/absolute/path/to/jb_savings.rb ./test-mcp.sh`. The test replays responses into an in-memory database.

For an end-to-end debugger test, set `BLOOD_LLDB_DAP` to your adapter path before running the suite. For a live Wasm test, cache the UI packages by opening the example preview, then run `JB_BLOOD_TEST_PREVIEW=1 ./test-gui.sh`. For Blood 0.0.28, set `BLOOD_EXECUTABLE` to that compiler and use `JB_BLOOD_PORTABLE=1` to skip building the optional 0.0.24 checker. The packaged plugin also uses the diagnostic fallback automatically on 0.0.28.

The headless suite checks the IDE registrations, source highlighting, diagnostics, inferred types, completion, cross-package rename, preview cancellation, stale source detection, global undo and formatting. Graphical tests add a separate Sway display with Xwayland and wtype. They exercise the live language server, editor warnings changing and clearing, popup contents, insertion, typed-dot suggestions and inferred local types in the lookup and asynchronous compiler completion after a conditional expression. The optional Vampiric checks use a temporary copy of the framework sources and manifests. They expect the framework's dependencies to be cached locally.

The effects fixture is adapted from Vampiric's examples/effects and intentionally contains an unused binding.
