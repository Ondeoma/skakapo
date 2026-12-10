-- ツールの実行の承認. 書き込み・外部への送信・削除をしうるツールは、利用者が承認するまで実行しない（実行を止めて返事待ちにする）.
-- tool_use_id は Claude の tool_use の ID（会話の中で一意）. executed_at は承認したものを実行し始めた時刻（ノードが止まっても二重に実行しない）
create table tool_approval (
  session_id  uuid not null references agent_session(id) on delete cascade,
  tool_use_id text not null,
  name        text not null,
  input       jsonb not null,
  reason      text not null default '',
  decision    text not null default 'pending' check (decision in ('pending', 'approved', 'rejected')),
  decided_by  uuid references app_user(id) on delete set null,
  created_at  timestamptz not null default now(),
  decided_at  timestamptz,
  executed_at timestamptz,
  primary key (session_id, tool_use_id)
);
create index tool_approval_pending_idx on tool_approval (session_id) where decision = 'pending';

-- API トークン（MCP を含む）から入れた実行か（管理者だけのクラウドの資格情報は、画面から入れた実行にだけ渡す）
alter table run add column via_token boolean not null default false;

-- 会話に結び付いていない添付（利用者ごとの数・合計の確かめと、1日たったものの掃除）
create index attachment_unlinked_idx on attachment (user_id, created_at) where session_id is null;

-- 利用者が「この会話では、以後は確かめない」としたツールの名前
alter table agent_session add column approved_tools text[] not null default '{}';
