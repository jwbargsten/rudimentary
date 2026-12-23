package org.bargsten.rudy

import scala.scalanative.unsafe.*
import scala.scalanative.unsigned.*

import error.{NotFoundError, UpstreamError}

@link("git2")
@extern
private object Libgit2 {
  type Handle = Ptr[Byte]

  def git_libgit2_init(): CInt                                                        = extern
  def git_error_last(): Ptr[CStruct2[CString, CInt]]                                  = extern
  def git_repository_init(out: Ptr[Handle], path: CString, bare: CUnsignedInt): CInt  = extern
  def git_repository_free(repo: Handle): Unit                                         = extern
  def git_revparse_single(out: Ptr[Handle], repo: Handle, spec: CString): CInt        = extern
  def git_tree_lookup(out: Ptr[Handle], repo: Handle, id: Handle): CInt               = extern
  def git_tree_free(tree: Handle): Unit                                               = extern
  def git_tree_entrycount(tree: Handle): CSize                                        = extern
  def git_tree_entry_byindex(tree: Handle, index: CSize): Handle                      = extern
  def git_tree_entry_name(entry: Handle): CString                                     = extern
  def git_tree_entry_filemode(entry: Handle): CInt                                    = extern
  def git_tree_entry_id(entry: Handle): Handle                                        = extern
  def git_blob_lookup(out: Ptr[Handle], repo: Handle, id: Handle): CInt               = extern
  def git_blob_free(blob: Handle): Unit                                               = extern
  def git_blob_rawsize(blob: Handle): CLongLong                                       = extern
  def git_blob_rawcontent(blob: Handle): Ptr[Byte]                                    = extern

  @blocking def rudy_git_resolve(url: CString, ref: CString, out: CString): CInt                       = extern
  @blocking def rudy_git_fetch(repo: Handle, url: CString, refspec: CString, depth: CInt): CInt = extern
}

/** Reads files out of any git repository through libgit2, without a checkout. */
object Git {
  import Libgit2.*

  private val NoRef          = 1
  private val ModeTree       = 0x4000 // 040000
  private val ModeFile       = 0x81a4 // 100644
  private val ModeExecutable = 0x81ed // 100755

  private lazy val initialized: Unit = {
    if (git_libgit2_init() < 0) throw UpstreamError("libgit2 failed to start")
  }

  def resolveRef(url: String, ref: String): String =
    if (ref.matches("[0-9a-f]{40}")) ref
    else
      Zone {
        initialized
        val out = alloc[CChar](41)
        rudy_git_resolve(toCString(url), toCString(ref), out) match {
          case NoRef => throw NotFoundError(s"$url: no branch or tag '$ref' (a commit needs its full hash)")
          case code  => verifySuccess(url, code)
        }
        fromCString(out)
      }

  /** The regular files of a commit for which `wanted` holds. Symlinks and submodules are left out. */
  def readFiles(url: String, sha: String, ref: Option[String], wanted: String => Boolean): List[RemoteFile] = {
    val dir = os.temp.dir(prefix = "rudy-git", deleteOnExit = false)
    try
      Zone {
        initialized
        val repo = open(url)(git_repository_init(_, toCString(dir.toString), 1.toUInt))
        try {
          fetchCommit(repo, url, sha, ref)
          val tree = open(url)(git_revparse_single(_, repo, toCString(s"$sha^{tree}")))
          try readTree(repo, tree, "", url, wanted)
          finally git_tree_free(tree)
        } finally git_repository_free(repo)
      }
    finally os.remove.all(dir)
  }

  /** Fetches only the tip of the branch or tag, or else the single commit. Not every server hands out a commit by its hash, then the
    * whole history is needed.
    */
  private def fetchCommit(repo: Handle, url: String, sha: String, ref: Option[String])(using Zone): Unit = {
    def fetch(refspec: String, depth: Int): Int = rudy_git_fetch(repo, toCString(url), toCString(refspec), depth)
    val names = ref.toList.flatMap {
      case name if name == "HEAD" || name.startsWith("refs/") => List(name)
      case name                                               => List(s"refs/heads/$name", s"refs/tags/$name")
    }
    // The ref may have moved since it was resolved, so what counts is whether the commit arrived.
    val found = (names :+ sha).exists(name => fetch(s"+$name:refs/rudy/wanted", 1) == 0 && hasCommit(repo, sha))
    if (!found) {
      List("refs/heads/*", "refs/tags/*").foreach(refs => verifySuccess(url, fetch(s"+$refs:$refs", 0)))
      if (!hasCommit(repo, sha)) throw NotFoundError(s"$url: no commit $sha")
    }
  }

  private def hasCommit(repo: Handle, sha: String)(using Zone): Boolean = {
    val out   = alloc[Handle]()
    val found = git_revparse_single(out, repo, toCString(s"$sha^{tree}")) == 0
    if (found) git_tree_free(!out)
    found
  }

  private def readTree(repo: Handle, tree: Handle, prefix: String, url: String, wanted: String => Boolean): List[RemoteFile] =
    (0 until git_tree_entrycount(tree).toInt).toList.flatMap { i =>
      val entry = git_tree_entry_byindex(tree, i.toCSize)
      val path  = prefix + fromCString(git_tree_entry_name(entry))
      git_tree_entry_filemode(entry) match {
        case ModeTree =>
          Zone {
            val child = open(url)(git_tree_lookup(_, repo, git_tree_entry_id(entry)))
            try readTree(repo, child, s"$path/", url, wanted)
            finally git_tree_free(child)
          }
        case mode @ (ModeFile | ModeExecutable) if wanted(path) =>
          List(RemoteFile(path, readBlob(repo, entry, url), mode == ModeExecutable))
        case _ => Nil
      }
    }

  private def readBlob(repo: Handle, entry: Handle, url: String): Array[Byte] = Zone {
    val blob = open(url)(git_blob_lookup(_, repo, git_tree_entry_id(entry)))
    try {
      val content = new Array[Byte](git_blob_rawsize(blob).toInt)
      if (content.nonEmpty) scala.scalanative.libc.string.memcpy(content.at(0), git_blob_rawcontent(blob), content.length.toCSize)
      content
    } finally git_blob_free(blob)
  }

  private def open(url: String)(create: Ptr[Handle] => CInt)(using Zone): Handle = {
    val out = alloc[Handle]()
    verifySuccess(url, create(out))
    !out
  }

  private def verifySuccess(url: String, code: Int): Unit =
    if (code != 0) {
      val last    = git_error_last()
      val message = if (last == null || last._1 == null) s"libgit2 error $code" else fromCString(last._1)
      throw UpstreamError(s"$url: $message")
    }
}
