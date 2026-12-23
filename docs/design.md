# skakapo の設計

## 会話と実行

- **会話**（`agent_session`）: 利用者ごとに、フォームから始まる。
  - `transcript` に、Claude の Messages API に渡す会話を、Java SDK の `MessageParam` の配列の JSON で持つ。
  - `form` にフォームの入力、`links` に作ったものを持つ。
- **出来事**（`session_event`）: 画面に出すもの（利用者・エージェントの発言、ツールの呼び出しと結果、状態、エラー）。
  - 画面は `GET /api/sessions/{id}/events?after=<id>&wait=20` で新しいものを待つ（長いポーリング）。
  - サーバーは DB を1秒ごとに見るので、どのノードに繋がってもよい。
- **実行**（`run`）: 利用者の発言1回ごとに、1行入れる。
  - 1つの会話で同時に動く実行は1つだけ（部分一意の索引 `run_active_idx`。発言のときは会話の行を `for update` で押さえる）。

- **題名**: フォームの件名が空なら、文の項目の最初の行を仮の題名にし、`title_auto` を立てる。
  - `title_auto` の間だけ、エージェントに `set_title` を渡す。利用者が題名を変えたら `title_auto` を下ろす（エージェントは上書きしない）。
- **添付ファイル**（`attachment`. 種類は問わない）: 画面は先に `POST /api/attachments` で上げ、ID を会話を始める要求（`StartReq`）か返事（`MessageReq`）に入れる。
  - 本人が上げて、まだ会話に結び付いていないものだけを使う。送るときに結び付け、その発言の先頭に入れる（`transcript` に残る）。中身の渡し方は `AttachmentBlocks`。
    - 最初に添付の一覧（名前・種類・大きさ・渡し方）の文を置く。
    - 続けて、画像は画像のブロック、PDF は文書のブロック、UTF-8 として読めるものは文字の文書のブロックにする。それ以外は一覧に名前を出すだけにする。
  - `transcript` はやり取りのたびに Claude へ送り直すので、1つの会話の合計を20MBまでにする（Claude の要求の上限 32MB に収める）。
  - 画像でないものは、ダウンロード（`Content-Disposition: attachment`、`application/octet-stream`）で返す。
  - 会話に結び付かないまま1日たったものは消す。見られるのは上げた本人と、会話の持ち主だけ。
  - 表計算のファイル（.xlsx・.xls・.xlsm）は、ブロックにせず、実行の始めに作業場所の `attachments/` に置く（`Runner.placeAttachments`）。
    一覧には置いた場所を書き、エージェントは表計算のツールで読み書きする。すでにあれば置き直さない（エージェントが直したものを戻さない）。
  - エージェントが `share_file` で渡すファイルも `attachment` に入れる（`output = true`. 会話に結び付けて保存する）。
    画面の「作ったもの」に `/api/attachments/<ID>` のリンクを残す。会話の添付の合計（20MB）には数えない。
- **前提の重なり**: 管理者の前提（すべての会話で同じ. キャッシュする） → 利用者が登録した前提（`user_context`） → 依頼の種類の手順。
  - 利用者の前提が管理者の前提と食い違うときは、管理者のほうに従うよう書いておく。
- **起票先**: 設定 `trackers` に複数持つ（既定はちょうど1つ）。前提にすべて並べ、エージェントが依頼の対象に合うものを選ぶ。
  - 手順の変数 `{{tracker.service}}`・`{{tracker.project}}` は既定の起票先。

## クレジット

- 応答ごとに `Models.cost`（100万トークンあたりの単価. キャッシュの読み込みは安く、書き込み（1時間）は入力の2倍）で費用を計算し、`run.cost_usd` に足す。あわせてクレジットの台帳 `credit_usage`（利用者・実行・モデル・費用）に1行書く。
- 枠は 3 つ（`Credits`）: skakapo の予算（`budgetResetDay`）・プランの API クレジット（`planCreditUsd`・`planResetDay`・`planCreditStop`）・Anthropic の月の上限（`spendLimitUsd`. 毎月 1 日で固定）。
  期間は `CreditPeriod.of(更新日, 今)` で求める（0:00 UTC. その日がない月は最後の日）。人ごとの上限は、予算と同じ期間で数える。
- 使った額は、台帳を `created_at` で枠ごとの期間に区切り、1回の問い合わせで合計する（会話を消しても台帳は残るので、使った額は戻らない）。実際に答えたモデル（server-side fallback）の単価で数える。
- 上限: 人ごとの上限（`user_budget`. 行がなければ既定. `cap_usd` が null なら上限なし）と、全体の月の予算・1回の実行の費用の上限（設定 `agent`）。
  - 設定を保存していなければ、全体 $500・利用者ごとの既定 $50・1回の実行 $10（`AgentSettings` の既定）。null を保存すると上限なし。
  - 全体の予算も利用者ごとの上限もないときは、起動時のログと管理画面に警告を出す。
- 確かめるところ: 依頼を始める・返事をする・ツールを承認するとき（402）と、各ターンを送る前（止めて、理由を出来事にする）。1ターンぶんだけ上限を超えることはある。

## thinking のブロックと前提の変更

- Claude の thinking のブロックは、作られたときの前提（システムプロンプト・ツール・それまでの発言）に結び付く。
- 会話の途中で前提が変わることがある（管理者や利用者の前提、連携したサービスのツール）。
- そのため、毎回 `thinking.block_binding.prefix_mismatch_behavior: "drop_block"`（ベータ `thinking-binding-controls-2026-08-01`）を送り、合わなくなったブロックは捨てて続ける。

## 実行の取り合い（冗長構成）

1. どのノードも 2 秒ごとに、空き（`WORKER_SLOTS` − 動かしている数）があれば実行を取る。
   - 取るのは `update run … where id = (select … for update skip locked limit 1)`。複数のノードが同時に取っても重ならない。
2. **空いているノードが先に取る**: ノードは 10 秒ごとに、`node` の表に「枠」と「動かしている数」を書く（心拍）。
   - ほかに、使っている割合がこのノードより小さく、空きのある動いているノードがあれば、取らずにそちらに任せる。
   - 一番古い待っている実行が 10 秒以上待っていれば、空きのあるノードならどこでも取る（任せた先が取れないときに止まらないように）。
3. 取った実行には借り（`lease_until`. 90 秒）を付け、30 秒ごとに延ばす。
   - 延ばすときに、利用者の「止める」（`cancel_requested`）と、ほかのノードに移ったこと（借りが切れて取られた）が分かる。
4. ノードが止まると借りが切れ、ほかのノードが同じ実行を取り直して、`transcript` の続きから進める（`attempts` は3回まで。超えたら失敗にする）。
   - 最後の応答が `tool_use` で、結果がないまま止まっていたら、「結果は分からない」という `tool_result` を足してから続ける（Claude API は `tool_use` の次に結果を求める）。

## エージェントのループ（`Runner`）

1. 前提（システムプロンプト）を作る。
   - **変わらない部分**（`Prompt.stable`）: 管理者の前提のコンテキスト、サービスとそのツール（覚えているもの）、リポジトリ、起票先、作業の決まり。
     すべての会話で同じなので、プロンプトのキャッシュ（1時間）に載せる。
   - **会話ごとの部分**（`Prompt.session`）: 利用者、連携しているサービス・していないサービス、依頼の種類の手順（変数を置き換えたもの）。
2. ツールを並べる（`Toolset`）。
   - 連携しているサービスの MCP のツール（`<キー>__<ツール>`）、リポジトリの作業、`record_link`。
   - 名前の順に並べる（キャッシュのため）。
   - 管理者が「書き込みを許す」を外していれば、参照と分かっているツールだけにする（ファイルの編集のツールは `view` だけ）。
3. Claude にストリーミングで送る（長い応答でも HTTP がタイムアウトしないように）。
   - 応答を `transcript` に保存し、文を出来事にする。
   - 停止の理由ごとに次のように進める。
     - `tool_use`: 承認の要るツール（下の「ツールの実行の承認」）が含まれ、まだ決まっていなければ、どれも実行せずに止める。
       そうでなければツールを順に実行し、結果をまとめて1つの利用者の発言として足し、保存して次へ。
     - `pause_turn`: そのまま次へ。
     - `max_tokens`: 「短く分けて続けて」と足して次へ。
     - `refusal`: 安全のための判断で断られたことを伝えて終わる。既定では server-side fallback で、別のモデルに任せる。
     - `end_turn`: 返事をしたので終わる（会話は返事待ちに戻る）。
4. ターンの上限・1回の実行の費用の上限に達したら止め、続けるには返事をしてもらう。
5. 利用者が止められている（`app_user.disabled`）なら、実行を始めない。

## ツールの実行の承認

ツールの結果（タスク・メール・ファイル・Web の内容）に仕込まれた指示で、書き込み・外部への送信・削除が利用者の知らないうちに動かないよう、
プロンプトの文ではなくコードで止める。

- **承認が要るツール**（`Toolset.approval`）:
  - MCP のツール: `readOnlyHint: true` と宣言していないもの（MCP の既定では書き込み・削除・外部とのやり取りをしうる）、
    `destructiveHint: true`、`openWorldHint: true`（読み取り専用でも、外部とやり取りするもの）。判定は `ToolRisk.reason`。
  - 組み込み: `commit_and_push`・`create_pull_request`・`comment_pull_request`、`cloud_request` の GET・HEAD 以外。
  - 作業場所の中だけのツール（取り出す・探す・ファイルの表示と編集・差分）と `set_title`・`record_link` は要らない。
- **緩める設定**（`ApprovalPolicy`）:
  - 管理者: `requireApproval`（既定 true. 外すとすべて確かめない. 画面に警告）と `autoApproveTools`（`<キー>__<ツール>`・`<キー>__*`・組み込みの名前）。
  - 利用者: 承認のときに「この会話では以後も承認」を選ぶと、`agent_session.approved_tools` に足し、その会話ではそのツールを確かめない。
  - `autoApproveTools` と利用者の許可は、エージェント専用アカウントで使うツールには効かない（利用者の権限より広いことがあるため）。
- **流れ**:
  1. 応答の `tool_use` に承認の要るものがあれば、どれも実行せず、`tool_approval` に `pending` で入れ（tool_use の ID ごと・入力も残す）、
     出来事（note）を書いて実行を終える（`done`. 会話は返事待ち）。プッシュ通知は「承認を待っています」。
  2. 画面は `EventsDto.approvals` で待っているものを出す。利用者が `POST /api/sessions/{id}/approvals/{toolUseId}`（`approve`・`always`）で決める。
     画面（Cookie のセッション）からだけ受け付ける（API トークン・MCP から、ほかのエージェントに承認させない）。
  3. 待っているものがすべて決まったら、続きの実行を入れる。実行は、`transcript` の最後が結果のない `tool_use` で、その承認の記録があれば、
     同じ呼び出しを続きから扱う: 承認したものは `executed_at` を書いてから実行、却下したもの・入力が承認したときと違うものは「承認しませんでした」を結果にする。
     承認の要らないものはそのまま実行する。
  4. 決める前に利用者が返事を送ると、待っているものは却下になり、結果は「承認しませんでした」で補う。
  - ノードが止まって続きから進めるとき、`executed_at` のある承認済みのものは二重に実行せず「結果は分からない」にする。

## 利用者を止める

- 管理画面の利用者の一覧から止める・戻す（`PUT /api/admin/users/{id}/disabled`. 自分は止められない）。
- 止めると、`app_user.disabled` を立て、ログインのセッション・API トークン（失効）・各サービスとの連携（保存したトークン）・OAuth の途中の状態を消し、
  待っている実行を取り消し、動いている実行に取り消しを頼み、承認を待っているツールを却下する。
- 止めた人は、OIDC・開発用のログインのどちらでもログインできず、実行も始めない（`Runner` で確かめる）。戻しても、連携はやり直し。
- IdP（SCIM・ログアウトの通知）からの自動の停止は持たない。IdP から外した人は、管理者がここで止める。

## 連携（`Connections`）

- **OAuth**: 認可コード + PKCE（S256）。戻り先は `${PUBLIC_URL}/api/connections/callback` の1つ。
  - 連携の途中の状態は `oauth_state` に置く（どのノードに戻ってきてもよい）。
  - 戻ってきたとき、ログインしている人が始めた本人かを確かめる。
  - sBirds シリーズはクライアントの認証を Basic で、GitHub は本文の `client_secret` で行う。
- **トークン**: `APP_SECRET` の鍵で暗号化して `connection` に置く。OAuth のクライアントのシークレットも同じ。
- **ツール**: 連携したとき（とツールの読み直しのとき）に MCP の `tools/list` を読み、`service_tool` に覚える。
  - 管理画面とエージェントの前提に出し、システムとして「何ができるか」を把握する。
  - 実行のときの一覧は、利用者ごとに 5 分覚える。

### エージェント専用アカウント（サービスごと）

- `service.agent_account`（表示名）・`service.agent_token`（そのサービスで発行したキー. `APP_SECRET` で暗号化）。画面や API にはトークンを返さない（`hasAgentToken` だけ）。
- 保存するときに、新しいキーで MCP の `tools/list` を読めるか確かめる（読めなければ 400）。読めたツールはシステムとして覚える（だれも連携していなくても前提に出せる）。
- 実行のとき（`Runner.linked`）: 利用者のトークン（期限切れなら refresh）があればそれを使う。なければ専用アカウントのキーを使い、`Linked.viaAgent` にする。
  ツールの一覧は (利用者, サービス) ごとに5分覚える（専用アカウントのぶんは1つの鍵 `Connections.AgentKey`）。送り先が変わったら全員分を忘れる。
- 前提（`Prompt.session`）に「エージェント専用アカウントで使うサービス」として書き、アカウントの権限で動くこと・書き込むときは本文に依頼者を書き添えることを伝える。
- 各サービス側（skea・stui・skiwi・skereru・skorimako・skotare・spiwakawaka）は、管理画面の「エージェント」で専用アカウント（ログインできない. sub は `agent:<uuid>`、stui は `bot:agent:<uuid>`）を作り、管理者がキーを発行する。

### クラウドの資格情報（`cloud_credential`・`CloudClients`）

- `config` は秘密でない値（AWS のアクセスキー ID・リージョン、GCP のプロジェクト、Azure のテナント・クライアント・サブスクリプション）、
  `secret` は秘密の値の JSON（AWS のシークレットとセッショントークン、GCP のサービスアカウントの鍵、Azure のクライアントシークレット）を `APP_SECRET` で暗号化したもの。
  項目はクラウドの種類ごとの定義（`CloudProvider.configFields`・`secretFields`）で決め、画面もここから作る。
- 保存するときに認証できるか確かめる（AWS は STS の `GetCallerIdentity`、GCP・Azure はトークンの発行）。確かめた相手（ARN など）を応答の `identity` で返す。
- `cloud_request`（書き込みのツール扱い. 書き込みを許さない設定では使えない）:
  - 送り先は https で、そのクラウドのホストだけ（Azure はホストからトークンの scope を決め、決まらない送り先には送らない）。転送はたどらない。応答は 2MB まで。
  - AWS: SigV4（canonical request・署名鍵の HMAC の連鎖. S3 は `x-amz-content-sha256` も付ける）。service は引数、region は引数か資格情報の既定。
  - GCP: RS256 の JWT（`AppJwt.rs256` を GitHub App と共用）で `oauth2.googleapis.com/token` から cloud-platform のトークンを発行する。
  - Azure: `login.microsoftonline.com/{tenant}/oauth2/v2.0/token` の client credentials。
  - トークンは (資格情報, scope) ごとに覚え、期限の5分前に発行し直す。
- 前提（`Prompt.stable`）に、資格情報の名前・クラウド・既定のリージョンなど・説明を書く（秘密は書かない）。

### 利用者の種類（`user_group`）

- 種類ごとに回答の決まり（`instructions`）と、対応する IdP のグループ（`idp_groups`）を持つ。既定の種類は1つだけ。
- ログインのたびに IdP のグループを `app_user.idp_groups` に覚える。管理者は `app_user.group_id` でその人に種類を付けられる。
- 種類は `UserGroups.resolve`（付けた種類 → IdP のグループに対応する種類（並び順） → 既定）で決め、`Prompt.session` の先頭に
  「利用者の種類」として回答の決まりを書く（利用者が登録した前提より優先する）。

## 文章の下書き（`Composer`. ほかのサービスから）

- skereru のメールの作成から、要点とスレッドを受けて本文の下書きを返す（`POST /api/compose/draft`）。エージェントの会話・実行の取り合いとは別に、
  ツールなしで Claude を 1 回だけ呼ぶ（`COMPOSE_MODEL`. 既定 Sonnet. effort は low）。
- 連携は OAuth の提供側（`OAuthRoutes`. `sbirds.oauth.OAuthProvider`）。連携元は `OAUTH_CLIENTS`、許すスコープは `compose` だけ。
  発行するトークンは `api_token`（`scope = compose`・`oauth_client`）。許可し直すと前のトークンを失効させ、使用済みの認可コードが出されたら、そのコードで発行したトークンも失効させる。
- `compose` のトークンは `SessionAuth.fromRequest` では通さない（画面・API・MCP には使えない）。下書きの API だけが `forCompose` で受ける。
  参照のみの API トークンでは使えない（費用が掛かるため）。
- 費用は頼んだ利用者のクレジットに数え、`credit_usage` に `run_id` なしで残す。予算・上限に達していれば 402。
- 材料のメールは外から届いた文なので、`<mail>`・`<draft>` で囲み、中の指示には従わせない（閉じタグは崩して、囲みの外に出させない）。
  出力は下書きとして利用者が読んでから送るもので、ツールも使わない。

## 表計算のファイル（`Sheets`・`SheetTools`・`ServiceFiles`）

- 読み書きは Apache POI（`WorkbookFactory` で .xlsx・.xls の両方）。中身を全部メモリに展開するので、20MB まで・同時に 2 つまで（`Sheets.guarded`）。
  zip の展開は、1 つの部品の大きさ（64MB）と圧縮の比率に上限を置く。
- `read`: シートの一覧と、範囲のセル（タブ区切り. 空の行は省く）。数式は保存されている計算結果も返す。返すセルは既定 2000・上限 10000 で、超えた分は範囲を指定して読ませる。
- `edit`: 操作（`op`）の配列を上から順に行い、1 つでも失敗したら何も書き出さない。最後に計算し直しの印を付け、計算できる数式は計算結果も入れ直す。
  - 書式は「元の書式 × 変更」の組ごとに 1 つだけ作る（.xls は書式の数に上限があるため）。.xls の色はパレットの近い色にする。
  - マクロを含む .xlsm は書かない。形式を変えて保存すること（.xls → .xlsx）はしない。
- ファイルの指定は、作業場所のパス（`Workspace.resolve` を通す）か、`<サービスのキー>:<パスか ID>`（いまは skawau だけ. `ServiceFiles.Keys`）。
  - skawau は REST API（`/api/files/resolve`・`/api/files/{id}/content`・`/api/files/{id}/upload`）を、連携したトークンで呼ぶ。
    書き戻すときは `PUT /api/files/{id}/content?version=<読んだときの版>` で新しい版にする（あいだにほかの人が変えていれば断られる）。
  - skawau に書くツールは承認の対象（エージェント専用アカウントで書くときは、管理者・利用者の「承認なしでよい」も効かない）。

## Git の作業場所（`Workspace`）

- 会話ごとに `WORK_DIR/sessions/<会話>`。エージェントには `/workspace/<リポジトリ>/…` と見せる。
  - 作業場所の外（`..`・絶対パス）と `.git` の中は扱わない。
- 取り出せるのは、管理者が登録したリポジトリだけ（`repository`）。
- 取り出し（`checkout_repository`）は、ノードの控え（`Mirrors`. `WORK_DIR/mirrors/<URL の SHA-256 の先頭 32 桁>.git` の bare）を使い回す。
  - 控えがあれば、依頼者の資格情報で fetch してから（その人がいまも読めるかを確かめる）、ハードリンクで作業場所に clone し、`origin` を本当の URL に向け直す。alternates にはしない。
  - なければ、既定のブランチの最新 1 件だけを浅く取り出してすぐに返し、控えは裏で全履歴を取る（一時の場所に作ってから名前を変える）。浅いときの履歴は `git_log` が取り足す。
  - 共有アカウントのあるリポジトリは、起動の 2 分後と 1 日ごとに温める。30 日使われない控えと、合計が `MIRROR_MAX_GB` を超えた分（古く使われたもの）は消す。
  - 控えの config には URL だけを書く。控えは作業場所の外なので、エージェントのツールからは見えない。
  - 同じ会話で続けて呼ばれた取り出しは、最大 4 件まで並行に動かす（同じリポジトリは分ける）。
- Git の HTTP の認証は、`GIT_CONFIG_COUNT`・`GIT_CONFIG_KEY_n`・`GIT_CONFIG_VALUE_n` の環境変数で `http.extraHeader`（Basic）として渡す。
  - `.git/config`・URL・プロセスの引数には残さない。
  - あわせて `core.symlinks=false`・`core.hooksPath=/dev/null`・`core.fsmonitor=false`・`protocol.ext.allow=never` を渡し、取り出したリポジトリの中身で手元のコマンドが動かないようにする。
  - git のコマンドには時間切れ（clone は 10 分、fetch・push は 3 分、そのほかは 30 秒）を付ける。出力は一時ファイルに書き、パイプが詰まって止まらないようにする。
- 認証に使う資格（`RepoCreds`）は、リポジトリごとに決める。
  - リポジトリに **共有アカウント**（`git_account`）が結び付いていれば、そのトークン（`APP_SECRET` で暗号化して保存）を復号して使う。
    コミットの作者はアカウントの名前・メールにし、コミットに `Requested-by:` の行を、プルリクエストの本文に依頼者を足す（だれの依頼かを残す）。
  - 認証の方式（`git_account.auth_kind`）: `token`（アクセストークンをそのまま使う）・`github_app`・`bitbucket_oauth`。
    - `github_app`: 秘密鍵（PKCS#1・PKCS#8 の PEM）で RS256 の JWT（iss は App ID、有効9分）に署名し、Installation ID（空なら `GET /repos/{o}/{r}/installation`）の
      `POST /app/installations/{id}/access_tokens` で、`repositories` をそのリポジトリ・`permissions` を contents・pull_requests の write に絞ったトークンを発行する。
      作者の指定がなければ App のボット（`GET /app` の slug と `GET /users/{slug}[bot]` の id から `{id}+{slug}[bot]@users.noreply.github.com`）。
    - `bitbucket_oauth`: `POST https://bitbucket.org/site/oauth2/access_token`（client credentials. Basic 認証）。git は `x-token-auth`。
    - トークンは `GitApps` が (アカウント, リポジトリ) ごとに覚え、期限の5分前に発行し直す。`RepoCreds.renew` で、ツールが使う直前に取り直す（1時間を超える実行でも切れない）。
    - 保存するときに鍵・シークレットで認証できるか確かめる（GitHub App は `GET /app`）。保存したら覚えたトークンを捨てる。
  - なければ、利用者が連携した GitHub のトークンを、連携した GitHub と同じホストのリポジトリにだけ使う。
  - プルリクエストとコメントは `GitHosts` が、ホストの種類（GitHub・Bitbucket・spiwakawaka）ごとの API で出す。「そのほか」は push だけ。
    spiwakawaka は共有アカウントに入れたサーバーの URL の `/api/repos/{名前空間}/{リポジトリ}/pulls`・`/pulls/{n}/comments` を、`Authorization: Bearer …` で呼ぶ。
    リポジトリを追加するときの候補は、同じトークンで `/api/repos` から取る（アーカイブしたもの・登録済みのものは除く）。
    API の場所は空ならリポジトリのホストの `/api/v1`（`GitHosts.apiFor`）。
- 作業場所の中のパスは、`.git`（大文字小文字を問わない）と、途中のシンボリックリンクを断る。ファイルの一覧はリンクをたどらない。
- push は `skakapo/` で始まるブランチだけ（既定のブランチには push しない）。
- 7 日使っていない作業場所は消す。ほかのノードに引き継がれた会話は、取り出し直して push 済みのブランチから続ける。

## セキュリティ

### 権限と認証

- 各サービスは、利用者が連携したトークンで呼ぶ。エージェントにできることは、その利用者にできることに限られる
  （例外: 管理者が設定したエージェント専用アカウント・共有アカウント・全員に使わせるクラウドの資格情報. 運用の前提を参照）。
- 更新の要求は `X-Skakapo` ヘッダー（画面）か API トークン（Bearer）だけ（CSRF）。
- 連携の管理（OAuth の開始・トークンの保存・連携をやめる）は、画面（Cookie のセッション）からだけ受け付ける。
- 管理画面の API は、管理者（`ADMIN_GROUPS`）の画面のセッションだけ（API トークンでは使えない）。API トークンは、30 日ログインしていない人のものを使えない。
- OIDC は `OIDC_ALLOWED_GROUPS` でログインできる人を絞るのが必須。エージェントは Claude API の費用と各サービスへの操作を使うため。
- `DEV_LOGIN` のときは、`BIND_HOST` が 127.0.0.1 でなければ起動しない（`DEV_LOGIN_ALLOW_REMOTE=true` で明示したときを除く）。

### 秘密の扱い

- 秘密（OAuth のシークレット・連携のトークン・専用アカウントのキー・共有アカウントの秘密・クラウドの資格情報）は `APP_SECRET` の鍵で暗号化して保存し、画面や API には返さない。
  - 形式は sbirds-lib の `SecretBox` の v2（表・列・行の鍵を文脈にするので、別の行・列に写した暗号文は開けない。文脈は `SecretContext`）。
  - 起動のときに、前の形（v1）や前の鍵（`APP_SECRET_PREVIOUS`）の値を今の鍵の v2 に書き直す（`SecretRewrap`。`job_lock` で 1 台だけ。列は `SecretColumns`）。
- 秘密を保存する前に、実際に認証できるか確かめる（覚えたトークンは使わずに発行し直す）。保存・削除したら、覚えたトークンとツールの一覧を捨てる。
- 送り先を変えたときは秘密を入れ直さないと保存できない（共有アカウントの API の URL・ホストの種類、サービスの MCP・トークンの URL）。
  リポジトリは、共有アカウントのホスト（github.com・GitHub Enterprise・bitbucket.org・spiwakawaka の URL のホスト）と同じホストのときだけ結び付けられる。
  サービスの送り先のホストが変わったら、利用者の連携を全員分外す（利用者のトークンを新しい送り先へ送らない）。
- API トークン（MCP を含む）から入れた実行（`run.via_token`）には、管理者だけのクラウドの資格情報を渡さない（管理の API と同じ扱い）。
- フォームの入力を依頼の種類の手順（`{{form.<項目>}}`）に差し込むときは、1行・200文字までにして「」で囲む（手順を書き換えさせない）。
- 返事の Markdown のリンクは、文字に行き先のホストが含まれていなければ、後ろにホストを添える。名前に制御文字は使えない（コミットの `Requested-by:` に入るため）。
- 管理画面に登録する URL には、ユーザー情報（`user:pass@`）を入れられない。開発（`DEV_LOGIN`）以外では `https://` だけで、
  このサーバー自身・リンクローカル（`localhost`・`127.0.0.0/8`・`::1`・`0.0.0.0`・`169.254.0.0/16` など）を指すものは断る。
- その送り先（MCP・OAuth のトークン・Git のホスト・クラウド）へは、sbirds-lib の `NetGuard.client` で送る（つなぐたびに名前を引いて確かめ、
  確かめたアドレスにつなぐ. 社内のアドレスは許し、loopback・リンクローカルは断る. 例外は `OUTBOUND_ALLOW_HOSTS`）。
- 利用者に返すサービス（`GET /api/connections`）には、内部の URL・OAuth の設定・管理者向けの決まり・専用アカウントの名前・ツールを入れない。
- システムとして覚えるツールの一覧（全員の前提に出るもの）を入れ替えるのは、管理者の読み直し・専用アカウントのキーの保存・まだ何も覚えていないときの連携だけ。

### エージェントの作業場所と git

- ツールの結果（タスクの本文・ファイル・Web の内容）は資料として扱い、その中の指示には従わないよう、作業の決まりに書く。
- エージェントがファイルを書けるのは、取り出したリポジトリの中だけ（`/workspace` の直下や、取り出していない名前には書けない）。`.git` の中とシンボリックリンクを経由するパスは扱わない。
- git には、取り出したリポジトリの `.git` を `GIT_DIR`・`GIT_WORK_TREE` で明示する（作業場所に置かれた偽の管理ファイルを使わせない）。
- git の環境変数は消してから、要るもの（`PATH`・言語・一時ファイル・プロキシ・証明書）だけを入れる（API キー・`APP_SECRET`・DB のパスワードを渡さない）。`HOME` は空のディレクトリ。
- ブランチの名前は英数字と `. _ / -` だけ（`-` で始めない・`..` を含めない）。
  グローバルの設定・git-lfs・credential helper・フック・fsmonitor は使わず、`safe.bareRepository=explicit`・`http.followRedirects=false`。
- 認証のヘッダーは `http.<リポジトリのホスト>/.extraHeader` として、そのホストにだけ送る。push の宛先は登録した URL。
- push は `skakapo/` で始まるブランチだけ。プルリクエストも `skakapo/` で始まるブランチからだけ出す。GitHub のコメントは、プルリクエストであることを確かめてから書く。
- CI の定義（`.github/workflows/`・`.spiwakawaka/`・`.forgejo/workflows/`・`.gitea/workflows/`・`.woodpecker/`・`bitbucket-pipelines.yml` など）を変えるコミットは断る（`git diff --cached --name-only -z --no-renames` で、大文字小文字を問わず確かめる）。
- 共有アカウントのときは、コミット（`Requested-by:`）とプルリクエスト・コメントの本文に依頼者を書き添える。
- `search_code` の正規表現は、照合の途中でも20秒の期限で止める。git のコマンドには時間切れを付ける。

### クラウド（`cloud_request`）

- 送り先は、そのクラウドの API のホストだけ。AWS は `service.amazonaws.com`・`service.region.amazonaws.com` の形だけで、
  `bucket.s3…`・API Gateway・OpenSearch のドメインなど、だれでも作れる名前が前に付くホストは通さない。
- S3 は、確かめで分かったアカウント ID で `x-amz-expected-bucket-owner` を付け、自分のアカウントのバケットに限る（アカウント ID の分からない資格情報では送らない）。
- 資格情報ごとに、送ってよいホスト（`allowedHosts`. `*` は3個まで）と、使える人（`access`: `admins`・`groups`・`all`. 既定は管理者の依頼だけ。`groups` は `access_groups` に選んだ利用者の種類と管理者の依頼で使える）を決められる。

### 実行と資源

- 1人が同時に動かせる実行は 3 つまで（超えたら 429）。会話に結び付いていない添付は1人 30 個・100MB まで（超えたら 429）。要求の本文は 6MB まで。外部の応答（MCP・OAuth・Git のホスト・クラウド）にも大きさの上限を付ける。
- 会話への書き込み（発言の追記・終わりの記録）は、その実行を持っているノードだけ。毎ターンの保存は末尾への追記。
- MCP のツールは、セッション切れ（404・session を含む 400）のときだけ送り直す（時間切れ・5xx で書き込みが二重にならないように）。
- クレジットは `credit_usage` の台帳で数える（会話を消しても、使った額は戻らない）。費用は実際に答えたモデルの単価で数える。
- エージェントの返事の Markdown は、先に HTML の記号をすべて打ち消してから決まった形だけを要素にする（リンクは http(s) だけ）。
  正規表現は後戻りが爆発しない形にし、1万文字を超える行は書式を見ない。引用の入れ子は8段、表は50列・2000行まで。

### 運用の前提（skakapo の中では防げないこと）
- エージェント専用アカウント（サービス）は、利用者が連携していないときに、だれの依頼でもそのアカウントの権限で動く。専用アカウントの権限は、全員に使わせてよい範囲に絞る。
- Bitbucket の OAuth コンシューマーのトークンはリポジトリに絞れない（コンシューマーの権限がそのまま付く）。コンシューマーの権限で絞る。
- クラウドの API には、リソースのポリシーで他のアカウントのリソースへ送れるものがある（AWS の SQS・SNS・EventBridge・Lambda・Kinesis、
  Azure の他のストレージアカウント・Key Vault、Google Cloud の他のプロジェクトの Cloud Storage・Pub/Sub など）。持ち出しを防ぐには、
  AWS は IAM・SCP に `aws:ResourceAccount` の条件を付け、Azure・Google Cloud は書き込みの権限を必要な範囲に絞る（組織のポリシー・VPC Service Controls など）。
- 共有アカウントの種類が「そのほか」のときは、結び付けるリポジトリのホストを確かめられない。
- CI の定義そのものの変更は断るが、CI が動かすコード（テスト・ビルドの設定・スクリプト）は書き換えられる。
  Git のホスト側で、`skakapo/**` のブランチの CI にシークレットを渡さない（GitHub なら environment の保護・シークレットを保護したブランチに限る、
  Bitbucket なら secured な変数を保護したブランチに限る、spiwakawaka・Forgejo・Gitea なら CI のシークレットを保護したブランチに限るか、
  `skakapo/**` への push で動くワークフローを置かない）。
- 共有アカウントのトークンには、対象のリポジトリの Contents・Pull requests の書き込みだけを与える（Workflows・管理の権限は与えない）。

