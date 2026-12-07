#!/usr/bin/env bash
# 複数台の構成（scripts/ha-up.sh）の試験: ノードを止めながら、会話の作成・読み出しが続けられるか（流れは lib.sh の ha_check）.
# ANTHROPIC_API_KEY が無くても試せるよう、エージェントの実行そのものは見ない（実行はキーが無い旨で失敗して終わる）
set -euo pipefail
cd "$(dirname "$0")/.."
source scripts/lib.sh
TYPE="ha_$(date +%H%M%S)"
# 試験用の依頼の種類（題名と内容だけのフォーム）
ha_prepare() {
  ha_api POST /api/admin/request-types "{\"key\":\"$TYPE\",\"label\":\"HA 試験\",\"fields\":[{\"name\":\"title\",\"label\":\"題名\"},{\"name\":\"description\",\"label\":\"内容\",\"kind\":\"textarea\"}]}" >/dev/null
}
# 同時に進められる依頼は 1 人 3 つまでなので、前の実行が終わる（キーが無くて失敗する）まで待って作り直す
ha_create() {
  ha_retry ha_api POST /api/sessions "{\"requestType\":\"$TYPE\",\"values\":{\"title\":\"$1\",\"description\":\"複数台の試験\"}}" | ha_json "d['id']"
}
ha_read() { ha_api GET "/api/sessions/$1"; }
ha_count() { ha_api GET /api/sessions | ha_json "len([s for s in d if s['requestType'] == '$TYPE'])"; }
ha_ids() { ha_api GET /api/sessions | ha_json "' '.join(s['id'] for s in d if s['requestType'] == '$TYPE')"; }
# 待っている・動いている実行が残っていない（全部が失敗で終わった）
ha_settled() { [ "$(ha_api GET /api/sessions | ha_json "len([s for s in d if s['requestType'] == '$TYPE' and s['status'] in ('queued', 'running')])")" = 0 ]; }
ha_extra() {
  echo "== 実行がどれも 1 回だけ、実行するノード（node-a・node-b. node-c は WORKER_SLOTS=0）で終わったか"
  ha_retry ha_settled >/dev/null
  local id out bad=0 nodes=""
  for id in $(ha_ids); do
    out=$(ha_read "$id" | ha_json "(d['run'] or {}).get('status', '-'), (d['run'] or {}).get('node') or '-', len([e for e in d['events'] if e['kind'] == 'error'])" | tr -d "(),'")
    set -- $out
    nodes="$nodes $2"
    if [ "$1" != failed ] || [ "$2" = node-c ] || [ "$2" = - ] || [ "$3" != 1 ]; then echo "NG: $id: 実行 $1・ノード $2・エラー $3 回"; bad=1; fi
  done
  echo "実行したノード: $(echo $nodes | tr ' ' '\n' | sort | uniq -c | awk '{printf "%s %s 件  ", $2, $1}')"
  [ "$bad" = 0 ] && echo "OK: どの実行も 1 回だけ終わり、node-c は実行していない"
}
ha_check
