package skakapo.api

import cats.effect.*
import cats.syntax.all.*
import io.circe.Json
import io.circe.syntax.*
import org.http4s.*
import org.http4s.circe.CirceEntityCodec.*
import skakapo.auth.{SecretBox, SecretContext}
import skakapo.core.ErrorCode
import skakapo.db.*
import skakapo.shared.*

import java.util.UUID

/** 管理画面: リポジトリと、Git の共有アカウント. */
final class AdminRepoRoutes(config: ConfigStore,
                            hosts: skakapo.agent.GitHosts,
                            protected val box: Option[SecretBox],
                            val sessions: SessionAuth,
                            devUrls: Boolean) extends AdminSupport {
  private val checks = new AdminChecks(devUrls)
  import checks.*

  val routes: HttpRoutes[IO] = HttpRoutes.of[IO] {
    case req @ GET -> Root / "api" / "admin" / "repositories" => getAdminRepositories(req)
    case req @ POST -> Root / "api" / "admin" / "repositories" => postAdminRepositories(req)
    case req @ PUT -> Root / "api" / "admin" / "repositories" / UuidVar(id) => putAdminRepository(req, id)
    case req @ GET -> Root / "api" / "admin" / "git-accounts" => getAdminGitAccounts(req)
    case req @ POST -> Root / "api" / "admin" / "git-accounts" => postAdminGitAccounts(req)
    case req @ PUT -> Root / "api" / "admin" / "git-accounts" / UuidVar(id) => putAdminGitAccount(req, id)
    case req @ DELETE -> Root / "api" / "admin" / "git-accounts" / UuidVar(id) => deleteAdminGitAccount(req, id)
    case req @ GET -> Root / "api" / "admin" / "git-accounts" / UuidVar(id) / "repos" => getGitAccountRepos(req, id)
    case req @ DELETE -> Root / "api" / "admin" / "repositories" / UuidVar(id) => deleteAdminRepository(req, id)
  }

  private def getAdminRepositories(req: Request[IO]): IO[Response[IO]] =
    admin(req)(_ => config.repositories().flatMap(Ok(_)))

  private def postAdminRepositories(req: Request[IO]): IO[Response[IO]] =
    admin(req)(_ => body[RepositoryReq](req)(r => validRepo(r)(x => saved(None)(config.saveRepository(None, x)))))

  private def putAdminRepository(req: Request[IO], id: UUID): IO[Response[IO]] =
    admin(req)(_ =>
      body[RepositoryReq](req)(r => validRepo(r)(x => saved(Some(id))(config.saveRepository(Some(id), x))))
    )

  private def deleteAdminRepository(req: Request[IO], id: UUID): IO[Response[IO]] =
    admin(req)(_ => config.deleteRepository(id).ifM(NoContent(), err(ErrorCode.RepositoryNotFound)))

  private def getAdminGitAccounts(req: Request[IO]): IO[Response[IO]] =
    admin(req)(_ => config.gitAccounts.flatMap(Ok(_)))

  private def postAdminGitAccounts(req: Request[IO]): IO[Response[IO]] =
    admin(req)(_ => body[GitAccountReq](req)(saveAccount(None, _)))

  private def putAdminGitAccount(req: Request[IO], id: UUID): IO[Response[IO]] =
    admin(req)(_ => body[GitAccountReq](req)(saveAccount(Some(id), _)))

  private def deleteAdminGitAccount(req: Request[IO], id: UUID): IO[Response[IO]] =
    admin(req)(_ =>
      config.deleteGitAccount(id).ifM(hosts.apps.forget(id) *> NoContent(), err(ErrorCode.GitAccountNotFound))
    )

  /**
   * 共有アカウントを保存する. GitHub App・OAuth コンシューマーは、保存する前に鍵・シークレットで認証できるか確かめる
   * （秘密を入れ直さないときは、保存してある秘密で確かめる）. 保存したら、覚えていたトークンを捨てる.
   */
  private def saveAccount(id: Option[UUID], r: GitAccountReq): IO[Response[IO]] =
    valid(checkAccount(r, id.isEmpty)) { x =>
      val newSecret = x.token.map(_.trim).filter(_.nonEmpty)
      // 新しく作るときの ID（暗号化の文脈に使う）
      val rowId = id.getOrElse(UUID.randomUUID())
      val probe = GitAccountDto(
        id.getOrElse(ProbeId),
        x.name,
        x.provider,
        x.apiUrl,
        x.username,
        true,
        x.authorName,
        x.authorEmail,
        x.authKind,
        x.appId,
        x.installationId
      )
      val bound =
        id.fold(IO.pure(List.empty[RepositoryDto]))(i => config.repositories().map(_.filter(_.accountId.contains(i))))
      (id.flatTraverse(config.gitAccountWithToken), bound).flatMapN {
        (before, repos) =>
          {
            // 送り先（ホストの種類・API の URL）を変えたのに秘密を入れ直さないときは断る（保存してある秘密を別のホストへ送らせない）.
            // 結び付けたリポジトリが新しい送り先のホストと違うときも断る（前のホストのリポジトリに新しい秘密を送らない）
            val moved = Option.when(newSecret.isEmpty && before.exists((b, _) =>
              b.provider != x.provider || b.apiUrl != x.apiUrl
            ))("送り先（ホストの種類・API の URL）を変えたときは、秘密を入れ直してください")
            val mismatch = accountHost(probe).flatMap(h =>
              repos.find(r => skakapo.agent.GitAuth.origin(r.url) != Some(h)).map(r =>
                s"結び付けたリポジトリ「${r.name}」のホストが、送り先（$h）と違います。先にリポジトリの結び付けを変えてください"
              )
            )
            valid(moved.orElse(mismatch).toLeft(())) { _ =>
              probeAndSave(
                id,
                newSecret,
                SecretContext.gitAccount(rowId),
                IO.pure(before.flatMap((_, enc) => box.flatMap(_.decrypt(enc, SecretContext.gitAccount(rowId))))),
                s =>
                  if x.authKind == GitAuthKind.Token then IO.pure(Right(""))
                  else hosts.apps.probe(probe, s, skakapo.agent.GitHosts.apiFor(x.provider, x.apiUrl, "")),
                (enc, _) => config.saveGitAccount(id, x, enc, rowId).flatTap(_.traverse_(a => hosts.apps.forget(a.id)))
              )
            }
          }
      }
    }

  /** 共有アカウントのトークンで見られるリポジトリ（spiwakawaka. 登録の候補）. トークンはこのアカウントのホストにだけ送る. */
  private def getGitAccountRepos(req: Request[IO], id: UUID): IO[Response[IO]] =
    admin(req)(_ =>
      config.gitAccountWithToken(id).flatMap {
        case None => err(ErrorCode.GitAccountNotFound)
        case Some((a, _)) if !GitProvider.listsRepos(a.provider) || accountHost(a).isEmpty =>
          err(ErrorCode.GitAccountReposUnsupported)
        case Some((a, enc)) =>
          box.flatMap(_.decrypt(enc, SecretContext.gitAccount(a.id))) match {
            case None => err(ErrorCode.SecretCheckFailed)
            case Some(token) =>
              hosts.spiwakawakaRepos(a.apiUrl, token).flatMap {
                case Right(xs) => Ok(xs)
                case Left(m) => err(ErrorCode.GitAccountReposFailed, m)
              }
          }
      }
    )

  /** リポジトリの確認（結び付ける共有アカウントがあること）. */
  private def validRepo(r: RepositoryReq)(f: RepositoryReq => IO[Response[IO]]): IO[Response[IO]] =
    valid(checkRepo(r))(x =>
      x.accountId.fold(f(x))(id =>
        config.gitAccountWithToken(id).flatMap {
          case None => err(ErrorCode.RepositoryGitAccountNotFound)
          // リポジトリのホストが共有アカウントのホストと違えば結び付けない（共有アカウントの秘密を別のホストへ送らせない）
          case Some((a, _)) => accountHost(a).filter(h => skakapo.agent.GitAuth.origin(x.url) != Some(h)) match {
              case Some(h) => err(ErrorCode.RepositoryHostMismatch, s"リポジトリのホストが、共有アカウント「${a.name}」のホスト（$h）と違います")
              case None => f(x)
            }
        }
      )
    )

  /** 共有アカウントの秘密を送ってよい git のホスト（None は決まらない: そのほか）. */
  private def accountHost(a: GitAccountDto): Option[String] = {
    val api = skakapo.agent.GitAuth.origin(a.apiUrl)
    a.provider match {
      case GitProvider.Github => Some(api.filter(_ != "https://api.github.com").getOrElse("https://github.com"))
      case GitProvider.Bitbucket =>
        Some(api.filter(_ != "https://api.bitbucket.org").getOrElse("https://bitbucket.org"))
      case GitProvider.Spiwakawaka => api
      case _ => None
    }
  }
}
