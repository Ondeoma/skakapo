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

/** 管理画面: 連携するサービス（URL・MCP・OAuth のクライアント・エージェント専用アカウント）. */
final class AdminServiceRoutes(config: ConfigStore,
                               conns: skakapo.agent.Connections,
                               protected val box: Option[SecretBox],
                               val sessions: SessionAuth,
                               devUrls: Boolean) extends AdminSupport {
  private val checks = new AdminChecks(devUrls)
  import checks.*

  val routes: HttpRoutes[IO] = HttpRoutes.of[IO] {
    case req @ GET -> Root / "api" / "admin" / "services" => getAdminServices(req)
    case req @ POST -> Root / "api" / "admin" / "services" => postAdminServices(req)
    case req @ PUT -> Root / "api" / "admin" / "services" / UuidVar(id) => putAdminService(req, id)
    case req @ DELETE -> Root / "api" / "admin" / "services" / UuidVar(id) => deleteAdminService(req, id)
  }

  private def getAdminServices(req: Request[IO]): IO[Response[IO]] =
    admin(req)(_ => config.services().flatMap(Ok(_)))

  private def postAdminServices(req: Request[IO]): IO[Response[IO]] =
    admin(req)(_ => body[ServiceReq](req)(r => valid(checkService(r))(saveService(None, _))))

  private def putAdminService(req: Request[IO], id: UUID): IO[Response[IO]] =
    admin(req)(_ => body[ServiceReq](req)(r => valid(checkService(r))(saveService(Some(id), _))))

  private def deleteAdminService(req: Request[IO], id: UUID): IO[Response[IO]] =
    admin(req)(_ =>
      config.deleteService(id).ifM(conns.forgetService(id) *> NoContent(), err(ErrorCode.ServiceNotFound))
    )

  /**
   * サービスを保存する. エージェント専用アカウントのキーを新しく入れたら、MCP のツールの一覧を読めるかで確かめ、
   * 読めたツールをシステムとして覚える（だれも連携していなくても、エージェントが使えるように）.
   */
  private def saveService(id: Option[UUID], r: ServiceReq): IO[Response[IO]] =
    id.flatTraverse(config.service).flatMap { before =>
      val newAgentToken = r.agentToken.map(_.trim).filter(_.nonEmpty)
      // 新しく作るときの ID（暗号化の文脈に使う）
      val rowId = id.getOrElse(UUID.randomUUID())
      def host(u: String) = skakapo.agent.GitAuth.origin(u)
      // 送り先（MCP・トークンの URL）を変えたのに秘密を入れ直さないときは断る（保存してある秘密を別のホストへ送らせない）
      val moved = before.flatMap { b =>
        if b.hasAgentToken && r.agentToken.isEmpty && host(b.mcpUrl) != host(r.mcpUrl) then
          Some("MCP の URL を変えたときは、エージェント専用アカウントのキーを入れ直してください")
        else if b.hasSecret && r.secret.isEmpty && host(b.oauth.tokenUrl) != host(r.oauth.tokenUrl) then
          Some("トークンの URL を変えたときは、シークレットを入れ直してください")
        else None
      }
      val check: IO[Either[String, Unit]] = newAgentToken.fold(IO.pure(Right(()))) { t =>
        val probe = ServiceDto(
          id.getOrElse(ProbeId),
          r.key,
          r.name,
          r.kind,
          r.baseUrl,
          r.mcpUrl,
          "",
          "",
          r.oauth,
          false,
          false,
          true,
          0
        )
        conns.probe(probe, t).map(_.bimap(e => s"エージェント専用アカウントのキーで ${r.name} の MCP に接続できませんでした: $e", _ => ()))
      }
      valid(moved.toLeft(()).flatMap(_ =>
        (
          secretField(r.secret, "シークレット", SecretContext.serviceOauth(rowId)),
          secretField(r.agentToken, "エージェント専用アカウントのキー", SecretContext.serviceAgent(rowId))
        ).tupled
      )) {
        (sec, agent) =>
          check.flatMap(valid(_) { _ =>
            // 保存したら、専用アカウントのツールの一覧を忘れる. 新しいキーなら読んで覚え直す.
            // 送り先（MCP・トークン・サービスの URL）のホストが変わったら、利用者の連携を全員分外す（利用者のトークンを新しい送り先へ送らない）
            val hostsMoved = before.exists(b =>
              host(b.mcpUrl) != host(r.mcpUrl) || host(b.oauth.tokenUrl) != host(r.oauth.tokenUrl) ||
                host(b.baseUrl) != host(r.baseUrl)
            )
            saved(id)(config.saveService(id, r, sec, agent, rowId).flatMap(_.flatTraverse(sid =>
              ((if hostsMoved then conns.disconnectAll(sid) else conns.forget(conns.AgentKey, sid)) *>
                config.service(sid))
                .flatTap(s =>
                  (s, newAgentToken).tupled.traverse_((s, t) => conns.learnTools(s, t).attempt.void)
                )
                .map(_.toRight("サービスが見つかりません"))
            )))
          })
      }
    }
}
