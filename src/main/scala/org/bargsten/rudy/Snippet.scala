package org.bargsten.rudy

import java.nio.ByteBuffer
import java.nio.charset.{CharacterCodingException, StandardCharsets}
import java.util.regex.{Pattern, PatternSyntaxException}

import error.{DecodeError, ForbiddenError, NotFoundError}
import TomlTable.quote

/** One end of a range: a line number, a regex, or for the end a number of lines. */
enum Bound {
  case Line(number: Int)
  case Match(regex: String, inclusive: Boolean)
  case Count(lines: Int)

  def toToml: String = this match {
    case Line(number)            => number.toString
    case Match(regex, inclusive) => quote(s"/$regex/${if (inclusive) "+" else ""}")
    case Count(lines)            => quote(s"+$lines")
  }
}

object Bound {
  private val MatchPattern = "/(.+)/(\\+?)".r
  private val CountPattern = "\\+([1-9][0-9]{0,8})".r

  def of(v: Long | String): Either[DecodeError, Bound] = v match {
    case n: Long if n >= 1 && n <= Int.MaxValue => Right(Line(n.toInt))
    case text: String                           => parse(text)
    case n                                      => Left(invalid(n.toString))
  }

  private def parse(v: String): Either[DecodeError, Bound] = v match {
    case CountPattern(lines)       => Right(Count(lines.toInt))
    case MatchPattern(regex, plus) =>
      try {
        Pattern.compile(regex)
        Right(Match(regex, plus.nonEmpty))
      } catch { case e: PatternSyntaxException => Left(DecodeError(s"invalid regex /$regex/: ${e.getDescription}")) }
    case _ => Left(invalid(v))
  }

  private def invalid(v: String): DecodeError =
    DecodeError(s"invalid range value '$v': expected a line number, \"/regex/\", \"/regex/+\" or \"+<lines>\"")
}

/** The lines from `start` to `end`, or to the end of the file. */
final case class LineRange(start: Bound, end: Option[Bound])

object LineRange {
  private val OptionPattern = "([0-9]+|/.+?/)(?:,([0-9]+|\\+[0-9]+|/.+/\\+?))?".r

  def of(values: List[Long | String]): Either[DecodeError, LineRange] =
    TomlTable.traverse(values)(Bound.of).flatMap {
      case (_: Bound.Count | Bound.Match(_, true)) :: _ => Left(DecodeError("a range starts with a line number or \"/regex/\""))
      case List(Bound.Line(a), Bound.Line(b)) if b < a  => Left(DecodeError(s"the range ends at line $b, before its start $a"))
      case List(start)                                  => Right(LineRange(start, None))
      case List(start, end)                             => Right(LineRange(start, Some(end)))
      case _                                            => Left(DecodeError("a range is a list of a start and an optional end"))
    }

  /** The command line form: `10,50` or `/start/,/end/`. */
  def parseOption(v: String): Either[DecodeError, LineRange] = v match {
    case OptionPattern(start, end) => of((List(start) ++ Option(end)).map(toValue))
    case _                         => Left(DecodeError(s"invalid range '$v': expected a form like 10,50 or /start/,/end/"))
  }

  private def toValue(v: String): Long | String = v.toLongOption.filterNot(_ => v.startsWith("+")).getOrElse(v)
}

/** How a source file is turned into what is installed. With a `comment`, it becomes a block between markers in that comment style. */
final case class Snippet(range: Option[LineRange], indent: Option[String], comment: Option[String]) {
  def isBlock: Boolean = comment.nonEmpty

  def isEmpty: Boolean = this == Snippet.Whole

  /** Picks the range, then replaces the indentation all lines share. */
  def extract(file: RemoteFile): RemoteFile =
    if (isEmpty) file
    else {
      val lines = Snippet.toLines(Snippet.decode(file.content, file.path))
      val picked = range.fold(lines)(Snippet.pick(lines, _, file.path))
      val text = indent.fold(picked)(Snippet.indentLines(picked, _)).mkString
      // The end marker of a block needs a line of its own.
      val content = if (isBlock && text.nonEmpty && !text.endsWith("\n")) text + "\n" else text
      file.copy(content = content.getBytes(StandardCharsets.UTF_8))
    }

  /** Keys and values as TOML, for rudy.toml and rudy.lock. */
  def toFields(dst: os.SubPath): List[(String, String)] = List(
    range.map(r => "range" -> (r.start :: r.end.toList).map(_.toToml).mkString("[", ", ", "]")),
    indent.map(i => "indent" -> (if (i.forall(_ == ' ')) i.length.toString else quote(i))),
    comment.map(_ => "block" -> "true"),
    comment.filterNot(CommentStyle.find(dst).contains).map(c => "comment" -> quote(c))
  ).flatten
}

object Snippet {
  val Whole: Snippet = Snippet(None, None, None)
  val keys: Set[String] = Set("range", "indent", "block", "comment")

  private val MaxIndent = 200

  def of(
      range: Option[LineRange],
      indent: Option[Long | String],
      block: Boolean,
      comment: Option[String],
      dst: os.SubPath
  ): Either[DecodeError, Snippet] = for {
    prefix <- TomlTable.traverse(indent.toList)(parseIndent).map(_.headOption)
    style <- (block, comment) match {
      case (false, None)    => Right(None)
      case (false, Some(_)) => Left(DecodeError(s"$dst: 'comment' is only for blocks"))
      case (true, Some(c))  => CommentStyle.parse(c).map(Some(_))
      case (true, None)     =>
        CommentStyle.find(dst).map(Some(_)).toRight(DecodeError(s"$dst: unknown comment style, set 'comment', for example to \"#\""))
    }
  } yield Snippet(range, prefix, style)

  def parse(table: TomlTable, dst: os.SubPath): Either[DecodeError, Snippet] = for {
    values <- table.findScalars("range")
    range <- TomlTable.traverse(values.toList)(LineRange.of).map(_.headOption)
    indent <- table.findScalar("indent")
    block <- table.findBoolean("block")
    comment <- table.findString("comment")
    snippet <- of(range, indent, block.getOrElse(false), comment, dst)
  } yield snippet

  private def parseIndent(v: Long | String): Either[DecodeError, String] = v match {
    case n: Long if n >= 0 && n <= MaxIndent               => Right(" " * n.toInt)
    case s: String if s.forall(c => c == ' ' || c == '\t') => Right(s)
    case _ => Left(DecodeError(s"invalid indent '$v': expected a number of spaces, or a text of spaces and tabs"))
  }

  /** Lines with their line endings. */
  def toLines(text: String): Vector[String] = {
    val lines = Vector.newBuilder[String]
    var start = 0
    while (start < text.length) {
      val newline = text.indexOf('\n', start)
      val end = if (newline < 0) text.length else newline + 1
      lines += text.substring(start, end)
      start = end
    }
    lines.result()
  }

  def decode(content: Array[Byte], path: String): String =
    try StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(content)).toString
    catch { case _: CharacterCodingException => throw ForbiddenError(s"$path is not a UTF-8 text file: it can only be installed whole") }

  private def pick(lines: Vector[String], range: LineRange, path: String): Vector[String] = {
    def fail(what: String): Nothing = throw NotFoundError(s"$path: $what")
    def verifyLine(end: Int): Int = if (end > lines.size) fail(s"the range needs line $end, the file has ${lines.size}") else end
    def findMatch(regex: String, from: Int): Int = {
      val pattern = Pattern.compile(regex)
      val index = lines.indexWhere(l => pattern.matcher(l.stripLineEnd).find(), from)
      if (index < 0) fail(s"no line${if (from > 0) s" after line $from" else ""} matches /$regex/") else index
    }
    // `start` is the index of the first line, `end` the index after the last one.
    val start = range.start match {
      case Bound.Match(regex, _) => findMatch(regex, 0)
      case Bound.Line(number)    => verifyLine(number) - 1
      case Bound.Count(_)        => fail("a range cannot start with a number of lines")
    }
    val end = range.end match {
      case None                              => lines.size
      case Some(Bound.Line(number))          => verifyLine(number)
      case Some(Bound.Count(count))          => verifyLine(start + count)
      case Some(Bound.Match(regex, include)) => findMatch(regex, start + 1) + (if (include) 1 else 0)
    }
    if (end <= start) fail(s"the range ends at line $end, before its start ${start + 1}")
    lines.slice(start, end)
  }

  private def indentLines(lines: Vector[String], indent: String): Vector[String] = {
    val shared = lines
      .filterNot(_.isBlank)
      .map(_.takeWhile(c => c == ' ' || c == '\t'))
      .reduceOption((a, b) => a.zip(b).takeWhile(_ == _).map(_._1).mkString)
      .getOrElse("")
    lines.map(l => if (l.isBlank) l.dropWhile(c => c == ' ' || c == '\t') else indent + l.drop(shared.length))
  }
}

/** `#` for a comment up to the end of the line, or an opening and a closing part such as `<!-- -->`. */
object CommentStyle {
  private val hashNames =
    Set("Makefile", "Dockerfile", "Justfile", "Gemfile", "Rakefile", "CODEOWNERS", ".gitattributes", ".editorconfig", ".env", ".envrc") ++
      Set(".bashrc", ".bash_profile", ".profile", ".zshrc", ".zshenv", ".zprofile", ".npmrc")
  private val styles: Map[String, String] = List(
    "#" -> "yml yaml toml sh bash zsh fish py rb pl r jl conf cfg properties env tf nix mk cmake ps1 graphql ex exs",
    "//" -> ("scala sc sbt mill java kt kts groovy gradle js mjs cjs jsx ts mts cts tsx jsonc json5 jsonnet libsonnet " +
      "go rs c h cc cpp hpp cs swift dart proto scss less zig php"),
    "/* */" -> "css",
    "<!-- -->" -> "md html htm xml svg vue",
    "--" -> "sql lua hs elm",
    ";" -> "ini el clj cljs scm lisp",
    "%" -> "tex erl"
  ).flatMap((style, extensions) => extensions.split(' ').map(_ -> style)).toMap

  def find(path: os.SubPath): Option[String] =
    if (hashNames(path.last) || path.last.matches("\\..+ignore")) Some("#") else styles.get(path.ext.toLowerCase)

  def parse(v: String): Either[DecodeError, String] = v.trim.split("\\s+").toList match {
    case parts if parts.head.nonEmpty && parts.size <= 2 && !v.exists(_.isControl) => Right(parts.mkString(" "))
    case _ => Left(DecodeError(s"invalid comment '$v': expected a form like \"#\" or \"<!-- -->\""))
  }
}
