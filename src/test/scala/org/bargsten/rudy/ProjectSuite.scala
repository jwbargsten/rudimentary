package org.bargsten.rudy

import error.{ForbiddenError, NotFoundError, UpstreamError}

class ProjectSuite extends munit.FunSuite {
  private val repo = Source.GitHub("acme", "ui")
  private val main = Version.Branch("main")
  private val Main = "refs/heads/main"

  final private class Setup {
    private val base: os.Path = os.temp.dir()
    val root: os.Path = base / "project"
    val shared: os.Path = base / "shared"
    os.makeDir(root)
    val remote: FakeUpstream = FakeUpstream(root)
    val project: Project = Project(root, remote.upstream)

    def read(path: String): String = os.read(root / os.SubPath(path))
    def write(path: String, content: String): Unit = os.write.over(root / os.SubPath(path), content)
    def add(name: String, source: Source, version: Version, files: (String, String)*): List[Report] =
      project.add(
        name,
        source,
        version,
        files.toList.map((path, to) => Mapping(if (path.isEmpty) os.sub else os.SubPath(path), os.SubPath(to))),
        force = false
      )
    def update(names: String*): Map[String, String] = toOutcomes(project.update(names.toList, UpdateMode.Safe))
    def keepOnConflict(): Unit = write("rudy.toml", "on_conflict = \"keep\"\n")
    def outdated(): Map[String, String] = toOutcomes(project.findOutdated(Nil))
    def states(): Map[String, FileState] = project.readStatus().files.map(f => f.file.path.toString -> f.state).toMap
  }

  private def toOutcomes(reports: List[Report]): Map[String, String] =
    reports.map(r => r.path.fold(r.name)(_.toString) -> r.outcome).toMap

  test("add, lose files, install the locked version") {
    val s = Setup()
    val longName = "deep/" + "directory/" * 15 + "x" * 120 + ".txt"
    s.remote.push("acme/ui", Main, "sha1", "lib/a.txt" -> "a1", "lib/run.sh" -> "run", s"lib/$longName" -> "long", "libs" -> "no")
    s.remote.serveUrl("https://example.com/c.yml", "c1")

    s.add("lib", repo, main, "lib" -> "vendor/lib")
    s.add("ci", Source.Url("https://example.com/c.yml"), Version.Default, "" -> "ci/c.yml")
    assertEquals(s.states().keySet, Set("vendor/lib/a.txt", "vendor/lib/run.sh", s"vendor/lib/$longName", "ci/c.yml"))
    assert((s.root / os.SubPath("vendor/lib/run.sh")).toIO.canExecute)

    s.remote.push("acme/ui", Main, "sha2", "lib/a.txt" -> "a2")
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
    s.keepOnConflict()
    s.remote.push("acme/ui", Main, "sha1", "d/clean" -> "1", "d/mine" -> "1", "d/both" -> "1", "d/deleted" -> "1", "d/gone" -> "1")
    s.add("d", repo, main, "d" -> "d")
    s.write("d/mine", "local")
    s.write("d/both", "local")
    os.remove(s.root / "d" / "deleted")
    assertEquals(s.outdated(), Map.empty)

    s.remote.push("acme/ui", Main, "sha2", "d/clean" -> "2", "d/mine" -> "1", "d/both" -> "2", "d/deleted" -> "2", "d/new" -> "2")
    val lock = s.read("rudy.lock")
    assertEquals(
      s.outdated(),
      Map(
        "d/clean" -> "outdated, sha1 → sha2",
        "d/both" -> "outdated and modified, sha1 → sha2",
        "d/deleted" -> "outdated and deleted, sha1 → sha2",
        "d/gone" -> "deleted upstream",
        "d/new" -> "new"
      )
    )
    assertEquals((s.read("rudy.lock"), s.read("d/clean")), (lock, "1"))
    assertEquals(
      s.update(),
      Map(
        "d/clean" -> "updated",
        "d/mine" -> "modified, no upstream change",
        "d/both" -> "conflict",
        "d/deleted" -> "deleted, not restored",
        "d/gone" -> "deleted, no longer upstream",
        "d/new" -> "added"
      )
    )
    assertEquals((s.read("d/clean"), s.read("d/both"), os.exists(s.root / "d" / "gone")), ("2", "local", false))
    assertEquals(s.update()("d/both"), "conflict")

    val status = s.project.readStatus().files.find(_.file.path == os.SubPath("d/both")).get
    assertEquals(status.state, FileState.Conflict)
    assertEquals((status.base.map(os.read), status.incoming.map(os.read)), (Some("1"), Some("2")))

    os.remove.all(s.root / ".rudy")
    val diff = s.project.diff("d/both")
    assert(diff.contains("+local") && diff.contains("+2"), diff)
    assertEquals(s.project.diff("d").linesIterator.count(_.startsWith("+++")), 4)

    s.write("d/both", "merged")
    s.project.resolve("d")
    intercept[NotFoundError](s.project.resolve("d/both"))
    assertEquals(s.states()("d/both"), FileState.Modified)
    assertEquals(s.update()("d/both"), "modified")

    s.remote.push("acme/ui", Main, "sha3", "d/both" -> "3")
    assertEquals(toOutcomes(s.project.update(List("d"), UpdateMode.Keep))("d/both"), "kept, upstream changed")
    assertEquals(s.read("d/both"), "merged")
    assertEquals(toOutcomes(s.project.update(List("d"), UpdateMode.Reset))("d/both"), "updated")
    assertEquals((s.read("d/both"), s.states()("d/both")), ("3", FileState.Clean))
  }

  test("nothing is overwritten or deleted by accident") {
    val s = Setup()
    s.remote.push("acme/ui", Main, "sha1", "a" -> "1", "b" -> "1")
    s.write("a", "precious")
    intercept[ForbiddenError](s.add("a", repo, main, "a" -> "a"))
    assertEquals((s.read("a"), os.exists(s.root / "rudy.toml")), ("precious", false))

    s.add("b", repo, main, "b" -> "b")
    s.write("b", "local")
    intercept[ForbiddenError](s.project.remove("b", force = false))
    s.project.eject("b")
    assertEquals((s.read("b"), s.states(), s.read("rudy.toml")), ("local", Map.empty, ""))

    s.write("b", "1")
    s.add("b", repo, main, "b" -> "b")
    s.project.remove("b", force = false)
    assert(!os.exists(s.root / "b"))
  }

  test("a name collects files, and limits update to them") {
    val s = Setup()
    s.remote.push("acme/ui", Main, "sha1", "a" -> "1", "b" -> "1", "c" -> "1")
    s.add("ui", repo, main, "a" -> "a")
    s.add("ui", repo, Version.Default, "b" -> "b")
    s.add("other", repo, main, "c" -> "c")
    assertEquals(s.project.readStatus().files.map(f => f.file.name -> f.file.base.origin.version).toSet, Set("ui" -> main, "other" -> main))
    intercept[ForbiddenError](s.add("ui", repo, Version.Tag("v1"), "c" -> "d"))
    intercept[ForbiddenError](s.add("ui", Source.GitHub("acme", "x"), main, "c" -> "d"))

    s.remote.push("acme/ui", Main, "sha2", "a" -> "2", "b" -> "2", "c" -> "2")
    assertEquals(s.update("ui"), Map("a" -> "updated", "b" -> "updated"))
    assertEquals(s.read("c"), "1")
    intercept[NotFoundError](s.update("nope"))
  }

  test("a hand-edited manifest is applied by update, not by install") {
    val s = Setup()
    s.remote.push("acme/ui", Main, "sha1", "a" -> "1", "b" -> "1")
    s.remote.push("acme/ui", "refs/tags/v2", "sha2", "a" -> "2", "b" -> "2")
    s.add("a", repo, main, "a" -> "a")
    s.write(
      "rudy.toml",
      s.read("rudy.toml").replace("branch = \"main\"", "tag = \"v2\"").replace(",\n]\n", ",\n{ src = \"b\", dst = \"b\" }]\n")
    )
    intercept[ForbiddenError](s.project.install())
    assertEquals(s.update(), Map("a" -> "updated", "b" -> "added"))

    s.write("rudy.toml", s.read("rudy.toml").replace("name = \"a\"", "name = \"renamed\""))
    intercept[ForbiddenError](s.project.install())
    assertEquals(s.update(), Map("a" -> "clean", "b" -> "clean"))
    assertEquals(s.project.readStatus().files.map(_.file.name).distinct, List("renamed"))

    s.write("rudy.toml", "")
    assertEquals(s.update()("a"), "no longer in rudy.toml, file kept")
    assertEquals((s.read("a"), s.states()), ("2", Map.empty))
  }

  test("an update without changes leaves the lockfile as it is") {
    val s = Setup()
    s.keepOnConflict()
    s.remote.serveUrl("https://example.com/a", "1")
    s.remote.serveUrl("https://example.com/b", "1")
    s.add("a", Source.Url("https://example.com/a"), Version.Default, "" -> "a")
    s.add("b", Source.Url("https://example.com/b"), Version.Default, "" -> "b")
    s.write("b", "local")
    s.remote.serveUrl("https://example.com/b", "2")
    s.update()
    val old = "2020-01-01T00:00:00Z"
    val lock = s.read("rudy.lock").replaceAll("fetched_at = [^ ,\n]+", s"fetched_at = $old")
    s.write("rudy.lock", lock)
    assertEquals(s.update(), Map("a" -> "clean", "b" -> "conflict"))
    assertEquals(s.read("rudy.lock"), lock)

    s.remote.serveUrl("https://example.com/a", "2")
    s.update("a")
    assert(s.project.readStatus().files.find(_.file.name == "a").get.file.base.origin.fetchedAt.toString > old)
  }

  test("local directories and files") {
    val s = Setup()
    os.write(s.shared / "ci" / "run.sh", "1", createFolders = true)
    os.write(s.shared / "ci" / ".git" / "config", "no", createFolders = true)
    os.write(s.shared / "one.txt", "1")
    os.symlink(s.shared / "ci" / "link", s.shared / "one.txt")
    (s.shared / "ci" / "run.sh").toIO.setExecutable(true)
    s.add("ci", Source.Local("../shared"), Version.Default, "ci" -> "ci")
    s.add("one", Source.Local("../shared/one.txt"), Version.Default, "" -> "docs/one.txt")
    s.add("twice", Source.Local("../shared"), Version.Default, "ci" -> "t1", "ci/run.sh" -> "t2")
    assertEquals(s.states().keySet, Set("ci/run.sh", "docs/one.txt", "t1/run.sh", "t2"))
    s.project.remove("twice", force = false)
    intercept[NotFoundError](s.add("x", Source.Local("../nope"), Version.Default, "" -> "x"))
    intercept[NotFoundError](s.add("x", Source.Local("../shared/one.txt"), Version.Default, "one.txt" -> "x"))
    assertEquals(s.states(), Map("ci/run.sh" -> FileState.Clean, "docs/one.txt" -> FileState.Clean))
    assert((s.root / "ci" / "run.sh").toIO.canExecute)

    os.write.over(s.shared / "ci" / "run.sh", "2")
    assertEquals(s.outdated().keySet, Set("ci/run.sh"))
    assertEquals(s.update(), Map("ci/run.sh" -> "updated", "docs/one.txt" -> "clean"))
    os.remove(s.root / "ci" / "run.sh")
    os.remove.all(s.shared)
    assertEquals(toOutcomes(s.project.install())("ci/run.sh"), "restored")
  }

  test("blocks share a file with the user and other dependencies") {
    val s = Setup()
    s.keepOnConflict()
    val url = Source.Url("https://example.com/ignores")
    val gitignore = os.SubPath(".gitignore")
    def block(range: String): Snippet = Snippet.of(Some(LineRange.parseOption(range).toTry.get), None, true, None, gitignore).toTry.get
    def push(sha: String, scala: String, rest: String): Unit =
      s.remote.push("acme/ui", Main, sha, "ignore" -> s"$rest\n# scala\n$scala\n# end\n", "dir/a" -> "1")
    def addScala(): List[Report] =
      s.project.add("scala", repo, main, List(Mapping(os.SubPath("ignore"), gitignore, block("/# scala/,/# end/"))), force = false)
    push("sha1", "target/", "x")
    s.remote.serveUrl("https://example.com/ignores", "\n.DS_Store")
    s.write(".gitignore", "# >>> rudy:scala\n# <<< rudy:scala\nmine")
    addScala()
    s.project.add("mac", url, Version.Default, List(Mapping(os.sub, gitignore, block("2"))), force = false)
    val scala = "# >>> rudy:scala\n# scala\ntarget/\n# <<< rudy:scala\n"
    val mac = "# >>> rudy:mac\n.DS_Store\n# <<< rudy:mac\n"
    assertEquals(s.read(".gitignore"), s"${scala}mine\n\n$mac")
    intercept[ForbiddenError](
      s.project.add("dir", repo, main, List(Mapping(os.SubPath("dir"), gitignore, block("1"))), force = false)
    )

    // Only the picked lines and the text between the markers count.
    s.write(".gitignore", s.read(".gitignore").replace("mine", "mine too"))
    push("sha2", "target/", "y")
    assertEquals(s.outdated(), Map.empty)
    push("sha3", "target/\n.bsp/", "y")
    assertEquals(s.outdated(), Map(".gitignore" -> "outdated, sha1 → sha3"))
    assertEquals(s.update("scala"), Map(".gitignore" -> "updated"))
    assertEquals(s.read(".gitignore"), s"${scala.replace("target/\n", "target/\n.bsp/\n")}mine too\n\n$mac")

    s.write(".gitignore", s.read(".gitignore").replace(".bsp/", ".bsp/local"))
    push("sha4", "out/", "y")
    assertEquals(s.update("scala"), Map(".gitignore" -> "conflict"))
    os.remove.all(s.root / ".rudy")
    val diff = s.project.diff("scala")
    assert(diff.contains("+.bsp/local") && diff.contains("+out/") && !diff.contains("mine"), diff)
    s.project.resolve("scala")
    assertEquals(
      s.project.readStatus().files.map(f => f.file.name -> f.state).toMap,
      Map("scala" -> FileState.Modified, "mac" -> FileState.Clean)
    )

    s.write(".gitignore", s"mine\n$mac")
    os.remove.all(s.root / ".rudy")
    s.project.install()
    assertEquals(s.read(".gitignore"), s"mine\n$mac\n${scala.replace("target/", "out/")}")

    val before = s.read(".gitignore") -> s.read("rudy.lock")
    s.write(".gitignore", before._1.replace("# <<< rudy:mac\n", ""))
    push("sha5", "new/", "y")
    intercept[ForbiddenError](s.update())
    assertEquals(s.read("rudy.lock"), before._2)
    s.write(".gitignore", before._1)

    s.project.eject("mac")
    assertEquals(s.read(".gitignore"), s"mine\n.DS_Store\n\n${scala.replace("target/", "out/")}")
    s.write(".gitignore", scala.replace("target/", "out/"))
    s.project.remove("scala", force = false)
    assert(!os.exists(s.root / ".gitignore"))
  }

  test("a changed range is a new version of the same file") {
    val s = Setup()
    s.keepOnConflict()
    s.remote.push("acme/ui", Main, "sha1", "a" -> "1\n2\n3\n")
    s.add("a", repo, main, "a" -> "a")
    def setRange(from: String, to: String): Unit = s.write("rudy.toml", s.read("rudy.toml").replace(from, to))
    setRange("dst = \"a\"", "dst = \"a\", range = [2]")
    intercept[ForbiddenError](s.project.install())
    assertEquals(s.update(), Map("a" -> "updated"))
    assertEquals(s.read("a"), "2\n3\n")

    s.write("a", "local\n")
    setRange("[2]", "[3]")
    assertEquals(toOutcomes(s.project.update(Nil, UpdateMode.Keep)), Map("a" -> "kept, upstream changed"))
    assertEquals(s.update(), Map("a" -> "conflict"))
    os.remove(s.root / "a")
    setRange("[3]", "[1]")
    assertEquals(s.update(), Map("a" -> "deleted, not restored"))
    s.project.install()
    assertEquals(s.read("a"), "1\n2\n3\n")
  }

  test("upstream wins a conflict, if git has the local version") {
    val s = Setup()
    def git(args: String*): Unit =
      os.proc("git", "-c", "user.name=t", "-c", "user.email=t@example.com", "-c", "commit.gpgsign=false", args)
        .call(cwd = s.root, stderr = os.Pipe)
    def commit(): Unit = {
      git("add", "-f", "d")
      git("commit", "-q", "-m", "x")
    }
    def push(sha: String, both: String): Unit =
      s.remote.push("acme/ui", Main, sha, "d/both" -> both, "d/clean" -> both, "d/mine" -> "1", "d/deleted" -> both, "o" -> both)
    push("sha1", "1")
    s.add("o", repo, main, "o" -> "o")
    s.add("d", repo, main, "d" -> "d")
    s.write("d/both", "local")
    s.write("d/mine", "local")
    os.remove(s.root / "d" / "deleted")
    push("sha2", "2")
    def verifySkipped(): Unit = {
      val outcomes = s.update()
      assert(outcomes("d").startsWith("skipped, 'd/both' changed here and upstream"), outcomes)
      assertEquals(outcomes.keySet, Set("d", "o"))
    }

    // No repository, not tracked, only staged, changed after the commit.
    verifySkipped()
    assertEquals(s.read("o"), "2")
    git("init", "-q")
    verifySkipped()
    git("add", "d")
    verifySkipped()
    commit()
    s.write("d/both", "local 2")
    verifySkipped()
    assertEquals((s.read("d/both"), s.read("d/clean")), ("local 2", "1"))

    commit()
    val toml = s.read("rudy.toml")
    s.write("rudy.toml", "on_conflict = \"keep\"\n" + toml)
    assertEquals(s.update()("d/both"), "conflict")
    s.write("rudy.toml", toml)
    val outcomes = Map("d/both" -> Project.Overwritten, "d/clean" -> "clean", "d/mine" -> "modified, no upstream change", "o" -> "clean")
    assertEquals(s.update(), outcomes + ("d/deleted" -> "deleted, not restored"))
    assertEquals((s.read("d/both"), s.read("d/mine"), s.states()("d/both")), ("2", "local", FileState.Clean))

    // The option needs no commit, but settles only conflicts.
    s.write("d/both", "local 3")
    push("sha2b", "2b")
    verifySkipped()
    assertEquals(toOutcomes(s.project.update(Nil, UpdateMode.Overwrite))("d/both"), Project.OverwrittenForGood)
    assertEquals((s.read("d/both"), s.read("d/mine"), os.exists(s.root / "d" / "deleted")), ("2b", "local", false))

    // The overwritten file is as good as upstream, it needs no commit to follow the next version.
    push("sha3", "3")
    assertEquals(s.update()("d/both"), "updated")
    assertEquals(toOutcomes(s.project.update(Nil, UpdateMode.Reset))("d/deleted"), "updated")
    assertEquals((s.read("d/mine"), s.read("d/deleted")), ("1", "3"))
  }

  test("GitLab projects in nested groups") {
    val s = Setup()
    val source = Source.parse("gitlab:acme/web/ui").toTry.get
    s.remote.pushGitLab("acme/web/ui", "HEAD", "sha1", "a" -> "1")
    s.add("a", source, Version.Default, "a" -> "a")
    s.remote.pushGitLab("acme/web/ui", "HEAD", "sha2", "a" -> "2")
    assertEquals(s.update(), Map("a" -> "updated"))
    assertEquals(s.read("a"), "2")
  }

  test("any git repository, without a checkout") {
    val s = Setup()
    val origin = os.temp.dir()
    def git(args: String*): String =
      os.proc("git", "-c", "user.name=t", "-c", "user.email=t@example.com", "-c", "commit.gpgsign=false", args)
        .call(cwd = origin, stderr = os.Pipe)
        .out
        .trim()
    def commit(files: (String, String)*): String = {
      files.foreach((path, content) => os.write.over(origin / os.SubPath(path), content, createFolders = true))
      (origin / "lib" / "run.sh").toIO.setExecutable(true)
      git("add", ".")
      git("commit", "-q", "-m", "x")
      git("rev-parse", "HEAD")
    }
    git("init", "-q", "-b", "main")
    val first = commit("lib/a" -> "1", "lib/deep/run.sh" -> "", "lib/run.sh" -> "run", "other" -> "no")
    git("tag", "-a", "same", "-m", "x")
    git("branch", "same")
    val source = Source.parse(s"git+file://$origin").toTry.get

    s.add("lib", source, Version.Default, "lib" -> "lib")
    s.add("tag", source, Version.Tag("same"), "lib/a" -> "tag")
    s.add("branch", source, Version.Branch("same"), "lib/a" -> "branch")
    s.add("commit", source, Version.Ref(first), "lib/a" -> "commit")
    intercept[NotFoundError](s.add("x", source, Version.Branch("nope"), "lib" -> "x"))
    val missing = intercept[NotFoundError](s.add("x", source, Version.Default, "nofile" -> "x"))
    assert(!missing.msg.contains("export-ignore"), missing.msg)
    assertEquals(
      os.walk(s.root / "lib").filter(os.isFile).map(_.relativeTo(s.root).toString).toSet,
      Set("lib/a", "lib/deep/run.sh", "lib/run.sh")
    )
    assert((s.root / "lib" / "run.sh").toIO.canExecute && !(s.root / "lib" / "a").toIO.canExecute)
    assert(!os.walk(s.root).exists(_.last == ".git"))
    assertEquals(s.project.readStatus().files.map(_.file.base.origin.resolved).distinct, List(Option(first)))

    commit("lib/a" -> "2")
    git("branch", "-f", "same")
    os.remove.all(s.root / ".rudy")
    os.remove(s.root / "lib" / "a")
    s.project.install()
    assertEquals(s.read("lib/a"), "1")
    s.update()
    assertEquals((s.read("lib/a"), s.read("tag"), s.read("branch"), s.read("commit")), ("2", "1", "2", "1"))
  }

  test("a dependency that fails does not hold up the others") {
    val s = Setup()
    s.remote.push("acme/ui", Main, "sha1", "a" -> "1", "b" -> "1", "x" -> "1", "dir/c" -> "1", "dir/d" -> "1")
    s.add("bad", repo, main, "a" -> "a", "b" -> "b")
    s.add("good", repo, main, "x" -> "x", "dir" -> "dir")
    s.remote.push("acme/ui", Main, "sha2", "a" -> "2", "x" -> "2", "dir/c" -> "2")
    s.write("rudy.toml", s.read("rudy.toml").replace("src = \"b\"", "src = \"typo\""))
    val skipped = "bad" -> ("skipped, github:acme/ui: no file or directory 'typo' at sha2 " +
      "(if it is in the repository, it may be marked export-ignore: use a git+ source)")
    assertEquals(s.outdated().get("bad"), Some(skipped._2))
    val reports = s.project.update(Nil, UpdateMode.Safe)
    assertEquals(
      toOutcomes(reports),
      Map(skipped, "x" -> "updated", "dir/c" -> "updated", "dir/d" -> "deleted, no longer upstream")
    )
    assertEquals(reports.filter(_.problem).map(_.name), List("bad"))
    assertEquals((s.read("a"), s.read("x"), s.states()("a")), ("1", "2", FileState.Clean))

    // Its files stay tracked, also under a new name.
    s.write("rudy.toml", s.read("rudy.toml").replace("name = \"bad\"", "name = \"renamed\""))
    s.update()
    assertEquals(s.states().keySet, Set("a", "b", "x", "dir/c"))
  }

  test("files that vanish upstream are deleted, unless they were modified") {
    def setup(): Setup = {
      val s = Setup()
      s.keepOnConflict()
      s.remote.push("acme/ui", Main, "sha1", "a" -> "1", "mine" -> "1", "stays" -> "1", "dir/x" -> "1", "dir/Mine" -> "1", "one" -> "1")
      s.add("ui", repo, main, "a" -> "a", "mine" -> "mine", "stays" -> "stays", "dir" -> "dir")
      s.add("one", repo, main, "one" -> "one")
      s.write("mine", "local")
      s.write("dir/Mine", "local")
      s.remote.push("acme/ui", Main, "sha2", "stays" -> "2")
      s
    }
    val s = setup()
    val before = s.read("rudy.toml")
    val keep = toOutcomes(s.project.update(Nil, UpdateMode.Keep))
    assertEquals((keep("a"), s.read("a"), s.read("rudy.toml")), ("deleted upstream, kept", "1", before))

    val (deleted, kept) = ("deleted, no longer upstream", "no longer upstream, modified: kept, but no longer tracked")
    assertEquals(
      s.update(),
      Map("a" -> deleted, "one" -> deleted, "dir/x" -> deleted, "mine" -> kept, "dir/Mine" -> kept, "stays" -> "updated")
    )
    assertEquals(
      List("a", "one", "dir/x", "mine", "dir/Mine").map(f => os.exists(s.root / os.SubPath(f))),
      List(false, false, false, true, true)
    )
    assertEquals(s.read("rudy.toml"), before)

    // The entries still in rudy.toml do no harm.
    val gone = "gone upstream, still listed in rudy.toml"
    val stale = Map("a" -> gone, "one" -> gone, "mine" -> gone, "dir" -> gone)
    assertEquals(s.outdated(), Map.empty)
    val again = s.project.update(Nil, UpdateMode.Safe)
    assertEquals((toOutcomes(again), again.exists(_.problem)), (stale + ("stays" -> "clean"), false))
    assertEquals(toOutcomes(s.project.install()), Map("stays" -> "clean"))
    assertEquals(s.project.readStatus().empty.map(_.mapping.dst.toString).toSet, stale.keySet)
    assertEquals(s.read("mine"), "local")

    // What comes back is installed again. A modified copy stays.
    s.remote.push("acme/ui", Main, "sha3", "stays" -> "2", "a" -> "3", "mine" -> "3")
    val back = s.project.update(List("ui"), UpdateMode.Safe)
    assertEquals(back.filter(_.problem).map(_.outcome), List("already exists with other content, your copy kept: compare with rudy diff"))
    assertEquals(toOutcomes(back) - "mine", Map("a" -> "added", "stays" -> "clean", "dir" -> gone))
    assertEquals((s.read("mine"), s.states()("mine")), ("local", FileState.Modified))
    s.write("rudy.toml", s.read("rudy.toml").replace("  { src = \"dir\", dst = \"dir\" },\n", ""))
    assertEquals(s.update("ui").keySet, Set("a", "mine", "stays"))
    s.project.remove("one", force = false)
    assertEquals(s.project.readStatus().empty, Nil)

    val r = setup()
    r.project.update(Nil, UpdateMode.Reset)
    assertEquals(os.walk(r.root).filter(os.isFile).map(_.last).filterNot(_.startsWith("rudy.")).toSet - ".gitignore" - "lock", Set("stays"))
  }

  test("a file that is missing in one version comes back with the other") {
    val s = Setup()
    s.remote.push("acme/ui", "refs/tags/v1", "sha1", "a" -> "1", "b" -> "1")
    s.remote.push("acme/ui", "refs/tags/v2", "sha2", "a" -> "2")
    s.add("ui", repo, Version.Tag("v1"), "a" -> "a", "b" -> "b")
    def setTag(from: String, to: String): Unit = s.write("rudy.toml", s.read("rudy.toml").replace(from, to))
    setTag("v1", "v2")
    assertEquals(s.update()("b"), "deleted, no longer upstream")
    assertEquals(toOutcomes(s.project.install()), Map("a" -> "clean"))
    setTag("v2", "v1")
    assertEquals(s.update(), Map("a" -> "updated", "b" -> "added"))
  }

  test("an edited src is a new version") {
    val s = Setup()
    s.remote.push("acme/ui", Main, "sha1", "a" -> "A", "b" -> "B")
    s.add("ui", repo, main, "a" -> "x")
    s.write("rudy.toml", s.read("rudy.toml").replace("src = \"a\"", "src = \"b\""))
    intercept[ForbiddenError](s.project.install())
    assertEquals(toOutcomes(s.project.update(Nil, UpdateMode.Keep)), Map("x" -> "kept, upstream changed"))
    assertEquals(s.outdated().keySet, Set("x"))
    assertEquals((s.update(), s.read("x")), (Map("x" -> "updated"), "B"))
  }

  test("a conflict can be resolved without the cache and the old version") {
    val s = Setup()
    s.keepOnConflict()
    for (n <- List("a", "b")) {
      s.remote.serveUrl(s"https://example.com/$n", "1")
      s.add(n, Source.Url(s"https://example.com/$n"), Version.Default, "" -> n)
      s.write(n, "local")
      s.remote.serveUrl(s"https://example.com/$n", "2")
    }
    s.update()
    os.remove.all(s.root / ".rudy")
    assertEquals(toOutcomes(s.project.install()), Map("a" -> "conflict", "b" -> "conflict"))
    s.project.resolve("a")
    assertEquals(s.states()("a"), FileState.Modified)
    // Deleting a file settles its conflict too.
    os.remove(s.root / "b")
    assertEquals(s.states()("b"), FileState.Deleted)
    assertEquals(toOutcomes(s.project.resolve("b")), Map("b" -> "resolved, deleted"))
  }

  test("a source with markers of its own skips only its dependency") {
    val s = Setup()
    s.remote.push("acme/ui", Main, "sha1", "a" -> "1", "b" -> "1")
    s.add("a", repo, main, "a" -> "a")
    val snippet = Snippet.of(None, None, true, Some("#"), os.SubPath("c")).toTry.get
    s.project.add("b", repo, main, List(Mapping(os.SubPath("b"), os.SubPath("c"), snippet)), force = false)
    s.remote.push("acme/ui", Main, "sha2", "a" -> "2", "b" -> "# >>> rudy:other\n")
    assert(s.update()("b").startsWith("skipped, "))
    assertEquals(s.states(), Map("a" -> FileState.Clean, "c" -> FileState.Clean))
    assertEquals(s.read("a"), "2")
  }

  test("renames in case, and between file and directory") {
    val s = Setup()
    s.remote.push("acme/ui", Main, "sha1", "d/Button" -> "1", "d/x/a" -> "1", "d/y" -> "1")
    s.add("d", repo, main, "d" -> "d")
    s.remote.push("acme/ui", Main, "sha2", "d/button" -> "2", "d/x" -> "2", "d/y/a" -> "2")
    s.update()
    assertEquals(os.walk(s.root / "d").filter(os.isFile).map(_.relativeTo(s.root).toString).toSet, Set("d/button", "d/x", "d/y/a"))
    // Files of the user are in the way.
    s.write("d/y/mine", "mine")
    s.remote.push("acme/ui", Main, "sha3", "d/y" -> "3")
    assertEquals(s.update(), Map("d" -> "skipped, 'd/y' cannot be written: a directory with other files is there"))
    assertEquals((s.read("d/y/mine"), s.read("d/x")), ("mine", "2"))
  }

  test("nothing is written over directories, below files, or halfway") {
    val s = Setup()
    s.remote.push("acme/ui", Main, "sha1", "a" -> "1", "b" -> "1", "d/b" -> "1", "d/y" -> "1", "o" -> "1")
    s.write("v", "user")
    os.makeDir.all(s.root / "dir" / "deep")
    s.write("dir/deep/p", "user")
    val occupied = List("v/b", "dir")
    for (dst <- occupied; force <- List(false, true))
      intercept[ForbiddenError](
        s.project.add("n", repo, main, List("a" -> "a", "b" -> dst).map((a, b) => Mapping(os.SubPath(a), os.SubPath(b))), force)
      )
    assert(!os.exists(s.root / "a") && !os.exists(s.root / "rudy.lock"))

    // A user's directory in place of a tracked file, and upstream turns a modified file into a directory.
    s.add("a", repo, main, "a" -> "x/a")
    s.add("d", repo, main, "d" -> "d")
    s.add("o", repo, main, "o" -> "o")
    os.remove(s.root / "x" / "a")
    os.makeDir.all(s.root / "x" / "a")
    s.write("x/a/p", "user")
    s.write("d/y", "local")
    val before = s.read("rudy.lock")
    intercept[ForbiddenError](s.project.install())
    s.remote.push("acme/ui", Main, "sha2", "a" -> "2", "d/b" -> "2", "d/y/z" -> "2", "o" -> "2")
    val outcomes = s.update()
    assertEquals(
      outcomes,
      Map("x/a" -> "deleted, not restored", "d" -> "skipped, 'd/y/z' cannot be written: 'd/y' is a file", "o" -> "updated")
    )
    s.remote.push("acme/ui", Main, "sha3", "a" -> "3", "d/b" -> "3", "d/y/z" -> "3", "o" -> "3")
    val reset = toOutcomes(s.project.update(List("a", "o"), UpdateMode.Reset))
    assertEquals(reset, Map("a" -> "skipped, 'x/a' cannot be written: a directory with other files is there", "o" -> "updated"))
    assertEquals(List("x/a/p", "v", "dir/deep/p", "d/b", "d/y", "o").map(s.read), List("user", "user", "user", "1", "local", "3"))
    assert(before.contains("sha1") && s.read("rudy.lock").contains("sha1"))
    // Once the way is free, it goes on.
    os.remove(s.root / "d" / "y")
    assertEquals(s.update("d"), Map("d/b" -> "updated", "d/y/z" -> "added", "d/y" -> "deleted, no longer upstream"))
    // Neither does a file that upstream deletes take a directory with it.
    s.remote.push("acme/ui", Main, "sha4", "d/b" -> "3", "o" -> "3")
    assertEquals(s.update("a"), Map("x/a" -> "deleted, no longer upstream"))
    assertEquals(s.read("x/a/p"), "user")
  }

  test("a modified file that vanished and comes back holds up only its dependency") {
    val s = Setup()
    s.keepOnConflict()
    s.remote.push("acme/ui", Main, "sha1", "d/a" -> "1", "d/m" -> "1", "o" -> "1")
    s.add("d", repo, main, "d" -> "d")
    s.add("o", repo, main, "o" -> "o")
    s.write("d/m", "local")
    s.remote.push("acme/ui", Main, "sha2", "d/a" -> "1", "o" -> "1")
    s.update()
    s.remote.push("acme/ui", Main, "sha3", "d/a" -> "3", "d/m" -> "3", "o" -> "3")
    assert(s.outdated()("d").startsWith("skipped, 'd/m' already exists"))
    assertEquals(s.update()("o"), "updated")
    assertEquals((s.read("d/m"), s.read("d/a")), ("local", "1"))
    val kept = toOutcomes(s.project.update(Nil, UpdateMode.Keep))
    assertEquals(kept("d/m"), "already exists with other content, your copy kept: compare with rudy diff")
    assertEquals((s.read("d/m"), s.states()("d/m")), ("local", FileState.Modified))
    assertEquals(s.update()("d/a"), "updated")
  }

  test("a cache from another state of the project does no harm") {
    val s = Setup()
    s.remote.push("acme/ui", Main, "sha1", "one" -> "1", "x/a" -> "2")
    s.add("u", repo, main, "one" -> "lib")
    def readState(): List[(String, String)] = List("rudy.toml", "rudy.lock").map(n => n -> s.read(n))
    val first = readState()
    s.project.remove("u", force = false)
    s.add("u", repo, main, "x" -> "lib")
    val second = readState()
    // As with git switch, which leaves the cache alone.
    for ((state, path, content) <- List((first, "lib", "1"), (second, "lib/a", "2"), (first, "lib", "1"))) {
      os.remove.all(s.root / "lib")
      state.foreach(s.write(_, _))
      os.write(s.root / os.SubPath(path), content, createFolders = true)
      val status = s.project.readStatus().files.head
      assertEquals((status.state, status.base), (FileState.Clean, None))
      assertEquals(s.project.diff("u"), "")
      assertEquals(s.project.readStatus().files.head.base.map(os.read(_)), Some(content))
    }
    os.remove.all(s.root / "lib")
    second.foreach(s.write(_, _))
    assertEquals(toOutcomes(s.project.install()), Map("lib/a" -> "restored"))
  }

  test("an old copy of the same file is not taken for the base") {
    val s = Setup()
    s.remote.push("acme/ui", Main, "sha1", "a" -> "1")
    s.add("u", repo, main, "a" -> "a")
    val old = os.read.bytes(s.root / ".rudy" / "base" / "a")
    s.remote.push("acme/ui", Main, "sha2", "a" -> "2")
    s.update()
    // Somebody else updated, and only the project came with git pull.
    os.write.over(s.root / ".rudy" / "base" / "a", old)
    assertEquals(s.project.readStatus().files.map(_.base), List(None))
    s.write("a", "3")
    assert(s.project.diff("a").contains("-2"))
  }

  test("a conflict with damaged markers stays until they are repaired") {
    val s = Setup()
    s.keepOnConflict()
    s.remote.push("acme/ui", Main, "sha1", "a" -> "1\n")
    val snippet = Snippet.of(None, None, true, Some("#"), os.SubPath("x")).toTry.get
    s.project.add("u", repo, main, List(Mapping(os.SubPath("a"), os.SubPath("x"), snippet)), force = false)
    val block = s.read("x").replace("1\n", "local\n")
    s.write("x", block)
    s.remote.push("acme/ui", Main, "sha2", "a" -> "2\n")
    s.update()
    s.write("x", block.replace("# <<< rudy:u\n", ""))
    intercept[ForbiddenError](s.project.resolve("u"))
    s.write("x", block)
    assertEquals(toOutcomes(s.project.resolve("u")), Map("x" -> "resolved, modified"))
  }

  test("status, outdated and install agree on whether the lockfile matches rudy.toml") {
    val s = Setup()
    s.remote.push("acme/ui", "refs/tags/v1", "sha1", "a" -> "1", "b" -> "1")
    s.remote.push("acme/ui", "refs/tags/v2", "sha2", "a" -> "1", "b" -> "1")
    s.add("u", repo, Version.Tag("v1"), "a" -> "a")
    val toml = s.read("rudy.toml")
    assertEquals((s.project.readStatus().changed, s.outdated()), (Nil, Map.empty))
    val changes = Map(
      toml.replace("v1", "v2") -> Map("u" -> "rudy.lock does not match rudy.toml"),
      toml.replace("\n]\n", "\n  { src = \"b\", dst = \"b\" },\n]\n") -> Map("b" -> "new"),
      "" -> Map("a" -> "no longer in rudy.toml")
    )
    for ((edited, outdated) <- changes) {
      s.write("rudy.toml", edited)
      assertEquals((s.project.readStatus().changed, s.outdated()), (List("u"), outdated))
      intercept[ForbiddenError](s.project.install())
    }
    s.write("rudy.toml", toml.replace("v1", "v2"))
    s.update()
    assertEquals((s.project.readStatus().changed, s.outdated()), (Nil, Map.empty))
  }

  test("a new comment style reaches the markers, also around local changes") {
    val s = Setup()
    s.remote.push("acme/ui", Main, "sha1", "a" -> "1\n")
    val snippet = Snippet.of(None, None, true, Some("#"), os.SubPath("x")).toTry.get
    s.project.add("u", repo, main, List(Mapping(os.SubPath("a"), os.SubPath("x"), snippet)), force = false)
    def setComment(from: String, to: String): Unit = s.write("rudy.toml", s.read("rudy.toml").replace(s"\"$from\"", s"\"$to\""))
    setComment("#", "//")
    assertEquals(s.outdated(), Map("x" -> "outdated, new comment style"))
    assertEquals(s.update(), Map("x" -> "updated, new comment style"))
    assertEquals(s.read("x"), "// >>> rudy:u\n1\n// <<< rudy:u\n")
    s.write("x", s.read("x").replace("1", "local"))
    setComment("//", ";")
    assertEquals(s.update(), Map("x" -> "modified, new comment style"))
    assertEquals(s.read("x"), "; >>> rudy:u\nlocal\n; <<< rudy:u\n")
  }

  test("an unreadable local source skips only its dependency") {
    val s = Setup()
    os.makeDir.all(s.shared)
    for (n <- List("a", "b")) {
      os.write(s.shared / n, "1")
      s.add(n, Source.Local(s"../shared/$n"), Version.Default, "" -> n)
      os.write.over(s.shared / n, "2")
    }
    (s.shared / "a").toIO.setReadable(false, false)
    val outcomes = s.update()
    assert(outcomes("a").startsWith("skipped, "), outcomes)
    assertEquals((outcomes("b"), s.read("a")), ("updated", "1"))
  }

  test("remove and add after rudy.toml was edited by hand") {
    val s = Setup()
    s.remote.push("acme/ui", Main, "sha1", "a" -> "1", "b" -> "1")
    s.add("old", repo, main, "a" -> "a", "b" -> "b")
    s.write("rudy.toml", s.read("rudy.toml").replace("old", "new"))
    assertEquals(toOutcomes(s.project.remove("new", force = false)), Map("new" -> "removed", "a" -> "deleted", "b" -> "deleted"))
    assertEquals((os.exists(s.root / "a"), s.states()), (false, Map.empty))

    s.add("u", repo, main, "a" -> "a", "b" -> "b")
    s.remote.push("acme/ui", Main, "sha2", "b" -> "1")
    s.update()
    s.write("rudy.toml", s.read("rudy.toml").replace("  { src = \"a\", dst = \"a\" },\n", ""))
    s.remote.push("acme/ui", Main, "sha3", "a" -> "1", "b" -> "1")
    s.add("u", repo, main, "a" -> "a")
    assertEquals((s.states().keySet, s.project.readStatus().empty), (Set("a", "b"), Nil))
  }

  test("a file moves below its old path") {
    val s = Setup()
    s.remote.push("acme/ui", Main, "sha1", "lib" -> "1")
    s.add("u", repo, main, "lib" -> "lib")
    s.remote.push("acme/ui", Main, "sha2", "lib/a" -> "1")
    s.write("rudy.toml", s.read("rudy.toml").replace("\"lib\"", "\"lib/a\""))
    assertEquals(s.update(), Map("u" -> "skipped, 'lib/a' cannot be written: 'lib' is a file"))
    os.remove(s.root / "lib")
    assertEquals(s.update()("lib/a"), "added")
  }

  test("an update changes few lines of the lockfile") {
    val s = Setup()
    val files = (1 to 20).map(i => f"f$i%02d")
    s.remote.push("acme/ui", Main, "sha1", files.map(_ -> "1")*)
    s.add("ui", repo, main, files.map(f => f -> f)*)
    val before = s.read("rudy.lock").replaceAll("fetched_at = .*", "fetched_at = 2020-01-01T00:00:00Z")
    s.write("rudy.lock", before)
    s.write("f01", "local")
    assertEquals((s.update().size, s.read("rudy.lock")), (20, before))
    s.remote.push("acme/ui", Main, "sha2", files.map(f => f -> (if (f == "f07") "2" else "1"))*)
    s.update()
    val changed = s.read("rudy.lock").linesIterator.toList.diff(before.linesIterator.toList)
    assertEquals(changed.map(_.trim.takeWhile(_ != ' ')), List("source", "fetched_at", "{"))
  }

  test("a changed executable bit is applied, unless the user changed it") {
    val s = Setup()
    s.keepOnConflict()
    val names = List("both", "clean", "conflict", "edited", "own")
    def push(sha: String, conflict: String, executable: Boolean): Unit = {
      s.remote.isExecutable = _ => executable
      s.remote.push("acme/ui", Main, sha, names.map(n => n -> (if (n == "both") sha else if (n == "conflict") conflict else "1"))*)
    }
    def findExecutable(): Set[String] = names.filter(n => (s.root / n).toIO.canExecute).toSet
    push("sha1", "1", executable = false)
    s.add("ui", repo, main, names.map(n => n -> n)*)
    s.write("edited", "local")
    s.write("conflict", "local")
    (s.root / "own").toIO.setExecutable(true)

    push("sha2", "2", executable = true)
    assertEquals(s.outdated().keySet, Set("both", "clean", "conflict", "edited"))
    s.project.update(Nil, UpdateMode.Keep)
    assertEquals(findExecutable(), Set("own"))
    assertEquals(
      s.update(),
      Map(
        "both" -> "updated",
        "clean" -> "updated, now executable",
        "conflict" -> "conflict",
        "edited" -> "modified, now executable",
        "own" -> "clean"
      )
    )
    assertEquals((findExecutable(), s.read("edited")), (names.toSet - "conflict", "local"))
    s.project.resolve("conflict")
    assertEquals(findExecutable(), names.toSet)
    assertEquals(s.outdated(), Map.empty)

    (s.root / "own").toIO.setExecutable(false)
    push("sha3", "2", executable = false)
    s.update()
    assertEquals(findExecutable(), Set.empty)
    os.remove(s.root / "clean")
    s.project.install()
    assertEquals(findExecutable(), Set.empty)
  }

  test("a server that answers with something else skips only its dependency") {
    val s = Setup()
    val names = List("array", "commit", "good", "tarball")
    names.foreach { n =>
      s.remote.push(s"acme/$n", Main, "sha1", "a" -> "1")
      s.add(n, Source.GitHub("acme", n), main, "a" -> n)
      s.remote.push(s"acme/$n", Main, "sha2", "a" -> "2")
    }
    val login = "<html>Please log in</html>"
    s.remote.serveUrl("https://api.github.com/repos/acme/commit/commits/refs%2Fheads%2Fmain", login)
    s.remote.serveUrl("https://api.github.com/repos/acme/array/commits/refs%2Fheads%2Fmain", "[]")
    s.remote.serveUrl("https://codeload.github.com/acme/tarball/tar.gz/sha2", login)
    val reports = s.project.update(Nil, UpdateMode.Safe)
    assertEquals(reports.filter(_.outcome.startsWith("skipped, ")).map(_.name).toSet, names.toSet - "good")
    assertEquals(names.map(s.read), List("1", "1", "2", "1"))
  }

  test("an unreachable upstream leaves everything as it was") {
    val s = Setup()
    s.remote.push("acme/ui", Main, "sha1", "a" -> "1")
    s.add("a", repo, main, "a" -> "a")
    val lock = s.read("rudy.lock")
    s.remote.goOffline()
    assert(s.update()("a").startsWith("skipped, "))
    assertEquals((s.read("a"), s.read("rudy.lock")), ("1", lock))
  }

  test("symlinks do not lead out of the project") {
    val s = Setup()
    val outside = s.root / os.up / "outside"
    os.makeDir(outside)
    os.write(outside / "rc", "mine")
    s.remote.push("acme/ui", Main, "sha1", "d/rc" -> "evil", "d/new" -> "evil")
    def verifyUntouched(): Unit = {
      assertEquals(os.list(outside).map(_.last).toList, List("rc"))
      assertEquals(os.read(outside / "rc"), "mine")
    }

    // The directory itself, one file, one file that does not exist yet, and git's own directory by another name.
    os.symlink(s.root / "dir", outside)
    os.symlink(s.root / "rc", outside / "rc")
    os.symlink(s.root / "new", outside / "new")
    os.makeDir(s.root / ".git")
    os.symlink(s.root / "hooks", s.root / ".git")
    List("d" -> "dir", "d/rc" -> "rc", "d/new" -> "new", "d/new" -> "hooks/new").foreach { (src, dst) =>
      intercept[ForbiddenError](s.project.add("x", repo, main, List(Mapping(os.SubPath(src), os.SubPath(dst))), force = true))
    }
    verifyUntouched()
    assertEquals(os.list(s.root / ".git").toList, Nil)

    // The same in a project that was installed before.
    s.add("d", repo, main, "d" -> "lib")
    os.remove.all(s.root / "lib")
    os.symlink(s.root / "lib", outside)
    intercept[ForbiddenError](s.project.install())
    assert(toOutcomes(s.project.update(Nil, UpdateMode.Reset))("d").startsWith("skipped"))
    intercept[ForbiddenError](s.project.remove("d", force = true))
    verifyUntouched()

    // Within the project they are fine.
    os.remove(s.root / "lib")
    os.makeDir(s.root / "real")
    os.symlink(s.root / "lib", s.root / "real")
    s.project.install()
    assertEquals(s.read("real/rc"), "evil")

    os.move(s.root / ".rudy" / "base", s.root / "elsewhere")
    os.symlink(s.root / ".rudy" / "base", outside)
    intercept[ForbiddenError](s.project.install())
    os.remove.all(s.root / ".rudy")
    os.symlink(s.root / ".rudy", outside)
    intercept[ForbiddenError](s.project.install())
    verifyUntouched()
  }
}
