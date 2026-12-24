package trading.persistence

import cats.effect.IO

import munit.CatsEffectSuite

class DatabaseSpec extends CatsEffectSuite {

  import TestDatabase.given

  override def beforeAll(): Unit = TestDatabase.start()

  test("migrating twice applies nothing the second time") {
    TestDatabase.unmigrated.use { cfg =>
      for {
        first  <- Database.migrate[IO](cfg)
        second <- Database.migrate[IO](cfg)
      } yield {
        assert(first > 0)
        assertEquals(second, 0)
      }
    }
  }

  test("migrating refuses a database that has tables but no Flyway history") {
    TestDatabase.unmigrated.use { cfg =>
      TestDatabase.execute(cfg, "CREATE TABLE leftover (id int)") *>
        Database.migrate[IO](cfg).attempt.map(result => assert(result.isLeft))
    }
  }

  test("the pool answers a ping") {
    TestDatabase.pool().use(Database.ping[IO])
  }

}
