// @snippet: {"description":"Rebuild Eidolon Wayland's Python Deep index on each call, then return a bounded one-hop candidate slice for an exact symbol ID. Requires a clean tracked worktree; reports timings and missing symbols, never proves absence of callers.","input":{"type":"object","properties":{"symbol":{"type":"string","minLength":1,"maxLength":512}},"required":["symbol"],"additionalProperties":false},"timeoutMs":120000}
const quote = (s) => "'" + s.replace(/'/g, "'\\''") + "'";
const result = await tools.bash({timeout: 105, command: `
set -eu
cd -- "$(git rev-parse --show-toplevel)"
if [ ! -f .pi/snippets/eidolon_deep_lookup.js ] || [ ! -f scripts/deep_structure.py ]; then
  printf '%s\\n' '{"status":"wrong_repository","note":"Launch Pi from the Eidolon Wayland checkout."}'
  exit 0
fi
symbol=${quote(input.symbol)}
revision=$(git rev-parse HEAD)
if [ -n "$(git status --porcelain --untracked-files=no)" ]; then
  jq -n --arg revision "$revision" '{status:"dirty_tree",$revision,note:"Use a clean checkout or read the working source directly."}'
  exit 0
fi
dir=$(mktemp -d)
trap 'rm -rf -- "$dir"' EXIT
start=$(date +%s%3N)
python3.14 scripts/deep_structure.py repository-deep --repo . --output "$dir/repo.json" > /dev/null
build_ms=$(( $(date +%s%3N) - start ))
revision=$(jq -er '.snapshot.revision' "$dir/repo.json")
start=$(date +%s%3N)
found=$(jq -r --arg symbol "$symbol" 'any(.functions[]; .id == $symbol)' "$dir/repo.json")
if [ "$found" = false ]; then
  python3.14 scripts/deep_structure.py verify --repo . --artifact "$dir/repo.json" > /dev/null
  jq -n --arg revision "$revision" --arg symbol "$symbol" --argjson build_ms "$build_ms" --argjson lookup_ms "$(( $(date +%s%3N) - start ))" '{status:"symbol_not_found",$revision,$symbol,$build_ms,$lookup_ms,note:"No exact function ID in this Python index. Check the ID and read source for uncovered code; this does not establish absence of callers."}'
else
  python3.14 scripts/deep_structure.py targeted-deep --repo . --artifact "$dir/repo.json" --symbol="$symbol" --hops 1 --max-nodes 24 --max-edges 32 --max-bytes 12000 --output "$dir/slice.json" > /dev/null
  jq --argjson build_ms "$build_ms" --argjson lookup_ms "$(( $(date +%s%3N) - start ))" '. + {status:"found",$build_ms,$lookup_ms}' "$dir/slice.json"
fi`});
if (result.exit_code !== 0 || result.truncated) return {status: "analysis_error", detail: String(result.output).slice(-2000)};
return JSON.parse(result.output);
