package org.bargsten.rudy

import mainargs.{arg, main, Flag, Leftover, ParserForMethods, Renderer}
import sttp.client4.curl.CurlBackend

import error.{DecodeError, DomainError}

object Main {
  private val valueOptions = Set("--dst", "--range", "--indent", "--comment", "--branch", "--tag", "--ref")

  @main(doc = "Install files as a named dependency, or add files to one: rudy add <name> <source> [path...] [--branch b] [--dst dest]")
  def add(
      @arg(positional = true, doc = "name of the dependency") name: String,
      @arg(positional = true, doc = "github:<owner>/<repo>, gitlab:<group>/<project>, git+<url>, a URL or a local path like ../shared")
      source: String,
      @arg(doc = "destination, by default the file name; with a trailing / the directory to put it in") dst: Option[String],
      @arg(doc = "follow a branch, by default the repository's default branch") branch: Option[String],
      @arg(doc = "use a tag") tag: Option[String],
      @arg(doc = "use a full commit hash or refs/...") ref: Option[String],
      @arg(doc = "take only these lines: 10,50 or /start/,/end/ (without the end line) or /start/,/end/+ or /start/,+20") range: Option[
        String
      ],
      @arg(doc = "keep the text as a block between markers, inside a file that is otherwise yours") block: Flag,
      @arg(doc = "comment style of the markers, by default chosen by file name: '#' or '<!-- -->'") comment: Option[String],
      @arg(doc = "replace the shared indentation by this many spaces, or by a text like '\\t'") indent: Option[String],
      @arg(doc = "overwrite existing files") force: Flag,
      @arg(doc = "files or directories inside the source") paths: Leftover[String]
  ): Unit = runCommand {
    val parsed = Source.parse(source).toTry.get
    val version = Version.of(branch, tag, ref).toTry.get
    val lines = range.map(LineRange.parseOption(_).toTry.get)
    val prefix = indent.map(v => v.toLongOption.getOrElse(v.replace("\\t", "\t")))
    val files = chooseMappings(parsed, paths.value.toList, dst)
      .map(m => m.copy(snippet = Snippet.of(lines, prefix, block.value, comment, m.dst).toTry.get))
    printReports(openProject().add(name, parsed, version, files, force.value))
  }

  @main(doc = "Restore missing files exactly as locked in rudy.lock")
  def install(): Unit = runCommand(printReports(openProject().install()))

  @main(doc = "Fetch the latest versions. Exits with 1 when there were conflicts or a dependency was skipped")
  def update(
      @arg(doc = "in a conflict, take the upstream version, even if yours is not committed to git") overwrite: Flag,
      @arg(doc = "set all files back to upstream: give up all local changes and restore deleted files") reset: Flag,
      @arg(doc = "never overwrite a file") keep: Flag,
      @arg(doc = "limit the update to these dependencies") names: Leftover[String]
  ): Unit = runCommand {
    val mode = List(overwrite -> UpdateMode.Overwrite, reset -> UpdateMode.Reset, keep -> UpdateMode.Keep).filter(_._1.value) match {
      case Nil             => UpdateMode.Safe
      case List((_, mode)) => mode
      case _               => throw DecodeError("--overwrite, --reset and --keep exclude each other")
    }
    val reports = openProject().update(names.value.toList, mode)
    printReports(reports)
    if (reports.exists(_.problem)) sys.exit(1)
  }

  @main(doc = "Show what update would change, without writing anything. Exits with 1 when something is outdated")
  def outdated(@arg(doc = "limit the check to these dependencies") names: Leftover[String]): Unit = runCommand {
    val reports = openProject().findOutdated(names.value.toList)
    printReports(reports)
    if (reports.nonEmpty) sys.exit(1)
  }

  @main(doc = "Show the state of each file")
  def status(@arg(doc = "print JSON, with the paths of base, local and incoming versions") json: Flag): Unit = runCommand {
    val status = openProject().readStatus()
    if (json.value) println(ujson.write(toJson(status), indent = 2))
    else
      printReports(
        status.files.map(f => Report.of(f.file, f.state.label)) ++
          status.empty.map(e => Report(e.name, Some(e.mapping.dst), "empty")) ++
          status.notInstalled.map(Report(_, None, "not installed, run 'rudy update'")) ++
          status.changed.map(Report(_, None, "rudy.lock does not match rudy.toml, run 'rudy update'"))
      )
  }

  @main(doc = "Show the changes from base to local and, for a conflict, from base to incoming")
  def diff(@arg(positional = true, doc = "a dependency or a file") target: String): Unit = runCommand(print(openProject().diff(target)))

  @main(doc = "Mark conflicts as resolved: the files on disk now build on the incoming version")
  def resolve(@arg(positional = true, doc = "a dependency or a file") target: String): Unit =
    runCommand(printReports(openProject().resolve(target)))

  @main(doc = "Delete a dependency and its files")
  def remove(@arg(positional = true) name: String, @arg(doc = "delete modified files too") force: Flag): Unit =
    runCommand(printReports(openProject().remove(name, force.value)))

  @main(doc = "Stop tracking a dependency and keep its files")
  def eject(@arg(positional = true) name: String): Unit = runCommand(printReports(openProject().eject(name)))

  private def openProject(): Project = {
    def readToken(name: String): Option[String] = sys.env.get(name).filter(_.nonEmpty)
    Project(os.pwd, Upstream(os.pwd, CurlBackend(), Tokens(readToken("GITHUB_TOKEN"), readToken("GITLAB_TOKEN"))))
  }

  private[rudy] def chooseMappings(source: Source, paths: List[String], dst: Option[String]): List[Mapping] = {
    def chooseDestination(name: Option[String]): os.SubPath = {
      def requireName(): String = name.filter(_.nonEmpty).getOrElse(throw DecodeError("no file name to install as, pass --dst"))
      val dest = dst match {
        case None                           => requireName()
        case Some(dir) if dir.endsWith("/") => dir + requireName()
        case Some(_) if paths.size > 1      => throw DecodeError("--dst must end with / when there are several paths")
        case Some(dest)                     => dest
      }
      ProjectPath.parseDestination(dest).toTry.get
    }
    paths match {
      case Nil => List(Mapping(os.sub, chooseDestination(findFileName(source))))
      case _   =>
        paths.map { v =>
          val src = ProjectPath.parse(v).toTry.get
          Mapping(src, chooseDestination(Some(src.last)))
        }
    }
  }

  private def findFileName(source: Source): Option[String] = source match {
    case Source.Url(url)    => url.takeWhile(c => c != '?' && c != '#').split("://").last.split('/').drop(1).lastOption
    case Source.Local(path) => path.split('/').lastOption.filterNot(Set(".", ".."))
    case _: Repository      => None
  }

  private def printReports(reports: List[Report]): Unit =
    reports.groupBy(_.name).toList.sortBy(_._1).foreach { (name, group) =>
      val (whole, files) = group.partition(_.path.isEmpty)
      println((name :: whole.map(_.outcome)).mkString(": "))
      files.sortBy(_.path.mkString).foreach(r => println(s"  ${r.path.mkString}: ${r.outcome}"))
    }

  private def toJson(status: ProjectStatus): ujson.Value = {
    def toJsonString(v: Option[Any]): ujson.Value = v.fold(ujson.Null)(s => ujson.Str(s.toString))
    ujson.Obj(
      "files" -> status.files.map { s =>
        val version = s.file.latest.origin.version.toField.toMap
        ujson.Obj(
          "name" -> s.file.name,
          "path" -> s.file.path.toString,
          "block" -> s.file.isBlock,
          "state" -> s.state.label,
          "source" -> s.file.latest.origin.source.toString,
          "branch" -> toJsonString(version.get("branch")),
          "tag" -> toJsonString(version.get("tag")),
          "ref" -> toJsonString(version.get("ref")),
          "resolved" -> s.file.base.origin.resolved.getOrElse(s.file.base.hash),
          "incomingResolved" -> toJsonString(s.file.incoming.map(v => v.origin.resolved.getOrElse(v.hash))),
          "base" -> toJsonString(s.base),
          "local" -> toJsonString(Some(os.pwd / s.file.path).filter(os.exists)),
          "incoming" -> toJsonString(s.incoming)
        )
      },
      "empty" -> status.empty.map(e => ujson.Obj("name" -> e.name, "path" -> e.mapping.dst.toString)),
      "notInstalled" -> status.notInstalled,
      "changed" -> status.changed
    )
  }

  /** mainargs reads everything after the first path as a path, so `README --dst docs/` needs its options in front. */
  private[rudy] def moveOptionsFirst(args: List[String]): List[String] = {
    def split(rest: List[String]): (List[String], List[String]) = rest match {
      case option :: value :: tail if valueOptions(option) =>
        val (options, others) = split(tail)
        (option :: value :: options, others)
      case arg :: tail =>
        val (options, others) = split(tail)
        if (arg.startsWith("--")) (arg :: options, others) else (options, arg :: others)
      case Nil => (Nil, Nil)
    }
    args match {
      case command :: rest =>
        val (options, others) = split(rest)
        command :: options ::: others
      case Nil => Nil
    }
  }

  private def runCommand(command: => Unit): Unit =
    try command
    catch {
      case e: DomainError         => exitWithError(e.msg)
      case e: java.io.IOException => exitWithError(s"${e.getClass.getSimpleName}: ${e.getMessage}")
    }

  private def exitWithError(message: String): Unit = {
    System.err.println(s"rudy: $message")
    sys.exit(1)
  }

  private val HelpWidth = 100

  /** mainargs would wrap a table like a paragraph. */
  private val UpdateTable =
    """What update does with your changes. A conflict is a file that you and upstream both changed:
      |
      |                            conflict,         conflict,                    other files
      |                            yours committed   yours not committed          you changed
      |  rudy update               overwritten       dependency skipped           stay
      |  rudy update --overwrite   overwritten       overwritten, yours is lost   stay
      |  rudy update --reset       overwritten       overwritten, yours is lost   overwritten
      |  rudy update --keep        stays             stays                        stay
      |
      |After an overwrite, compare with git diff. With on_conflict = "keep" in rudy.toml, a plain update
      |leaves your file alone: see rudy diff and rudy resolve.
      |""".stripMargin

  /** The help for `--help` or `<command> --help`. mainargs itself only knows the first. */
  private[rudy] def renderHelp(args: List[String]): Option[String] = {
    val commands = ParserForMethods(this).mains.value
    val asked = args match {
      case "--help" :: _                              => commands
      case command :: rest if rest.contains("--help") => commands.filter(_.name(Some(_)) == command)
      case _                                          => Nil
    }
    val table = if (asked.exists(_.name(Some(_)) == "update")) s"\n$UpdateTable" else ""
    Option.when(asked.nonEmpty)(
      Renderer.formatMainMethods(asked, HelpWidth, false, Map.empty, Map.empty, true).stripTrailing + "\n" + table
    )
  }

  def main(args: Array[String]): Unit = renderHelp(args.toList) match {
    case Some(help) => print(help)
    case None       => ParserForMethods(this).runOrExit(moveOptionsFirst(args.toList))
  }
}
