package org.bargsten.rudy

import java.nio.charset.StandardCharsets.UTF_8

import scala.collection.mutable.ListBuffer

import error.UpstreamError

final case class RemoteFile(path: String, content: Array[Byte], executable: Boolean) {
  val hash: String = s"sha256:${Sha256.toHex(content)}"
}

/** Regular files of a tar archive (ustar with pax and GNU long names). Links and devices are left out. */
object Tar {
  private val BlockSize = 512

  def extract(archive: Array[Byte]): List[RemoteFile] = {
    val files                    = ListBuffer.empty[RemoteFile]
    var longName: Option[String] = None
    var pos                      = 0
    while (pos + BlockSize <= archive.length && archive(pos) != 0) {
      val header = archive.slice(pos, pos + BlockSize)
      val size   = parseOctal(header, 124, 12)
      val start  = pos + BlockSize
      if (size > archive.length - start) throw UpstreamError("the archive is truncated")
      val content = archive.slice(start, start + size.toInt)
      header(156).toChar match {
        case 'x' => longName = parsePaxPath(content).orElse(longName)
        case 'L' => longName = Some(readString(content, 0, content.length))
        case kind =>
          if (kind == '0' || kind == 0) {
            val executable = (parseOctal(header, 100, 8) & 0x49) != 0 // 0111
            files += RemoteFile(longName.getOrElse(readName(header)), content, executable)
          }
          longName = None
      }
      pos = start + (size.toInt + BlockSize - 1) / BlockSize * BlockSize
    }
    files.toList
  }

  private def readName(header: Array[Byte]): String = {
    val name   = readString(header, 0, 100)
    val prefix = if (readString(header, 257, 5) == "ustar") readString(header, 345, 155) else ""
    if (prefix.isEmpty) name else s"$prefix/$name"
  }

  private def readString(bytes: Array[Byte], offset: Int, length: Int): String =
    String(bytes.slice(offset, offset + length).takeWhile(_ != 0), UTF_8)

  private def parseOctal(header: Array[Byte], offset: Int, length: Int): Long =
    java.lang.Long.parseLong("0" + readString(header, offset, length).trim, 8)

  /** Pax records are `<length> <key>=<value>\n`, where length counts the bytes of the whole record. */
  private def parsePaxPath(content: Array[Byte]): Option[String] = {
    var path: Option[String] = None
    var pos                  = 0
    while (pos < content.length) {
      val length = String(content.drop(pos).takeWhile(_ != ' '), UTF_8).toInt
      val record = String(content.slice(pos, pos + length - 1), UTF_8).dropWhile(_ != ' ').drop(1)
      if (record.startsWith("path=")) path = Some(record.stripPrefix("path="))
      pos += length
    }
    path
  }
}
