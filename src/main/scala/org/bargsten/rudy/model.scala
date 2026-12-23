package org.bargsten.rudy

import java.time.Instant

import scala.util.Try

import error.DecodeError

enum Source {
  case GitHub(owner: String, repo: String)
  case Url(url: String)

  override def toString: String = this match {
    case GitHub(owner, repo) => s"github:$owner/$repo"
    case Url(url)            => url
  }
}

object Source {
  private val GitHubPattern = "github:([A-Za-z0-9._-]+)/([A-Za-z0-9._-]+)".r

  def parse(v: String): Either[DecodeError, Source] = v match {
    case GitHubPattern(owner, repo)                                    => Right(GitHub(owner, repo))
    case url if url.startsWith("https://") || url.startsWith("http://") => Right(Url(url))
    case _ => Left(DecodeError(s"invalid source '$v': expected github:<owner>/<repo> or an http(s) URL"))
  }

  /** Splits `github:<owner>/<repo>@<ref>`. An `@` in a URL belongs to the URL. */
  def parseWithRef(v: String): Either[DecodeError, (Source, Option[String])] = v.split("@", 2) match {
    case Array(_, "") if v.startsWith("github:")       => Left(DecodeError(s"empty ref in '$v'"))
    case Array(source, ref) if v.startsWith("github:") => parse(source).map((_, Some(ref)))
    case _                                             => parse(v).map((_, None))
  }
}

/** What the user asked for: one `[[dependency]]` in rudy.toml. `path` is a file or a directory in the source. */
final case class Dependency(source: Source, ref: Option[String], path: Option[os.SubPath], to: os.SubPath) {
  def requested: Option[String] = source match {
    case _: Source.GitHub => Some(ref.getOrElse("HEAD"))
    case _: Source.Url    => None
  }

  def installs(dest: os.SubPath): Boolean = dest.startsWith(to)
}

object Dependency {
  def of(source: Source, ref: Option[String], path: Option[os.SubPath], to: os.SubPath): Either[DecodeError, Dependency] =
    source match {
      case Source.Url(url) if ref.nonEmpty || path.nonEmpty => Left(DecodeError(s"$url: a URL takes neither a ref nor a path"))
      case _                                                => Right(Dependency(source, ref, path, to))
    }
}

object ProjectPath {
  private val reserved = Set(".git", Project.CacheDir, Project.ManifestName, Project.LockfileName)

  def parse(v: String): Either[DecodeError, os.SubPath] =
    if (v.isEmpty || v.exists(_.isControl)) Left(DecodeError(s"invalid path '$v'"))
    else
      Try(os.SubPath(v)).toOption
        .filter(_.segments.nonEmpty)
        .toRight(DecodeError(s"invalid path '$v': must be relative and must not leave its root"))

  def parseDestination(v: String): Either[DecodeError, os.SubPath] = parse(v).flatMap(verifyCanInstall)

  def verifyCanInstall(dest: os.SubPath): Either[DecodeError, os.SubPath] =
    Either.cond(!reserved(dest.segments.head), dest, DecodeError(s"cannot install to '$dest': reserved"))
}

/** A newer upstream version that conflicts with local changes. */
final case class Incoming(resolved: String, url: String, fetchedAt: Instant, hash: String)

final case class LockedFile(
    path: os.SubPath,
    source: Source,
    requested: Option[String],
    resolved: String,
    upstream: os.SubPath,
    url: String,
    fetchedAt: Instant,
    baseHash: String,
    localHash: String,
    incoming: Option[Incoming]
) {
  def state: FileState = FileState.of(this, Some(localHash))
}

enum FileState {
  case Clean, Modified, Conflict, Deleted

  def label: String = toString.toLowerCase
}

object FileState {
  def of(file: LockedFile, localHash: Option[String]): FileState =
    if (file.incoming.nonEmpty) Conflict
    else
      localHash match {
        case None                => Deleted
        case Some(file.baseHash) => Clean
        case Some(_)             => Modified
      }
}
