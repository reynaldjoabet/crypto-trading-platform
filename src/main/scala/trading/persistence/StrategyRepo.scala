package trading.persistence

import java.time.Instant
import java.util.UUID

import cats.effect.*
import cats.syntax.all.*

import trading.domain.ids.{ComponentId, StrategyId}
import trading.domain.market.Symbol
import trading.domain.money.{FeeBps, Percent}
import trading.domain.strategy.*
import skunk.*
import skunk.codec.all.*
import skunk.data.Arr
import skunk.implicits.*

trait StrategyRepo[F[_]] {

  def listPublished: F[List[Strategy]]
  def find(id: StrategyId): F[Option[Strategy]]
  def upsert(s: Strategy): F[Unit]

  /**
    * None when there is no such strategy.
    */
  def publish(id: StrategyId, at: Instant): F[Option[Strategy]]
  def listComponents: F[List[StrategyComponent]]
  def upsertComponent(c: StrategyComponent): F[Unit]

}

object StrategyRepo {

  import Codecs.*

  private type StrategyRow = (
      StrategyId,
      String,
      Symbol,
      Percent,
      Int,
      FeeBps,
      FeeBps,
      RiskLevel,
      Boolean,
      Instant,
      Instant
  )

  // The component ids come with the strategy, so a list of strategies takes one query, not one more
  // for each of them.
  private val strategyColumns: Fragment[Void] =
    sql"""id, name, symbol, max_drawdown, max_leverage, management_fee_bps, performance_fee_bps,
          risk, is_published, created_at, updated_at,
          ARRAY(SELECT l.component_id FROM strategy_component_links l
                WHERE l.strategy_id = strategies.id ORDER BY l.position)"""

  private val strategyDecoder: Decoder[Strategy] = {
    (strategyRow ~ _uuid).map {
      case ((id, name, sym, dd, lev, mf, pf, risk, pub, c, u), components) =>
        Strategy(
          id,
          StrategyName.applyUnsafe(name),
          sym,
          components.flattenTo(List).map(ComponentId(_)),
          dd,
          MaxLeverage.applyUnsafe(lev),
          mf,
          pf,
          risk,
          pub,
          c,
          u
        )
    }
  }

  private val selectPublished: Query[Void, Strategy] =
    sql"SELECT $strategyColumns FROM strategies WHERE is_published ORDER BY updated_at DESC"
      .query(strategyDecoder)

  private val selectById: Query[StrategyId, Strategy] =
    sql"SELECT $strategyColumns FROM strategies WHERE id = $strategyIdC".query(strategyDecoder)

  private val updatePublished: Query[(Instant, StrategyId), Strategy] = {
    sql"""UPDATE strategies SET is_published = true, updated_at = $instantTz
          WHERE id = $strategyIdC
          RETURNING $strategyColumns""".query(strategyDecoder)
  }

  private val upsertStrategy: Command[StrategyRow] = {
    sql"""INSERT INTO strategies
            (id, name, symbol, max_drawdown, max_leverage,
             management_fee_bps, performance_fee_bps, risk, is_published, created_at, updated_at)
          VALUES ($strategyRow)
          ON CONFLICT (id) DO UPDATE SET
            name = EXCLUDED.name, symbol = EXCLUDED.symbol,
            max_drawdown = EXCLUDED.max_drawdown,
            max_leverage = EXCLUDED.max_leverage,
            management_fee_bps = EXCLUDED.management_fee_bps,
            performance_fee_bps = EXCLUDED.performance_fee_bps,
            risk = EXCLUDED.risk, is_published = EXCLUDED.is_published,
            updated_at = EXCLUDED.updated_at""".command
  }

  private val deleteComponentLinks: Command[StrategyId] =
    sql"DELETE FROM strategy_component_links WHERE strategy_id = $strategyIdC".command

  // One statement, whatever the number of components.
  private val insertComponentLinks: Command[(StrategyId, Arr[UUID])] = {
    sql"""INSERT INTO strategy_component_links (strategy_id, component_id, position)
          SELECT $strategyIdC, c.id, (c.ordinal - 1)::int4
          FROM unnest(${_uuid}) WITH ORDINALITY AS c (id, ordinal)""".command
  }

  private val selectComponents: Query[Void, StrategyComponent] =
    sql"""SELECT id, name, indicator, params::text, is_active, created_at
          FROM strategy_components ORDER BY name""".query(componentCodec)

  private val upsertComponentCmd
      : Command[(ComponentId, String, Indicator, String, Boolean, Instant)] = {
    sql"""INSERT INTO strategy_components (id, name, indicator, params, is_active, created_at)
          VALUES ($componentIdC, $text, $indicatorC, $text::jsonb, $bool, $instantTz)
          ON CONFLICT (id) DO UPDATE SET
            name = EXCLUDED.name,
            indicator = EXCLUDED.indicator,
            params = EXCLUDED.params,
            is_active = EXCLUDED.is_active""".command
  }

  def fromSession[F[_]: Concurrent](pool: Resource[F, Session[F]]): StrategyRepo[F] = {
    new StrategyRepo[F] {
      def listPublished: F[List[Strategy]] =
        pool.use(_.execute(selectPublished))

      def find(id: StrategyId): F[Option[Strategy]] =
        pool.use(_.prepare(selectById).flatMap(_.option(id)))

      def publish(id: StrategyId, at: Instant): F[Option[Strategy]] =
        pool.use(_.prepare(updatePublished).flatMap(_.option((at, id))))

      def upsert(strat: Strategy): F[Unit] = {
        pool.use { s =>
          s.transaction.use { _ =>
            val tup = (
              strat.id,
              strat.name.value,
              strat.symbol,
              strat.maxDrawdown,
              strat.maxLeverage.value,
              strat.managementFee,
              strat.performanceFee,
              strat.risk,
              strat.isPublished,
              strat.createdAt,
              strat.updatedAt
            )
            for {
              _         <- s.prepare(upsertStrategy).flatMap(_.execute(tup))
              _         <- s.prepare(deleteComponentLinks).flatMap(_.execute(strat.id))
              components = Arr[UUID](strat.components.map(_.value)*)
              _         <- s.prepare(insertComponentLinks).flatMap(_.execute((strat.id, components)))
            } yield ()
          }
        }
      }

      def listComponents: F[List[StrategyComponent]] =
        pool.use(_.execute(selectComponents))

      def upsertComponent(c: StrategyComponent): F[Unit] = {
        pool.use { s =>
          val tup =
            (
              c.id,
              c.name.value,
              c.indicator,
              Codecs.serializeParams(c.params),
              c.isActive,
              c.createdAt
            )
          s.prepare(upsertComponentCmd).flatMap(_.execute(tup)).void
        }
      }
    }
  }

}
