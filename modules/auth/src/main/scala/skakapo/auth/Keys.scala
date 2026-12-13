package skakapo.auth

import java.util.UUID

/** skakapo の API トークン（見分けやすいよう skakapo_ で始める）. */
object ApiKeys extends sbirds.auth.ApiKeys("skakapo_")

/** skakapo の秘密の値の暗号化（鍵の salt は skakapo 固有. 変えると保存済みの値を復号できなくなる）. */
object SecretBox {
  def apply(secret: String, previous: List[String] = Nil): sbirds.auth.SecretBox =
    new sbirds.auth.SecretBox(secret, "skakapo-secret-box:", previous)
}

type SecretBox = sbirds.auth.SecretBox

/**
 * 暗号化した列ごとの文脈（AAD）. 書くときと読むときで同じものを使う（別の行・列に写した暗号文は開けない）.
 * 起動のときの書き直し（app の SecretColumns）も、同じ表・列・行の鍵にする.
 */
object SecretContext {
  private def of(table: String, column: String, key: Any): String = sbirds.auth.SecretBox.context(table, column, key)

  def serviceOauth(id: UUID): String = of("service", "oauth_secret", id)
  def serviceAgent(id: UUID): String = of("service", "agent_token", id)
  def gitAccount(id: UUID): String = of("git_account", "token", id)
  def cloud(id: UUID): String = of("cloud_credential", "secret", id)
  def connectionToken(userId: UUID, serviceId: UUID): String = of("connection", "token", s"$userId:$serviceId")
  def connectionRefresh(userId: UUID, serviceId: UUID): String = of("connection", "refresh", s"$userId:$serviceId")
}
