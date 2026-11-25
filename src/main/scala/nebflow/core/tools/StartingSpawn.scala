package nebflow.core.tools

import cats.effect.IO

private[tools] object StartingSpawn:
  def run[A](starting: IO[Unit], spawn: IO[A], running: IO[Unit], failed: String => IO[Unit]): IO[A] =
    IO.raiseError(new IllegalStateException("starting spawn not implemented"))
