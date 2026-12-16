-- エージェントが作って利用者に渡すファイル（share_file）. 会話の添付の合計の上限には数えない
alter table attachment add column output boolean not null default false;
