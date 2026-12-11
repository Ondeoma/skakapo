package skakapo.api

import cats.effect.*
import org.http4s.*
import org.http4s.circe.CirceEntityCodec.*
import sbirds.http.Errors
import skakapo.agent.Composer
import skakapo.shared.*

/**
 * 文章の下書き（ほかのサービスから. 例: skereru のメールの作成）. 画面のセッション・読み書きの API トークン・
 * 連携で発行した下書き用のトークン（compose）で使える.
 */
final class ComposeRoutes(composer: Composer, val sessions: SessionAuth) extends RouteSupport {

  val routes: HttpRoutes[IO] = HttpRoutes.of[IO] {
    case req @ POST -> Root / "api" / "compose" / "draft" => postDraft(req)
  }

  private def postDraft(req: Request[IO]): IO[Response[IO]] =
    composeUser(req)(u =>
      body[ComposeDraftReq](req)(r =>
        composer.draft(u.id, r).flatMap {
          case Left(e) => Errors.respond(e)
          case Right(d) => Ok(d)
        }
      )
    )
}
