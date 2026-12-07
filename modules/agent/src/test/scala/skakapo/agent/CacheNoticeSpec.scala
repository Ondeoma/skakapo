package skakapo.agent

import cats.effect.*
import munit.CatsEffectSuite
import org.http4s.HttpApp
import org.http4s.client.Client

import java.util.UUID

/** CacheNotice: ノードのメモリの覚えを忘れたことを、ほかのノードに知らせる. */
class CacheNoticeSpec extends CatsEffectSuite {

  private val http = Client.fromHttpApp(HttpApp.notFound[IO])

  test("知らせの鍵は文字にして読み戻せる. 読めない文字は捨てる") {
    val (a, b) = (UUID.randomUUID(), UUID.randomUUID())
    val keys = List(
      CacheNotice.Key.GitAccount(a),
      CacheNotice.Key.Cloud(a),
      CacheNotice.Key.Service(b),
      CacheNotice.Key.Connection(a, b)
    )
    keys.foreach(k => assertEquals(CacheNotice.decode(k.encode), Some(k)))
    List("", "git", "git:x", "conn:" + a, "other:" + a, s"cloud:$a:$b").foreach(s =>
      assertEquals(CacheNotice.decode(s), None, s)
    )
  }

  test("忘れたら（forget）ほかのノードに知らせ、知らせを受けて忘れる（forgetLocal）ときは知らせ直さない") {
    for {
      sent <- Ref.of[IO, List[String]](Nil)
      notice = new CacheNotice(p => sent.update(_ :+ p))
      clouds = new CloudClients(http, notice)
      hosts = new GitHosts(http, notice)
      id = UUID.randomUUID()
      _ <- clouds.forget(id) *> hosts.apps.forget(id)
      _ <- clouds.forgetLocal(id) *> hosts.apps.forgetLocal(id) *> clouds.forgetAll *> hosts.apps.forgetAll
      got <- sent.get
    } yield assertEquals(got, List(s"cloud:$id", s"git:$id"))
  }
}
