package trading.strategies

import cats.effect.*
import cats.syntax.all.*

import trading.domain.ids.StrategyId
import trading.domain.strategy.*
import trading.domain.AppError
import trading.persistence.StrategyRepo

trait StrategyService[F[_]] {

  def listPublished: F[List[Strategy]]
  def get(id: StrategyId): F[Strategy]
  def publish(id: StrategyId): F[Strategy]
  def upsert(s: Strategy): F[Unit]
  def listComponents: F[List[StrategyComponent]]
  def upsertComponent(c: StrategyComponent): F[Unit]

}

object StrategyService {

  def make[F[_]: Sync](repo: StrategyRepo[F]): StrategyService[F] = {
    new StrategyService[F] {
      def listPublished: F[List[Strategy]] =
        repo.listPublished
      def get(id: StrategyId): F[Strategy] =
        repo.find(id).flatMap(_.liftTo[F](notFound(id)))
      def publish(id: StrategyId): F[Strategy] = {
        for {
          now    <- Clock[F].realTimeInstant
          stored <- repo.publish(id, now)
          out    <- stored.liftTo[F](notFound(id))
        } yield out
      }
      def upsert(s: Strategy): F[Unit] =
        repo.upsert(s)
      def listComponents: F[List[StrategyComponent]] =
        repo.listComponents
      def upsertComponent(c: StrategyComponent): F[Unit] =
        repo.upsertComponent(c)

      private def notFound(id: StrategyId): AppError =
        AppError.NotFound("strategy", id.value.toString)
    }
  }

}
