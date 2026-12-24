package trading.persistence

import java.util.UUID

import cats.effect.IO
import cats.syntax.all.*

import munit.CatsEffectSuite
import trading.accounts.AccountService
import trading.domain.accounts.*
import trading.domain.ids.UserId
import trading.domain.money.*
import trading.domain.AppError

class AccountRepoSpec extends CatsEffectSuite {

  import Fixtures.{given, *}

  override def beforeAll(): Unit = TestDatabase.start()

  private val hundred = Amount.assume(BigDecimal(100))
  private val thirty  = Amount.assume(BigDecimal(30))

  /**
    * The service, its repository and a stored user, on a database of their own.
    */
  private def withAccounts(
      check: (AccountService[IO], AccountRepo[IO], UserId) => IO[Unit]
  ): IO[Unit] = {
    TestDatabase.pool(poolSize = 8).use { pool =>
      val repo = AccountRepo.fromSession(pool)
      UserRepo
        .fromSession(pool)
        .findOrCreate(user("alice"))
        .flatMap(u => check(AccountService.make(repo), repo, u.id))
    }
  }

  private def balanceOf(
      repo: AccountRepo[IO],
      owner: Option[UserId],
      kind: AccountKind
  ): IO[BigDecimal] =
    repo.findOrCreate(owner, kind, usd).flatMap(a => repo.balance(a.id, usd)).map(_.available)

  test("findOrCreate returns the same account to many callers at once") {
    withAccounts { (_, repo, userId) =>
      for {
        own      <- repo.findOrCreate(Some(userId), AccountKind.Cash, usd).parReplicateA(20)
        platform <- repo.findOrCreate(None, AccountKind.ExchangeOmnibus, usd).parReplicateA(20)
        found    <- own.headOption.flatTraverse(a => repo.find(a.id))
      } yield {
        assertEquals(own.distinct.size, 1)
        assertEquals(platform.distinct.size, 1)
        assertEquals(found, own.headOption)
      }
    }
  }

  test("a deposit credits the customer and debits the omnibus account") {
    withAccounts { (accounts, repo, userId) =>
      for {
        _    <- accounts.deposit(userId, usd, hundred, "deposit:1")
        cash <- balanceOf(repo, Some(userId), AccountKind.Cash)
        omni <- balanceOf(repo, None, AccountKind.ExchangeOmnibus)
      } yield {
        assertEquals(cash, BigDecimal(100))
        assertEquals(omni, BigDecimal(-100))
      }
    }
  }

  test("withdrawals at the same time never take out more than the balance") {
    withAccounts { (accounts, repo, userId) =>
      for {
        _       <- accounts.deposit(userId, usd, hundred, "deposit:1")
        results <- (1 to 10).toList.parTraverse(n =>
                     accounts.withdraw(userId, usd, thirty, s"withdraw:$n").attempt
                   )
        cash <- balanceOf(repo, Some(userId), AccountKind.Cash)
      } yield {
        assertEquals(results.count(_.isRight), 3)
        assertEquals(
          results.collect { case Left(e: AppError.InsufficientFunds) => e }.size,
          7
        )
        assertEquals(cash, BigDecimal(10))
      }
    }
  }

  test("a withdrawal of more than the balance is refused and writes nothing") {
    withAccounts { (accounts, repo, userId) =>
      for {
        _      <- accounts.deposit(userId, usd, thirty, "deposit:1")
        result <- accounts.withdraw(userId, usd, hundred, "withdraw:1").attempt
        cash   <- balanceOf(repo, Some(userId), AccountKind.Cash)
        omni   <- balanceOf(repo, None, AccountKind.ExchangeOmnibus)
      } yield {
        result match {
          case Left(AppError.InsufficientFunds(requested, available)) =>
            assertEquals(requested, BigDecimal(100))
            assertEquals(available, BigDecimal(30))
          case other => fail(s"expected InsufficientFunds, got $other")
        }
        assertEquals(cash, BigDecimal(30))
        assertEquals(omni, BigDecimal(-30))
      }
    }
  }

  test("reserve and release move money, and release can't exceed what was reserved") {
    withAccounts { (accounts, repo, userId) =>
      for {
        _       <- accounts.deposit(userId, usd, hundred, "deposit:1")
        _       <- accounts.reserve(userId, usd, thirty, "order:1")
        tooMuch <- accounts.release(userId, usd, hundred, "order:1").attempt
        held    <- balanceOf(repo, Some(userId), AccountKind.Trading)
        _       <- accounts.release(userId, usd, thirty, "order:1")
        cash    <- balanceOf(repo, Some(userId), AccountKind.Cash)
      } yield {
        assert(tooMuch.isLeft)
        assertEquals(held, BigDecimal(30))
        assertEquals(cash, BigDecimal(100))
      }
    }
  }

  test("find returns None for an unknown account") {
    withAccounts { (_, repo, _) =>
      repo.find(trading.domain.ids.AccountId(UUID.randomUUID())).assertEquals(None)
    }
  }

}
