package trading.persistence

import java.util.UUID

import cats.effect.IO
import cats.syntax.all.*

import munit.CatsEffectSuite
import skunk.SqlState
import trading.domain.addresses.Email
import trading.domain.ids.{InstrumentId, StrategyId}
import trading.domain.market.Symbol
import trading.domain.strategy.{ComponentName, StrategyName}

/**
  * Users, instruments and strategies.
  */
class CatalogueRepoSpec extends CatsEffectSuite {

  import Fixtures.*

  override def beforeAll(): Unit = TestDatabase.start()

  test("first requests at the same time all get the one stored user") {
    TestDatabase.pool(poolSize = 8).use { pool =>
      val users = UserRepo.fromSession(pool)
      for {
        returned <- (1 to 10).toList.parTraverse(_ => users.findOrCreate(user("alice")))
        found    <- users.findBySubject("alice")
      } yield {
        assertEquals(returned.distinct.size, 1)
        assertEquals(found, returned.headOption)
      }
    }
  }

  test("findOrCreate does not change a user that exists") {
    TestDatabase.pool().use { pool =>
      val users = UserRepo.fromSession(pool)
      for {
        stored <- users.findOrCreate(user("alice"))
        again  <- users.findOrCreate(user("alice", Email("other@example.com")))
        byId   <- users.find(stored.id)
      } yield {
        assertEquals(again, stored)
        assertEquals(byId, Some(stored))
      }
    }
  }

  test("an email that belongs to another user is refused") {
    TestDatabase.pool().use { pool =>
      val users = UserRepo.fromSession(pool)
      for {
        _      <- users.findOrCreate(user("alice"))
        result <- users.findOrCreate(user("mallory")).attempt
        found  <- users.findBySubject("mallory")
      } yield {
        result match {
          case Left(SqlState.UniqueViolation(e)) =>
            assertEquals(e.constraintName, Some("users_email_key"))
          case other => fail(s"expected a unique violation, got $other")
        }
        assertEquals(found, None)
      }
    }
  }

  test("a symbol can be inserted once") {
    TestDatabase.pool().use { pool =>
      val instruments = InstrumentRepo.fromSession(pool)
      val listed      = instrument()
      for {
        _ <- instruments.insert(listed).assertEquals(true)
        _ <- instruments.insert(instrument()).assertEquals(false)
        _ <- instruments.list(activeOnly = true).assertEquals(List(listed))
        _ <- instruments.findBySymbol(Symbol("BTC/USD")).assertEquals(Some(listed))
      } yield ()
    }
  }

  test("setActive says whether the instrument exists") {
    TestDatabase.pool().use { pool =>
      val instruments = InstrumentRepo.fromSession(pool)
      val listed      = instrument()
      for {
        _ <- instruments.insert(listed)
        _ <- instruments.setActive(listed.id, active = false).assertEquals(true)
        _ <- instruments
               .setActive(InstrumentId(UUID.randomUUID()), active = false)
               .assertEquals(false)
        _ <- instruments.list(activeOnly = true).assertEquals(Nil)
        _ <- instruments.list(activeOnly = false).assertEquals(List(listed.copy(isActive = false)))
      } yield ()
    }
  }

  test("strategies come with their components in order, the latest change first") {
    TestDatabase.pool().use { pool =>
      val strategies = StrategyRepo.fromSession(pool)
      val rsi        = component(ComponentName("rsi"))
      val ema        = component(ComponentName("ema"))
      val both       =
        strategy(StrategyName("both"), List(rsi.id, ema.id), isPublished = true)
      val empty = strategy(
        StrategyName("empty"),
        Nil,
        isPublished = true,
        updatedAt = start.plusSeconds(1)
      )
      val draft    = strategy(StrategyName("draft"), List(ema.id), isPublished = false)
      val reversed = both.copy(components = both.components.reverse)
      for {
        _ <- List(rsi, ema).traverse_(strategies.upsertComponent)
        _ <- strategies.listComponents.assertEquals(List(ema, rsi))
        _ <- List(both, empty, draft).traverse_(strategies.upsert)
        _ <- strategies.listPublished.assertEquals(List(empty, both))
        _ <- strategies.upsert(reversed)
        _ <- strategies.find(both.id).assertEquals(Some(reversed))
      } yield ()
    }
  }

  test("publish changes only the published flag and the time") {
    TestDatabase.pool().use { pool =>
      val strategies = StrategyRepo.fromSession(pool)
      val rsi        = component(ComponentName("rsi"))
      val draft      = strategy(StrategyName("draft"), List(rsi.id), isPublished = false)
      val later      = start.plusSeconds(60)
      for {
        _ <- strategies.upsertComponent(rsi)
        _ <- strategies.upsert(draft)
        _ <- strategies
               .publish(draft.id, later)
               .assertEquals(Some(draft.copy(isPublished = true, updatedAt = later)))
        _ <- strategies.publish(StrategyId(UUID.randomUUID()), later).assertEquals(None)
      } yield ()
    }
  }

}
