package skakapo.core

import java.time.{Instant, LocalDate, YearMonth, ZoneOffset}

/** 月ごとに更新される枠の、今の期間（start 以上 next 未満）. */
final case class CreditPeriod(start: Instant, next: Instant)

object CreditPeriod {

  /** 毎月 day 日の 0:00（UTC）に更新される枠の、now を含む期間. その日がない月は、月の最後の日に更新する. */
  def of(day: Int, now: Instant): CreditPeriod = {
    def at(m: YearMonth): LocalDate = m.atDay(math.min(math.max(day, 1), m.lengthOfMonth))
    val today = now.atOffset(ZoneOffset.UTC).toLocalDate
    val month = YearMonth.from(today)
    val first = if today.isBefore(at(month)) then month.minusMonths(1) else month
    CreditPeriod(start(at(first)), start(at(first.plusMonths(1))))
  }

  private def start(d: LocalDate): Instant = d.atStartOfDay(ZoneOffset.UTC).toInstant
}
