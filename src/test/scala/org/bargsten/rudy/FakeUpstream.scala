package org.bargsten.rudy

import sttp.client4.testing.{BackendStub, ResponseStub}
import sttp.model.StatusCode

/** Serves GitHub refs, tarballs made by the system's tar, and plain URLs. */
final class FakeUpstream(root: os.Path) {
  var isExecutable: String => Boolean = _.endsWith(".sh")
  private var responses = Map.empty[String, Array[Byte]]

  val upstream: Upstream = Upstream(
    root,
    BackendStub.synchronous.whenAnyRequest.thenRespondF { request =>
      responses.get(request.uri.toString) match {
        case Some(body) => ResponseStub.exact(body)
        case None       => ResponseStub.exact(Array.emptyByteArray, StatusCode.NotFound)
      }
    },
    Tokens(None, None)
  )

  def serveUrl(url: String, content: String): Unit = responses += url -> content.getBytes

  def goOffline(): Unit = responses = Map.empty

  def push(repo: String, ref: String, sha: String, files: (String, String)*): Unit = {
    responses += s"https://api.github.com/repos/$repo/commits/${ref.replace("/", "%2F")}" -> s"""{"sha":"$sha"}""".getBytes
    responses += s"https://codeload.github.com/$repo/tar.gz/$sha" -> pack(files)
  }

  def pushGitLab(project: String, ref: String, sha: String, files: (String, String)*): Unit = {
    val api = s"https://gitlab.com/api/v4/projects/${project.replace("/", "%2F")}/repository"
    responses += s"$api/commits/${ref.replace("/", "%2F")}" -> s"""{"id":"$sha"}""".getBytes
    responses += s"$api/archive.tar.gz?sha=$sha" -> pack(files)
  }

  private def pack(files: Seq[(String, String)]): Array[Byte] = {
    val dir = os.temp.dir()
    files.foreach((path, content) => os.write(dir / "repo-sha" / os.SubPath(path), content, createFolders = true))
    files.filter(f => isExecutable(f._1)).foreach((path, _) => (dir / "repo-sha" / os.SubPath(path)).toIO.setExecutable(true))
    os.proc("tar", "-czf", "repo.tar.gz", "repo-sha").call(cwd = dir, env = Map("COPYFILE_DISABLE" -> "1"))
    os.read.bytes(dir / "repo.tar.gz")
  }
}
