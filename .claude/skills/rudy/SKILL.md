---
name: rudy
description: "Vendor files with the rudy CLI: install files, directories or snippets from git repositories, URLs or local paths, and track where they came from. Use when a project has a rudy.toml or rudy.lock, before editing a file listed there, when updating or resolving conflicts in vendored files, or when copying files or agent skills from another repository."
---

# rudy

rudy works like a package manager for single files. `rudy.toml` says what is wanted, `rudy.lock` which exact version is installed. A
**dependency** is a named collection of files from one source.

Run rudy in the directory that has `rudy.toml`. `rudy --help` lists all commands and options.

rudy never merges. Three versions of a file matter: **base** (upstream as installed), **local** (on disk) and **incoming** (newer upstream
that conflicts with local changes). Merging them is your job.

## Add

```sh
rudy add ui github:acme/ui registry/button.tsx --branch main --dst src/components/
rudy add review github:acme/skills review --dst .claude/skills/review
rudy add tools git+ssh://git@example.com/tools.git ci --tag v2 --dst ci
rudy add ignores https://example.com/scala.gitignore --dst .gitignore --block
```

- A second `add` with the same name and source adds files to that dependency.
- `--dst dir/` puts the file into the directory. For a source directory, `--dst` is the new name of the directory itself.
- Private repositories: `git+ssh://`, or `GITHUB_TOKEN` / `GITLAB_TOKEN` for `github:` / `gitlab:`. `git+https://` has no login.
- `--range` takes part of a file: `'/^## Auth/,/^## /'` stops before the end match, a trailing `+` includes it. On a branch, use regexes,
  since line numbers shift.
- `--block` puts the text between two marker comments in a file that otherwise stays the user's.

Done when `rudy status` shows the new files as `clean`. Commit `rudy.toml` and `rudy.lock` together with the files.

## Change

- **What is installed** (version, paths, range): edit `rudy.toml`, then `rudy update <name>`. rudy alone writes `rudy.lock`.
- **A tracked file:** edit it like any other. It becomes `modified`, and the next upstream change to it becomes a conflict. For a change that
  everyone should get, propose changing it upstream instead.
- **Inside a block:** keep both marker lines. Text outside them is not tracked.
- **After changing `dst` or renaming a dependency:** the old file or block stays behind, with any local changes. Carry those
  over to the new one, then delete the old one by hand.

## Update

1. `rudy outdated` shows what would change and writes nothing. Exit code 1 means there is something to update.
2. `rudy update`, or `rudy update <name>…`. Exit code 1 means conflicts or skipped dependencies: read the output, it names each one.
3. Resolve every conflict as below. For `skipped`, fix the cause it states, usually a wrong path, branch or missing access.
   When a file is in the way, move it, or use `--keep` to keep it as a modified copy.

Done when `rudy status` shows no `conflict` and every skipped dependency is fixed or reported to the user. Files deleted upstream are deleted
here too, so check what used them.

## Resolve a conflict

1. `rudy diff <file>` shows base→local (the project's changes) and base→incoming (upstream's changes). It also downloads versions missing
   from the cache.
2. `rudy status --json` has the paths of `base`, `local` and `incoming` for each file with `"state": "conflict"`. For a block, base and
   incoming hold only the text of the block, `local` is the whole file.
3. Edit the local file so that it has upstream's changes and keeps the intent of the project's. When both changed the same thing in
   incompatible ways, ask the user.
4. `rudy resolve <file>`. It checks nothing: it only records that the file now builds on incoming, so run it after the merge.

Done when `rudy diff <file>` shows only the changes the project wants to keep.

With `rudy update --overwrite`, or `on_conflict = "overwrite"` in `rudy.toml`, upstream's version is written over the file instead. Then use
`git diff` to bring the project's changes back. There is nothing to `resolve`.

## Ask first

These delete local changes without a way back, unless they are committed: `update --reset`, `add --force`, `remove --force`. Show the user
`rudy diff <name>` and get their consent.

## A fresh clone

`rudy install` restores missing files at the locked version, and leaves existing ones alone. When it says that `rudy.lock` does not match
`rudy.toml`, somebody edited `rudy.toml` without updating: run `rudy update`.
