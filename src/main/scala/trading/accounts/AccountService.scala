package trading.accounts

import cats.effect.*
import cats.effect.std.UUIDGen
import cats.syntax.all.*

import trading.domain.accounts.*
import trading.domain.ids.*
import trading.domain.money.*
import trading.persistence.AccountRepo

trait AccountService[F[_]] {

  def deposit(userId: UserId, ccy: CurrencyCode, amt: Amount, reference: String): F[Unit]
  def withdraw(userId: UserId, ccy: CurrencyCode, amt: Amount, reference: String): F[Unit]
  def reserve(userId: UserId, ccy: CurrencyCode, amt: Amount, reference: String): F[Unit]
  def release(userId: UserId, ccy: CurrencyCode, amt: Amount, reference: String): F[Unit]
  def balance(userId: UserId, ccy: CurrencyCode): F[Balance]

}

object AccountService {

  def make[F[_]: Sync: UUIDGen](repo: AccountRepo[F]): AccountService[F] = {
    new AccountService[F] {
      def deposit(userId: UserId, ccy: CurrencyCode, amt: Amount, reference: String): F[Unit] = {
        for {
          cash    <- repo.findOrCreate(Some(userId), AccountKind.Cash, ccy)
          omni    <- repo.findOrCreate(None, AccountKind.ExchangeOmnibus, ccy)
          entries <- pair(cash.id, omni.id, amt, ccy, reference, customerCredits = true)
          _       <- repo.post(entries)
        } yield ()
      }

      def withdraw(userId: UserId, ccy: CurrencyCode, amt: Amount, reference: String): F[Unit] = {
        for {
          cash <- repo.findOrCreate(Some(userId), AccountKind.Cash, ccy)
          omni <- repo.findOrCreate(None, AccountKind.ExchangeOmnibus, ccy)
          _    <- move(cash, omni, amt, reference)
        } yield ()
      }

      def reserve(userId: UserId, ccy: CurrencyCode, amt: Amount, reference: String): F[Unit] = {
        for {
          cash    <- repo.findOrCreate(Some(userId), AccountKind.Cash, ccy)
          trading <- repo.findOrCreate(Some(userId), AccountKind.Trading, ccy)
          _       <- move(cash, trading, amt, reference)
        } yield ()
      }

      def release(userId: UserId, ccy: CurrencyCode, amt: Amount, reference: String): F[Unit] = {
        for {
          trading <- repo.findOrCreate(Some(userId), AccountKind.Trading, ccy)
          cash    <- repo.findOrCreate(Some(userId), AccountKind.Cash, ccy)
          _       <- move(trading, cash, amt, reference)
        } yield ()
      }

      def balance(userId: UserId, ccy: CurrencyCode): F[Balance] = {
        for {
          cash <- repo.findOrCreate(Some(userId), AccountKind.Cash, ccy)
          bal  <- repo.balance(cash.id, ccy)
        } yield bal
      }

      /**
        * Moves money out of `from`, or fails with InsufficientFunds and writes nothing.
        */
      private def move(from: Account, to: Account, amt: Amount, reference: String): F[Unit] = {
        for {
          entries <- pair(from.id, to.id, amt, from.currency, reference, customerCredits = false)
          result  <- repo.postIfCovered(from, amt, entries)
          _       <- result.liftTo[F]
        } yield ()
      }

      /**
        * Build a debit/credit pair. `customerCredits=true` means money moves INTO the customer
        * (deposit); `false` means money moves OUT (withdraw, reserve).
        */
      private def pair(
          customer: AccountId,
          counter: AccountId,
          amt: Amount,
          ccy: CurrencyCode,
          reference: String,
          customerCredits: Boolean
      ): F[List[LedgerEntry]] = {
        for {
          now                  <- Clock[F].realTimeInstant
          id1                  <- UUIDGen[F].randomUUID
          id2                  <- UUIDGen[F].randomUUID
          (custDir, counterDir) = {
            if customerCredits then (EntryDirection.Credit, EntryDirection.Debit)
            else (EntryDirection.Debit, EntryDirection.Credit)
          }
        } yield List(
          LedgerEntry(LedgerEntryId(id1), customer, custDir, amt, ccy, reference, now),
          LedgerEntry(LedgerEntryId(id2), counter, counterDir, amt, ccy, reference, now)
        )
      }
    }
  }

}
