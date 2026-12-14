package skakapo.agent

import cats.effect.*
import cats.syntax.all.*
import cats.effect.implicits.*
import org.http4s.*
import org.http4s.client.Client
import org.http4s.headers.Authorization
import sbirds.auth.{OAuthToken, TokenCache}
import sbirds.auth.Crypto
import skakapo.auth.{SecretBox, SecretContext as Ctx}
import sbirds.observe.Log
import skakapo.core.ErrorCode
import skakapo.db.*
import skakapo.shared.*

import java.time.Instant
import java.util.UUID
import scala.concurrent.duration.*

/**
 * 利用者ごとの連携. 各サービスに OAuth（認可コード + PKCE）でトークンを発行してもらい、暗号化して DB に置く.
 * OAuth に対応していないサービスは、利用者が発行した API トークンを貼り付けてもらう.
 * 連携したときに、そのサービスの MCP のツールの一覧を読んで覚える（システムとして「何ができるか」を把握する）.
 */
final class Connections(config: ConfigStore,
                        store: ConnectionStore,
                        box: Option[SecretBox],
                        http: Client[IO],
                        mcp: Mcp,
                        publicUrl: String,
                        notice: CacheNotice = CacheNotice.none) {

  val callbackUrl: String = s"${publicUrl.stripSuffix("/")}/api/connections/callback"

  private def needBox: Either[String, SecretBox] = box.toRight("APP_SECRET が未設定のため、連携のトークンを保存できません（管理者に連絡してください）")

  /**
   * 利用者のトークン（復号したもの）. 期限が切れている（1分以内に切れる）なら、refresh token で更新する.
   * 更新できなければ None（連携し直してもらう）.
   */
  def token(userId: UUID, serviceId: UUID): IO[Option[String]] =
    store.find(userId, serviceId).flatMap(_.flatTraverse(tokenOf))

  /** 利用者の連携をまとめて（サービス → トークン. 期限が切れて更新できなければ None）. */
  def tokens(userId: UUID): IO[Map[UUID, Option[String]]] =
    store.list(userId).flatMap(_.parTraverseN(4)(c => tokenOf(c).map(c.serviceId -> _))).map(_.toMap)

  /** エージェント専用アカウントのトークン（復号したもの. 有効なサービスだけ）. */
  def agentTokens: IO[Map[UUID, String]] =
    config.agentTokens.map(_.flatMap((id, enc) => box.flatMap(_.decrypt(enc, Ctx.serviceAgent(id))).map(id -> _)))

  /** ツールの一覧を覚えておくときの、エージェント専用アカウントの鍵（利用者の ID の代わり）. */
  val AgentKey: UUID = NilId.value

  private def tokenOf(c: Connection): IO[Option[String]] =
    if c.expiresAt.forall(_.isAfter(Instant.now().plusSeconds(60))) then
      IO.pure(box.flatMap(_.decrypt(c.token, Ctx.connectionToken(c.userId, c.serviceId))))
    else refresh(c)

  private def refresh(c: Connection): IO[Option[String]] = {
    val tokenCtx = Ctx.connectionToken(c.userId, c.serviceId)
    val refreshCtx = Ctx.connectionRefresh(c.userId, c.serviceId)
    (box, box.flatMap(b => Option(c.refresh).filter(_.nonEmpty).flatMap(b.decrypt(_, refreshCtx)))) match {
      case (Some(b), Some(rt)) =>
        (config.service(c.serviceId), config.serviceSecret(c.serviceId)).flatMapN {
          case (Some(s), enc) if s.enabled && s.oauth.usable =>
            tokenRequest(
              s,
              enc.flatMap(b.decrypt(_, Ctx.serviceOauth(c.serviceId))).getOrElse(""),
              List("grant_type" -> "refresh_token", "refresh_token" -> rt)
            ).flatMap {
              // 同じ refresh token で別の実行（別のノード）が先に更新していれば、そのトークンを使う
              case Left(e) => store.find(c.userId, c.serviceId).flatMap {
                  case Some(n) if n.token != c.token && n.expiresAt.forall(_.isAfter(Instant.now().plusSeconds(60))) =>
                    IO.pure(b.decrypt(n.token, tokenCtx))
                  case _ => Log.report(ErrorCode.TokenRefreshFailed, s"${s.key}: $e").as(None)
                }
              case Right((access, newRefresh, scope, expires, _)) =>
                // refresh token が返らなければ、前のものを使い続ける
                store.save(c.copy(
                  token = b.encrypt(access, tokenCtx),
                  refresh = newRefresh.fold(c.refresh)(b.encrypt(_, refreshCtx)),
                  scope = if scope.nonEmpty then scope else c.scope,
                  expiresAt = expires
                )).as(Some(access))
            }
          case _ => IO.pure(None)
        }
      case _ => IO.pure(None)
    }
  }

  // ---------------------------------------------------------------- OAuth

  /**
   * 連携を始める. IdP（各サービス）の許可の画面の URL を返す.
   * sBirds シリーズのサービスには、連携を始めた利用者の IdP の sub を login_hint で渡す（相手に別の人でログインしていれば許可させない）.
   */
  def start(userId: UUID, s: ServiceDto, returnTo: String): IO[Either[String, Uri]] =
    if !s.enabled then IO.pure(Left("このサービスは無効です"))
    else if !s.oauth.usable then IO.pure(Left("このサービスは OAuth の設定がありません（管理者に連絡するか、API トークンで連携してください）"))
    else {
      val state = Crypto.randomToken(); val verifier = Crypto.randomToken(48)
      Uri.fromString(s.oauth.authorizeUrl) match {
        case Left(_) => IO.pure(Left("OAuth の認可の URL が正しくありません"))
        case Right(u) =>
          expectedSub(userId, s).flatMap(hint =>
            store.saveState(state, userId, s.id, verifier, returnTo).as(Right(u.withQueryParams(Map(
              "response_type" -> "code",
              "client_id" -> s.oauth.clientId,
              "redirect_uri" -> callbackUrl,
              "state" -> state,
              "code_challenge" -> Crypto.pkceChallenge(verifier),
              "code_challenge_method" -> "S256"
            ) ++
              Option.when(s.oauth.scopes.trim.nonEmpty)("scope" -> s.oauth.scopes.trim) ++
              hint.map("login_hint" -> _))))
          )
      }
    }

  /** sBirds シリーズのサービスなら、利用者の IdP の sub（ほかのサービスとは照らさない）. */
  private def expectedSub(userId: UUID, s: ServiceDto): IO[Option[String]] =
    if s.kind == ServiceKind.Sbirds then store.subOf(userId) else IO.pure(None)

  /** sBirds シリーズのサービスの OAuth の入口（トークンの URL の /oauth/token を name に替えたもの. 形が違えば None）. */
  private def sbirdsEndpoint(s: ServiceDto, name: String): Option[Uri] =
    Option.when(s.kind == ServiceKind.Sbirds && s.oauth.tokenUrl.endsWith("/oauth/token"))(
      s.oauth.tokenUrl.stripSuffix("/oauth/token") + s"/oauth/$name"
    ).flatMap(Uri.fromString(_).toOption)

  /** sBirds シリーズのサービスのトークンを失効させる（届かなくても何もしない）. */
  private def revokeAt(s: ServiceDto, secret: String, token: String): IO[Unit] =
    sbirdsEndpoint(s, "revoke").traverse_(u =>
      http.run(Request[IO](Method.POST, u).withEntity(UrlForm("token" -> token)).putHeaders(
        Authorization(BasicCredentials(s.oauth.clientId, secret))
      )).use(_ => IO.unit).timeout(10.seconds).handleError(_ => ())
    )

  /**
   * 保存した sBirds シリーズのサービスのトークンが、連携を始めた利用者のものかを確かめ、違うものを失効させて消す
   * （別のアカウントで許可されたトークンの片付け. 起動の後と 1 日 1 回. 1 ノードだけ）. 古い版のサービス・届かないサービスでは何も消さない.
   */
  def accountCheck(lock: sbirds.db.JobLock): IO[Nothing] =
    sbirds.links.LinkAccountCheck.schedule(Some(lock))(
      box.fold(IO.pure(0))(b =>
        config.services().flatMap(_.filter(s => s.oauth.usable && sbirdsEndpoint(s, "whoami").isDefined).traverse(s =>
          config.serviceSecret(s.id).map(_.flatMap(b.decrypt(_, Ctx.serviceOauth(s.id))).getOrElse("")).flatMap {
            secret =>
              val auth = Authorization(BasicCredentials(s.oauth.clientId, secret))
              store.oauthTokens(s.id).flatMap(ts =>
                sbirds.links.LinkAccountCheck.verifyAll[(UUID, String)](
                  ts,
                  (uid, enc) => IO.pure(b.decrypt(enc, Ctx.connectionToken(uid, s.id))),
                  (uid, _) => store.subOf(uid),
                  t => sbirds.links.LinkClient.owner(http, sbirdsEndpoint(s, "whoami").get, auth, t),
                  (item, t) =>
                    revokeAt(s, secret, t) *> store.deleteIf(item._1, s.id, item._2) *> forget(item._1, s.id),
                  (uid, _) => s"provider=${s.key} user=$uid"
                )
              )
          }
        ).map(_.sum))
      )
    )

  /** 各サービスから戻ってきたところ. 認可コードをトークンに換えて保存する. (サービス, 戻る先). */
  def finish(state: String, code: String, userId: UUID): IO[Either[String, (ServiceDto, String)]] =
    store.takeState(state).flatMap {
      case None => IO.pure(Left("連携の有効期限が切れました。もう一度連携してください"))
      case Some((uid, _, _, _)) if uid != userId => IO.pure(Left("連携を始めた人と違います。もう一度連携してください"))
      case Some((_, sid, verifier, back)) =>
        (config.service(sid), config.serviceSecret(sid)).flatMapN {
          case (None, _) => IO.pure(Left("サービスが見つかりません"))
          // 連携の途中で管理者が無効にしたサービスには、認可コードを送らない（トークンも保存しない）
          case (Some(s), _) if !s.enabled => IO.pure(Left("このサービスは無効です"))
          case (Some(s), enc) =>
            needBox match {
              case Left(e) => IO.pure(Left(e))
              case Right(b) =>
                val secret = enc.flatMap(b.decrypt(_, Ctx.serviceOauth(s.id))).getOrElse("")
                (
                  tokenRequest(
                    s,
                    secret,
                    List(
                      "grant_type" -> "authorization_code",
                      "code" -> code,
                      "redirect_uri" -> callbackUrl,
                      "code_verifier" -> verifier
                    )
                  ),
                  expectedSub(userId, s)
                ).flatMapN {
                  case (Left(e), _) => IO.pure(Left(e))
                  // 相手で許可した人が、連携を始めた人と違う（相手に別のアカウントでログインしていた）. 古い版の相手は sub を返さない
                  case (Right((access, _, _, _, sub)), expected) if sbirds.links.LinkClient.mismatched(expected, sub) =>
                    revokeAt(s, secret, access) *>
                      Log.report(sbirds.shared.LibErrorCode.LinkAccountMismatch, s"provider=${s.key} user=$userId").as(
                        Left(sbirds.shared.LinkResult.accountMismatchMessage(s.name))
                      )
                  case (Right((access, refresh, scope, expires, _)), _) =>
                    store.save(Connection(
                      userId,
                      s.id,
                      b.encrypt(access, Ctx.connectionToken(userId, s.id)),
                      refresh.fold("")(b.encrypt(_, Ctx.connectionRefresh(userId, s.id))),
                      scope,
                      "oauth",
                      expires,
                      Instant.now()
                    )) *>
                      learnTools(s, access, system = s.tools.isEmpty).attempt.as(Right((s, back)))
                }
            }
        }
    }

  /** トークンの入口に頼む（認可コード・refresh token の共通）. */
  private def tokenRequest(
    s: ServiceDto,
    secret: String,
    grant: List[(
      String,
      String
    )]): IO[Either[String, (String, Option[String], String, Option[Instant], Option[String])]] = {
    val github = s.kind == ServiceKind.Github
    // sBirds シリーズはクライアントの認証を Basic で受ける. GitHub は本文の client_secret
    val form = UrlForm((grant ++ List("client_id" -> s.oauth.clientId) ++
      (if github then List("client_secret" -> secret) else Nil))*)
    OAuthToken.request(
      http,
      s.oauth.tokenUrl,
      form,
      Option.when(!github)(Authorization(BasicCredentials(s.oauth.clientId, secret)))
    )
      .map(_.map(t => (t.access, t.refresh, t.scope, t.expiresIn.map(Instant.now().plusSeconds(_)), t.sub)))
  }

  // ---------------------------------------------------------------- 貼り付けたトークン

  /** 利用者が発行した API トークンで連携する（MCP があれば、ツールの一覧を読めるかで確かめる）. */
  def saveManual(userId: UUID, s: ServiceDto, token: String): IO[Either[String, Unit]] = {
    val t = token.trim
    if !s.manualToken then IO.pure(Left("このサービスは API トークンでは連携できません"))
    else if t.isEmpty || t.length > 4000 || t.exists(_.isWhitespace) then IO.pure(Left("トークンを正しく貼り付けてください"))
    else
      needBox match {
        case Left(e) => IO.pure(Left(e))
        case Right(b) =>
          val check = learnTools(s, t, system = s.tools.isEmpty).attempt.map(_.leftMap(e =>
            s"トークンで ${s.name} に接続できませんでした: ${mcpErr(e)}"
          ).void)
          check.flatMap(_.traverse(_ =>
            store.save(Connection(
              userId,
              s.id,
              b.encrypt(t, Ctx.connectionToken(userId, s.id)),
              "",
              "",
              "manual",
              None,
              Instant.now()
            ))
          ))
      }
  }

  def disconnect(userId: UUID, serviceId: UUID): IO[Boolean] =
    store.delete(userId, serviceId).map(_.isDefined).flatTap(_ => forget(userId, serviceId))

  /** サービスの送り先が変わったときに、全員の連携を外す（利用者のトークンを新しい送り先へ送らない）. */
  def disconnectAll(serviceId: UUID): IO[Unit] = store.deleteForService(serviceId) *> forgetService(serviceId)

  /** サービスのツールの一覧を、全員分（専用アカウントの分も）忘れる（ほかのノードにも知らせる）. */
  def forgetService(serviceId: UUID): IO[Unit] =
    forgetServiceLocal(serviceId) *> notice.send(CacheNotice.Key.Service(serviceId))

  /** このノードの覚えだけを忘れる（ほかのノードからの知らせを受けたとき）. */
  def forgetServiceLocal(serviceId: UUID): IO[Unit] = cache.forget(_._2 == serviceId)

  // ---------------------------------------------------------------- ツール

  /** MCP のツールの一覧（MCP がなければ空）. */
  private def list(s: ServiceDto, token: String): IO[List[McpTool]] =
    if s.mcpUrl.isEmpty then IO.pure(Nil) else mcp.listTools(s.mcpUrl, token)

  private def mcpErr(e: Throwable): String = e match {
    case e: McpError => e.message
    case e => s"接続できませんでした（${e.getClass.getSimpleName}）"
  }

  /** トークンでツールの一覧を読めるか（保存する前の確かめ. 覚えはしない）. */
  def probe(s: ServiceDto, token: String): IO[Either[String, Int]] = list(s, token).attempt.map(_.bimap(mcpErr, _.size))

  /**
   * ツールの一覧を読む. system なら、システムとして覚える（サービスとして何ができるか. 全員の前提に出る）.
   * システムとして覚えるのは、管理者の操作・専用アカウントのキー・まだ何も覚えていないときだけ（利用者の権限の違いで入れ替えない）.
   */
  def learnTools(s: ServiceDto, token: String, system: Boolean = true): IO[List[McpTool]] =
    list(s, token).flatTap(ts =>
      IO.whenA(system && s.mcpUrl.nonEmpty)(config.replaceTools(s.id, ts.map(t => t.info -> t.schema)))
    )

  /** 利用者ごとのツールの一覧（5分覚える. 連携を外したら忘れる）. 鍵は (利用者, サービス). */
  private val cache = new TokenCache[(UUID, UUID), List[McpTool]](margin = Duration.Zero)

  /** 実行のときは読むだけ（システムとして覚えるツールは、連携したとき・読み直したときに書く. 利用者ごとの権限の違いで入れ替えない）. */
  def tools(userId: UUID, s: ServiceDto, token: String): IO[List[McpTool]] =
    // 読めなければ例外のまま返す（覚えない）. 読めたら5分覚える
    cache.get(userId -> s.id)((list(s, token), IO.realTime).mapN((ts, now) =>
      Right(ts -> (now + 5.minutes).toMillis)
    )).map(_.getOrElse(Nil))

  /** 利用者のツールの一覧を忘れる（ほかのノードにも知らせる）. */
  def forget(userId: UUID, serviceId: UUID): IO[Unit] =
    forgetLocal(userId, serviceId) *> notice.send(CacheNotice.Key.Connection(userId, serviceId))

  def forgetLocal(userId: UUID, serviceId: UUID): IO[Unit] = cache.forget(_ == (userId -> serviceId))

  def forgetAll: IO[Unit] = cache.forget(_ => true)
}
