package org.bargsten.rudy

import error.DecodeError
import TomlTable.quote

final case class Manifest(onConflict: Option[OnConflict], dependencies: List[Dependency]) {

  /** An option on the command line wins, then the setting of the dependency, then the one for all. The default is to overwrite. */
  def chooseMode(name: String, option: UpdateMode): UpdateMode = {
    val setting = dependencies.find(_.name == name).flatMap(_.onConflict).orElse(onConflict)
    if (option == UpdateMode.Safe && !setting.contains(OnConflict.Keep)) UpdateMode.Overwrite else option
  }
}

/** rudy.toml belongs to the user, so edits change only the affected lines and keep comments. */
object Manifest {
  private val Header = "[[dependency]]"
  private val NameLine = """\s*name\s*=\s*["']([^"']+)["']\s*(?:#.*)?\R?""".r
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
    files <- table.findTables("files", Mapping.keys)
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

  private def parseMapping(table: TomlTable): Either[DecodeError, Mapping] =
    table.requireString("src").flatMap(_ => Mapping.parse(table))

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

  /** Like uv, keeps the dependencies sorted if they are, and otherwise adds the new one at the end. */
  def add(text: String, dependency: Dependency): Either[DecodeError, String] = {
    val fields = List("name" -> dependency.name, "source" -> dependency.source.toString) ++ dependency.version.toField
    val files = dependency.files match {
      case List(Mapping(os.sub, dst, snippet)) =>
        (("target" -> quote(dst.toString)) :: snippet.toFields(dst)).map((key, value) => s"$key = $value\n").mkString
      case mappings => s"files = [\n${mappings.map(m => TomlTable.renderEntry(m.toFields)).mkString}]\n"
    }
    val table = s"$Header\n${fields.map((key, value) => s"$key = ${quote(value)}\n").mkString}$files"
    val lines = text.linesWithSeparators.toVector
    val tables = findTables(lines)
    val edited = findSortedPlace(tables.map(_.name), dependency.name).map(tables(_).start) match {
      case Some(next)           => s"${lines.take(next).mkString}$table\n${lines.drop(next).mkString}"
      case None if text.isBlank => table
      case None                 => s"${text.stripTrailing}\n\n$table"
    }
    verifyEdit(text, edited)(dependency :: _)
  }

  /** The index of the first item after the new one. None when it belongs at the end, or when the items are not sorted. */
  private def findSortedPlace[A](items: Vector[A], item: A)(using order: Ordering[A]): Option[Int] =
    Option.when(items == items.sorted)(items.indexWhere(order.gt(_, item))).filter(_ >= 0)

  def addFiles(text: String, name: String, mappings: List[Mapping]): Either[DecodeError, String] =
    mappings.foldLeft[Either[DecodeError, String]](Right(text))((acc, m) => acc.flatMap(addFile(_, name, m)))

  private def addFile(text: String, name: String, mapping: Mapping): Either[DecodeError, String] = {
    val lines = text.linesWithSeparators.toVector
    val table = findTables(lines).find(_.name == name).getOrElse(Table(name, 0, 0))
    val list = lines.indexWhere(_.matches("""\s*files\s*=\s*\[\s*(#.*)?\R?"""), table.start)
    val close = lines.indexWhere(_.trim.startsWith("]"), list)
    if (list < 0 || close < 0 || close >= table.end) Left(notEditable)
    else {
      val entries = (list + 1 until close).filter(lines(_).trim.startsWith("{")).toVector
      // Entries over several lines cannot be compared, then the new one goes to the end.
      val present = TomlTable.traverse(entries.toList)(i => parseEntry(lines(i))).toOption
      val place = present.flatMap(ms => findSortedPlace(ms.toVector, mapping)).map(i => findStart(lines, entries(i))).getOrElse(close)
      // The last entry may lack its comma.
      val before = lines.take(place).map(l => if (l.trim.endsWith("}")) l.stripTrailing + ",\n" else l)
      verifyEdit(text, (before ++ (TomlTable.renderEntry(mapping.toFields) +: lines.drop(place))).mkString)(_.map { d =>
        if (d.name == name) d.copy(files = (mapping :: d.files).sorted) else d
      })
    }
  }

  private def parseEntry(line: String): Either[DecodeError, Mapping] = for {
    root <- TomlTable.parse(Project.ManifestName, s"files = [\n$line\n]\n", Set("files"))
    tables <- root.findTables("files", Mapping.keys)
    mapping <- tables.headOption.toRight(notEditable).flatMap(parseMapping)
  } yield mapping

  def remove(text: String, name: String): Either[DecodeError, String] = {
    val lines = text.linesWithSeparators.toVector
    val table = findTables(lines).find(_.name == name).getOrElse(Table(name, 0, 0))
    verifyEdit(text, (lines.take(table.start) ++ lines.drop(table.end)).mkString)(_.filterNot(_.name == name))
  }

  final private case class Table(name: String, start: Int, end: Int)

  /** The lines of each dependency, from the comments directly above its header to those above the next one. */
  private def findTables(lines: Vector[String]): Vector[Table] = {
    val starts = lines.indices.filter(i => lines(i).trim.startsWith(Header)).map(findStart(lines, _)).toVector
    starts.zip(starts.drop(1) :+ lines.size).map { (start, end) =>
      Table(lines.slice(start, end).collectFirst { case NameLine(name) => name }.mkString, start, end)
    }
  }

  /** The first of the comment lines directly above a line. */
  private def findStart(lines: Vector[String], index: Int): Int = lines.lastIndexWhere(l => !l.trim.startsWith("#"), index - 1) + 1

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
