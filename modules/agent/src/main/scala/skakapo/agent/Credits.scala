package skakapo.agent

import cats.effect.*
import skakapo.core.CreditPeriod
import skakapo.db.{ConfigStore, CreditStore}
import skakapo.shared.*

import java.util.UUID

/**
 * Claude API の費用（ドル）の枠. 更新のしかたが違う3つを、別々の期間で数える.
 *   - skakapo の予算（全体と、利用者ごとの上限）: 管理者が決めた日に更新
 *   - Claude のプランに付く API クレジット: プランの請求日に更新
 *   - Anthropic の組織の月の上限（spend limit）: 毎月1日 0:00（UTC）に更新（変えられない）
 */
final class Credits(store: CreditStore, config: ConfigStore) {

  def of(userId: UUID): IO[CreditDto] = config.agent.flatMap(of(userId, _))

  /** 設定を持っているとき（実行の各ターン）は、設定を読み直さない. */
  def of(userId: UUID, a: AgentSettings): IO[CreditDto] =
    for {
      p <- periods(a)
      r <- store.summary(userId, p.starts)
    } yield {
      val (mine, used, ov) = r
      val cap = ov.getOrElse(a.defaultUserCapUsd)
      val pools = p.pools(a, used)
      CreditDto(
        pools.budget.resetsAt,
        mine,
        cap,
        cap.map(c => math.max(c - mine, 0)),
        pools.budget.used,
        pools.budget.amount,
        pools.budget.remaining,
        Option.when(pools.plan.amount.isDefined)(pools.plan),
        Option.when(pools.spend.amount.isDefined)(pools.spend)
      )
    }

  /** 管理画面: 3つの枠と、利用者ごとの一覧. */
  def admin: IO[AdminCreditsDto] =
    for {
      a <- config.agent
      p <- periods(a)
      used <- store.totals(p.starts)
      rows <- store.perUser(p.budget.start)
    } yield {
      val pools = p.pools(a, used)
      AdminCreditsDto(
        pools.budget,
        pools.plan,
        pools.spend,
        rows.map((u, used, runs, ov) => UserCreditDto(u.brief, used, ov.getOrElse(a.defaultUserCapUsd), ov, runs))
      )
    }

  /** 使えなくなった理由（使えるなら None）. */
  def blocked(userId: UUID, a: AgentSettings): IO[Option[String]] = of(userId, a).map(_.blocked)

  private final case class Pools(budget: CreditPoolDto, plan: CreditPoolDto, spend: CreditPoolDto)

  private final case class Periods(budget: CreditPeriod, plan: CreditPeriod, spend: CreditPeriod) {
    def starts: CreditStore.Starts = CreditStore.Starts(budget.start, plan.start, spend.start)

    def pools(a: AgentSettings, used: CreditStore.Used): Pools = Pools(
      CreditPoolDto(used.budget, a.monthlyBudgetUsd, budget.next.toString, stops = true),
      CreditPoolDto(used.plan, a.planCreditUsd, plan.next.toString, stops = a.planCreditStop),
      CreditPoolDto(used.spend, a.spendLimitUsd, spend.next.toString, stops = true)
    )
  }

  private def periods(a: AgentSettings): IO[Periods] = IO.realTimeInstant.map(now =>
    Periods(CreditPeriod.of(a.budgetResetDay, now), CreditPeriod.of(a.planResetDay, now), CreditPeriod.of(1, now))
  )
}
