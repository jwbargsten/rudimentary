package org.bargsten.rudy

import error.UpstreamError

/** Which version of a file is meant. Also the name of its directory in the cache. */
enum CacheKind {
  case Base, Incoming

  def findVersion(file: LockedFile): Option[LockedVersion] = this match {
    case Base     => Some(file.base)
    case Incoming => file.incoming
  }
}

/** Copies of the base and incoming versions, at readable paths. They may be missing, or left over from another state of the project, such
  * as another git branch. So a copy counts only when its hash is that of the lockfile, and whatever is in the way of a new one is deleted.
  */
final class Cache(root: os.Path, upstream: Upstream) {

  /** The copy of a version, if there is a valid one. */
  def find(kind: CacheKind, file: LockedFile): Option[os.Path] = {
    val path = toPath(kind, file)
    kind.findVersion(file).filter(v => os.isFile(path) && Sha256.toHash(os.read.bytes(path)) == v.hash).map(_ => path)
  }

  /** Valid copies for all files that have such a version. Downloads what is missing. */
  def load(kind: CacheKind, files: List[LockedFile]): Map[LockedFile, os.Path] = {
    val missing = for {
      file <- files if find(kind, file).isEmpty
      version <- kind.findVersion(file)
    } yield (file, version)
    val needed = missing.map(_._2).groupMap(v => (v.origin.source, v.origin.resolved))(_.upstream)
    val snapshots = Upstream.fetchInParallel(needed.keys.toList)(key => upstream.download(key._1, key._2, Selection(needed(key))))
    val found = missing.map { (file, version) =>
      val remote = snapshots((version.origin.source, version.origin.resolved)).files
        .find(r => ProjectPath.parse(r.path).contains(version.upstream))
        .map(version.snippet.extract)
        .filter(_.hash == version.hash)
        .getOrElse {
          val label = kind.toString.toLowerCase
          throw UpstreamError(s"${file.path}: ${version.origin.source} no longer serves the locked $label version: run 'rudy update'")
        }
      (file, remote)
    }
    found.foreach(write(kind, _, _))
    files.filter(kind.findVersion(_).nonEmpty).map(f => f -> toPath(kind, f)).toMap
  }

  /** A new base settles a conflict, so the incoming version goes. */
  def storeBase(file: LockedFile, remote: RemoteFile): Unit = {
    write(CacheKind.Base, file, remote)
    delete(CacheKind.Incoming, file)
  }

  def storeIncoming(file: LockedFile, remote: RemoteFile): Unit = write(CacheKind.Incoming, file, remote)

  /** Makes the incoming versions the base. */
  def promoteIncoming(files: List[LockedFile]): Unit =
    load(CacheKind.Incoming, files).foreach { (file, path) =>
      storeBase(file, RemoteFile(path.last, os.read.bytes(path), path.toIO.canExecute))
    }

  def clear(file: LockedFile): Unit = CacheKind.values.foreach(delete(_, file))

  private def delete(kind: CacheKind, file: LockedFile): Unit = {
    val path = toPath(kind, file)
    if (os.isFile(path)) os.remove(path)
  }

  /** As a new file, because an old one would keep its executable bit. */
  private def write(kind: CacheKind, file: LockedFile, remote: RemoteFile): Unit = {
    val path = toPath(kind, file)
    (1 until file.path.segments.size).map(n => path / os.RelPath(IndexedSeq.empty, n)).filter(os.isFile(_)).foreach(os.remove(_))
    if (os.exists(path)) os.remove.all(path)
    os.write(path, remote.content, createFolders = true)
    if (remote.executable) path.toIO.setExecutable(true, false)
  }

  /** Blocks are kept apart: several may belong to one file. */
  private def toPath(kind: CacheKind, file: LockedFile): os.Path = {
    val name = kind.toString.toLowerCase
    if (file.isBlock) root / "blocks" / file.name / name / file.path else root / name / file.path
  }
}
