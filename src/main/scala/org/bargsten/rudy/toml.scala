package org.bargsten.rudy

import java.time.Instant

import toml.Value

import error.DecodeError

/** Strict access to one TOML table: unknown keys and wrong types are errors. */
final class TomlTable private (name: String, values: Map[String, Value]) {
  def requireString(key: String): Either[DecodeError, String] =
    findString(key).flatMap(_.toRight(DecodeError(s"$name: '$key' is missing")))

  def findString(key: String): Either[DecodeError, Option[String]] = values.get(key) match {
    case None                => Right(None)
    case Some(Value.Str(v))  => Right(Some(v))
    case Some(_)             => Left(DecodeError(s"$name: '$key' must be a string"))
  }

  def requireInstant(key: String): Either[DecodeError, Instant] = values.get(key) match {
    case Some(Value.OffsetDateTime(v)) => Right(v.toInstant)
    case _                             => Left(DecodeError(s"$name: '$key' must be a date-time with offset"))
  }

  def findTable(key: String, keys: Set[String]): Either[DecodeError, Option[TomlTable]] = values.get(key) match {
    case None    => Right(None)
    case Some(v) => TomlTable.of(s"$name.$key", v, keys).map(Some(_))
  }
}

object TomlTable {
  /** Reads a document that consists only of `[[name]]` tables. */
  def parseAll(file: String, text: String, name: String, keys: Set[String]): Either[DecodeError, List[TomlTable]] =
    toml.Toml.parse(text) match {
      case Left((_, message)) => Left(DecodeError(s"$file: $message"))
      case Right(root) =>
        for {
          _ <- verifyKeys(file, root.values, Set(name))
          tables <- root.values.get(name) match {
            case None                    => Right(Nil)
            case Some(Value.Arr(tables)) => traverse(tables.zipWithIndex)((t, i) => of(s"$file: $name ${i + 1}", t, keys))
            case Some(_)                 => Left(DecodeError(s"$file: '$name' must be written as [[$name]]"))
          }
        } yield tables
    }

  private def of(name: String, value: Value, keys: Set[String]): Either[DecodeError, TomlTable] = value match {
    case Value.Tbl(values) => verifyKeys(name, values, keys).map(_ => TomlTable(name, values))
    case _                 => Left(DecodeError(s"$name must be a table"))
  }

  private def verifyKeys(name: String, values: Map[String, Value], keys: Set[String]): Either[DecodeError, Unit] = {
    val unknown = values.keySet -- keys
    Either.cond(unknown.isEmpty, (), DecodeError(s"$name: unknown key ${unknown.toList.sorted.mkString("'", "', '", "'")}"))
  }

  def traverse[A, B](items: List[A])(f: A => Either[DecodeError, B]): Either[DecodeError, List[B]] =
    items.foldRight[Either[DecodeError, List[B]]](Right(Nil))((item, acc) => f(item).flatMap(b => acc.map(b :: _)))

  /** Values never contain control characters: paths and URLs are checked on the way in. */
  def quote(v: String): String = "\"" + v.replace("\\", "\\\\").replace("\"", "\\\"") + "\""
}
