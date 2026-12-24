package skakapo.agent

import cats.effect.*
import cats.syntax.all.*
import cats.effect.implicits.*
import com.anthropic.errors.{AnthropicServiceException, RateLimitException}
import com.anthropic.models.messages.*
import io.circe.Json
import io.circe.syntax.*
import skakapo.core.*
import skakapo.db.*
import sbirds.observe.{Log, Metrics, Telemetry}
import sbirds.push.{PushMessage, PushService}
import skakapo.shared.*

import java.nio.file.Path
import scala.jdk.CollectionConverters.*
import scala.jdk.OptionConverters.*

/**
 * 1回の実行（利用者の発言から、エージェントが返事をするまで）を進める.
 * Claude の応答とツールの結果は1つごとに DB の transcript に保存するので、ノードが止まっても別のノードが続きから引き継げる.
 */
final class Runner(sessions: SessionStore,
                   users: UserStore,
                   config: ConfigStore,
                   connections: Connections,
                   claude: Option[Llm],
                   mcp: Mcp,
                   hosts: GitHosts,
                   push: Option[PushService],
                   workBase: Path,
                   credits: Credits,
                   box: Option[skakapo.auth.SecretBox],
                   clouds: CloudClients,
                   mirrors: Option[Mirrors] = None,
                   files: Option[ServiceFiles] = None,
                   publicUrl: String = "") {

  private val MaxResultChars = 30000

  /** 前提（サービス・ツール・リポジトリ）. ツールは覚えているもの（だれかが連携したときに読んだもの）を使う. */
  def knowledge: IO[Knowledge] =
    (config.agent, config.trackers, config.services(enabledOnly = true), config.repositories(enabledOnly = true))
      .mapN((a, t, ss, rs) => Knowledge(a, t, ss.map(s => s -> s.tools), rs))

  /**
   * 使えるサービス（トークンと、そのときのツール. 読めなかったサービスは理由を返す）.
   * 利用者が自分で連携していればその権限で、していなければ（期限が切れていれば）エージェント専用アカウントで使う.
   */
  private def linked(userId: java.util.UUID,
                     services: List[ServiceDto]): IO[(List[Linked], Option[(ServiceDto, String)], List[String])] =
    (connections.tokens(userId), connections.agentTokens).flatMapN((tokens, agents) =>
      services.parTraverseN(4) { s =>
        def use(t: String, viaAgent: Boolean) =
          connections.tools(if viaAgent then connections.AgentKey else userId, s, t).attempt.map {
            case Right(ts) => (Some(Linked(s, t, ts, viaAgent)), None, None)
            case Left(e) => (None, None, Some(s"${s.name}（ツールを読めません: ${Text.errMsg(e, 120)}）"))
          }
        (tokens.get(s.id), agents.get(s.id)) match {
          case (Some(Some(t)), _) if s.kind == ServiceKind.Github => IO.pure((None, Some(s -> t), None))
          case _ if s.mcpUrl.isEmpty || s.kind == ServiceKind.Github => IO.pure((None, None, None))
          case (Some(Some(t)), _) => use(t, viaAgent = false)
          case (_, Some(a)) => use(a, viaAgent = true)
          case (Some(None), None) => IO.pure((None, None, Some(s"${s.name}（連携の期限が切れました。画面の「連携」で連携し直してください）")))
          case _ => IO.pure((None, None, None))
        }
      }
    ).map(xs => (xs.flatMap(_._1), xs.flatMap(_._2).headOption, xs.flatMap(_._3)))

  /** 結果のない tool_use に結果を補う（texts は tool_use の ID ごとの文. 利用者が却下したものなど）. */
  private def repair(ms: List[MessageParam], texts: Map[String, String] = Map.empty): List[MessageParam] = {
    val enc = Jsons.encodeTranscript(ms)
    val fixed = Transcript.repair(enc, texts)
    if fixed == enc then ms else Jsons.decodeTranscript(fixed)
  }

  /**
   * リポジトリごとの書き込みの認証. 共有アカウントを結び付けたリポジトリはそのアカウント、なければ利用者の GitHub の連携
   * （利用者のトークンは、リポジトリのホストが GitHub のサービスのホストと同じときだけ使う. ほかのホストへ送らない）.
   */
  private def repoCreds(repos: List[RepositoryDto], github: Option[(ServiceDto, String)]): IO[Map[String, RepoCreds]] =
    // 共有アカウントは、リポジトリごとではなくアカウントごとに1回だけ読む
    repos.flatMap(
      _.accountId
    ).distinct.traverse(id => config.gitAccountWithToken(id).map(id -> _)).map(_.toMap).flatMap {
      accounts => repoCredsWith(repos, github, accounts)
    }

  private def repoCredsWith(
    repos: List[RepositoryDto],
    github: Option[(ServiceDto, String)],
    accounts: Map[java.util.UUID, Option[(GitAccountDto, String)]]): IO[Map[String, RepoCreds]] =
    repos.traverse { r =>
      r.accountId match {
        case Some(id) =>
          IO.pure(accounts.get(id).flatten).map(_.flatMap {
            (a, enc) =>
              box.flatMap(_.decrypt(enc, skakapo.auth.SecretContext.gitAccount(a.id))).map { secret =>
                val api = GitHosts.apiFor(a.provider, a.apiUrl, r.url)
                val author = Option.when(a.authorName.nonEmpty)(a.authorName ->
                  (if a.authorEmail.nonEmpty then a.authorEmail else Runner.NoEmail))
                val base = RepoCreds(
                  a.provider,
                  api,
                  GitAuth(if a.username.nonEmpty then a.username else GitProvider.defaultUser(a.provider), secret),
                  author,
                  shared = true,
                  a.name
                )
                // GitHub App・OAuth コンシューマーは、使う直前にトークンを発行する（作者の指定がなければ App のボット）
                r.name ->
                  (if a.authKind == GitAuthKind.Token then base
                   else
                     base.copy(
                       auth = GitAuth("", ""),
                       renew = Some(hosts.apps.token(a, secret, r, api).map(_.map(t =>
                         base.copy(auth = t.auth, author = author.orElse(t.author))
                       )))
                     ))
              }
          })
        case None =>
          IO.pure(github.filter((svc, _) =>
            Links.host(r.url).exists(h =>
              Links.host(if svc.baseUrl.nonEmpty then svc.baseUrl else "https://github.com").contains(h)
            )
          )
            .map((svc, t) =>
              r.name -> RepoCreds(
                GitProvider.Github,
                hosts.apiBase(svc.baseUrl),
                GitAuth("x-access-token", t),
                None,
                shared = false,
                "GitHub の連携"
              )
            ))
      }
    }.map(_.flatten.toMap)

  /**
   * リポジトリの控え（ミラー）を温める: 共有アカウントを結び付けた有効なリポジトリについて、なければ作り、あれば最新にする.
   * 共有アカウントのないリポジトリは、最初の依頼のときに作る（利用者の資格情報は、依頼の外では使わない）.
   */
  def warmMirrors: IO[Unit] =
    mirrors.traverse_ { m =>
      config.repositories(enabledOnly = true).map(_.filter(_.accountId.nonEmpty)).flatMap { repos =>
        repoCreds(repos, None).flatMap { creds =>
          repos.parTraverseN(Mirrors.WarmParallel) { r =>
            creds.get(r.name).traverse(_.fresh).flatMap {
              case Some(Right(c)) => m.refresh(r.url, Some(c.auth.copy(url = r.url)))
              case Some(Left(e)) => Log.report(ErrorCode.MirrorWarmFailed, s"${r.name}: $e")
              case None => IO.unit
            }
          }.void
        }
      }
    }

  /**
   * 会話に添付した表計算のファイルを、作業場所（/workspace/attachments/）に置く（表計算のツールで読み書きする）.
   * すでにあれば置かない（エージェントが直したものを、元に戻さないため）. 置けなくても実行は続ける.
   */
  private def placeAttachments(s: AgentSession, ws: Workspace): IO[Unit] =
    sessions.spreadsheetAttachments(s.id).flatMap(_.traverse_ { (id, name) =>
      IO.fromEither(ws.resolve(Sheets.attachmentPath(id, name)).left.map(new IllegalArgumentException(_))).flatMap(p =>
        IO.blocking(java.nio.file.Files.exists(p)).ifM(
          IO.unit,
          sessions.attachment(id, s.userId).flatMap(_.traverse_((_, _, data) =>
            IO.blocking {
              java.nio.file.Files.createDirectories(p.getParent)
              java.nio.file.Files.write(p, data)
            }.void
          ))
        )
      )
    }).handleErrorWith(e => Log.report(ErrorCode.AttachmentPlaceFailed, s"session ${s.id}: ${Text.errMsg(e, 300)}"))

  /** 実行する. cancelled は取り消しの合図（借りを延ばすときに分かる）. 終わった状態（done・failed・cancelled）と、失敗の理由を返す. */
  def run(r: Run, cancelled: IO[Boolean], node: String): IO[(String, Option[String])] =
    sessions.find(r.sessionId).flatMap {
      case None => IO.pure((RunStatus.Failed, Some("会話が見つかりません")))
      case Some(s) =>
        users.find(s.userId).flatMap {
          case None => IO.pure((RunStatus.Failed, Some("利用者が見つかりません")))
          // 管理者が止めた利用者の実行は動かさない（止めたときに待っていた実行・ノードが引き継いだ実行も）
          case Some(u) if u.disabled => fail(s, "この利用者は管理者に止められているため、作業できません。")
          // IdP（sruru）で使えなくなった利用者の実行も動かさない（止めたときに動いていた実行には取り消しを頼んである）
          case Some(u) if u.idpRevoked => fail(s, "この利用者は IdP で使えなくなっているため、作業できません。")
          case Some(u) => Telemetry.withUser(
              u.id.toString,
              u.name
            )(Telemetry.span("agent.run", "request_type" -> s.requestType)(go(r, s, u, cancelled, node)))
        }
    }

  private def go(r: Run, s: AgentSession, u: User, cancelled: IO[Boolean], node: String): IO[(String, Option[String])] =
    claude match {
      case None =>
        val msg = "Claude API のキー（ANTHROPIC_API_KEY）が設定されていないため、エージェントを動かせません。管理者に連絡してください。"
        fail(s, msg)
      case Some(cl) =>
        for {
          k0 <- knowledge
          group <- config.userGroups.map(UserGroups.resolve(u.groupId, u.idpGroups, _))
          // クラウドの資格情報: この利用者が使えるもので、秘密を復号できたものだけ（前提にも、それだけを書く）.
          // 管理者だけの資格情報は、画面から入れた実行にだけ渡す（API トークン・MCP から入れた実行には渡さない. 管理の API と同じ扱い）
          cloud <-
            config.enabledCloudCredentialsWithSecret.map(_.filter(_._1.usableBy(
              u.isAdmin && !r.viaToken,
              group.map(_.id)
            )).flatMap((c, enc) => box.flatMap(_.decrypt(enc, skakapo.auth.SecretContext.cloud(c.id))).map(c -> _)))
          k = k0.copy(clouds = cloud.map(_._1))
          rt <- config.requestType(s.requestType)
          all = k.services.map(_._1)
          lk <- linked(u.id, all)
          (ls, git, broken) = lk
          raw <- sessions.transcript(s.id)
          decided <- sessions.approvals(s.id)
          granted <- sessions.approvedTools(s.id)
          ms0 = Jsons.decodeTranscript(raw)
          uctx <- config.userContext(u.id)
          _ <- sessions.event(
            s.id,
            "status",
            Json.obj(
              "text" -> (if r.attempts > 1 then s"$node が続きから引き継ぎました" else s"$node が作業を始めました").asJson,
              "node" -> node.asJson
            )
          )
          _ <- broken.traverse_(b => note(s, "note", s"連携しているサービスのうち、$b"))
          ws = Workspace.forSession(workBase, s.id, mirrors)
          _ <- placeAttachments(s, ws)
          // 題名が仮のものなら、エージェントが set_title で決める（利用者が付けた題名は変えない）
          onTitle = Option.when(s.titleAuto)((t: String) => sessions.setTitle(s.id, t, byAgent = true).void)
          creds <- repoCreds(k.repos, git)
          linkHosts =
            (all.map(_.baseUrl) ++ k.repos.map(_.url) ++ List("https://github.com", "https://bitbucket.org")).flatMap(
              Links.host
            ).toSet
          tools = new Toolset(
            ls,
            k.repos,
            ws,
            creds,
            hosts,
            mcp,
            (u.name, u.email.getOrElse(Runner.NoEmail)),
            k.agent.allowWrites,
            onTitle,
            linkHosts,
            cloud,
            Some(clouds),
            ApprovalPolicy.of(k.agent, granted),
            files,
            Some((name, ct, data) =>
              sessions.saveOutput(s.id, u.id, name, ct, data).map(id =>
                s"${publicUrl.stripSuffix("/")}/api/attachments/$id"
              )
            ),
            k.agent.webFetch
          )
          connected = ls.filterNot(_.viaAgent).map(_.service.name) ++ git.map(_._1.name).toList
          viaAgent = ls.filter(_.viaAgent).map(l =>
            s"${l.service.name}（アカウント「${Option(l.service.agentAccount).filter(_.nonEmpty).getOrElse("エージェント専用")}」）"
          )
          system = List(
            Claude.cached(Prompt.stable(k)),
            Claude.text(Prompt.session(
              Who(u.name, u.email, u.timezone),
              connected,
              all.map(_.name).filterNot(n =>
                connected.contains(n) || ls.exists(l => l.viaAgent && l.service.name == n)
              ),
              rt,
              k.trackers,
              s.form,
              uctx,
              s.titleAuto,
              viaAgent,
              group
            ))
          )
          // 承認を待って止めた実行の続き: 最後の tool_use に結果がなく、その承認の記録がある
          pending = Transcript.trailingCalls(raw)
          resume = pending.exists(c => decided.contains(c.id))
          rejected = decided.collect { case (id, a) if a.decision == Approval.Rejected => id -> Runner.RejectedText }
          ms = if resume then repair(ms0.init, rejected) :+ ms0.last else repair(ms0, rejected)
          // 修復した（結果のない tool_use を補った）ときは全体を書き直す. 以後は末尾に足すだけ
          res <- (if ms.length == ms0.length && ms.zip(ms0).forall(_ eq _) then IO.pure(true)
                  else sessions.saveTranscript(s.id, Jsons.encodeTranscript(ms), r.id, node)).flatMap {
            case true if resume => useTools(cl, k.agent, s, r, system, tools, ms, pending, 0, cancelled, decided)
            case true => loop(cl, k.agent, s, r, system, tools, ms, 0, cancelled)
            case false => IO.pure((RunStatus.Cancelled, None))
          }
        } yield res
    }

  private def loop(cl: Llm,
                   a: AgentSettings,
                   s: AgentSession,
                   r: Run,
                   system: List[TextBlockParam],
                   tools: Toolset,
                   ms: List[MessageParam],
                   turn: Int,
                   cancelled: IO[Boolean]): IO[(String, Option[String])] =
    cancelled.flatMap {
      // 「止めました」は WorkerPool が書く（借りを失ったときは何も書かない）
      case true => IO.pure((RunStatus.Cancelled, None))
      case false if turn >= a.maxTurns =>
        note(s, "note", s"1回の実行のターンの上限（${a.maxTurns}）に達したので止めました。続けるには返事をしてください。")
          .as((RunStatus.Done, None))
      case false =>
        // 送る前に、クレジット（全体の予算・この利用者の上限など）と、この実行の費用の上限を確かめる
        (credits.blocked(s.userId, a), sessions.runCost(r.id)).flatMapN {
          case (Some(msg), _) => fail(s, msg)
          case (None, cost) if a.maxRunCostUsd.exists(cost >= _) =>
            note(
              s,
              "note",
              s"1回の実行の費用の上限（${Usd.fmt(a.maxRunCostUsd.getOrElse(0.0))}）に達したので止めました。続けるには返事をしてください。"
            ).as((RunStatus.Done, None))
          case _ => turnOnce(cl, a, s, r, system, tools, ms, turn, cancelled)
        }
    }

  private def turnOnce(cl: Llm,
                       a: AgentSettings,
                       s: AgentSession,
                       r: Run,
                       system: List[TextBlockParam],
                       tools: Toolset,
                       ms: List[MessageParam],
                       turn: Int,
                       cancelled: IO[Boolean]): IO[(String, Option[String])] = {
    val node = r.node.getOrElse("")
    // 実行をまだ持っているときだけ書く. 持っていなければ（ほかのノードに移った）、ここで抜ける
    def guarded(write: IO[Boolean])(rest: => IO[(String, Option[String])]) =
      write.flatMap(if _ then rest
      else Log.report(ErrorCode.RunLost, s"run ${r.id} on $node").as((RunStatus.Cancelled, None)))
    def append(m: MessageParam) = sessions.appendTranscript(s.id, Jsons.encodeTranscript(List(m)), r.id, node)
    cl.turn(a.model, a.maxTokens, a.effort, a.fallbacks, system, tools.definitions, ms).attempt.flatMap {
      case Left(e) => apiError(s, e)
      case Right(t) =>
        val m = t.message
        val next = ms :+ m.toParam()
        // server-side fallback で別のモデルが答えたときは、そのモデルの単価で数える
        val model = Option(m.model().asString()).filter(_.nonEmpty).getOrElse(a.model)
        val cost = Models.cost(model, t.inputTokens, t.outputTokens, t.cacheReadTokens, t.cacheWriteTokens)
        guarded(append(m.toParam())) {
          for {
            _ <- sessions.addUsage(
              r.id,
              s.userId,
              model,
              t.inputTokens,
              t.outputTokens,
              t.cacheReadTokens,
              t.cacheWriteTokens,
              cost
            )
            _ <- Metrics.add("skakapo.claude.cost_microusd", math.round(cost * 1000000), "model" -> model)
            _ <- Metrics.count("skakapo.claude.turns", "model" -> model)
            _ <- Metrics.add("skakapo.claude.tokens", t.inputTokens, "kind" -> "input")
            _ <- Metrics.add("skakapo.claude.tokens", t.outputTokens, "kind" -> "output")
            _ <- Metrics.add("skakapo.claude.tokens", t.cacheReadTokens, "kind" -> "cache_read")
            _ <- Metrics.add("skakapo.claude.tokens", t.cacheWriteTokens, "kind" -> "cache_write")
            _ <- m.content().asScala.toList.traverse_(b =>
              b.text().toScala.traverse_(x =>
                IO.whenA(x.text().trim.nonEmpty)(sessions.event(
                  s.id,
                  "assistant",
                  Json.obj("text" -> x.text().asJson)
                ).void)
              ) *> Runner.serverToolEvent(b).traverse_((kind, data) => sessions.event(s.id, kind, data).void)
            )
            res <- t.stop match {
              case Some(StopReason.TOOL_USE) =>
                val calls = m.content().asScala.toList.flatMap(_.toolUse().toScala).map(tu =>
                  ToolCall(tu.id(), tu.name(), Jsons.fromJsonValue(tu._input()))
                )
                calls.traverse_(c =>
                  sessions.event(
                    s.id,
                    "tool_call",
                    Json.obj("id" -> c.id.asJson, "name" -> c.name.asJson, "input" -> c.input)
                  )
                ) *> useTools(cl, a, s, r, system, tools, next, calls, turn, cancelled, Map.empty)
              case Some(StopReason.PAUSE_TURN) => loop(cl, a, s, r, system, tools, next, turn + 1, cancelled)
              case Some(StopReason.MAX_TOKENS) =>
                // 途中で切れた tool_use には結果を補ってから、続きを頼む（tool_use の次に結果がないと API が断る）
                val more = repair(next) :+ MessageParam.ofUser("（応答が長すぎて途中で切れました。続きを、短く分けて進めてください。）")
                note(s, "note", "応答が長すぎて切れたので、続きを頼みました") *>
                  guarded(sessions.saveTranscript(
                    s.id,
                    Jsons.encodeTranscript(more),
                    r.id,
                    node
                  ))(loop(cl, a, s, r, system, tools, more, turn + 1, cancelled))
              case Some(StopReason.REFUSAL) =>
                val why = m.stopDetails().toScala.flatMap(_.explanation().toScala).getOrElse("")
                val msg = s"安全のための判断で、この依頼には応えられませんでした。${why}"
                fail(s, msg)
              case Some(StopReason.MODEL_CONTEXT_WINDOW_EXCEEDED) =>
                val msg = "会話が長くなりすぎました。新しい会話で、要点をまとめて依頼し直してください。"
                fail(s, msg)
              case _ => IO.pure((RunStatus.Done, None))
            }
          } yield res
        }
    }
  }

  /**
   * ツールを実行し、結果をまとめて1つの利用者の発言として足して次へ進む（next は tool_use で終わる会話）.
   * 承認の要るツールがあり、まだ決まっていなければ、どれも実行せずに承認を求めて止める（返事待ち. 承認・却下で続きの実行が入る）.
   * 却下したもの・入力が承認したときと違うものは実行せず、その旨を結果にする. 承認したものは、実行し始めたことを記録してから動かす.
   */
  private def useTools(cl: Llm,
                       a: AgentSettings,
                       s: AgentSession,
                       r: Run,
                       system: List[TextBlockParam],
                       tools: Toolset,
                       next: List[MessageParam],
                       calls: List[ToolCall],
                       turn: Int,
                       cancelled: IO[Boolean],
                       decided: Map[String, Approval]): IO[(String, Option[String])] = {
    val node = r.node.getOrElse("")
    val need = calls.flatMap(c => tools.approval(c.name, c.input).map(c -> _))
    val waiting = need.filter((c, _) => decided.get(c.id).forall(_.decision == Approval.Pending))
    if waiting.nonEmpty then
      sessions.requestApprovals(s.id, waiting.map((c, why) => (c.id, c.name, c.input, why)), r.id, node).flatMap {
        case false => Log.report(ErrorCode.RunLost, s"run ${r.id} on $node").as((RunStatus.Cancelled, None))
        case true =>
          waiting.traverse_((c, why) => note(s, "note", s"「${c.name}」を実行してよいか、承認を待っています（$why）")) *>
            Metrics.count("skakapo.tools.approval_requested").as((RunStatus.Done, None))
      }
    else {
      val needs = need.map(_._1.id).toSet
      def exec(c: ToolCall): IO[ToolOutcome] = {
        val held: Option[String] =
          if !needs.contains(c.id) then None
          else
            decided.get(c.id) match {
              case Some(x) if x.decision == Approval.Approved && Runner.sameInput(x.input, c.input) && !x.executed =>
                None
              case Some(x) if x.decision == Approval.Approved && x.executed => Some(Runner.UnknownText)
              case _ => Some(Runner.RejectedText)
            }
        cancelled.ifM(
          IO.pure(ToolOutcome(Out.err("利用者が止めたので、実行しませんでした"))),
          held match {
            case Some(why) => IO.pure(ToolOutcome(Out.err(why)))
            case None =>
              IO.whenA(needs.contains(c.id))(sessions.markExecuted(s.id, c.id)) *>
                Telemetry.span("agent.tool", "tool" -> c.name)(tools.run(c.name, c.input)).handleError(e =>
                  ToolOutcome(Out.err(s"ツールの実行に失敗しました（${e.getClass.getSimpleName}: ${Text.errMsg(e, 300)}）"))
                )
          }
        )
      }
      def record(c: ToolCall, o: ToolOutcome): IO[ContentBlockParam] =
        for {
          _ <- Metrics.count(
            "skakapo.tools.calls",
            "tool" -> ToolNames.split(c.name).fold(c.name)(_._1 + "__*"),
            "error" -> o.out.isError.toString
          )
          _ <- sessions.event(
            s.id,
            "tool_result",
            Json.obj(
              "id" -> c.id.asJson,
              "name" -> c.name.asJson,
              "text" -> Text.clip(o.out.text, 4000).asJson,
              "isError" -> o.out.isError.asJson
            )
          )
          _ <- o.links.traverse_(sessions.addLink(s.id, _))
        } yield ContentBlockParam.ofToolResult(
          ToolResultBlockParam.builder().toolUseId(c.id).content(Text.clip(o.out.text, MaxResultChars))
            .isError(o.out.isError).build()
        )
      // 続けて呼んだリポジトリの取り出しは、並行に実行する（結果は呼んだ順に会話に残す）
      Runner.batches(calls)(c => Toolset.parallelKey(c.name, c.input)).flatTraverse {
        case List(c) => exec(c).flatMap(record(c, _)).map(List(_))
        case b => b.parTraverseN(Runner.MaxParallelTools)(exec).flatMap(os => b.zip(os).traverse(record.tupled))
      }.flatMap { results =>
        val user = MessageParam.ofUserOfContentBlockParams(results.asJava)
        sessions.appendTranscript(s.id, Jsons.encodeTranscript(List(user)), r.id, node).flatMap {
          case true => loop(cl, a, s, r, system, tools, next :+ user, turn + 1, cancelled)
          case false => Log.report(ErrorCode.RunLost, s"run ${r.id} on $node").as((RunStatus.Cancelled, None))
        }
      }
    }
  }

  /** 失敗を会話に書き、終わった状態にする. */
  private def fail(s: AgentSession, msg: String): IO[(String, Option[String])] =
    sessions.event(s.id, "error", Json.obj("text" -> msg.asJson)).as((RunStatus.Failed, Some(msg)))

  private def note(s: AgentSession, kind: String, text: String): IO[Unit] =
    sessions.event(s.id, kind, Json.obj("text" -> text.asJson)).void

  private def apiError(s: AgentSession, e: Throwable): IO[(String, Option[String])] = {
    val msg = e match {
      case _: RateLimitException => "Claude API の利用の上限に達しました。しばらく待ってから、もう一度返事をしてください。"
      case x: AnthropicServiceException => s"Claude API でエラーになりました（${x.statusCode()}）。しばらく待ってから、もう一度返事をしてください。"
      case x => s"Claude API を呼べませんでした（${x.getClass.getSimpleName}）。"
    }
    Log.report(ErrorCode.ClaudeApiFailed, e.toString, e) *> fail(s, msg)
  }

  /** 終わったことを利用者に知らせる（プッシュ通知）. */
  def notifyDone(s: AgentSession, status: String): IO[Unit] =
    // 利用者が止めたときは知らせない
    if status == RunStatus.Cancelled then IO.unit
    else
      push.traverse_(p =>
        sessions.pendingApprovals(s.id).map(_.nonEmpty).flatMap(waiting =>
          p.send(
            s.userId,
            PushMessage(
              if status == RunStatus.Failed then s"⚠️ ${s.title}" else s"✅ ${s.title}",
              if status == RunStatus.Failed then "エージェントの作業が失敗しました"
              else if waiting then "ツールの実行の承認を待っています"
              else "エージェントが返事をしました",
              s"/sessions/${s.id}",
              Some(s"session-${s.id}")
            )
          )
        ).handleError(_ => ())
      )
}

object Runner {

  /**
   * サーバー側のツール（web_fetch）の呼び出しと結果を、画面の出来事にする（実行は Claude API のサーバーが済ませている）.
   * 結果は、読んだ URL か、読めなかった理由（エラーのコード）だけを残す（中身は会話の記録にある）.
   */
  def serverToolEvent(b: ContentBlock): Option[(String, Json)] =
    b.serverToolUse().toScala.map(u =>
      "tool_call" -> Json.obj(
        "id" -> u.id().asJson,
        "name" -> u.name().asString().asJson,
        "input" -> Jsons.fromJsonValue(u._input())
      )
    ).orElse(b.webFetchToolResult().toScala.map { r =>
      val c = Jsons.of(r).hcursor
      val res = c.downField("content")
      val err = res.get[String]("error_code").toOption
      "tool_result" -> Json.obj(
        "id" -> r.toolUseId().asJson,
        "name" -> Toolset.WebFetch.asJson,
        "text" -> err.fold(s"読みました: ${res.get[String]("url").getOrElse("")}")(e => s"読めませんでした（$e）").asJson,
        "isError" -> err.isDefined.asJson
      )
    })

  /** 並行に実行するツール（リポジトリの取り出し）の、同時に動かす数の上限. */
  val MaxParallelTools = 4

  /**
   * ツールの呼び出しを、順に実行するまとまりに分ける. key があるもの（並行にしてよいもの）が続けば 1 つのまとまりにする.
   * 同じ key（同じリポジトリの取り出し）がまとまりの中にもうあれば、そこで分ける（同じ場所を同時に触らせない）.
   */
  def batches(calls: List[ToolCall])(key: ToolCall => Option[String]): List[List[ToolCall]] =
    calls.foldLeft(List.empty[(Set[String], List[ToolCall])]) { (acc, c) =>
      (key(c), acc) match {
        case (Some(k), (ks, cs) :: rest) if ks.nonEmpty && !ks.contains(k) => (ks + k, c :: cs) :: rest
        case (Some(k), _) => (Set(k), List(c)) :: acc
        case (None, _) => (Set.empty[String], List(c)) :: acc
      }
    }.reverse.map(_._2.reverse)

  /** メールアドレスが分からないときの、コミットの作者のメール. */
  val NoEmail = "skakapo@localhost"

  /** 承認したときと同じ入力か（DB の jsonb はキーの順を変えるので、並べ直して比べる）. */
  def sameInput(a: Json, b: Json): Boolean = a.noSpacesSortKeys == b.noSpacesSortKeys
  val RejectedText = "利用者が、このツールの実行を承認しませんでした（実行していません）。別の方法を考えるか、利用者に確かめてください。"
  val UnknownText = "処理の途中で止まったため、このツールの結果は分かりません。必要なら確かめ直してください。"
}
