package org.bargsten.rudy

import error.{ForbiddenError, NotFoundError}

class SnippetSuite extends munit.FunSuite {
  private val dst = os.SubPath("a.md")
  private val api = "# API\n\n## Auth\nUse a token.\nTokens expire.\n\n## Errors\nErrors are JSON."

  private def extract(text: String, range: String, indent: Option[Long | String] = None, block: Boolean = false): String = {
    val lines = Option.when(range.nonEmpty)(LineRange.parseOption(range).toTry.get)
    val snippet = Snippet.of(lines, indent, block, None, dst).toTry.get
    String(snippet.extract(RemoteFile("a", text.getBytes("UTF-8"), false)).content, "UTF-8")
  }

  test("ranges") {
    val auth = "## Auth\nUse a token.\nTokens expire.\n"
    assertEquals(extract(api, "3,5"), auth)
    assertEquals(extract(api, "/^## Auth/,+3"), auth)
    assertEquals(extract(api, "/^## Auth/,/^## /"), auth + "\n")
    assertEquals(extract(api, "/^## Auth/,/expire/+"), auth)
    assertEquals(extract(api, "/^## Errors/"), "## Errors\nErrors are JSON.")
    assertEquals(extract("a,b\r\nü/c\r\nd", "/a,b$/,/ü/c$/+"), "a,b\r\nü/c\r\n")
    for (range <- List("/nope/", "/^## Auth/,/nope/", "/^## Errors/,3", "3,99", "/Errors/,+9", "99"))
      intercept[NotFoundError](extract(api, range))
    for (range <- List("", "0", "5,3", "+3", "/a/+", "/(/", "a,b", "1,2,3")) assert(LineRange.parseOption(range).isLeft, range)
    intercept[ForbiddenError](Snippet(None, Some(""), None).extract(RemoteFile("a", Array(-1, 10), false)))
  }

  test("indent replaces what all lines share") {
    val yaml = "    - a:\n\n        b\n      \n    - c\n"
    assertEquals(extract(yaml, "", Some(0L)), "- a:\n\n    b\n\n- c\n")
    assertEquals(extract(yaml, "", Some(2L)), "  - a:\n\n      b\n\n  - c\n")
    assertEquals(extract("\t\ta\n\t  b\n", "", Some("\t\t")), "\t\t\ta\n\t\t  b\n")
    assertEquals(extract("a\n  b", "", Some(2L), block = true), "  a\n    b\n")
  }

  test("a block leaves the rest of the file alone") {
    val path = os.SubPath("x.yml")
    val snippet = Snippet.of(None, Some(2L), true, None, path).toTry.get
    val block = "  # >>> rudy:ci\n  a\n  # <<< rudy:ci\n"
    assertEquals(Block.write("", "ci", path, "  a\n", snippet), block)
    assertEquals(Block.write("mine", "ci", path, "  a\n", snippet), s"mine\n\n$block")
    val around = s"top\r\n${block}bottom"
    assertEquals(Block.write(around, "ci", path, "  b\n", snippet), around.replace("  a\n", "  b\n"))
    assertEquals(Block.read(around, "ci", path), Some("  a\n"))
    assertEquals(Block.read(around, "c", path), None)
    assertEquals(Block.remove(around, "ci", path), "top\r\nbottom")
    assertEquals(Block.removeMarkers(around, "ci", path), "top\r\n  a\nbottom")
    // Another comment style is found and replaced.
    assertEquals(Block.write("<!-- >>> rudy:ci -->\n<!-- <<< rudy:ci -->\n", "ci", path, "  a\n", snippet), block)

    for (damaged <- List("# >>> rudy:ci\n", "# <<< rudy:ci\n# >>> rudy:ci\n", block + block))
      intercept[ForbiddenError](Block.read(damaged, "ci", path))
    intercept[ForbiddenError](Block.write("", "ci", path, block, snippet))
  }

  test("comment styles") {
    val styles = Map(".gitignore" -> "#", "ci/x.YML" -> "#", "Main.scala" -> "//", "README.md" -> "<!-- -->", "a.css" -> "/* */")
    styles.foreach((name, style) => assertEquals(CommentStyle.find(os.SubPath(name)), Some(style)))
    val json = os.SubPath("a.json")
    assert(Snippet.of(None, None, true, None, json).isLeft)
    assertEquals(Snippet.of(None, None, true, Some("//"), json), Right(Snippet(None, None, Some("//"))))
    assert(Snippet.of(None, None, false, Some("//"), json).isLeft)
  }
}
