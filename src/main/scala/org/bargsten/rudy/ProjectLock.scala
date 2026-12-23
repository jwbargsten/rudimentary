package org.bargsten.rudy

import java.nio.channels.FileChannel
import java.nio.file.StandardOpenOption.{CREATE, WRITE}

/** Lets one rudy process at a time change a project. The system releases the lock when a process dies. */
object ProjectLock {
  def withLock[A](path: os.Path)(run: => A): A = {
    val channel = FileChannel.open(path.toNIO, CREATE, WRITE)
    try {
      if (channel.tryLock() == null) {
        System.err.println("rudy: waiting for another rudy in this project")
        channel.lock()
      }
      run
    } finally channel.close()
  }
}
