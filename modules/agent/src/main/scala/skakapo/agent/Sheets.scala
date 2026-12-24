package skakapo.agent

import io.circe.{ACursor, Json}
import org.apache.poi.hssf.usermodel.{HSSFFont, HSSFWorkbook}
import org.apache.poi.hssf.util.HSSFColor
import org.apache.poi.openxml4j.util.ZipSecureFile
import org.apache.poi.ss.SpreadsheetVersion
import org.apache.poi.ss.usermodel.*
import org.apache.poi.ss.util.{CellRangeAddress, CellReference}
import org.apache.poi.xssf.usermodel.{XSSFCellStyle, XSSFColor, XSSFFont, XSSFWorkbook}

import java.io.{ByteArrayInputStream, ByteArrayOutputStream}
import java.time.{LocalDate, LocalDateTime}
import scala.collection.mutable
import scala.jdk.CollectionConverters.*
import scala.util.control.NonFatal

/**
 * 表計算のファイル（Excel の .xlsx・.xls. .xlsm は読むだけ）の読み書き（Apache POI）.
 *  - read: シートの一覧と、範囲のセル（値・数式・書式）を文にする
 *  - edit: 決まった操作（セルに書く・行を足す・消す・シートを足す・背景色や文字の書式など）をまとめて行い、新しい中身を返す
 *  - create: 見出しと行から、新しいファイルを作る（作ったあとに edit の操作も行える）
 * 中身をすべてメモリに展開するので、大きさ・セルの数・操作の数に上限を置き、同時に動かす数も絞る（guarded）.
 * zip の展開は、1 つの部品の大きさと圧縮の比率に上限を置く（よく縮む XML で展開後のメモリを使い切らせない）.
 */
object Sheets {

  /** 扱うファイルの大きさの上限. */
  val MaxBytes: Int = 20 * 1024 * 1024

  /** read で返すセルの数（既定と上限）. */
  val DefaultCells = 2000
  val MaxCells = 10000

  /** 1 回の edit の操作の数と、書く・書式を変えるセルの数の上限. */
  val MaxOps = 1000
  val MaxTouched = 200_000

  /** read の書式の行の上限. */
  private val MaxStyleLines = 300

  ZipSecureFile.setMaxEntrySize(64L * 1024 * 1024)
  ZipSecureFile.setMinInflateRatio(0.01)

  enum Format(val ext: String, val contentType: String, val writable: Boolean) {
    case Xlsx extends Format("xlsx", "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet", true)
    case Xlsm extends Format("xlsm", "application/vnd.ms-excel.sheet.macroEnabled.12", false)
    case Xls extends Format("xls", "application/vnd.ms-excel", true)
  }

  def formatOf(name: String): Option[Format] = {
    val i = name.lastIndexOf('.')
    Option.when(i >= 0)(name.substring(i + 1).toLowerCase).flatMap(e => Format.values.find(_.ext == e))
  }

  /** 会話に添付した表計算のファイルを置く場所（作業場所の中）. */
  val AttachmentDir = "attachments"

  /** 添付のファイル名を、作業場所に置ける名前にする（パスの区切り・制御文字を除く）. */
  def safeName(name: String): String = {
    val base = name.split("[/\\\\]").lastOption.getOrElse("").filterNot(_ < ' ').trim
    val n = if base.isEmpty || base == "." || base == ".." then "file" else base
    if n.length <= 150 then n
    else {
      val ext = formatOf(n).fold("")(f => "." + f.ext)
      n.take(150 - ext.length) + ext
    }
  }

  /** 添付したファイルの、エージェントから見たパス. */
  /** 同じ名前のファイルを添付し直しても古いものと混ざらないよう、添付ごとのフォルダーに分ける. */
  def attachmentPath(id: java.util.UUID, name: String): String =
    s"/workspace/$AttachmentDir/${id.toString.take(8)}/${safeName(name)}"

  // ---------------------------------------------------------------- 共通

  private val gate = new java.util.concurrent.Semaphore(2)

  /** 同時に 2 つまで動かす（メモリに展開するため）. IO.blocking の中で呼ぶ. */
  def guarded[A](f: => A): A = {
    gate.acquire()
    try f
    finally gate.release()
  }

  private def withBook[A](bytes: Array[Byte])(f: Workbook => Either[String, A]): Either[String, A] =
    if bytes.length > MaxBytes then Left(s"ファイルが大きすぎます（${MaxBytes / 1024 / 1024}MB まで）")
    else
      (try Right(WorkbookFactory.create(new ByteArrayInputStream(bytes)))
      catch {
        case _: org.apache.poi.EncryptedDocumentException => Left("パスワードで保護されたファイルは開けません")
        case NonFatal(e) => Left(s"表計算のファイルとして開けませんでした（${e.getClass.getSimpleName}: ${msg(e)}）")
      }).flatMap { wb =>
        try f(wb)
        catch case NonFatal(e) => Left(s"処理に失敗しました（${e.getClass.getSimpleName}: ${msg(e)}）")
        finally wb.close()
      }

  private def msg(e: Throwable): String = Option(e.getMessage).getOrElse("").take(300)

  private def bytesOf(wb: Workbook): Array[Byte] = {
    val out = new ByteArrayOutputStream()
    wb.write(out)
    out.toByteArray
  }

  private def pick(wb: Workbook, name: Option[String]): Either[String, Sheet] =
    if wb.getNumberOfSheets == 0 then Left("シートがありません")
    else
      name.map(_.trim).filter(_.nonEmpty) match {
        case None => Right(wb.getSheetAt(0))
        case Some(n) =>
          Option(wb.getSheet(n)).toRight(
            s"シート「$n」はありません（あるのは ${(0 until wb.getNumberOfSheets).map(wb.getSheetName).mkString("・")}）"
          )
      }

  /** 範囲（A1:D20・B3・A:C・2:5）. */
  def parseRange(s: String, v: SpreadsheetVersion): Either[String, CellRangeAddress] =
    try {
      val t = s.trim.toUpperCase.replace("$", "")
      val r =
        if t.matches("[A-Z]+(:[A-Z]+)?") then {
          val p = t.split(':')
          new CellRangeAddress(
            0,
            v.getLastRowIndex,
            CellReference.convertColStringToIndex(p.head),
            CellReference.convertColStringToIndex(p.last)
          )
        } else if t.matches("[0-9]+(:[0-9]+)?") then {
          val p = t.split(':')
          new CellRangeAddress(p.head.toInt - 1, p.last.toInt - 1, 0, v.getLastColumnIndex)
        } else if t.matches("[A-Z]+[0-9]+") then {
          val c = new CellReference(t)
          new CellRangeAddress(c.getRow, c.getRow, c.getCol, c.getCol)
        } else if t.matches("[A-Z]+[0-9]+:[A-Z]+[0-9]+") then CellRangeAddress.valueOf(t)
        else throw new IllegalArgumentException(s)
      val ok = r.getFirstRow >= 0 && r.getFirstColumn >= 0 && r.getLastRow >= r.getFirstRow &&
        r.getLastColumn >= r.getFirstColumn && r.getLastRow <= v.getLastRowIndex &&
        r.getLastColumn <= v.getLastColumnIndex
      if ok then Right(r) else Left(s"範囲「$s」が正しくありません")
    } catch case NonFatal(_) => Left(s"範囲「$s」が読めません（A1:D20・B3・A:C・2:5 のように書いてください）")

  private def ref(r: Int, c: Int): String = new CellReference(r, c).formatAsString(false)
  private def rangeText(a: CellRangeAddress): String = a.formatAsString().replace("$", "")

  /** シートの、値か書式のあるセルの範囲（なければ None）. */
  private def used(sh: Sheet): Option[CellRangeAddress] = {
    val rows = sh.rowIterator().asScala.filter(_.getLastCellNum > 0).toList
    Option.when(rows.nonEmpty)(
      new CellRangeAddress(
        rows.map(_.getRowNum).min,
        rows.map(_.getRowNum).max,
        rows.map(r => math.max(0, r.getFirstCellNum.toInt)).min,
        rows.map(_.getLastCellNum - 1).max
      )
    )
  }

  // ---------------------------------------------------------------- 読む

  private val formatter = new DataFormatter()

  private def clean(s: String): String = s.replace("\t", " ").replace("\r\n", "↵").replace("\n", "↵").replace("\r", "↵")

  /** 表示される値（数式は保存されている計算結果）. */
  private def shown(c: Cell): String = c.getCellType match {
    case CellType.FORMULA =>
      try
        c.getCachedFormulaResultType match {
          case CellType.NUMERIC =>
            val st = c.getCellStyle
            formatter.formatRawCellContents(c.getNumericCellValue, st.getDataFormat, st.getDataFormatString)
          case CellType.STRING => c.getRichStringCellValue.getString
          case CellType.BOOLEAN => c.getBooleanCellValue.toString.toUpperCase
          case CellType.ERROR => FormulaError.forInt(c.getErrorCellValue).getString
          case _ => ""
        }
      catch case NonFatal(_) => ""
    case _ => formatter.formatCellValue(c)
  }

  /** ブックの概要（シートごとの名前と使っている範囲）. */
  private def overview(wb: Workbook): List[String] = (0 until wb.getNumberOfSheets).toList.map { i =>
    val sh = wb.getSheetAt(i)
    val hidden = if wb.isSheetHidden(i) || wb.isSheetVeryHidden(i) then "・非表示" else ""
    s"- ${sh.getSheetName}: ${used(sh).fold("（空）")(a => s"${rangeText(a)}（${a.getLastRow - a.getFirstRow + 1} 行）")}$hidden"
  }

  def read(bytes: Array[Byte],
           sheet: Option[String],
           range: Option[String],
           styles: Boolean,
           maxCells: Int = DefaultCells): Either[String, String] =
    withBook(bytes) { wb =>
      pick(wb, sheet).flatMap { sh =>
        val area0 = range.map(_.trim).filter(_.nonEmpty) match {
          case Some(r) => parseRange(r, wb.getSpreadsheetVersion).map(Some(_))
          case None => Right(used(sh))
        }
        area0.map { area =>
          val b = new StringBuilder
          b ++= s"# ブック（${wb.getNumberOfSheets} シート. ${if wb.isInstanceOf[HSSFWorkbook] then "xls" else "xlsx"}）\n"
          overview(wb).foreach(l => b ++= l + "\n")
          area match {
            case None => b ++= s"\n## ${sh.getSheetName}\n（値のあるセルはありません）\n"
            case Some(a0) =>
              // 指定が広すぎる（A:C など）ときは、使っている範囲に絞る
              val a = used(sh).fold(a0)(u =>
                new CellRangeAddress(
                  a0.getFirstRow,
                  math.min(a0.getLastRow, math.max(a0.getFirstRow, u.getLastRow)),
                  a0.getFirstColumn,
                  math.min(a0.getLastColumn, math.max(a0.getFirstColumn, u.getLastColumn))
                )
              )
              grid(wb, sh, a, styles, math.max(1, math.min(maxCells, MaxCells)), b)
          }
          b.result()
        }
      }
    }

  private def grid(wb: Workbook,
                   sh: Sheet,
                   a: CellRangeAddress,
                   styles: Boolean,
                   maxCells: Int,
                   b: StringBuilder): Unit = {
    val cols = math.min(a.getLastColumn - a.getFirstColumn + 1, maxCells)
    val lastCol = a.getFirstColumn + cols - 1
    val maxRows = math.max(1, maxCells / cols)
    val lastRow = math.min(a.getLastRow, a.getFirstRow + maxRows - 1)
    val shownArea = new CellRangeAddress(a.getFirstRow, lastRow, a.getFirstColumn, lastCol)
    b ++= s"\n## ${sh.getSheetName} ${rangeText(shownArea)}"
    if shownArea.getLastRow < a.getLastRow || lastCol < a.getLastColumn then
      b ++= s"（指定の ${rangeText(a)} のうち、ここまで. 続きは range で指定）"
    b ++= "\n空の行は省きます。改行は ↵ で表します。\n"
    b ++= ("行" :: (a.getFirstColumn to lastCol).map(CellReference.convertNumToColString).toList).mkString("\t") + "\n"
    val formulas = mutable.ListBuffer.empty[String]
    val looks = mutable.ListBuffer.empty[(Int, Int, String)]
    for (r <- a.getFirstRow to lastRow) {
      Option(sh.getRow(r)).foreach { row =>
        val vals = (a.getFirstColumn to lastCol).map { c =>
          Option(row.getCell(c)).fold("") { cell =>
            if cell.getCellType == CellType.FORMULA then
              formulas += s"- ${ref(r, c)}: =${cell.getCellFormula} → ${clean(shown(cell))}"
            if styles then describe(wb, cell.getCellStyle).foreach(d => looks += ((r, c, d)))
            clean(shown(cell))
          }
        }
        if vals.exists(_.nonEmpty) then b ++= ((r + 1).toString +: vals).mkString("\t") + "\n"
      }
    }
    if formulas.nonEmpty then {
      b ++= "\n数式（→ は保存されている計算結果）:\n"
      formulas.take(MaxStyleLines).foreach(l => b ++= l + "\n")
      if formulas.size > MaxStyleLines then b ++= s"…（ほか ${formulas.size - MaxStyleLines} 件）\n"
    }
    if styles then {
      val lines = groupLooks(looks.toList)
      b ++= "\n書式（標準と違うもの）:\n"
      if lines.isEmpty then b ++= "（なし）\n"
      lines.take(MaxStyleLines).foreach(l => b ++= l + "\n")
      if lines.size > MaxStyleLines then b ++= s"…（ほか ${lines.size - MaxStyleLines} 件）\n"
      // 結合は、値のない行にあっても分かるよう、シートのものをすべて返す
      val merged = sh.getMergedRegions.asScala.map(rangeText)
      if merged.nonEmpty then
        b ++= s"結合したセル: ${merged.take(50).mkString("・")}${
            if merged.size > 50 then s"…（ほか ${merged.size - 50} 件）" else ""
          }\n"
      Option(sh.getPaneInformation).filter(_.isFreezePane).foreach(p =>
        b ++= s"固定した枠: ${ref(p.getHorizontalSplitTopRow.toInt, p.getVerticalSplitLeftColumn.toInt)} より上と左\n"
      )
      val widths = (a.getFirstColumn to lastCol).filter(c => sh.getColumnWidth(c) != sh.getDefaultColumnWidth * 256)
        .map(c => s"${CellReference.convertNumToColString(c)}=${sh.getColumnWidth(c) / 256}")
      if widths.nonEmpty then b ++= s"列の幅（文字数）: ${widths.mkString("・")}\n"
    }
  }

  /** 同じ行で、同じ書式が続くセルを A1:D1 のようにまとめる. */
  private def groupLooks(xs: List[(Int, Int, String)]): List[String] =
    xs.foldLeft(List.empty[(Int, Int, Int, String)]) {
      case ((r0, c0, c1, d0) :: rest, (r, c, d)) if r == r0 && c == c1 + 1 && d == d0 => (r0, c0, c, d0) :: rest
      case (acc, (r, c, d)) => (r, c, c, d) :: acc
    }.reverse.map((r, c0, c1, d) => s"- ${if c0 == c1 then ref(r, c0) else s"${ref(r, c0)}:${ref(r, c1)}"}: $d")

  private def hex(c: Color): Option[String] = c match {
    case x: XSSFColor => Option(x.getRGBWithTint).orElse(Option(x.getRGB)).filter(_.length >= 3).map(a =>
        f"#${a(0) & 0xff}%02X${a(1) & 0xff}%02X${a(2) & 0xff}%02X"
      )
    case h: HSSFColor => Option(h.getTriplet).map(t => f"#${t(0)}%02X${t(1)}%02X${t(2)}%02X")
    case _ => None
  }

  private def fontColor(wb: Workbook, f: Font): Option[String] = (wb, f) match {
    case (_, x: XSSFFont) => Option(x.getXSSFColor).flatMap(hex)
    case (h: HSSFWorkbook, x: HSSFFont) => Option(x.getHSSFColor(h)).flatMap(hex)
    case _ => None
  }

  /** 標準と違う書式を、背景 #FFFF00・太字 のように書く. */
  private def describe(wb: Workbook, st: CellStyle): Option[String] = {
    val f = wb.getFontAt(st.getFontIndex)
    val base = wb.getFontAt(0)
    val parts = List(
      Option.when(st.getFillPattern != FillPatternType.NO_FILL)(
        s"背景 ${Option(st.getFillForegroundColorColor).flatMap(hex).getOrElse("色あり")}"
      ),
      fontColor(wb, f).filterNot(_ == "#000000").map(c => s"文字の色 $c"),
      Option.when(f.getBold)("太字"),
      Option.when(f.getItalic)("斜体"),
      Option.when(f.getUnderline != Font.U_NONE)("下線"),
      Option.when(f.getStrikeout)("取り消し線"),
      Option.when(f.getFontHeightInPoints != base.getFontHeightInPoints)(s"${f.getFontHeightInPoints}pt"),
      Option.when(f.getFontName != base.getFontName)(s"フォント ${f.getFontName}"),
      Option(st.getDataFormatString).filterNot(s => s == "General" || s.isEmpty).map(s => s"表示形式 $s"),
      Option.when(st.getAlignment != HorizontalAlignment.GENERAL)(s"横 ${st.getAlignment.toString.toLowerCase}"),
      Option.when(st.getWrapText)("折り返し"),
      Option.when(List(st.getBorderTop, st.getBorderBottom, st.getBorderLeft, st.getBorderRight).exists(_ !=
        BorderStyle.NONE))(
        "罫線"
      )
    ).flatten
    Option.when(parts.nonEmpty)(parts.mkString("・"))
  }

  // ---------------------------------------------------------------- 書く

  final case class Rgb(r: Int, g: Int, b: Int) {
    def text: String = f"#$r%02X$g%02X$b%02X"
  }

  private val named: Map[String, Rgb] = Map(
    "black" -> Rgb(0, 0, 0),
    "white" -> Rgb(255, 255, 255),
    "red" -> Rgb(255, 0, 0),
    "green" -> Rgb(0, 128, 0),
    "blue" -> Rgb(0, 0, 255),
    "yellow" -> Rgb(255, 255, 0),
    "orange" -> Rgb(255, 165, 0),
    "gray" -> Rgb(128, 128, 128),
    "grey" -> Rgb(128, 128, 128),
    "lightgray" -> Rgb(217, 217, 217),
    "lightyellow" -> Rgb(255, 242, 204),
    "lightgreen" -> Rgb(226, 239, 218),
    "lightblue" -> Rgb(221, 235, 247),
    "pink" -> Rgb(252, 228, 214)
  )

  def parseColor(s: String): Either[String, Rgb] = {
    val t = s.trim.toLowerCase.stripPrefix("#")
    named.get(t).toRight(()).orElse(
      Option.when(t.matches("[0-9a-f]{6}"))(
        Rgb(Integer.parseInt(t.take(2), 16), Integer.parseInt(t.slice(2, 4), 16), Integer.parseInt(t.drop(4), 16))
      ).toRight(())
    ).left.map(_ => s"色「$s」が読めません（#FFFF00 のような 16 進か、yellow などの名前で書いてください）")
  }

  /** 書式の変更（None は変えない. fill の Some(None) は塗りつぶしを外す）. */
  final case class StyleSpec(fill: Option[Option[Rgb]] = None,
                             fontColor: Option[Rgb] = None,
                             bold: Option[Boolean] = None,
                             italic: Option[Boolean] = None,
                             underline: Option[Boolean] = None,
                             strike: Option[Boolean] = None,
                             fontSize: Option[Double] = None,
                             fontName: Option[String] = None,
                             numberFormat: Option[String] = None,
                             align: Option[HorizontalAlignment] = None,
                             valign: Option[VerticalAlignment] = None,
                             wrap: Option[Boolean] = None,
                             border: Option[BorderStyle] = None,
                             borderColor: Option[Rgb] = None) {
    def touchesFont: Boolean =
      fontColor.isDefined || bold.isDefined || italic.isDefined || underline.isDefined || strike.isDefined ||
        fontSize.isDefined || fontName.isDefined
    def isEmpty: Boolean = this == StyleSpec()
  }

  private val aligns = Map(
    "left" -> HorizontalAlignment.LEFT,
    "center" -> HorizontalAlignment.CENTER,
    "right" -> HorizontalAlignment.RIGHT,
    "general" -> HorizontalAlignment.GENERAL
  )
  private val valigns =
    Map("top" -> VerticalAlignment.TOP, "center" -> VerticalAlignment.CENTER, "bottom" -> VerticalAlignment.BOTTOM)
  private val borders = Map(
    "none" -> BorderStyle.NONE,
    "thin" -> BorderStyle.THIN,
    "medium" -> BorderStyle.MEDIUM,
    "thick" -> BorderStyle.THICK,
    "dashed" -> BorderStyle.DASHED,
    "dotted" -> BorderStyle.DOTTED,
    "double" -> BorderStyle.DOUBLE
  )

  def parseStyle(a: ACursor): Either[String, StyleSpec] = {
    def color(k: String): Either[String, Option[Rgb]] =
      a.get[Option[String]](k).toOption.flatten.map(_.trim).filter(_.nonEmpty) match {
        case None => Right(None)
        case Some(s) => parseColor(s).map(Some(_))
      }
    def choice[A](k: String, m: Map[String, A]): Either[String, Option[A]] =
      a.get[String](k).toOption.map(_.trim.toLowerCase).filter(_.nonEmpty) match {
        case None => Right(None)
        case Some(s) => m.get(s).map(Some(_)).toRight(s"$k は ${m.keys.toList.sorted.mkString("・")} のどれかにしてください")
      }
    val fill: Either[String, Option[Option[Rgb]]] =
      a.downField("fill").focus match {
        case None => Right(None)
        case Some(j) if j.isNull || j.asString.exists(s => s.trim.equalsIgnoreCase("none") || s.trim.isEmpty) =>
          Right(Some(None))
        case Some(j) => j.asString.toRight("fill は色の文字列にしてください").flatMap(parseColor).map(c => Some(Some(c)))
      }
    for {
      f <- fill
      fc <- color("font_color")
      bc <- color("border_color")
      al <- choice("align", aligns)
      va <- choice("valign", valigns)
      bo <- choice("border", borders)
      size = a.get[Double]("font_size").toOption
      _ <- Either.cond(size.forall(s => s >= 1 && s <= 409), (), "font_size は 1〜409 にしてください")
    } yield StyleSpec(
      f,
      fc,
      a.get[Boolean]("bold").toOption,
      a.get[Boolean]("italic").toOption,
      a.get[Boolean]("underline").toOption,
      a.get[Boolean]("strike").toOption,
      size,
      a.get[String]("font_name").toOption.map(_.trim).filter(_.nonEmpty).map(_.take(100)),
      a.get[String]("number_format").toOption.filter(_.nonEmpty).map(_.take(200)),
      al,
      va,
      a.get[Boolean]("wrap").toOption,
      bo,
      bc
    )
  }

  /** 1 つのブックへの書き込み（書式は元の書式と変更の組ごとに 1 つだけ作る. xls は書式の数に上限があるため）. */
  private final class Writer(wb: Workbook) {
    private val styles = mutable.Map.empty[(Int, StyleSpec), CellStyle]
    private val fonts = mutable.Map.empty[(Int, StyleSpec), Font]
    private val dates = mutable.Map.empty[(Int, String), CellStyle]
    val notes: mutable.LinkedHashSet[String] = mutable.LinkedHashSet.empty
    private val ver = wb.getSpreadsheetVersion
    private var touched = 0L

    def count(n: Long): Either[String, Unit] = {
      touched += math.min(n, MaxTouched + 1L)
      Either.cond(n <= MaxTouched && touched <= MaxTouched, (), s"1 回に書く・書式を変えるセルは ${MaxTouched} 個までです")
    }

    private def xssf(c: Rgb): XSSFColor = new XSSFColor(Array(c.r.toByte, c.g.toByte, c.b.toByte), null)

    /** xls は使える色が決まっているので、近い色にする. */
    private def hssf(c: Rgb): Short = {
      val p = wb.asInstanceOf[HSSFWorkbook].getCustomPalette
      Option(p.findColor(c.r.toByte, c.g.toByte, c.b.toByte)).getOrElse {
        val s = p.findSimilarColor(c.r, c.g, c.b)
        val t = s.getTriplet
        notes += f"xls は使える色が決まっているため、${c.text} を近い色 #${t(0)}%02X${t(1)}%02X${t(2)}%02X にしました"
        s
      }.getIndex
    }

    private def font(old: Font, s: StyleSpec): Font =
      fonts.getOrElseUpdate(
        (old.getIndex, s), {
          val f = wb.createFont()
          f.setBold(s.bold.getOrElse(old.getBold))
          f.setItalic(s.italic.getOrElse(old.getItalic))
          f.setUnderline(s.underline.fold(old.getUnderline)(u => if u then Font.U_SINGLE else Font.U_NONE))
          f.setStrikeout(s.strike.getOrElse(old.getStrikeout))
          s.fontSize.fold(f.setFontHeight(old.getFontHeight))(p => f.setFontHeight((p * 20).round.toShort))
          f.setFontName(s.fontName.getOrElse(old.getFontName))
          f.setTypeOffset(old.getTypeOffset)
          f.setCharSet(old.getCharSet)
          (f, old, s.fontColor) match {
            case (x: XSSFFont, _, Some(c)) => x.setColor(xssf(c))
            case (x: XSSFFont, o: XSSFFont, None) => Option(o.getXSSFColor).foreach(x.setColor)
            case (_, _, Some(c)) => f.setColor(hssf(c))
            case _ => f.setColor(old.getColor)
          }
          f
        }
      )

    private def build(old: CellStyle, s: StyleSpec): CellStyle = {
      val ns = wb.createCellStyle()
      ns.cloneStyleFrom(old)
      s.fill.foreach {
        case None => ns.setFillPattern(FillPatternType.NO_FILL)
        case Some(c) =>
          ns.setFillPattern(FillPatternType.SOLID_FOREGROUND)
          ns match {
            case x: XSSFCellStyle => x.setFillForegroundColor(xssf(c))
            case _ => ns.setFillForegroundColor(hssf(c))
          }
      }
      if s.touchesFont then ns.setFont(font(wb.getFontAt(old.getFontIndex), s))
      s.numberFormat.foreach(f => ns.setDataFormat(wb.createDataFormat().getFormat(f)))
      s.align.foreach(ns.setAlignment)
      s.valign.foreach(ns.setVerticalAlignment)
      s.wrap.foreach(ns.setWrapText)
      s.border.foreach { b =>
        ns.setBorderTop(b)
        ns.setBorderBottom(b)
        ns.setBorderLeft(b)
        ns.setBorderRight(b)
      }
      s.borderColor.foreach(c =>
        ns match {
          case x: XSSFCellStyle =>
            val xc = xssf(c)
            x.setTopBorderColor(xc)
            x.setBottomBorderColor(xc)
            x.setLeftBorderColor(xc)
            x.setRightBorderColor(xc)
          case _ =>
            val i = hssf(c)
            ns.setTopBorderColor(i)
            ns.setBottomBorderColor(i)
            ns.setLeftBorderColor(i)
            ns.setRightBorderColor(i)
        }
      )
      ns
    }

    private def restyle(c: Cell, s: StyleSpec): Unit = {
      val old = c.getCellStyle
      c.setCellStyle(styles.getOrElseUpdate((old.getIndex.toInt, s), build(old, s)))
    }

    private def cellAt(sh: Sheet, r: Int, c: Int): Cell = {
      val row = Option(sh.getRow(r)).getOrElse(sh.createRow(r))
      Option(row.getCell(c)).getOrElse(row.createCell(c))
    }

    private def inBounds(r: Int, c: Int): Either[String, Unit] =
      Either.cond(
        r >= 0 && c >= 0 && r <= ver.getLastRowIndex && c <= ver.getLastColumnIndex,
        (),
        s"セルが表の大きさ（${ver.getMaxRows} 行・${ver.getMaxColumns} 列）を超えます"
      )

    /** 日付の値に、表示形式が標準のままなら日付の形式を付ける. */
    private def dateStyle(c: Cell, withTime: Boolean): Unit = {
      val old = c.getCellStyle
      if old.getDataFormatString == "General" then {
        val f = if withTime then "yyyy/m/d h:mm" else "yyyy/m/d"
        c.setCellStyle(dates.getOrElseUpdate(
          (old.getIndex.toInt, f), {
            val ns = wb.createCellStyle()
            ns.cloneStyleFrom(old)
            ns.setDataFormat(wb.createDataFormat().getFormat(f))
            ns
          }
        ))
      }
    }

    /** 値を書く（数・真偽・文字. = で始まる文字は数式. null は空にする. {"date": "2026-12-16"} は日付）. */
    def put(sh: Sheet, r: Int, c: Int, v: Json): Either[String, Unit] =
      inBounds(r, c).flatMap { _ =>
        val cell = cellAt(sh, r, c)
        if v.isNull then Right(cell.setBlank())
        else if v.isBoolean then Right(cell.setCellValue(v.asBoolean.contains(true)))
        else if v.isNumber then Right(cell.setCellValue(v.asNumber.map(_.toDouble).getOrElse(0.0)))
        else
          v.asString match {
            case Some(s) if s.startsWith("=") && s.length > 1 =>
              try Right(cell.setCellFormula(s.drop(1)))
              catch case NonFatal(e) => Left(s"${ref(r, c)} の数式「$s」が正しくありません（${msg(e)}）")
            case Some(s) => Right(cell.setCellValue(s))
            case None =>
              v.hcursor.get[String]("date").toOption.map(_.trim) match {
                case Some(d) =>
                  try {
                    if d.length <= 10 then {
                      cell.setCellValue(LocalDate.parse(d))
                      dateStyle(cell, withTime = false)
                    } else {
                      cell.setCellValue(LocalDateTime.parse(d.replace(' ', 'T')))
                      dateStyle(cell, withTime = true)
                    }
                    Right(())
                  } catch case NonFatal(_) => Left(s"${ref(r, c)} の日付「$d」が読めません（2026-12-16 か 2026-12-16T09:30 の形）")
                case None => Left(s"${ref(r, c)} に書く値は、数・真偽・文字・null・{\"date\": \"2026-12-16\"} のどれかにしてください")
              }
          }
      }

    def block(sh: Sheet, r0: Int, c0: Int, rows: List[List[Json]]): Either[String, Unit] =
      count(rows.map(_.size.toLong).sum).flatMap(_ =>
        rows.zipWithIndex.foldLeft(Right(()): Either[String, Unit]) { case (acc, (row, i)) =>
          row.zipWithIndex.foldLeft(acc) { case (acc2, (v, j)) => acc2.flatMap(_ => put(sh, r0 + i, c0 + j, v)) }
        }
      )

    def style(sh: Sheet, a: CellRangeAddress, s: StyleSpec): Either[String, Unit] =
      if s.isEmpty then Left("style に変える書式（fill・font_color・bold など）を 1 つ以上指定してください")
      else
        count(cells(a)).map(_ =>
          for (r <- a.getFirstRow to a.getLastRow; c <- a.getFirstColumn to a.getLastColumn)
            restyle(cellAt(sh, r, c), s)
        )

    def clear(sh: Sheet, a: CellRangeAddress): Either[String, Unit] =
      count(cells(a)).map(_ =>
        for (
          r <- a.getFirstRow to a.getLastRow; row <- Option(sh.getRow(r)).toList;
          c <- a.getFirstColumn to a.getLastColumn
        )
          Option(row.getCell(c)).foreach(_.setBlank())
      )
  }

  /** 範囲のセルの数（POI の getNumberOfCells は Int の掛け算で、シート全体だと桁あふれして 0 になる）. */
  private def cells(a: CellRangeAddress): Long =
    (a.getLastRow - a.getFirstRow + 1L) * (a.getLastColumn - a.getFirstColumn + 1L)

  /** 列の指定（B・A:C）を、列の番号の範囲にする. */
  private def columns(s: String): Either[String, Range] = {
    val t = s.trim.toUpperCase
    if !t.matches("[A-Z]{1,3}(:[A-Z]{1,3})?") then Left(s"列「$s」が読めません（B・A:C のように書いてください）")
    else {
      val p = t.split(':')
      val (a, b) = (CellReference.convertColStringToIndex(p.head), CellReference.convertColStringToIndex(p.last))
      Either.cond(a <= b, a to b, s"列「$s」が正しくありません")
    }
  }

  /** 行の指定（3・2:5. 1 から数える）を、行の番号（0 から）の範囲にする. */
  private def rowsOf(s: String, v: SpreadsheetVersion): Either[String, Range] = {
    val t = s.trim
    if !t.matches("[0-9]+(:[0-9]+)?") then Left(s"行「$s」が読めません（3・2:5 のように書いてください）")
    else {
      val p = t.split(':').toList.map(_.toIntOption.filter(n => n >= 1 && n <= v.getLastRowIndex + 1))
      (p.head, p.last) match {
        case (Some(from), Some(to)) if from <= to => Right((from - 1) to (to - 1))
        case _ => Left(s"行「$s」が正しくありません")
      }
    }
  }

  private def rowsArg(a: ACursor, k: String): Either[String, List[List[Json]]] =
    a.downField(k).focus.flatMap(_.asArray).map(_.toList.map(r => r.asArray.map(_.toList).getOrElse(List(r))))
      .toRight(s"$k は行の配列（[[\"見出し\", 1], [\"…\", 2]]）にしてください")

  /** 操作を 1 つ行い、行ったことを返す. */
  private def applyOp(wb: Workbook, w: Writer, op: Json): Either[String, String] = {
    val a = op.hcursor
    val ver = wb.getSpreadsheetVersion
    def sheet: Either[String, Sheet] = pick(wb, a.get[String]("sheet").toOption)
    def need(k: String): Either[String, String] =
      a.get[String](k).toOption.map(_.trim).filter(_.nonEmpty).toRight(s"$k を指定してください")
    def range: Either[String, CellRangeAddress] = need("range").flatMap(parseRange(_, ver))
    def at(sh: Sheet): String = s"「${sh.getSheetName}」"
    a.get[String]("op").toOption.map(_.trim).getOrElse("") match {
      case "set" =>
        for {
          sh <- sheet
          c <- need("cell").flatMap(parseRange(_, ver))
          rows <- a.downField("value").focus match {
            case Some(v) => Right(List(List(v)))
            case None => rowsArg(a, "values")
          }
          _ <- w.block(sh, c.getFirstRow, c.getFirstColumn, rows)
        } yield s"${at(sh)}の ${ref(c.getFirstRow, c.getFirstColumn)} から ${rows.size} 行 × ${rows.map(_.size).maxOption.getOrElse(0)} 列に書きました"
      case "append_rows" =>
        for {
          sh <- sheet
          rows <- rowsArg(a, "rows")
          col <- a.get[String]("column").toOption.fold(Right(0): Either[String, Int])(c => columns(c).map(_.head))
          start = if sh.getPhysicalNumberOfRows == 0 then 0 else sh.getLastRowNum + 1
          _ <- w.block(sh, start, col, rows)
        } yield s"${at(sh)}の ${start + 1} 行目から ${rows.size} 行を足しました"
      case "insert_rows" =>
        for {
          sh <- sheet
          r <- a.get[Int]("row").toOption.filter(_ >= 1).toRight("row（1 から数える行の番号）を指定してください")
          n = a.get[Int]("count").toOption.getOrElse(1)
          _ <- Either.cond(n >= 1 && n <= 10000, (), "count は 1〜10000 にしてください")
          _ <- Either.cond(sh.getLastRowNum + n <= ver.getLastRowIndex, (), "行を足すと、表の大きさを超えます")
        } yield {
          if r - 1 <= sh.getLastRowNum then sh.shiftRows(r - 1, sh.getLastRowNum, n, true, false)
          s"${at(sh)}の $r 行目の前に $n 行を入れました"
        }
      case "delete_rows" =>
        for {
          sh <- sheet
          rs <- need("rows").flatMap(rowsOf(_, ver))
        } yield {
          (rs.head to math.min(rs.last, sh.getLastRowNum)).foreach(i => Option(sh.getRow(i)).foreach(sh.removeRow))
          // 消した行と重なる結合は外す
          sh.getMergedRegions.asScala.zipWithIndex.filter((m, _) => m.getFirstRow <= rs.last && m.getLastRow >= rs.head)
            .map(_._2).sorted.reverse.foreach(sh.removeMergedRegion)
          if rs.last < sh.getLastRowNum then sh.shiftRows(rs.last + 1, sh.getLastRowNum, -rs.size, true, false)
          s"${at(sh)}の ${rs.head + 1}〜${rs.last + 1} 行目を消しました"
        }
      case "clear" => for { sh <- sheet; r <- range; _ <- w.clear(sh, r) } yield s"${at(sh)}の ${rangeText(r)} を空にしました"
      case "style" =>
        for {
          sh <- sheet
          r <- range
          s <- parseStyle(a)
          _ <- w.style(sh, r, s)
        } yield s"${at(sh)}の ${rangeText(r)} の書式を変えました"
      case "column_width" =>
        for {
          sh <- sheet
          cs <- need("columns").flatMap(columns)
          wd <- a.get[Double]("width").toOption.filter(x => x > 0 && x <= 255).toRight("width（文字数. 255 まで）を指定してください")
        } yield {
          cs.foreach(c => sh.setColumnWidth(c, (wd * 256).toInt))
          s"${at(sh)}の ${need("columns").getOrElse("")} 列の幅を $wd 文字にしました"
        }
      case "row_height" =>
        for {
          sh <- sheet
          rs <- need("rows").flatMap(rowsOf(_, ver))
          h <- a.get[Double]("height").toOption.filter(x => x > 0 && x <= 409).toRight("height（ポイント. 409 まで）を指定してください")
          _ <- w.count(rs.size.toLong)
        } yield {
          rs.foreach(i => Option(sh.getRow(i)).getOrElse(sh.createRow(i)).setHeightInPoints(h.toFloat))
          s"${at(sh)}の ${rs.head + 1}〜${rs.last + 1} 行目の高さを ${h}pt にしました"
        }
      case "merge" =>
        for {
          sh <- sheet
          r <- range
          _ <- Either.cond(cells(r) >= 2, (), "結合するには 2 つ以上のセルの範囲を指定してください")
          _ <- (try Right(sh.addMergedRegion(r))
          catch case NonFatal(e) => Left(s"${rangeText(r)} を結合できません（${msg(e)}）"))
        } yield s"${at(sh)}の ${rangeText(r)} を結合しました"
      case "unmerge" =>
        for {
          sh <- sheet
          r <- range
          idx = sh.getMergedRegions.asScala.zipWithIndex.collect { case (m, i) if m.intersects(r) => i }.toList
          _ <- Either.cond(idx.nonEmpty, (), s"${rangeText(r)} に結合したセルはありません")
        } yield {
          idx.sorted.reverse.foreach(sh.removeMergedRegion)
          s"${at(sh)}の ${rangeText(r)} の結合を外しました"
        }
      case "freeze" =>
        for {
          sh <- sheet
          c <- a.get[String]("cell").toOption.map(_.trim).filter(_.nonEmpty) match {
            case None => Right(None)
            case Some(x) => parseRange(x, ver).map(Some(_))
          }
        } yield c match {
          case None =>
            sh.createFreezePane(0, 0)
            s"${at(sh)}の枠の固定を外しました"
          case Some(x) =>
            sh.createFreezePane(x.getFirstColumn, x.getFirstRow)
            s"${at(sh)}の ${ref(x.getFirstRow, x.getFirstColumn)} より上と左を固定しました"
        }
      case "auto_filter" =>
        for { sh <- sheet; r <- range } yield {
          sh.setAutoFilter(r)
          s"${at(sh)}の ${rangeText(r)} にフィルターを付けました"
        }
      case "add_sheet" =>
        for {
          n <- need("name")
          _ <- Either.cond(Option(wb.getSheet(n)).isEmpty, (), s"シート「$n」はすでにあります")
          sh <- (try Right(wb.createSheet(n))
          catch case NonFatal(e) => Left(s"シート「$n」を作れません（${msg(e)}）"))
        } yield {
          a.get[Int]("position").toOption.filter(p => p >= 1 && p <= wb.getNumberOfSheets).foreach(p =>
            wb.setSheetOrder(n, p - 1)
          )
          s"シート「${sh.getSheetName}」を足しました"
        }
      case "rename_sheet" =>
        for {
          sh <- sheet
          n <- need("name")
          _ <- Either.cond(Option(wb.getSheet(n)).isEmpty, (), s"シート「$n」はすでにあります")
          old = sh.getSheetName
          _ <- (try Right(wb.setSheetName(wb.getSheetIndex(sh), n))
          catch case NonFatal(e) => Left(s"シートの名前を「$n」にできません（${msg(e)}）"))
        } yield s"シート「$old」を「$n」にしました"
      case "delete_sheet" =>
        for {
          sh <- sheet
          _ <- Either.cond(wb.getNumberOfSheets > 1, (), "最後の 1 つのシートは消せません")
          _ <- Either.cond(a.get[String]("sheet").toOption.exists(_.trim.nonEmpty), (), "消すシートを sheet で指定してください")
        } yield {
          val n = sh.getSheetName
          wb.removeSheetAt(wb.getSheetIndex(sh))
          s"シート「$n」を消しました"
        }
      case "" => Left("op を指定してください")
      case other => Left(s"op「$other」はありません")
    }
  }

  private def ops(operations: List[Json]): Either[String, List[Json]] =
    Either.cond(
      operations.size <= MaxOps,
      operations,
      s"操作は 1 回に $MaxOps 個までです"
    )

  /** 操作をすべて行い、計算し直しの印を付けて書き出す. 途中で失敗したら、何も書き出さない. */
  private def run(wb: Workbook, operations: List[Json]): Either[String, (Array[Byte], List[String])] = {
    val w = new Writer(wb)
    operations.zipWithIndex.foldLeft(Right(Nil): Either[String, List[String]]) { case (acc, (op, i)) =>
      acc.flatMap(done =>
        applyOp(wb, w, op).map(_ :: done).left.map(e => s"${i + 1} 番目の操作で止めました（ここまでの変更も保存していません）: $e")
      )
    }.map { done =>
      wb.setForceFormulaRecalculation(true)
      // 数式の計算結果を入れ直す（外部の参照・使えない関数があれば、Excel で開いたときの計算に任せる）
      try wb.getCreationHelper.createFormulaEvaluator().evaluateAll()
      catch case NonFatal(_) => ()
      (bytesOf(wb), done.reverse ++ w.notes.toList)
    }
  }

  def edit(bytes: Array[Byte], operations: List[Json]): Either[String, (Array[Byte], List[String])] =
    ops(operations).flatMap(os =>
      withBook(bytes)(wb =>
        if wb.isInstanceOf[XSSFWorkbook] && wb.asInstanceOf[XSSFWorkbook].isMacroEnabled then
          Left("マクロを含むファイル（xlsm）は、読むだけにしています")
        else run(wb, os)
      )
    )

  /** 新しいブックを作る（sheets: シートの名前と行. 空なら Sheet1 だけ）. */
  def create(format: Format,
             sheets: List[(String, List[List[Json]])],
             operations: List[Json]): Either[String, (Array[Byte], List[String])] =
    if !format.writable then Left(s"${format.ext} は作れません（xlsx か xls にしてください）")
    else
      ops(operations).flatMap { os =>
        val wb: Workbook = if format == Format.Xls then new HSSFWorkbook() else new XSSFWorkbook()
        try {
          val made = (if sheets.isEmpty then List("Sheet1" -> Nil) else sheets).map((n, rows) =>
            Json.obj("op" -> Json.fromString("add_sheet"), "name" -> Json.fromString(n)) ->
              Option.when(rows.nonEmpty)(Json.obj(
                "op" -> Json.fromString("set"),
                "sheet" -> Json.fromString(n),
                "cell" -> Json.fromString("A1"),
                "values" -> Json.arr(rows.map(r => Json.arr(r*))*)
              ))
          )
          run(wb, made.flatMap((s, v) => s :: v.toList) ++ os)
        } catch case NonFatal(e) => Left(s"作れませんでした（${e.getClass.getSimpleName}: ${msg(e)}）")
        finally wb.close()
      }
}
