package org.bargsten.rudy

import error.{ForbiddenError, NotFoundError, UpstreamError}

class ProjectSuite extends munit.FunSuite {
  private val repo = Source.GitHub("acme", "ui")

  private final class Setup {
    val remote: FakeUpstream = FakeUpstream()
    val root: os.Path        = os.temp.dir()
    val project: Project     = Project(root, remote.upstream)

    def read(path: String): String                 = os.read(root / os.SubPath(path))
    def write(path: String, content: String): Unit = os.write.over(root / os.SubPath(path), content)
    def add(path: String, to: String): List[Report] =
      project.add(repo, Some("main"), Some(os.SubPath(path)), os.SubPath(to), force = false)
    def update(mode: UpdateMode = UpdateMode.Safe, paths: String*): Map[String, String] =
      toOutcomes(project.update(paths.toList.map(os.SubPath(_)), mode))
    def states(): Map[String, FileState] = project.readStatus().files.map(f => f.file.path.toString -> f.state).toMap
  }

  private def toOutcomes(reports: List[Report]): Map[String, String] = reports.map(r => r.path.toString -> r.outcome).toMap

  test("add, lose files, install the locked version") {
    val s        = Setup()
    val longName = "deep/" + "directory/" * 15 + "x" * 120 + ".txt"
    s.remote.push("acme/ui", "main", "sha1", "lib/a.txt" -> "a1", "lib/run.sh" -> "run", s"lib/$longName" -> "long", "libs" -> "no")
    s.remote.serveUrl("https://example.com/c.yml", "c1")

    s.add("lib", "vendor/lib")
    s.project.add(Source.Url("https://example.com/c.yml"), None, None, os.SubPath("ci/c.yml"), force = false)
    assertEquals(s.states().keySet, Set("vendor/lib/a.txt", "vendor/lib/run.sh", s"vendor/lib/$longName", "ci/c.yml"))
    assert((s.root / os.SubPath("vendor/lib/run.sh")).toIO.canExecute)

    s.remote.push("acme/ui", "main", "sha2", "lib/a.txt" -> "a2")
    os.remove.all(s.root / "vendor")
    os.remove.all(s.root / ".rudy")
    s.write("ci/c.yml", "mine")
    val outcomes = toOutcomes(s.project.install())
    assertEquals(outcomes("vendor/lib/a.txt"), "restored")
    assertEquals(outcomes("ci/c.yml"), "modified")
    assertEquals(s.read("vendor/lib/a.txt"), "a1")
    assertEquals(s.read(s"vendor/lib/$longName"), "long")
    assert((s.root / os.SubPath("vendor/lib/run.sh")).toIO.canExecute)

    os.remove(s.root / "ci" / "c.yml")
    os.remove.all(s.root / ".rudy")
    s.remote.serveUrl("https://example.com/c.yml", "c2")
    intercept[UpstreamError](s.project.install())
    assert(!os.exists(s.root / "ci" / "c.yml"))
  }

  test("update through a conflict to its resolution") {
    val s = Setup()
    s.remote.push("acme/ui", "main", "sha1", "d/clean" -> "1", "d/mine" -> "1", "d/both" -> "1", "d/deleted" -> "1", "d/gone" -> "1")
    s.add("d", "d")
    s.write("d/mine", "local")
    s.write("d/both", "local")
    os.remove(s.root / "d" / "deleted")

    s.remote.push("acme/ui", "main", "sha2", "d/clean" -> "2", "d/mine" -> "1", "d/both" -> "2", "d/deleted" -> "2", "d/new" -> "2")
    assertEquals(
      s.update(),
      Map(
        "d/clean"   -> "updated",
        "d/mine"    -> "modified, no upstream change",
        "d/both"    -> "conflict",
        "d/deleted" -> "deleted, not restored",
        "d/gone"    -> "deleted upstream, file kept",
        "d/new"     -> "added"
      )
    )
    assertEquals((s.read("d/clean"), s.read("d/both"), s.read("d/gone")), ("2", "local", "1"))
    assertEquals(s.update()("d/both"), "conflict")

    val status = s.project.readStatus().files.find(_.file.path == os.SubPath("d/both")).get
    assertEquals(status.state, FileState.Conflict)
    assertEquals((status.base.map(os.read), status.incoming.map(os.read)), (Some("1"), Some("2")))

    os.remove.all(s.root / ".rudy")
    val diff = s.project.diff(os.SubPath("d/both"))
    assert(diff.contains("+local") && diff.contains("+2"), diff)

    s.write("d/both", "merged")
    s.project.resolve(os.SubPath("d/both"))
    intercept[NotFoundError](s.project.resolve(os.SubPath("d/both")))
    assertEquals(s.states()("d/both"), FileState.Modified)
    assertEquals(s.update()("d/both"), "modified, no upstream change")

    s.remote.push("acme/ui", "main", "sha3", "d/both" -> "3")
    assertEquals(s.update(UpdateMode.Keep, "d/both"), Map("d/both" -> "kept, upstream changed"))
    assertEquals(s.read("d/both"), "merged")
    assertEquals(s.update(UpdateMode.Force, "d/both"), Map("d/both" -> "updated"))
    assertEquals((s.read("d/both"), s.states()("d/both")), ("3", FileState.Clean))
  }

  test("nothing is overwritten or deleted by accident") {
    val s = Setup()
    s.remote.push("acme/ui", "main", "sha1", "a" -> "1", "b" -> "1")
    s.write("a", "precious")
    intercept[ForbiddenError](s.add("a", "a"))
    assertEquals((s.read("a"), os.exists(s.root / "rudy.toml")), ("precious", false))

    s.add("b", "b")
    s.write("b", "local")
    intercept[ForbiddenError](s.project.remove(os.SubPath("b"), force = false))
    s.project.eject(os.SubPath("b"))
    assertEquals((s.read("b"), s.states()), ("local", Map.empty))
    assert(!s.read("rudy.toml").contains("[[dependency]]"))

    s.write("b", "1")
    s.add("b", "b")
    s.project.remove(os.SubPath("b"), force = false)
    assert(!os.exists(s.root / "b"))
  }

  test("a hand-edited manifest is applied by update, not by install") {
    val s = Setup()
    s.remote.push("acme/ui", "main", "sha1", "a" -> "1")
    s.remote.push("acme/ui", "v2", "sha2", "a" -> "2")
    s.add("a", "a")
    s.write("rudy.toml", s.read("rudy.toml").replace("main", "v2"))
    intercept[ForbiddenError](s.project.install())
    assertEquals(s.update(), Map("a" -> "updated"))

    s.write("rudy.toml", "")
    assertEquals(s.update(), Map("a" -> "no longer in rudy.toml, file kept"))
    assertEquals((s.read("a"), s.states()), ("2", Map.empty))
  }

  test("GitLab projects in nested groups") {
    val s      = Setup()
    val source = Source.parse("gitlab:acme/web/ui").toTry.get
    s.remote.pushGitLab("acme/web/ui", "HEAD", "sha1", "a" -> "1")
    s.project.add(source, None, Some(os.SubPath("a")), os.SubPath("a"), force = false)
    s.remote.pushGitLab("acme/web/ui", "HEAD", "sha2", "a" -> "2")
    assertEquals(s.update(), Map("a" -> "updated"))
    assertEquals(s.read("a"), "2")
    assert(s.read("rudy.lock").contains("source = \"gitlab:acme/web/ui\""))
  }

  test("any git repository, without a checkout") {
    val s      = Setup()
    val origin = os.temp.dir()
    def git(args: String*): String =
      os.proc("git", "-c", "user.name=t", "-c", "user.email=t@example.com", "-c", "commit.gpgsign=false", args).call(cwd = origin, stderr = os.Pipe).out.trim()
    def commit(files: (String, String)*): String = {
      files.foreach((path, content) => os.write.over(origin / os.SubPath(path), content, createFolders = true))
      (origin / "lib" / "run.sh").toIO.setExecutable(true)
      git("add", ".")
      git("commit", "-q", "-m", "x")
      git("rev-parse", "HEAD")
    }
    git("init", "-q", "-b", "main")
    val first = commit("lib/a" -> "1", "lib/deep/run.sh" -> "", "lib/run.sh" -> "run", "other" -> "no")
    git("tag", "-a", "v1", "-m", "v1")
    val source = Source.parse(s"git+file://$origin").toTry.get

    def add(ref: Option[String], path: String, to: String) =
      s.project.add(source, ref, Some(os.SubPath(path)), os.SubPath(to), force = false)
    add(None, "lib", "lib")
    add(Some("v1"), "lib/a", "pinned")
    intercept[NotFoundError](add(Some("nope"), "lib", "x"))
    intercept[NotFoundError](add(None, "nofile", "x"))
    assertEquals(os.walk(s.root / "lib").filter(os.isFile).map(_.relativeTo(s.root).toString).toSet, Set("lib/a", "lib/deep/run.sh", "lib/run.sh"))
    assert((s.root / "lib" / "run.sh").toIO.canExecute && !(s.root / "lib" / "a").toIO.canExecute)
    assert(!os.walk(s.root).exists(_.last == ".git"))
    assertEquals(s.project.readStatus().files.map(_.file.resolved).toSet, Set(first))

    commit("lib/a" -> "2")
    os.remove.all(s.root / ".rudy")
    os.remove(s.root / "lib" / "a")
    s.project.install()
    assertEquals(s.read("lib/a"), "1")
    s.update()
    assertEquals((s.read("lib/a"), s.read("pinned")), ("2", "1"))
  }

  test("an unreachable upstream leaves everything as it was") {
    val s = Setup()
    s.remote.push("acme/ui", "main", "sha1", "a" -> "1")
    s.add("a", "a")
    val lock = s.read("rudy.lock")
    s.remote.goOffline()
    intercept[NotFoundError](s.update())
    assertEquals((s.read("a"), s.read("rudy.lock")), ("1", lock))
  }
}
