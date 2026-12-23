package org.bargsten.rudy

import java.time.Instant

import error.DecodeError

class FormatSuite extends munit.FunSuite {
  private val button = "[[dependency]]\nsource = \"github:acme/ui\"\nref = \"main\"\npath = \"button.tsx\"\nto = \"src/button.tsx\"\n"

  test("the lockfile survives a round trip") {
    val clean = LockedFile(
      os.SubPath("a \"b\" \\ü.txt"),
      Source.Url("https://example.com/a?b=c"),
      None,
      "sha256:1",
      os.SubPath("a"),
      "https://example.com/a?b=c",
      Instant.parse("2026-12-21T21:12:00Z"),
      "sha256:1",
      "sha256:1",
      None
    )
    val conflict = clean.copy(
      path = os.SubPath("z"),
      source = Source.GitHub("acme", "ui"),
      requested = Some("main"),
      localHash = "sha256:2",
      incoming = Some(Incoming("abc", "https://example.com/x", Instant.parse("2026-12-22T00:00:00Z"), "sha256:3"))
    )
    val text = Lockfile.render(List(conflict, clean))
    assert(text.contains("state = \"conflict\""), text)
    assertEquals(Lockfile.parse(text), Right(List(clean, conflict)))
  }

  test("removing a dependency keeps the user's comments") {
    val second = "# icons\n[[dependency]]\nsource = \"https://example.com/i.svg\"\nto = \"i.svg\"\n"
    val text   = s"# my things\n\n$button\n$second"
    assertEquals(Manifest.remove(text, os.SubPath("src/button.tsx")), s"# my things\n\n$second")
    assertEquals(Manifest.remove(text, os.SubPath("i.svg")).stripTrailing, s"# my things\n\n$button\n# icons".stripTrailing)
  }

  test("bad manifests are rejected") {
    val bad = Map(
      "typo in key"         -> button.replace("path", "pth"),
      "missing to"          -> button.replace("to = ", "# "),
      "escapes the project" -> button.replace("src/button.tsx", "../button.tsx"),
      "absolute"            -> button.replace("src/button.tsx", "/etc/passwd"),
      "reserved"            -> button.replace("src/button.tsx", ".git/hooks/pre-commit"),
      "unknown source"      -> button.replace("github:", "svn:"),
      "overlap"             -> (button + button.replace("src/button.tsx", "src")),
      "path in a URL"       -> button.replace("github:acme/ui", "https://example.com/x"),
      "not TOML"            -> "[[dependency"
    )
    bad.foreach((name, text) => assert(Manifest.parse(text).isLeft, name))
  }

  test("a ref follows github sources only") {
    val repo = Source.GitHub("acme", "ui")
    assertEquals(Source.parseWithRef("github:acme/ui@feature/x@1"), Right((repo, Some("feature/x@1"))))
    assertEquals(Source.parseWithRef("github:acme/ui"), Right((repo, None)))
    assertEquals(Source.parseWithRef("https://a.b/@scope/x"), Right((Source.Url("https://a.b/@scope/x"), None)))
    val ssh = Source.Git("ssh://git@host/a/b.git")
    assertEquals(Source.parseWithRef("git+ssh://git@host/a/b.git"), Right((ssh, None)))
    assertEquals(Source.parseWithRef("git+ssh://git@host/a/b.git@feature/x"), Right((ssh, Some("feature/x"))))
    assert(Source.parse("git+https://me:secret@host/a.git").isLeft)
    assert(Source.parseWithRef("github:acme/ui@").left.exists(_.isInstanceOf[DecodeError]))
  }
}
