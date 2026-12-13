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

/** 管理画面: クラウドの資格情報. */
final class AdminCloudRoutes(config: ConfigStore,
                             clouds: skakapo.agent.CloudClients,
                             protected val box: Option[SecretBox],
                             val sessions: SessionAuth,
                             devUrls: Boolean) extends AdminSupport {
  private val checks = new AdminChecks(devUrls)
  import checks.*

  val routes: HttpRoutes[IO] = HttpRoutes.of[IO] {
    case req @ GET -> Root / "api" / "admin" / "cloud-credentials" => getAdminCloudCredentials(req)
    case req @ POST -> Root / "api" / "admin" / "cloud-credentials" => postAdminCloudCredentials(req)
    case req @ PUT -> Root / "api" / "admin" / "cloud-credentials" / UuidVar(id) => putAdminCloudCredential(req, id)
    case req @ DELETE -> Root / "api" / "admin" / "cloud-credentials" / UuidVar(id) =>
      deleteAdminCloudCredential(req, id)
  }

  private def getAdminCloudCredentials(req: Request[IO]): IO[Response[IO]] =
    admin(req)(_ => config.cloudCredentials().flatMap(Ok(_)))

  private def postAdminCloudCredentials(req: Request[IO]): IO[Response[IO]] =
    admin(req)(_ => body[CloudCredentialReq](req)(saveCloud(None, _)))

  private def putAdminCloudCredential(req: Request[IO], id: UUID): IO[Response[IO]] =
    admin(req)(_ => body[CloudCredentialReq](req)(saveCloud(Some(id), _)))

  private def deleteAdminCloudCredential(req: Request[IO], id: UUID): IO[Response[IO]] =
    admin(req)(_ =>
      config.deleteCloudCredential(id).ifM(clouds.forget(id) *> NoContent(), err(ErrorCode.CloudCredentialNotFound))
    )

  /**
   * クラウドの資格情報を保存する. 保存する前に認証できるか確かめる（秘密を入れ直さないときは、保存してある秘密で確かめる）.
   * 確かめた結果（だれとして認証されたか）は identity で返す.
   */
  private def saveCloud(id: Option[UUID], r: CloudCredentialReq): IO[Response[IO]] =
    valid(checkCloud(r, id.isEmpty)) { x =>
      // 新しく作るときの ID（暗号化の文脈に使う）
      val rowId = id.getOrElse(UUID.randomUUID())
      val probe = CloudCredentialDto(
        id.getOrElse(ProbeId),
        x.name,
        x.provider,
        x.config,
        true,
        x.notes,
        x.enabled,
        access = x.access,
        groups = x.groups
      )
      probeAndSave(
        id,
        x.secrets.map(_.asJson.noSpaces),
        SecretContext.cloud(rowId),
        id.flatTraverse(i =>
          config.cloudSecret(i).map(_.flatMap(e => box.flatMap(_.decrypt(e, SecretContext.cloud(i)))))
        ),
        clouds.probe(probe, _),
        // AWS は確かめで分かったアカウント ID を覚える（S3 を自分のアカウントのバケットに限るため. 分からなければ保存しない）
        (enc, who) =>
          (x.provider, clouds.accountIdOf(who)) match {
            case (CloudProvider.Aws, None) => IO.pure(Left(s"AWS のアカウント ID を確かめられませんでした（$who）"))
            case (_, acct) =>
              config.saveCloudCredential(id, x.copy(config = x.config ++ acct.map(clouds.AccountId -> _)), enc, rowId)
                .flatTap(_.traverse_(c => clouds.forget(c.id))).map(_.map(_.copy(identity = Some(who))))
          }
      )
    }
}
