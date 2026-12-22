package skakapo.agent

import cats.effect.*
import cats.syntax.all.*
import com.anthropic.models.messages.{Tool, ToolTextEditor20250728, ToolUnion, WebFetchTool20260318}
import io.circe.{ACursor, Json}
import skakapo.core.{JsonSchema, Prompt, Text}
import skakapo.shared.*

/** 連携しているサービス（復号したトークンと、その時点のツール）. */
/** viaAgent: 利用者は連携しておらず、エージェント専用アカウントで使う. */
final case class Linked(service: ServiceDto, token: String, tools: List[McpTool], viaAgent: Boolean = false)

/** ツールを実行したときの、会話の外への影響（画面の「作ったもの」に足すリンク）. */
final case class ToolOutcome(out: Out, links: List[LinkDto] = Nil)

/**
 * ツールの実行の前の承認の決まり.
 *  - required: 書き込み・送信・削除のツールに、利用者の承認を求める（既定. 管理者が外せる）
 *  - autoApprove: 管理者が承認なしでよいとしたツール（名前、または <キー>__*）
 *  - granted: 利用者がこの会話で「以後は確かめない」としたツール
 * autoApprove・granted は、エージェント専用アカウントで使うツールには効かない（利用者の権限より広いことがあるため）.
 */
final case class ApprovalPolicy(required: Boolean = true,
                                autoApprove: Set[String] = Set.empty,
                                granted: Set[String] = Set.empty) {
  private def listed(xs: Set[String], name: String): Boolean =
    xs.contains(name) || ToolNames.split(name).exists((k, _) => xs.contains(s"${k}__*"))

  /** 承認を省いてよいか（viaAgent: エージェント専用アカウントで使うツール）. */
  def skip(name: String, viaAgent: Boolean): Boolean =
    !required || (!viaAgent && (listed(autoApprove, name) || listed(granted, name)))
}

object ApprovalPolicy {
  def of(a: AgentSettings, granted: Set[String]): ApprovalPolicy =
    ApprovalPolicy(a.requireApproval, a.autoApproveTools.map(_.trim).filter(_.nonEmpty).toSet, granted)
}

/**
 * 1回の実行で Claude に渡すツール.
 *  - 各サービスの MCP のツール（<キー>__<ツール>. 利用者のトークンで呼ぶ）
 *  - リポジトリの作業（取り出す・探す・ファイルの表示と編集（Anthropic の text editor）・差分・commit と push・プルリクエスト）
 *  - 表計算のファイル（xlsx・xls）の読み書きと、作ったファイルを渡す（SheetTools）
 *  - record_link（作ったものを画面に残す）
 *  - web_fetch（Claude API のサーバー側のツール. 会話に出てきた URL の中身を読む. webFetch が true のとき）
 * allowWrites が false なら、参照のツールだけにする（管理者の設定）.
 * 書き込み・送信・削除のツールは、approval で承認が要ると分かれば、実行の前に利用者の承認を待つ（Runner が止める）.
 */
final class Toolset(linked: List[Linked],
                    repos: List[RepositoryDto],
                    ws: Workspace,
                    creds: Map[String, RepoCreds],
                    hosts: GitHosts,
                    mcp: Mcp,
                    requester: (String, String),
                    allowWrites: Boolean,
                    onTitle: Option[String => IO[Unit]] = None,
                    linkHosts: Set[String] = Set.empty,
                    clouds: List[(CloudCredentialDto, String)] = Nil,
                    cloudClients: Option[CloudClients] = None,
                    approvals: ApprovalPolicy = ApprovalPolicy(),
                    files: Option[ServiceFiles] = None,
                    saveOutput: Option[(String, String, Array[Byte]) => IO[String]] = None,
                    webFetch: Boolean = false) {

  /** 表計算のファイルの読み書きと、作ったファイルを渡すツール. */
  private val sheets = new SheetTools(ws, linked, files, saveOutput)

  private val repoNames = repos.map(_.name)
  private def repo(a: ACursor): Either[String, RepositoryDto] =
    a.get[String](
      "repository"
    ).toOption.flatMap(n => repos.find(_.name == n)).toRight(s"repository は次のどれかにしてください: ${repoNames.mkString(", ")}")

  // ---------------------------------------------------------------- 定義

  import JsonSchema.{str, obj as schema}
  private def repoProp: Json = JsonSchema.oneOf("リポジトリの名前", repoNames)

  private final case class Builtin(name: String, description: String, input: Json, write: Boolean)

  private val builtins: List[Builtin] =
    (if repos.isEmpty then Nil
     else
       List(
         Builtin(
           "checkout_repository",
           "リポジトリを作業場所（/workspace/<名前>）に取り出す（すでにあれば最新を取り込む）。branch を指定すると、そのブランチにする（なければ既定のブランチから作る）。",
           schema(List("repository"), "repository" -> repoProp, "branch" -> str("切り替えるブランチ（任意. 作業用は skakapo/ で始める）")),
           write = false
         ),
         Builtin(
           "list_files",
           "ディレクトリの中のファイルを一覧する（.git・node_modules・target などは除く。2000件まで）。",
           schema(List("path"), "path" -> str("例: /workspace/skea/modules")),
           write = false
         ),
         Builtin(
           "search_code",
           "ファイルの中身を正規表現（Java の書き方）で探し、ファイル:行: 内容 を返す（300件まで）。",
           schema(
             List("pattern"),
             "pattern" -> str("正規表現"),
             "path" -> str("探す場所（既定 /workspace）"),
             "glob" -> str("ファイル名の絞り込み（例: *.scala）")
           ),
           write = false
         ),
         Builtin(
           "git_diff",
           "取り出したリポジトリの、まだコミットしていない変更（状態と差分）を見る。",
           schema(List("repository"), "repository" -> repoProp),
           write = false
         ),
         Builtin(
           "git_log",
           "取り出したリポジトリのコミットの履歴（新しい順）を見る。取り出しは最新の 1 件だけなので、足りない分は origin から取り足す（path を指定したとき・all が true のときは全部を取る）。",
           schema(
             List("repository"),
             "repository" -> repoProp,
             "path" -> str("このファイル・ディレクトリを変えたコミットだけ（任意. 例: /workspace/skea/modules）"),
             "max_count" -> JsonSchema.int(s"件数（既定 20・${Workspace.MaxLog} まで）"),
             "all" -> JsonSchema.bool("全部の履歴を取り出す")
           ),
           write = false
         ),
         Builtin(
           "commit_and_push",
           "変更をすべてコミットし、ブランチに push する（ブランチは skakapo/ で始める. 既定のブランチには push できない）。",
           schema(
             List("repository", "branch", "message"),
             "repository" -> repoProp,
             "branch" -> str("例: skakapo/SKEA-12-fix-sort"),
             "message" -> str("コミットのメッセージ")
           ),
           write = true
         ),
         Builtin(
           "create_pull_request",
           "push したブランチから、プルリクエストを出す（GitHub・Bitbucket・spiwakawaka）。",
           schema(
             List("repository", "title", "body", "branch"),
             "repository" -> repoProp,
             "title" -> str("題名"),
             "body" -> str("本文（Markdown）"),
             "branch" -> str("push したブランチ（skakapo/ で始まる）"),
             "base" -> str("取り込み先（既定はリポジトリの既定のブランチ）"),
             "draft" -> JsonSchema.bool("下書きにする")
           ),
           write = true
         ),
         Builtin(
           "comment_pull_request",
           "プルリクエスト（GitHub・Bitbucket・spiwakawaka）にコメントする。",
           schema(
             List("repository", "number", "body"),
             "repository" -> repoProp,
             "number" -> JsonSchema.int("番号"),
             "body" -> str("本文（Markdown）")
           ),
           write = true
         )
       )
    ) ++
      (if clouds.isEmpty || cloudClients.isEmpty then Nil
       else
         List(
           Builtin(
             "cloud_request",
             "クラウド（AWS・Google Cloud・Azure）の API を、登録した資格情報で呼ぶ。応答の状態と本文を返す。" +
               "AWS は SigV4 で署名する（service と region を指定. 例: ec2・logs・s3・sts）。GCP・Azure は資格情報から発行したトークンを付ける。" +
               "送れるのは、そのクラウドの API のホストだけ。",
             schema(
               List("credential", "method", "url"),
               "credential" -> JsonSchema.oneOf("資格情報の名前", clouds.map(_._1.name)),
               "method" -> JsonSchema.oneOf("HTTP のメソッド", List("GET", "POST", "PUT", "PATCH", "DELETE", "HEAD")),
               "url" -> str(
                 "https:// の URL（例: https://ec2.ap-northeast-1.amazonaws.com/?Action=DescribeInstances&Version=2016-11-15）"
               ),
               "headers" -> JsonSchema.anyObj(
                 "追加のヘッダー（例: {\"content-type\": \"application/json\", \"x-amz-target\": \"Logs_20140328.DescribeLogGroups\"}）"
               ),
               "body" -> str("本文（任意）"),
               "service" -> str("AWS のサービス名（AWS のときは必須）"),
               "region" -> str("AWS のリージョン（任意. 既定は資格情報のリージョン）")
             ),
             write = true
           )
         )) ++ onTitle.map(_ =>
        Builtin(
          "set_title",
          "会話の題名を決める（依頼の内容を短く表す. 40文字まで）。題名が仮のときに、最初に1回だけ呼ぶ。",
          schema(List("title"), "title" -> str("題名")),
          write = false
        )
      ).toList ++ sheets.definitions.map((n, d, i, w) => Builtin(n, d, i, w)) :+ Builtin(
        "record_link",
        "作ったもの（タスク・コメント・プルリクエスト・ページなど）の URL を、会話の画面の「作ったもの」に残す。作ったらすぐに呼ぶ。",
        schema(List("label", "url"), "label" -> str("例: SKEA-12 の不具合のタスク"), "url" -> str("https:// の URL")),
        write = false
      )

  /** MCP のツール（書き込みを許さないときは、参照と分かっているものだけ）. 名前の順に並べる（プロンプトのキャッシュのため）. */
  private val mcpTools: List[(String, Linked, McpTool)] =
    linked.flatMap(l =>
      l.tools.filter(t => allowWrites || t.info.readOnly.contains(true)).flatMap(t =>
        ToolNames.mcp(l.service.key, t.info.name).map(n => (n, l, t))
      )
    ).sortBy(_._1)

  /** Claude に渡すツールの定義（実行のあいだ変わらないので1回だけ作る）. */
  lazy val definitions: List[ToolUnion] = {
    val bs = builtins.filter(b => allowWrites || !b.write).map(b =>
      b.name -> Tool.builder().name(b.name).description(b.description).inputSchema(Jsons.inputSchema(b.input)).build()
    )
    val ms = mcpTools.map((n, l, t) =>
      n -> Tool.builder().name(n).description(s"[${l.service.name}] ${Prompt.oneLine(t.info.description, 900)}")
        .inputSchema(Jsons.inputSchema(Toolset.withoutRequester(t.schema))).build()
    )
    val editor =
      if repos.isEmpty then Nil else List(ToolUnion.ofTextEditor20250728(ToolTextEditor20250728.builder().build()))
    val fetch = if webFetch then List(Toolset.webFetchTool) else Nil
    editor ++ (bs ++ ms).sortBy(_._1).map((_, t) => ToolUnion.ofTool(t)) ++ fetch
  }

  // ---------------------------------------------------------------- 実行

  private def needWrite(name: String, input: Json): Option[Out] =
    Option.when(!allowWrites &&
      (builtins.exists(b => b.name == name && b.write) ||
        (name == Toolset.Editor && !input.hcursor.get[String]("command").contains("view"))))(
      Out.err("管理者の設定で、書き込みのツールは使えません（ファイルは view で見るだけ）")
    )

  // ---------------------------------------------------------------- 承認

  /** 承認が要る組み込みのツールと、その理由（cloud_request は GET・HEAD 以外）. */
  private def builtinReason(name: String, input: Json): Option[String] = name match {
    case "commit_and_push" => Some("リポジトリに push します")
    case "create_pull_request" => Some("プルリクエストを出します")
    case "comment_pull_request" => Some("プルリクエストにコメントします")
    case "cloud_request" =>
      val m = input.hcursor.get[String]("method").getOrElse("GET").toUpperCase
      Option.when(m != "GET" && m != "HEAD")(s"クラウドの API に $m を送ります")
    case _ => None
  }

  /**
   * 実行の前に利用者の承認が要るなら、その理由. 書き込み・送信・削除をしうるツール（組み込みの push・プルリクエスト・クラウドの変更、
   * MCP の読み取り専用でないもの・destructiveHint・openWorldHint）が対象. 知らないツールは承認を求めない（実行してもエラーになる）.
   */
  def approval(name: String, input: Json): Option[String] =
    builtinReason(name, input) match {
      case Some(r) => Option.unless(approvals.skip(name, viaAgent = false))(r)
      case None if sheets.names.contains(name) =>
        sheets.approval(name, input).filterNot((_, via) => approvals.skip(name, via)).map((r, via) =>
          if via then s"$r（エージェント専用アカウントで動きます）" else r
        )
      case None =>
        mcpTools.find(_._1 == name).flatMap((_, l, t) =>
          ToolRisk.reason(t.info).filterNot(_ => approvals.skip(name, l.viaAgent)).map(r =>
            if l.viaAgent then s"$r（エージェント専用アカウントで動きます）" else r
          )
        )
    }

  /** 書き込みに使うリポジトリと認証（共有アカウント、なければ利用者の GitHub の連携. 短い期限のトークンは使う直前に取り直す）. */
  private def repoWithCreds(a: ACursor): IO[Either[String, (RepositoryDto, RepoCreds)]] =
    repo(a).flatMap(r =>
      creds.get(r.name).map(r -> _)
        .toRight(s"${r.name} に push する認証がありません。管理者が共有アカウントを結び付けるか、利用者が画面の「連携」で GitHub と連携してください")
    )
      .flatTraverse((r, c) => c.fresh.map(_.map(r -> _)))

  /** 書き込みのツールの共通: 認証がそろわなければエラーを返す. */
  private def withCreds(a: ACursor)(f: (RepositoryDto, RepoCreds) => IO[ToolOutcome]): IO[ToolOutcome] =
    repoWithCreds(a).flatMap(_.fold(e => IO.pure(ToolOutcome(Out.err(e))), f.tupled))

  /** record_link に残せるのは、登録したサービス・リポジトリのホストの URL だけ（外のサイトへ誘導させない. 登録がなければ残さない）. */
  private def linkAllowed(u: String): Boolean = Links.host(u).exists(linkHosts.contains)

  /** 共有アカウントのときは、だれの依頼かをコミットとプルリクエストに残す（IdP の名前に改行があっても、別の行を足させない）. */
  private val who: (String, String) = (Prompt.oneLine(requester._1, 100), Prompt.oneLine(requester._2, 200))
  private val requestedBy: String = s"Requested-by: ${who._1} <${who._2}>"
  private val viaSkakapo: String = s"\n\n---\nskakapo 経由の依頼（依頼者: ${who._1}）"
  private def authorOf(c: RepoCreds): (String, String) = c.author.getOrElse(who)

  def run(name: String, input: Json): IO[ToolOutcome] = {
    val a = input.hcursor
    needWrite(name, input).map(o => IO.pure(ToolOutcome(o))).getOrElse(name match {
      case Toolset.Editor => ws.textEditor(a).map(ToolOutcome(_))
      case "checkout_repository" =>
        IO.pure(repo(a)).flatMap(_.fold(
          e => IO.pure(Out.err(e)),
          r =>
            creds.get(r.name).traverse(_.fresh).flatMap {
              case Some(Left(e)) => IO.pure(Out.err(e))
              case c => ws.checkout(r, c.flatMap(_.toOption).map(_.auth), a.get[String]("branch").toOption)
            }
        )).map(ToolOutcome(_))
      case "list_files" => ws.listFiles(a.get[String]("path").getOrElse(ws.Prefix)).map(ToolOutcome(_))
      case "search_code" =>
        a.get[String]("pattern").toOption.fold(IO.pure(Out.err("pattern を指定してください")))(p =>
          ws.search(p, a.get[String]("path").getOrElse(ws.Prefix), a.get[String]("glob").toOption)
        ).map(ToolOutcome(_))
      case "git_log" =>
        IO.pure(repo(a)).flatMap(_.fold(
          e => IO.pure(Out.err(e)),
          r =>
            creds.get(r.name).traverse(_.fresh).flatMap {
              case Some(Left(e)) => IO.pure(Out.err(e))
              case c =>
                ws.log(
                  r,
                  c.flatMap(_.toOption).map(_.auth),
                  a.get[String]("path").toOption,
                  a.get[Int]("max_count").getOrElse(20),
                  a.get[Boolean]("all").getOrElse(false)
                )
            }
        )).map(ToolOutcome(_))
      case "git_diff" => IO.pure(repo(a)).flatMap(_.fold(e => IO.pure(Out.err(e)), ws.diff)).map(ToolOutcome(_))
      case "commit_and_push" =>
        withCreds(a) {
          (r, c) =>
            {
              val msg = a.get[String]("message").getOrElse("")
              ws.commitAndPush(
                r,
                a.get[String]("branch").getOrElse(""),
                if c.shared && msg.trim.nonEmpty then s"$msg\n\n$requestedBy" else msg,
                Some(c.auth),
                authorOf(c)
              ).map(ToolOutcome(_))
            }
        }
      case "create_pull_request" =>
        val head = a.get[String]("branch").getOrElse("")
        if !head.startsWith("skakapo/") then
          IO.pure(ToolOutcome(Out.err("branch は skakapo/ で始まるブランチ（commit_and_push で push したもの）にしてください")))
        else
          withCreds(a) {
            (r, c) =>
              {
                val body = a.get[String]("body").getOrElse("") + (if c.shared then viaSkakapo else "")
                hosts.createPullRequest(
                  c,
                  r,
                  a.get[String]("title").getOrElse(""),
                  body,
                  head,
                  a.get[String]("base").getOrElse(r.defaultBranch),
                  a.get[Boolean]("draft").getOrElse(false)
                ).map { o =>
                  ToolOutcome(
                    o,
                    Links.find(o.text).filter(u =>
                      u.contains("/pull/") || u.contains("/pull-requests/") || u.contains("/pulls/")
                    )
                      .map(u => LinkDto(s"${r.name} のプルリクエスト", u)).toList.filterNot(_ => o.isError)
                  )
                }
              }
          }
      case "comment_pull_request" =>
        a.get[Int]("number").toOption.fold(IO.pure(ToolOutcome(Out.err("number を指定してください"))))(n =>
          withCreds(a)((r, c) =>
            hosts.comment(
              c,
              r,
              n,
              a.get[String]("body").getOrElse("") + (if c.shared then viaSkakapo else "")
            ).map(ToolOutcome(_))
          )
        )
      case "cloud_request" =>
        (cloudClients, a.get[String]("credential").toOption.flatMap(n => clouds.find(_._1.name == n))) match {
          case (Some(cc), Some((c, secret))) =>
            cc.request(
              c,
              secret,
              CloudCall(
                a.get[String]("method").getOrElse("GET"),
                a.get[String]("url").getOrElse(""),
                a.get[Map[String, String]]("headers").getOrElse(Map.empty),
                a.get[String]("body").getOrElse(""),
                a.get[String]("service").toOption,
                a.get[String]("region").toOption
              )
            ).map(ToolOutcome(_))
          case _ => IO.pure(ToolOutcome(Out.err(s"credential は次のどれかにしてください: ${clouds.map(_._1.name).mkString(", ")}")))
        }
      case "set_title" =>
        (onTitle, a.get[String]("title").toOption.map(Prompt.oneLine(_, 60)).filter(_.nonEmpty)) match {
          case (Some(f), Some(t)) => f(t).as(ToolOutcome(Out(s"題名を「$t」にしました")))
          case (None, _) => IO.pure(ToolOutcome(Out.err("題名は利用者が決めたので、変えられません")))
          case _ => IO.pure(ToolOutcome(Out.err("title を入れてください")))
        }
      case "record_link" =>
        (
          a.get[String]("label").toOption.map(_.trim).filter(l => l.nonEmpty && l.length <= 200),
          a.get[String]("url").toOption.map(_.trim)
            .filter(u => (u.startsWith("https://") || u.startsWith("http://")) && u.length <= 2000 && linkAllowed(u))
        ) match {
          case (Some(l), Some(u)) => IO.pure(ToolOutcome(Out("画面に残しました"), List(LinkDto(l, u))))
          case _ => IO.pure(ToolOutcome(Out.err("label（200文字まで）と、連携しているサービス・リポジトリの url を指定してください")))
        }
      case n if sheets.names.contains(n) => sheets.run(n, input)
      case other =>
        mcpTools.find(_._1 == other) match {
          case None => IO.pure(ToolOutcome(Out.err(s"ツール「$other」はありません（連携が外れたか、使えないツールです）")))
          case Some((_, l, t)) =>
            Toolset.fillRequester(t.schema, input, l.viaAgent, Option(who._2).filter(_ != Runner.NoEmail)) match {
              case Left(e) => IO.pure(ToolOutcome(Out.err(e)))
              case Right(in) => callMcp(l, t, in)
            }
        }
    })
  }

  private def callMcp(l: Linked, t: McpTool, input: Json): IO[ToolOutcome] =
    mcp.call(l.service.mcpUrl, l.token, t.info.name, input).attempt.map {
      case Right(r) => ToolOutcome(Out(if r.text.isEmpty then "（結果なし）" else r.text, r.isError))
      case Left(e: McpError) => ToolOutcome(Out.err(s"${l.service.name} の呼び出しに失敗しました: ${e.message}"))
      case Left(e) => ToolOutcome(
          Out.err(s"${l.service.name} の呼び出しに失敗しました（${e.getClass.getSimpleName}: ${Text.errMsg(e, 200)}）")
        )
    }
}

object Toolset {

  /** web_fetch（Claude API のサーバーが読む. 読めるのは会話に出てきた URL だけ）の名前と、1回の応答で読む数・1ページの長さの上限. */
  val WebFetch = "web_fetch"
  val webFetchTool: ToolUnion =
    ToolUnion.ofWebFetchTool20260318(WebFetchTool20260318.builder().maxUses(10L).maxContentTokens(50000L).build())

  /** Anthropic の text editor のツールの名前. */
  val Editor = "str_replace_based_edit_tool"

  /**
   * 代理で作るときの依頼者の引数（skea の create_help_request など）. エージェントには見せず、skakapo が入れる
   * （エージェントに書かせると、別の人の名前で作らせられるため）.
   */
  val RequesterArg = "requester"

  private def hasRequester(schema: Json): Boolean =
    schema.hcursor.downField("properties").downField(RequesterArg).succeeded

  /** エージェントに見せるツールの入力の定義から、依頼者の引数を除く. */
  def withoutRequester(schema: Json): Json =
    if !hasRequester(schema) then schema
    else
      schema.hcursor.downField("properties").downField(RequesterArg).delete.top.getOrElse(schema).hcursor
        .downField("required").withFocus(_.mapArray(_.filterNot(_.asString.contains(RequesterArg)))).top
        .getOrElse(schema)

  /**
   * ツールの入力に依頼者を入れる. エージェント専用アカウントで呼ぶときは、本当の依頼者のメールを入れる（エージェントが入れた値は上書きする）.
   * 利用者本人のトークンで呼ぶときは入れない（本人が起票者になる. エージェントが入れた値も除く）.
   */
  def fillRequester(schema: Json, input: Json, viaAgent: Boolean, email: Option[String]): Either[String, Json] =
    if !hasRequester(schema) then Right(input)
    else {
      val rest = input.mapObject(_.remove(RequesterArg))
      if !viaAgent then Right(rest)
      else
        email.filter(_.nonEmpty).map(e => rest.mapObject(_.add(RequesterArg, Json.fromString(e)))).toRight(
          "依頼者のメールアドレスが分からないので、エージェント専用アカウントでは代理で作れません。利用者に、そのサービスと連携してもらってください。"
        )
    }

  /**
   * 並行に実行してよいツールなら、その対象を表す値（同じ値どうしは並行にしない）. リポジトリの取り出しだけ
   * （時間の大半はホストがパックを作るのを待っているので、並行にすると速い. 別々のリポジトリは別の場所に取り出す）.
   */
  def parallelKey(name: String, input: Json): Option[String] =
    if name == "checkout_repository" then input.hcursor.get[String]("repository").toOption.map(r => s"checkout:$r")
    else None
}

object Links {
  def host(u: String): Option[String] =
    scala.util.Try(java.net.URI.create(u.trim).getHost).toOption.flatMap(Option(_)).map(_.toLowerCase)

  /** 文の中の最初の URL. */
  def find(s: String): Option[String] = "https?://[^\\s)）」]+".r.findFirstIn(s)
}
