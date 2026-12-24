# Releasing rudy

Your Mac builds and tests the macOS archive, GitHub builds the Linux one. The release stays a draft until both are there.

## You need

- a Mac with Apple Silicon, with scala-cli, clang, and `brew install libgit2 libidn2`
- `gh`, logged in
- an up-to-date `main` without uncommitted changes

## Steps

1. Set `ProgramVersion` in `src/main/scala/org/bargsten/rudy/Cli.scala`, without the `v`, and merge it to `main`.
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

The binaries need the libgit2 of Homebrew in the minor version they were built with. When it goes from 1.9 to 1.10, rudy stops starting for
everyone who upgrades, until there is a new release: raise `ProgramVersion`, run `brew upgrade libgit2` on the Mac, and release.
