package org.bargsten.rudy

import java.io.ByteArrayInputStream
import java.util.zip.GZIPInputStream

import sttp.client4.*
import sttp.model.{StatusCode, Uri}

import error.{NotFoundError, UpstreamError}

/** One immutable version of a source. File paths are relative to the source's root. */
final case class Snapshot(resolved: String, url: String, files: List[RemoteFile])

/** Access tokens, each sent only to its own host. */
final case class Tokens(github: Option[String], gitlab: Option[String])

final class Upstream(backend: SyncBackend, tokens: Tokens) {
  def resolveRef(repo: Repository, ref: String): String = repo match {
    case Source.GitHub(owner, name) =>
      askForCommit(repo, ref, uri"https://api.github.com/repos/$owner/$name/commits/$ref", "sha", tokens.github, "GITHUB_TOKEN")
    case Source.GitLab(project) =>
      val url = uri"https://gitlab.com/api/v4/projects/$project/repository/commits/$ref"
      askForCommit(repo, ref, url, "id", tokens.gitlab, "GITLAB_TOKEN")
    case Source.Git(url) => Git.resolveRef(url, ref)
  }

  private def askForCommit(repo: Repository, ref: String, url: Uri, field: String, token: Option[String], tokenName: String): String = {
    val body = get(url, token) match {
      case (StatusCode.Ok, body) => body
      case (StatusCode.NotFound | StatusCode.UnprocessableEntity | StatusCode.Unauthorized, _) =>
        throw NotFoundError(s"$repo: no ref '$ref', or no access to the repository ($tokenName is used if set)")
      case (StatusCode.Forbidden | StatusCode.TooManyRequests, _) =>
        throw UpstreamError(s"$repo: request refused, probably by the rate limit ($tokenName raises it)")
      case (status, _) => throw UpstreamError(s"$repo: the server answered $status")
    }
    ujson.read(body)(field).str
  }

  /** For a URL there is no way to ask for a version: callers compare the hash with what they expect. */
  def download(source: Source, resolved: String, wanted: String => Boolean): Snapshot = source match {
    case repo: Repository => downloadRepo(repo, resolved, None, wanted)
    case Source.Url(url)  => downloadUrl(url)
  }

  /** `ref` is the branch or tag that was just resolved to `sha`, if any. */
  def downloadRepo(repo: Repository, sha: String, ref: Option[String], wanted: String => Boolean): Snapshot = repo match {
    case Source.GitHub(owner, name) => downloadTarball(uri"https://codeload.github.com/$owner/$name/tar.gz/$sha", sha, tokens.github, wanted)
    case Source.GitLab(project) =>
      val url = uri"https://gitlab.com/api/v4/projects/$project/repository/archive.tar.gz?sha=$sha"
      downloadTarball(url, sha, tokens.gitlab, wanted)
    case Source.Git(url) => Snapshot(sha, url, Git.readFiles(url, sha, ref, wanted))
  }

  /** GitHub and GitLab put everything below one directory named after the repository and the commit. */
  private def downloadTarball(url: Uri, sha: String, token: Option[String], wanted: String => Boolean): Snapshot = {
    val archive = GZIPInputStream(ByteArrayInputStream(requireOk(url, token))).readAllBytes()
    val files   = Tar.extract(archive).map(f => f.copy(path = f.path.dropWhile(_ != '/').drop(1))).filter(f => wanted(f.path))
    Snapshot(sha, url.toString, files)
  }

  def downloadUrl(url: String): Snapshot = {
    val target = Uri.parse(url).fold(message => throw NotFoundError(s"$url: $message"), identity)
    val name   = target.path.lastOption.filter(_.nonEmpty).getOrElse("index")
    val file   = RemoteFile(name, requireOk(target, None), executable = false)
    Snapshot(file.hash, url, List(file))
  }

  private def requireOk(url: Uri, token: Option[String]): Array[Byte] = get(url, token) match {
    case (StatusCode.Ok, body)       => body
    case (StatusCode.NotFound, _)    => throw NotFoundError(s"$url: not found")
    case (status, _)                 => throw UpstreamError(s"$url: the server answered $status")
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
