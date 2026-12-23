package org.bargsten.rudy

import error.DecodeError
import TomlTable.quote

/** rudy.toml belongs to the user, so edits change only the affected `[[dependency]]` and keep comments. */
object Manifest {
  private val Header = "[[dependency]]"
  private val keys   = Set("source", "ref", "path", "to")

  def parse(text: String): Either[DecodeError, List[Dependency]] = for {
    tables       <- TomlTable.parseAll(Project.ManifestName, text, "dependency", keys)
    dependencies <- TomlTable.traverse(tables)(parseDependency)
    _            <- verifyDistinct(dependencies)
  } yield dependencies

  private def parseDependency(table: TomlTable): Either[DecodeError, Dependency] = for {
    source     <- table.requireString("source").flatMap(Source.parse)
    ref        <- table.findString("ref")
    path       <- table.findString("path").flatMap(v => TomlTable.traverse(v.toList)(ProjectPath.parse).map(_.headOption))
    to         <- table.requireString("to").flatMap(ProjectPath.parseDestination)
    dependency <- Dependency.of(source, ref, path, to)
  } yield dependency

  private def verifyDistinct(dependencies: List[Dependency]): Either[DecodeError, Unit] = {
    val clash = dependencies.combinations(2).collectFirst {
      case List(a, b) if a.installs(b.to) || b.installs(a.to) => DecodeError(s"destinations overlap: '${a.to}' and '${b.to}'")
    }
    clash.toLeft(())
  }

  def append(text: String, dependency: Dependency): String = {
    val fields = List(
      Some("source" -> dependency.source.toString),
      dependency.ref.map("ref" -> _),
      dependency.path.map("path" -> _.toString),
      Some("to" -> dependency.to.toString)
    ).flatten.map((key, value) => s"$key = ${quote(value)}\n")
    val before = if (text.isBlank) "" else text.stripTrailing + "\n\n"
    s"$before$Header\n${fields.mkString}"
  }

  def remove(text: String, to: os.SubPath): String = {
    val lines  = text.linesWithSeparators.toVector
    val starts = lines.indices.filter(i => lines(i).trim.startsWith(Header))
    val ends   = starts.drop(1) :+ lines.size
    starts.zip(ends).find((start, end) => parse(lines.slice(start, end).mkString).exists(_.exists(_.to == to))) match {
      case None => text
      case Some((start, end)) =>
        // Comments directly above the next header belong to the next dependency.
        val next = if (end == lines.size) end else lines.lastIndexWhere(l => !l.trim.startsWith("#"), end - 1) + 1
        (lines.take(start) ++ lines.drop(next)).mkString
    }
  }
}
