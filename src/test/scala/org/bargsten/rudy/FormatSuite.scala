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
  private val hello = "# greeting\n[[dependency]]\nname = \"hello\"\nsource = \"https://example.com/i.svg\"\ntarget = \"i.svg\"\n"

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
    val block = clean.copy(
      name = "c",
      path = os.SubPath("x.css"),
      snippet = Snippet(
        Some(LineRange(Bound.Match("^\\s*\"a\"", false), Some(Bound.Match("b/c", true)))),
        Some("\t"),
        Some("/* */")
      ),
      empty = true
    )
    val text = Lockfile.render(List(block, conflict, clean))
    assert(text.contains("\nversion = 1\n") && text.contains("state = \"conflict\"") && text.contains("tag = \"v1\""), text)
    assertEquals(Lockfile.parse(text), Right(List(clean, conflict, block)))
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
    assertEquals(Manifest.append(both, tools).flatMap(Manifest.parse).map(_.dependencies.find(_.name == "tools")), Right(Some(tools)))

    val range = LineRange(Bound.Line(2), Some(Bound.Count(3)))
    val blocks = List(
      Mapping(os.SubPath("a"), os.SubPath(".gitignore"), Snippet(Some(range), None, Some("#"))),
      Mapping(os.SubPath("b"), os.SubPath("x.json"), Snippet(None, Some("  "), Some("//")))
    )
    val withBlocks = Manifest.addFiles(both, "ui", blocks).toTry.get
    assert(withBlocks.contains("dst = \".gitignore\", range = [2, \"+3\"], block = true },"), withBlocks)
    assert(withBlocks.contains("dst = \"x.json\", indent = 2, block = true, comment = \"//\" },"), withBlocks)
    val ignores = Dependency("ignores", Source.Url("https://example.com/i"), Version.Default, List(blocks.head.copy(src = os.sub)))
    assert(Manifest.append(withBlocks, ignores).exists(_.endsWith("target = \".gitignore\"\nrange = [2, \"+3\"]\nblock = true\n")))

    val inline = "[[dependency]]\nname = \"ui\"\nsource = \"github:acme/ui\"\nfiles = [{ src = \"a\", dst = \"a\" }]\n"
    assert(Manifest.parse(inline).isRight)
    assert(Manifest.addFiles(inline, "ui", List(mapping("b", "b"))).isLeft)
  }

  test("the setting of a dependency wins over the one for all") {
    val text = s"on_conflict = \"overwrite\"\n\n$ui\n${hello}on_conflict = \"keep\"\n"
    val manifest = Manifest.parse(text).toTry.get
    assertEquals(manifest.chooseMode("ui", UpdateMode.Safe), UpdateMode.Overwrite)
    assertEquals(manifest.chooseMode("hello", UpdateMode.Safe), UpdateMode.Safe)
    assertEquals(manifest.chooseMode("hello", UpdateMode.Overwrite), UpdateMode.Overwrite)
    assertEquals(manifest.chooseMode("ui", UpdateMode.Keep), UpdateMode.Keep)
    assertEquals(Manifest.remove(text, "ui").map(_.takeWhile(_ != '\n')), Right("on_conflict = \"overwrite\""))
    assert(Manifest.addFiles(text, "ui", List(mapping("b", "b"))).isRight)
  }

  test("bad manifests are rejected") {
    val bad = Map(
      "typo in key" -> ui.replace("branch", "brunch"),
      "no files" -> ui.take(ui.indexOf("files = ")),
      "target and files" -> ui.replace("branch = \"main\"", "target = \"x\""),
      "branch and tag" -> ui.replace("branch = \"main\"", "branch = \"main\"\ntag = \"v1\""),
      "short commit" -> ui.replace("branch = \"main\"", "ref = \"7fd1a60\""),
      "escapes the project" -> ui.replace("src/button.tsx", "../button.tsx"),
      "absolute" -> ui.replace("src/button.tsx", "/etc/passwd"),
      "reserved" -> ui.replace("src/button.tsx", ".git/hooks/pre-commit"),
      "unknown source" -> ui.replace("github:", "svn:"),
      "overlap" -> ui.replace("src/button.tsx", "src/icons/button.tsx"),
      "overlap across" -> (ui + hello.replace("\"i.svg\"", "\"src\"")),
      "block over a whole file" -> (ui + hello.replace("\"i.svg\"", "\"src/button.tsx\"\nblock = true")),
      "two blocks of one dependency" -> ui
        .replace("src/button.tsx\"", "a.md\", block = true")
        .replace("src/icons\"", "a.md\", block = true"),
      "block option next to files" -> ui.replace("branch = \"main\"", "block = true"),
      "block as text" -> (hello + "block = \"yes\"\n"),
      "bad range" -> (hello + "range = [5, 3]\n"),
      "range is no list" -> (hello + "range = 5\n"),
      "bad on_conflict" -> (hello + "on_conflict = \"merge\"\n"),
      "bad indent" -> (hello + "indent = \"x\"\n"),
      "branch of a URL" -> (hello + "branch = \"main\"\n"),
      "bad name" -> hello.replace("\"hello\"", "\"a b\""),
      "same name twice" -> (hello + hello.replace("i.svg", "j.svg")),
      "table form" -> "[dependencies.ui]\nsource = \"github:acme/ui\"\ntarget = \"ui\"\n",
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
