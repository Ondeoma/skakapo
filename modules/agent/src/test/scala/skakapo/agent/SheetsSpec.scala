package skakapo.agent

import cats.effect.{IO, Ref}
import io.circe.Json
import io.circe.parser.parse
import io.circe.syntax.*
import munit.CatsEffectSuite
import org.apache.poi.hssf.usermodel.HSSFWorkbook
import org.apache.poi.ss.usermodel.{FillPatternType, WorkbookFactory}
import org.apache.poi.xssf.usermodel.{XSSFCellStyle, XSSFWorkbook}
import org.http4s.*
import org.http4s.client.Client
import skakapo.shared.{OAuthConfig, ServiceDto}

import java.io.{ByteArrayInputStream, ByteArrayOutputStream}
import java.nio.file.{Files, Path}
import java.util.UUID

class SheetsSpec extends CatsEffectSuite {

  private def j(s: String): Json = parse(s).fold(throw _, identity)
  private def ok[A](e: Either[String, A]): A = e.fold(m => fail(m), identity)

  private def book(xls: Boolean)(f: org.apache.poi.ss.usermodel.Workbook => Unit): Array[Byte] = {
    val wb = if xls then new HSSFWorkbook() else new XSSFWorkbook()
    try {
      f(wb)
      val out = new ByteArrayOutputStream()
      wb.write(out)
      out.toByteArray
    } finally wb.close()
  }

  private def open[A](b: Array[Byte])(f: org.apache.poi.ss.usermodel.Workbook => A): A = {
    val wb = WorkbookFactory.create(new ByteArrayInputStream(b))
    try f(wb)
    finally wb.close()
  }

  private val sample: Array[Byte] = book(xls = false) { wb =>
    val sh = wb.createSheet("売上")
    val h = sh.createRow(0)
    h.createCell(0).setCellValue("品名")
    h.createCell(1).setCellValue("金額")
    val r = sh.createRow(1)
    r.createCell(0).setCellValue("りんご")
    r.createCell(1).setCellValue(120)
    wb.createSheet("メモ")
  }

  // ---------------------------------------------------------------- Sheets

  test("読む: シートの一覧と、使っている範囲のセルを表にする. シートを名前で選べる") {
    val s = ok(Sheets.read(sample, None, None, styles = false))
    assert(s.contains("- 売上: A1:B2（2 行）"), s)
    assert(s.contains("- メモ: （空）"), s)
    assert(s.contains("行\tA\tB"), s)
    assert(s.contains("2\tりんご\t120"), s)
    assert(Sheets.read(sample, Some("ない"), None, styles = false).left.exists(_.contains("売上・メモ")))
    assert(ok(Sheets.read(sample, Some("メモ"), None, styles = false)).contains("値のあるセルはありません"))
  }

  test("書く: 値・数式・日付・行の追加・書式（背景色・太字・表示形式）・列の幅・結合・固定を、xlsx に行う") {
    val ops = j("""[
      {"op":"append_rows","sheet":"売上","rows":[["みかん",80],["ぶどう",300]]},
      {"op":"set","sheet":"売上","cell":"B5","value":"=SUM(B2:B4)"},
      {"op":"set","sheet":"売上","cell":"C1","values":[["日付"],[{"date":"2026-12-16"}]]},
      {"op":"style","sheet":"売上","range":"A1:C1","fill":"#FFFF00","bold":true,"font_color":"red"},
      {"op":"style","sheet":"売上","range":"B2:B5","number_format":"#,##0","align":"right"},
      {"op":"column_width","sheet":"売上","columns":"A:B","width":20},
      {"op":"merge","sheet":"売上","range":"A6:C6"},
      {"op":"freeze","sheet":"売上","cell":"A2"}
    ]""").asArray.get.toList
    val (out, done) = ok(Sheets.edit(sample, ops))
    assertEquals(done.size, 8, done)
    open(out) { wb =>
      val sh = wb.getSheet("売上")
      assertEquals(sh.getRow(3).getCell(0).getStringCellValue, "ぶどう")
      assertEquals(sh.getRow(4).getCell(1).getCellFormula, "SUM(B2:B4)")
      assertEquals(sh.getRow(4).getCell(1).getNumericCellValue, 500.0) // 計算し直してある
      assert(org.apache.poi.ss.usermodel.DateUtil.isCellDateFormatted(sh.getRow(1).getCell(2)))
      val st = sh.getRow(0).getCell(0).getCellStyle.asInstanceOf[XSSFCellStyle]
      assertEquals(st.getFillPattern, FillPatternType.SOLID_FOREGROUND)
      assertEquals(st.getFillForegroundXSSFColor.getARGBHex, "FFFFFF00")
      assert(st.getFont.getBold)
      // 同じ元の書式・同じ変更なら、書式を 1 つにまとめる
      assertEquals(sh.getRow(0).getCell(0).getCellStyle.getIndex, sh.getRow(0).getCell(1).getCellStyle.getIndex)
      assertEquals(sh.getColumnWidth(0), 20 * 256)
      assertEquals(sh.getNumMergedRegions, 1)
      assert(wb.getForceFormulaRecalculation)
    }
    val s = ok(Sheets.read(out, Some("売上"), None, styles = true))
    assert(s.contains("- B5: =SUM(B2:B4) → 500"), s)
    assert(s.contains("A1:C1: 背景 #FFFF00・文字の色 #FF0000・太字"), s)
    assert(s.contains("表示形式 #,##0"), s)
    assert(s.contains("結合したセル: A6:C6"), s)
    assert(s.contains("固定した枠: A2"), s)
  }

  test("書く: xls でも背景色を付けられる（使える色に近い色にし、そのことを伝える）. 行の挿入・削除・シートの操作") {
    val xls = book(xls = true) { wb =>
      val sh = wb.createSheet("一覧")
      (0 until 5).foreach(i => sh.createRow(i).createCell(0).setCellValue(s"行${i + 1}"))
    }
    val ops = j("""[
      {"op":"style","range":"A1","fill":"yellow"},
      {"op":"style","range":"A2","fill":"#FFF2CC"},
      {"op":"insert_rows","row":2,"count":1},
      {"op":"set","cell":"A2","value":"入れた行"},
      {"op":"delete_rows","rows":"5"},
      {"op":"add_sheet","name":"集計"},
      {"op":"rename_sheet","sheet":"集計","name":"まとめ"}
    ]""").asArray.get.toList
    val (out, done) = ok(Sheets.edit(xls, ops))
    assert(done.exists(_.contains("近い色")), done)
    open(out) { wb =>
      assert(wb.isInstanceOf[HSSFWorkbook])
      val sh = wb.getSheet("一覧")
      assertEquals(
        (0 to 4).map(i => sh.getRow(i).getCell(0).getStringCellValue).toList,
        List("行1", "入れた行", "行2", "行3", "行5")
      )
      assertEquals(sh.getRow(0).getCell(0).getCellStyle.getFillPattern, FillPatternType.SOLID_FOREGROUND)
      assertEquals(wb.getSheetName(1), "まとめ")
    }
    assert(ok(Sheets.read(out, None, Some("A1"), styles = true)).contains("背景 #FFFF00"))
  }

  test("書く: 途中の操作が失敗したら、何も書き出さない. 範囲・色・操作の誤りはエラーにする") {
    val bad =
      j("""[{"op":"set","cell":"A9","value":"x"},{"op":"style","range":"A1","fill":"きいろ"}]""").asArray.get.toList
    val e = Sheets.edit(sample, bad)
    assert(e.left.exists(m => m.contains("2 番目") && m.contains("色")), e)
    assert(Sheets.edit(sample, List(j("""{"op":"nope"}"""))).left.exists(_.contains("nope")))
    assert(Sheets.edit(sample, List(j("""{"op":"style","range":"ZZ"}"""))).isLeft)
    assert(Sheets.edit(sample, List(j("""{"op":"set","cell":"A1","value":"=SUM("}"""))).left.exists(_.contains("数式")))
    assert(Sheets.edit(
      sample,
      List(j("""{"op":"delete_sheet","sheet":"売上"}"""), j("""{"op":"delete_sheet","sheet":"メモ"}"""))
    ).isLeft)
    assert(Sheets.edit(
      "not a book".getBytes,
      List(j("""{"op":"clear","range":"A1"}"""))
    ).left.exists(_.contains("開けません")))
  }

  test("書く: シート全体のような広い範囲は、セルの数の上限で断る（桁あふれですり抜けない）") {
    def run(op: String) = Sheets.edit(sample, List(j(op)))
    for (r <- List("A1:XFD1048576", "A:XFD", "1:1048576"))
      for (op <- List("style", "clear"))
        assert(run(s"""{"op":"$op","sheet":"売上","range":"$r","bold":true}""").left.exists(_.contains("個まで")), s"$op $r")
    assert(run("""{"op":"row_height","sheet":"売上","rows":"1:1000000","height":20}""").left.exists(_.contains("個まで")))
    assert(run("""{"op":"row_height","sheet":"売上","rows":"99999999999","height":20}""").isLeft)
    assert(run("""{"op":"delete_rows","sheet":"売上","rows":"2:1048576"}""").isRight)
    assert(run("""{"op":"merge","sheet":"売上","range":"A1:Z1000000"}""").isRight)
  }

  test("作る: シートと行を入れ、書式も整えられる（xlsx・xls）. xlsm は作れない") {
    val sheets = List("名簿" -> List(List("名前".asJson, "年".asJson), List("山田".asJson, 30.asJson)))
    val style = List(j("""{"op":"style","sheet":"名簿","range":"A1:B1","fill":"lightblue","border":"thin"}"""))
    for (f <- List(Sheets.Format.Xlsx, Sheets.Format.Xls)) {
      val (out, _) = ok(Sheets.create(f, sheets, style))
      val s = ok(Sheets.read(out, None, None, styles = true))
      assert(s.contains("2\t山田\t30"), s)
      assert(s.contains("A1:B1: 背景"), s)
      assert(s.contains("罫線"), s)
    }
    assert(ok(Sheets.read(
      ok(Sheets.create(Sheets.Format.Xlsx, Nil, Nil))._1,
      None,
      None,
      styles = false
    )).contains("Sheet1"))
    assert(Sheets.create(Sheets.Format.Xlsm, sheets, Nil).isLeft)
  }

  test("読む: セルの数の上限で切り、続きは range で読める") {
    val big = book(xls = false) { wb =>
      val sh = wb.createSheet("s")
      (0 until 100).foreach(r =>
        (0 until 10).foreach(c =>
          Option(sh.getRow(r)).getOrElse(sh.createRow(r)).createCell(c).setCellValue(r * 10 + c)
        )
      )
    }
    val s = ok(Sheets.read(big, None, None, styles = false, maxCells = 100))
    assert(s.contains("## s A1:J10（指定の A1:J100 のうち、ここまで"), s)
    assert(ok(Sheets.read(big, None, Some("A90:B100"), styles = false)).contains("100\t990\t991"))
  }

  test("添付のファイル名は、作業場所に置ける名前にする") {
    assertEquals(Sheets.safeName("../../etc/売上.xlsx"), "売上.xlsx")
    assertEquals(Sheets.safeName("a\\b\u0001c.xls"), "bc.xls")
    assertEquals(Sheets.safeName(".."), "file")
    val id = java.util.UUID.fromString("0f3a1b2c-0000-4000-8000-000000000001")
    assertEquals(Sheets.attachmentPath(id, "表.xlsx"), "/workspace/attachments/0f3a1b2c/表.xlsx")
    assertEquals(Sheets.formatOf("A.XLSX"), Some(Sheets.Format.Xlsx))
    assertEquals(Sheets.formatOf("a.csv"), None)
  }

  // ---------------------------------------------------------------- SheetTools

  private def tmp(): Path = Files.createTempDirectory("skakapo-sheet")

  private def svc(key: String) =
    ServiceDto(
      UUID.randomUUID(),
      key,
      key,
      "sbirds",
      s"http://$key.test",
      s"http://$key.test/mcp",
      "",
      "",
      OAuthConfig(),
      false,
      false,
      true,
      0
    )

  test("ツール: 作業場所のファイルを作り・読み・書き換え、ダウンロードできるようにする（作業場所の中だけなら承認は要らない）") {
    val ws = Workspace.forSession(tmp(), UUID.randomUUID())
    for {
      saved <- Ref.of[IO, List[(String, Int)]](Nil)
      tools = new SheetTools(
        ws,
        Nil,
        None,
        Some((n, _, b) => saved.update(_ :+ (n -> b.length)).as(s"/api/attachments/x"))
      )
      c <- tools.run(
        "create_spreadsheet",
        j("""{"file":"/workspace/out/表.xlsx","sheets":[{"name":"一覧","rows":[["a",1]]}]}""")
      )
      _ = assert(!c.out.isError, c)
      again <- tools.run("create_spreadsheet", j("""{"file":"/workspace/out/表.xlsx"}"""))
      _ = assert(again.out.text.contains("すでにあります"), again)
      e <- tools.run(
        "edit_spreadsheet",
        j("""{"file":"/workspace/out/表.xlsx","operations":[{"op":"style","range":"A1","fill":"#FF0000"}]}""")
      )
      _ = assert(!e.out.isError, e)
      r <- tools.run("read_spreadsheet", j("""{"file":"out/表.xlsx","styles":true}"""))
      _ = assert(r.out.text.contains("A1: 背景 #FF0000"), r)
      conv <- tools.run(
        "edit_spreadsheet",
        j(
          """{"file":"/workspace/out/表.xlsx","save_as":"/workspace/out/表.xls","operations":[{"op":"clear","range":"A1"}]}"""
        )
      )
      _ = assert(conv.out.text.contains("同じ形式"), conv)
      sh <- tools.run("share_file", j("""{"path":"/workspace/out/表.xlsx"}"""))
      outside <- tools.run("read_spreadsheet", j("""{"file":"/etc/passwd"}"""))
      got <- saved.get
    } yield {
      assert(!sh.out.isError, sh)
      assertEquals(sh.links.map(_.url), List("/api/attachments/x"))
      assertEquals(got.map(_._1), List("表.xlsx"))
      assertEquals(tools.approval("edit_spreadsheet", j("""{"file":"/workspace/out/表.xlsx"}""")), None)
      assert(outside.out.isError, outside)
    }
  }

  test("ツール: skawau のファイルを読み、読んだ版を付けて新しい版で書き戻す. 新しいファイルはフォルダに置く. どちらも承認が要る") {
    val fileId = UUID.randomUUID().toString
    val folderId = UUID.randomUUID().toString
    def nodeJson(id: String, name: String, dir: Boolean, version: Int) =
      Json.obj(
        "id" -> id.asJson,
        "name" -> name.asJson,
        "isDir" -> dir.asJson,
        "size" -> sample.length.asJson,
        "version" -> version.asJson
      )
    for {
      calls <- Ref.of[IO, List[String]](Nil)
      app = HttpApp[IO] { req =>
        val p = req.uri.path.renderString
        val q = req.uri.query.renderString
        calls.update(_ :+ s"${req.method} $p${if q.isEmpty then "" else "?" + q}") *> {
          if !req.headers.get(org.typelevel.ci.CIString("Authorization")).exists(_.head.value == "Bearer tok") then
            IO.pure(Response[IO](Status.Unauthorized))
          else if req.method == Method.GET && p == "/api/files/resolve" &&
            req.uri.query.params.get("path").contains("/資料/売上.xlsx")
          then
            IO.pure(Response[IO](Status.Ok).withEntity(Json.obj("node" ->
              nodeJson(fileId, "売上.xlsx", false, 3)).noSpaces))
          else if req.method == Method.GET && p == "/api/files/resolve" &&
            req.uri.query.params.get("path").contains("/資料")
          then
            IO.pure(Response[IO](Status.Ok).withEntity(Json.obj("node" -> nodeJson(folderId, "資料", true, 1)).noSpaces))
          else if req.method == Method.GET && p == s"/api/files/$fileId/content" then
            IO.pure(Response[IO](Status.Ok).withEntity(sample))
          else if req.method == Method.PUT &&
            (p == s"/api/files/$fileId/content" || p == s"/api/files/$folderId/upload")
          then
            req.body.compile.to(Array).map(b =>
              Response[IO](Status.Ok).withEntity(nodeJson(fileId, "売上.xlsx", false, 4).noSpaces)
                .withHeaders(Header.Raw(org.typelevel.ci.CIString("x-len"), b.length.toString))
            )
          else IO.pure(Response[IO](Status.NotFound))
        }
      }
      linked = List(Linked(svc("skawau"), "tok", Nil, viaAgent = true))
      tools = new SheetTools(
        Workspace.forSession(tmp(), UUID.randomUUID()),
        linked,
        Some(new ServiceFiles(Client.fromHttpApp(app))),
        None
      )
      r <- tools.run("read_spreadsheet", j("""{"file":"skawau:/資料/売上.xlsx"}"""))
      _ = assert(r.out.text.contains("2\tりんご\t120"), r)
      e <- tools.run(
        "edit_spreadsheet",
        j("""{"file":"skawau:/資料/売上.xlsx","operations":[{"op":"append_rows","rows":[["梨",90]]}]}""")
      )
      n <- tools.run(
        "create_spreadsheet",
        j("""{"file":"skawau:/資料/新しい表.xlsx","sheets":[{"name":"a","rows":[[1]]}]}""")
      )
      other <- tools.run("read_spreadsheet", j("""{"file":"skiwi:/a.xlsx"}"""))
      log <- calls.get
    } yield {
      assert(!e.out.isError, e)
      assert(e.out.text.contains("版 4"), e)
      assertEquals(e.links.map(_.url), List(s"http://skawau.test/view/$fileId"))
      assert(log.contains(s"PUT /api/files/$fileId/content?version=3"), log)
      assert(!n.out.isError, n)
      assert(log.exists(_.startsWith(s"PUT /api/files/$folderId/upload?")), log)
      assert(log.exists(l => l.contains("conflict=fail")), log)
      assertEquals(
        tools.approval("edit_spreadsheet", j("""{"file":"skawau:/資料/売上.xlsx"}""")).map(_._2),
        Some(true)
      )
      assert(tools.approval("create_spreadsheet", j("""{"file":"skawau:/資料/x.xlsx"}""")).isDefined)
      assert(other.out.text.contains("扱えません"), other)
      assertEquals(tools.definitions.map(_._1).contains("share_file"), false)
    }
  }
}
