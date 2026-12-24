package trading.persistence

import java.sql.{Connection, DriverManager}
import java.util.UUID

import scala.util.Using

import cats.effect.*
import cats.effect.std.Console
import fs2.io.net.Network

import org.testcontainers.postgresql.PostgreSQLContainer
import org.testcontainers.utility.DockerImageName
import org.typelevel.log4cats.noop.NoOpLogger
import org.typelevel.log4cats.Logger
import skunk.Session

/**
  * One PostgreSQL container per test JVM, and an empty, migrated database for each test. The real
  * migrations run once, in a template database that every test's database is copied from, so tests
  * can run in parallel and never see each other's rows.
  */
object TestDatabase {

  given Logger[IO] = NoOpLogger[IO]

  private val Image = {
    DockerImageName
      .parse(
        "postgres:19.0-alpine@sha256:6b82e2d3451fb17269ec8993e3aaad8e02f8d729c8c207a0a3cb83a3e938b6b8"
      )
      .asCompatibleSubstituteFor("postgres")
  }

  private val Template = "trading_template"

  // Never stopped here: Testcontainers removes it when this JVM ends.
  private lazy val container: PostgreSQLContainer = {
    val started = PostgreSQLContainer(Image)
      .withUsername("trading")
      // Docker opens the port to the local network, so the password is a random one.
      .withPassword(UUID.randomUUID().toString)
      // Every test opens its own pool.
      .withCommand("postgres", "-c", "max_connections=300")
    started.start()
    started
  }

  private lazy val template: Unit = {
    import cats.effect.unsafe.implicits.global
    admin(s"CREATE DATABASE $Template")
    val _ = Database.migrate[IO](config(Template, poolSize = 1)).unsafeRunSync()
    // A database with an open connection can't be copied.
    admin(s"ALTER DATABASE $Template WITH ALLOW_CONNECTIONS false")
  }

  /**
    * Starts the container and runs the migrations; call it from `beforeAll`, so that this does not
    * count towards the first test's timeout.
    */
  def start(): Unit = template

  /**
    * A database of its own for one test, with a small pool that closes with it.
    */
  def pool(poolSize: Int = 4): Resource[IO, Resource[IO, Session[IO]]] = {
    given Network[IO] = Network.forAsync
    given Console[IO] = Console.make[IO]
    database.flatMap(name => Database.pool[IO](config(name, poolSize)))
  }

  /**
    * The settings of an empty database in which no migration has run.
    */
  val unmigrated: Resource[IO, DbConfig] =
    created(name => s"CREATE DATABASE $name").map(config(_, poolSize = 1))

  /**
    * Runs one statement over plain JDBC, for a setup that the repositories do not offer.
    */
  def execute(cfg: DbConfig, statement: String): IO[Unit] =
    IO.blocking(run(cfg.database, statement))

  private val database: Resource[IO, String] =
    created(name => s"CREATE DATABASE $name TEMPLATE $Template")

  private def created(statement: String => String): Resource[IO, String] = {
    Resource.make(
      IO.blocking {
        start()
        val name = s"test_${UUID.randomUUID().toString.replace("-", "")}"
        admin(statement(name))
        name
      }
    )(name => IO.blocking(admin(s"DROP DATABASE $name WITH (FORCE)")))
  }

  private def config(database: String, poolSize: Int): DbConfig = {
    DbConfig(
      host = container.getHost,
      port = container.getMappedPort(PostgreSQLContainer.POSTGRESQL_PORT),
      user = container.getUsername,
      password = container.getPassword,
      database = database,
      poolSize = poolSize
    )
  }

  private def admin(statement: String): Unit = run("postgres", statement)

  private def run(database: String, statement: String): Unit = {
    val cfg = config(database, poolSize = 1)
    val url = s"jdbc:postgresql://${cfg.host}:${cfg.port}/${cfg.database}"
    Using.resource(DriverManager.getConnection(url, cfg.user, cfg.password)) { (c: Connection) =>
      Using.resource(c.createStatement()) { s =>
        val _ = s.execute(statement)
      }
    }
  }

}
