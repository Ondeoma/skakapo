package skakapo.agent

import cats.effect.*

import java.util.UUID
import scala.util.Try

/**
 * ノードのメモリの覚え（GitApps・CloudClients のトークン、Connections のツールの一覧）を忘れたことを、ほかのノードに知らせる口.
 * 複数台の構成で、あるノードで秘密を変えた・消した・連携を外したあとも、ほかのノードが古いトークン・一覧を使い続けないように、
 * 知らせを PostgreSQL の LISTEN/NOTIFY（sbirds.db.PgBus の Channel）で全ノードに配り、受けたノードも忘れる（CacheNotice.forgetLocal）.
 * 知らせなし（none）なら、そのノードで忘れるだけ（テスト・1 台）.
 */
final class CacheNotice(publish: String => IO[Unit]) {
  def send(key: CacheNotice.Key): IO[Unit] = publish(key.encode)
}

object CacheNotice {

  val Channel = "skakapo_cache"

  val none: CacheNotice = new CacheNotice(_ => IO.unit)

  /** 忘れるもの. */
  enum Key {
    case GitAccount(
      id: UUID)
    case Cloud(
      id: UUID)
    case Service(
      id: UUID)
    case Connection(
      userId: UUID,
      serviceId: UUID)

    def encode: String = this match {
      case GitAccount(id) => s"git:$id"
      case Cloud(id) => s"cloud:$id"
      case Service(id) => s"service:$id"
      case Connection(u, s) => s"conn:$u:$s"
    }
  }

  def decode(s: String): Option[Key] = {
    def id(x: String) = Try(UUID.fromString(x)).toOption
    s.split(':').toList match {
      case "git" :: x :: Nil => id(x).map(Key.GitAccount(_))
      case "cloud" :: x :: Nil => id(x).map(Key.Cloud(_))
      case "service" :: x :: Nil => id(x).map(Key.Service(_))
      case "conn" :: u :: x :: Nil => (id(u), id(x)) match {
          case (Some(a), Some(b)) => Some(Key.Connection(a, b))
          case _ => None
        }
      case _ => None
    }
  }

  /** 届いた知らせで、このノードの覚えを忘れる（知らせ直さない）. */
  def forgetLocal(key: Key, apps: GitApps, clouds: CloudClients, conns: Connections): IO[Unit] = key match {
    case Key.GitAccount(id) => apps.forgetLocal(id)
    case Key.Cloud(id) => clouds.forgetLocal(id)
    case Key.Service(id) => conns.forgetServiceLocal(id)
    case Key.Connection(u, s) => conns.forgetLocal(u, s)
  }

  /** 全部忘れる（知らせを受ける接続が切れていた後. その間の知らせは失われているため）. */
  def forgetAll(apps: GitApps, clouds: CloudClients, conns: Connections): IO[Unit] =
    apps.forgetAll *> clouds.forgetAll *> conns.forgetAll
}
