package skakapo.core

import java.time.Instant

class CreditPeriodSpec extends munit.FunSuite {
  private def check(day: Int, now: String, start: String, next: String): Unit =
    assertEquals(CreditPeriod.of(day, Instant.parse(now)), CreditPeriod(Instant.parse(start), Instant.parse(next)))

  test("更新日の 0:00（UTC）で区切る（年をまたぐ月も）") {
    check(1, "2026-12-23T03:00:00Z", "2026-12-01T00:00:00Z", "2027-01-01T00:00:00Z")
    check(15, "2026-12-14T23:59:59Z", "2026-11-15T00:00:00Z", "2026-12-15T00:00:00Z")
    check(15, "2026-12-15T00:00:00Z", "2026-12-15T00:00:00Z", "2027-01-15T00:00:00Z")
    check(15, "2027-01-03T00:00:00Z", "2026-12-15T00:00:00Z", "2027-01-15T00:00:00Z")
  }

  test("更新日がない月は、月の最後の日に更新する") {
    check(31, "2027-02-27T12:00:00Z", "2027-01-31T00:00:00Z", "2027-02-28T00:00:00Z")
    check(31, "2027-02-28T00:00:00Z", "2027-02-28T00:00:00Z", "2027-03-31T00:00:00Z")
    check(30, "2028-02-29T00:00:00Z", "2028-02-29T00:00:00Z", "2028-03-30T00:00:00Z")
  }
}
