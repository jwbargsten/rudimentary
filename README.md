# rudy

**shadcn for any file.** Copy files from any git repository, URL or local path into your project and make them your own. rudy remembers where
each one came from, and brings in upstream changes without silently losing yours.

It works for components, configs, CI workflows, agent skills or a few lines of a `.gitignore`, and the source needs no registry. rudy never
merges: it overwrites a file or leaves it alone, and git shows you the difference.

## Installation

```sh
brew install jwbargsten/misc/rudy
```

For macOS 26 or newer on Apple Silicon, and Linux on x86-64. On other systems, see [Building](#building).

## Usage

```sh
rudy add ui github:acme/ui registry/button.tsx --branch main --dst src/components/
rudy add ui github:acme/ui registry/card.tsx --dst src/components/    # one more file for ui
rudy add review github:acme/skills review --dst .claude/skills/review # a directory
rudy add license gitlab:group/subgroup/project LICENSE                # gitlab.com only
rudy add ci git+ssh://git@example.com/tools.git ci --tag v2           # any git repository
rudy add lint https://example.com/lint.yml --dst .github/workflows/
rudy add scripts ../shared/scripts --dst scripts                      # local file or directory
rudy add auth github:acme/ui docs/api.md --range '/^## Auth/,/^## /' --dst docs/auth.md     # part of a file
rudy add ignores https://example.com/scala.gitignore --dst .gitignore --block               # a block inside your file

rudy status [--json]
rudy outdated [name...]         # what update would change, writes nothing
rudy update [name...] [--overwrite|--reset|--keep]
rudy install                    # restore missing files exactly as locked
rudy diff <name|file>           # base→local and base→incoming
rudy resolve <name|file>        # the files on disk now build on the incoming version
rudy remove <name>              # delete the dependency and its files
rudy eject <name>               # stop tracking, keep the files
rudy <command> --help
```

A repository follows its default branch, unless `--branch`, `--tag` or `--ref` (a full commit hash or `refs/…`) says otherwise.
`GITHUB_TOKEN` and `GITLAB_TOKEN` are used if set, each only for its own host. Commands that change a project wait for each other.

`git+` takes https, ssh and file URLs. Only the tip of the branch is fetched, and only the wanted files reach the project, never a `.git`. For ssh, the agent and then
the unencrypted `id_ed25519`, `id_ecdsa` and `id_rsa` in `~/.ssh` are tried, and the host must be in `known_hosts`. Private repositories over
`git+https` are not supported. Symlinks and submodules are skipped, and Git LFS files arrive as pointers.

`github:` and `gitlab:` download archives, which lack the files that a repository marks `export-ignore` in its `.gitattributes`. In a directory, they
are missing without an error. Use `git+https://` or `git+ssh://` to get them.

## Files

- `rudy.toml`: what you asked for. Edit it freely, then run `rudy update`.
- `rudy.lock`: the exact version and hash of every file. Commit it. See below.
- `.rudy/`: cache of base and incoming versions. Ignores itself in git, can be deleted. A copy that does not match `rudy.lock`, for example
  after `git switch`, is not used: `rudy status --json` leaves it out, and `rudy diff` fetches the right one.

A dependency is a named collection of files from one source. It has either `files`, or `target` for the source as a whole:

```toml
[[dependency]]
name = "ui"
source = "github:acme/ui"
branch = "main" # or tag, or ref
files = [
  { src = "registry/button.tsx", dst = "src/components/button.tsx" },
  { src = "registry/icons", dst = "src/icons" },
]

[[dependency]]
name = "lint"
source = "https://example.com/lint.yml"
target = ".github/workflows/lint.yml"
```

URLs and local paths have no commits: their version is the content hash. `install` can only restore them from the cache or while the
source still has the same content.

`rudy add` changes only the lines it needs. Dependencies and `files` stay sorted if they are sorted, by `name` and by `src`. Otherwise the new
one goes to the end, as with uv.

### rudy.lock

```toml
version = 2

[[dependency]]
name = "ui"
source = "github:acme/ui?branch=main#3f9c2a1e8b7d…"
fetched_at = 2026-12-21T21:12:00Z
files = [
  { path = "src/components/button.tsx", upstream = "registry/button.tsx", hash = "sha256:…" },
  { path = "src/icons/x.svg", upstream = "registry/icons/x.svg", hash = "sha256:…" },
]
```

Everything is sorted, with one line per file: a new commit changes `source`, `fetched_at` and the lines of the files that changed. `source`
ends with the branch, tag or ref you asked for and the commit it stood for. URLs and local paths have neither, the hash of each file is its
version. The file describes only what came from upstream. For local changes, use `rudy status`. It also says when `rudy.lock` does not match
`rudy.toml` any more.

- In a conflict, a dependency has two tables, one per commit. The older one has the version your file builds on under `files`, the newer one
  has the version that waits for `rudy resolve` under `incoming`.
- `executable = true` marks files that are executable upstream.
- `empty` lists the entries of `rudy.toml` that have nothing left upstream.

### Parts of files

```toml
files = [
  { src = "docs/api.md", range = ["/^## Auth/", "/^## /"], dst = "docs/auth.md" },
  { src = "ci/steps.yml", range = [10, 50], dst = "ci/build.yml", block = true, indent = 6 },
]
```

These keys work for single files, also next to a `target` for the source as a whole:

- `range = [start, end]`: the lines to take. Without `end`, up to the end of the file. No match is an error.
  - `start`: a line number or `"/regex/"`, the first line that matches.
  - `end`: a line number (included), `"/regex/"` (the next match, not included), `"/regex/+"` (included) or `"+20"` (20 lines in all).
  - Line numbers shift when a branch changes, so use them with a `tag` or `ref`. Regexes have no lookaround and no backreferences.
    In single quotes, TOML leaves backslashes alone: `'/^\s+foo/'`.
- `indent = 6`: removes the indentation that all lines share and puts 6 spaces in front. A text such as `"\t"` works too.
- `block = true`: the text becomes a block inside `dst`, and the rest of that file stays yours:

  ```
  # >>> rudy:ignores
  target/
  # <<< rudy:ignores
  ```

  A new block goes to the end of the file, or between the two markers if you have already written them. You can move it. Only the text between
  the markers counts as a local change. Without both markers, the block counts as deleted. `remove` deletes the block, and the file when nothing else
  is left in it. `eject` deletes only the markers. A dependency has at most one block per file. When you rename a dependency, delete the old block.
- `comment = "#"`: the comment style of the markers, for file types rudy does not know. Also `"<!-- -->"`.

A source file that changes outside the range counts as unchanged.

## Updates

| Local vs base | Upstream vs base | Action |
|---|---|---|
| unchanged | unchanged | nothing |
| unchanged | changed | overwrite |
| changed | unchanged | keep local |
| changed | changed | conflict: overwrite, if git has your version |
| deleted | any | keep deleted, report it |

When upstream makes a file executable, or no longer executable, `update` does the same here, also for a modified file. That is never a conflict,
and your own `chmod` does not count as a local change.

A file that already equals the new upstream version is simply recorded.

| Option | Effect |
|---|---|
| `--overwrite` | in a conflict, take the upstream version, even if git does not have yours. Other local changes stay, deleted files stay deleted |
| `--reset` | set everything back to upstream: all local changes are lost, deleted files come back |
| `--keep` | never write over an existing file. One that is not tracked yet stays as it is and is tracked as modified |

After a conflict, git takes over: compare with `git diff`, take your lines back with `git checkout -p`, and commit. If your version of a
conflicting file is not committed, the dependency is skipped and nothing of it is written. `--overwrite` leaves out this check, so your version
is lost.

To keep your file instead, set `on_conflict` at the top of `rudy.toml`, in a `[[dependency]]`, or both. The setting of the dependency wins
over the one at the top, and an option on the command line wins over both.

```toml
on_conflict = "keep" # or "overwrite", the default

[[dependency]]
name = "ui"
on_conflict = "overwrite"
```

With `keep`, the new version goes to `.rudy/incoming/` (`.rudy/blocks/<name>/incoming/` for a block). Edit your file, then run `rudy resolve`.
This also works without git.

A dependency that cannot be fetched is skipped and the others are updated, for example when the server is down, answers with a login page, or a branch is gone.

The same happens when something is in the way of a new file: a file with other content, a file where a directory is needed, or a directory with
files of yours. `add` and `install` then stop before they write anything. Such directories, and files above the path, are never replaced, not
even with `--force` or `--reset`.

When a file or directory no longer exists upstream, `update` deletes its files here too. Files with local changes stay, but are no longer
tracked. `--keep` deletes nothing, `--reset` deletes modified files as well. `rudy.toml` stays as it is: an entry with nothing left upstream is
reported as gone until you remove it, and its files are installed again if they come back. An entry that was never installed is an error, and so is a URL that no longer exists.

`update` exits with 1 when there were conflicts, overwritten or not, or skipped dependencies, `outdated` when there is anything to update. See `on_conflict` for conflicts that were kept.

## Security

rudy never runs what it fetches, and it writes only inside the project: never into a `.git` directory at any depth, and not through symlinks
that lead out of the project. This also holds for a `rudy.toml` or `rudy.lock` that someone else wrote.

What you install can still run later, when it is a script, a Makefile, a CI workflow or an agent skill. So read `git diff` after `rudy add` and
`rudy update`, use only sources you trust, and prefer https: plain `http://` sources can be changed on the way.

## When to use something else

- **Whole directories that you never edit:** [vendir](https://carvel.dev/vendir/). It also fetches GitHub releases, container images and Helm
  charts.
- **A whole repository with its history:** `git subtree`.
- **New projects from a template:** [copier](https://copier.readthedocs.io). It asks for names and settings, and can apply later changes of the
  template.
- **UI components with everything they need:** [shadcn](https://ui.shadcn.com). It also installs the packages a component depends on. rudy only
  copies files.

## Agent skill

`.claude/skills/rudy` teaches coding agents to work with rudy, above all to resolve conflicts. Track it in a project with rudy itself:

```sh
rudy add rudy-skill github:jwbargsten/rudimentary .claude/skills/rudy --dst .claude/skills/rudy
```

## Building

rudy is written in Scala 3 on [Scala Native](https://scala-native.org).

Needs scala-cli, clang, libcurl, zlib, libidn2 and libgit2 1.7 or newer (`brew install libidn2 libgit2`). `make help` lists the targets.

```sh
make dist      # run all checks and build dist/rudy
make install   # copy it to ~/.local/bin
```

As with autoconf, `make install prefix=/usr/local` installs to `/usr/local/bin`. `bindir` sets the directory itself, and `DESTDIR` is put in
front of it for packaging.

`make test-integration` also runs the real binary against git repositories it creates in a temporary directory. It needs git, but no network.
`rudy diff` calls the system's `diff`.

## Releasing

See [RELEASE.md](RELEASE.md).

## License

Apache License 2.0, see `LICENSE`. The licenses of the libraries in the binary are in `THIRD-PARTY-LICENSES`.
