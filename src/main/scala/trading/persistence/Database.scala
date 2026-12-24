package trading.persistence

import scala.concurrent.duration.*

import cats.effect.*
import cats.effect.std.Console
import cats.syntax.all.*
import fs2.io.net.Network

import org.flywaydb.core.Flyway
import org.typelevel.log4cats.Logger
import org.typelevel.otel4s.metrics.MeterProvider
import org.typelevel.otel4s.trace.TracerProvider
import skunk.codec.all.int4
import skunk.implicits.*
import skunk.Session

final case class DbConfig(
    host: String,
    port: Int,
    user: String,
    password: String,
    database: String,
    poolSize: Int = 16,
    connectTimeout: FiniteDuration = 5.seconds
)

object Database {

  /**
    * Run Flyway against the JDBC URL derived from skunk config. We keep Flyway in JDBC-land so we
    * don't have to reinvent migration ordering on top of skunk.
    *
    * There is no `baselineOnMigrate`: on a database that has tables but no Flyway history it would
    * record V001 as applied without running it. Failing is better.
    */
  def migrate[F[_]: Sync: Logger](cfg: DbConfig): F[Int] = {
    Sync[F]
      .blocking {
        val url = s"jdbc:postgresql://${cfg.host}:${cfg.port}/${cfg.database}"
        val fw  = Flyway
          .configure()
          .dataSource(url, cfg.user, cfg.password)
          .locations("classpath:db/migrations")
          .load()
        fw.migrate().migrationsExecuted
      }
      .flatTap(n => Logger[F].info(s"Flyway applied $n migration(s)"))
  }

  // A request that can't get a lock fails, instead of holding one of the pool's sessions, and a
  // transaction that was left open can't keep its locks.
  private val lockLimits = Map(
    "lock_timeout"                        -> "3s",
    "idle_in_transaction_session_timeout" -> "10s"
  )

  /**
    * A skunk session pool wired from [[DbConfig]].
    */
  def pool[F[_]: Async: Logger: Console: Network](
      cfg: DbConfig
  ): Resource[F, Resource[F, Session[F]]] = {
    // No telemetry exporter is wired up yet; skunk 2 asks for providers rather than a Tracer/Meter.
    given TracerProvider[F] = TracerProvider.noop[F]
    given MeterProvider[F]  = MeterProvider.noop[F]
    Session
      .Builder[F]
      .withHost(cfg.host)
      .withPort(cfg.port)
      .withUserAndPassword(cfg.user, cfg.password)
      .withDatabase(cfg.database)
      .withReadTimeout(cfg.connectTimeout)
      .withConnectionParameters(Session.DefaultConnectionParameters ++ lockLimits)
      .pooled(max = cfg.poolSize)
      .evalTap(_ =>
        Logger[F].info(s"Postgres pool ready (host=${cfg.host}:${cfg.port} db=${cfg.database} size=${cfg.poolSize})")
      )
  }

  /**
    * Liveness probe for the DB: a trivial round-trip that fails if the pool can't serve a session.
    */
  def ping[F[_]: Concurrent](pool: Resource[F, Session[F]]): F[Unit] =
    pool.use(_.unique(sql"SELECT 1".query(int4))).void

}
