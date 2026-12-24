package trading.persistence

import java.time.Instant
import java.util.UUID

import cats.effect.std.UUIDGen
import cats.effect.IO

import trading.domain.accounts.Account
import trading.domain.addresses.Email
import trading.domain.ids.*
import trading.domain.market.*
import trading.domain.money.{User as _, *}
import trading.domain.strategy.*
import trading.domain.user.*

/**
  * Valid values for tests; each call has ids of its own.
  */
object Fixtures {

  given UUIDGen[IO] {
    def randomUUID: IO[UUID] = IO(UUID.randomUUID())
  }

  val start: Instant = Instant.parse("2026-01-01T00:00:00Z")

  val usd: CurrencyCode = CurrencyCode("USD")
  val btc: CurrencyCode = CurrencyCode("BTC")

  def user(subject: String, email: Email = Email("alice@example.com")): User = {
    User(
      id = UserId(UUID.randomUUID()),
      email = email,
      displayName = DisplayName("Alice"),
      role = Role.Client,
      tier = Tier.Bronze,
      kyc = KycStatus.NotStarted,
      externalSubject = subject,
      countryIso = CountryIso("US"),
      createdAt = start,
      updatedAt = start
    )
  }

  def instrument(symbol: Symbol = Symbol("BTC/USD")): Instrument =
    Instrument(
      InstrumentId(UUID.randomUUID()),
      symbol,
      btc,
      usd,
      Venue.Mock,
      isActive = true,
      start
    )

  def order(
      account: Account,
      instrument: Instrument,
      quantity: Quantity,
      createdAt: Instant = start
  ): Order = {
    Order(
      OrderIntent(
        id = OrderId(UUID.randomUUID()),
        accountId = account.id,
        instrumentId = instrument.id,
        side = Side.Buy,
        orderType = OrderType.Market,
        quantity = quantity,
        limitPrice = None,
        stopPrice = None,
        timeInForce = TimeInForce.Gtc,
        strategyId = None,
        createdAt = createdAt
      ),
      status = OrderStatus.Pending,
      venue = instrument.venue,
      venueOrderId = None,
      filledQty = Amount.Zero,
      avgFillPrice = None,
      lastEventAt = createdAt
    )
  }

  def trade(order: Order, venueTradeId: String, price: Price, quantity: Quantity): Trade = {
    Trade(
      id = TradeId(UUID.randomUUID()),
      orderId = order.intent.id,
      venueTradeId = venueTradeId,
      price = price,
      quantity = quantity,
      fee = Amount.Zero,
      feeCurrency = usd,
      executedAt = start
    )
  }

  def component(name: ComponentName): StrategyComponent = {
    StrategyComponent(
      ComponentId(UUID.randomUUID()),
      name,
      Indicator.RSI,
      Map("period" -> 14.0),
      isActive = true,
      start
    )
  }

  def strategy(
      name: StrategyName,
      components: List[ComponentId],
      isPublished: Boolean,
      updatedAt: Instant = start
  ): Strategy = {
    Strategy(
      id = StrategyId(UUID.randomUUID()),
      name = name,
      symbol = Symbol("BTC/USD"),
      components = components,
      maxDrawdown = Percent(0.25),
      maxLeverage = MaxLeverage(3),
      managementFee = FeeBps(100),
      performanceFee = FeeBps(2000),
      risk = RiskLevel.Balanced,
      isPublished = isPublished,
      createdAt = start,
      updatedAt = updatedAt
    )
  }

}
