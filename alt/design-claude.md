Here's a design for your source identifiers:

**Format:** `<type>+<url>[?<params>][#<pin>]`

The `#<pin>` portion is the **integrity anchor** — the piece that makes it reproducible (commit hash, content hash, etc.).

---

**Source types:**

**`file+`** — A single file.
```
file+file:///home/user/config.yaml
file+file:///home/user/config.yaml#sha256:abcdef123456
```
The hash pins the exact file contents for reproducibility.

**`dir+`** — A local directory.
```
dir+file:///home/user/my-package
dir+file:///home/user/my-package#sha256:abcdef123456
```
Hash could be over a deterministic snapshot of the directory contents (e.g., sorted tree hash like Git does).

**`git+`** — A Git repository.
```
git+https://github.com/user/repo.git#a1b2c3d4e5f6
git+ssh://git@github.com/user/repo.git#a1b2c3d4e5f6
git+https://github.com/user/repo.git?branch=main#a1b2c3d4e5f6
git+https://github.com/user/repo.git?tag=v1.0#a1b2c3d4e5f6
git+https://github.com/user/repo.git?rev=a1b2c3d4#a1b2c3d4e5f6
```
Query params express *intent* (what the user asked for), the `#hash` is the *resolved* commit. This distinction matters — `?branch=main` can resolve to different commits over time, but the lockfile pins the exact commit.

**`git+` with subdirectory:**
```
git+https://github.com/user/monorepo.git?path=packages/foo#a1b2c3d4e5f6
git+https://github.com/user/monorepo.git?tag=v1.0&path=packages/foo#a1b2c3d4e5f6
```
`path` is a query param pointing to the subdirectory within the repo.

**`url+`** — A downloadable artifact (tarball, zip, etc.).
```
url+https://example.com/package-1.0.tar.gz#sha256:abcdef123456
url+https://example.com/releases/latest.zip#sha256:abcdef123456
```
Hash pins the downloaded content. Essential here since URLs can serve different content over time.

---

**Query parameters summary:**

| Param | Applies to | Meaning |
|---|---|---|
| `branch` | `git+` | Git branch name |
| `tag` | `git+` | Git tag |
| `rev` | `git+` | Specific Git revision (short or full) |
| `path` | `git+`, `url+` | Subdirectory within the source |

You could extend `path` to `url+` as well, for cases where someone downloads an archive and only needs a subdirectory within it.

---

**Design principles:**

- **Query params = user intent.** What they wrote in the manifest. Mutable references like branches.
- **Fragment (`#`) = resolved pin.** What the lockfile freezes. Immutable — commit hashes or content hashes.
- **The lockfile always has the `#pin`.** The manifest may only have query params. Resolution fills in the pin.
- **Multiple query params** are `&`-separated, standard URL style: `?tag=v1.0&path=src/core`.
- **Params are order-independent** — always serialize them sorted alphabetically for deterministic output.

---

**Lockfile entry example:**

```toml
[[package]]
name = "my-dep"
version = "1.2.0"
source = "git+https://github.com/user/monorepo.git?path=packages/foo&tag=v1.2.0#e3b0c44298fc1c14"
checksum = "sha256:9f86d081884c7d659a2feaa0c55ad015a3bf4f1b2b0b822cd15d6c15b0f00a08"
```

The `checksum` here could be over the *extracted* contents (what you actually use), while the `#pin` in the source identifies *how to fetch it*. This gives you two layers of integrity — fetch correctness and content correctness.

Want me to flesh out the manifest side (how users declare these dependencies before resolution)?



Good idea — this lets you depend on a *slice* of a file or entity. Here's how to extend the query params:

---

**Range query parameters:**

| Param | Applies to | Meaning | Example |
|---|---|---|---|
| `lines` | `file+`, `url+` | Line range (1-indexed, inclusive) | `lines=10:50` |
| `regex` | `file+`, `url+` | Match content by regex | `regex=%5E%23%20Chapter` (URL-encoded `^# Chapter`) |
| `start` | `file+`, `url+` | Begin extraction at regex match | `start=%5E%23%23%20API` |
| `end` | `file+`, `url+` | End extraction at regex match (inclusive) | `end=%5E%23%23%20` |
| `path` | `git+`, `url+`, `dir+` | Subdirectory or file within source | `path=src/config.yaml` |

These can be combined. `path` selects the file within a multi-file source, then `lines`/`regex`/`start`+`end` select within that file.

---

**Range types in detail:**

**Line range — `lines=`**
```
file+file:///home/user/data.csv?lines=1:100#sha256:abc123
file+file:///home/user/data.csv?lines=50:#sha256:abc123       # line 50 to end
file+file:///home/user/data.csv?lines=:20#sha256:abc123       # start to line 20
```

**Regex match — `regex=`**
Extracts all lines matching the pattern:
```
file+file:///etc/config.ini?regex=%5E%5Bserver%5D#sha256:abc123
```
(Matches lines starting with `[server]`)

**Start/end boundaries — `start=` and `end=`**
Extracts a block between two regex anchors. `start` is inclusive (the matched line is included), `end` is exclusive by default (the matched line is *not* included — it acts as a boundary marker):
```
file+file:///docs/spec.md?start=%5E%23%23%20Authentication&end=%5E%23%23%20#sha256:abc123
```
This grabs everything from the `## Authentication` heading up to (but not including) the next `##` heading.

You can use just `start=` (to end of file) or just `end=` (from beginning):
```
file+file:///data.txt?start=%5EBEGIN#sha256:abc123
file+file:///data.txt?end=%5EEND#sha256:abc123
```

**Combinations:**
```
# Subdirectory file in a git repo, lines 10-50
git+https://github.com/user/repo.git?path=config/rules.txt&lines=10:50#a1b2c3d4

# Downloaded archive, specific file, regex-bounded section
url+https://example.com/docs.tar.gz?path=spec.md&start=%5E%23+API&end=%5E%23+#sha256:abc123
```

---

**Encoding rules:**

Regex values must be **URL-encoded** (percent-encoded) since they'll contain special characters:

| Character | Encoded |
|---|---|
| `^` | `%5E` |
| `[` | `%5B` |
| `]` | `%5D` |
| `.` | `%2E` |
| `*` | `%2A` |
| `+` | `%2B` |
| ` ` (space) | `%20` |

---

**What the checksum covers:**

This is an important design decision. I'd recommend:

- The **`#pin`** (fragment) checksums the **full source** (entire file, entire commit).
- The **`checksum`** field in the lockfile checksums the **extracted slice** — what you actually use after applying the range.

This way you can detect both "the source file changed" and "the extracted content changed" independently.

```toml
[[package]]
name = "api-spec"
version = "2024.1"
source = "file+file:///docs/spec.md?start=%5E%23%23%20Auth&end=%5E%23%23%20#sha256:fullfilehash"
checksum = "sha256:extractedsectionhash"
```

---

**Conflict priority:**

If someone specifies conflicting params, define a clear precedence: `lines` and `start`/`end` are mutually exclusive. `regex` can combine with `lines` (filter matched lines within a range) or with `start`/`end` (filter matched lines within a section). You'll want to document and validate this.

Want me to design the manifest syntax for how users declare these ranges before resolution?
