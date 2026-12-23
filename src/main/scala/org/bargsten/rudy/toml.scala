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

  def findBoolean(key: String): Either[DecodeError, Option[Boolean]] = values.get(key) match {
    case None                => Right(None)
    case Some(Value.Bool(v)) => Right(Some(v))
    case Some(_)             => Left(DecodeError(s"$name: '$key' must be true or false"))
  }

  /** A number or a string. */
  def findScalar(key: String): Either[DecodeError, Option[Long | String]] =
    TomlTable.traverse(values.get(key).toList)(toScalar(key, _)).map(_.headOption)

  def findScalars(key: String): Either[DecodeError, Option[List[Long | String]]] = values.get(key) match {
    case None                   => Right(None)
    case Some(Value.Arr(items)) => TomlTable.traverse(items)(toScalar(key, _)).map(Some(_))
    case Some(_)                => Left(DecodeError(s"$name: '$key' must be a list"))
  }

  private def toScalar(key: String, value: Value): Either[DecodeError, Long | String] = value match {
    case Value.Num(v) => Right(v)
    case Value.Str(v) => Right(v)
    case _            => Left(DecodeError(s"$name: '$key' takes numbers and strings"))
  }

  def findKey(keys: Set[String]): Option[String] = values.keys.find(keys)

  def requireInstant(key: String): Either[DecodeError, Instant] = values.get(key) match {
    case Some(Value.OffsetDateTime(v)) => Right(v.toInstant)
    case _                             => Left(DecodeError(s"$name: '$key' must be a date-time with offset"))
  }

  /** `[[key]]` tables, or an array of inline tables. */
  def findTables(key: String, keys: Set[String]): Either[DecodeError, List[TomlTable]] = values.get(key) match {
    case None                    => Right(Nil)
    case Some(Value.Arr(tables)) => TomlTable.traverse(tables.zipWithIndex)((t, i) => TomlTable.of(s"$name: $key ${i + 1}", t, keys))
    case Some(_)                 => Left(DecodeError(s"$name: '$key' must be a list of tables"))
  }

}

object TomlTable {
  private val Header = """\s*\[([^\[\]]+)\]\s*(?:#.*)?""".r

  def parse(file: String, text: String, keys: Set[String]): Either[DecodeError, TomlTable] = for {
    _ <- verifyHeaders(file, text)
    root <- toml.Toml.parse(text).left.map((_, message) => DecodeError(s"$file: $message"))
    tbl <- of(file, root, keys)
  } yield tbl

  /** No file of rudy has `[name]` tables, and the library silently drops some that are misplaced. */
  private def verifyHeaders(file: String, text: String): Either[DecodeError, Unit] =
    text.linesIterator
      .collectFirst { case Header(name) => DecodeError(s"$file: unexpected table [$name]") }
      .toLeft(())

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

  /** An inline table on a line of its own, for a list with one entry per line. */
  def renderEntry(fields: List[(String, String)]): String = s"  { ${fields.map((key, value) => s"$key = $value").mkString(", ")} },\n"

  def traverse[A, B](items: List[A])(f: A => Either[DecodeError, B]): Either[DecodeError, List[B]] =
    items.foldRight[Either[DecodeError, List[B]]](Right(Nil))((item, acc) => f(item).flatMap(b => acc.map(b :: _)))

  /** Values contain no control characters but tabs: they are checked on the way in. */
  def quote(v: String): String = "\"" + v.replace("\\", "\\\\").replace("\"", "\\\"").replace("\t", "\\t") + "\""
}
