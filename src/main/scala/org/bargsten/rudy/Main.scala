package org.bargsten.rudy

import mainargs.{Flag, Leftover, ParserForMethods, arg, main}
import sttp.client4.curl.CurlBackend

import error.{DecodeError, DomainError}

object Main {
  @main(doc = "Install a file or directory: rudy add <repository>[@ref] <path> [--to dest], or rudy add <url> [--to dest]")
  def add(
      @arg(positional = true, doc = "github:<owner>/<repo>[@ref], gitlab:<group>/<project>[@ref], git+<url>[@ref] or a URL") source: String,
      @arg(doc = "destination, by default the file name; with a trailing / the directory to put it in") to: Option[String],
      @arg(doc = "overwrite existing files") force: Flag,
      @arg(doc = "file or directory inside the repository") path: Leftover[String]
  ): Unit = runCommand {
    val (parsed, ref) = Source.parseWithRef(source).toTry.get
    if (path.value.size > 1) throw DecodeError(s"expected one path, got: ${path.value.mkString(" ")}")
    val inside = path.value.headOption.map(ProjectPath.parse(_).toTry.get)
    val dest   = ProjectPath.parseDestination(chooseDestination(parsed, inside, to)).toTry.get
    printReports(openProject().add(parsed, ref, inside, dest, force.value))
  }

  @main(doc = "Restore missing files exactly as locked in rudy.lock")
  def install(): Unit = runCommand(printReports(openProject().install()))

  @main(doc = "Fetch the latest versions. Exits with 1 when conflicts remain")
  def update(
      @arg(doc = "overwrite local changes and restore deleted files") force: Flag,
      @arg(doc = "never overwrite a file") keep: Flag,
      @arg(doc = "limit the update to these destinations") paths: Leftover[String]
  ): Unit = runCommand {
    val mode = (force.value, keep.value) match {
      case (true, true)  => throw DecodeError("--force and --keep exclude each other")
      case (true, false) => UpdateMode.Force
      case (false, true) => UpdateMode.Keep
      case _             => UpdateMode.Safe
    }
    val reports = openProject().update(paths.value.toList.map(parsePath), mode)
    printReports(reports)
    if (reports.exists(_.outcome == "conflict")) sys.exit(1)
  }

  @main(doc = "Show the state of each file")
  def status(@arg(doc = "print JSON, with the paths of base, local and incoming versions") json: Flag): Unit = runCommand {
    val status = openProject().readStatus()
    if (json.value) println(ujson.write(toJson(status), indent = 2))
    else {
      printReports(status.files.map(f => Report(f.file.path, f.state.label)))
      printReports(status.notInstalled.map(d => Report(d.to, "not installed, run 'rudy update'")))
    }
  }

  @main(doc = "Show the changes from base to local and, for a conflict, from base to incoming")
  def diff(@arg(positional = true) path: String): Unit = runCommand(print(openProject().diff(parsePath(path))))

  @main(doc = "Mark a conflict as resolved: the file on disk now builds on the incoming version")
  def resolve(@arg(positional = true) path: String): Unit = runCommand(printReports(List(openProject().resolve(parsePath(path)))))

  @main(doc = "Delete a dependency and its files")
  def remove(@arg(positional = true) path: String, @arg(doc = "delete modified files too") force: Flag): Unit = runCommand(printReports(openProject().remove(parsePath(path), force.value)))

  @main(doc = "Stop tracking a dependency and keep its files")
  def eject(@arg(positional = true) path: String): Unit = runCommand(printReports(openProject().eject(parsePath(path))))

  private def openProject(): Project = {
    def readToken(name: String): Option[String] = sys.env.get(name).filter(_.nonEmpty)
    Project(os.pwd, Upstream(CurlBackend(), Tokens(readToken("GITHUB_TOKEN"), readToken("GITLAB_TOKEN"))))
  }

  private def parsePath(v: String): os.SubPath = ProjectPath.parse(v).toTry.get

  private def chooseDestination(source: Source, path: Option[os.SubPath], to: Option[String]): String = {
    val name = source match {
      case Source.Url(url)  => url.takeWhile(c => c != '?' && c != '#').stripPrefix("https://").stripPrefix("http://").split('/').drop(1).lastOption
      case _: Repository => path.map(_.last)
    }
    def requireName(): String = name.filter(_.nonEmpty).getOrElse(throw DecodeError("no file name to install as, pass --to"))
    to match {
      case None                         => requireName()
      case Some(dir) if dir.endsWith("/") => dir + requireName()
      case Some(dest)                   => dest
    }
  }

  private def printReports(reports: List[Report]): Unit =
    reports.sortBy(_.path.toString).foreach(r => println(s"${r.path}: ${r.outcome}"))

  private def toJson(status: ProjectStatus): ujson.Value = {
    def toJsonPath(path: Option[os.Path]): ujson.Value = path.fold(ujson.Null)(p => ujson.Str(p.toString))
    ujson.Obj(
      "files" -> status.files.map { s =>
        ujson.Obj(
          "path"             -> s.file.path.toString,
          "state"            -> s.state.label,
          "source"           -> s.file.source.toString,
          "requested"        -> s.file.requested.fold(ujson.Null)(ujson.Str(_)),
          "resolved"         -> s.file.resolved,
          "incomingResolved" -> s.file.incoming.fold(ujson.Null)(i => ujson.Str(i.resolved)),
          "base"             -> toJsonPath(s.base),
          "local"            -> toJsonPath(Some(os.pwd / s.file.path).filter(os.exists)),
          "incoming"         -> toJsonPath(s.incoming)
        )
      },
      "notInstalled" -> status.notInstalled.map(_.to.toString)
    )
  }

  /** mainargs reads everything after the first path as a path, so `README --to docs/` needs its options in front. */
  private[rudy] def moveOptionsFirst(args: List[String]): List[String] = {
    def split(rest: List[String]): (List[String], List[String]) = rest match {
      case "--to" :: value :: tail =>
        val (options, paths) = split(tail)
        ("--to" :: value :: options, paths)
      case arg :: tail =>
        val (options, paths) = split(tail)
        if (arg.startsWith("--")) (arg :: options, paths) else (options, arg :: paths)
      case Nil => (Nil, Nil)
    }
    args match {
      case command :: rest =>
        val (options, paths) = split(rest)
        command :: options ::: paths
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
