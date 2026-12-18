# Rust / Kotlin Deep: 評価手順

初期の構文試作後、コンパイラの参照統合前に定める基準。測定は製品受入とは無関係。
対象は da3c9e8f の tracked blob。初期試作の測定を事前の合否判定に流用しない。

- 正例: Kotlin の同名 overload と Rust の同名メソッドを各2件。参照先の名前だけでなく宣言位置まで一致させる。精度・再現率ともこの小標本で 100% を要求する。欠測・曖昧は成功に数えない。
- 負例: 不一致の SHA、異なるビルド設定、重複する class、解決できない動的 dispatch を確定扱いしない。
- 実コード: TerminalImages.load → NativeBridge.nativePtyImage → bridge.rs と、RuntimeUiChanges.start → nativeWaitForUiChange の2経路を順逆に照合する。
- キャッシュなし、初回キャッシュあり、再利用時の出力バイト列を比較する。Ubuntu Desktop の同一環境で /usr/bin/time による壁時計、最大 RSS、JSON サイズを記録。構文全件は 30 秒・1 GiB 以下、温キャッシュは全件より高速、slice は指定バイト以下が目標。コンパイラの実行時間は別計測。
- 結果は言語別・プロファイル別に記録し、正解未整備の全件グラフで precision / recall を主張しない。

## 解析器更新候補の測定記録

`06e76369` ベースの未公開解析器候補について、解析器本体の変更後、この文書と追加回帰試験の反映前に採取した値。ツールと解析対象は別 checkout。以下は異なる対象・入力の測定であり、一つのビルドの結果として合算しない。[Native Deep ガイド](native-deep.md) の入力固定・隔離手順を使用する。

### 構文全件と増分の比較

対象は `06e76369e596b178e3d286826b2f42e4c7ef0921` の tracked blob。CPython 3.14、ガイド記載のパーサ版、コンパイラ入力なし。`repository-deep --native` の出力は次の3回でバイト列が一致した。

| 実行 | 壁時計（秒） | 最大 RSS（KiB） | JSON（bytes） |
| --- | ---: | ---: | ---: |
| 全件・キャッシュなし | 9.428 | 135,988 | 35,197,110 |
| 初回 `--incremental` | 10.581 | 136,112 | 35,197,110 |
| 再利用 `--incremental` | 1.245 | 123,972 | 35,197,110 |

各条件1回、並行負荷あり。今回は `time.monotonic` と `os.wait4` による計測で、事前手順の `/usr/bin/time` とは異なる。この観測では構文全件は30秒・1 GiB以内で、再利用時は全件より短かった。反復測定による性能改善の確認ではない。

再照合には既存キャッシュのない専用 checkout を `$src` とし、同じ SHA・解析器・文法で次を順に実行する。`$out` はリポジトリ外の非公開一時ディレクトリ、`$tools` はツール側の scripts ディレクトリ。

```sh
python "$tools/deep_structure.py" repository-deep --native --repo "$src" > "$out/full.json"
python "$tools/deep_structure.py" repository-deep --native --repo "$src" --incremental > "$out/cold.json"
python "$tools/deep_structure.py" repository-deep --native --repo "$src" --incremental > "$out/warm.json"
cmp "$out/full.json" "$out/cold.json" && cmp "$out/full.json" "$out/warm.json"
python "$tools/deep_structure.py" verify --native --repo "$src" --artifact "$out/warm.json"
```

キャッシュ対象は構文結果のみ。パスの移動や削除後も候補・JNI 辺を再構築する必要がある。バイト列の一致は同じ入力に対する再構築の検査であり、解析精度の証明ではない。

### 実コンパイラの正解小標本

更新後の K2 プラグインを使った `deep_compiler_check.py` は成功。rustc / rust-analyzer 1.95.0、K2 2.4.21。宣言行を照合した結果は次のとおり。

| 言語・対象 | 期待行 | 観測行 | 適合率 | 再現率 | 未解決率 |
| --- | --- | --- | ---: | ---: | ---: |
| Rust `which` 同名 trait メソッド | `[4, 5]` | `[4, 5]` | 2/2 | 2/2 | 0/2 |
| Kotlin `which` overload | `[2, 3]` | `[2, 3]` | 2/2 | 2/2 | 0/2 |

各言語2件の正例に限り事前の100%基準と一致した。動的 dispatch の実行先、Analysis API との同等性、他の構成や製品全体の精度には一般化しない。

### 保存済み製品入力による host-debug の再解析

対象は `da3c9e8f613fdd6e4b274cf391e6134ecb2a2ba9`。同一 SHA の保存済み host LSIF、model MIR、debug K2 IR、javap を再利用した。**K2 プラグイン更新前の資料**であり、更新後の Android 再ビルド結果ではない。全件生成は25.66秒、85,217,157 bytes、`verify` の再構築は一致した。コンパイラ実行時間を含む測定ではない。

| 言語 | 検出した構文呼出 | 意味参照 | `unresolved` / 構文呼出 |
| --- | ---: | ---: | ---: |
| Rust | 42,537 | `rust_analyzer_reference` 7,765 | 34,772 / 42,537 |
| Kotlin | 46,279 | `k2_ir_reference` 6,874 | 39,405 / 46,279 |

分母は検出した構文呼出であり、未検出の呼出を含まない。未解決率はこの入力での集計で、未使用率や誤答率ではない。LSIF は部分結果であり、製品全件の正解集合がないため適合率・再現率は算出しない。

ガイドの `targeted-deep --native` で、両端のシンボルから `--direction out` / `in`、`--hops 2 --max-bytes 32000` を指定した照合。順逆4件とも次の根拠行に一致し、指定バイト上限内だった。

| 順方向の根拠行 | 順引き（bytes） | 逆引き（bytes） | `slice_truncated` |
| --- | ---: | ---: | --- |
| `TerminalImages.kt:14` → `NativeBridge.kt:50` → `bridge.rs:788` | 3,813 | 3,808 | 順逆とも false |
| `RuntimeUiChanges.kt:20` → `NativeBridge.kt:40` → `bridge.rs:721` | 4,438 | 3,819 | 逆引きのみ true |

最後の逆引きは経路を確認できたが探索全体は打ち切られている。逆引きは callback の動作検証ではない。別の `nativeDestroy` は `NativeBridge.kt:62` → `bridge.rs:588` のマクロ由来の候補で、製品入力では `missing_wrapper_mir`。JNI の名称・形状の対応だけで正常時・失敗時の解放を確認したことにはならない。

### 回帰検査と未検証範囲

通常のホスト検査はリポジトリのルートから次を実行する。任意パーサを導入した環境で実行し、skip と成功を区別する。実コンパイラの小標本はガイドの隔離環境で別途実行する。

```sh
python -m unittest discover -s scripts/tests -p 'test_deep*.py'
python -m unittest discover -s scripts/tests -p 'test_python_deep*.py'
python -m unittest discover -s scripts -p 'test_deep*.py'
```

追加回帰試験の検査対象は、同一 blob の移動・削除をまたぐ全件と増分の一致、同じシンボル ID が残る旧成果物の拒否、パーサ欠落時の両言語の `unavailable` とキャッシュの分離、slice の実際のノード数・辺数・出力バイト数および root が収まらない場合の拒否。意味差分では `before`・`after` のシンボルを区別して表示ノード数を合算し、辺数は両側の全経路の `steps` の総数で検査する。`--max-edges 2` では、末尾のステップが共通でも直接経路（1辺）と間接経路（2辺）を同時には表示できない。打ち切りフラグだけでなく実際の表示量を検査する。これらの追加試験の実行結果は今回の測定記録に含めていない。

R5 の追加回帰だけを再現するには、両言語のパーサを導入した venv でリポジトリのルートから次を実行する。テストは一時リポジトリを使い、ビルドを起動しない。

```sh
python -m unittest discover -s scripts/tests -p 'test_deep_native.py' \
  -k test_one_missing_parser -k test_incremental_rebuilds_row \
  -k test_semantic_diff_tracks_overload_witnesses
```

Rust の文法だけを子プロセスで欠落させ、Kotlin の探索辺が残ること、同じ SHA でも両パーサで生成した成果物を拒否すること、末尾改行込みで上限ちょうどなら完全な出力、1 byte 小さければ欠落理由を残した打ち切りになることを検査する。`--hops 0` では、打ち切りの有無に応じた最終 JSON が上限ちょうどなら出力し、1 byte 小さければ拒否することを検査する。意味差分では Rust 文法欠落時も Kotlin の経路と両側の欠落理由が残り、キャッシュなしと増分で同一条件の出力が一致することを検査する。意味差分の JSON は指定した `max_bytes` 自体も含むため、その桁数と末尾改行を含めた出力長が上限ちょうどなら全経路を出し、1 byte 小さければ両側の欠落理由を保って経路を打ち切ることを検査する。バイト上限の対象は slice とコンパイラ入力付きの意味差分であり、全件グラフと構文のみの差分には適用しない。今回の fixture は、製品入力を使った全件・増分の再照合や、すべての解析器・構成の組合せでの等価性を確認するものではない。キャッシュ行のチェックサム不一致では、行の再生成と全件出力とのバイト一致を検査する。これらは fixture の検査であり、チェックサムはキャッシュの出所を認証しない。変更後の実行結果はこの記録に含めていない。既存 Python の非回帰は上記の通常検査で別途確認する。

意味差分のバイト境界だけを再確認する場合は、上のコマンドで `-k test_semantic_diff_tracks_overload_witnesses` だけを指定する。修正前のホスト検査では、テストが `semantic_impact` を二重に参照して `KeyError` となり、上限ちょうどと 1 byte 不足の照合に到達しなかった。修正後の単独検査と通常のホスト検査はいずれも成功した。件数と対象版は末尾の 2026-12-18 の記録を参照。

未解決の範囲には object 初期化経由の間接再入（#168）、JNI のマクロ・別名・動的登録の競合（#169）、K2 IR の空・逆転・構文範囲外の位置（#170）がある。更新後の製品 Android 再ビルド、別 variant の実測、大規模な正解集合による構成別評価、Quest 実機試験は未実施。静的候補やホストの解析成功を製品受入の根拠にしない。

## 2026-12-18 — 解析器 `0467a5a6` の再測定

解析ツールと解析対象は別 checkout。構文のみの比較は `06e76369` の tracked blob を対象に、上記と同じ CPython 3.14 環境で実施した。壁時計は `time.monotonic`、最大 RSS は `os.wait4` で測定。各条件1回、並行負荷あり。

| 実行 | 壁時計（秒） | 最大 RSS（KiB） | JSON（bytes） |
| --- | ---: | ---: | ---: |
| 全件・キャッシュなし | 8.19 | 135,996 | 35,197,110 |
| 初回増分 | 6.936 | 136,132 | 35,197,110 |
| 増分再利用 | 0.73 | 124,492 | 35,197,110 |

3出力の SHA-256 はすべて `09c362ed8c790e4a16ab366d5ff3798385a22c874a0d957559a4a11f9fd021b8`。この観測では全件が30秒・1 GiB以内で、再利用は全件より短かった。反復測定による性能改善の確認ではない。再照合には上記の構文比較手順を使い、ツール版と対象 SHA を固定する。

実コンパイラの同じ正解小標本（Rust 1.95.0 / K2 2.4.21）は、宣言行が Rust `[4, 5]`、Kotlin `[2, 3]` で期待値と一致した。各言語の適合率・再現率は2/2、未解決は0/2で、この小標本に限り事前基準と一致した。通常のホスト検査は164＋44＋9件すべて成功し、`test_semantic_diff_tracks_overload_witnesses` の単独実行も1件成功した。変更前のテストを別途戻した回帰確認は87＋44＋8件成功で、現行の件数には合算しない。

製品対象 `da3c9e8f` は、保存済みの host-debug 入力（旧 K2 IR、部分 LSIF、model MIR、javap）で再解析した。生成は23.90秒、88,002,472 bytes、`verify` の再生成は一致した。Rust は意味参照7,765 / 構文呼出42,537、未解決34,772。Kotlin は意味参照6,874 / 構文呼出46,279、未解決39,405。保存 LSIF の `textDocument/typeDefinition` は0件。JNI 候補は43件、未解決は24件で、`missing_wrapper_mir` は残る。

`--hops 2 --max-bytes 32000` で、前節と同じ2経路の順逆が根拠行と一致した。

| 順方向の根拠行 | 順引き（bytes） | 逆引き（bytes） | `slice_truncated` |
| --- | ---: | ---: | --- |
| `TerminalImages.kt:14` → `NativeBridge.kt:50` → `bridge.rs:788`（`nativePtyImage`） | 3,865 | 3,860 | 順逆とも false |
| `RuntimeUiChanges.kt:20` → `NativeBridge.kt:40` → `bridge.rs:721`（`nativeWaitForUiChange`） | 4,490 | 3,871 | 逆引きのみ true |

確認したのは実装済みの解析機能のうち、上記の入力・小標本・ホスト回帰試験の範囲。逆引きは callback の動作検証ではない。#168〜#170 に関連する回帰試験は含むが、全体の受入は未確定。Rust パーサ欠測時の構文のみの `--diff` では JNI の削除を見逃し、その欠測も診断されない。欠損した `try` の位置と `suspend` が併存すると未解決の理由が欠落する。LSIF ID の競合・座標欠落、JVM 名の特殊なケースも未解決。更新後の Android 再ビルド、別 variant の実測、製品全体の精度評価、Quest 実機試験は未実施。

## 2026-12-19 — 本体の位置が欠けた try と suspend（#176）

`2c654038` の再現例では、中断の理由だけが残った。修正後は実行元に例外境界も記録し、始点を特定できない制御フローの辺は作らない。中断のない本体位置欠測では従来の `incomplete_control` を維持し、別の位置を借りた try の診断とも区別した。

ホストで Deep の単体試験 166 + 44 + 9 件が成功。別途、本体位置欠測単独、無関係な分岐、中断との重複とその逆順、catch、借用位置単独の6例を確認した。正常な呼び出し元と個別の JNI 転送を維持した。製品入力の再収集や Quest 実機受入はこの検査の対象外。
