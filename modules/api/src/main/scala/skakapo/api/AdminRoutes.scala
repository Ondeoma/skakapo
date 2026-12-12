package skakapo.api

import cats.effect.*
import cats.syntax.all.*
import io.circe.Json
import io.circe.syntax.*
import org.http4s.*
import org.http4s.circe.CirceEntityCodec.*
import skakapo.auth.SecretBox
import skakapo.agent.Runner
import skakapo.core.ErrorCode
import skakapo.core.Prompt
import skakapo.db.*
import skakapo.shared.*

import java.util.UUID

/**
 * 管理画面: エージェントの設定（前提のコンテキスト・モデル・承認）・クレジット・利用者と利用者の種類・依頼の種類・ノードの様子.
 * サービス・リポジトリと共有アカウント・クラウドの資格情報は、それぞれ AdminServiceRoutes・AdminRepoRoutes・AdminCloudRoutes.
 * devUrls は開発（DEV_LOGIN）のとき: 管理者が入れる URL に http:// と手元のアドレスも許す.
 */
final class AdminRoutes(config: ConfigStore,
                        users: UserStore,
                        nodes: NodeStore,
                        runner: Runner,
                        conns: skakapo.agent.Connections,
                        hosts: skakapo.agent.GitHosts,
                        clouds: skakapo.agent.CloudClients,
                        protected val box: Option[SecretBox],
                        agentReady: Boolean,
                        val sessions: SessionAuth,
                        creditStore: CreditStore,
                        devUrls: Boolean) extends AdminSupport {
  private val checks = new AdminChecks(devUrls)
  import checks.*

  private val own: HttpRoutes[IO] = HttpRoutes.of[IO] {
    case req @ GET -> Root / "api" / "admin" / "settings" => getAdminSettings(req)
    case req @ PUT -> Root / "api" / "admin" / "settings" => putAdminSettings(req)
    case req @ GET -> Root / "api" / "admin" / "prompt" => getAdminPrompt(req)
    case req @ GET -> Root / "api" / "admin" / "stats" => getAdminStats(req)
    case req @ GET -> Root / "api" / "admin" / "credits" => getAdminCredits(req)
    case req @ PUT -> Root / "api" / "admin" / "credits" / UuidVar(uid) => putAdminCredit(req, uid)
    case req @ GET -> Root / "api" / "admin" / "user-groups" => getAdminUserGroups(req)
    case req @ POST -> Root / "api" / "admin" / "user-groups" => postAdminUserGroups(req)
    case req @ PUT -> Root / "api" / "admin" / "user-groups" / UuidVar(id) => putAdminUserGroup(req, id)
    case req @ DELETE -> Root / "api" / "admin" / "user-groups" / UuidVar(id) => deleteAdminUserGroup(req, id)
    case req @ GET -> Root / "api" / "admin" / "users" => getAdminUsers(req)
    case req @ PUT -> Root / "api" / "admin" / "users" / UuidVar(id) / "group" => putAdminUserAssignedGroup(req, id)
    case req @ PUT -> Root / "api" / "admin" / "users" / UuidVar(id) / "disabled" => putAdminUserDisabled(req, id)
    case req @ GET -> Root / "api" / "admin" / "request-types" => getAdminRequestTypes(req)
    case req @ POST -> Root / "api" / "admin" / "request-types" => postAdminRequestTypes(req)
    case req @ PUT -> Root / "api" / "admin" / "request-types" / UuidVar(id) => putAdminRequestType(req, id)
    case req @ DELETE -> Root / "api" / "admin" / "request-types" / UuidVar(id) => deleteAdminRequestType(req, id)
  }

  val routes: HttpRoutes[IO] =
    own <+> new AdminServiceRoutes(config, conns, box, sessions, devUrls).routes <+>
      new AdminRepoRoutes(config, hosts, box, sessions, devUrls).routes <+>
      new AdminCloudRoutes(config, clouds, box, sessions, devUrls).routes

  private def getAdminSettings(req: Request[IO]): IO[Response[IO]] =
    admin(req)(_ =>
      (config.agent, config.trackers).flatMapN((a, t) => Ok(AdminSettingsDto(a, t, agentReady)))
    )

  private def putAdminSettings(req: Request[IO]): IO[Response[IO]] =
    admin(req)(u =>
      body[AdminSettingsReq](req)(r =>
        valid(checkAgent(r.agent)) { a =>
          valid(checkTrackers(r.trackers)) { ts =>
            config.saveSetting("agent", a, u.id) *> config.saveSetting("trackers", ts, u.id) *>
              Ok(AdminSettingsDto(a, ts, agentReady))
          }
        }
      )
    )

  private def getAdminPrompt(req: Request[IO]): IO[Response[IO]] = {
    // 管理者の依頼で見える前提（クラウドの資格情報は、管理者が使えるもの）
    admin(req)(_ =>
      (runner.knowledge, config.cloudCredentials(enabledOnly = true)).flatMapN((k, cs) =>
        Ok(Json.obj("text" -> Prompt.stable(k.copy(clouds = cs.filter(_.usableBy(true, None)))).asJson))
      )
    )
  }

  private def getAdminStats(req: Request[IO]): IO[Response[IO]] =
    admin(req)(_ => nodes.stats.flatMap(Ok(_)))

  private def getAdminCredits(req: Request[IO]): IO[Response[IO]] =
    admin(req)(_ =>
      (config.agent, creditStore.perUser, creditStore.totals).flatMapN {
        (a, rows, mt) =>
          {
            val (month, total) = mt
            Ok(AdminCreditsDto(
              month,
              total,
              rows.map((u, used, runs, ov) => UserCreditDto(u.brief, used, ov.getOrElse(a.defaultUserCapUsd), ov, runs))
            ))
          }
      }
    )

  private def putAdminCredit(req: Request[IO], uid: UUID): IO[Response[IO]] =
    admin(req)(me =>
      body[UserCapReq](req)(r =>
        if r.useDefault then creditStore.clearCap(uid) *> NoContent()
        else valid(usd(r.capUsd, "上限"))(c => creditStore.setCap(uid, c, me.id) *> NoContent())
      )
    )

  private def getAdminUserGroups(req: Request[IO]): IO[Response[IO]] =
    admin(req)(_ => config.userGroups.flatMap(Ok(_)))

  private def postAdminUserGroups(req: Request[IO]): IO[Response[IO]] =
    admin(req)(_ =>
      body[UserGroupReq](req)(r => valid(checkGroup(r))(x => saved(None)(config.saveUserGroup(None, x))))
    )

  private def putAdminUserGroup(req: Request[IO], id: UUID): IO[Response[IO]] =
    admin(req)(_ =>
      body[UserGroupReq](req)(r => valid(checkGroup(r))(x => saved(Some(id))(config.saveUserGroup(Some(id), x))))
    )

  private def deleteAdminUserGroup(req: Request[IO], id: UUID): IO[Response[IO]] =
    admin(req)(_ => config.deleteUserGroup(id).ifM(NoContent(), err(ErrorCode.UserGroupNotFound)))

  private def getAdminUsers(req: Request[IO]): IO[Response[IO]] =
    admin(req)(_ =>
      (users.listAll, config.userGroups).flatMapN((us, gs) =>
        Ok(us.map(u =>
          AdminUserDto(
            u.brief,
            u.isAdmin,
            u.idpGroups,
            u.groupId,
            UserGroups.resolve(u.groupId, u.idpGroups, gs).map(_.label),
            u.disabled,
            u.idpRevoked
          )
        ))
      )
    )

  /** 利用者を止める・戻す（止めると、セッション・API トークン・連携・待っている実行を消す. 自分は止められない）. */
  private def putAdminUserDisabled(req: Request[IO], id: UUID): IO[Response[IO]] =
    admin(req)(me =>
      body[DisableUserReq](req) { r =>
        if r.disabled && id == me.id then err(ErrorCode.CannotDisableSelf)
        else
          users.setDisabled(id, r.disabled, me.id).ifM(NoContent(), err(ErrorCode.UserNotFound))
      }
    )

  private def putAdminUserAssignedGroup(req: Request[IO], id: UUID): IO[Response[IO]] =
    admin(req)(_ =>
      body[AssignGroupReq](req) { r =>
        config.userGroups.flatMap { gs =>
          if r.groupId.exists(g => !gs.exists(_.id == g)) then err(ErrorCode.AssignedGroupNotFound)
          else users.assignGroup(id, r.groupId).ifM(NoContent(), err(ErrorCode.UserNotFound))
        }
      }
    )

  private def getAdminRequestTypes(req: Request[IO]): IO[Response[IO]] =
    admin(req)(_ => config.requestTypes().flatMap(Ok(_)))

  private def postAdminRequestTypes(req: Request[IO]): IO[Response[IO]] =
    admin(req)(_ =>
      body[RequestTypeReq](req)(r => valid(checkType(r))(x => saved(None)(config.saveRequestType(None, x))))
    )

  private def putAdminRequestType(req: Request[IO], id: UUID): IO[Response[IO]] =
    admin(req)(_ =>
      body[RequestTypeReq](req)(r => valid(checkType(r))(x => saved(Some(id))(config.saveRequestType(Some(id), x))))
    )

  private def deleteAdminRequestType(req: Request[IO], id: UUID): IO[Response[IO]] =
    admin(req)(_ => config.deleteRequestType(id).ifM(NoContent(), err(ErrorCode.RequestTypeNotFound)))
}
