package org.bargsten.rudy

import java.time.Instant

import scala.util.Try

import error.DecodeError

/** A source with refs that resolve to commits. */
sealed trait Repository

enum Source {
  case GitHub(owner: String, repo: String) extends Source, Repository
  case GitLab(project: String) extends Source, Repository
  case Git(url: String) extends Source, Repository
  case Url(url: String)

  override def toString: String = this match {
    case GitHub(owner, repo) => s"github:$owner/$repo"
    case GitLab(project)     => s"gitlab:$project"
    case Git(url)            => s"git+$url"
    case Url(url)            => url
  }
}

object Source {
  private val GitHubPattern = "github:([A-Za-z0-9._-]+)/([A-Za-z0-9._-]+)".r
  private val GitLabPattern = "gitlab:([A-Za-z0-9._-]+(?:/[A-Za-z0-9._-]+)+)".r

  private val GitPattern = "git\\+((?:https?|ssh|file)://\\S+)".r
  private val Password   = "[a-z]+://[^/@]*:[^/@]*@.*".r

  def parse(v: String): Either[DecodeError, Source] = v match {
    case GitPattern(Password())                                        => Left(DecodeError("a git URL must not contain a password: it would end up in rudy.lock"))
    case GitPattern(url)                                               => Right(Git(url))
    case GitHubPattern(owner, repo)                                    => Right(GitHub(owner, repo))
    case GitLabPattern(project)                                        => Right(GitLab(project))
    case url if url.startsWith("https://") || url.startsWith("http://") => Right(Url(url))
    case _ => Left(DecodeError(s"invalid source '$v': expected github:<owner>/<repo>, gitlab:<group>/<project>, git+<https, ssh or file URL> or an http(s) URL"))
  }

  /** Splits `<repository>@<ref>`. In a git URL the ref follows the path, `git@` before the host is the user. */
  def parseWithRef(v: String): Either[DecodeError, (Source, Option[String])] = {
    val host      = v.indexOf("://")
    val pathStart = if (host < 0) 0 else v.indexOf('/', host + 3)
    val at        = if (pathStart < 0) -1 else v.indexOf('@', pathStart)
    if (at < 0 || (host >= 0 && !v.startsWith("git+"))) parse(v).map((_, None))
    else if (at == v.length - 1) Left(DecodeError(s"empty ref in '$v'"))
    else parse(v.take(at)).map((_, Some(v.drop(at + 1))))
  }
}

/** What the user asked for: one `[[dependency]]` in rudy.toml. `path` is a file or a directory in the source. */
final case class Dependency(source: Source, ref: Option[String], path: Option[os.SubPath], to: os.SubPath) {
  def requested: Option[String] = source match {
    case _: Repository => Some(ref.getOrElse("HEAD"))
    case _: Source.Url => None
  }

  def installs(dest: os.SubPath): Boolean = dest.startsWith(to)

  def wants(upstreamPath: String): Boolean = path.forall(p => upstreamPath == p.toString || upstreamPath.startsWith(s"$p/"))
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
