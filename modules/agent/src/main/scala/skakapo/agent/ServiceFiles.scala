package skakapo.agent

import cats.effect.*
import io.circe.Json
import io.circe.parser.parse
import org.http4s.*
import org.http4s.client.Client
import org.http4s.headers.{Authorization, `Content-Type`}
import skakapo.core.Text

/** ファイルのサービスのファイル・フォルダ（必要なところだけ）. */
final case class FileNode(id: String, name: String, size: Long, isDir: Boolean, version: Int)

/**
 * ファイルのサービス（skawau）のファイルを、連携したトークンで REST API から読み書きする（表計算のツールで使う）.
 * 中身はエージェントに渡さず、skakapo の中で扱う. 書き戻すときは新しい版にする（以前の版は skawau に残る）.
 * 版の番号を付けて送るので、読んでから書くまでのあいだに、ほかの人が変えていれば書かない.
 */
final class ServiceFiles(http: Client[IO]) {

  private def auth(l: Linked) = Authorization(Credentials.Token(AuthScheme.Bearer, l.token))
  private def base(l: Linked): String = l.service.baseUrl.trim.stripSuffix("/")

  private def uri(l: Linked, path: String, query: (String, String)*): Either[String, Uri] =
    Uri.fromString(
      base(l) + path
    ).left.map(_ => s"${l.service.name} の URL が正しくありません").map(_.withQueryParams(query.toMap))

  private def node(j: Json): Option[FileNode] = {
    val c = j.hcursor
    c.get[String]("id").toOption.map(id =>
      FileNode(
        id,
        c.get[String]("name").getOrElse(""),
        c.get[Long]("size").getOrElse(0L),
        c.get[Boolean]("isDir").getOrElse(false),
        c.get[Int]("version").getOrElse(1)
      )
    )
  }

  private def failure(l: Linked, r: Response[IO]): IO[String] =
    r.bodyText.compile.string.map { s =>
      val e = parse(s).toOption.flatMap(_.hcursor.get[String]("error").toOption).getOrElse(r.status.reason)
      s"${l.service.name}: ${r.status.code} $e"
    }

  private def send(l: Linked, req: Request[IO]): IO[Either[String, Json]] =
    http.run(req.putHeaders(auth(l))).use { r =>
      if r.status.isSuccess then
        r.bodyText.compile.string.map(s => parse(s).left.map(_ => s"${l.service.name} の応答が読めません"))
      else failure(l, r).map(Left(_))
    }.handleError(e => Left(s"${l.service.name} に届きませんでした（${Text.errMsg(e, 200)}）"))

  /** ID か、自分のルートからのパス（/資料/表.xlsx）で、ファイル・フォルダを探す. */
  def resolve(l: Linked, ref: String): IO[Either[String, FileNode]] = {
    val r = ref.trim
    val u =
      if scala.util.Try(java.util.UUID.fromString(r)).isSuccess then uri(l, s"/api/files/$r")
      else uri(l, "/api/files/resolve", "path" -> (if r.startsWith("/") then r else "/" + r))
    IO.pure(u).flatMap(_.fold(
      e => IO.pure(Left(e)),
      u0 =>
        send(l, Request[IO](Method.GET, u0)).map(_.flatMap(j =>
          j.hcursor.downField("node").focus.flatMap(node).toRight(s"「$ref」が見つかりません")
        ))
    ))
  }

  /** 中身を読む（max を超えるなら読まない）. */
  def download(l: Linked, n: FileNode, max: Int): IO[Either[String, Array[Byte]]] =
    if n.isDir then IO.pure(Left(s"「${n.name}」はフォルダです"))
    else if n.size > max then IO.pure(Left(s"「${n.name}」は大きすぎます（${max / 1024 / 1024}MB まで）"))
    else
      IO.pure(uri(l, s"/api/files/${n.id}/content")).flatMap(_.fold(
        e => IO.pure(Left(e)),
        u =>
          http.run(Request[IO](Method.GET, u).putHeaders(auth(l))).use { r =>
            if r.status.isSuccess then
              r.body.take(max.toLong + 1).compile.to(Array).map(b =>
                Either.cond(b.length <= max, b, s"「${n.name}」は大きすぎます（${max / 1024 / 1024}MB まで）")
              )
            else failure(l, r).map(Left(_))
          }.handleError(e => Left(s"${l.service.name} に届きませんでした（${Text.errMsg(e, 200)}）"))
      ))

  private def body(bytes: Array[Byte], contentType: String): Request[IO] => Request[IO] =
    _.withBodyStream(fs2.Stream.emits(bytes.toSeq)).putHeaders(
      `Content-Type`(MediaType.parse(contentType).getOrElse(MediaType.application.`octet-stream`)),
      headers.`Content-Length`.unsafeFromLong(bytes.length.toLong)
    )

  /** 中身を新しい版にする（読んだときの版から変わっていれば、書かずに断られる）. */
  def replace(l: Linked, n: FileNode, bytes: Array[Byte], contentType: String): IO[Either[String, FileNode]] =
    IO.pure(uri(l, s"/api/files/${n.id}/content", "version" -> n.version.toString)).flatMap(_.fold(
      e => IO.pure(Left(e)),
      u =>
        send(l, body(bytes, contentType)(Request[IO](Method.PUT, u))).map(_.flatMap(j =>
          node(j).toRight(s"${l.service.name} の応答が読めません")
        ))
    ))

  /** フォルダにファイルを置く（overwrite なら、同じ名前のファイルを新しい版にする）. */
  def upload(l: Linked,
             folder: FileNode,
             name: String,
             bytes: Array[Byte],
             contentType: String,
             overwrite: Boolean): IO[Either[String, FileNode]] =
    if !folder.isDir then IO.pure(Left(s"「${folder.name}」はフォルダではありません"))
    else
      IO.pure(uri(
        l,
        s"/api/files/${folder.id}/upload",
        "name" -> name,
        "conflict" -> (if overwrite then "overwrite" else "fail")
      )).flatMap(_.fold(
        e => IO.pure(Left(e)),
        u =>
          send(l, body(bytes, contentType)(Request[IO](Method.PUT, u))).map(_.flatMap(j =>
            node(j).toRight(s"${l.service.name} の応答が読めません")
          ))
      ))

  /** 画面で開く URL. */
  def viewUrl(l: Linked, n: FileNode): String = s"${base(l)}/view/${n.id}"
}

object ServiceFiles {

  /** 表計算のツールで扱えるファイルのサービス（キー）. */
  val Keys: Set[String] = Set("skawau")
}
