# Releasing rudy

Your Mac builds and tests the macOS archive, GitHub builds the Linux one. The release stays a draft until both are there.

## You need

- a Mac with Apple Silicon, with scala-cli, clang, and `brew install libgit2 libidn2`
- `gh`, logged in
- an up-to-date `main` without uncommitted changes

## Steps

1. Set `ProgramVersion` in `src/main/scala/org/bargsten/rudy/Cli.scala`, without the `v`, and merge it to `main`. If the dependencies in
   `project.scala` changed since the last release, bring `THIRD-PARTY-LICENSES` up to date, also for what they bring along.
2. Build, tag and start the Linux build:

   ```sh
   git switch main && git pull
   make VERSION=v0.1.0 release
   gh run watch
   ```

   The tag is made only after lint and all tests have passed on the Mac.
3. When the workflow is done, publish:

   ```sh
   make VERSION=v0.1.0 publish
   ```

   This adds the macOS archive and `SHA256SUMS` to the draft, makes it public and prints the checksums.
4. In the tap `jwbargsten/homebrew-misc`, put the version and both checksums into `Formula/rudy.rb`. Then try it:

   ```sh
   brew update && brew install jwbargsten/misc/rudy
   brew test jwbargsten/misc/rudy
   ```

To try the whole way first, use a release candidate such as `v0.1.0-rc1`. It becomes a prerelease, `ProgramVersion` stays `0.1.0`, and the tap
is left alone.

## When something fails

| What | Do |
|---|---|
| build or tests on the Mac | nothing was tagged: fix it, merge, run `release` again |
| the workflow, for a reason outside the code | run `release` again, it reuses the tag |
| the workflow, because of the code | fix it, merge, and use a new tag, such as the next `-rc` |
| `publish` | run it again |
| "already has a release or a draft" | run `publish`, or delete the draft: `gh release delete v0.1.0` |

`gh run view --log-failed` shows the log of a failed workflow. Never move a tag that was public: the checksums in the formula would no longer
match.

## When Homebrew updates libgit2

The binaries load the libgit2 of Homebrew and need the minor version they were built with. 1.9.7 to 1.9.8 is harmless. After 1.9 to 2.0, rudy
no longer starts for everyone who upgrades. To see what Homebrew has:

```sh
brew update && brew info libgit2 | head -1
```

1. Repair the formula first, without a new release of rudy. Homebrew often keeps the old version as a formula of its own, such as
   `libgit2@1.8`. If there is a `libgit2@1.9`, let `Formula/rudy.rb` depend on it, and let its `install` point the binary to the folder of that
   formula. Add `revision 1`, so that `brew upgrade` installs it again. This has not been tried yet: test it on macOS and on Linux.
2. Then move to the new version: run `brew upgrade libgit2` and `make test-integration` on the Mac, adapt `Git.scala` and
   `src/main/native/rudy_git.c`, and make a normal release. The formula depends on `libgit2` again, without `revision`.

Without a formula for the old version, only step 2 helps, and it is urgent.

libgit2 2.0.0 was released on 2026-12-19. On 2026-12-24, Homebrew still had 1.9.8.
