package skakapo.api

import com.anthropic.models.messages.{
  Base64ImageSource, ContentBlockParam, DocumentBlockParam, ImageBlockParam, TextBlockParam
}
import skakapo.agent.Sheets
import skakapo.shared.{AttachmentDto, AttachmentRule}

import java.nio.ByteBuffer
import java.nio.charset.{CharacterCodingException, Charset, CodingErrorAction, StandardCharsets}
import java.util.Base64

/**
 * 添付したファイルを Claude に渡す形にする（会話を始めるとき・返事を送るときで共通）.
 *  - 画像（PNG・JPEG・GIF・WebP）: 画像
 *  - PDF: 文書
 *  - 表計算のファイル（xlsx・xls・xlsm）: 作業場所に置いた場所を伝える（read_spreadsheet などで読み書きする）
 *  - 文字のファイル: 文書（長ければ先頭だけ）. UTF-8 のほか、UTF-16（BOM つき）・Shift_JIS・EUC-JP・ISO-2022-JP も読む.
 *    端末の色の指定（ANSI のエスケープ）は取り除き、ほかの制御文字も少しなら取り除いて渡す
 *  - それ以外: 名前・種類・大きさだけを伝える（中身は読めない）
 * 先頭に添付の一覧を置き、どのブロックがどのファイルかを分かるようにする.
 */
object AttachmentBlocks {

  /** 文字のファイルを渡す長さ（文字数）. これより長ければ先頭だけを渡す. */
  val MaxTextChars = 200_000

  enum Kind {
    case Image, Pdf, Sheet, Text, Other
  }

  def kind(a: AttachmentDto, data: Array[Byte]): Kind =
    if a.isImage && data.length <= AttachmentRule.ImageMaxBytes then Kind.Image
    else if isPdf(data) then Kind.Pdf
    else if Sheets.formatOf(a.name).isDefined then Kind.Sheet
    else if decodeText(data).isDefined then Kind.Text
    else Kind.Other

  def isPdf(data: Array[Byte]): Boolean =
    data.length >= 5 && new String(data, 0, 5, StandardCharsets.US_ASCII) == "%PDF-"

  /** 文字のファイルとして読めたもの（charset: 読んだ文字コード）. */
  final case class Decoded(text: String, charset: String)

  private val Utf8 = StandardCharsets.UTF_8
  private val Utf16 = StandardCharsets.UTF_16
  private lazy val japanese: List[Charset] =
    List("ISO-2022-JP", "windows-31j", "EUC-JP").flatMap(n => scala.util.Try(Charset.forName(n)).toOption)

  /** 端末の色・カーソルの指定（ESC [ … 文字. ログに多い）. */
  private val Ansi = "\u001b\\[[0-?]*[ -/]*[@-~]".r

  private def strict(cs: Charset, data: Array[Byte]): Option[String] =
    try
      Some(cs.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
        .onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(data)).toString)
    catch case _: CharacterCodingException => None

  private def allowed(c: Char): Boolean = c >= ' ' || c == '\n' || c == '\r' || c == '\t' || c == '\f'

  /**
   * 文字のファイルとして読む. UTF-16 は BOM があるときだけ. UTF-8 で読めなければ Shift_JIS・EUC-JP を順に試す. 色の指定を取り除いた後、制御文字が 1% を超えればバイナリとみなす.
   */
  def decodeText(data: Array[Byte]): Option[Decoded] = {
    val bom16 = data.length >= 2 && ((data(0) == -2 && data(1) == -1) || (data(0) == -1 && data(1) == -2))
    val read: Option[(String, Charset)] =
      if bom16 then strict(Utf16, data).map(_ -> Utf16)
      else if data.contains(0.toByte) then None
      else {
        // ISO-2022-JP（JIS. メールに多い）は 7 ビットなので UTF-8 としても読めてしまう. 漢字に入る印（ESC $ B・ESC $ @）があれば先に試す
        val jis = data.indexOfSlice(Array[Byte](0x1b, '$', 'B')) >= 0 ||
          data.indexOfSlice(Array[Byte](0x1b, '$', '@')) >= 0
        val order = if jis then japanese.filter(_.name == "ISO-2022-JP") :+ Utf8
        else Utf8 :: japanese.filter(_.name != "ISO-2022-JP")
        order.iterator.flatMap(cs => strict(cs, data).map(_ -> cs)).nextOption()
      }
    read.flatMap { (raw, cs) =>
      val s = Ansi.replaceAllIn(raw.stripPrefix("\ufeff"), "")
      val bad = s.count(c => !allowed(c))
      Option.when(bad * 100 <= s.length)(Decoded(if bad == 0 then s else s.filter(allowed), cs.name))
    }
  }

  private def label(a: AttachmentDto, k: Kind): String = k match {
    case Kind.Image => "画像として添付"
    case Kind.Pdf => "PDF の文書として添付"
    case Kind.Sheet =>
      s"表計算のファイル。${Sheets.attachmentPath(a.id, a.name)} に置いてあり、read_spreadsheet・edit_spreadsheet で読み書きできます"
    case Kind.Text => "文字のファイルとして添付"
    case Kind.Other => "この種類は中身を読めません"
  }

  private def text(s: String) = ContentBlockParam.ofText(TextBlockParam.builder().text(s).build())

  def apply(atts: List[(AttachmentDto, Array[Byte])]): List[ContentBlockParam] =
    if atts.isEmpty then Nil
    else {
      val kinds = atts.map((a, d) => (a, d, kind(a, d)))
      val list = kinds.map((a, _, k) =>
        s"- ${a.name}（${if a.contentType.isEmpty then "種類不明" else a.contentType}・${AttachmentRule.size(a.size)}）: ${label(a, k)}"
      )
      text(("利用者がファイルを添付しました。" :: list).mkString("\n")) :: kinds.flatMap {
        case (a, d, Kind.Image) =>
          List(ContentBlockParam.ofImage(ImageBlockParam.builder().source(Base64ImageSource.builder()
            .mediaType(
              Base64ImageSource.MediaType.of(a.contentType)
            ).data(Base64.getEncoder.encodeToString(d)).build()).build()))
        case (a, d, Kind.Pdf) =>
          List(ContentBlockParam.ofDocument(
            DocumentBlockParam.builder().base64Source(Base64.getEncoder.encodeToString(d)).title(a.name).build()
          ))
        case (a, d, Kind.Text) =>
          val s = decodeText(d).fold("")(_.text)
          val body = if s.length <= MaxTextChars then s
          else s.take(MaxTextChars) + s"\n\n（長いので、ここまでの ${MaxTextChars} 文字だけを渡しています。全体は ${s.length} 文字）"
          List(ContentBlockParam.ofDocument(DocumentBlockParam.builder().textSource(if body.isEmpty then "（空のファイル）"
          else body).title(a.name).build()))
        case (_, _, Kind.Sheet | Kind.Other) => Nil
      }
    }
}
