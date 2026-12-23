package skakapo.api

import cats.syntax.all.*
import skakapo.shared.*

/**
 * 管理画面の入力の確かめ（サービス・リポジトリ・共有アカウント・クラウドの資格情報・依頼の種類・利用者の種類・エージェントの設定）.
 * dev は開発（DEV_LOGIN）のとき: http:// と手元のアドレスの URL も許す.
 */
final class AdminChecks(dev: Boolean) {

  def usd(v: Option[Double], what: String): Either[String, Option[Double]] =
    Either.cond(
      v.forall(x => x >= 0 && x <= 1000000 && !x.isNaN),
      v.map(x => math.round(x * 100) / 100.0),
      s"$what は 0〜1000000 ドルにしてください"
    )

  /**
   * 管理者が入れる URL. ユーザー情報（user:pass@）入りの URL は断る（秘密の値が、一覧やエラーの文に出ないように）.
   * 開発（DEV_LOGIN）以外では https:// だけにし、このサーバー自身・リンクローカル（クラウドのメタデータなど）を指すものは断る
   * （サーバーから内部へ要求を送らせない. 名前で指すものは、送るときに NetGuard のクライアントで確かめる）.
   */
  def url(v: String, what: String, required: Boolean = false): Either[String, String] = {
    val t = v.trim.stripSuffix("/")
    if t.isEmpty then Either.cond(!required, "", s"$what を入れてください")
    else {
      val uri = scala.util.Try(java.net.URI.create(t)).toOption
      for {
        _ <- Either.cond(
          (t.startsWith("https://") || t.startsWith("http://")) && t.length <= 500 && !t.exists(_.isWhitespace) &&
            uri.exists(u => u.getHost != null && u.getRawUserInfo == null),
          (),
          s"$what は http(s):// で始まる URL にしてください（user:pass@ は入れない）"
        )
        _ <- Either.cond(dev || t.startsWith("https://"), (), s"$what は https:// にしてください")
        _ <- Either.cond(
          dev || !uri.flatMap(u => Option(u.getHost)).exists(AdminChecks.local),
          (),
          s"$what に、このサーバー自身やリンクローカルのアドレスは使えません"
        )
      } yield t
    }
  }

  def checkAgent(a: AgentSettings): Either[String, AgentSettings] =
    for {
      m <- Either.cond(Models.all.exists(_._1 == a.model.trim), a.model.trim, "モデルは一覧から選んでください")
      _ <- Either.cond(Effort.all.contains(a.effort), (), "effort は low・medium・high・xhigh・max のどれかです")
      _ <- Either.cond(a.maxTurns >= 1 && a.maxTurns <= 300, (), "ターンの上限は 1〜300 です")
      _ <- Either.cond(a.maxTokens >= 1024 && a.maxTokens <= 128000, (), "応答の最大トークンは 1024〜128000 です")
      _ <- Check.text(a.baseContext, "前提のコンテキスト", 50000)
      b <- usd(a.monthlyBudgetUsd, "全体の月の予算")
      c <- usd(a.defaultUserCapUsd, "利用者ごとの上限の既定")
      pc <- usd(a.planCreditUsd, "プランの API クレジット")
      sl <- usd(a.spendLimitUsd, "Anthropic の月の上限")
      _ <- Either.cond(
        List(a.budgetResetDay, a.planResetDay).forall(d => d >= 1 && d <= 31),
        (),
        "更新日は 1〜31 にしてください"
      )
      rc <- usd(a.maxRunCostUsd, "1回の実行の費用の上限")
      auto = a.autoApproveTools.map(_.trim).filter(_.nonEmpty).distinct
      _ <- Either.cond(
        auto.size <= 200 && auto.forall(_.matches("^([a-z][a-z0-9]{1,19}__(\\*|[A-Za-z0-9_-]{1,64})|[a-z_]{1,40})$")),
        (),
        "承認なしで動かすツールは、<キー>__<ツール>・<キー>__*・組み込みのツールの名前で、200個までにしてください"
      )
    } yield a.copy(
      model = m,
      monthlyBudgetUsd = b,
      defaultUserCapUsd = c,
      planCreditUsd = pc,
      spendLimitUsd = sl,
      maxRunCostUsd = rc,
      autoApproveTools = auto
    )

  /** 起票先: 1〜20件・名前は重ならない・既定はちょうど1つ（なければ最初のもの）. */
  def checkTrackers(ts: List[TrackerSettings]): Either[String, List[TrackerSettings]] = {
    val clean = ts.map(t => t.copy(name = t.name.trim, service = t.service.trim, project = t.project.trim))
    if clean.isEmpty || clean.size > 20 then Left("起票先は1〜20件にしてください")
    else if clean.exists(t => t.name.isEmpty || t.name.length > 50) then Left("起票先の名前を50文字以内で入れてください")
    else if clean.map(_.name).distinct.size != clean.size then Left("起票先の名前が重なっています")
    else if clean.exists(t => !Keys.service.matches(t.service)) then Left("起票先のサービスは、サービスのキー（例: skea）で入れてください")
    else if clean.exists(t => t.project.length > 100 || t.scope.length > 2000 || t.notes.length > 5000) then
      Left("起票先の設定が長すぎます")
    else {
      val d = clean.indexWhere(_.isDefault).max(0)
      Right(clean.zipWithIndex.map((t, i) => t.copy(isDefault = i == d)))
    }
  }

  def checkService(r: ServiceReq): Either[String, ServiceReq] =
    for {
      _ <- Either.cond(Keys.service.matches(r.key), (), "キーは英小文字で始まる英小文字・数字（2〜20文字）にしてください")
      name <- Check.name(r.name)
      _ <- Either.cond(ServiceKind.all.contains(r.kind), (), "種類が正しくありません")
      base <- url(r.baseUrl, "URL")
      mcp <- url(r.mcpUrl, "MCP の URL")
      az <- url(r.oauth.authorizeUrl, "OAuth の認可の URL")
      tk <- url(r.oauth.tokenUrl, "OAuth のトークンの URL")
      _ <- Check.text(r.description, "説明", 5000)
      _ <- Check.text(r.notes, "決まり・注意", 20000)
      _ <- Either.cond(r.oauth.clientId.length <= 200 && r.oauth.scopes.length <= 500, (), "OAuth の設定が長すぎます")
      _ <- Either.cond(
        r.agentAccount.trim.length <= 60 && !r.agentAccount.exists(_.isControl),
        (),
        "エージェント専用アカウントの名前は60文字までにしてください"
      )
      _ <- Either.cond(
        r.agentToken.forall(t => t.trim.length <= 4000 && !t.trim.exists(_.isWhitespace)),
        (),
        "エージェント専用アカウントのキーを正しく入れてください"
      )
      _ <- Either.cond(r.agentToken.forall(_.trim.isEmpty) || mcp.nonEmpty, (), "エージェント専用アカウントを使うには、MCP の URL を入れてください")
    } yield r.copy(
      agentAccount = r.agentAccount.trim,
      name = name,
      baseUrl = base,
      mcpUrl = mcp,
      oauth = r.oauth.copy(authorizeUrl = az, tokenUrl = tk, clientId = r.oauth.clientId.trim)
    )

  def checkRepo(r: RepositoryReq): Either[String, RepositoryReq] =
    for {
      _ <- Either.cond(Keys.repo.matches(r.name), (), "名前は英数字・. _ -（64文字まで）にしてください")
      u <- url(r.url, "リポジトリの URL", required = true).filterOrElse(
        _.startsWith("https://"),
        "リポジトリの URL は https:// にしてください"
      )
      _ <- Either.cond(
        skakapo.agent.Workspace.validBranch(r.defaultBranch),
        (),
        "既定のブランチの名前が正しくありません"
      )
      _ <- Check.text(r.description, "説明", 5000)
      _ <- Check.text(r.notes, "作業の決まり", 20000)
    } yield r.copy(url = u)

  def checkAccount(r: GitAccountReq, creating: Boolean): Either[String, GitAccountReq] =
    for {
      n <- Check.name(r.name, "アカウントの名前")
      _ <- Either.cond(GitProvider.all.contains(r.provider), (), "ホストの種類が正しくありません")
      api <- url(r.apiUrl, "API の URL")
      _ <- Either.cond(
        r.username.length <= 100 && !r.username.exists(c => c.isWhitespace || c == ':'),
        (),
        "ユーザー名に空白や : は使えません"
      )
      _ <- Either.cond(
        !GitProvider.needsApi(r.provider) || api.nonEmpty,
        (),
        s"${GitProvider.label(r.provider)} はサーバーの URL を入れてください"
      )
      _ <- Either.cond(
        GitAuthKind.forProvider(r.provider).contains(r.authKind),
        (),
        s"${GitProvider.label(r.provider)} では「${GitAuthKind.label(r.authKind)}」を選べません"
      )
      what = r.authKind match {
        case GitAuthKind.GithubApp => "秘密鍵（PEM）"
        case GitAuthKind.BitbucketOAuth => "シークレット"
        case _ => "トークン"
      }
      _ <- Either.cond(!creating || r.token.exists(_.trim.nonEmpty), (), s"${what}を入れてください")
      _ <- Either.cond(
        r.token.forall { t =>
          val v = t.trim
          // 秘密鍵は複数行の PEM. ほかは空白を含まない1つの値
          if r.authKind == GitAuthKind.GithubApp then v.length <= 10000 && v.contains("PRIVATE KEY")
          else v.length <= 4000 && !v.exists(_.isWhitespace)
        },
        (),
        s"${what}を正しく入れてください"
      )
      _ <- Either.cond(
        r.authKind == GitAuthKind.Token || r.appId.trim.matches("^[A-Za-z0-9._-]{1,100}$"),
        (),
        if r.authKind == GitAuthKind.GithubApp then "App ID（または Client ID）を入れてください" else "コンシューマーのキーを入れてください"
      )
      _ <- Either.cond(
        r.authKind != GitAuthKind.GithubApp || r.installationId.trim.matches("^[0-9]{0,20}$"),
        (),
        "Installation ID は数字で入れてください（空なら自動で探します）"
      )
      _ <- Either.cond(
        r.authorName.length <= 100 && r.authorEmail.length <= 200 && !(r.authorName + r.authorEmail).exists(
          _.isControl
        ),
        (),
        "作者の名前・メールが長すぎます"
      )
    } yield r.copy(
      name = n,
      apiUrl = api,
      username = r.username.trim,
      authorName = r.authorName.trim,
      authorEmail = r.authorEmail.trim,
      appId = if r.authKind == GitAuthKind.Token then "" else r.appId.trim,
      installationId = if r.authKind == GitAuthKind.GithubApp then r.installationId.trim else ""
    )

  def checkGroup(r: UserGroupReq): Either[String, UserGroupReq] =
    for {
      _ <- Either.cond(Keys.requestType.matches(r.key), (), "キーは英小文字で始まる英小文字・数字・_・-（32文字まで）にしてください")
      l <- Check.name(r.label, "表示名")
      _ <- Check.text(r.description, "説明", 1000)
      _ <- Check.text(r.instructions, "回答の決まり", 10000)
      gs = r.idpGroups.map(_.trim).filter(_.nonEmpty).distinct
      _ <- Either.cond(
        gs.size <= 50 && gs.forall(g => g.length <= 200 && !g.exists(_.isControl)),
        (),
        "IdP のグループは50個まで（1つ200文字まで）にしてください"
      )
    } yield r.copy(label = l, idpGroups = gs)

  def checkCloud(r: CloudCredentialReq, creating: Boolean): Either[String, CloudCredentialReq] =
    for {
      n <- Check.name(r.name, "資格情報の名前")
      _ <- Either.cond(CloudProvider.all.contains(r.provider), (), "クラウドの種類が正しくありません")
      // 送ってよいホストは「a,b」の形にそろえる（空白を除く）
      cfg = r.config.map((k, v) =>
        k ->
          (if k == CloudProvider.AllowedHosts then v.split(",").map(_.trim).filter(_.nonEmpty).mkString(",")
           else v.trim)
      )
        .filter((k, v) => CloudProvider.configFields(r.provider).exists(_._1 == k) && v.nonEmpty)
      _ <- CloudProvider.configFields(r.provider).find((k, _, req) => req && !cfg.contains(k)).map((_, label, _) =>
        s"${label}を入れてください"
      ).toLeft(())
      _ <- Either.cond(
        cfg.values.forall(v => v.length <= 200 && !v.exists(c => c.isWhitespace || c.isControl)),
        (),
        "設定の値に空白は使えません（200文字まで）"
      )
      sec = r.secrets.map(_.view.mapValues(_.trim).filter((k, v) =>
        CloudProvider.secretFields(r.provider).exists(_._1 == k) && v.nonEmpty
      ).toMap)
      _ <- Either.cond(!creating || sec.isDefined, (), "秘密の値を入れてください")
      _ <- sec.flatMap(m =>
        CloudProvider.secretFields(r.provider).find((k, _, req) => req && !m.contains(k)).map((_, label, _) =>
          s"${label}を入れてください"
        )
      ).toLeft(())
      _ <- Either.cond(sec.forall(_.values.forall(_.length <= 20000)), (), "秘密の値が長すぎます")
      _ <- Either.cond(
        r.provider != CloudProvider.Gcp || sec.forall(_.get("serviceAccountJson").forall(j =>
          io.circe.parser.parse(j).toOption.exists(x =>
            x.hcursor.get[String]("client_email").isRight && x.hcursor.get[String]("private_key").isRight
          )
        )),
        (),
        "サービスアカウントの鍵は、ダウンロードした JSON の中身をそのまま貼り付けてください"
      )
      _ <- Either.cond(
        cfg.get(CloudProvider.AllowedHosts).forall(_.split(",").forall(h =>
          h.matches("^[a-zA-Z0-9*.-]{1,200}$") && h.count(_ == '*') <= 3
        )),
        (),
        "送ってよいホストは、ホスト名（* は1つにつき3個まで）をカンマで区切って入れてください"
      )
      _ <- Either.cond(CloudProvider.accessAll.contains(r.access), (), "使える人が正しくありません")
      _ <- Either.cond(r.access != CloudProvider.AccessGroups || r.groups.nonEmpty, (), "使える利用者の種類を選んでください")
      _ <- Check.text(r.notes, "説明", 5000)
    } yield r.copy(name = n, config = cfg, secrets = sec)

  def checkType(r: RequestTypeReq): Either[String, RequestTypeReq] =
    for {
      _ <- Either.cond(Keys.requestType.matches(r.key), (), "キーは英小文字で始まる英小文字・数字・_ -（32文字まで）にしてください")
      l <- Check.name(r.label, "表示名")
      fs <- FormCheck.fields(r.fields)
      _ <- Check.text(r.description, "説明", 1000)
      _ <- Check.text(r.instructions, "手順", 30000)
      _ <- Either.cond(r.icon.length <= 8, (), "アイコンは絵文字1つにしてください")
    } yield r.copy(label = l, fields = fs)
}

object AdminChecks {

  /** このサーバー自身・リンクローカルを指すホスト（localhost・127.0.0.0/8・::1・0.0.0.0・169.254.0.0/16・fe80::/10 など）. */
  def local(host: String): Boolean = {
    val h = host.stripPrefix("[").stripSuffix("]").toLowerCase
    h == "localhost" || h.endsWith(".localhost") ||
    com.comcast.ip4s.IpAddress.fromString(h).exists { ip =>
      val a = ip.toInetAddress
      a.isAnyLocalAddress || !sbirds.net.NetGuard.allowed(a, sbirds.net.NetGuard.Allow.Private)
    }
  }
}
