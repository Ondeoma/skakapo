package skakapo.web

/** 表示の書式. */
object Fmt {
  // 日時（ISO 8601 の文字列）の表示は共通（sbirds-lib）
  export sbirds.web.IsoDates.{ago, dateTime, span, time}

  /** 状態の色の class. */
  def statusClass(s: String): String = s"st st-$s"

  /** トークンの数（1.2k・3.4M）. */
  def tokens(n: Long): String =
    if (n < 1000) n.toString else if (n < 1000000) f"${n / 1000.0}%.1fk" else f"${n / 1000000.0}%.1fM"
}
