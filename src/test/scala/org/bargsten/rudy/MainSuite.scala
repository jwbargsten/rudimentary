package org.bargsten.rudy

import error.DecodeError

class MainSuite extends munit.FunSuite {
  private def findErrors(args: String*): List[String] = Cli.parse(args.toList).left.toOption.toList.flatMap(_.errors)

  test("options may stand anywhere") {
    val source = Source.GitHub("a", "b")
    val add = new CliCommand.Add("ui", source, List("x", "y"), Some("d/"), Version.Tag("v1"), None, Some("\t"), true, None, false)
    val options = List("--dst", "d/", "--tag", "v1", "--indent", "\\t", "--block")
    for (args <- List(options ++ List("ui", "github:a/b", "x", "y"), List("ui", "github:a/b", "x", "y") ++ options))
      assertEquals(Cli.parse("add" :: args), Right(add))
    val paths = List.tabulate(2000)(n => s"p$n")
    assertEquals(
      Cli.parse("add" :: "ui" :: "github:a/b" :: paths),
      Right(add.copy(paths = paths, dst = None, version = Version.Default, indent = None, block = false))
    )
    assertEquals(Cli.parse(List("update", "ui", "--keep")), Right(CliCommand.Update(List("ui"), UpdateMode.Keep)))
    assertEquals(Cli.parse(List("--version")), Right(CliCommand.PrintVersion))
    assertEquals(Cli.renderVersion(Some("abc1234")), s"${Cli.ProgramVersion} (abc1234)")
    assertEquals(Cli.renderVersion(None), Cli.ProgramVersion)
    assertEquals(Cli.parse(List("update")), Right(CliCommand.Update(Nil, UpdateMode.Safe)))
  }

  test("invalid command lines") {
    val repeated = List("--dst was given more than once")
    assertEquals(findErrors("add", "ui", "./src", "a", "--dst", "d1/", "b", "--dst", "d2/"), repeated)
    assertEquals(findErrors("add", "ui", "./src", "--comment", "--", "--dst=d1/", "--dst", "d2/"), repeated)
    assertEquals(findErrors("add", "ui", "./src", "--block", "--comment", "--"), Nil)
    assertEquals(findErrors("add", "ui", "nonsense").map(_.takeWhile(_ != ':')), List("invalid source 'nonsense'"))
    for (args <- List(Nil, List("nope"), List("add", "ui"), List("remove"), List("update", "--nope"), List("install", "x")))
      assert(findErrors(args*).nonEmpty, args)
    for (args <- List(List("update", "--reset", "--keep"), List("add", "ui", "github:a/b", "x", "--tag", "v1", "--branch", "main")))
      assert(findErrors(args*).nonEmpty, args)
  }

  test("help for all commands or for one") {
    def readHelp(args: String*): String = Cli.parse(args.toList).left.toOption.filter(_.errors.isEmpty).mkString
    val table = "rudy update --keep        stays"
    assert(readHelp("--help").contains(table))
    val update = readHelp("update", "--help")
    assert(update.contains("Usage: rudy update") && update.contains(table) && !update.contains("--dst"), update)
    assert(readHelp("add", "ui", "--help").contains("--dst"))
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
