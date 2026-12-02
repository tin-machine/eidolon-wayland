# Issue #97 P0: ツールチェーンの予備調査

対象: Eidolon Wayland `07dd0de5`。製品側は Rust `1.95.0`、workspace edition `2024`。下記は upstream ファイルで照合した**試験候補**であり、ビルド済み・互換性確認済みの組み合わせではない。

| 対象 | 候補 pin と根拠 |
|---|---|
| Aeneas | [`b434e6e83413c88a359dd15a2068885ccc4744c2`](https://github.com/AeneasVerif/aeneas/commit/b434e6e83413c88a359dd15a2068885ccc4744c2) |
| Charon | Aeneas の `charon-pin` が指定する [`d8d7ce8db0d39b017f79d139ecf838134e22c14e`](https://github.com/AeneasVerif/charon/commit/d8d7ce8db0d39b017f79d139ecf838134e22c14e) |
| Charon 用 Rust | 同コミットの `rust-toolchain` は `nightly-2026-11-25`、`rustc-dev`・`llvm-tools`・`rust-src`・`miri` を指定 |
| Lean | Aeneas の `backends/lean/lean-toolchain` は `leanprover/lean4:v4.36.0` |

GitHub のライセンス情報は両 upstream とも Apache-2.0。依存全体のライセンス、OCaml/opam・Lake の解決結果、配布物の由来や digest は未監査。製品の stable と抽出器の nightly は異なるため、製品 workspace の直接抽出可否は未確認。現在のシェルの PATH には Charon、Aeneas、Lean、Lake、elan、opam、OCaml がなく、Docker 29.4.2 は応答した。手元の Docker イメージ一覧には名前に Lean/Aeneas/Charon を含むものはなかった。

## 次の実行と合否

1. Host 用の隔離コンテナに上記の組を配置する。ベースイメージ digest、依存の解決結果、上流コミットと実行バイナリの版を記録する。製品側の Rust pin は変更しない。
2. 依存なしの edition 2024 の Rust ライブラリで、`i64::checked_add` を含む境界サンプルを抽出する。固定版の CLI を確認して Charon → LLBC → Aeneas → Lean の順に実行し、生成関数を参照する命題を `lake build` で検査する。サンプル合格は製品コードの証明ではない。
3. 各段のコマンド・終了コード・経過時間・先頭の有用な診断・成果物 digest を保存する。非対応構文、外部モデル不足、Rust 版差、環境エラー、証明失敗を区別する。サンプルが通ったら、製品 `checked_next` の直接抽出を別に試す。

現時点の判定は **未実行**。セットアップ、抽出、変換、Lean 検査の時間はいずれも未計測。修正ループの扱いは [小型 LLM 向け手順](small-model-proof-loop.md) を参照。
