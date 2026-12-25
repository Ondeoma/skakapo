package skakapo.web

import skakapo.shared.{CreditPoolDto, Usd}

/** 表示の書式. */
object Fmt {
  // 日時（ISO 8601 の文字列）の表示は共通（sbirds-lib）
  export sbirds.web.IsoDates.{ago, at, dateTime, span, time}

  /** 状態の色の class. */
  def statusClass(s: String): String = s"st st-$s"

  /** 枠の残り（上限がなければ使った額）. */
  def pool(p: CreditPoolDto, unset: String = "上限なし"): String =
    p.amount.fold(s"$unset（${Usd.fmt(p.used)} 使用）")(a => s"残り ${Usd.fmt(p.remaining.getOrElse(0))} / ${Usd.fmt(a)}")

  /** 枠の使った割合（0〜100. 上限がなければ 0）. */
  def poolPercent(p: CreditPoolDto): Int =
    p.amount.fold(0)(a => if (a <= 0) 100 else math.min(100, math.round(p.used / a * 100).toInt))

  /** 枠の残り具合の class（残りが2割を切ったら low、使い切ったら out）. */
  def poolClass(p: CreditPoolDto): String = if (p.exhausted) "out" else if (p.low) "low" else ""

  /** 次に更新される日時（見ている人の時刻）. */
  def poolReset(p: CreditPoolDto): String = s"${dateTime(p.resetsAt)} に更新"

  /** トークンの数（1.2k・3.4M）. */
  def tokens(n: Long): String =
    if (n < 1000) n.toString else if (n < 1000000) f"${n / 1000.0}%.1fk" else f"${n / 1000000.0}%.1fM"
}
