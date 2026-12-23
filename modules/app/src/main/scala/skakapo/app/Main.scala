package skakapo.app

import sbirds.db.*
import cats.effect.*
import cats.syntax.all.*
import com.comcast.ip4s.*
import doobie.implicits.*
import org.http4s.*
import org.http4s.ember.client.EmberClientBuilder
import org.http4s.ember.server.EmberServerBuilder
import sbirds.http.ServerTls.buildWithTls
import skakapo.agent.*
import skakapo.api.*
import sbirds.auth.{IdpDirectory, OidcClient, OidcConfig}
import skakapo.auth.SecretBox
import skakapo.db.*
import sbirds.observe.{HttpClientTelemetry, HttpTelemetry, Log, Metrics, RumRoutes, Telemetry}
import sbirds.push.{PushService, PushStore}
import skakapo.core.ErrorCode
import sbirds.http.{AvatarSync, Errors, Health, SecretRewrap, SecurityHeaders, Spa, UserEventRoutes, UserReconciler}

import scala.concurrent.duration.*
import scala.jdk.CollectionConverters.*

final case class AppConfig(port: Int,
                           db: DbConfig,
                           oidc: Option[OidcConfig],
                           api: ApiConfig,
                           staticDir: Option[String],
                           appSecret: Option[String],
                           appSecretPrevious: List[String],
                           node: String,
                           slots: Int,
                           workDir: String,
                           mirrorMaxBytes: Long,
                           bindHost: com.comcast.ip4s.Host,
                           outbound: sbirds.net.NetGuard.Policy =
                             sbirds.net.NetGuard.Policy(sbirds.net.NetGuard.Allow.Private),
                           oauthClients: List[sbirds.oauth.OAuthClient] = Nil,
                           composeModel: String = skakapo.agent.Composer.DefaultModel,
                           peers: List[skakapo.agent.ServiceSync.Peer] = Nil)

object Main extends IOApp.Simple {

  // ログにトレースの ID・操作したユーザーを載せるため、IOLocal の文脈を Java のライブラリから見えるようにする
  // （IORuntime を作る前に設定する必要がある. オブジェクトの初期化は main より先に動く）
  Telemetry.prepare()

  private val version =
    Option(getClass.getPackage.getImplementationVersion).orElse(sys.env.get("APP_VERSION")).getOrElse("dev")

  private given org.typelevel.log4cats.LoggerFactory[IO] = org.typelevel.log4cats.slf4j.Slf4jFactory.create[IO]

  def run: IO[Unit] =
    for {
      cfg <- Config.load
      n <- Database.migrateWithRetry(cfg.db, notReady = ErrorCode.DatabaseNotReady)
      _ <- Log.println(s"[skakapo] database migrated ($n migration(s) applied)")
      _ <- (for {
        _ <- Telemetry.resource("skakapo", version, runtime)
        xa <- Database.transactor(cfg.db)
        _ <- gauges(xa)
        // 外への呼び出し（IdP・通知先・プッシュのサービス）もトレースに出す（traceparent を付けて送る）
        http <- EmberClientBuilder.default[IO].withTimeout(30.seconds).build.map(HttpClientTelemetry(_))
        // 管理者が入れた送り先（サービスの MCP・OAuth のトークン・Git のホスト・クラウド）への呼び出しは、つなぐたびに宛先を確かめる
        // （loopback・リンクローカル（クラウドのメタデータ）へは送らない. 社内のアドレスは許す. 許可リストは OUTBOUND_ALLOW_HOSTS）
        outbound <- sbirds.net.NetGuard.client(cfg.outbound, timeout = 30.seconds).map(HttpClientTelemetry(_))
        oidc <- Resource.eval(cfg.oidc.traverse(OidcClient.create(_, http)))
        users = new UserStore(xa)
        // MCP の OAuth（sruru が resource を指定されて出した JWT）. リソースの URL は sruru のアプリの「MCP のリソースの URL」と同じ値
        mcpResource = cfg.api.publicUrl.stripSuffix("/") + "/mcp"
        sess = new SessionAuth(users, cfg.api, oidc.map(new sbirds.auth.McpAccessTokens(_, mcpResource)))
        box = cfg.appSecret.map(SecretBox(_, cfg.appSecretPrevious))
        config = new ConfigStore(xa)
        connStore = new ConnectionStore(xa)
        store = new SessionStore(xa)
        nodes = new NodeStore(xa)
        mcp = new Mcp(outbound)
        // ノードのメモリの覚え（トークン・ツールの一覧）を忘れたことを、全ノードに知らせる（PostgreSQL の LISTEN/NOTIFY）
        bus = new PgBus(cfg.db, xa, ErrorCode.CacheNoticeHandlerFailed, ErrorCode.CacheNoticeDisconnected)
        notice = new CacheNotice(p =>
          bus.publish(CacheNotice.Channel, p).handleErrorWith(e =>
            Log.report(ErrorCode.CacheNoticeFailed, e.toString, e)
          )
        )
        conns = new Connections(config, connStore, box, outbound, mcp, cfg.api.publicUrl, notice)
        workBase = java.nio.file.Path.of(cfg.workDir).toAbsolutePath.normalize()
        _ <- Resource.eval(config.seedDefaults)
        _ <- Resource.eval(skakapo.agent.ServiceSync.sync(config, conns, box, cfg.peers))
        _ <- Resource.eval(IO.whenA(
          oidc.isEmpty
        )(Log.println("[skakapo] WARNING: OIDC が未設定です。開発用のログイン（DEV_LOGIN）を使います。本番では使わないでください")))
        _ <- Resource.eval(IO.whenA(
          box.isEmpty
        )(Log.println("[skakapo] WARNING: APP_SECRET が未設定のため、各サービスとの連携（トークンの保存）を使えません")))
        _ <- Resource.eval(IO.whenA(
          !cfg.api.agentReady
        )(Log.println("[skakapo] WARNING: ANTHROPIC_API_KEY が未設定のため、エージェントを動かせません")))
        // 費用の上限を管理者が外していれば知らせる（ログインできる人が依頼を続けるだけで費用が積み上がる）
        _ <- Resource.eval(IO.whenA(cfg.api.agentReady)(config.agent.flatMap(a =>
          IO.whenA(a.monthlyBudgetUsd.isEmpty && a.defaultUserCapUsd.isEmpty)(Log.println(
            "[skakapo] WARNING: 費用の上限（全体の月の予算・利用者ごとの上限）がありません。管理画面の「クレジット」で決めてください"
          ))
        )))
        // OIDC の設定の誤り（issuer の URL など）は起動時に知らせる（IdP が止まっていても起動はする）
        _ <- Resource.eval(oidc.traverse_(_.discover.attempt.flatMap {
          case Right(m) => Log.println(s"[skakapo] OIDC: ${m.issuer}")
          case Left(e) => Log.println(
              s"[skakapo] WARNING: OIDC の discovery に失敗しました（${e.getMessage}）。ログインのときにもう一度試します"
            )
        }))
        // プッシュ通知（PWA）: エージェントが返事をした・失敗した
        pushStore = new PushStore(xa, box)
        push <- Resource.eval(PushService.create(pushStore, http, cfg.api.publicUrl, "skakapo"))
        creditStore = new CreditStore(xa)
        credits = new Credits(creditStore, config)
        hosts = new GitHosts(outbound, notice)
        clouds = new CloudClients(outbound, notice)
        _ <- bus.subscribe(List(CacheNotice.Channel), onConnect = CacheNotice.forgetAll(hosts.apps, clouds, conns))(
          (_, p) => CacheNotice.decode(p).traverse_(CacheNotice.forgetLocal(_, hosts.apps, clouds, conns))
        ).background
        claude = Claude.fromEnv
        // リポジトリの控え（ミラー）は、実行を受け持つノードだけが持つ（MIRROR_MAX_GB=0 なら持たない）
        mirrors <- if cfg.slots > 0 && cfg.mirrorMaxBytes > 0 then
          Mirrors.resource(workBase, cfg.mirrorMaxBytes).map(Some(_))
        else Resource.pure[IO, Option[Mirrors]](None)
        runner = new Runner(
          store,
          users,
          config,
          conns,
          claude,
          mcp,
          hosts,
          Some(push),
          workBase,
          credits,
          box,
          clouds,
          mirrors,
          Some(new skakapo.agent.ServiceFiles(outbound)),
          cfg.api.publicUrl
        )
        lock = new JobLock(xa, cfg.node)
        _ <- purgeLoop(users, connStore, store, workBase, mirrors, lock).background
        // 保存した秘密を今の鍵の v2 に書き直す（JobLock で 1 台だけ. APP_SECRET が無ければ暗号文を開けないので動かさない）
        _ <- box.traverse_(b => SecretRewrap.run(xa, lock, b)(SecretColumns.all)).background
        // IdP（sruru）で使えなくなった利用者を止める（知らせの受け口と、1 日 1 回の照らし合わせ. OIDC を使うときだけ）
        idpEvents = new IdpUserEvents(users)
        _ <- UserReconciler.optional(oidc, http, lock, idpEvents)(users.oidcSubs).background
        // アイコンの sruru との連携の設定を定期的に読む（OIDC なしなら常に無効）
        avatarSync = new AvatarSync(new IdpDirectory(http, cfg.oidc))
        _ <- avatarSync.poll()().background
        // 保存した sBirds シリーズのサービスのトークンが、連携を始めた利用者のものかを確かめる（別のアカウントで許可されたものを消す）
        _ <- conns.accountCheck(lock).background
        // 起動の 2 分後と、そのあと 1 日ごとに、共有アカウントのあるリポジトリの控えを温める
        _ <- mirrors.traverse_(_ =>
          Periodic.run(2.minutes, 24.hours, ErrorCode.MirrorWarmFailed)(runner.warmMirrors).background.void
        )
        // 実行を取り合う（WORKER_SLOTS=0 のノードは画面と API だけ）
        _ <- if cfg.slots > 0 then new WorkerPool(store, nodes, runner, PoolConfig(cfg.node, version, cfg.slots)).run
        else Resource.unit[IO]
        web <- Resource.eval(cfg.staticDir.traverse(spa(_, cfg.oidc.flatMap(o => idpOrigin(o.issuer)), sess.appNames)))
        routes = new SessionRoutes(store, config, sess, workBase, credits).routes <+>
          new ConnectionRoutes(conns, connStore, config, sess).routes <+>
          // ほかのサービス（skereru など）からの文章の下書きと、その連携（OAuth の提供側）
          new ComposeRoutes(new Composer(claude, credits, creditStore, config, cfg.composeModel), sess).routes <+>
          new OAuthRoutes(new OAuthStore(xa), sess, cfg.oauthClients, cfg.api.cookieSecure).routes <+>
          new AdminRoutes(
            config,
            users,
            nodes,
            runner,
            conns,
            hosts,
            clouds,
            box,
            cfg.api.agentReady,
            sess,
            creditStore,
            credits,
            cfg.api.devLogin
          ).routes
        // 知らせの受け口は Cookie を使わず署名付きの JWT で確かめるので、ログイン・CSRF の確認より前につなぐ
        all = UserEventRoutes.optional(oidc, idpEvents) <+>
          ApiRoutes(
            oidc,
            users,
            sess,
            cfg.api,
            routes,
            Some(pushStore -> push),
            cfg.oidc.map(o =>
              sbirds.mcp.McpServer.OAuthResource(mcpResource, o.issuer, List("skakapo:read", "skakapo:write"))
            ),
            avatarSync
          ) <+>
          Health.routes(Database.ping(xa), "ok", e => Log.report(ErrorCode.HealthCheckFailed, "", e)) <+>
          RumRoutes.routes <+> web.getOrElse(HttpRoutes.empty[IO])
        // セキュリティのヘッダーは、見つからない 404・内部エラーの 500 にも付ける
        httpApp <- HttpTelemetry(
          SecurityHeaders.app(SecurityHeaders.Policy(hsts = SecurityHeaders.hsts(cfg.api.cookieSecure)))(
            Errors.handle(all.orNotFound, ErrorCode.Unexpected)
          ),
          List("/api", "/auth", "/mcp", "/oauth"),
          sbirds.http.RateLimit.clientIp(_, cfg.api.rateLimit.trustedProxies)
        )
        _ <- EmberServerBuilder.default[IO]
          .withHost(cfg.bindHost)
          .withPort(Port.fromInt(cfg.port).getOrElse(port"8080"))
          .withShutdownTimeout(5.seconds)
          .withHttpApp(httpApp)
          // HTTP_TLS_CERT_FILE・HTTP_TLS_KEY_FILE があれば TLS で待ち受ける（sbirds-lib の ServerTls. 無ければ build と同じ）
          .buildWithTls
        _ <- Resource.eval(Log.println(
          s"[skakapo] listening on :${cfg.port} (${cfg.api.publicUrl}, node ${cfg.node}, slots ${cfg.slots})"
        ))
      } yield ()).useForever
    } yield ()

  /** DB から定期的に読むメトリクス（skorimako のダッシュボード・アラート用）. */
  private def gauges(xa: doobie.Transactor[IO]): Resource[IO, Unit] = {
    def q(sqlText: doobie.Fragment): IO[Long] = sqlText.query[Long].unique.transact(xa)
    List(
      Metrics.gauge(
        "skakapo.users.total",
        "有効なユーザーの数"
      )(q(sql"select count(*) from app_user where not disabled and idp_revoked_at is null")),
      Metrics.gauge(
        "skakapo.users.active_24h",
        "24時間以内にログインしたユーザーの数"
      )(q(sql"select count(*) from app_user where last_login_at > now() - interval '24 hours'")),
      Metrics.gauge("skakapo.sessions.total", "会話の数")(q(sql"select count(*) from agent_session")),
      Metrics.gauge(
        "skakapo.runs.queued",
        "順番を待っている実行の数",
        15.seconds
      )(q(sql"select count(*) from run where status = 'queued'")),
      Metrics.gauge(
        "skakapo.runs.running",
        "動いている実行の数",
        15.seconds
      )(q(sql"select count(*) from run where status = 'running'")),
      Metrics.gauge(
        "skakapo.runs.failed_24h",
        "24時間以内に失敗した実行の数"
      )(q(sql"select count(*) from run where status = 'failed' and finished_at > now() - interval '24 hours'")),
      Metrics.gauge("skakapo.connections.total", "利用者が連携しているサービスの数")(q(sql"select count(*) from connection")),
      Metrics.gauge("skakapo.nodes.alive", "動いているノードの数", 30.seconds)(q(fr"select count(*) from node where seen_at >" ++
        NodeSql.AliveWindow)),
      Metrics.gauge("skakapo.nodes.free_slots", "動いているノードの空きの数（足りなければノードを足す）", 15.seconds)(
        q(fr"select coalesce(sum(greatest(slots - active, 0)), 0)::bigint from node where seen_at >" ++
          NodeSql.AliveWindow)
      ),
      Metrics.gauge("sbirds.push.subscriptions", "プッシュ通知を受け取る端末の数")(q(sql"select count(*) from push_subscription"))
    ).sequence_
  }

  /**
   * 期限の切れたセッション・連携の途中の状態・会話に使われなかった画像・7日使っていない作業場所・30日使っていないリポジトリの控えを消す（1時間ごと）.
   * DB の分は複数台の構成では1ノードだけが動く. 作業場所はノードごとのディスクなので、各ノードで消す.
   */
  private def purgeLoop(users: UserStore,
                        conns: ConnectionStore,
                        sessions: SessionStore,
                        workBase: java.nio.file.Path,
                        mirrors: Option[Mirrors],
                        lock: JobLock): IO[Unit] =
    Periodic.run(1.minute, 1.hour, ErrorCode.PurgeFailed)(
      lock.exclusive("purge", 50.minutes)(
        (IO.realTimeInstant.flatMap(users.purgeExpired) *> conns.purge *> sessions.purgeAttachments).void
      ) *> purgeWorkspaces(workBase) *>
        mirrors.traverse_(m => m.purge(Mirrors.Keep, m.maxBytes))
    ).void

  private def purgeWorkspaces(base: java.nio.file.Path): IO[Unit] = IO.blocking {
    val dir = base.resolve("sessions")
    if java.nio.file.Files.isDirectory(dir) then {
      val old = java.time.Instant.now().minus(java.time.Duration.ofDays(7))
      val s = java.nio.file.Files.list(dir)
      try s.iterator().asScala.filter(p => java.nio.file.Files.getLastModifiedTime(p).toInstant.isBefore(old)).toList
      finally s.close()
    } else Nil
  }.flatMap(_.traverse_(p => Workspace(p).remove))

  /**
   * 画面の CSP. スクリプトは自分のサイトのものと、index.html に直接書いたもの（テーマの読み込み. ハッシュで許す）だけ.
   * skorimako のブラウザの観測（RUM）が設定されていれば、その rum.js の読み込みと送信も許す（rum はそのオリジン）.
   * 画像はアイコン（IdP の画像は外部の https）のため広めにする. ヘッダーのロゴは IdP（sruru）が配るので、
   * http の開発環境でも出るよう IdP のオリジンも足す. Service Worker・manifest は自分のサイトなので default-src で足りる.
   */
  def spaCsp(indexHtml: String, rum: Option[String] = RumRoutes.origin, idp: Option[String] = None): String =
    Spa.pageCsp(indexHtml, rum, idp)

  /** IdP の issuer の URL のオリジン（例: http://localhost:8081）. */
  def idpOrigin(issuer: String): Option[String] = scala.util.Try(java.net.URI.create(issuer)).toOption
    .filter(u => u.getScheme != null && u.getHost != null)
    .map(u => s"${u.getScheme}://${u.getHost}" + (if u.getPort >= 0 then s":${u.getPort}" else ""))

  /** ビルド済みの画面の配信（画面の CSP を付ける）. 存在しないパスは index.html（SPA）. */
  private def spa(dir: String, idp: Option[String], names: Request[IO] => IO[Map[String, String]]): IO[HttpRoutes[IO]] =
    Spa.indexHtml(dir).map { indexHtml =>
      val csp = spaCsp(indexHtml, idp = idp)
      Spa.routes(
        dir,
        Spa.firstSegment("api", "auth", "mcp", "oauth", "healthz"),
        notFound = Errors.respond(ErrorCode.PageNotFound),
        finish = (_, r) => r.putHeaders("Content-Security-Policy" -> csp),
        appNames = names
      )
    }
}
