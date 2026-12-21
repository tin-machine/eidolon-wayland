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
`slice_truncated` は node・edge・byte 上限による省略、または指定方向の hop 境界に未表示の辺が残ることを示す。既に表示した辺を逆向きにたどれるだけの場合は打ち切りとしない。`graph_omitted_candidates` は語彙候補を各16件までとした影響（グラフ全体）。
`unresolved_calls` は検出した呼出のうち候補なしの件数で、未検出の呼出や macro 展開を含まない。
位置は 1 始まりの行、0 始まりの UTF-16 列と offset。byte は UTF-8。`test_candidate` は構文上のテスト印またはファイルパスによる候補。Kotlin の `external` 宣言は、JNI 名を解決できない場合もパスだけではテスト候補にしない。

`native-deep --incremental` は信頼できる個人用 checkout の Git 管理領域に、blob・path・解析器・Python・文法バージョン別の構文結果だけをキャッシュする。
全呼出候補、コンパイラ結果の結合、JNI は毎回作り直す。verify と artifact を指定した探索はキャッシュを使わず再生成してバイト比較する。
`native-deep --diff "$base_sha"` は同じ構文プロファイルで base と HEAD のファイルと JNI 名称辺の差を出す。型の意味的な同値性を判定するものではない。

両 SHA の信頼済みコンパイラ結果を別ディレクトリで用意した場合は、変更宣言への逆向きの参照経路も取得できる。

```sh
python scripts/deep_structure.py native-deep --diff "$base_sha" \
  --base-evidence "$base_out/manifest.json" --evidence "$out/manifest.json" \
  --profile "$profile" --hops 3 --max-bytes 32000
```

`semantic_impact.before` / `after` は各 SHA 内で独立した候補。変更 blob 内の宣言で、同じパスの相手側に同一の宣言テキストがないものを起点とする。行移動だけでは変更としない。同一テキストの重複、宣言外の設定やマクロの変更、参照先だけの変化は網羅しない。
`paths[].steps` は呼出元から `changed` までの順で、`caller` は宣言位置、`line` / `column` は参照位置。JNI は K2 観測下の静的宣言と javap・Rust の互換形状がそろう候補だけで、`site_kind: jni_declaration` の行は呼出行ではない。語彙候補・動的登録・callback はこの影響経路に含めない。
`test_candidate` の根拠は `test_basis` の構文上のテスト印またはパス。テストの実行・検出・合格の証明ではない。`type_unknown` は参照と型の確度の違い、`reference_gaps` は各グラフ全体の欠測理由別件数を示す。
SHA・profile・producer・入力種別・記録された classpath / Cargo 構成などの不一致、両側に残る Kotlin ファイルの観測集合の違いは拒否する。未記録の構成の同一性は保証しない。
各起点と呼出元の組では最初の最短経路だけをさらに展開する。上限は両側合計で HEAD 側から適用し、重複表示する経路の各ステップも辺数に含む。`truncated_by` は hop・node・edge・byte の打ち切り理由。差分と出所だけでバイト上限を超える場合は拒否する。
文法が欠ける場合は言語別 status が `unavailable`。`partial` はパースエラーあり。構文候補は失敗した部分の外でも不完全になり得る。
片方の言語が解析できる場合はその言語を探索できる。slice と意味差分の `before` / `after` は `coverage` に両言語の状態を、`parser_errors` に利用不能なパーサの例外種別を残す。この診断と末尾改行も出力バイト上限に含む。解析器構成が異なる成果物は、同じ SHA でも使い回せない。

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
`trait_member` は構文上の required / default / implementation と単純な名前を記録する。
`trait_impl_candidates` は一意な LSIF 定義が impl 内のメソッドを指す場合だけその添字を含む。
trait 宣言への参照から同名の impl を補わない。実行時の選択は `dispatch_unknown`。
LSIF が明示的に `textDocument/typeDefinition` を出した場合は、呼出セレクタの UTF-16 開始・終了位置が
一意に一致し、`typeDefinitionResult` の `item` が文書の一致する一つの追跡対象内範囲を指すときだけ、
`type_definition` にその位置を記録する。`next` は一意な resultSet の連鎖を最大16頂点までたどる。
ルートと文書は authority のない絶対パスの `file:` URI に限定する。型定義先の両端は対象 SHA の追跡 blob 上で検証し、
行・列の範囲外や UTF-16 サロゲート対の途中は `lsif_type_target_out_of_bounds` とする。
明示的な `contains` がセレクタまたは型定義先の文書と矛盾する場合は `lsif_type_document_mismatch` とする。
`contains` がない範囲は従来どおり rust-analyzer の文書出力順を前提にし、型定義先は `item` の文書とも照合する。
セレクタまたは型定義先の文書 ID に異なる URI が記録されていれば、片方が追跡対象外でも、型観測を `lsif_type_document_conflict` とする。
`typeDefinitionResult` は参照根拠にしない。型問い合わせ先の結果頂点が欠けている場合も、明示的な `referenceResult` がなければ `item` の `definitions` / `references` だけで参照を作らない。
競合、未対応形式、範囲や文書の欠測は `type_definition_unknown` に記録し、参照や hover の表示から補わない。
これはセレクタに対して報告された型定義位置であり、呼出式の結果型・具体化した受信者型・全実装集合ではない。
型定義だけでは参照・実装候補・探索辺を増やさない。参照のない型観測は全件グラフの呼出記録で確認する。
この観測が LSIF に出ない構成では、宣言参照が取得できても型定義は欠測のまま。製品出力での観測率は未検証。
Cargo の features は metadata の観測で、
空配列は有効な機能なし、null は resolve 情報の欠測。これだけで cfg や LSIF のビルド条件を推定しない。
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

K2 IR の宣言位置・呼出式の結果型・引数位置、分岐・例外・suspend・局所変数参照を取得する。
`ir_declaration_offset` は IR が示した宣言の開始位置、`result_type` は対応する呼出式の型の render 結果。
選択された overload への参照であり、候補集合・選択理由・任意のソース式の型や診断は取得しない。
`semantic_scope.kotlin.analysis_api` は `not_collected`。Analysis API との同等性は未検証。
k2_ir_reference は同じ module の対応するソース宣言が一意な場合のみ。生成コードや暗黙の呼出、外部 API、
別 variant・test 等の module 外は網羅しない。ネストした lambda の実行時期やスレッドは推定しない。
JNI は明示的な object の external と Rust の no_mangle wrapper、リテラルの登録配列と静的 callback の一部が対象。
Rust の `call_static_method` は、owner・メソッド名・descriptor がそれぞれ直接の通常または raw 文字列リテラルで、
パッケージ直下の Kotlin `object` にある非 external・非 suspend の `@JvmStatic` 宣言と一意に一致するときだけ候補にする。
対象 owner の javap があれば同じ descriptor の非 native・static メソッドも必要。
拡張 receiver を含む形状は照合しない。明示的な拡張宣言は receiver を省いた仮の descriptor で通常の overload と競合させないが、他の未知形状は一律に競合から除外しない。
`vararg` は未対応で、要素型の descriptor では結ばない。明示的な `Unit?` 戻り値は `Lkotlin/Unit;` とし、`V` とは区別する。戻り型を省略した式本体は `Unit` に置き換えて照合しない。
`@JvmName` / `@kotlin.jvm.JvmName` を明示した宣言は、識別子がバッククォート付きでもソース名で結ばない。変更後の JVM 名や import 別名からの解決も行わない。非 external の callback 宣言は動的登録の照合対象にしない。
形状不明と判定した一致候補の棄却理由は全件グラフの `rust.boundaries` に記録する。形状不明の宣言を含む複数一致は `ambiguous_callback_shape` とし、探索辺を作らない。descriptor の不一致などで候補がなければ `dynamic_unknown` のままとなる。
探索では Rust の呼出行 (`boundary_path` / `boundary_line`) から Kotlin の宣言へ出る辺を、Rust 側の `out` と Kotlin 側の `in` で確認できる。
文字列のエスケープ・変数・式、インスタンス callback、動的なクラス解決は追わない。Rust 側の receiver の型、実引数の整合性、JVM での呼出成功は証明しない。
compatible_shape は引数と戻り型の単純な形状比較であり、ABI の証明ではない。
`jni_flow_candidates` は対応する K2 呼出の引数 offset → Rust 仮引数番号（環境と class を含む）と戻り先の候補。

ハンドル結合では、object の初期化ブロック、フィールド初期化式、コンストラクタ本体から、同じ K2 モジュール内の
本体を確認できる final・非 suspend 関数を、object ごとに最大32宣言まで探索する。
委譲コンストラクタの実引数も探索する。`Any` 以外の上位型の初期化本体は解析せず、
引数等から再入経路を確認できない場合も `initializer_unresolved` として結合を拒否する。
JVM の default method に伴う初期化を見落とさないよう、実装インターフェースもこの対象とする。
実際にその初期化が発生するかどうかは判定しない。
トップレベル補助関数では JVM のファイルクラス初期化を考慮し、宣言ファイルの初期化式も
object ごとに各ファイル一度だけ探索する。そこから到達する関数にも同じ32宣言の上限を適用する。
宣言を初めて発見した時だけ探索待ちに加え、循環で再訪しても再展開しない。関数の既定引数式も
保守的に含めるが、宣言しただけの関数・lambda の本体は実行済みと扱わない。
同じ receiver の external `nativeCreate` / `nativeDestroy` は探索の終端で、JNI の照合は別に行う。
初期化から呼出元へ到達する候補は `initializer_reentry`、動的な呼出先・外部関数・別 object の初期化等を
区別できない場合は `initializer_unresolved`、上限到達は `initializer_search_limit` として
`kotlin_flow.by_kotlin_index` の `initializer_boundaries` に受信側の位置とともに残す。
引数経由などで object の直接取得がない場合も、解決済みの external `nativeCreate` / `nativeDestroy` の
所属 object から初期化経路を照合する。この場合の境界位置には JNI 呼出位置を用いる。
いずれも `incomplete_control` とし、個々の JNI 参照・転送を消さずにハンドル結合を拒否する。
内部に suspend 呼出のない suspend 関数も直接の局所変数受け渡しの根拠にはしない。
この判定には更新後のプラグインによる K2 観測の再生成が必要で、初期化の実行順や再帰の発生、解放の成功を証明しない。

観測した `throw` や `try` の catch / finally 辺は構造上の候補で、特定の例外がどの handler に届くか、
finally 内の JNI 呼出が実際に実行されるかまでは示さない。この経路のハンドル結合は
`kotlin_exception_flow_not_resolved` とする。明示的な `as` の型検査と IR の暗黙の null 検査
（`IMPLICIT_NOTNULL`）も、独立した呼出なしに失敗し得るため `incomplete_control` とする。
`as?` は型不一致だけではこの境界にしない。
位置のない `throw` や suspend 呼出は、実行関数が分かる場合に境界種別とアンカーを残す。
別の構文スコープの位置を借りた境界は実行関数の開始位置に付け、CFG 辺の根拠にはしない。
観測した suspend 呼出を含む結合は、継続状態・再開後の値・キャンセル経路をこの段階の IR から追っていないため
`kotlin_resume_flow_not_collected` とする。suspend を囲む finally など、両方の欠測があれば両理由を記録する。
これらの判定は該当する呼出元のハンドル結合に限る。独立した直接経路や個々の JNI 転送は残す。
結合できた場合も MIR の `unwind` は Rust wrapper 内の cleanup 候補であって、Kotlin 側の例外・キャンセルによる解放の証拠ではない。

### 欠測と構成差の読み方

全件の `semantic_scope` と各言語の `lsif_files` / `k2_files` で入力の有無と観測範囲を区別する。
`reference_unknown` は入力なし、ファイル・位置・参照・定義の欠測、競合等の理由。未観測は未使用を意味しない。
当該言語の意味解析入力がない場合は語彙候補を残す。入力があって対応しない場合は、名前だけの一致を
`syntax_only` に分離して探索辺にはしない。slice の `reference_gaps` は候補なしの呼出の理由別件数。
LSIF の既知の呼出位置に文書の欠落・不一致を含む参照があれば、正常な参照が併存しても
`lsif_reference_document_mismatch` とし、実装候補を確定しない。
`@owner` のない旧形式の K2 呼出も、空・逆転した範囲は `k2_invalid_call_span` として未解決にし、参照や結果型の根拠にしない。
K2 の呼出観測が同じ開始位置の構文呼出の末尾を越える場合は原則 `k2_call_span_mismatch` とし、
外側の演算子の宣言や結果型を内側の呼出に付与しない。外側の式と開始位置を共有しない直接の文・
初期化式で、一意な同名の `@JvmStatic external` 宣言に対応する場合だけは参照を残す。
この場合も IR の末尾を構文末尾に丸めず、呼出元の範囲を越える JNI 転送は棄却する。
明示引数の開始位置はセレクタより後で、IR と既知の構文呼出の両方の排他的終端より前に限る。
直接引数の局所変数読取を K2 の `local_argument` と `read` で照合できる場合は、JNI 転送でも読取範囲全体を検査する。空・逆転した読取や、IR または既知の構文呼出の終端を越える読取は転送・ハンドル結合に使わない。読取末尾と排他的終端の一致は許容する。
`local_argument` が欠測していても、同じファイル・呼出元で明示引数の開始位置が一つのスロットだけに対応する場合は、既知の `read` の範囲不整合を転送の棄却根拠にする。位置の一致だけで同一変数の受け渡しを認定せず、読取観測の欠測だけでも転送を棄却しない。
`k2_files` がある場合は、未観測ファイルの IR イベントを関数要約から除外し、除外数があれば
`ir_events_outside_k2_files` に記録する。未観測の external 宣言は `k2_file_missing` とし、
静的 JNI・動的登録・callback の探索辺に使わない。K2 入力がない場合の構文候補は従来どおり残す。

別の Rust target・features や Kotlin variant・source set・classpath は、別ディレクトリと別 profile で
それぞれ生成し、同じ SHA でも混ぜない。`evidence.profile`・`producer`、`cargo`、`evidence.classpath` と
各観測ファイルを照合する。classpath の未記録は `classpath_recorded: false`。プロファイル名の一致や
ファイルの欠測だけから構成の同一性・除外理由は確定しない。別構成の fixture は読込の分離を検査するもので、
製品の別 variant やコンパイラ間の同等性の実測ではない。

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
