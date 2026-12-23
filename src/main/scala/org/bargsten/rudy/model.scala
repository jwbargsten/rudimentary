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

  /** A file or directory on this machine, relative to the project or absolute. */
  case Local(path: String)

  override def toString: String = this match {
    case GitHub(owner, repo) => s"github:$owner/$repo"
    case GitLab(project)     => s"gitlab:$project"
    case Git(url)            => s"git+$url"
    case Url(url)            => url
    case Local(path)         => path
  }
}

object Source {
  private val GitHubPattern = "github:([A-Za-z0-9._-]+)/([A-Za-z0-9._-]+)".r
  private val GitLabPattern = "gitlab:([A-Za-z0-9._-]+(?:/[A-Za-z0-9._-]+)+)".r
  private val GitPattern = "git\\+((?:https?|ssh|file)://\\S+)".r
  private val UrlPattern = "(https?://\\S+)".r
  private val LocalPattern = "((?:\\.{1,2}|/|\\./.*|\\.\\./.*|/.*))".r
  private val Password = "[a-z]+://[^/@]*:[^/@]*@.*".r

  def parse(v: String): Either[DecodeError, Source] = v match {
    case _ if v.exists(_.isControl) => Left(DecodeError("a source must not contain control characters"))
    case GitHubPattern(owner, repo) => Right(GitHub(owner, repo))
    case GitLabPattern(project)     => Right(GitLab(project))
    case GitPattern(Password())     => Left(DecodeError("a git URL must not contain a password: it would end up in rudy.lock"))
    case GitPattern(url)            => Right(Git(url))
    case UrlPattern(url)            => Right(Url(url))
    case LocalPattern(path)         => Right(Local(path))
    case _                          =>
      val expected =
        "github:<owner>/<repo>, gitlab:<group>/<project>, git+<https, ssh or file URL>, an http(s) URL, or a path starting with ./, ../ or /"
      Left(DecodeError(s"invalid source '$v': expected $expected (branches, tags and refs are given separately)"))
  }
}

/** What to follow in a repository. */
enum Version {
  case Default
  case Branch(name: String)
  case Tag(name: String)
  case Ref(ref: String)

  def toRefName: String = this match {
    case Default      => "HEAD"
    case Branch(name) => s"refs/heads/$name"
    case Tag(name)    => s"refs/tags/$name"
    case Ref(ref)     => ref
  }

  /** Key and value in rudy.toml and rudy.lock. */
  def toField: Option[(String, String)] = this match {
    case Default      => None
    case Branch(name) => Some("branch" -> name)
    case Tag(name)    => Some("tag" -> name)
    case Ref(ref)     => Some("ref" -> ref)
  }
}

object Version {
  val keys: Set[String] = Set("branch", "tag", "ref")

  def isCommit(ref: String): Boolean = ref.matches("[0-9a-f]{40}")

  def of(branch: Option[String], tag: Option[String], ref: Option[String]): Either[DecodeError, Version] =
    branch.map(Branch(_)).toList ++ tag.map(Tag(_)) ++ ref.map(Ref(_)) match {
      case Nil                                                                                   => Right(Default)
      case List(version) if version.toField.exists((_, v) => v.isBlank || v.exists(_.isControl)) =>
        Left(DecodeError("branch, tag and ref must not be empty"))
      case List(Ref(v)) if !isCommit(v) && !v.startsWith("refs/") =>
        Left(DecodeError(s"invalid ref '$v': expected a full commit hash or refs/…, otherwise use branch or tag"))
      case List(version) => Right(version)
      case _             => Left(DecodeError("branch, tag and ref exclude each other"))
    }
}

/** Installs a file or directory of the source to a destination. An empty `src` means the whole source. */
final case class Mapping(src: os.SubPath, dst: os.SubPath, snippet: Snippet = Snippet.Whole) {

  /** Files at the same place exclude each other, unless they are blocks of different dependencies. */
  def installs(file: LockedFile): Boolean = file.path.startsWith(dst) && file.snippet.isBlock == snippet.isBlock
}

/** What the user asked for: a named collection of files from one source, one `[[dependency]]` in rudy.toml. */
final case class Dependency(name: String, source: Source, version: Version, files: List[Mapping], onConflict: Option[OnConflict] = None) {
  def findMapping(file: LockedFile): Option[Mapping] = files.find(_.installs(file))
}

object Dependency {
  def of(name: String, source: Source, version: Version, files: List[Mapping]): Either[DecodeError, Dependency] = source match {
    case _ if !name.matches("[A-Za-z0-9_-]+")           => Left(DecodeError(s"invalid name '$name': use letters, digits, - and _"))
    case _ if files.isEmpty                             => Left(DecodeError(s"$name: no files"))
    case _: Source.Url if files.exists(_.src != os.sub) => Left(DecodeError(s"$name: a URL is one file, use 'target'"))
    case _: (Source.Url | Source.Local) if version != Version.Default =>
      Left(DecodeError(s"$name: only repositories have branches, tags and refs"))
    case _ => Right(Dependency(name, source, version, files.sortBy(m => (m.src.toString, m.dst.toString))))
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

  def parseDestination(v: String): Either[DecodeError, os.SubPath] =
    parse(v).filterOrElse(dest => !reserved(dest.segments.head), DecodeError(s"cannot install to '$v': reserved"))
}

/** A newer upstream version that conflicts with local changes. */
final case class Incoming(resolved: String, url: String, fetchedAt: Instant, hash: String)

final case class LockedFile(
    name: String,
    path: os.SubPath,
    source: Source,
    version: Version,
    resolved: String,
    upstream: os.SubPath,
    url: String,
    fetchedAt: Instant,
    baseHash: String,
    localHash: String,
    incoming: Option[Incoming],
    snippet: Snippet = Snippet.Whole,
    empty: Boolean = false
) {

  /** What is installed: a whole file, or the block of a dependency in a file. */
  def target: (os.SubPath, Option[String]) = (path, Option.when(snippet.isBlock)(name))

  def state: FileState = FileState.of(this, Some(localHash))
}

enum FileState {
  case Clean, Modified, Conflict, Deleted, Empty

  def label: String = toString.toLowerCase
}

object FileState {
  def of(file: LockedFile, localHash: Option[String]): FileState =
    if (file.empty) Empty
    else if (file.incoming.nonEmpty) Conflict
    else
      localHash match {
        case None                => Deleted
        case Some(file.baseHash) => Clean
        case Some(_)             => Modified
      }
}
