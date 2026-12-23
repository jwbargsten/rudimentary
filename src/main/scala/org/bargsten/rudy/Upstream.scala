package org.bargsten.rudy

import java.io.{ByteArrayInputStream, IOException}
import java.util.concurrent.Executors
import java.util.zip.GZIPInputStream

import scala.concurrent.duration.Duration
import scala.concurrent.{Await, ExecutionContext, Future}
import scala.util.control.NonFatal

import sttp.client4.*
import sttp.model.{StatusCode, Uri}

import error.{DomainError, NotFoundError, UpstreamError}

/** Files of a source at one moment. Paths are relative to the source's root. `isFile` marks a source that is itself one file. */
final case class Snapshot(commit: Option[String], files: List[RemoteFile], isFile: Boolean)

/** The files and directories to read from a source. An empty path means everything. */
final case class Selection(paths: List[os.SubPath]) {
  def includes(file: String): Boolean =
    paths.exists(p => p == os.sub || file == p.toString || file.startsWith(s"$p/"))
}

/** Access tokens, each sent only to its own host. */
final case class Tokens(github: Option[String], gitlab: Option[String])

object Upstream {
  private val ParallelDownloads = 8

  def fetchInParallel[K, V](keys: List[K])(fetch: K => V): Map[K, V] = {
    val pool = Executors.newFixedThreadPool(ParallelDownloads)
    try {
      given ExecutionContext = ExecutionContext.fromExecutor(pool)
      Await.result(Future.traverse(keys.distinct)(k => Future(k -> fetch(k))), Duration.Inf).toMap
    } finally pool.shutdown()
  }
}

final class Upstream(root: os.Path, backend: SyncBackend, tokens: Tokens) {
  def resolveVersion(repo: Repository, version: Version): String = {
    val ref = version.toRefName
    repo match {
      case _ if Version.isCommit(ref) => ref
      case Source.GitHub(owner, name) =>
        askForCommit(repo, ref, uri"https://api.github.com/repos/$owner/$name/commits/$ref", "sha", tokens.github, "GITHUB_TOKEN")
      case Source.GitLab(project) =>
        val url = uri"https://gitlab.com/api/v4/projects/$project/repository/commits/$ref"
        askForCommit(repo, ref, url, "id", tokens.gitlab, "GITLAB_TOKEN")
      case Source.Git(url) => Git.resolveRef(url, ref)
    }
  }

  private def askForCommit(repo: Repository, ref: String, url: Uri, field: String, token: Option[String], tokenName: String): String = {
    val body = get(url, token) match {
      case (StatusCode.Ok, body)                                                               => body
      case (StatusCode.NotFound | StatusCode.UnprocessableEntity | StatusCode.Unauthorized, _) =>
        throw NotFoundError(s"$repo: no ref '$ref', or no access to the repository ($tokenName is used if set)")
      case (StatusCode.Forbidden | StatusCode.TooManyRequests, _) =>
        throw UpstreamError(s"$repo: request refused, probably by the rate limit ($tokenName raises it)")
      case (status, _) => throw UpstreamError(s"$repo: the server answered $status")
    }
    readAnswer(url, "a commit")(ujson.read(body)(field).str)
  }

  /** A proxy or login page may answer with success too. */
  private def readAnswer[A](url: Uri, expected: String)(read: => A): A =
    try read
    catch {
      case e: DomainError => throw e
      case NonFatal(_)    => throw UpstreamError(s"$url: the server did not answer with $expected")
    }

  /** Only commits can be asked for by version: for other sources, callers compare the hash with what they expect. */
  def download(source: Source, resolved: Option[String], selection: Selection): Snapshot = source match {
    case repo: Repository   => downloadRepo(repo, resolved.getOrElse(resolveVersion(repo, Version.Default)), None, selection)
    case Source.Url(url)    => downloadUrl(url)
    case Source.Local(path) => readLocal(path, selection)
  }

  /** `version` is what was just resolved to `sha`, if anything. */
  def downloadRepo(repo: Repository, sha: String, version: Option[Version], selection: Selection): Snapshot = repo match {
    case Source.GitHub(owner, name) =>
      downloadTarball(uri"https://codeload.github.com/$owner/$name/tar.gz/$sha", sha, tokens.github, selection)
    case Source.GitLab(project) =>
      val url = uri"https://gitlab.com/api/v4/projects/$project/repository/archive.tar.gz?sha=$sha"
      downloadTarball(url, sha, tokens.gitlab, selection)
    case Source.Git(url) => Snapshot(Some(sha), Git.readFiles(url, sha, version.map(_.toRefName), selection), isFile = false)
  }

  /** Symlinks and `.git` are left out, as they are from repositories. */
  def readLocal(path: String, selection: Selection): Snapshot =
    try readLocalFiles(path, selection)
    catch { case e: IOException => throw UpstreamError(s"$path: ${e.getClass.getSimpleName}: ${e.getMessage}") }

  private def readLocalFiles(path: String, selection: Selection): Snapshot = {
    val source = os.Path(path, root)
    def readFile(file: os.Path, name: String): RemoteFile = RemoteFile(name, os.read.bytes(file), file.toIO.canExecute)

    if (!os.exists(source)) throw NotFoundError(s"$path does not exist")
    else if (os.isFile(source)) Snapshot(None, List(readFile(source, source.last)), isFile = true)
    else {
      val starts = selection.paths.map(source / _).filter(os.exists(_))
      val files = starts
        .flatMap(start => if (os.isDir(start)) os.walk(start, skip = _.last == ".git") else List(start))
        .filter(os.isFile(_, followLinks = false))
        .distinct
      Snapshot(None, files.map(f => readFile(f, f.subRelativeTo(source).toString)), isFile = false)
    }
  }

  /** GitHub and GitLab put everything below one directory named after the repository and the commit. */
  private def downloadTarball(url: Uri, sha: String, token: Option[String], selection: Selection): Snapshot = {
    val body = requireOk(url, token)
    val archived = readAnswer(url, "an archive")(Tar.extract(GZIPInputStream(ByteArrayInputStream(body)).readAllBytes()))
    val files = archived.map(f => f.copy(path = f.path.dropWhile(_ != '/').drop(1))).filter(f => selection.includes(f.path))
    Snapshot(Some(sha), files, isFile = false)
  }

  def downloadUrl(url: String): Snapshot = {
    val target = Uri.parse(url).fold(message => throw NotFoundError(s"$url: $message"), identity)
    val name = target.path.lastOption.filter(_.nonEmpty).getOrElse("index")
    val file = RemoteFile(name, requireOk(target, None), executable = false)
    Snapshot(None, List(file), isFile = true)
  }

  private def requireOk(url: Uri, token: Option[String]): Array[Byte] = get(url, token) match {
    case (StatusCode.Ok, body)    => body
    case (StatusCode.NotFound, _) => throw NotFoundError(s"$url: not found")
    case (status, _)              => throw UpstreamError(s"$url: the server answered $status")
  }

  private def get(url: Uri, token: Option[String]): (StatusCode, Array[Byte]) = {
    val request = basicRequest.header("User-Agent", "rudy").get(url).response(asByteArrayAlways)
    try {
      val response = token.fold(request)(request.auth.bearer(_)).send(backend)
      (response.code, response.body)
    } catch {
      case e: SttpClientException => throw UpstreamError(s"$url: ${Option(e.getCause).getOrElse(e).getMessage}")
    }
  }
}
