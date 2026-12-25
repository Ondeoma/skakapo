package skakapo.api

import cats.effect.*
import io.circe.Json
import sbirds.auth.{IdpProfile, UserEventHandler}
import skakapo.db.UserStore

/**
 * IdP（sruru）で使えなくなった・戻った・値が変わった利用者の処理（知らせ `/auth/user-events` と 1 日 1 回の照らし合わせから呼ばれる）.
 * 止める: 印（idp_revoked_at）を付け、画面のセッションを消し、待っている実行を取り消し、動いている実行に取り消しを頼む.
 * API トークン（OAuth の連携で発行した下書き用のもの・MCP も）・各サービスとの連携（保存したトークン）は消さず、
 * 使うたびに印を見て断る. エージェントも、止めた人の新しい実行を始めない（Runner）.
 * 戻す: IdP で止めた印だけを外す（管理者が付けた disabled は変えない）. どちらも何度呼ばれても同じ結果で、知らない sub は何もしない.
 * 値が変わった: 名前・メールアドレス・アイコンの URL を、ログインを待たずに合わせる.
 */
final class IdpUserEvents(users: UserStore) extends UserEventHandler {

  def revoked(sub: String, reason: String): IO[Unit] = users.idpRevoke(sub, reason)

  def restored(sub: String): IO[Unit] = users.idpRestore(sub)

  override def updated(sub: String, claims: Json): IO[Unit] = users.updateFromIdp(sub, IdpProfile.of(claims))
}
