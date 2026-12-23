package org.bargsten.rudy

import java.util.regex.Pattern

import error.DecodeError
import TomlTable.quote

final case class Manifest(onConflict: Option[OnConflict], dependencies: List[Dependency]) {

  /** An option on the command line wins, then the setting of the dependency, then the one for all. */
  def chooseMode(name: String, option: UpdateMode): UpdateMode = {
    val setting = dependencies.find(_.name == name).flatMap(_.onConflict).orElse(onConflict)
    if (option == UpdateMode.Safe && setting.contains(OnConflict.Overwrite)) UpdateMode.Overwrite else option
  }
}

/** rudy.toml belongs to the user, so edits change only the affected lines and keep comments. */
object Manifest {
  private val Header = "[[dependency]]"
  private val keys = Set("name", "source", "target", "files", "on_conflict") ++ Version.keys ++ Snippet.keys

  def parse(text: String): Either[DecodeError, Manifest] = for {
    root <- TomlTable.parse(Project.ManifestName, text, Set("dependency", "on_conflict"))
    onConflict <- parseOnConflict(root)
    tables <- root.findTables("dependency", keys)
    dependencies <- TomlTable.traverse(tables)(parseDependency)
    _ <- verifyDistinct(dependencies)
  } yield Manifest(onConflict, dependencies.sortBy(_.name))

  private def parseOnConflict(table: TomlTable): Either[DecodeError, Option[OnConflict]] =
    table.findString("on_conflict").flatMap(v => TomlTable.traverse(v.toList)(OnConflict.parse)).map(_.headOption)

  private def parseDependency(table: TomlTable): Either[DecodeError, Dependency] = for {
    name <- table.requireString("name")
    source <- table.requireString("source").flatMap(Source.parse)
    branch <- table.findString("branch")
    tag <- table.findString("tag")
    ref <- table.findString("ref")
    version <- Version.of(branch, tag, ref)
    target <- table.findString("target")
    files <- table.findTables("files", Set("src", "dst") ++ Snippet.keys)
    mappings <- parseMappings(name, table, target, files)
    dependency <- Dependency.of(name, source, version, mappings)
    onConflict <- parseOnConflict(table)
  } yield dependency.copy(onConflict = onConflict)

  private def parseMappings(
      name: String,
      table: TomlTable,
      target: Option[String],
      files: List[TomlTable]
  ): Either[DecodeError, List[Mapping]] =
    (target, files) match {
      case (Some(dest), Nil) =>
        for {
          path <- ProjectPath.parseDestination(dest)
          snippet <- Snippet.parse(table, path)
        } yield List(Mapping(os.sub, path, snippet))
      case (None, _ :: _) if table.findKey(Snippet.keys).nonEmpty =>
        Left(DecodeError(s"$name: '${table.findKey(Snippet.keys).mkString}' belongs to an entry of 'files'"))
      case (None, _ :: _) => TomlTable.traverse(files)(parseMapping)
      case _              => Left(DecodeError(s"$name: needs either 'target' for the whole source or 'files'"))
    }

  private def parseMapping(table: TomlTable): Either[DecodeError, Mapping] = for {
    src <- table.requireString("src").flatMap(ProjectPath.parse)
    dst <- table.requireString("dst").flatMap(ProjectPath.parseDestination)
    snippet <- Snippet.parse(table, dst)
  } yield Mapping(src, dst, snippet)

  private def verifyDistinct(dependencies: List[Dependency]): Either[DecodeError, Unit] = {
    val names = dependencies.map(_.name)
    val duplicate = names.diff(names.distinct).headOption.map(n => DecodeError(s"the name '$n' is used twice"))
    def sharesFile(a: (String, Mapping), b: (String, Mapping)): Boolean =
      a._1 != b._1 && a._2.dst == b._2.dst && a._2.snippet.isBlock && b._2.snippet.isBlock
    val clash = dependencies.flatMap(d => d.files.map(d.name -> _)).combinations(2).collectFirst {
      case List(a, b) if (a._2.dst.startsWith(b._2.dst) || b._2.dst.startsWith(a._2.dst)) && !sharesFile(a, b) =>
        DecodeError(s"destinations overlap: '${a._2.dst}' and '${b._2.dst}'")
    }
    duplicate.orElse(clash).toLeft(())
  }

  def append(text: String, dependency: Dependency): Either[DecodeError, String] = {
    val fields = List("name" -> dependency.name, "source" -> dependency.source.toString) ++ dependency.version.toField
    val files = dependency.files match {
      case List(Mapping(os.sub, dst, snippet)) =>
        (("target" -> quote(dst.toString)) :: snippet.toFields(dst)).map((key, value) => s"$key = $value\n").mkString
      case mappings => s"files = [\n${mappings.map(renderMapping).mkString}]\n"
    }
    val before = if (text.isBlank) "" else text.stripTrailing + "\n\n"
    val table = s"$Header\n${fields.map((key, value) => s"$key = ${quote(value)}\n").mkString}$files"
    verifyEdit(text, before + table)(dependency :: _)
  }

  def addFiles(text: String, name: String, mappings: List[Mapping]): Either[DecodeError, String] = {
    val lines = text.linesWithSeparators.toVector
    val (start, end) = findTable(lines, name).getOrElse((0, 0))
    val list = lines.indexWhere(_.matches("""\s*files\s*=\s*\[\s*(#.*)?\R?"""), start)
    val close = lines.indexWhere(_.trim.startsWith("]"), list)
    if (list < 0 || close < 0 || close >= end) Left(notEditable)
    else {
      // The last entry may lack its comma.
      val before = lines.take(close).map(l => if (l.trim.endsWith("}")) l.stripTrailing + ",\n" else l)
      verifyEdit(text, (before ++ mappings.map(renderMapping) ++ lines.drop(close)).mkString)(_.map { d =>
        if (d.name == name) d.copy(files = (d.files ++ mappings).sortBy(m => (m.src.toString, m.dst.toString))) else d
      })
    }
  }

  def remove(text: String, name: String): Either[DecodeError, String] = {
    val lines = text.linesWithSeparators.toVector
    val (start, end) = findTable(lines, name).getOrElse((0, 0))
    verifyEdit(text, (lines.take(start) ++ lines.drop(end)).mkString)(_.filterNot(_.name == name))
  }

  /** Removes entries of `files`, or the dependency when none is left. */
  def removeFiles(text: String, name: String, mappings: List[Mapping]): Either[DecodeError, String] =
    parse(text).flatMap { manifest =>
      if (manifest.dependencies.exists(d => d.name == name && d.files.forall(mappings.contains))) remove(text, name)
      else {
        val lines = text.linesWithSeparators.toVector
        val (start, end) = findTable(lines, name).getOrElse((0, 0))
        def hasValue(line: String, key: String, value: os.SubPath): Boolean =
          List(quote(value.toString), s"'$value'").exists(v => line.matches(s".*\\b$key\\s*=\\s*${Pattern.quote(v)}.*\\R?"))
        def isRemoved(line: String): Boolean =
          line.trim.startsWith("{") && mappings.exists(m => hasValue(line, "src", m.src) && hasValue(line, "dst", m.dst))
        val kept = lines.zipWithIndex.collect { case (line, i) if i < start || i >= end || !isRemoved(line) => line }
        verifyEdit(text, kept.mkString)(_.map(d => if (d.name == name) d.copy(files = d.files.filterNot(mappings.contains)) else d))
      }
    }

  /** The lines of a dependency, from the comments directly above its header to those above the next one. */
  private def findTable(lines: Vector[String], name: String): Option[(Int, Int)] = {
    val starts = lines.indices
      .filter(i => lines(i).trim.startsWith(Header))
      .map(i => lines.lastIndexWhere(l => !l.trim.startsWith("#"), i - 1) + 1)
    val isName = s"""\\s*name\\s*=\\s*["']$name["']\\s*(#.*)?\\R?"""
    starts.zip(starts.drop(1) :+ lines.size).find((start, end) => lines.slice(start, end).exists(_.matches(isName)))
  }

  private def renderMapping(mapping: Mapping): String = {
    val fields = List("src" -> quote(mapping.src.toString), "dst" -> quote(mapping.dst.toString)) ++ mapping.snippet.toFields(mapping.dst)
    s"  { ${fields.map((key, value) => s"$key = $value").mkString(", ")} },\n"
  }

  private def notEditable: DecodeError =
    DecodeError(s"${Project.ManifestName} is written in a way rudy cannot edit, change it by hand and run 'rudy update'")

  /** The user may write the same content in ways these edits don't know, so the result must read as intended. */
  private def verifyEdit(before: String, after: String)(expected: List[Dependency] => List[Dependency]): Either[DecodeError, String] =
    for {
      old <- parse(before)
      edited <- parse(after)
      _ <- Either.cond(edited == old.copy(dependencies = expected(old.dependencies).sortBy(_.name)), (), notEditable)
    } yield after
}
