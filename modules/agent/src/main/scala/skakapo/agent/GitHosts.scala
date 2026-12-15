package skakapo.agent

import cats.effect.*
import cats.syntax.all.*
import io.circe.Json
import io.circe.syntax.*
import org.http4s.*
import org.http4s.circe.CirceEntityCodec.*
import org.http4s.client.Client
import org.http4s.headers.{Accept, Authorization}
import skakapo.shared.RepositoryDto

import scala.concurrent.duration.*

/** Git のホストの API（プルリクエストとコメント）. GitHub（GitHub Enterprise）・Bitbucket Cloud・spiwakawaka. */
object GitHosts {

  /** 共有アカウントの API の場所（空なら既定. spiwakawaka はサーバーの URL で、空ならリポジトリのホスト）. */
  def apiFor(provider: String, apiUrl: String, repoUrl: String): String =
    if apiUrl.nonEmpty then apiUrl.stripSuffix("/")
    else if provider == skakapo.shared.GitProvider.Spiwakawaka then GitAuth.origin(repoUrl).getOrElse("")
    else skakapo.shared.GitProvider.defaultApi(provider)
}

final class GitHosts(http: Client[IO], notice: CacheNotice = CacheNotice.none) {

  /** GitHub App・Bitbucket の OAuth コンシューマーのトークン. */
  val apps: GitApps = new GitApps(http, this, notice)

  private val MaxBody = 2L * 1024 * 1024

  /** https://host/owner/repo(.git) から (owner, repo). */
  def ownerRepo(url: String): Option[(String, String)] =
    "^https://[^/@]+/([A-Za-z0-9_.-]+)/([A-Za-z0-9_.-]+?)(?:\\.git)?/?$".r.findFirstMatchIn(url.trim).map(m =>
      m.group(1) -> m.group(2)
    )

  /** GitHub のサービスの URL（https://github.com・GitHub Enterprise）から API の場所. */
  def apiBase(serviceBase: String): String = {
    val b = serviceBase.stripSuffix("/")
    if b.isEmpty || b == "https://github.com" then "https://api.github.com" else s"$b/api/v3"
  }

  private def call(c: RepoCreds, method: Method, url: String, body: Json = Json.Null): IO[(Status, Json)] = {
    val auth = c.provider match {
      // Bitbucket: アクセストークン（x-token-auth）は Bearer、app password は Basic（ユーザー名:パスワード）
      case skakapo.shared.GitProvider.Bitbucket if c.auth.username != "x-token-auth" =>
        Authorization(BasicCredentials(c.auth.username, c.auth.secret))
      case _ => Authorization(Credentials.Token(AuthScheme.Bearer, c.auth.secret))
    }
    send(method, url, auth, c.provider == skakapo.shared.GitProvider.Github, body)
  }

  /** Git のホストの API を呼ぶ（GitHosts と GitApps の共通. 応答の JSON は 2MB まで）. */
  private[agent] def send(method: Method,
                          url: String,
                          auth: Authorization,
                          github: Boolean,
                          body: Json = Json.Null): IO[(Status, Json)] = {
    val req0 = Request[IO](method, Uri.unsafeFromString(url))
    val req = (if body.isNull then req0 else req0.withEntity(body))
      .putHeaders(
        auth,
        Accept(MediaType.unsafeParse(if github then "application/vnd.github+json" else "application/json")),
        "X-GitHub-Api-Version" -> "2022-11-28",
        "User-Agent" -> "skakapo"
      )
    http.run(req).use(r =>
      HttpBody.read(r, MaxBody)
        .map(t => r.status -> io.circe.parser.parse(t).getOrElse(Json.obj()))
    ).timeout(60.seconds)
  }

  private[agent] def message(j: Json): String =
    (j.hcursor.get[String]("message").toOption.toList ++
      j.hcursor.downField("error").get[String]("message").toOption.toList ++
      j.hcursor.downField("errors").as[List[Json]].getOrElse(Nil).flatMap(e =>
        e.hcursor.get[String]("message").toOption
      )).mkString(" / ").take(500)

  private def withRepo(repo: RepositoryDto)(f: (String, String) => IO[Out]): IO[Out] =
    ownerRepo(repo.url).fold(IO.pure(Out.err(s"${repo.url} からオーナーとリポジトリを読み取れません")))(f.tupled)

  def createPullRequest(c: RepoCreds,
                        repo: RepositoryDto,
                        title: String,
                        body: String,
                        head: String,
                        base: String,
                        draft: Boolean): IO[Out] =
    withRepo(repo) {
      (o, r) =>
        c.provider match {
          case skakapo.shared.GitProvider.Github =>
            call(
              c,
              Method.POST,
              s"${c.apiBase}/repos/$o/$r/pulls",
              Json.obj(
                "title" -> title.asJson,
                "body" -> body.asJson,
                "head" -> head.asJson,
                "base" -> base.asJson,
                "draft" -> draft.asJson
              )
            ).map {
              (st, j) =>
                if st.isSuccess then
                  Out(
                    s"プルリクエストを出しました: ${j.hcursor.get[String]("html_url").getOrElse("")}（#${j.hcursor.get[Int]("number").getOrElse(0)}）"
                  )
                else Out.err(s"プルリクエストを出せませんでした（${st.code}）: ${message(j)}")
            }
          case skakapo.shared.GitProvider.Bitbucket =>
            call(
              c,
              Method.POST,
              s"${c.apiBase}/repositories/$o/$r/pullrequests",
              Json.obj(
                "title" -> title.asJson,
                "description" -> body.asJson,
                "source" -> Json.obj("branch" -> Json.obj("name" -> head.asJson)),
                "destination" -> Json.obj("branch" -> Json.obj("name" -> base.asJson)),
                "draft" -> draft.asJson
              )
            ).map {
              (st, j) =>
                if st.isSuccess then
                  Out(
                    s"プルリクエストを出しました: ${j.hcursor.downField("links").downField("html").get[String]("href").getOrElse("")}（#${j.hcursor.get[Int]("id").getOrElse(0)}）"
                  )
                else Out.err(s"プルリクエストを出せませんでした（${st.code}）: ${message(j)}")
            }
          case skakapo.shared.GitProvider.Spiwakawaka =>
            call(
              c,
              Method.POST,
              s"${c.apiBase}/api/repos/$o/$r/pulls",
              Json.obj(
                "title" -> title.asJson,
                "body" -> body.asJson,
                "sourceBranch" -> head.asJson,
                "targetBranch" -> base.asJson,
                "draft" -> draft.asJson
              )
            ).map {
              (st, j) =>
                val n = j.hcursor.downField("pull").get[Int]("number").getOrElse(0)
                if st.isSuccess then Out(s"プルリクエストを出しました: ${c.apiBase}/$o/$r/pulls/$n（#$n）")
                else Out.err(s"プルリクエストを出せませんでした（${st.code}）: ${message(j)}")
            }
          case _ => IO.pure(Out.err("このリポジトリのホストでは、プルリクエストを出せません（push までです）"))
        }
    }

  def comment(c: RepoCreds, repo: RepositoryDto, number: Int, body: String): IO[Out] =
    withRepo(repo) {
      (o, r) =>
        c.provider match {
          case skakapo.shared.GitProvider.Github =>
            // issues の API はプルリクエストでない issue にも書けるので、先にプルリクエストであることを確かめる
            call(c, Method.GET, s"${c.apiBase}/repos/$o/$r/pulls/$number").flatMap {
              (pst, _) =>
                if !pst.isSuccess then IO.pure(Out.err(s"プルリクエスト #$number が見つかりません（${pst.code}）"))
                else
                  call(
                    c,
                    Method.POST,
                    s"${c.apiBase}/repos/$o/$r/issues/$number/comments",
                    Json.obj("body" -> body.asJson)
                  ).map {
                    (st, j) =>
                      if st.isSuccess then Out(s"コメントしました: ${j.hcursor.get[String]("html_url").getOrElse("")}")
                      else Out.err(s"コメントできませんでした（${st.code}）: ${message(j)}")
                  }
            }
          case skakapo.shared.GitProvider.Bitbucket =>
            call(
              c,
              Method.POST,
              s"${c.apiBase}/repositories/$o/$r/pullrequests/$number/comments",
              Json.obj("content" -> Json.obj("raw" -> body.asJson))
            ).map {
              (st, j) =>
                if st.isSuccess then
                  Out(s"コメントしました: ${j.hcursor.downField("links").downField("html").get[String]("href").getOrElse("")}")
                else Out.err(s"コメントできませんでした（${st.code}）: ${message(j)}")
            }
          case skakapo.shared.GitProvider.Spiwakawaka =>
            call(
              c,
              Method.POST,
              s"${c.apiBase}/api/repos/$o/$r/pulls/$number/comments",
              Json.obj("body" -> body.asJson)
            ).map {
              (st, j) =>
                if st.isSuccess then Out(s"コメントしました: ${c.apiBase}/$o/$r/pulls/$number")
                else if st == Status.NotFound then Out.err(s"プルリクエスト #$number が見つかりません（404）")
                else Out.err(s"コメントできませんでした（${st.code}）: ${message(j)}")
            }
          case _ => IO.pure(Out.err("このリポジトリのホストでは、プルリクエストにコメントできません"))
        }
    }

  /** spiwakawaka で、トークンの持ち主が見られるリポジトリ（共有アカウントから登録するときの候補. アーカイブしたものは除く）. */
  def spiwakawakaRepos(base: String, token: String): IO[Either[String, List[skakapo.shared.RemoteRepoDto]]] =
    send(
      Method.GET,
      s"${base.stripSuffix("/")}/api/repos?limit=1000",
      Authorization(Credentials.Token(AuthScheme.Bearer, token)),
      false
    )
      .map {
        (st, j) =>
          if !st.isSuccess then Left(s"リポジトリの一覧を取れませんでした（${st.code}）: ${message(j)}")
          else
            Right(j.asArray.getOrElse(Vector.empty).toList.flatMap { r =>
              val h = r.hcursor
              Option.when(!h.get[Boolean]("archived").getOrElse(false))(()).flatMap(_ =>
                (h.get[String]("name"), h.get[String]("fullName"), h.get[String]("cloneUrl")).mapN((n, f, u) =>
                  skakapo.shared.RemoteRepoDto(
                    n,
                    f,
                    u,
                    h.get[String]("defaultBranch").getOrElse("main"),
                    h.get[String]("description").getOrElse("")
                  )
                ).toOption
              )
            })
      }
      .handleError(e => Left(s"リポジトリの一覧を取れませんでした: ${e.getMessage}"))
}
