package nebflow.core.tools

import cats.effect.IO

private[tools] object StartingSpawn:
  def run[A](starting: IO[Unit], spawn: IO[A], running: IO[Unit], failed: String => IO[Unit],
      degraded: String => IO[Unit] = (_: String) => IO.unit): IO[A] =
    starting *> spawn.attempt.flatMap {
      case Right(value) =>
        running.handleErrorWith(_ => running).handleErrorWith { error =>
          degraded(Option(error.getMessage).getOrElse(error.getClass.getName)).attempt.void
        }.as(value)
      case Left(error) => failed(Option(error.getMessage).getOrElse(error.getClass.getName)).attempt *> IO.raiseError(error)
    }
