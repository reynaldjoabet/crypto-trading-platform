package trading.persistence

import cats.effect.*
import cats.syntax.all.*

import trading.domain.accounts.*
import trading.domain.ids.*
import trading.domain.money.*
import trading.domain.AppError
import skunk.*
import skunk.codec.all.*
import skunk.implicits.*

trait AccountRepo[F[_]] {

  def find(id: AccountId): F[Option[Account]]
  def findOrCreate(userId: Option[UserId], kind: AccountKind, ccy: CurrencyCode): F[Account]

  /**
    * Writes the entries in one statement: all or none.
    */
  def post(entries: List[LedgerEntry]): F[Unit]

  /**
    * Writes the entries only if `source` holds at least `amount`. The check and the write happen
    * under a lock on the source account, so concurrent calls can't spend the same money twice.
    */
  def postIfCovered(
      source: Account,
      amount: Amount,
      entries: List[LedgerEntry]
  ): F[Either[AppError.InsufficientFunds, Unit]]

  def balance(id: AccountId, ccy: CurrencyCode): F[Balance]

}

object AccountRepo {

  import Codecs.*

  private val selectById: Query[AccountId, Account] =
    sql"""SELECT id, user_id, kind, currency, created_at
          FROM accounts WHERE id = $accountIdC""".query(accountCodec)

  // Get or create in one statement. The unique constraint is NULLS NOT DISTINCT, so this also finds
  // platform accounts (user_id IS NULL), and two requests at once end up with the same account.
  private val findOrInsertAccount: Query[Account, Account] = {
    sql"""INSERT INTO accounts (id, user_id, kind, currency, created_at)
          VALUES ($accountCodec)
          ON CONFLICT (user_id, kind, currency) DO SELECT
          RETURNING id, user_id, kind, currency, created_at""".query(accountCodec)
  }

  // NO KEY UPDATE: FOR UPDATE would also block ledger inserts that refer to this account.
  private val lockAccount: Query[AccountId, AccountId] =
    sql"SELECT id FROM accounts WHERE id = $accountIdC FOR NO KEY UPDATE".query(accountIdC)

  private def insertLedgerEntries(entries: List[LedgerEntry]): Command[entries.type] = {
    sql"""INSERT INTO ledger_entries
            (id, account_id, direction, amount, currency, reference, posted_at)
          VALUES ${entryCodec.values.list(entries)}""".command
  }

  // Available balance = sum(credits) - sum(debits) for the (account, currency) pair.
  private val selectBalance: Query[(AccountId, CurrencyCode), BigDecimal] = {
    sql"""SELECT COALESCE(SUM(
              CASE direction WHEN 'Credit' THEN amount ELSE -amount END
            ), 0)::numeric
          FROM ledger_entries
          WHERE account_id = $accountIdC AND currency = $currencyC""".query(numeric)
  }

  def fromSession[F[_]: Concurrent: Clock](pool: Resource[F, Session[F]])(using
      cats.effect.std.UUIDGen[F]
  ): AccountRepo[F] = {
    new AccountRepo[F] {
      def find(id: AccountId): F[Option[Account]] =
        pool.use(_.prepare(selectById).flatMap(_.option(id)))

      def findOrCreate(userId: Option[UserId], kind: AccountKind, ccy: CurrencyCode): F[Account] = {
        for {
          now    <- Clock[F].realTimeInstant
          id     <- cats.effect.std.UUIDGen[F].randomUUID
          account = Account(AccountId(id), userId, kind, ccy, now)
          stored <- pool.use(_.prepare(findOrInsertAccount).flatMap(_.unique(account)))
        } yield stored
      }

      def post(entries: List[LedgerEntry]): F[Unit] =
        pool.use(insertEntries(_, entries))

      def postIfCovered(
          source: Account,
          amount: Amount,
          entries: List[LedgerEntry]
      ): F[Either[AppError.InsufficientFunds, Unit]] = {
        pool.use { s =>
          s.transaction.use { _ =>
            for {
              _ <- s.prepare(lockAccount).flatMap(_.unique(source.id))
              // A statement of its own, after the lock: it sees what the previous holder committed.
              available <- s.prepare(selectBalance).flatMap(_.unique((source.id, source.currency)))
              result    <- {
                if (available >= amount.value) insertEntries(s, entries).map(_.asRight)
                else AppError.InsufficientFunds(amount.value, available).asLeft.pure[F]
              }
            } yield result
          }
        }
      }

      private def insertEntries(s: Session[F], entries: List[LedgerEntry]): F[Unit] =
        if (entries.isEmpty) Concurrent[F].unit
        else s.prepare(insertLedgerEntries(entries)).flatMap(_.execute(entries)).void

      def balance(id: AccountId, ccy: CurrencyCode): F[Balance] = {
        pool.use(_.prepare(selectBalance).flatMap(_.unique((id, ccy)))).map { net =>
          Balance(id, ccy, available = net, pending = BigDecimal(0))
        }
      }
    }
  }

}
