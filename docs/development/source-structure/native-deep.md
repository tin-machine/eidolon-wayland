# Rust・Kotlin・JNI の調査（実験版）

[Python Deep](source-structure-deep-analysis.md) と並行する opt-in profile。
**通常の CLI はコンパイラやビルドを起動しない。** 対象は clean な Git の HEAD。
未追跡ファイルは対象外。生成物はリポジトリ外で非公開に保つ。
グラフは未使用判定、型安全性・所有権の証明、テストや HMD の受入結果ではない。

## 読み取りの手順

CPython 3.12–3.14 の専用 venv で、評価時は 3.14 と
`tree-sitter==0.27.0 tree-sitter-rust==0.24.2 tree-sitter-kotlin==1.1.0` を使用した。
`python` はその venv の実行系。対象とツールが別 checkout なら CLI は絶対パスで指定する。

```sh
umask 077
out=$(mktemp -d)
python scripts/deep_structure.py repository-deep --native --repo . > "$out/native.json"
python scripts/deep_structure.py verify --native --repo . --artifact "$out/native.json"
# ID は言語名:配列添字。同じ SHA・生成条件の中でのみ有効。
jq -r '.rust.functions|to_entries[]|select(.value.name|endswith("_nativePtyImage"))|"rust:\(.key)"' "$out/native.json"
python scripts/deep_structure.py targeted-deep --native --repo . \
  --artifact "$out/native.json" --symbol "$symbol" --direction in --hops 2 --max-bytes 32000
```

`--native` はサブコマンドの直後に置く。出力は stdout。既存 Python コマンドの出力形式は変更しない。
`--direction` は in / out / both、範囲は 0–3 hops、1–500 nodes、1–2000 edges、1024–1048576 bytes。
root も入らなければ拒否。先に意味参照、次に JNI 候補、最後に語彙上の候補を各ノードで探索する。
`slice_truncated` は表示上限、`graph_omitted_candidates` は語彙候補を各16件までとした影響（グラフ全体）。
`unresolved_calls` は検出した呼出のうち候補なしの件数で、未検出の呼出や macro 展開を含まない。
位置は 1 始まりの行、0 始まりの UTF-16 列と offset。byte は UTF-8。test_candidate はファイルパスのヒューリスティック。

`native-deep --incremental` は信頼できる個人用 checkout の Git 管理領域に、blob・path・解析器・Python・文法バージョン別の構文結果だけをキャッシュする。
全呼出候補、コンパイラ結果の結合、JNI は毎回作り直す。verify と artifact を指定した探索はキャッシュを使わず再生成してバイト比較する。
`native-deep --diff "$base_sha"` は同じ構文プロファイルで base と HEAD のファイルと JNI 名称辺の差を出す。型の意味的な同値性を判定するものではない。
文法が欠ける場合は言語別 status が unavailable。partial はパースエラーあり。構文候補は失敗した部分の外でも不完全になり得る。

## コンパイラの結果を追加する

**信頼済み・隔離済みビルドでのみ**実行する。Cargo は build.rs や proc macro、Gradle はプラグインを実行する。
通常のツール実行や CI への導入は不要。ビルド用に新しい空の絶対パス `$out` を用意し、開始時に clean な
`rev=$(git rev-parse HEAD)` を記録する。別ビルド、失敗・途中の出力を混ぜない。以下は Linux ホストの例。
依存を事前に用意する。Rust は固定 1.95.0 と rust-analyzer、rust-src、リポジトリの patched dependencies が必要。

```sh
export CARGO_NET_OFFLINE=true
cargo metadata --offline --locked --format-version 1 --filter-platform x86_64-unknown-linux-gnu > "$out/cargo-host.json"
rust-analyzer lsif --exclude-vendored-libraries . > "$out/host.lsif"
cargo rustc --offline --locked -p eidolon-model --lib -- --emit=mir="$out/model.mir"
```

LSIF は 0.5、UTF-16、rust-analyzer の出力順と item 参照に限定。診断は別途確認する。
rust_analyzer_reference は宣言位置への参照であり、動的ディスパッチ先の断定ではない。
`mir` は eidolon-model のテキスト MIR の一部。パスと関数名が一意な候補のみ。行は MIR 上の位置。
借用生成・move・drop・cleanup・unwind とブロック内の直接の def-use のみを観測し、借用期間・別名・経路実現性は保証しない。

Kotlin は K2 2.4.21 の IR コンパイラプラグイン。外部の standalone Analysis API ではない。
`DEEP_K2_CLASSPATH` は信頼した kotlin-compiler-embeddable、stdlib、script-runtime（いずれも 2.4.21）、
kotlin-reflect 2.3.0、kotlinx-coroutines-core-jvm 1.10.1、annotations 23.0.0 の絶対 jar パスをコロン区切りで指定。
次は Bash の例。ツール側の scripts への絶対パスを `tools` に設定。

```bash
export DEEP_SOURCE_ROOT="$PWD" DEEP_K2_JAR="$out/k2.jar" DEEP_K2_OUTPUT="$out/kotlin.tsv"
mkdir -p "$out/plugin/META-INF/services"
echo deep.Registrar > "$out/plugin/META-INF/services/org.jetbrains.kotlin.compiler.plugin.CompilerPluginRegistrar"
java -cp "$DEEP_K2_CLASSPATH" org.jetbrains.kotlin.cli.jvm.K2JVMCompiler \
  -no-stdlib -no-reflect -cp "$DEEP_K2_CLASSPATH" -d "$out/plugin" "$tools/DeepK2.kt"
jar cf "$DEEP_K2_JAR" -C "$out/plugin" .
android/gradlew -p android --offline --no-daemon --no-build-cache \
  -I "$tools/deep-k2.init.gradle" -Pkotlin.incremental=false \
  -Pkotlin.compiler.execution.strategy=in-process :app:compileDebugKotlin
# このビルドの NativeBridge.class を一意に確認してから指定
javap -p -s -c "$bridge_class" > "$out/bridge.javap"
```

K2 IR の宣言位置・型・引数位置、分岐・例外・suspend・局所変数参照を取得する。
k2_ir_reference は同じ module の対応するソース宣言が一意な場合のみ。生成コードや暗黙の呼出、外部 API、
別 variant・test 等の module 外は網羅しない。ネストした lambda の実行時期やスレッドは推定しない。
JNI は明示的な object の external と Rust の no_mangle wrapper、リテラルの登録配列と静的 callback の一部が対象。
compatible_shape は引数と戻り型の単純な形状比較であり、ABI の証明ではない。
`jni_flow_candidates` は対応する K2 呼出の引数 offset → Rust 仮引数番号（環境と class を含む）と戻り先の候補。

### 生成条件を固定する

`$out/producer.json` に公開可能な解析器版、対象 target、機能・variant、ビルド条件、欠測と警告を JSON object として記録。
ツールはファイル名を限定し、存在する入力だけを採用する。プロファイル名は生成条件ごとに変える。
producer が宣言した出所をハッシュだけで認証することはできない。署名やビルド証明ではない。
Git が示す SHA・差分、classpath、各コンパイラの成功と警告を人が確認する。

```bash
test "$rev" = "$(git rev-parse HEAD)" && test -z "$(git status --porcelain)" || exit 1
python "$tools/deep_manifest.py" --revision "$rev" --profile "$profile" \
  --producer "$out/producer.json" "$out" > "$out/manifest.json"
opts=(--evidence "$out/manifest.json" --profile "$profile")
python "$tools/deep_structure.py" repository-deep --native "${opts[@]}" > "$out/native.json"
python "$tools/deep_structure.py" verify --native "${opts[@]}" --artifact "$out/native.json"
python "$tools/deep_structure.py" targeted-deep --native "${opts[@]}" --artifact "$out/native.json" \
  --symbol "$symbol" --direction in --hops 2 --max-bytes 32000
```

[測定と制限](native-deep-evaluation.md)。実コンパイラの小標本テストは同じ隔離環境から
`python "$tools/tests/deep_compiler_check.py"`。通常のテスト探索からはビルドを開始しない。
