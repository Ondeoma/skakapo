-- ほかのサービス（skereru など）への認可（OAuth 2.0 の認可コード + PKCE）. 表の形は sbirds.oauth.OAuthCodeStore のもの
create table oauth_code (
  code_hash      bytea primary key,
  client_id      text not null,
  redirect_uri   text not null,
  user_id        uuid not null references app_user(id) on delete cascade,
  code_challenge text not null,
  scope          text not null,
  expires_at     timestamptz not null,
  used_at        timestamptz
);
create index oauth_code_expires_idx on oauth_code (expires_at);

-- 認可で発行したトークンのクライアント（許可し直したときに前のトークンを失効させる）.
-- スコープ compose は、文章の下書き（/api/compose/…）にだけ使える
alter table api_token add column oauth_client text;
create index api_token_oauth_idx on api_token (user_id, oauth_client) where oauth_client is not null;
alter table api_token drop constraint api_token_scope_check;
alter table api_token add constraint api_token_scope_check check (scope in ('read', 'write', 'compose'));
