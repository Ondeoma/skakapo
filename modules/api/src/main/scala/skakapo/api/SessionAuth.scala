package skakapo.api

import cats.effect.*
import org.http4s.*
import sbirds.auth.Crypto
import sbirds.http.{HttpParts, SessionCookie}
import skakapo.auth.ApiKeys
import skakapo.db.*

import java.time.Instant

/** 認証: Cookie のセッション、または `Authorization: Bearer <API トークン>`（どちらも DB にはハッシュだけ保存する）. */
final class SessionAuth(users: UserStore, cfg: ApiConfig) {

  private val cookie = new SessionCookie(cfg.cookieName, cfg.cookieSecure, cfg.sessionTtl)

  /** Bearer の値（API トークンの形のものだけ）. */
  def bearer(req: Request[IO]): Option[String] = HttpParts.bearer(req).map(_.trim)

  /** 誰の要求か. 連携で発行した下書き用のトークン（compose）は、ここでは通さない（下書きの API だけが forCompose で受ける）. */
  def fromRequest(req: Request[IO]): IO[Option[Principal]] = forCompose(req).map(_.filterNot(_.composeOnly))

  /** fromRequest と同じ. あわせて下書き用のトークンも受ける. */
  def forCompose(req: Request[IO]): IO[Option[Principal]] =
    bearer(req) match {
      case Some(t) if ApiKeys.looksLike(t) =>
        users.findToken(Crypto.sha256(t), Instant.now()).map(_.map((u, id, scope) => Principal(u, Some(id -> scope))))
      case Some(_) => IO.pure(None)
      case None =>
        cookie.token(req).filter(_.nonEmpty) match {
          case None => IO.pure(None)
          case Some(token) => users.findSession(Crypto.sha256(token), Instant.now()).map(_.map(Principal(_, None)))
        }
    }

  /** claims: LoginResult.sessionClaims（開発用のログインでは None）. */
  def issue(user: User, claims: Option[String]): IO[ResponseCookie] =
    cookie.issue((hash, expires) => users.createSession(hash, user.id, claims, expires))

  /** sbirds のアプリの表示名（ログインしたときにセッションに持った項目にある. API トークンや開発用のログインでは空）. */
  def appNames(req: Request[IO]): IO[Map[String, String]] =
    if bearer(req).isDefined then IO.pure(Map.empty) else cookie.appNames(req)(users.sessionClaims)

  /** セッションを消す. Cookie を消す指示を返す. */
  def revoke(req: Request[IO]): IO[ResponseCookie] = cookie.revoke(req)(users.deleteSession)
}
