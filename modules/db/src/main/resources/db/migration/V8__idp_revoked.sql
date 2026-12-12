-- IdP（sruru）で使えなくなった利用者の印（管理者が手で付ける disabled とは別. IdP で戻すと外す）
alter table app_user add column idp_revoked_at timestamptz, add column idp_revoked_reason text;
