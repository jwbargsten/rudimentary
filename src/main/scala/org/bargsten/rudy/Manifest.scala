package org.bargsten.rudy

import error.DecodeError
import TomlTable.quote

/** rudy.toml belongs to the user, so edits change only the affected lines and keep comments. */
object Manifest {
  private val Root = "dependencies"
  private val keys = Set("source", "to", "files") ++ Version.keys

  def parse(text: String): Either[DecodeError, List[Dependency]] = for {
    root         <- TomlTable.parse(Project.ManifestName, text, Set(Root))
    tables       <- root.findNamedTables(Root, keys)
    dependencies <- TomlTable.traverse(tables)(parseDependency)
    _            <- verifyDistinct(dependencies)
  } yield dependencies

  private def parseDependency(name: String, table: TomlTable): Either[DecodeError, Dependency] = for {
    source     <- table.requireString("source").flatMap(Source.parse)
    branch     <- table.findString("branch")
    tag        <- table.findString("tag")
    ref        <- table.findString("ref")
    version    <- Version.of(branch, tag, ref)
    to         <- table.findString("to")
    files      <- table.findStrings("files")
    mappings   <- parseMappings(name, to, files)
    dependency <- Dependency.of(name, source, version, mappings)
  } yield dependency

  private def parseMappings(
      name: String,
      to: Option[String],
      files: Option[List[(String, String)]]
  ): Either[DecodeError, List[Mapping]] = (to, files) match {
    case (Some(dest), None) => ProjectPath.parseDestination(dest).map(d => List(Mapping(os.sub, d)))
    case (None, Some(entries)) =>
      TomlTable.traverse(entries)((path, dest) =>
        for {
          p <- ProjectPath.parse(path)
          d <- ProjectPath.parseDestination(dest)
        } yield Mapping(p, d)
      )
    case _ => Left(DecodeError(s"$name: needs either 'to' for the whole source or [$Root.$name.files]"))
  }

  private def verifyDistinct(dependencies: List[Dependency]): Either[DecodeError, Unit] = {
    val clash = dependencies.flatMap(_.files.map(_.to)).combinations(2).collectFirst {
      case List(a, b) if a.startsWith(b) || b.startsWith(a) => DecodeError(s"destinations overlap: '$a' and '$b'")
    }
    clash.toLeft(())
  }

  def append(text: String, dependency: Dependency): Either[DecodeError, String] = {
    val header  = s"$Root.${dependency.name}"
    val fields  = ("source" -> dependency.source.toString) :: dependency.version.toField.toList
    val main    = s"[$header]\n" + fields.map((key, value) => s"$key = ${quote(value)}\n").mkString
    val files = dependency.files match {
      case List(Mapping(os.sub, to)) => s"to = ${quote(to.toString)}\n"
      case mappings                  => s"\n[$header.files]\n${mappings.map(renderMapping).mkString}"
    }
    val before = if (text.isBlank) "" else text.stripTrailing + "\n\n"
    verifyEdit(text, before + main + files)(dependency :: _)
  }

  def addFiles(text: String, name: String, mappings: List[Mapping]): Either[DecodeError, String] = {
    val lines = text.linesWithSeparators.toVector
    val start = lines.indexWhere(TomlTable.findHeader(_).contains(s"$Root.$name.files"))
    val next  = lines.indexWhere(TomlTable.findHeader(_).nonEmpty, start + 1)
    val end   = if (next < 0) lines.size else next
    val last  = lines.lastIndexWhere(l => !l.isBlank && !l.trim.startsWith("#"), end - 1)
    if (start < 0) Left(DecodeError(s"[$Root.$name.files] not found in ${Project.ManifestName}, add the files there by hand"))
    else {
      val before = lines.take(last + 1).mkString.stripLineEnd + "\n"
      verifyEdit(text, before + mappings.map(renderMapping).mkString + lines.drop(last + 1).mkString)(_.map { d =>
        if (d.name == name) d.copy(files = (d.files ++ mappings).sortBy(_.path.toString)) else d
      })
    }
  }

  def remove(text: String, name: String): Either[DecodeError, String] = {
    val header = s"$Root.$name"
    val lines  = text.linesWithSeparators.toVector
    // Comments directly above a header belong to it.
    val starts = lines.indices.toList.flatMap(i =>
      TomlTable.findHeader(lines(i)).map(_ -> (lines.lastIndexWhere(l => !l.trim.startsWith("#"), i - 1) + 1))
    )
    val ends = starts.map(_._2).drop(1) :+ lines.size
    val removed = starts
      .zip(ends)
      .collect { case ((h, start), end) if h == header || h.startsWith(s"$header.") => start until end }
      .flatten
      .toSet
    verifyEdit(text, lines.indices.filterNot(removed).map(lines).mkString)(_.filterNot(_.name == name))
  }

  private def renderMapping(mapping: Mapping): String = s"${quote(mapping.path.toString)} = ${quote(mapping.to.toString)}\n"

  /** The user may write the same content in ways these edits don't know, so the result must read as intended. */
  private def verifyEdit(before: String, after: String)(expected: List[Dependency] => List[Dependency]): Either[DecodeError, String] =
    for {
      old    <- parse(before)
      edited <- parse(after)
      _ <- Either.cond(
        edited == expected(old).sortBy(_.name),
        (),
        DecodeError(s"${Project.ManifestName} is written in a way rudy cannot edit, change it by hand and run 'rudy update'")
      )
    } yield after
}
