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
  def installs(file: LockedFile): Boolean = file.path.startsWith(dst) && file.isBlock == snippet.isBlock

  /** Whether a version was read from `src`. A source that is itself a file has no paths. */
  def provides(path: os.SubPath, version: LockedVersion): Boolean =
    (src == os.sub && path == dst) || version.upstream == src / path.relativeTo(dst)

  def hasSamePaths(other: Mapping): Boolean = src == other.src && dst == other.dst

  /** Keys and values as TOML. */
  def toFields: List[(String, String)] =
    Option.when(src != os.sub)("src" -> TomlTable.quote(src.toString)).toList ++
      (("dst" -> TomlTable.quote(dst.toString)) :: snippet.toFields(dst))
}

object Mapping {
  val keys: Set[String] = Set("src", "dst") ++ Snippet.keys

  given Ordering[Mapping] = Ordering.by(m => (m.src.toString, m.dst.toString))

  def parse(table: TomlTable): Either[DecodeError, Mapping] = for {
    src <- table.findString("src").flatMap(v => TomlTable.traverse(v.toList)(ProjectPath.parse)).map(_.headOption.getOrElse(os.sub))
    dst <- table.requireString("dst").flatMap(ProjectPath.parseDestination)
    snippet <- Snippet.parse(table, dst)
  } yield Mapping(src, dst, snippet)
}

/** What the user asked for: a named collection of files from one source, one `[[dependency]]` in rudy.toml. */
final case class Dependency(name: String, source: Source, version: Version, files: List[Mapping], onConflict: Option[OnConflict] = None) {
  def findMapping(file: LockedFile): Option[Mapping] = files.find(_.installs(file))

  /** Whether the lockfile has what is asked for here, at whatever commit. Other dependencies in it are ignored. */
  def isLockedIn(lockfile: Lockfile): Boolean = {
    val locked = lockfile.files.filter(_.name == name)
    val empty = lockfile.empty.filter(_.name == name)
    def isRequested(origin: Origin): Boolean = origin.source == source && origin.version == version
    locked.forall { f =>
      isRequested(f.latest.origin) && findMapping(f).exists(m => m.snippet == f.latest.snippet && m.provides(f.path, f.latest))
    } &&
    empty.forall(e => isRequested(e.origin) && files.contains(e.mapping)) &&
    files.forall(m => locked.exists(m.installs) || empty.exists(_.mapping == m))
  }

  /** Whether files were installed from an entry before, at whatever version. Otherwise a path without files is a typo. */
  def wasInstalled(mapping: Mapping, lockfile: Lockfile): Boolean =
    wasEmpty(mapping, lockfile) || lockfile.files.exists { f =>
      mapping.installs(f) && (f.base :: f.incoming.toList).exists(v => v.origin.source == source && mapping.provides(f.path, v))
    }

  def wasEmpty(mapping: Mapping, lockfile: Lockfile): Boolean =
    lockfile.empty.exists(e => e.origin.source == source && e.mapping.hasSamePaths(mapping))
}

object Dependency {
  def verifyName(name: String): Either[DecodeError, Unit] =
    Either.cond(name.matches("[A-Za-z0-9_-]+"), (), DecodeError(s"invalid name '$name': use letters, digits, - and _"))

  def of(name: String, source: Source, version: Version, files: List[Mapping]): Either[DecodeError, Dependency] =
    verifyName(name).flatMap(_ => verifyFiles(name, source, version, files)).map(_ => Dependency(name, source, version, files.sorted))

  private def verifyFiles(name: String, source: Source, version: Version, files: List[Mapping]): Either[DecodeError, Unit] = source match {
    case _ if files.isEmpty                                           => Left(DecodeError(s"$name: no files"))
    case _: Source.Url if files.exists(_.src != os.sub)               => Left(DecodeError(s"$name: a URL is one file, use 'target'"))
    case _: (Source.Url | Source.Local) if version != Version.Default =>
      Left(DecodeError(s"$name: only repositories have branches, tags and refs"))
    case _ => Right(())
  }
}

object ProjectPath {
  private val reserved = Set(Project.CacheDir, Project.ManifestName, Project.LockfileName)
  // HFS+ ignores these characters in names, so git counts such names as .git too.
  private val Ignored = "[\u200b-\u200f\u202a-\u202e\u206a-\u206f\ufeff]"

  def parse(v: String): Either[DecodeError, os.SubPath] =
    if (v.isEmpty || v.exists(_.isControl)) Left(DecodeError(s"invalid path '$v'"))
    else
      Try(os.SubPath(v)).toOption
        .filter(_.segments.nonEmpty)
        .toRight(DecodeError(s"invalid path '$v': must be relative and must not leave its root"))

  /** Git runs programs named in any `.git` directory, so none may be written, however deep. Many disks ignore case. */
  def parseDestination(v: String): Either[DecodeError, os.SubPath] =
    parse(v).filterOrElse(
      dest => {
        val names = dest.segments.map(_.replaceAll(Ignored, "").toLowerCase)
        !reserved(names.head) && !names.contains(".git")
      },
      DecodeError(s"cannot install to '$v': reserved")
    )
}

/** Where a version came from. `resolved` is the commit. Sources without commits have none: the hash of each file is the version. */
final case class Origin(source: Source, version: Version, resolved: Option[String], fetchedAt: Instant)

/** All it takes to fetch the same content again. The hash is that of the text after `range` and `indent`. Blocks are never `executable`:
  * the bit belongs to the whole file.
  */
final case class LockedVersion(origin: Origin, upstream: os.SubPath, hash: String, snippet: Snippet, executable: Boolean = false) {

  /** The commit or content hash, for messages. */
  def label: String = origin.resolved.getOrElse(hash).stripPrefix("sha256:").take(8)
}

/** `base` is the version the file on disk builds on, `incoming` a newer one that conflicts with local changes. */
final case class LockedFile(name: String, path: os.SubPath, base: LockedVersion, incoming: Option[LockedVersion]) {
  def isBlock: Boolean = base.snippet.isBlock

  def latest: LockedVersion = incoming.getOrElse(base)

  /** What is installed: a whole file, or the block of a dependency in a file. */
  def target: (os.SubPath, Option[String]) = (path, Option.when(isBlock)(name))
}

/** An entry of rudy.toml with nothing left upstream at `origin`. */
final case class EmptyEntry(name: String, origin: Origin, mapping: Mapping)

enum FileState {
  case Clean, Modified, Conflict, Deleted

  def label: String = toString.toLowerCase
}

object FileState {
  def of(file: LockedFile, localHash: Option[String]): FileState =
    localHash match {
      case None                                 => Deleted
      case _ if file.incoming.nonEmpty          => Conflict
      case Some(hash) if hash == file.base.hash => Clean
      case Some(_)                              => Modified
    }
}
