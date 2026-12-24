package skakapo.agent

import cats.effect.*
import cats.syntax.all.*
import io.circe.{ACursor, Json}
import io.circe.syntax.*
import skakapo.core.JsonSchema
import skakapo.shared.{AttachmentRule, LinkDto}

import java.nio.file.{Files, Path}

/**
 * 表計算のファイル（xlsx・xls）を読み書きするツールと、作ったファイルを利用者に渡すツール.
 * ファイルは、作業場所のパス（/workspace/…. 会話の添付は /workspace/attachments/…）か、
 * 連携したファイルのサービスのもの（skawau:/資料/表.xlsx・skawau:<ID>）で指定する.
 * 中身（バイト列）はエージェントに渡さず、skakapo の中で読み書きする（エージェントに見せるのは表にした文だけ）.
 * saveOutput: ファイルを会話に結び付けて保存し、ダウンロードの URL を返す（なければ share_file を出さない）.
 */
final class SheetTools(ws: Workspace,
                       linked: List[Linked],
                       files: Option[ServiceFiles],
                       saveOutput: Option[(String, String, Array[Byte]) => IO[String]]) {

  private val services: List[Linked] =
    files.fold(Nil)(_ => linked.filter(l => ServiceFiles.Keys.contains(l.service.key)))

  private enum Target {
    case Local(path: Path)
    case Remote(l: Linked, ref: String)
  }

  /** 読んだファイル（どこから読んだかも持つ. 書き戻すときに使う）. */
  private final case class Loaded(bytes: Array[Byte],
                                  name: String,
                                  format: Sheets.Format,
                                  from: Target,
                                  node: Option[FileNode])

  private val where: String =
    "/workspace/… のパス（会話に添付したファイルは /workspace/attachments/ の下. 正確なパスは添付の案内にある）" +
      services.map(l => s"、または ${l.service.key}:/フォルダ/ファイル名・${l.service.key}:<ファイルの ID>（${l.service.name} のファイル）")
        .mkString

  private def target(ref: String): Either[String, Target] = {
    val s = ref.trim
    if s.isEmpty then Left("file を指定してください")
    else if s.startsWith(ws.Prefix) || !s.contains(':') then ws.resolve(s).map(Target.Local(_))
    else {
      val (k, rest) = s.span(_ != ':')
      services.find(_.service.key == k).map(l => Target.Remote(l, rest.drop(1).trim)).toRight(
        s"「$k:」のファイルは扱えません。$where で指定してください"
      )
    }
  }

  private def format(name: String): Either[String, Sheets.Format] =
    Sheets.formatOf(name).toRight(s"「$name」は表計算のファイル（.xlsx・.xls・.xlsm）ではありません")

  private def load(t: Target): IO[Either[String, Loaded]] = t match {
    case Target.Local(p) =>
      IO.blocking {
        val name = Option(p.getFileName).map(_.toString).getOrElse("")
        if !Files.isRegularFile(p) then Left(s"${ws.show(p)} はありません")
        else if Files.size(p) > Sheets.MaxBytes then
          Left(s"${ws.show(p)} は大きすぎます（${Sheets.MaxBytes / 1024 / 1024}MB まで）")
        else format(name).map(f => Loaded(Files.readAllBytes(p), name, f, t, None))
      }
    case Target.Remote(l, ref) =>
      files.fold(IO.pure(Left("ファイルのサービスを使えません")): IO[Either[String, Loaded]])(fs =>
        fs.resolve(l, ref).flatMap(_.flatTraverse(n =>
          format(n.name) match {
            case Left(e) => IO.pure(Left(e))
            case Right(f) => fs.download(l, n, Sheets.MaxBytes).map(_.map(b => Loaded(b, n.name, f, t, Some(n))))
          }
        ))
      )
  }

  private def same(a: Target, b: Target, node: Option[FileNode]): Boolean = (a, b) match {
    case (Target.Local(x), Target.Local(y)) => x == y
    case (Target.Remote(l1, r1), Target.Remote(l2, r2)) =>
      l1.service.key == l2.service.key && (r1 == r2 || node.exists(_.id == r2.trim))
    case _ => false
  }

  /**
   * 書き出す. 読んだファイルと同じ場所なら上書きする（skawau は読んだときの版を付けて新しい版にする）.
   * 別の場所なら新しく置く（同じ名前があれば overwrite のときだけ置き換える）. 結果の文と、画面に残すリンクを返す.
   */
  private def save(dest: Target,
                   bytes: Array[Byte],
                   fmt: Sheets.Format,
                   overwrite: Boolean,
                   src: Option[Loaded]): IO[Either[String, (String, List[LinkDto])]] =
    dest match {
      case Target.Local(p) =>
        IO.blocking {
          val isSrc = src.exists(s => same(s.from, dest, s.node))
          if Files.isDirectory(p) then Left(s"${ws.show(p)} はディレクトリです")
          else if Files.exists(p) && !isSrc && !overwrite then
            Left(s"${ws.show(p)} はすでにあります（置き換えるなら overwrite: true）")
          else {
            Option(p.getParent).foreach(Files.createDirectories(_))
            Files.write(p, bytes)
            Right((s"${ws.show(p)} に保存しました（${AttachmentRule.size(bytes.length.toLong)}）", Nil))
          }
        }
      case Target.Remote(l, ref) =>
        val fs = files.get
        def done(n: FileNode) =
          (
            s"${l.service.name} の「${n.name}」に保存しました（版 ${n.version}） id=${n.id} ${fs.viewUrl(l, n)}",
            List(LinkDto(s"${n.name}（${l.service.name}）", fs.viewUrl(l, n)))
          )
        src.flatMap(s => s.node.filter(_ => same(s.from, dest, s.node))) match {
          case Some(n) => fs.replace(l, n, bytes, fmt.contentType).map(_.map(done))
          case None =>
            val path = ref.trim
            val i = path.lastIndexOf('/')
            if !path.startsWith("/") || i < 0 || i == path.length - 1 then
              IO.pure(Left(s"${l.service.key}: の保存先は、/フォルダ/ファイル名.xlsx のようにパスで書いてください"))
            else
              fs.resolve(l, if i == 0 then "/" else path.take(i)).flatMap(_.flatTraverse(folder =>
                fs.upload(l, folder, path.drop(i + 1), bytes, fmt.contentType, overwrite).map(_.map(done))
              ))
        }
    }

  private def opsArg(a: ACursor, k: String): Either[String, List[Json]] =
    a.downField(k).focus match {
      case None => Right(Nil)
      case Some(j) => j.asArray.map(_.toList).toRight(s"$k は操作の配列にしてください")
    }

  // ---------------------------------------------------------------- 定義

  import JsonSchema.{str, obj as schema}

  private val opsHelp: String =
    List(
      "操作の配列（上から順に行い、1 つでも失敗したら何も保存しない）。どれも sheet（シート名. 省くと最初のシート）を付けられる。",
      "{op:set, cell:B3, values:[[1,2],[3,4]]}（B3 から右下へ書く. 1 つなら value:1）",
      "{op:append_rows, rows:[[…],[…]], column?:A}（最後の行の下に足す）",
      "{op:insert_rows, row:5, count:2}（5 行目の前に入れる）・{op:delete_rows, rows:\"5:6\"}・{op:clear, range:A2:D9}",
      "{op:style, range:A1:D1, fill:\"#FFFF00\"（null で塗りつぶしを外す）, font_color, bold, italic, underline, strike, font_size, font_name, " +
        "number_format（例 #,##0・yyyy/m/d・0.0%）, align:left|center|right, valign:top|center|bottom, wrap, border:thin|medium|thick|dashed|dotted|double|none, border_color}",
      "{op:column_width, columns:\"A:C\", width:20}（文字数）・{op:row_height, rows:\"1\", height:30}（ポイント）",
      "{op:merge, range:A1:D1}・{op:unmerge, range:A1:D1}・{op:freeze, cell:A2}（cell を省くと外す）・{op:auto_filter, range:A1:F100}",
      "{op:add_sheet, name, position?}・{op:rename_sheet, sheet, name}・{op:delete_sheet, sheet}",
      "値: 数・真偽・文字・null（空にする）。= で始まる文字は数式（例 \"=SUM(B2:B9)\"）。日付は {\"date\":\"2026-12-16\"}。色は #RRGGBB か yellow などの名前。"
    ).mkString("\n")

  private val opsSchema: Json =
    Json.obj("type" -> "array".asJson, "items" -> Json.obj("type" -> "object".asJson), "description" -> opsHelp.asJson)

  /** (名前, 説明, 入力の定義, 書き込みか). */
  val definitions: List[(String, String, Json, Boolean)] =
    List(
      (
        "read_spreadsheet",
        "表計算のファイル（xlsx・xls・xlsm）を読む。シートの一覧と、範囲のセルを表（タブ区切り. 先頭は行の番号）で返す。" +
          "数式とその計算結果、styles: true なら背景色・文字の書式・結合・列の幅も返す。",
        schema(
          List("file"),
          "file" -> str(where),
          "sheet" -> str("シート名（省くと最初のシート）"),
          "range" -> str("範囲（A1:H200・A:C・2:50. 省くと使っている範囲）"),
          "styles" -> JsonSchema.bool("書式も返す"),
          "max_cells" -> JsonSchema.int(s"返すセルの数（既定 ${Sheets.DefaultCells}・${Sheets.MaxCells} まで）")
        ),
        false
      ),
      (
        "edit_spreadsheet",
        "表計算のファイル（xlsx・xls）を書き換える（値・数式・行の追加と削除・背景色や文字の書式・列の幅・結合・シート）。" +
          "元のファイルに保存する（skawau のファイルは新しい版になり、以前の版も残る）。save_as を付けると別のファイルに保存する。",
        schema(
          List("file", "operations"),
          "file" -> str(where),
          "operations" -> opsSchema,
          "save_as" -> str("別のファイルに保存するときの保存先（同じ形式. " + where + "）"),
          "overwrite" -> JsonSchema.bool("save_as にすでにファイルがあれば置き換える（既定 false）")
        ),
        true
      ),
      (
        "create_spreadsheet",
        "新しい表計算のファイル（拡張子で xlsx か xls）を作る。sheets でシートと行を入れ、operations で書式などを整えられる。",
        schema(
          List("file"),
          "file" -> str("保存先（" + where + "）"),
          "sheets" -> Json.obj(
            "type" -> "array".asJson,
            "items" -> Json.obj("type" -> "object".asJson),
            "description" ->
              "シートの配列 [{name:\"売上\", rows:[[\"日付\",\"金額\"],[{\"date\":\"2026-12-01\"},1200]]}]（省くと空の Sheet1）".asJson
          ),
          "operations" -> opsSchema,
          "overwrite" -> JsonSchema.bool("すでにファイルがあれば置き換える（既定 false）")
        ),
        true
      )
    ) ++ saveOutput.map(_ =>
      (
        "share_file",
        "作業場所のファイル（/workspace/…）を、利用者が画面からダウンロードできるようにし、会話の「作ったもの」にリンクを残す" +
          s"（${AttachmentRule.mb(AttachmentRule.MaxBytes.toLong)} まで）。作ったり直したりしたファイルを渡すときに呼ぶ。",
        schema(
          List("path"),
          "path" -> str("例: /workspace/attachments/売上.xlsx"),
          "name" -> str("ダウンロードするときのファイル名（省くと元の名前）")
        ),
        false
      )
    ).toList

  val names: Set[String] = definitions.map(_._1).toSet

  // ---------------------------------------------------------------- 承認

  /** 書き込み先がファイルのサービスなら、承認の理由と、エージェント専用アカウントで書くか. 作業場所の中だけなら承認は要らない. */
  def approval(name: String, input: Json): Option[(String, Boolean)] = {
    val a = input.hcursor
    def remote(k: String): Option[(Linked, String)] =
      a.get[String](k).toOption.flatMap(r => target(r).toOption).collect { case Target.Remote(l, ref) => (l, ref) }
    name match {
      case "edit_spreadsheet" =>
        remote("save_as").map((l, r) => (s"${l.service.name} に「$r」を保存します", l.viaAgent)).orElse(
          if a.get[String]("save_as").toOption.exists(_.trim.nonEmpty) then None
          else remote("file").map((l, r) => (s"${l.service.name} のファイル「$r」を書き換えます（新しい版になります）", l.viaAgent))
        )
      case "create_spreadsheet" => remote("file").map((l, r) => (s"${l.service.name} に「$r」を作ります", l.viaAgent))
      case _ => None
    }
  }

  // ---------------------------------------------------------------- 実行

  private def err(e: String) = ToolOutcome(Out.err(e))

  def run(name: String, input: Json): IO[ToolOutcome] = {
    val a = input.hcursor
    name match {
      case "read_spreadsheet" =>
        IO.pure(target(a.get[String]("file").getOrElse(""))).flatMap(_.fold(
          e => IO.pure(err(e)),
          t =>
            load(t).flatMap(_.fold(
              e => IO.pure(err(e)),
              f =>
                IO.blocking(Sheets.guarded(Sheets.read(
                  f.bytes,
                  a.get[String]("sheet").toOption,
                  a.get[String]("range").toOption,
                  a.get[Boolean]("styles").getOrElse(false),
                  a.get[Int]("max_cells").getOrElse(Sheets.DefaultCells)
                ))).map(_.fold(err, s => ToolOutcome(Out(s"# ファイル: ${f.name}\n$s"))))
            ))
        ))
      case "edit_spreadsheet" =>
        val saveAs = a.get[String]("save_as").toOption.map(_.trim).filter(_.nonEmpty)
        (
          target(a.get[String]("file").getOrElse("")),
          opsArg(a, "operations").flatMap(os => Either.cond(os.nonEmpty, os, "operations に操作を 1 つ以上入れてください")),
          saveAs.fold(Right(None): Either[String, Option[Target]])(s => target(s).map(Some(_)))
        ) match {
          case (Right(t), Right(os), Right(dest)) =>
            load(t).flatMap(_.fold(
              e => IO.pure(err(e)),
              f =>
                if !f.format.writable then IO.pure(err("マクロを含むファイル（xlsm）は、読むだけにしています"))
                else if saveAs.exists(s => !Sheets.formatOf(s).contains(f.format)) then
                  IO.pure(err(s"save_as は元と同じ形式（.${f.format.ext}）にしてください（形式を変えて保存することはできません）"))
                else
                  IO.blocking(Sheets.guarded(Sheets.edit(f.bytes, os))).flatMap(_.fold(
                    e => IO.pure(err(e)),
                    (bytes, done) =>
                      save(
                        dest.getOrElse(f.from),
                        bytes,
                        f.format,
                        a.get[Boolean]("overwrite").getOrElse(false),
                        Some(f)
                      )
                        .map(_.fold(
                          err,
                          (m, links) => ToolOutcome(Out((m :: done.map("- " + _)).mkString("\n")), links)
                        ))
                  ))
            ))
          case (t, os, dest) => IO.pure(err(List(t, os, dest).collect { case Left(e) => e }.mkString("。")))
        }
      case "create_spreadsheet" =>
        val file = a.get[String]("file").getOrElse("")
        val sheets: Either[String, List[(String, List[List[Json]])]] =
          a.downField("sheets").focus.fold(Right(Nil): Either[String, List[Json]])(j =>
            j.asArray.map(_.toList).toRight("sheets はシートの配列にしてください")
          ).flatMap(_.foldLeft(Right(Nil): Either[String, List[(String, List[List[Json]])]]) { (acc, s) =>
            acc.flatMap { done =>
              val c = s.hcursor
              c.get[String]("name").toOption.map(_.trim).filter(_.nonEmpty).toRight("sheets のそれぞれに name を入れてください")
                .map(n =>
                  done :+
                    (n -> c.downField("rows").focus.flatMap(_.asArray).toList.flatten.map(r =>
                      r.asArray.map(_.toList).getOrElse(List(r))
                    ))
                )
            }
          })
        (target(file), format(file), sheets, opsArg(a, "operations")) match {
          case (Right(t), Right(fmt), Right(ss), Right(os)) =>
            IO.blocking(Sheets.guarded(Sheets.create(fmt, ss, os))).flatMap(_.fold(
              e => IO.pure(err(e)),
              (bytes, done) =>
                save(t, bytes, fmt, a.get[Boolean]("overwrite").getOrElse(false), None)
                  .map(_.fold(err, (m, links) => ToolOutcome(Out((m :: done.map("- " + _)).mkString("\n")), links)))
            ))
          case (t, f, ss, os) => IO.pure(err(List(t, f, ss, os).collect { case Left(e) => e }.mkString("。")))
        }
      case "share_file" =>
        (saveOutput, ws.resolve(a.get[String]("path").getOrElse(""))) match {
          case (None, _) => IO.pure(err("ファイルを渡す仕組みを使えません"))
          case (_, Left(e)) => IO.pure(err(e))
          case (Some(put), Right(p)) =>
            IO.blocking {
              if !Files.isRegularFile(p) then Left(s"${ws.show(p)} はありません")
              else if Files.size(p) > AttachmentRule.MaxBytes then
                Left(s"${ws.show(p)} は大きすぎます（${AttachmentRule.mb(AttachmentRule.MaxBytes.toLong)} まで）")
              else Right(Files.readAllBytes(p))
            }.flatMap(_.fold(
              e => IO.pure(err(e)),
              bytes => {
                val n = Sheets.safeName(
                  a.get[String]("name").toOption.map(_.trim).filter(_.nonEmpty).getOrElse(p.getFileName.toString)
                )
                put(n, SheetTools.contentType(n), bytes).map(url =>
                  ToolOutcome(Out(s"「$n」をダウンロードできるようにしました: $url"), List(LinkDto(s"$n（ダウンロード）", url)))
                )
              }
            ))
        }
      case other => IO.pure(err(s"ツール「$other」はありません"))
    }
  }
}

object SheetTools {

  /** ダウンロードさせるファイルの種類（表計算のほかは、よく使うものだけ）. */
  def contentType(name: String): String =
    Sheets.formatOf(name).map(_.contentType).getOrElse {
      val n = name.toLowerCase
      if n.endsWith(".csv") then "text/csv"
      else if n.endsWith(".txt") || n.endsWith(".md") then "text/plain"
      else if n.endsWith(".pdf") then "application/pdf"
      else if n.endsWith(".json") then "application/json"
      else if n.endsWith(".docx") then "application/vnd.openxmlformats-officedocument.wordprocessingml.document"
      else if n.endsWith(".pptx") then "application/vnd.openxmlformats-officedocument.presentationml.presentation"
      else if n.endsWith(".zip") then "application/zip"
      else "application/octet-stream"
    }
}
