package skakapo.db

import sbirds.db.*
import cats.effect.*
import cats.syntax.all.*
import doobie.*
import doobie.implicits.*
import doobie.postgres.implicits.*

import java.time.Instant
import java.util.UUID

object CreditStore {

  /** 枠ごとの、今の期間の始まり. */
  final case class Starts(budget: Instant, plan: Instant, spend: Instant)

  /** 枠ごとの、今の期間に使った額（全員の合計）. */
  final case class Used(budget: Double, plan: Double, spend: Double)
}

/** Claude API の費用（ドル）の台帳の合計と、利用者ごとの上限. 会話を消しても台帳は残るので、使った額は戻らない. */
final class CreditStore(xa: Transactor[IO]) extends TxStore(xa) {
  import CreditStore.*

  private def sumSince(at: Instant): Fragment =
    fr"coalesce(sum(c.cost_usd) filter (where c.created_at >= $at), 0)::float8"

  /** 台帳（別名 c）を、いちばん早い期間の始まりから読む. */
  private def ledger(s: Starts): Fragment =
    fr"from credit_usage c where c.created_at >= ${List(s.budget, s.plan, s.spend).min}"

  private def sums(s: Starts): Fragment = sumSince(s.budget) ++ fr"," ++ sumSince(s.plan) ++ fr"," ++ sumSince(s.spend)

  def totals(s: Starts): IO[Used] = tx((fr"select" ++ sums(s) ++ ledger(s)).query[Used].unique)

  /** 1回の問い合わせで: (この人が予算の期間に使った額, 全体の枠ごとの使った額, 人ごとの上限（None は既定のまま. Some(None) は上限なし）). */
  def summary(userId: UUID, s: Starts): IO[(Double, Used, Option[Option[Double]])] = tx(
    (fr"""select coalesce(sum(c.cost_usd) filter (where c.user_id = $userId and c.created_at >= ${s.budget}), 0)::float8,""" ++
      sums(s) ++
      fr""", exists (select 1 from user_budget where user_id = $userId), (select cap_usd::float8 from user_budget where user_id = $userId)""" ++
      ledger(s))
      .query[(Double, Used, Boolean, Option[Double])].unique.map((mine, used, has, cap) =>
        (mine, used, Option.when(has)(cap))
      )
  )

  /** 会話の外で使った費用（文章の下書きなど. run_id はない）を台帳に書く. */
  def record(userId: UUID, model: String, costUsd: Double): IO[Unit] = tx(
    sql"insert into credit_usage (user_id, model, cost_usd) values ($userId, $model, $costUsd)".update.run.void
  )

  def setCap(userId: UUID, cap: Option[Double], by: UUID): IO[Unit] = tx(
    sql"""insert into user_budget (user_id, cap_usd, updated_by) values ($userId, $cap, $by)
          on conflict (user_id) do update set cap_usd = excluded.cap_usd, updated_by = excluded.updated_by, updated_at = now()""".update.run.void
  )

  def clearCap(userId: UUID): IO[Unit] = tx(sql"delete from user_budget where user_id = $userId".update.run.void)

  /** 利用者ごとの since からの使った額・実行の数・人ごとの上限（使った額の多い順. 使っていない人と、上限を変えた人も含める）. */
  def perUser(since: Instant): IO[List[(User, Double, Int, Option[Option[Double]])]] = tx {
    (fr"select" ++ UserCols.cols("u") ++
      fr""", coalesce(m.used, 0)::float8, coalesce(m.runs, 0)::int, b.user_id is not null, b.cap_usd::float8
         from app_user u
         left join (select c.user_id, sum(c.cost_usd) as used, count(distinct c.run_id) as runs from credit_usage c
                    where c.created_at >= $since group by c.user_id) m on m.user_id = u.id
         left join user_budget b on b.user_id = u.id
         where""" ++ UserCols.usable("u") ++ fr"""
         order by coalesce(m.used, 0) desc, u.name limit 1000""")
      .query[(User, Double, Int, Boolean, Option[Double])].to[List]
      .map(_.map((u, used, runs, has, cap) => (u, used, runs, Option.when(has)(cap))))
  }
}
