package skakapo.api

import cats.effect.*
import org.http4s.*
import sbirds.auth.{McpAccessTokens, McpGrant}
import sbirds.http.{SessionAuthBase, SessionCookie}
import skakapo.auth.ApiKeys
import skakapo.db.*
import skakapo.shared.TokenScope

import java.nio.charset.StandardCharsets
import java.time.Instant
import java.util.UUID

/**
 * 認証: Cookie のセッション、または `Authorization: Bearer <API トークン>`（どちらも DB にはハッシュだけ保存する）.
 * 振り分け・アプリの名前・取り消しは sbirds-lib の SessionAuthBase. 形の違う Bearer は、Cookie を見ずに断る.
 * mcp を渡すと、sruru が MCP 用に出したアクセストークン（JWT）も受け付ける（Claude Code などが OAuth で MCP〈とツールが呼ぶ REST〉を使う）.
 */
final class SessionAuth(users: UserStore, cfg: ApiConfig, mcp: Option[McpAccessTokens] = None)
  extends SessionAuthBase[Principal](
    new SessionCookie(cfg.cookieName, cfg.cookieSecure, cfg.sessionTtl),
    ApiKeys.looksLike,
    strictBearer = true
  ) {

  override protected def mcpTokens: Option[McpAccessTokens] = mcp

  /**
   * MCP のアクセストークンの持ち主: sub の利用者（skakapo にログインした人. 無効・IdP で停止中・30日ログインしていない人は除く）.
   * API トークンと同じ扱い（スコープは read〈:write があれば write〉. 下書き用〈compose〉にはしない）.
   * エージェント専用アカウントは skakapo がほかのサービスを使うためのキーで、skakapo の利用者ではないので、ここには来ない.
   * トークンの ID はクライアントごとに決まった値（クライアントの ID から作る）.
   */
  override protected def findOAuth(g: McpGrant, req: Request[IO]): IO[Option[Principal]] =
    users.usableBySub(g.sub).map(_.map { u =>
      val scope = if g.canWrite then TokenScope.Write else TokenScope.Read
      val kid = UUID.nameUUIDFromBytes(("oauth:" + g.clientId).getBytes(StandardCharsets.UTF_8))
      Principal(u, Some(kid -> scope))
    })

  protected def findKey(hash: Array[Byte], req: Request[IO], now: Instant): IO[Option[Principal]] =
    users.findToken(hash, now).map(_.map((u, id, scope) => Principal(u, Some(id -> scope))))

  protected def findSession(hash: Array[Byte], now: Instant): IO[Option[Principal]] =
    users.findSession(hash, now).map(_.map(Principal(_, None)))

  protected def sessionClaims(hash: Array[Byte]): IO[Option[String]] = users.sessionClaims(hash)

  protected def deleteSession(hash: Array[Byte]): IO[Unit] = users.deleteSession(hash)

  /** 誰の要求か. 連携で発行した下書き用のトークン（compose）は、ここでは通さない（下書きの API だけが forCompose で受ける）. */
  override def fromRequest(req: Request[IO]): IO[Option[Principal]] = forCompose(req).map(_.filterNot(_.composeOnly))

  /** fromRequest と同じ. あわせて下書き用のトークンも受ける. */
  def forCompose(req: Request[IO]): IO[Option[Principal]] = super.fromRequest(req)

  /** セッションを発行する. claims は OIDC でログインしたときの LoginResult.sessionClaims（アプリの一覧・アカウントの確かめに要る項目だけ）. */
  def issue(user: User, claims: Option[String]): IO[ResponseCookie] =
    cookie.issue((hash, expires) => users.createSession(hash, user.id, claims, expires))
}
