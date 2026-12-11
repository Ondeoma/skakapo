package skakapo.db

import cats.effect.*
import cats.syntax.all.*
import doobie.*
import doobie.implicits.*
import doobie.postgres.implicits.*
import sbirds.oauth.OAuthCodeStore

import java.util.UUID

/**
 * ほかのサービスへの認可の、認可コード（oauth_code）と、認可で発行した API トークン（api_token の oauth_client 付きの行）.
 * 使用済みのコードがもう一度出されたら、盗まれた恐れがあるので、そのコードで発行したトークンを失効させる.
 */
final class OAuthStore(xa: Transactor[IO]) extends OAuthCodeStore(xa, OAuthStore.revokeIssued) {

  /** そのユーザーにそのクライアントが以前に発行したトークンを失効させ、新しいトークンを登録する. */
  def replaceToken(userId: UUID,
                   clientId: String,
                   name: String,
                   prefix: String,
                   hash: Array[Byte],
                   scope: String): IO[UUID] = tx {
    val id = UUID.randomUUID()
    sql"""update api_token set revoked_at = now() where user_id = $userId and oauth_client = $clientId and revoked_at is null""".update.run *>
      sql"""insert into api_token (id, user_id, name, prefix, token_hash, scope, oauth_client)
            values ($id, $userId, $name, $prefix, $hash, $scope, $clientId)""".update.run.as(id)
  }

  /** そのクライアントが発行したトークンを失効させる（なければ何もしない）. */
  def revokeToken(hash: Array[Byte], clientId: String): IO[Unit] = tx(
    sql"""update api_token set revoked_at = now()
          where token_hash = $hash and oauth_client = $clientId and revoked_at is null""".update.run.void
  )
}

object OAuthStore {

  def revokeIssued(codeHash: Array[Byte]): ConnectionIO[Unit] =
    sql"""update api_token t set revoked_at = now() from oauth_code c
          where c.code_hash = $codeHash and c.used_at is not null and t.user_id = c.user_id and t.oauth_client = c.client_id
            and t.revoked_at is null and t.created_at >= c.used_at""".update.run.void
}
