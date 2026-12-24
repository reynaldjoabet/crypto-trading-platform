package trading.persistence

import java.time.Instant

import cats.effect.*
import cats.syntax.all.*

import trading.domain.ids.*
import trading.domain.market.*
import skunk.*
import skunk.codec.all.*
import skunk.implicits.*

trait OrderRepo[F[_]] {

  def insert(o: Order): F[Unit]
  def find(id: OrderId): F[Option[Order]]

  /**
    * The oldest open orders first.
    */
  def listOpen(limit: Int): F[List[Order]]
  def listForAccount(accountId: AccountId, limit: Int): F[List[Order]]

  /**
    * None when the order is no longer `Pending`, for example because it was cancelled meanwhile.
    */
  def markSubmitted(id: OrderId, venueOrderId: String, at: Instant): F[Option[Order]]

  /**
    * Stores the trades that are not known yet and brings the order in line with all of its trades.
    * Sending the same trade again changes nothing. None when there is no such order.
    */
  def recordTrades(id: OrderId, trades: List[Trade], at: Instant): F[Option[Order]]

  /**
    * Changes an open order's status. None when the order is terminal or doesn't exist.
    */
  def transition(id: OrderId, status: OrderStatus, at: Instant): F[Option[Order]]

}

object OrderRepo {

  import Codecs.*

  private val orderColumns: Fragment[Void] =
    sql"""id, account_id, instrument_id, strategy_id, side, order_type, quantity,
          limit_price, stop_price, time_in_force, status, venue, venue_order_id,
          filled_qty, avg_fill_price, created_at, last_event_at"""

  // Literals, not parameters, so that the partial index orders_open_created_idx can be used.
  private val isOpen: Fragment[Void] =
    sql"status IN ('Pending','Submitted','PartiallyFilled')"

  private val insertOrder: Command[Order] =
    sql"INSERT INTO orders ($orderColumns) VALUES ($orderCodec)".command

  private val selectById: Query[OrderId, Order] =
    sql"SELECT $orderColumns FROM orders WHERE id = $orderIdC".query(orderCodec)

  // NO KEY UPDATE: FOR UPDATE would also block inserting trades that refer to this order.
  private val selectForChange: Query[OrderId, Order] =
    sql"SELECT $orderColumns FROM orders WHERE id = $orderIdC FOR NO KEY UPDATE".query(orderCodec)

  private val selectOpen: Query[Int, Order] =
    sql"SELECT $orderColumns FROM orders WHERE $isOpen ORDER BY created_at, id LIMIT $int4"
      .query(orderCodec)

  private val selectByAccount: Query[(AccountId, Int), Order] =
    sql"""SELECT $orderColumns FROM orders WHERE account_id = $accountIdC
          ORDER BY created_at DESC, id DESC LIMIT $int4""".query(orderCodec)

  private val updateSubmitted: Query[(String, Instant, OrderId), Order] = {
    sql"""UPDATE orders SET status = 'Submitted', venue_order_id = $text, last_event_at = $instantTz
          WHERE id = $orderIdC AND status = 'Pending'
          RETURNING $orderColumns""".query(orderCodec)
  }

  private val updateStatus: Query[(OrderStatus, Instant, OrderId), Order] = {
    sql"""UPDATE orders SET status = $orderStatusC, last_event_at = $instantTz
          WHERE id = $orderIdC AND $isOpen
          RETURNING $orderColumns""".query(orderCodec)
  }

  private def insertTrades(trades: List[Trade]): Query[trades.type, TradeId] = {
    sql"""INSERT INTO trades
            (id, order_id, venue_trade_id, price, quantity, fee, fee_currency, executed_at)
          VALUES ${tradeCodec.values.list(trades)}
          ON CONFLICT (order_id, venue_trade_id) DO NOTHING
          RETURNING id""".query(tradeIdC)
  }

  // Computed from the trades rather than added to the old value, so it can't drift from them. A
  // fill that arrives after a cancel is counted, but doesn't open the order again.
  private val updateFromTrades: Query[(Instant, OrderId), Order] = {
    sql"""UPDATE orders SET
            filled_qty     = fills.total_qty,
            avg_fill_price = fills.avg_price,
            status         = CASE WHEN NOT ($isOpen) THEN status
                                  WHEN fills.total_qty >= orders.quantity THEN 'Filled'
                                  ELSE 'PartiallyFilled' END,
            last_event_at  = $instantTz
          FROM (
            SELECT sum(t.quantity) AS total_qty, sum(t.price * t.quantity) / sum(t.quantity) AS avg_price
            FROM trades t WHERE t.order_id = $orderIdC
          ) AS fills
          WHERE id = $orderIdC
          RETURNING $orderColumns"""
      .query(orderCodec)
      .contramap { case (at, id) => (at, id, id) }
  }

  def fromSession[F[_]: Concurrent](pool: Resource[F, Session[F]]): OrderRepo[F] = {
    new OrderRepo[F] {
      def insert(o: Order): F[Unit] =
        pool.use(_.prepare(insertOrder).flatMap(_.execute(o))).void

      def find(id: OrderId): F[Option[Order]] =
        pool.use(_.prepare(selectById).flatMap(_.option(id)))

      def listOpen(limit: Int): F[List[Order]] =
        pool.use(_.prepare(selectOpen).flatMap(_.stream(limit, 64).compile.toList))

      def listForAccount(accountId: AccountId, limit: Int): F[List[Order]] =
        pool.use(
          _.prepare(selectByAccount).flatMap(_.stream((accountId, limit), 64).compile.toList)
        )

      def markSubmitted(id: OrderId, venueOrderId: String, at: Instant): F[Option[Order]] =
        pool.use(_.prepare(updateSubmitted).flatMap(_.option((venueOrderId, at, id))))

      def recordTrades(id: OrderId, trades: List[Trade], at: Instant): F[Option[Order]] = {
        pool.use { s =>
          s.transaction.use { _ =>
            s.prepare(selectForChange).flatMap(_.option(id)).flatMap {
              case Some(order) if trades.nonEmpty =>
                for {
                  added <- s
                             .prepare(insertTrades(trades))
                             .flatMap(_.stream(trades, 64).compile.toList)
                  current <- {
                    if (added.isEmpty) order.pure[F]
                    else s.prepare(updateFromTrades).flatMap(_.unique((at, id)))
                  }
                } yield Some(current)
              case unchanged => unchanged.pure[F]
            }
          }
        }
      }

      def transition(id: OrderId, status: OrderStatus, at: Instant): F[Option[Order]] =
        pool.use(_.prepare(updateStatus).flatMap(_.option((status, at, id))))
    }
  }

}
