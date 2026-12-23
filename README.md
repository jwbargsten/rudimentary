# rudy

Installs files and directories from GitHub and GitLab repositories and URLs into a project, and tracks where each one came from.
Scala 3 on Scala Native. No git, no merging: rudy overwrites a file or leaves it alone.

```sh
rudy add github:acme/ui@main registry/button.tsx --to src/components/
rudy add github:acme/skills review --to .claude/skills/review    # a directory
rudy add gitlab:group/subgroup/project LICENSE                     # gitlab.com only
rudy add https://example.com/ci.yml --to .github/workflows/ci.yml
rudy status [--json]
rudy update [path...] [--force|--keep]
rudy install            # restore missing files exactly as locked
rudy diff <path>        # base→local and base→incoming
rudy resolve <path>     # the file on disk now builds on the incoming version
rudy remove <path>      # delete the dependency and its files
rudy eject <path>       # stop tracking, keep the files
```

Without `@ref`, a repository follows its default branch. `GITHUB_TOKEN` and `GITLAB_TOKEN` are used if set, each only for its own host.
Commands that change a project wait for each other.

## Files

- `rudy.toml`: what you asked for. Edit it freely, then run `rudy update`.
- `rudy.lock`: the exact version and hashes of every file. Commit it.
- `.rudy/`: cache of base and incoming versions. Ignores itself in git, can be deleted.

```toml
[[dependency]]
source = "github:acme/ui"
ref = "main"
path = "registry/button.tsx"
to = "src/components/button.tsx"
```

## Updates

| Local vs base | Upstream vs base | Action |
|---|---|---|
| unchanged | unchanged | nothing |
| unchanged | changed | overwrite |
| changed | unchanged | keep local |
| changed | changed | conflict: the file stays, the new version goes to `.rudy/incoming/` |
| deleted | any | keep deleted, report it |

A file that already equals the new upstream version is simply recorded. `--force` always overwrites, `--keep` never does.
`update` exits with 1 when conflicts remain. To resolve one, edit the file, then run `rudy resolve <path>`.

## Building

Needs scala-cli, clang, libcurl, zlib and libidn2 (`brew install libidn2`). `make help` lists the targets.
`rudy diff` calls the system's `diff`.
