package skakapo.api

import sbirds.http.SecretRewrap.Column

/** 起動のときに今の鍵の v2 に書き直す列（文脈は skakapo.auth.SecretContext と同じ表・列・行の鍵）. */
object SecretColumns {
  private val connection = List("user_id", "service_id")

  val all: List[Column] = List(
    Column("service", "oauth_secret"),
    Column("service", "agent_token"),
    Column("git_account", "token"),
    Column("cloud_credential", "secret"),
    Column("connection", "token", connection),
    Column("connection", "refresh", connection)
  )
}
