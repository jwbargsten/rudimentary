package org.bargsten.rudy

import error.ForbiddenError

/** The text of a dependency inside a file of the user, between two marker lines. The rest of the file is never changed. */
object Block {
  private val Start = ">>>"
  private val End = "<<<"
  private val AnyName = "[A-Za-z0-9_-]+"

  /** The text between the markers, or None without markers. */
  def read(text: String, name: String, path: os.SubPath): Option[String] = {
    val lines = Snippet.toLines(text)
    findMarkers(lines, name, path).map((start, end) => lines.slice(start + 1, end).mkString)
  }

  /** Content with markers of its own would damage the block, or that of another dependency in the same file. */
  def verifyContent(content: String, path: os.SubPath): Unit =
    if (Snippet.toLines(content).exists(l => isMarker(l, Start, AnyName) || isMarker(l, End, AnyName)))
      throw ForbiddenError(s"$path: the source contains rudy's markers itself")

  /** Replaces the block where it is, or appends it. */
  def write(text: String, name: String, path: os.SubPath, content: String, snippet: Snippet): String = {
    val lines = Snippet.toLines(text)
    val block = renderMarker(Start, name, snippet) + content + renderMarker(End, name, snippet)
    findMarkers(lines, name, path) match {
      case Some((start, end))           => lines.take(start).mkString + block + lines.drop(end + 1).mkString
      case None if text.isEmpty         => block
      case None if !text.endsWith("\n") => s"$text\n\n$block"
      case None if lines.last.isBlank   => text + block
      case None                         => s"$text\n$block"
    }
  }

  def remove(text: String, name: String, path: os.SubPath): String = dropLines(text, name, path)((start, end, i) => i >= start && i <= end)

  def removeMarkers(text: String, name: String, path: os.SubPath): String =
    dropLines(text, name, path)((start, end, i) => i == start || i == end)

  private def dropLines(text: String, name: String, path: os.SubPath)(isDropped: (Int, Int, Int) => Boolean): String = {
    val lines = Snippet.toLines(text)
    findMarkers(lines, name, path).fold(text) { (start, end) =>
      lines.zipWithIndex.collect { case (line, i) if !isDropped(start, end, i) => line }.mkString
    }
  }

  /** Any comment style counts, so that changing `comment` still finds the block. */
  private def isMarker(line: String, arrows: String, name: String): Boolean =
    line.trim.matches(s"(\\S+\\s+)?$arrows rudy:$name(\\s+\\S+)?")

  private def findMarkers(lines: Vector[String], name: String, path: os.SubPath): Option[(Int, Int)] = {
    def find(arrows: String): Vector[Int] = lines.indices.filter(i => isMarker(lines(i), arrows, name)).toVector
    (find(Start), find(End)) match {
      case (Vector(), Vector())                        => None
      case (Vector(start), Vector(end)) if start < end => Some((start, end))
      case _                                           =>
        throw ForbiddenError(
          s"$path: the markers of '$name' are damaged, there must be one '$Start rudy:$name' and one '$End rudy:$name' after it"
        )
    }
  }

  private def renderMarker(arrows: String, name: String, snippet: Snippet): String = {
    val parts = snippet.comment.mkString.split(' ').toList
    s"${snippet.indent.mkString}${(parts.take(1) ++ List(arrows, s"rudy:$name") ++ parts.drop(1)).mkString(" ")}\n"
  }
}
