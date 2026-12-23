package org.bargsten.rudy

import mainargs.{Flag, Leftover, ParserForMethods, arg, main}
import sttp.client4.curl.CurlBackend

import error.{DecodeError, DomainError}

object Main {
  private val valueOptions = Set("--to", "--branch", "--tag", "--ref")

  @main(doc = "Install files as a named dependency, or add files to one: rudy add <name> <source> [path...] [--branch b] [--to dest]")
  def add(
      @arg(positional = true, doc = "name of the dependency") name: String,
      @arg(positional = true, doc = "github:<owner>/<repo>, gitlab:<group>/<project>, git+<url>, a URL or a local path like ../shared")
      source: String,
      @arg(doc = "destination, by default the file name; with a trailing / the directory to put it in") to: Option[String],
      @arg(doc = "follow a branch, by default the repository's default branch") branch: Option[String],
      @arg(doc = "use a tag") tag: Option[String],
      @arg(doc = "use a full commit hash or refs/...") ref: Option[String],
      @arg(doc = "overwrite existing files") force: Flag,
      @arg(doc = "files or directories inside the source") paths: Leftover[String]
  ): Unit = runCommand {
    val parsed  = Source.parse(source).toTry.get
    val version = Version.of(branch, tag, ref).toTry.get
    printReports(openProject().add(name, parsed, version, chooseMappings(parsed, paths.value.toList, to), force.value))
  }

  @main(doc = "Restore missing files exactly as locked in rudy.lock")
  def install(): Unit = runCommand(printReports(openProject().install()))

  @main(doc = "Fetch the latest versions. Exits with 1 when conflicts remain")
  def update(
      @arg(doc = "overwrite local changes and restore deleted files") force: Flag,
      @arg(doc = "never overwrite a file") keep: Flag,
      @arg(doc = "limit the update to these dependencies") names: Leftover[String]
  ): Unit = runCommand {
    val mode = (force.value, keep.value) match {
      case (true, true)  => throw DecodeError("--force and --keep exclude each other")
      case (true, false) => UpdateMode.Force
      case (false, true) => UpdateMode.Keep
      case _             => UpdateMode.Safe
    }
    val reports = openProject().update(names.value.toList, mode)
    printReports(reports)
    if (reports.exists(_.outcome == "conflict")) sys.exit(1)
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
          status.notInstalled.map(d => Report(d.name, None, "not installed, run 'rudy update'"))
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

  private[rudy] def chooseMappings(source: Source, paths: List[String], to: Option[String]): List[Mapping] = {
    def chooseDestination(name: Option[String]): os.SubPath = {
      def requireName(): String = name.filter(_.nonEmpty).getOrElse(throw DecodeError("no file name to install as, pass --to"))
      val dest = to match {
        case None                           => requireName()
        case Some(dir) if dir.endsWith("/") => dir + requireName()
        case Some(_) if paths.size > 1      => throw DecodeError("--to must end with / when there are several paths")
        case Some(dest)                     => dest
      }
      ProjectPath.parseDestination(dest).toTry.get
    }
    paths match {
      case Nil => List(Mapping(os.sub, chooseDestination(findFileName(source))))
      case _ =>
        paths.map { v =>
          val path = ProjectPath.parse(v).toTry.get
          Mapping(path, chooseDestination(Some(path.last)))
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
        val version = s.file.version.toField.toMap
        ujson.Obj(
          "name"             -> s.file.name,
          "path"             -> s.file.path.toString,
          "state"            -> s.state.label,
          "source"           -> s.file.source.toString,
          "branch"           -> toJsonString(version.get("branch")),
          "tag"              -> toJsonString(version.get("tag")),
          "ref"              -> toJsonString(version.get("ref")),
          "resolved"         -> s.file.resolved,
          "incomingResolved" -> toJsonString(s.file.incoming.map(_.resolved)),
          "base"             -> toJsonString(s.base),
          "local"            -> toJsonString(Some(os.pwd / s.file.path).filter(os.exists)),
          "incoming"         -> toJsonString(s.incoming)
        )
      },
      "notInstalled" -> status.notInstalled.map(_.name)
    )
  }

  /** mainargs reads everything after the first path as a path, so `README --to docs/` needs its options in front. */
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

  def main(args: Array[String]): Unit = ParserForMethods(this).runOrExit(moveOptionsFirst(args.toList))
}
