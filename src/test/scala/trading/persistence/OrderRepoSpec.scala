package trading.persistence

import java.util.UUID

import cats.effect.IO
import cats.syntax.all.*

import munit.CatsEffectSuite
import trading.domain.accounts.{Account, AccountKind}
import trading.domain.ids.OrderId
import trading.domain.market.*
import trading.domain.money.*

class OrderRepoSpec extends CatsEffectSuite {

  import Fixtures.{given, *}

  override def beforeAll(): Unit = TestDatabase.start()

  private val two       = Quantity.assume(BigDecimal(2))
  private val one       = Quantity.assume(BigDecimal(1))
  private val half      = Quantity.assume(BigDecimal("0.5"))
  private val at100     = Price.assume(BigDecimal(100))
  private val at130     = Price.assume(BigDecimal(130))
  private val at110     = Price.assume(BigDecimal(110))
  private val filledOne = Amount.assume(BigDecimal(1))
  private val later     = start.plusSeconds(60)

  private def withOrders(check: (OrderRepo[IO], Account, Instrument) => IO[Unit]): IO[Unit] = {
    TestDatabase.pool(poolSize = 8).use { pool =>
      val listed = instrument()
      for {
        _       <- InstrumentRepo.fromSession(pool).insert(listed)
        account <- AccountRepo.fromSession(pool).findOrCreate(None, AccountKind.Trading, usd)
        _       <- check(OrderRepo.fromSession(pool), account, listed)
      } yield ()
    }
  }

  test("an order is read back as it was stored") {
    withOrders { (orders, account, listed) =>
      val placed = order(account, listed, two)
      orders.insert(placed) *> orders.find(placed.intent.id).assertEquals(Some(placed))
    }
  }

  test("recording the same trades again changes nothing") {
    withOrders { (orders, account, listed) =>
      val placed = order(account, listed, two)
      val id     = placed.intent.id
      for {
        _      <- orders.insert(placed)
        first  <- orders.recordTrades(id, List(trade(placed, "t1", at100, one)), later)
        second <-
          orders.recordTrades(id, List(trade(placed, "t1", at100, one)), later.plusSeconds(1))
      } yield {
        assertEquals(first.map(_.filledQty), Some(filledOne))
        assertEquals(first.map(_.status), Some(OrderStatus.PartiallyFilled))
        assertEquals(second, first)
      }
    }
  }

  test("the average price is weighted by quantity, and a full order is Filled") {
    withOrders { (orders, account, listed) =>
      val placed = order(account, listed, Quantity.assume(BigDecimal("1.5")))
      val id     = placed.intent.id
      for {
        _    <- orders.insert(placed)
        _    <- orders.recordTrades(id, List(trade(placed, "t1", at100, one)), later)
        done <- orders.recordTrades(id, List(trade(placed, "t2", at130, half)), later)
      } yield {
        assertEquals(done.map(_.status), Some(OrderStatus.Filled))
        assertEquals(done.flatMap(_.avgFillPrice), Some(at110))
      }
    }
  }

  test("the same trade recorded by many callers at once counts once") {
    withOrders { (orders, account, listed) =>
      val placed = order(account, listed, two)
      val id     = placed.intent.id
      for {
        _ <- orders.insert(placed)
        _ <-
          (1 to 10).toList
            .parTraverse(_ => orders.recordTrades(id, List(trade(placed, "t1", at100, one)), later))
        found <- orders.find(id)
      } yield assertEquals(found.map(_.filledQty), Some(filledOne))
    }
  }

  test("a fill after a cancel is counted but does not open the order again") {
    withOrders { (orders, account, listed) =>
      val placed = order(account, listed, two)
      val id     = placed.intent.id
      for {
        _     <- orders.insert(placed)
        _     <- orders.transition(id, OrderStatus.Cancelled, later)
        after <- orders.recordTrades(id, List(trade(placed, "t1", at100, one)), later)
      } yield {
        assertEquals(after.map(_.status), Some(OrderStatus.Cancelled))
        assertEquals(after.map(_.filledQty), Some(filledOne))
      }
    }
  }

  test("a terminal order can be neither submitted nor changed") {
    withOrders { (orders, account, listed) =>
      val placed = order(account, listed, two)
      val id     = placed.intent.id
      for {
        _         <- orders.insert(placed)
        cancelled <- orders.transition(id, OrderStatus.Cancelled, later)
        submitted <- orders.markSubmitted(id, "venue-1", later)
        rejected  <- orders.transition(id, OrderStatus.Rejected, later)
        found     <- orders.find(id)
      } yield {
        assertEquals(cancelled.map(_.status), Some(OrderStatus.Cancelled))
        assertEquals(submitted, None)
        assertEquals(rejected, None)
        assertEquals(found, cancelled)
      }
    }
  }

  test("an unknown order gives None") {
    withOrders { (orders, account, listed) =>
      val id = OrderId(UUID.randomUUID())
      for {
        _ <- orders.markSubmitted(id, "venue-1", later).assertEquals(None)
        _ <- orders.transition(id, OrderStatus.Cancelled, later).assertEquals(None)
        _ <- orders.recordTrades(id, Nil, later).assertEquals(None)
      } yield ()
    }
  }

  test("lists are ordered and limited, and open orders leave out terminal ones") {
    withOrders { (orders, account, listed) =>
      val placed = (0 to 3).toList.map(n =>
        order(account, listed, two, createdAt = start.plusSeconds(n.toLong))
      )
      val ids = placed.map(_.intent.id)
      for {
        _      <- placed.traverse_(orders.insert)
        _      <- ids.headOption.traverse_(orders.transition(_, OrderStatus.Cancelled, later))
        open   <- orders.listOpen(2)
        newest <- orders.listForAccount(account.id, 2)
      } yield {
        assertEquals(open.map(_.intent.id), ids.slice(1, 3))
        assertEquals(newest.map(_.intent.id), ids.reverse.take(2))
      }
    }
  }

}
