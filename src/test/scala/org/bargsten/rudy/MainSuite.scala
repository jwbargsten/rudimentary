package org.bargsten.rudy

import error.DecodeError

class MainSuite extends munit.FunSuite {
  test("options may follow paths") {
    assertEquals(
      Main.moveOptionsFirst(List("add", "ui", "github:a/b", "README", "--dst", "docs/", "--range", "1,2", "--block")),
      List("add", "--dst", "docs/", "--range", "1,2", "--block", "ui", "github:a/b", "README")
    )
  }

  test("destinations") {
    val repo = Source.GitHub("a", "b")
    def choose(source: Source, paths: List[String], to: Option[String]): List[(String, String)] =
      Main.chooseMappings(source, paths, to).map(m => (m.src.toString, m.dst.toString))
    assertEquals(choose(repo, List("x/a", "y"), None), List("x/a" -> "a", "y" -> "y"))
    assertEquals(choose(repo, List("x/a", "y"), Some("d/")), List("x/a" -> "d/a", "y" -> "d/y"))
    assertEquals(choose(repo, List("x/a"), Some("d")), List("x/a" -> "d"))
    assertEquals(choose(Source.Url("https://h/p/f.yml?raw=1"), Nil, Some("ci/")), List("" -> "ci/f.yml"))
    assertEquals(choose(Source.Local("../shared/x.sh"), Nil, None), List("" -> "x.sh"))
    intercept[DecodeError](choose(repo, List("a", "b"), Some("d")))
    intercept[DecodeError](choose(repo, Nil, None))
    intercept[DecodeError](choose(Source.Url("https://h"), Nil, None))
  }
}
