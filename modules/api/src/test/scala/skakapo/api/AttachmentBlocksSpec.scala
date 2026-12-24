package skakapo.api

import java.nio.charset.{Charset, StandardCharsets}

/** 添付の文字のファイルを読む（文字コード・制御文字）. */
class AttachmentBlocksSpec extends munit.FunSuite {

  private def read(bytes: Array[Byte]) = AttachmentBlocks.decodeText(bytes)
  private val csv = "日時,件名\n2026-12-21 10:15:30,定例会議\n2026/12/22 9:00,打ち合わせ\n"

  test("UTF-8（BOM つきも）はそのまま読む") {
    assertEquals(read(csv.getBytes(StandardCharsets.UTF_8)).map(_.text), Some(csv))
    assertEquals(read(("\ufeff" + csv).getBytes(StandardCharsets.UTF_8)).map(_.text), Some(csv))
  }

  test("Excel の CSV（Shift_JIS）・EUC-JP・ISO-2022-JP（メール）・UTF-16（BOM つき）も読む") {
    for (cs <- List("windows-31j", "EUC-JP", "ISO-2022-JP"))
      assertEquals(read(csv.getBytes(Charset.forName(cs))).map(_.text), Some(csv), cs)
    assertEquals(read(csv.getBytes(StandardCharsets.UTF_16)).map(_.text), Some(csv))
    assertEquals(read(csv.getBytes(StandardCharsets.UTF_16LE).prependedAll(Array[Byte](-1, -2))).map(_.text), Some(csv))
  }

  test("ログの色の指定は取り除き、少しの制御文字は落として読む. バイナリは読まない") {
    val log = "\u001b[32m2026-12-21T10:15:30+09:00 INFO\u001b[0m 起動しました\n"
    assertEquals(
      read(log.getBytes(StandardCharsets.UTF_8)).map(_.text),
      Some("2026-12-21T10:15:30+09:00 INFO 起動しました\n")
    )
    val bell = ("あ" * 200 + "\u0007").getBytes(StandardCharsets.UTF_8)
    assertEquals(read(bell).map(_.text), Some("あ" * 200))
    assertEquals(read(Array[Byte](0, 1, 2, -1, -2)), None)
    assertEquals(read(Array.fill[Byte](100)(1)), None)
  }
}
