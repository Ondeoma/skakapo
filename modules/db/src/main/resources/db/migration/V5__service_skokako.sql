-- 既に動いている環境にも、QA データベースの skokako を足す（新しい環境は Defaults.services で入る. URL と OAuth は管理者が入れる）
insert into service (id, key, name, kind, description, enabled, manual_token, position)
select gen_random_uuid(), 'skokako', 'skokako', 'sbirds',
       'QA データベース（社内の決まり・製品の FAQ・チェックシートへの回答集）。質問に答えるときは、まず search_qa で探す（database を省くと見られるデータベースをまとめて探す）。答えを伝えるときは QA の URL を添える。',
       true, false, coalesce((select max(position) from service), 0) + 1
where exists (select 1 from service)
on conflict (key) do nothing;
