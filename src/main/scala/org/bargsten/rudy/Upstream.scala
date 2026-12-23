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
  def resolveRef(repo: Repository, ref: String): String = {
    val (url, field) = repo match {
      case Source.GitHub(owner, name) => (uri"https://api.github.com/repos/$owner/$name/commits/$ref", "sha")
      case Source.GitLab(project)     => (uri"https://gitlab.com/api/v4/projects/$project/repository/commits/$ref", "id")
    }
    val (token, tokenName) = findToken(repo)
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
  def download(source: Source, resolved: String): Snapshot = source match {
    case repo: Repository => downloadRepo(repo, resolved)
    case Source.Url(url)  => downloadUrl(url)
  }

  def downloadRepo(repo: Repository, sha: String): Snapshot = {
    val url = repo match {
      case Source.GitHub(owner, name) => uri"https://codeload.github.com/$owner/$name/tar.gz/$sha"
      case Source.GitLab(project)     => uri"https://gitlab.com/api/v4/projects/$project/repository/archive.tar.gz?sha=$sha"
    }
    val archive = GZIPInputStream(ByteArrayInputStream(requireOk(url, findToken(repo)._1))).readAllBytes()
    // Both hosts put everything below one directory named after the repository and the commit.
    val files = Tar.extract(archive).map(f => f.copy(path = f.path.dropWhile(_ != '/').drop(1)))
    Snapshot(sha, url.toString, files)
  }

  private def findToken(repo: Repository): (Option[String], String) = repo match {
    case _: Source.GitHub => (tokens.github, "GITHUB_TOKEN")
    case _: Source.GitLab => (tokens.gitlab, "GITLAB_TOKEN")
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
