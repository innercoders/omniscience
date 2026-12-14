#!/usr/bin/env bash
# Regression check: the parser must read a replay to its end and the processors must build a blob
# from it. A clarity older than the replay's Dota build stops partway through (no epilogue, no blob),
# so run this on a replay of the current build after a clarity upgrade or a Dota patch.
#
#   scripts/check-replay.sh <replay.dem>
#
# Uses the parser at PARSER_URL when set; otherwise starts target/stats-0.1.0.jar for the run.
set -euo pipefail

REPLAY="${1:?usage: scripts/check-replay.sh <replay.dem>}"
[ -r "$REPLAY" ] || { echo "FAIL: cannot read $REPLAY" >&2; exit 2; }
REPLAY="$(cd "$(dirname "$REPLAY")" && pwd)/$(basename "$REPLAY")"
cd "$(dirname "$0")/.."

WORK="$(mktemp -d)"
SERVER=""
cleanup() {
  if [ -n "$SERVER" ]; then
    kill "$SERVER" 2>/dev/null || true
    wait "$SERVER" 2>/dev/null || true
  fi
  rm -rf "$WORK"
}
trap cleanup EXIT
fail() {
  echo "FAIL: $1" >&2
  if [ -s "$WORK/parser.log" ]; then grep -a -m 3 -E 'Exception|Error' "$WORK/parser.log" >&2 || true; fi
  exit 1
}

if [ -z "${PARSER_URL:-}" ]; then
  PARSER_URL="http://localhost:5600"
  java -jar target/stats-0.1.0.jar 2> "$WORK/parser.log" &
  SERVER=$!
  for _ in $(seq 1 100); do
    curl -fsS -o /dev/null "$PARSER_URL/healthz" 2>/dev/null && break
    kill -0 "$SERVER" 2>/dev/null || fail "the parser did not start"
    sleep 0.2
  done
fi

# The parser answers 200 before it reads the replay and drops the connection when it gives up, so
# curl's exit code is not the verdict: the epilogue entry is.
curl -sS -X POST -T "$REPLAY" "$PARSER_URL" 2> "$WORK/curl.log" > "$WORK/entries.ndjson" || true
grep -q '"type":"epilogue"' "$WORK/entries.ndjson" ||
  fail "the parser stopped before the end of the replay ($(wc -l < "$WORK/entries.ndjson") entries, no epilogue)"
node processors/createParsedDataBlob.mjs < "$WORK/entries.ndjson" > "$WORK/blob.json" 2> "$WORK/node.log" ||
  fail "processors/createParsedDataBlob.mjs built no blob"

node - "$WORK/blob.json" "$WORK/entries.ndjson" <<'NODE'
const fs = require('node:fs');
const blob = JSON.parse(fs.readFileSync(process.argv[2], 'utf8'));
const entries = fs.readFileSync(process.argv[3], 'utf8').split('\n').filter(Boolean).map((l) => JSON.parse(l));
const problems = [];
const epilogue = JSON.parse(entries.find((e) => e.type === 'epilogue').key);
const lastInterval = Math.max(...entries.filter((e) => e.type === 'interval').map((e) => e.time));
if (!(lastInterval > 0)) problems.push('no interval entry after the horn');
if (blob.players?.length !== 10) problems.push(`players: ${blob.players?.length}, expected 10`);
for (const p of blob.players ?? []) {
  const minutes = Math.floor(lastInterval / 60) + 1;
  if (p.times?.length !== minutes) problems.push(`player_slot ${p.player_slot}: ${p.times?.length} minute samples, expected ${minutes}`);
  if (p.gold_t?.length !== p.times?.length) problems.push(`player_slot ${p.player_slot}: gold_t and times differ in length`);
  if (!Object.keys(p.purchase ?? {}).length) problems.push(`player_slot ${p.player_slot}: no purchases`);
}
if (!blob.radiant_gold_adv?.length) problems.push('radiant_gold_adv is empty');
if (problems.length) {
  console.error(`FAIL: incomplete blob\n  ${problems.join('\n  ')}`);
  process.exit(1);
}
console.log(`OK: ${entries.length} entries, epilogue at ${epilogue.playbackTime_}s of playback, last in-game second ${lastInterval}, 10 players x ${blob.players[0].times.length} minute samples`);
NODE
