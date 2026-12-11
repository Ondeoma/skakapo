package skakapo.agent

import cats.data.EitherT
import cats.effect.*
import cats.effect.std.{Semaphore, Supervisor}
import cats.syntax.all.*
import sbirds.observe.{Log, Metrics}
import skakapo.core.ErrorCode

import java.nio.charset.StandardCharsets
import java.nio.file.{Files, LinkOption, Path}
import java.security.MessageDigest
import java.time.Instant
import scala.concurrent.duration.*
import scala.jdk.CollectionConverters.*

/**
 * ノードに置くリポジトリの控え（bare のミラー. WORK_DIR/mirrors/<URL のハッシュ>.git）. 会話をまたいで使い回す.
 *  - できあがったミラーがあれば、取り出しのたびに依頼者の資格情報で fetch し（その人がいまも読めるかを確かめる）、そこから作業場所を作る.
 *  - なければ、作業場所は浅く取り出し、ミラーは裏で全履歴を取る（初動を待たせない）. 作りかけは一時の場所に置き、できたら名前を変える.
 *  - 資格情報は、その実行のあいだだけ使う（ミラーの config には URL だけを書く）.
 *  - 会話の作業場所（/workspace）の外に置くので、エージェントのツールからは見えない.
 */
final class Mirrors private (val base: Path,
                             val maxBytes: Long,
                             locks: Ref[IO, Map[String, Semaphore[IO]]],
                             building: Ref[IO, Set[String]],
                             supervisor: Supervisor[IO]) {

  private val git = new Workspace(base)

  /** URL ごとのミラーの場所. */
  def dirOf(url: String): Path = base.resolve(s"${Mirrors.key(url)}.git")

  private def lock(url: String): IO[Semaphore[IO]] = {
    val k = Mirrors.key(url)
    Semaphore[IO](1).flatMap(fresh => locks.modify(m => m.get(k).fold((m + (k -> fresh), fresh))(s => (m, s))))
  }

  /** できあがったミラーがあるか. */
  def ready(url: String): IO[Boolean] =
    IO.blocking(Files.isDirectory(dirOf(url).resolve("objects"), LinkOption.NOFOLLOW_LINKS))

  /** 使った印（掃除で、使われていないミラーを見分ける）. */
  private def touch(dir: Path): IO[Unit] =
    IO.blocking(scala.util.Try(Files.setLastModifiedTime(
      dir,
      java.nio.file.attribute.FileTime.from(Instant.now())
    ))).void

  /**
   * ミラーを最新にしてから、作業場所（ws の name. 同じディスクならハードリンクで、ほぼ一瞬）に取り出す.
   * 作業場所の origin は本当の URL に向け直す（push・取り込みは今までどおり origin に資格情報付きで行う）.
   * None: できあがったミラーがない（呼び出し側が浅く取り出す）. Some(Left): 取り込めなかった（権限がないなど）.
   */
  def cloneTo(url: String, auth: Option[GitAuth], ws: Workspace, name: String, branch: String)
    : IO[Option[Either[String, Unit]]] =
    lock(url).flatMap(_.permit.use { _ =>
      val dir = dirOf(url)
      ready(url).flatMap {
        case false => IO.pure(None)
        case true =>
          (for {
            _ <-
              Mirrors.run(git.gitBare(dir, auth, 5.minutes, "fetch", "--prune", "--no-tags", "origin"), "git fetch（控え）")
            _ <- Mirrors.run(
              ws.git(ws.root, None, 5.minutes, "clone", "--no-tags", "--branch", branch, dir.toString, name),
              "git clone（控えから）"
            )
            _ <-
              Mirrors.run(ws.git(ws.repoDir(name), None, 30.seconds, "remote", "set-url", "origin", url), "git remote")
            _ <- EitherT.liftF(touch(dir))
          } yield ()).value.map(Some(_))
      }
    })

  /** まだなければ、裏でミラーを作り始める（同じ URL を二重には作らない）. すぐに戻る. */
  def buildInBackground(url: String, auth: Option[GitAuth]): IO[Unit] =
    ready(url).ifM(IO.unit, supervisor.supervise(build(url, auth)).void)

  /** ミラーを作る（なければ）か、最新にする（あれば）. 起動のときの温めで使う（使ったことにするので、温める対象は掃除で消えない）. */
  def refresh(url: String, auth: Option[GitAuth]): IO[Unit] =
    ready(url).ifM(
      lock(url).flatMap(_.permit.use(_ =>
        Mirrors.run(
          git.gitBare(dirOf(url), auth, 10.minutes, "fetch", "--prune", "--no-tags", "origin"),
          "git fetch（控え）"
        )
          .value.flatMap {
            case Left(e) => Log.report(ErrorCode.MirrorFailed, s"$url: $e")
            case Right(_) => touch(dirOf(url))
          }
      )),
      build(url, auth)
    )

  private def build(url: String, auth: Option[GitAuth]): IO[Unit] =
    building.modify(b => if b(url) then (b, false) else (b + url, true)).flatMap {
      case false => IO.unit
      case true =>
        lock(url).flatMap(_.permit.use { _ =>
          val dir = dirOf(url)
          val tmp = base.resolve(s"${Mirrors.key(url)}.git${Mirrors.TmpMark}${java.util.UUID.randomUUID()}")
          val steps = for {
            _ <- Mirrors.run(
              git.git(base, auth, 60.minutes, "clone", "--bare", "--no-tags", url, tmp.toString),
              "git clone（控え）"
            )
            // clone --bare は取り込みの範囲を書かないので、ブランチだけを取り込むようにする
            _ <- Mirrors.run(
              git.gitBare(tmp, None, 30.seconds, "config", "remote.origin.fetch", "+refs/heads/*:refs/heads/*"),
              "git config（控え）"
            )
            _ <- EitherT.liftF(IO.blocking { if !Files.exists(dir) then Files.move(tmp, dir) else () })
          } yield ()
          IO.blocking(Files.createDirectories(base)) *> IO.realTime.flatMap { start =>
            steps.value.flatMap {
              case Right(_) =>
                IO.realTime.flatMap(end =>
                  Metrics.count("skakapo.mirror.built") *>
                    Log.println(s"[skakapo] リポジトリの控えを作りました: $url（${(end - start).toSeconds}秒）")
                )
              case Left(e) => Log.report(ErrorCode.MirrorFailed, s"$url: $e")
            }
          } *> IO.blocking(if Files.exists(tmp, LinkOption.NOFOLLOW_LINKS) then Workspace.deleteTree(tmp))
        }).guarantee(building.update(_ - url))
    }.handleErrorWith(e => Log.report(ErrorCode.MirrorFailed, s"$url: $e", e))

  /**
   * 掃除: keep より長く使われていないミラーを消す. 合計が maxBytes を超えたら、古く使われたものから消す.
   * 使っている最中（ロックを取れない）のものは飛ばす.
   */
  def purge(keep: FiniteDuration, maxBytes: Long): IO[Unit] =
    IO.blocking {
      if !Files.isDirectory(base) then Nil
      else {
        val s = Files.list(base)
        try s.iterator().asScala.filter(p => Files.isDirectory(p, LinkOption.NOFOLLOW_LINKS)).toList
        finally s.close()
      }
    }.flatMap { all =>
      val (tmps, mirrors) = all.partition(_.getFileName.toString.contains(Mirrors.TmpMark))
      IO.blocking(mirrors.map(p => (p, Files.getLastModifiedTime(p).toInstant, Mirrors.size(p)))).flatMap { xs =>
        val old = Instant.now().minusMillis(keep.toMillis)
        val byAge = xs.filter(_._2.isBefore(old)).map(_._1)
        // 新しく使われた順に並べ、上限を超えた分（古いもの）を消す
        val bySize = xs.filterNot(x => byAge.contains(x._1)).sortBy(_._2).reverse
          .scanLeft((Option.empty[Path], 0L))((acc, x) => (Some(x._1), acc._2 + x._3)).drop(1)
          .collect { case (Some(p), total) if total > maxBytes => p }
        // 作りかけの一時の場所は、作っている最中でなければ消す（ノードを止めたときの残り）
        building.get.flatMap { b =>
          val busy = b.map(Mirrors.key)
          val staleTmps = tmps.filterNot(t => busy.exists(k => t.getFileName.toString.startsWith(k)))
          (byAge ++ bySize).distinct.traverse_ { p =>
            val k = p.getFileName.toString.stripSuffix(".git")
            locks.get.map(_.get(k)).flatMap {
              case Some(sem) => sem.tryPermit.use(ok => IO.whenA(ok)(IO.blocking(Workspace.deleteTree(p))))
              case None => IO.blocking(Workspace.deleteTree(p))
            }
          } *> staleTmps.traverse_(t => IO.blocking(Workspace.deleteTree(t)))
        }
      }
    }
}

object Mirrors {

  /** 作りかけの一時の場所の印（<キー>.git.tmp-<乱数>）. */
  val TmpMark = ".tmp-"

  /** ミラーを残す日数（合計の上限は MIRROR_MAX_GB）. */
  val Keep: FiniteDuration = 30.days

  /** 起動のときの温めで、同時に作る・更新する数. */
  val WarmParallel = 2

  def resource(workBase: Path, maxBytes: Long): Resource[IO, Mirrors] =
    Supervisor[IO](await = false).evalMap { sup =>
      (Ref.of[IO, Map[String, Semaphore[IO]]](Map.empty), Ref.of[IO, Set[String]](Set.empty)).mapN((l, b) =>
        new Mirrors(workBase.resolve("mirrors").toAbsolutePath.normalize(), maxBytes, l, b, sup)
      )
    }

  /** URL の SHA-256 の先頭 32 桁（URL をそのまま名前にしない）. */
  def key(url: String): String =
    MessageDigest.getInstance("SHA-256").digest(url.trim.getBytes(StandardCharsets.UTF_8)).map("%02x".format(_))
      .mkString.take(32)

  private def run(io: IO[(Int, String)], what: String): EitherT[IO, String, Unit] =
    EitherT(io.map {
      case (0, _) => Right(())
      case (c, out) => Left(s"$what に失敗しました（終了コード $c）:\n${out.take(3000)}")
    })

  private def size(p: Path): Long = {
    val s = Files.walk(p)
    try s.iterator().asScala.filter(f => Files.isRegularFile(f, LinkOption.NOFOLLOW_LINKS)).map(f =>
        scala.util.Try(Files.size(f)).getOrElse(0L)
      ).sum
    finally s.close()
  }
}
