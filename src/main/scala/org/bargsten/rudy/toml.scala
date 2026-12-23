package org.bargsten.rudy

import java.time.Instant

import toml.Value

import error.DecodeError

/** Strict access to one TOML table: unknown keys and wrong types are errors. */
final class TomlTable private (name: String, values: Map[String, Value]) {
  def requireString(key: String): Either[DecodeError, String] =
    findString(key).flatMap(_.toRight(DecodeError(s"$name: '$key' is missing")))

  def findString(key: String): Either[DecodeError, Option[String]] = values.get(key) match {
    case None               => Right(None)
    case Some(Value.Str(v)) => Right(Some(v))
    case Some(_)            => Left(DecodeError(s"$name: '$key' must be a string"))
  }

  def findNumber(key: String): Either[DecodeError, Option[Long]] = values.get(key) match {
    case None               => Right(None)
    case Some(Value.Num(v)) => Right(Some(v))
    case Some(_)            => Left(DecodeError(s"$name: '$key' must be a number"))
  }

  def requireInstant(key: String): Either[DecodeError, Instant] = values.get(key) match {
    case Some(Value.OffsetDateTime(v)) => Right(v.toInstant)
    case _                             => Left(DecodeError(s"$name: '$key' must be a date-time with offset"))
  }

  def findTable(key: String, keys: Set[String]): Either[DecodeError, Option[TomlTable]] =
    TomlTable.traverse(values.get(key).toList)(TomlTable.of(s"$name: $key", _, keys)).map(_.headOption)

  /** The `[[key]]` tables. */
  def findTables(key: String, keys: Set[String]): Either[DecodeError, List[TomlTable]] = values.get(key) match {
    case None                    => Right(Nil)
    case Some(Value.Arr(tables)) => TomlTable.traverse(tables.zipWithIndex)((t, i) => TomlTable.of(s"$name: $key ${i + 1}", t, keys))
    case Some(_)                 => Left(DecodeError(s"$name: '$key' must be written as [[$key]]"))
  }

  /** The `[key.<name>]` tables, sorted by name. */
  def findNamedTables(key: String, keys: Set[String]): Either[DecodeError, List[(String, TomlTable)]] =
    findEntries(key).flatMap(entries =>
      TomlTable.traverse(entries.getOrElse(Nil))((name, value) => TomlTable.of(name, value, keys).map(name -> _))
    )

  /** A table of strings, sorted by key. */
  def findStrings(key: String): Either[DecodeError, Option[List[(String, String)]]] = findEntries(key).flatMap {
    case None          => Right(None)
    case Some(entries) =>
      TomlTable
        .traverse(entries) {
          case (entry, Value.Str(v)) => Right(entry -> v)
          case (entry, _)            => Left(DecodeError(s"$name: '$entry' must be a string"))
        }
        .map(Some(_))
  }

  private def findEntries(key: String): Either[DecodeError, Option[List[(String, Value)]]] = values.get(key) match {
    case None                    => Right(None)
    case Some(Value.Tbl(tables)) => Right(Some(tables.toList.sortBy(_._1)))
    case Some(_)                 => Left(DecodeError(s"$name: '$key' must be a table"))
  }
}

object TomlTable {
  private val Header = """\s*\[([^\[\]]+)\]\s*(?:#.*)?""".r

  def parse(file: String, text: String, keys: Set[String]): Either[DecodeError, TomlTable] = for {
    _ <- verifyHeaders(file, text)
    root <- toml.Toml.parse(text).left.map((_, message) => DecodeError(s"$file: $message"))
    tbl <- of(file, root, keys)
  } yield tbl

  /** The library silently drops the first of two equal tables, and a table that comes before its parent. */
  private def verifyHeaders(file: String, text: String): Either[DecodeError, Unit] = {
    val headers = text.linesIterator.collect { case Header(name) => toHeaderName(name) }.toList
    val lost = headers.zipWithIndex.collectFirst {
      case (header, i) if headers.take(i).exists(h => h == header || h.startsWith(s"$header.")) => header
    }
    lost.map(h => DecodeError(s"$file: [$h] appears twice or after its subtable")).toLeft(())
  }

  def findHeader(line: String): Option[String] = line.stripLineEnd match {
    case Header(name) => Some(toHeaderName(name))
    case _            => None
  }

  private def toHeaderName(name: String): String = name.filterNot(c => c.isWhitespace || c == '"' || c == '\'')

  private def of(name: String, value: Value, keys: Set[String]): Either[DecodeError, TomlTable] = value match {
    case Value.Tbl(values) =>
      val unknown = values.keySet -- keys
      Either.cond(
        unknown.isEmpty,
        TomlTable(name, values),
        DecodeError(s"$name: unknown key ${unknown.toList.sorted.mkString("'", "', '", "'")}")
      )
    case _ => Left(DecodeError(s"$name must be a table"))
  }

  def traverse[A, B](items: List[A])(f: A => Either[DecodeError, B]): Either[DecodeError, List[B]] =
    items.foldRight[Either[DecodeError, List[B]]](Right(Nil))((item, acc) => f(item).flatMap(b => acc.map(b :: _)))

  /** Values never contain control characters: they are checked on the way in. */
  def quote(v: String): String = "\"" + v.replace("\\", "\\\\").replace("\"", "\\\"") + "\""
}
