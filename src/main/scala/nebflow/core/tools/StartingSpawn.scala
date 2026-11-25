package nebflow.core.tools

import cats.effect.IO

private[tools] object StartingSpawn:
  def run[A](starting: IO[Unit], spawn: IO[A], running: IO[Unit], failed: String => IO[Unit],
      abort: A => IO[Unit] = (_: A) => IO.unit): IO[A] =
    starting *> spawn.attempt.flatMap {
      case Right(value) => running.as(value).onError { case _ => abort(value).attempt.void }
      case Left(error) => failed(Option(error.getMessage).getOrElse(error.getClass.getName)).attempt *> IO.raiseError(error)
    }
