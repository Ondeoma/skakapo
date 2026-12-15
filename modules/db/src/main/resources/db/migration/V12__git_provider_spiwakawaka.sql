-- Git のホストから Forgejo をやめ、spiwakawaka（sBirds の Git のホスティング）を足す.
-- Forgejo の共有アカウントは「そのほか（push だけ）」に移す（プルリクエストは出さなくなる）.
alter table git_account drop constraint git_account_provider_check;
update git_account set provider = 'other' where provider = 'forgejo';
alter table git_account add constraint git_account_provider_check
  check (provider in ('github', 'bitbucket', 'spiwakawaka', 'other'));
comment on column git_account.api_url is '空なら既定（GitHub・Bitbucket の API）. spiwakawaka はサーバーの URL（必須）';
