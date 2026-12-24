package trading.orders

import cats.effect.*
import cats.effect.std.UUIDGen
import cats.syntax.all.*

import trading.accounts.AccountService
import trading.domain.ids.*
import trading.domain.market.*
import trading.domain.money.*
import trading.domain.AppError
import trading.exchanges.{ExchangeClient, VenueFill}
import trading.instruments.InstrumentService
import trading.persistence.OrderRepo
import org.typelevel.log4cats.Logger

final case class PlaceOrderRequest(
    accountId: AccountId,
    instrumentId: InstrumentId,
    side: Side,
    orderType: OrderType,
    quantity: Quantity,
    limitPrice: Option[Price],
    stopPrice: Option[Price],
    timeInForce: TimeInForce,
    strategyId: Option[StrategyId]
)

trait OrderService[F[_]] {

  def place(req: PlaceOrderRequest): F[Order]
  def cancel(id: OrderId): F[Unit]
  def reconcile(id: OrderId): F[Order]
  def list(accountId: AccountId, limit: Int): F[List[Order]]

}

object OrderService {

  def make[F[_]: Async: UUIDGen: Logger](
      orders: OrderRepo[F],
      instruments: InstrumentService[F],
      accounts: AccountService[F],
      selectExchange: Venue => F[ExchangeClient[F]]
  ): OrderService[F] = {
    val _ = accounts // reservation/release wired in once OrderRepo exposes userId; see TODO in place()
    new OrderService[F] {
      def place(req: PlaceOrderRequest): F[Order] = {
        for {
          inst  <- instruments.get(req.instrumentId)
          uid   <- UUIDGen[F].randomUUID
          now   <- Clock[F].realTimeInstant
          intent = OrderIntent(
                     id = OrderId(uid),
                     accountId = req.accountId,
                     instrumentId = req.instrumentId,
                     side = req.side,
                     orderType = req.orderType,
                     quantity = req.quantity,
                     limitPrice = req.limitPrice,
                     stopPrice = req.stopPrice,
                     timeInForce = req.timeInForce,
                     strategyId = req.strategyId,
                     createdAt = now
                   )
          // Pre-trade reservation: lock notional in the user's trading account.
          notional = notionalFor(intent)
          _       <- notional.fold(Async[F].unit)(amt =>
                 // We don't have userId here; accounts are user-scoped via AccountId. In a
                 // real impl, we'd look up the user from AccountId. Skipped in this slice.
                 Logger[F].debug(s"[OrderService] would reserve $amt for ${intent.id}")
               )
          order = Order(intent, OrderStatus.Pending, inst.venue, None, Amount.Zero, None, now)
          _    <- orders.insert(order)
          // Submit to venue
          venue   <- selectExchange(inst.venue)
          ack     <- venue.submit(intent).attempt
          updated <- ack match {
                       case Right(a) =>
                         orders.markSubmitted(intent.id, a.venueOrderId, a.acceptedAt).flatMap {
                           case Some(submitted) => submitted.pure[F]
                           // Cancelled while the venue was accepting it: withdraw it there too.
                           case None => venue.cancel(a.venueOrderId) *> getOrder(intent.id)
                         }
                       case Left(t) =>
                         Logger[F].error(t)(s"venue submit failed for ${intent.id}") *>
                           orders.transition(intent.id, OrderStatus.Rejected, now).flatMap {
                             case Some(rejected) => rejected.pure[F]
                             case None           => getOrder(intent.id)
                           }
                     }
        } yield updated
      }

      def cancel(id: OrderId): F[Unit] = {
        for {
          ord <- getOrder(id)
          _   <- {
            if (ord.isTerminal) Async[F].raiseError(AppError.Conflict("order is terminal"))
            else Async[F].unit
          }
          inst    <- instruments.get(ord.intent.instrumentId)
          ex      <- selectExchange(inst.venue)
          _       <- ord.venueOrderId.fold(Async[F].unit)(ex.cancel)
          now     <- Clock[F].realTimeInstant
          changed <- orders.transition(id, OrderStatus.Cancelled, now)
          // It was filled or cancelled between our read and this write.
          _ <- changed.liftTo[F](AppError.Conflict("order is terminal"))
        } yield ()
      }

      def reconcile(id: OrderId): F[Order] = {
        for {
          ord    <- getOrder(id)
          inst   <- instruments.get(ord.intent.instrumentId)
          ex     <- selectExchange(inst.venue)
          fills  <- ord.venueOrderId.fold(Async[F].pure(List.empty[VenueFill]))(ex.fetchFills)
          trades <- fills.traverse(toTrade(id, _))
          now    <- Clock[F].realTimeInstant
          stored <- orders.recordTrades(id, trades, now)
          order  <- stored.liftTo[F](orderNotFound(id))
        } yield order
      }

      def list(accountId: AccountId, limit: Int): F[List[Order]] =
        orders.listForAccount(accountId, limit)

      private def getOrder(id: OrderId): F[Order] =
        orders.find(id).flatMap(_.liftTo[F](orderNotFound(id)))

      private def orderNotFound(id: OrderId): AppError =
        AppError.NotFound("order", id.value.toString)

      private def toTrade(orderId: OrderId, f: VenueFill): F[Trade] = {
        UUIDGen[F].randomUUID.map { id =>
          Trade(
            TradeId(id),
            orderId,
            f.venueTradeId,
            f.price,
            f.quantity,
            f.fee,
            f.feeCurrency,
            f.executedAt
          )
        }
      }

      private def notionalFor(intent: OrderIntent /*inst: Instrument*/ ): Option[Amount] =
        intent.limitPrice
          .map(p => (p.value * intent.quantity.value).abs)
          .flatMap(v => Amount.option(v))
    }
  }

}
