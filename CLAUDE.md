# CLAUDE.md

rudy installs files from remote sources and tracks their origin. Behaviour: `README.md`.

## Commands

`make build`, `make test`, `make dev` (binary in `target/rudy`), `make test-integration` (all tests, also `IntegrationSuite`, which runs that binary). scala-cli cannot select suites on Native.

## Decisions

- GitHub Actions only builds releases (`release.yml`), started by hand on a version tag, never by a push. It calls make targets and builds only for
  Linux: `script/release` builds the macOS archive on a Mac, `script/publish` completes the draft. No other workflows.
- `github:` and `gitlab:` fetch tarballs over HTTP. `git+<url>` reads any repository through libgit2: a bare repository in a
  temporary directory, files read from its objects. Never a `.git` or checkout in the project, never the git program (tests use it).
- Never merge. Overwrite, or leave the file alone and give the user base, local and incoming.
- In a conflict, `update` overwrites by default, but only when git has the local version (`Git.isCommitted`): otherwise the dependency is
  skipped. `--overwrite` does without that check. `on_conflict = "keep"` leaves the file alone. `--reset` gives up all local changes.
- Names come in pairs: `source`/`target` for a dependency as a whole, `src`/`dst` for one of its `files`.
- A `[[dependency]]` has a name: a collection of files from one source. `branch`, `tag` and `ref` are separate.
- Refs are resolved to a commit SHA, URLs and local files to a content hash, before anything is written.
- `range` and `indent` decide the content, `block` where it goes. Hashes are of the extracted text. A block is found by its markers only.
- What vanishes upstream is deleted here. `update` never edits rudy.toml: rudy.lock lists entries with nothing left under `empty`, which
  tells them from typos.
- rudy.lock is made for small diffs: sorted, source and commit once per dependency, one line per file, no local state. A `LockedVersion` is
  replaced as a whole, never field by field. `Dependency.isLockedIn` is the one rule for "the lockfile matches rudy.toml".
- rudy.lock has a format `version`. An incompatible change raises it.
- `install` uses `resolved`, never `requested`.
- rudy.toml and rudy.lock may come from an attacker, as may upstream content. Nothing fetched is run. Paths of installed files go through
  `ProjectPath.parseDestination` and, before any read or write, `Project.resolvePath`.
- rudy.toml is the user's file: edit it textually and keep comments. Every edit is parsed again and must read as intended.

## Layout (`org.bargsten.rudy`)

- `Cli.scala`: the command line and its help (decline), parsed into a `CliCommand`. `Main.scala` runs it and prints.
- `Project.scala`: the commands. Fetch and check everything first, then write. Every command that writes files asks `findBlockedPath` or
  `findObstacle` before the first one.
- `Cache.scala`: copies of base and incoming versions in `.rudy/`. Nothing else knows their paths, and only copies with the locked hash count.
- `UpdateAction.scala`: the decision table, a pure function with exhaustive tests.
- `Upstream.scala`: fetches a version of a source. `Git.scala` and `src/main/native/rudy_git.c`: all C interop. `Tar.scala`, `Sha256.scala`: pure.
- `Snippet.scala`: ranges and indentation. `Block.scala`: blocks between markers. Both pure.
- `model.scala`, `Manifest.scala`, `Lockfile.scala`, `toml.scala`: data and file formats.

## Scala Native

- 0.5.x. Training data is thin: check scala-native.org and compile often.
- The Java library is partial. `java.security.MessageDigest` is missing, hence `Sha256.scala`. Missing methods only show when linking, so
  `make build` is not enough: run `make test` or `make dev`.
- Regexes are RE2: no lookbehind, lookahead or backreferences.
- Curly braces, no significant whitespace.
