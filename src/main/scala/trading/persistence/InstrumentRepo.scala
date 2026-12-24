package trading.persistence

import cats.effect.*
import cats.syntax.all.*

import trading.domain.ids.InstrumentId
import trading.domain.market.*
import skunk.*
import skunk.codec.all.*
import skunk.data.Completion
import skunk.implicits.*

trait InstrumentRepo[F[_]] {

  def list(activeOnly: Boolean): F[List[Instrument]]
  def find(id: InstrumentId): F[Option[Instrument]]
  def findBySymbol(s: Symbol): F[Option[Instrument]]

  /**
    * False when the symbol is already taken; nothing is written then.
    */
  def insert(i: Instrument): F[Boolean]

  /**
    * False when there is no such instrument.
    */
  def setActive(id: InstrumentId, active: Boolean): F[Boolean]

}

object InstrumentRepo {

  import Codecs.*

  private val instrumentCodec: Codec[Instrument] =
    (instrumentIdC *: symbolC *: currencyC *: currencyC *: venueC *: bool *: instantTz)
      .imap(Instrument.apply.tupled)(i =>
        (i.id, i.symbol, i.base, i.quote, i.venue, i.isActive, i.createdAt)
      )

  private val selectAll: Query[Void, Instrument] =
    sql"SELECT id, symbol, base, quote, venue, is_active, created_at FROM instruments ORDER BY symbol"
      .query(instrumentCodec)

  private val selectActive: Query[Void, Instrument] =
    sql"""SELECT id, symbol, base, quote, venue, is_active, created_at
          FROM instruments WHERE is_active = true ORDER BY symbol""".query(instrumentCodec)

  private val selectById: Query[InstrumentId, Instrument] =
    sql"""SELECT id, symbol, base, quote, venue, is_active, created_at
          FROM instruments WHERE id = $instrumentIdC""".query(instrumentCodec)

  private val selectBySymbol: Query[Symbol, Instrument] =
    sql"""SELECT id, symbol, base, quote, venue, is_active, created_at
          FROM instruments WHERE symbol = $symbolC""".query(instrumentCodec)

  private val insertInstrument: Command[Instrument] = {
    sql"""INSERT INTO instruments (id, symbol, base, quote, venue, is_active, created_at)
          VALUES ($instrumentCodec)
          ON CONFLICT (symbol) DO NOTHING""".command
  }

  private val updateActive: Command[(Boolean, InstrumentId)] =
    sql"UPDATE instruments SET is_active = $bool WHERE id = $instrumentIdC".command

  // Both statements go by a unique key, so they change one row or none.
  private def changedOne(completion: Completion): Boolean = completion match {
    case Completion.Insert(count) => count == 1
    case Completion.Update(count) => count == 1
    case _                        => false
  }

  def fromSession[F[_]: Concurrent](pool: Resource[F, Session[F]]): InstrumentRepo[F] = {
    new InstrumentRepo[F] {
      def list(activeOnly: Boolean): F[List[Instrument]] =
        pool.use(_.execute(if activeOnly then selectActive else selectAll))

      def find(id: InstrumentId): F[Option[Instrument]] =
        pool.use(_.prepare(selectById).flatMap(_.option(id)))

      def findBySymbol(s: Symbol): F[Option[Instrument]] =
        pool.use(_.prepare(selectBySymbol).flatMap(_.option(s)))

      def insert(i: Instrument): F[Boolean] =
        pool.use(_.prepare(insertInstrument).flatMap(_.execute(i))).map(changedOne)

      def setActive(id: InstrumentId, active: Boolean): F[Boolean] =
        pool.use(_.prepare(updateActive).flatMap(_.execute((active, id)))).map(changedOne)
    }
  }

}
