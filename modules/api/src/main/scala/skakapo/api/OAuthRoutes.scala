package skakapo.api

import cats.effect.*
import org.http4s.*
import sbirds.auth.Crypto
import sbirds.oauth.{OAuthClient, OAuthCode, OAuthProvider}
import sbirds.observe.Log
import skakapo.auth.ApiKeys
import skakapo.db.*
import skakapo.shared.TokenScope

import java.util.UUID

/**
 * ほかのサービス（skereru など）への認可（OAuth 2.0 の認可コード + PKCE. 流れは sbirds.oauth.OAuthProvider）.
 * 許すのは文章の下書き（スコープ compose）だけ. 発行するトークンはその利用者の API トークン（「<クライアント名> 連携」）で、
 * 下書きの API（/api/compose/…）にだけ使える. 費用はその利用者のクレジットに数える. 連携元は環境変数 OAUTH_CLIENTS で登録する.
 */
final class OAuthRoutes(store: OAuthStore, sessions: SessionAuth, clients: List[OAuthClient], cookieSecure: Boolean) {

  private val host = new OAuthProvider.Host[Principal] {
    val settings = OAuthProvider.Settings("skakapo", cookieSecure)
    val codes = store

    def client(id: String): IO[Option[OAuthClient]] = IO.pure(clients.find(_.id == id))

    /** 同意は画面のログイン（Cookie のセッション）だけで受け付ける. */
    def browserSession(req: Request[IO]): IO[Option[Principal]] =
      sessions.fromRequest(req).map(_.filter(_.token.isEmpty))

    def userId(s: Principal): UUID = s.user.id

    // 許可の画面に出す名前と、連携元の login_hint と照らす IdP の sub
    def account(uid: UUID): IO[Option[OAuthProvider.Account]] = store.account(uid)

    def tokenOwner(req: Request[IO], c: OAuthClient, token: String): IO[Option[UUID]] =
      store.issuedOwner(Crypto.sha256(token), c.id, "api_token", List("token_hash"))

    override def scopes(c: OAuthClient, requested: Option[String]): Option[List[String]] =
      OAuthProvider.requestedScopes(c.scopes, requested, List(TokenScope.Compose))

    def consent(req: Request[IO], c: OAuthClient, s: Principal, scopes: List[String]): IO[OAuthProvider.Consent] = {
      val name = OAuthProvider.escape(c.name)
      IO.pure(OAuthProvider.Consent(
        s"$name との連携",
        s"""<h1>$name との連携</h1>
           |<p><b>$name</b> が、あなた（${OAuthProvider.escape(s.user.name)}）の権限で、skakapo に文章の下書きを頼みます。</p>
           |<ul class="muted"><li>頼めるのは文章の下書きだけです（会話・依頼・連携の内容は読めません）</li>
           |<li>下書きの材料（返信するメールなど）は、Claude（Anthropic）に送ります</li>
           |<li>費用は、あなたの今月のクレジットに数えます</li>
           |<li>skakapo の「API トークン」から、いつでも連携をやめられます</li></ul>""".stripMargin
      ))
    }

    override def authorized(req: Request[IO], s: Principal, c: OAuthClient, scopes: List[String]): IO[Unit] =
      Log.println(s"[skakapo] oauth.authorize client=${c.id} user=${s.user.id}")

    def issue(req: Request[IO], c: OAuthClient, oc: OAuthCode): IO[OAuthProvider.Token] = {
      val (key, prefix) = ApiKeys.generate()
      store.replaceToken(oc.userId, c.id, s"${c.name} 連携", prefix, Crypto.sha256(key), TokenScope.Compose)
        .as(OAuthProvider.Token(key, TokenScope.Compose))
    }

    def revoke(req: Request[IO], c: OAuthClient, token: String): IO[Unit] =
      store.revokeToken(Crypto.sha256(token), c.id)
  }

  val routes: HttpRoutes[IO] = new OAuthProvider(host).routes
}
