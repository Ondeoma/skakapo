package skakapo.agent

import cats.effect.*
import cats.syntax.all.*
import io.circe.Decoder
import io.circe.parser.decode
import sbirds.observe.Log
import skakapo.core.Defaults
import skakapo.db.ConfigStore
import skakapo.shared.*

/**
 * 構築の道具（sbirds-deploy）が渡す sBirds シリーズの相手（環境変数 SBIRDS_SERVICES）で、サービスの設定を起動のたびに合わせる.
 * 合わせるのは URL・MCP の URL・OAuth（入口・クライアント・スコープ・シークレット）と有効にすること. 名前・説明・決まり・専用アカウントは管理者のまま.
 * 行が無ければ作る. 送り先のホストが変わったら、利用者の連携を全員分外す（利用者のトークンを新しい送り先へ送らない）.
 */
object ServiceSync {

  /** SBIRDS_SERVICES の 1 つ: [{"key":"skea","url":"https://skea.example.com","clientId":"skakapo","clientSecret":"…","scopes":["read","write"]}] */
  final case class Peer(key: String, url: String, clientId: String, clientSecret: String, scopes: List[String])

  private given Decoder[Peer] = Decoder.forProduct5("key", "url", "clientId", "clientSecret", "scopes")(Peer.apply)

  private val KeyPattern = "^[a-z][a-z0-9]{1,19}$".r

  /** 環境変数の値を読む（空なら合わせない）. */
  def parse(json: Option[String]): Either[String, List[Peer]] = json.map(_.trim).filter(_.nonEmpty) match {
    case None => Right(Nil)
    case Some(j) =>
      decode[List[Peer]](j).left.map(_ =>
        "SBIRDS_SERVICES は [{key, url, clientId, clientSecret, scopes}] の JSON の配列にしてください"
      ).flatMap { ps =>
        val bad = ps.collectFirst {
          case p if KeyPattern.findFirstIn(p.key).isEmpty => s"SBIRDS_SERVICES の key が正しくありません: ${p.key}"
          case p if !p.url.startsWith("https://") && !p.url.startsWith("http://localhost") =>
            s"SBIRDS_SERVICES の ${p.key} の url は https:// にしてください"
          case p if p.clientId.isEmpty || p.clientSecret.length < 16 =>
            s"SBIRDS_SERVICES の ${p.key} には clientId と clientSecret（16文字以上）を入れてください"
          case p if p.scopes.isEmpty => s"SBIRDS_SERVICES の ${p.key} の scopes が空です"
        }
        val dup =
          ps.groupBy(_.key).collectFirst { case (k, xs) if xs.size > 1 => s"SBIRDS_SERVICES の key が重なっています: $k" }
        bad.orElse(dup).toLeft(ps.map(p => p.copy(url = p.url.stripSuffix("/"))))
      }
  }

  /** 相手ごとに service の行を合わせる（APP_SECRET が無ければ、シークレットを入れられないので何もしない）. */
  def sync(config: ConfigStore,
           conns: Connections,
           box: Option[sbirds.auth.SecretBox],
           peers: List[Peer]): IO[Unit] =
    if peers.isEmpty then IO.unit
    else
      box match {
        case None => Log.println("[skakapo] WARNING: APP_SECRET が未設定のため、SBIRDS_SERVICES のサービスを設定できません")
        case Some(b) =>
          peers.traverse_ { p =>
            val seed = Defaults.services.find(_.key == p.key)
            val oauth =
              OAuthConfig(s"${p.url}/oauth/authorize", s"${p.url}/oauth/token", p.clientId, p.scopes.mkString(" "))
            config.syncService(
              p.key,
              seed.fold("")(_.description),
              p.url,
              s"${p.url}/mcp",
              oauth,
              id => b.encrypt(p.clientSecret, skakapo.auth.SecretContext.serviceOauth(id))
            )
              .flatMap { (id, moved) =>
                IO.whenA(moved)(conns.disconnectAll(id) *> Log.println(
                  s"[skakapo] ${p.key} の送り先が変わったので、利用者の連携を外しました"
                ))
              }
          } *> Log.println(s"[skakapo] SBIRDS_SERVICES: ${peers.map(_.key).mkString("・")} を設定しました")
      }
}
