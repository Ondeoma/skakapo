package skakapo.api

import cats.effect.*
import cats.syntax.all.*
import io.circe.Json
import io.circe.syntax.*
import org.http4s.*
import org.http4s.circe.CirceEntityCodec.*
import skakapo.auth.SecretBox
import skakapo.core.ErrorCode
import skakapo.db.*
import skakapo.shared.*

import java.util.UUID

/** 管理画面の Routes に共通の補助（秘密の暗号化・保存の結果の応答・秘密を確かめてから保存する）. */
trait AdminSupport extends RouteSupport {
  protected def box: Option[SecretBox]

  /** 保存する前の確かめに使う仮の ID（まだ保存していないもの）. */
  protected val ProbeId = NilId.value

  /** APP_SECRET で暗号化する（なければ保存できない）. context は列ごとの文脈（SecretContext）. */
  protected def encrypt(v: String, what: String, context: String): Either[String, String] =
    box.toRight(s"APP_SECRET が未設定のため、$what を保存できません").map(_.encrypt(v, context))

  /** 保存の結果: 失敗（重なりなど）は 409、新しく作ったら 201、更新なら 200. */
  protected def saved[A: _root_.io.circe.Encoder](id: Option[UUID])(result: IO[Either[String, A]]): IO[Response[IO]] =
    result.flatMap(_.fold(err(ErrorCode.AdminSaveConflict, _), a => if id.isEmpty then Created(a) else Ok(a)))

  /** None は変えない、Some("") は消す、それ以外は暗号化する（APP_SECRET がなければ保存できない）. */
  protected def secretField(v: Option[String], what: String, context: String): Either[String, Option[String]] =
    v.map(_.trim) match {
      case None => Right(None)
      case Some(s) if s.isEmpty => Right(Some(""))
      case Some(s) => encrypt(s, what, context).map(Some(_))
    }

  /**
   * 秘密を確かめてから保存する（共有アカウント・クラウドの資格情報の共通）: 新しく入れた秘密、なければ保存してある秘密で確かめ、
   * 通ったら保存する（新しい秘密は context の文脈で暗号化する）. save は (暗号化した新しい秘密, 確かめた結果) を受け取る.
   */
  protected def probeAndSave[A: _root_.io.circe.Encoder](
    id: Option[UUID],
    newSecret: Option[String],
    context: String,
    stored: IO[Option[String]],
    probe: String => IO[Either[String, String]],
    save: (Option[String], String) => IO[Either[String, A]]): IO[Response[IO]] =
    newSecret.fold(stored)(s => IO.pure(Some(s))).flatMap {
      case None => err(ErrorCode.SecretRequired)
      case Some(p) => probe(p).flatMap {
          case Left(e) => err(ErrorCode.SecretCheckFailed, e)
          case Right(who) => valid(newSecret.traverse(encrypt(_, "秘密", context)))(enc => saved(id)(save(enc, who)))
        }
    }
}
