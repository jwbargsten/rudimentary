package org.bargsten.rudy

import java.time.Instant

class FormatSuite extends munit.FunSuite {
  private val ui =
    """# the design system
      |[[dependency]]
      |name = "ui"
      |source = "github:acme/ui" # ours
      |branch = "main"
      |files = [
      |  { src = "button.tsx", dst = "src/button.tsx" }, # one
      |  # icons
      |  { src = "icons", dst = "src/icons" }
      |]
      |""".stripMargin
  private val hello = "# greeting\n[[dependency]]\nname = \"hello\"\nsource = \"https://example.com/i.svg\"\ndst = \"i.svg\"\n"

  private def mapping(path: String, to: String): Mapping = Mapping(os.SubPath(path), os.SubPath(to))

  test("the lockfile survives a round trip") {
    val clean = LockedFile(
      "a",
      os.SubPath("a \"b\" \\ü.txt"),
      Source.Url("https://example.com/a?b=c"),
      Version.Default,
      "sha256:1",
      os.SubPath("a"),
      "https://example.com/a?b=c",
      Instant.parse("2026-12-21T21:12:00Z"),
      "sha256:1",
      "sha256:1",
      None
    )
    val conflict = clean.copy(
      name = "b",
      source = Source.GitHub("acme", "ui"),
      version = Version.Tag("v1"),
      localHash = "sha256:2",
      incoming = Some(Incoming("abc", "https://example.com/x", Instant.parse("2026-12-22T00:00:00Z"), "sha256:3"))
    )
    val text = Lockfile.render(List(conflict, clean))
    assert(text.contains("\nversion = 1\n") && text.contains("state = \"conflict\"") && text.contains("tag = \"v1\""), text)
    assertEquals(Lockfile.parse(text), Right(List(clean, conflict)))
    assert(Lockfile.parse(text.replace("version = 1", "version = 2")).isLeft)
    assert(Lockfile.parse(text.replace("version = 1", "")).isLeft)
  }

  test("edits keep the user's comments") {
    val both = s"$ui\n$hello"
    assertEquals(Manifest.remove(both, "ui"), Right(hello))
    assertEquals(Manifest.remove(both, "hello").map(_.stripTrailing), Right(ui.stripTrailing))
    assertEquals(
      Manifest.addFiles(both, "ui", List(mapping("card.tsx", "src/card.tsx"))),
      Right(both.replace("\"src/icons\" }\n", "\"src/icons\" },\n  { src = \"card.tsx\", dst = \"src/card.tsx\" },\n"))
    )
    val tools = Dependency("tools", Source.Local("../shared"), Version.Default, List(mapping("a", "a"), mapping("b c", "b")))
    assertEquals(Manifest.append(both, tools).flatMap(Manifest.parse).map(_.find(_.name == "tools")), Right(Some(tools)))

    val inline = "[[dependency]]\nname = \"ui\"\nsource = \"github:acme/ui\"\nfiles = [{ src = \"a\", dst = \"a\" }]\n"
    assert(Manifest.parse(inline).isRight)
    assert(Manifest.addFiles(inline, "ui", List(mapping("b", "b"))).isLeft)
  }

  test("bad manifests are rejected") {
    val bad = Map(
      "typo in key" -> ui.replace("branch", "brunch"),
      "no files" -> ui.take(ui.indexOf("files = ")),
      "dst and files" -> ui.replace("branch = \"main\"", "dst = \"x\""),
      "branch and tag" -> ui.replace("branch = \"main\"", "branch = \"main\"\ntag = \"v1\""),
      "short commit" -> ui.replace("branch = \"main\"", "ref = \"7fd1a60\""),
      "escapes the project" -> ui.replace("src/button.tsx", "../button.tsx"),
      "absolute" -> ui.replace("src/button.tsx", "/etc/passwd"),
      "reserved" -> ui.replace("src/button.tsx", ".git/hooks/pre-commit"),
      "unknown source" -> ui.replace("github:", "svn:"),
      "overlap" -> ui.replace("src/button.tsx", "src/icons/button.tsx"),
      "overlap across" -> (ui + hello.replace("\"i.svg\"", "\"src\"")),
      "branch of a URL" -> (hello + "branch = \"main\"\n"),
      "bad name" -> hello.replace("\"hello\"", "\"a b\""),
      "same name twice" -> (hello + hello.replace("i.svg", "j.svg")),
      "table form" -> "[dependencies.ui]\nsource = \"github:acme/ui\"\ndst = \"ui\"\n",
      "not TOML" -> "[[dependency"
    )
    assert(Manifest.parse(ui + hello).isRight)
    bad.foreach((name, text) => assert(Manifest.parse(text).isLeft, name))
  }

  test("sources") {
    val good = List("github:a/b", "gitlab:a/b/c", "git+ssh://git@host/a/b.git", "https://h/@scope/x", "./a", "../a", "/a", "..")
    good.foreach(v => assertEquals(Source.parse(v).map(_.toString), Right(v)))
    List("github:a/b@v1", "gitlab:a", "git+https://me:secret@host/a.git", "a/b", "~/a", "").foreach(v => assert(Source.parse(v).isLeft, v))
  }
}
