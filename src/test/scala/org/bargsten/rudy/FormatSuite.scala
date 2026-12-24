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
    val time = Instant.parse("2026-12-21T21:12:00Z")
    val url = Origin(Source.Url("https://example.com/a?branch=c#d"), Version.Default, None, time)
    val v1 = Origin(Source.GitHub("acme", "ui"), Version.Tag("v1"), Some("abc"), time)
    val v2 = Origin(Source.GitHub("acme", "ui"), Version.Branch("fix/#12"), Some("def"), time.plusSeconds(1))
    val snippet = Snippet(
      Some(LineRange(Bound.Match("^\\s*\"a\"", false), Some(Bound.Match("b/c", true)))),
      Some("\t"),
      Some("/* */")
    )
    def version(origin: Origin, hash: String): LockedVersion = LockedVersion(origin, os.SubPath("a"), hash, Snippet.Whole)
    val lockfile = Lockfile(
      List(
        LockedFile("a", os.SubPath("a \"b\" \\ü.txt"), version(url, "sha256:1"), None),
        LockedFile("b", os.SubPath("clean"), version(v2, "sha256:2").copy(executable = true), None),
        // Another path and range than the base: neither may leak into the other.
        LockedFile(
          "b",
          os.SubPath("x.css"),
          version(v1, "1").copy(snippet = snippet),
          Some(LockedVersion(v2, os.SubPath("z"), "3", snippet.copy(indent = None)))
        )
      ),
      List(EmptyEntry("b", v2, mapping("gone", "to/gone")))
    )
    val text = Lockfile.render(lockfile)
    assert(text.contains("source = \"github:acme/ui?tag=v1#abc\"") && text.contains("source = \"github:acme/ui?branch=fix/#12#def\""), text)
    assert(text.contains("hash = \"sha256:2\", executable = true }"), text)
    val noVersion = Lockfile(List(LockedFile("a", os.SubPath("a"), version(v1.copy(version = Version.Default), "1"), None)), Nil)
    assert(Lockfile.render(noVersion).contains("source = \"github:acme/ui#abc\""))
    assertEquals(Lockfile.parse(Lockfile.render(noVersion)), Right(noVersion))
    assert(Lockfile.parse(text.replace("?tag=v1#abc", "")).isLeft)
    val parsed = Lockfile.parse(text).map(l => l.copy(files = l.files.sortBy(_.target.toString)))
    assertEquals(parsed, Right(lockfile.copy(files = lockfile.files.sortBy(_.target.toString))))
    assertEquals(Lockfile.render(lockfile.copy(files = lockfile.files.reverse)), text)
    assert(Lockfile.parse(text.replace("version = 2", "version = 3")).isLeft)
    assert(Lockfile.parse("version = 1\n\n[[file]]\nname = \"a\"\n").left.exists(_.msg.contains("old format")))
    assert(Lockfile.parse(text.replace("path = \"clean\"", "path = \"x.css\", block = true")).isLeft)
  }

  test("new entries go to their sorted place, if the others are sorted") {
    def names(text: String): List[String] = text.linesIterator.filter(_.startsWith("name")).map(_.split('"')(1)).toList
    def add(text: String, name: String): String =
      Manifest.add(text, Dependency(name, Source.Local("../x"), Version.Default, List(mapping(name, name)))).toTry.get
    val sorted = add(add(add("on_conflict = \"keep\"\n", "m"), "z"), "a")
    assertEquals(names(sorted), List("a", "m", "z"))
    // Only lines are added.
    val withComment = sorted.replace("[[dependency]]\nname = \"m\"", "# about m\n[[dependency]]\nname = \"m\"")
    val more = add(withComment, "b")
    assertEquals(names(more), List("a", "b", "m", "z"))
    assertEquals(more.linesIterator.toList.diff(withComment.linesIterator.toList).size, 7)
    assert(more.contains("]\n\n# about m\n[[dependency]]\nname = \"m\""), more)
    assertEquals(names(add(add("", "z") + "\n" + add("", "a"), "m")), List("z", "a", "m"))

    val unsorted = ui.replace("\"button.tsx\"", "\"zebra.tsx\"")
    val lines = Manifest.addFiles(unsorted, "ui", List(mapping("b", "b"))).toTry.get.linesIterator.toList
    assertEquals(lines.takeRight(3), List("  { src = \"icons\", dst = \"src/icons\" },", "  { src = \"b\", dst = \"b\" },", "]"))
  }

  test("edits keep the user's comments") {
    val both = s"$ui\n$hello"
    assertEquals(Manifest.remove(both, "ui"), Right(hello))
    assertEquals(Manifest.remove(both, "hello").map(_.stripTrailing), Right(ui.stripTrailing))
    assertEquals(
      Manifest.addFiles(both, "ui", List(mapping("card.tsx", "src/card.tsx"))),
      Right(both.replace("  # icons\n", "  { src = \"card.tsx\", dst = \"src/card.tsx\" },\n  # icons\n"))
    )
    val tools = Dependency("tools", Source.Local("../shared"), Version.Default, List(mapping("a", "a"), mapping("b c", "b")))
    assertEquals(Manifest.add(both, tools).flatMap(Manifest.parse).map(_.dependencies.find(_.name == "tools")), Right(Some(tools)))

    val range = LineRange(Bound.Line(2), Some(Bound.Count(3)))
    val blocks = List(
      Mapping(os.SubPath("a"), os.SubPath(".gitignore"), Snippet(Some(range), None, Some("#"))),
      Mapping(os.SubPath("b"), os.SubPath("x.json"), Snippet(None, Some("  "), Some("//")))
    )
    val withBlocks = Manifest.addFiles(both, "ui", blocks).toTry.get
    assert(withBlocks.contains("dst = \".gitignore\", range = [2, \"+3\"], block = true },"), withBlocks)
    assert(withBlocks.contains("dst = \"x.json\", indent = 2, block = true, comment = \"//\" },"), withBlocks)
    val ignores = Dependency("ignores", Source.Url("https://example.com/i"), Version.Default, List(blocks.head.copy(src = os.sub)))
    assert(Manifest.add(withBlocks, ignores).exists(_.endsWith("target = \".gitignore\"\nrange = [2, \"+3\"]\nblock = true\n")))

    val inline = "[[dependency]]\nname = \"ui\"\nsource = \"github:acme/ui\"\nfiles = [{ src = \"a\", dst = \"a\" }]\n"
    assert(Manifest.parse(inline).isRight)
    assert(Manifest.addFiles(inline, "ui", List(mapping("b", "b"))).isLeft)
  }

  test("the setting of a dependency wins over the one for all") {
    val text = s"on_conflict = \"overwrite\"\n\n$ui\n${hello}on_conflict = \"keep\"\n"
    val manifest = Manifest.parse(text).toTry.get
    assertEquals(manifest.chooseMode("ui", UpdateMode.Safe), UpdateMode.Overwrite)
    assertEquals(Manifest.parse(ui).toTry.get.chooseMode("ui", UpdateMode.Safe), UpdateMode.Overwrite)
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
      "reserved in other case" -> ui.replace("src/button.tsx", ".GIT/hooks/pre-commit"),
      "reserved with ignored characters" -> ui.replace("src/button.tsx", ".g\u200cit/hooks/pre-commit"),
      "reserved further down" -> ui.replace("src/button.tsx", "vendor/.git/config"),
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
