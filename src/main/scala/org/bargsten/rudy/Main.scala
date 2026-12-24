package org.bargsten.rudy

import scala.cli.build.BuildInfo

import sttp.client4.curl.CurlBackend

import error.{DecodeError, DomainError}

object Main {
  def main(args: Array[String]): Unit = Cli.parse(args.toList) match {
    case Left(help) if help.errors.isEmpty => println(help)
    case Left(help)                        =>
      System.err.println(Cli.renderErrors(help))
      sys.exit(1)
    case Right(command) =>
      try runCommand(command, openProject())
      catch {
        case e: DomainError         => exitWithError(e.msg)
        case e: java.io.IOException => exitWithError(s"${e.getClass.getSimpleName}: ${e.getMessage}")
      }
  }

  private def runCommand(command: CliCommand, project: Project): Unit = command match {
    case add: CliCommand.Add =>
      val files = chooseMappings(add.source, add.paths, add.dst)
        .map(m => m.copy(snippet = Snippet.of(add.range, add.indent, add.block, add.comment, m.dst).toTry.get))
      printReports(project.add(add.name, add.source, add.version, files, add.force))
    case CliCommand.Install             => printReports(project.install())
    case CliCommand.Update(names, mode) =>
      val reports = project.update(names, mode)
      printReports(reports)
      if (reports.exists(_.problem)) sys.exit(1)
    case CliCommand.Outdated(names) =>
      val reports = project.findOutdated(names)
      printReports(reports)
      if (reports.nonEmpty) sys.exit(1)
    case CliCommand.Status(json)        => printStatus(project.readStatus(), json)
    case CliCommand.Diff(target)        => print(project.diff(target))
    case CliCommand.Resolve(target)     => printReports(project.resolve(target))
    case CliCommand.Remove(name, force) => printReports(project.remove(name, force))
    case CliCommand.Eject(name)         => printReports(project.eject(name))
    case CliCommand.PrintVersion        => println(Cli.renderVersion(BuildInfo.projectVersion))
  }

  private def exitWithError(message: String): Unit = {
    System.err.println(s"rudy: ${removeControls(message)}")
    sys.exit(1)
  }

  /** Messages may quote names and answers from outside, which must not control the terminal. */
  private def removeControls(text: String): String = text.filter(c => c == '\n' || !c.isControl)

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
      println(removeControls((name :: whole.map(_.outcome)).mkString(": ")))
      files.sortBy(_.path.mkString).foreach(r => println(removeControls(s"  ${r.path.mkString}: ${r.outcome}")))
    }

  private def printStatus(status: ProjectStatus, json: Boolean): Unit =
    if (json) println(ujson.write(toJson(status), indent = 2))
    else
      printReports(
        status.files.map(f => Report.of(f.file, f.state.label)) ++
          status.empty.map(e => Report(e.name, Some(e.mapping.dst), "empty")) ++
          status.notInstalled.map(Report(_, None, "not installed, run 'rudy update'")) ++
          status.changed.map(Report(_, None, "rudy.lock does not match rudy.toml, run 'rudy update'"))
      )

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
}
