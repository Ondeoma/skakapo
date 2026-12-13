package skakapo.app

import sbirds.http.Env.*
import sbirds.db.*
import cats.effect.*
import cats.syntax.all.*
import skakapo.api.*
import sbirds.auth.OidcConfig

import scala.concurrent.duration.*

/** 設定は環境変数から読む. */
object Config {

  /** ノードの名前（既定はホスト名. コンテナではコンテナの ID になる）. */
  private def hostName: String = scala.util.Try(java.net.InetAddress.getLocalHost.getHostName).getOrElse("node")

  def load: IO[AppConfig] = IO.fromEither(
    (for {
      dbUrl <- required("DATABASE_URL")
      dbUser <- required("DATABASE_USER")
      dbPass <- required("DATABASE_PASSWORD")
      pub <- required("PUBLIC_URL").map(_.stripSuffix("/"))
      devLogin <- devLogin(pub)
      oidc <- (opt("OIDC_ISSUER"), opt("OIDC_CLIENT_ID"), opt("OIDC_CLIENT_SECRET")) match {
        // グループを絞らないと IdP のだれでもログインでき、エージェント（Claude API の費用・各サービスへの操作）を使える. 明示したときだけ許す
        case (Some(_), Some(_), Some(_)) if list("OIDC_ALLOWED_GROUPS").isEmpty && !enabled("OIDC_ALLOW_ANY_USER") =>
          Left("OIDC_ALLOWED_GROUPS でログインできるグループを絞ってください（IdP のだれでもログインしてよいときは OIDC_ALLOW_ANY_USER=true）")
        case (Some(i), Some(c), Some(s)) =>
          Right(Some(OidcConfig(
            i,
            c,
            s,
            s"$pub/auth/callback",
            opt("OIDC_GROUPS_CLAIM").getOrElse("groups"),
            Some(list("OIDC_SCOPES")).filter(_.nonEmpty).getOrElse(List("openid", "profile", "email")),
            list("OIDC_ALLOWED_GROUPS").toSet
          )))
        // 開発用のログイン（手元かプレビューのときだけ. sbirds.http.Env.devLogin）
        case (None, None, None) if devLogin => Right(None)
        case _ => Left("OIDC_ISSUER・OIDC_CLIENT_ID・OIDC_CLIENT_SECRET を設定してください（開発中は DEV_LOGIN=true で省略できます）")
      }
      rate <- sbirds.http.RateLimitConfig.fromEnv()
      // 管理者が入れた送り先へ送ってよい範囲（社内のアドレスは許し、loopback・リンクローカルは断る. 開発用のログインのときは手元も許す）.
      // 同じマシンのサービスなど、断られる宛先を許すときは OUTBOUND_ALLOW_HOSTS（ホスト名・IP・CIDR のカンマ区切り）
      outbound <-
        if devLogin then Right(sbirds.net.NetGuard.Policy.allowAll)
        else sbirds.net.NetGuard.Policy.allowList(list("OUTBOUND_ALLOW_HOSTS"), sbirds.net.NetGuard.Allow.Private)
      // 秘密の値を暗号化する鍵（無ければ連携を使えない. あれば 32 文字以上）
      secret <- opt("APP_SECRET").traverse(sbirds.auth.SecretBox.checkSecret(_))
      // このノードで同時に動かす実行の数（エージェントは重いので、マシンの大きさに合わせる）
      slots <- int("WORKER_SLOTS").getOrElse(2) match {
        case n if n >= 0 && n <= 64 => Right(n)
        case _ => Left("WORKER_SLOTS は 0〜64 にしてください（0 は画面と API だけのノード）")
      }
      // リポジトリの控え（ミラー）の合計の上限（GB. 0 なら控えを持たず、毎回浅く取り出す）
      mirrorMaxGb <- int("MIRROR_MAX_GB").getOrElse(20) match {
        case n if n >= 0 && n <= 10000 => Right(n)
        case _ => Left("MIRROR_MAX_GB は 0〜10000 にしてください（0 はリポジトリの控えを持たない）")
      }
      // 文章の下書きを頼めるサービス（OAuth の連携元）. 許せるスコープは compose（下書き）だけ
      oauthClients <- sbirds.oauth.OAuthClient.fromEnv(sbirds.oauth.OAuthClient.Rules(
        scopes = List(skakapo.shared.TokenScope.Compose),
        default = List(skakapo.shared.TokenScope.Compose),
        scopeError = Some(id => s"OAUTH_CLIENTS の $id の scopes に使えるのは compose だけです"),
        duplicateError = Some("OAUTH_CLIENTS の id が重なっています")
      ))
      // 構築の道具が渡す sBirds シリーズの相手（起動のたびにサービスの設定を合わせる. 秘密を含むので secrets.env で渡す）
      peers <- skakapo.agent.ServiceSync.parse(opt("SBIRDS_SERVICES"))
      _ <-
        Either.cond(peers.isEmpty || secret.isDefined, (), "SBIRDS_SERVICES を使うには APP_SECRET が要ります（シークレットを暗号化して入れるため）")
      // 文章の下書きのモデル（既定は Sonnet. 一覧にないモデルは断る）
      composeModel <- opt("COMPOSE_MODEL").getOrElse(skakapo.agent.Composer.DefaultModel) match {
        case m if skakapo.shared.Models.all.exists(_._1 == m) => Right(m)
        case m => Left(s"COMPOSE_MODEL の $m は使えません（${skakapo.shared.Models.all.map(_._1).mkString("・")}）")
      }
      // 待ち受けるアドレス（既定 0.0.0.0. 開発用のログインのときは 127.0.0.1）
      bind <- bindHost(devLogin)
      // 開発用のログイン（名前だけで管理者にもなれる）は、手元からしか届かないようにする
      // （コンテナーの中でロードバランサーの後ろに置くときなどは、DEV_LOGIN_ALLOW_REMOTE=true で明示する）
      _ <- Either.cond(
        !devLogin || oidc.isDefined || opt("DEV_LOGIN_ALLOW_REMOTE").contains("true") ||
          Set("127.0.0.1", "::1", "localhost").contains(bind.toString),
        (),
        "DEV_LOGIN のときは BIND_HOST を 127.0.0.1 にしてください（開発用のログインを外に出さないため。" +
          "ロードバランサーの後ろに置くなど、外から直接は届かないなら DEV_LOGIN_ALLOW_REMOTE=true）"
      )
    } yield AppConfig(
      port = int("HTTP_PORT").getOrElse(8080),
      db = DbConfig(dbUrl, dbUser, dbPass, int("DATABASE_POOL_SIZE").getOrElse(slots * 2 + 8)),
      oidc = oidc,
      api = ApiConfig(
        cookieSecure = pub.startsWith("https://"),
        publicUrl = pub,
        sessionTtl = int("SESSION_DAYS").getOrElse(14).days,
        devLogin = devLogin,
        adminGroups = list("ADMIN_GROUPS").toSet,
        agentReady = sys.env.get("ANTHROPIC_API_KEY").exists(_.trim.nonEmpty),
        rateLimit =
          rate
      ),
      staticDir = opt("STATIC_DIR"),
      appSecret = secret,
      appSecretPrevious = sbirds.auth.SecretBox.previous(opt("APP_SECRET_PREVIOUS")),
      node = opt("NODE_NAME").getOrElse(hostName).take(100),
      slots = slots,
      workDir = opt("WORK_DIR").getOrElse("work"),
      mirrorMaxBytes = mirrorMaxGb.toLong * 1024 * 1024 * 1024,
      bindHost = bind,
      outbound = outbound,
      oauthClients = oauthClients,
      composeModel = composeModel,
      peers = peers
    )).left.map(new IllegalArgumentException(_))
  )
}
