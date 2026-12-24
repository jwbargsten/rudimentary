package org.bargsten.rudy

import scala.concurrent.duration.{Duration, DurationInt}

/** Runs the binary as a user would, against git repositories on this machine. `make test-integration` builds and names it. */
class IntegrationSuite extends munit.FunSuite {
  private val binary = sys.env.get("RUDY_BINARY").map(os.Path(_))

  override def munitIgnore: Boolean = binary.isEmpty

  override def munitTimeout: Duration = 1.minute

  final private case class Result(exitCode: Int, out: String, err: String)

  /** The user's git configuration must not matter, neither for git nor for libgit2. */
  final private class Workspace {
    val base: os.Path = os.temp.dir(prefix = "rudy-it")
    private val home = base / "home"
    os.makeDir(home)
    private val env = Map(
      "HOME" -> home.toString,
      "XDG_CONFIG_HOME" -> home.toString,
      "GIT_CONFIG_GLOBAL" -> "/dev/null",
      "GIT_CONFIG_NOSYSTEM" -> "1",
      "GIT_AUTHOR_NAME" -> "t",
      "GIT_AUTHOR_EMAIL" -> "t@example.com",
      "GIT_COMMITTER_NAME" -> "t",
      "GIT_COMMITTER_EMAIL" -> "t@example.com"
    )

    def createRepo(name: String): Directory = {
      val dir = Directory(base / name)
      os.makeDir(dir.path)
      dir.git("init", "-q", "-b", "main")
      dir
    }

    final class Directory(val path: os.Path) {
      def read(file: String): String = os.read(path / os.SubPath(file))
      def write(file: String, content: String): Unit = os.write.over(path / os.SubPath(file), content, createFolders = true)
      def exists(file: String): Boolean = os.exists(path / os.SubPath(file))
      def delete(file: String): Unit = os.remove.all(path / os.SubPath(file))

      def git(args: String*): String = os.proc("git", args).call(cwd = path, env = env, stderr = os.Pipe).out.trim()

      def commit(files: (String, String)*): String = {
        files.foreach(write)
        git("add", "-A")
        git("commit", "-q", "--allow-empty", "-m", "x")
        git("rev-parse", "HEAD")
      }

      def spawn(args: String*): os.SubProcess =
        os.proc(binary.get, args).spawn(cwd = path, env = env, stdin = os.Pipe, stdout = os.Pipe, stderr = os.Pipe)

      def run(args: String*): Result = {
        val result = os.proc(binary.get, args).call(cwd = path, env = env, check = false, stdin = "", stderr = os.Pipe)
        Result(result.exitCode, result.out.text(), result.err.text())
      }

      def rudy(args: String*)(using munit.Location): String = {
        val result = run(args*)
        assertEquals(result.exitCode, 0, s"rudy ${args.mkString(" ")}: $result")
        result.out
      }

      /** Exit code 1, with the text on either output. */
      def rudyFails(args: String*)(expected: String)(using munit.Location): Unit = {
        val result = run(args*)
        assertEquals(result.exitCode, 1, s"rudy ${args.mkString(" ")}: $result")
        assert((result.out + result.err).contains(expected), result.toString)
      }

      def states(): Map[String, String] =
        ujson.read(rudy("status", "--json"))("files").arr.map(f => s"${f("name").str}:${f("path").str}" -> f("state").str).toMap
    }
  }

  test("add, update, and install in a clone of the project") {
    val w = Workspace()
    val upstream = w.createRepo("upstream")
    val first = upstream.commit("lib/a" -> "1", "lib/deep/run.sh" -> "run", "lib/gone" -> "1", "docs/x.md" -> "x1", "other" -> "no")
    (upstream.path / "lib" / "deep" / "run.sh").toIO.setExecutable(true)
    val tagged = upstream.commit()
    upstream.git("tag", "-a", "v1", "-m", "x")
    upstream.git("switch", "-q", "-c", "next")
    upstream.commit("lib/a" -> "next")
    upstream.git("switch", "-q", "main")
    val url = s"git+file://${upstream.path}"
    os.write(w.base / "shared" / "one.txt", "1", createFolders = true)

    val project = w.createRepo("project")
    project.write(
      "rudy.toml",
      s"""# by hand
         |[[dependency]]
         |name = "tagged"
         |source = "$url"
         |tag = "v1"
         |target = "all"
         |
         |[[dependency]]
         |name = "shared"
         |source = "../shared/one.txt"
         |target = "one.txt"
         |""".stripMargin
    )
    project.rudy("update")
    project.rudy("add", "lib", url, "lib", "--dst", "vendor/lib")
    project.rudy("add", "lib", url, "docs/x.md", "--dst", "vendor/")
    project.rudy("add", "next", url, "lib/a", "--branch", "next", "--dst", "next")
    project.rudy("add", "pinned", url, "lib/a", "--ref", first, "--dst", "pinned")
    assertEquals(
      List("vendor/lib/a", "vendor/x.md", "next", "pinned", "all/other", "one.txt").map(project.read),
      List("1", "x1", "next", "1", "no", "1")
    )
    assert((project.path / "vendor" / "lib" / "deep" / "run.sh").toIO.canExecute)
    assert(project.read("rudy.toml").startsWith("# by hand\n"))
    assertEquals(project.states().values.toSet, Set("clean"))
    assert(project.read("rudy.lock").contains(tagged))
    project.rudy("outdated")
    project.commit()

    upstream.git("rm", "-q", "lib/gone")
    upstream.commit("lib/a" -> "2", "lib/new" -> "2")
    project.rudyFails("outdated")("vendor/lib/a: outdated")

    // The clone has no cache. It gets the locked versions, not the latest.
    os.proc("git", "clone", "-q", project.path, w.base / "clone").call(stderr = os.Pipe)
    val clone = w.Directory(w.base / "clone")
    clone.delete("vendor")
    clone.delete("next")
    clone.rudy("install")
    assertEquals((clone.read("vendor/lib/a"), clone.read("vendor/x.md"), clone.read("next")), ("1", "x1", "next"))
    assertEquals(clone.git("status", "--porcelain"), "")

    val report = project.rudy("update", "lib")
    assert(report.contains("vendor/lib/new: added") && report.contains("vendor/lib/gone: deleted, no longer upstream"), report)
    assertEquals((project.read("vendor/lib/a"), project.read("all/lib/a"), project.read("pinned")), ("2", "1", "1"))

    // A file listed by name goes too. Its entry stays, and is no error from now on.
    upstream.git("rm", "-q", "docs/x.md")
    upstream.commit()
    project.rudy("update")
    assertEquals((project.exists("vendor/x.md"), project.read("rudy.toml").contains("docs/x.md")), (false, true))
    assert(project.rudy("update").contains("vendor/x.md: gone upstream"))
    project.rudy("install")

    // A typo skips only its own dependency.
    upstream.commit("lib/a" -> "3")
    os.write.over(w.base / "shared" / "one.txt", "2")
    val manifest = project.read("rudy.toml")
    project.write("rudy.toml", manifest.replace("src = \"lib\"", "src = \"libb\""))
    project.rudyFails("update")("lib: skipped, ")
    assertEquals((project.read("vendor/lib/a"), project.read("one.txt")), ("2", "2"))
    project.write("rudy.toml", manifest)

    project.rudy("eject", "next")
    project.rudy("remove", "lib")
    assertEquals((project.exists("next"), project.exists("vendor/lib/a")), (true, false))
    assertEquals(project.states().keySet.map(_.takeWhile(_ != ':')), Set("tagged", "shared", "pinned"))
    assert(!os.walk(project.path).exists(p => p.last == ".git" && p != project.path / ".git"))
  }

  test("conflicts: resolve, keep, overwrite, reset") {
    val w = Workspace()
    val upstream = w.createRepo("upstream")
    def push(both: String): String = upstream.commit("both" -> s"$both\n", "clean" -> s"$both\n", "mine" -> "1\n")
    push("1")
    val project = w.createRepo("project")
    project.rudy("add", "ui", s"git+file://${upstream.path}", "both", "clean", "mine", "--branch", "main")
    val toml = project.read("rudy.toml")
    project.write("rudy.toml", toml.replace("name = \"ui\"\n", "name = \"ui\"\non_conflict = \"keep\"\n"))
    project.write("both", "local\n")
    project.write("mine", "local\n")

    push("2")
    project.rudyFails("update")("both: conflict")
    assertEquals((project.read("both"), project.read("clean")), ("local\n", "2\n"))
    val conflict = ujson.read(project.rudy("status", "--json"))("files").arr.find(_("state").str == "conflict").get
    assertEquals(List("base", "local", "incoming").map(k => os.read(os.Path(conflict(k).str))), List("1\n", "local\n", "2\n"))
    val diff = project.rudy("diff", "both")
    assert(diff.contains("+local") && diff.contains("+2"), diff)
    project.write("both", "merged\n")
    project.rudy("resolve", "both")
    assertEquals(project.states()("ui:both"), "modified")

    push("3")
    project.write("rudy.toml", toml)
    project.rudyFails("update")("ui: skipped, 'both' changed here and upstream")
    assertEquals(project.read("clean"), "2\n")
    project.rudy("update", "--keep")
    assertEquals((project.read("both"), project.read("clean")), ("merged\n", "2\n"))
    project.commit()
    project.rudyFails("update")("both: overwritten")
    assertEquals((project.read("both"), project.read("clean"), project.read("mine")), ("3\n", "3\n", "local\n"))
    assert(project.git("diff", "both").contains("-merged"))
    project.write("both", "not committed\n")
    push("4")
    project.rudyFails("update", "--overwrite")("both: overwritten")
    assertEquals((project.read("both"), project.read("mine")), ("4\n", "local\n"))

    project.rudyFails("remove", "ui")("locally modified: mine")
    project.rudy("update", "--reset")
    assertEquals(project.read("mine"), "1\n")
    project.rudyFails("update", "--reset", "--keep")("[--overwrite | --reset | --keep]")
  }

  test("parts of files, as files and as blocks") {
    val w = Workspace()
    val upstream = w.createRepo("upstream")
    def push(version: String, unrelated: String): String = upstream.commit(
      "api.md" -> s"# API $unrelated\n\n## Auth\n$version\n\n## Errors\n",
      "steps.yml" -> s"# $unrelated\n    - name: Lint\n      run: $version\n    - name: Test\n"
    )
    push("v1", "a")
    val url = s"git+file://${upstream.path}"
    val project = w.createRepo("project")
    project.write("build.yml", "steps:\n  # >>> rudy:lint\n  # <<< rudy:lint\n  - name: Mine\n")
    project.rudy("add", "auth", url, "api.md", "--range", "/^## Auth/,/^## /", "--dst", "docs/auth.md")
    project.rudy("add", "lint", url, "steps.yml", "--range", "/Lint/,/Test/", "--indent", "2", "--block", "--dst", "build.yml")
    project.rudy("add", "other", url, "steps.yml", "--range", "2,+1", "--block", "--comment", ";", "--dst", "build.yml")
    def expected(version: String): String =
      s"steps:\n  # >>> rudy:lint\n  - name: Lint\n    run: $version\n  # <<< rudy:lint\n  - name: Mine\n\n" +
        "; >>> rudy:other\n    - name: Lint\n; <<< rudy:other\n"
    assertEquals((project.read("docs/auth.md"), project.read("build.yml")), ("## Auth\nv1\n\n", expected("v1")))

    push("v1", "b")
    project.rudy("outdated")
    push("v2", "b")
    project.rudy("update")
    assertEquals((project.read("docs/auth.md"), project.read("build.yml")), ("## Auth\nv2\n\n", expected("v2")))

    project.write("build.yml", "steps:\n")
    project.delete(".rudy")
    project.rudy("install")
    assertEquals(project.states().values.toSet, Set("clean"))
    project.rudy("eject", "other")
    project.rudy("remove", "lint")
    assertEquals(project.read("build.yml"), "steps:\n\n\n    - name: Lint\n")
    project.rudyFails("add", "x", url, "api.md", "--range", "/nope/")("matches /nope/")
  }

  test("commands that run at the same time wait for each other") {
    val w = Workspace()
    val upstream = w.createRepo("upstream")
    val names = (1 to 8).map(i => s"f$i")
    upstream.commit(names.map(n => n -> n)*)
    val project = w.createRepo("project")
    val running = names.map(n => project.spawn("add", n, s"git+file://${upstream.path}", n))
    running.foreach { p =>
      p.waitFor()
      assertEquals(p.exitCode(), 0, p.stderr.text())
    }
    assertEquals(project.states(), names.map(n => s"$n:$n" -> "clean").toMap)
  }
}
