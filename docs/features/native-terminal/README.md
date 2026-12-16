# Eidolon 専用ターミナル — 内側輪郭 PoC と本格実装計画

- 作成日: 2026-12-13 JST
- 専用端末は Termux と登録済み Linux の SSH シェル、Sixel 画像の表示に対応する。日本語変換は foot と同じ Termux の Fcitx5＋Mozc を使う。[設定と操作](termux-shell.md)
- 調査基準: [main `1f2782f4581a596a25e42d5866512ce26c430482`](https://github.com/tin-machine/eidolon-wayland/commit/1f2782f4581a596a25e42d5866512ce26c430482)
- この計画は既存の Phase 0–6 / Linux Desktop v3 の task ID、契約、受入結果を変更しない。以下の二つのフェーズは本機能内の作業区分である。

## 目的

Quest 3 のパススルー上で、現実の背景と文字の色が似た瞬間にも読み取りやすいターミナルを作る。
文字を太らせず、元の字形の内側だけを別の色にする。`Ready` の `y` の合流部、細い記号、日本語の画に本来の文字色を残す。
最終的には、Termux または別の Linux ホストのシェルを、Sixel と日本語入力に対応する Eidolon 専用ターミナルで使う。

この計画の第一の成果は、**どのアルゴリズムなら、実際の Quest 3 で読みやすく、縮小時にも安定し、継続使用できる負荷に収まるかという測定に基づく結論**である。
SDF / MTSDF の採用を先に確定しない。まず小さな描画 PoC で比較し、その結果を本格実装の描画方式へ反映する。

## 今回確定した条件

| 項目 | 条件 |
| --- | --- |
| PoC の本文背景 | **透過率 100% / alpha = 0**。黒い下敷き、背景 blur、テーマの本文 backdrop を重ねない |
| 文字の材質としての不透明度 | **透過率 0% / opacity = 1**。ウィンドウ全体の opacity を下げない |
| 文字の境界画素 | アンチエイリアスの coverage を維持する。境界の中間 alpha を強制的に 0 / 1 へ丸めない |
| 輪郭 | 完成字形の境界近傍の内側だけを着色。字間、advance、bearing、元の coverage を保つ |
| 細部 | 合流部への miter の食い込み、部品の内部の継ぎ目、細線の前景色消失を区別して対処する |
| 距離適応 | **今回の PoC と本格実装の範囲に含めない**。距離を入力に輪郭幅・色・強さ・文字サイズ・atlas 解像度を自動変更しない |
| 縮小の検証 | 実施する。距離・角度・パネルサイズを手動で変える試験と、通常の画像フィルタリングは距離適応機能と区別する |
| 採用方式 | 画質、時間方向の安定性、cold / warm 負荷、メモリ、実装の複雑さから判断。実測前に最速方式を断定しない |
| 開発の区分 | **フェーズ1: PoC と方式選定 / フェーズ2: 本格的な専用ターミナル実装** |

文字の「不透明」は、面を完全に覆う部分の opacity が 1 という意味である。斜め線の境界や最終表示のサブピクセル形状では coverage が 1 未満になる。
この coverage を残すことは、文字全体を半透明にする設定とは異なる。

## 最終形態

専用ターミナルは Quest 側で VT 状態と文字描画を所有し、Termux / remote Linux のシェルとは SSH の PTY channel で接続する。
既存の foot / Waypipe による Wayland アプリ表示は引き続き利用できる。専用ターミナルは新しいウィンドウ内容の種類として加え、既存 Linux GUI の描画経路へグリフ推定処理を追加しない。

```mermaid
flowchart TD
    T["Termux の PTY"] --> S["SSH PTY transport"]
    L["Linux ホストの PTY"] --> S
    S <--> C["Terminal session / wezterm-term adapter"]
    I["物理入力・Termux の Mozc"] --> C
    C --> G["セル・scrollback・画像・dirty ranges"]
    G --> H["文字 shaping / font fallback"]
    H --> A["PoC で選定した glyph atlas"]
    A --> R["文字・Sixel・選択表示の renderer"]
    G --> R
    R --> P["透明な Spatial SDK panel"]
    W["既存 window 管理・配置・host 識別"] <--> P
```

図中の名称は責務の候補であり、新しい crate / SDK API の存在を表すものではない。
新しい OpenXR session は作らず、現在の Eidolon の Spatial SDK scene、window identity、focus、Surface 世代、描画資源の回収を利用する。

| 利用体験 | 最終実装に含める内容 |
| --- | --- |
| 文字 | 日本語、全角、結合文字、絵文字、font fallback、必要な合字、Nerd Font glyph |
| 読みやすさ | 通常表示 / 内側輪郭、固定色 / 文字色からの輪郭色決定、細線・合流部の保護 |
| 入力 | 日本語 IME の preedit・候補・確定、物理キーボード、修飾キー、マウス reporting |
| 日常操作 | 選択、コピー、貼り付け、検索、scrollback、リサイズと折り返し、tmux / Neovim |
| 画像 | Sixel。画像とカラー絵文字を文字輪郭の加工から分離 |
| 空間 UI | ウィンドウ配置・呼び寄せ・グループ・host / session 識別。選択や検索を背景色以外でも示す |
| 接続 | 同じ Quest の Termux と remote Linux。既存の認証・host-key 方針を再利用 |
| 動作の安定性 | idle 時の不要な再描画抑制、上限付きキューとキャッシュ、Surface 再作成、切断・終了の明示 |

本文の既定背景は透明を基準にする。ANSI 明示背景、reverse video、選択などが持つ意味をどう保持するかは、[詳細設計](native-terminal-detailed-design-20261213.md)で区別する。
PoC の文字比較では、これらの背景を同じ文字の下へ混ぜず、本文背景 alpha = 0 の条件を固定する。

## 二つのフェーズ

| フェーズ | 作るもの | 終了時に残す結論 |
| --- | --- | --- |
| **1. PoC と方式選定** | 同じ位置で比較できる透明な文字パネル、実際の候補 renderer、固定入力 replay、計測と評価記録 | 推奨方式、使用できるサイズ・縮小条件、必要な芯保護、CPU / GPU / メモリの費用、残る制限。専用 terminal core の Android 組込み可否も限定した build probe で確認 |
| **2. 本格実装** | 専用 terminal session、SSH PTY、入力 / IME、文字・画像 renderer、検索・選択、既存 workspace 統合 | 実用的な terminal としての機能確認、Quest 装着での読みやすさ、tmux / Neovim / Sixel / 日本語入力、複数窓と lifecycle の検証 |

フェーズ1の結果によって、フェーズ2の atlas 形式・ライブラリの組合せ・更新戦略を更新する。
本文の暫定推奨方式やモジュール名は、実測より優先する固定条件ではない。実装者は改善案を選べるが、確定した透過条件と距離適応の見送り、証拠の区別は維持する。

## 読む順序

1. このページ: 目的、確定事項、最終形とフェーズ。
2. [PoC の詳細・アルゴリズム比較](inner-outline-poc-plan-20261213.md): 描画契約、縮小・性能の試験、採用判断。
3. [専用ターミナルの詳細設計](native-terminal-detailed-design-20261213.md): コア、PTY、入力、IME、画像、window 統合、実装順。
4. [PoC 評価記録テンプレート](poc-evaluation-template.md): 未測定値を埋め、結論を残す。

## 現行実装との接続点

調査基準の main には [PR #149](https://github.com/tin-machine/eidolon-wayland/pull/149) がマージ済みである。
以前の「常に黒い下敷きがある」という調査結果は、現在の透明 preset にそのまま適用しない。

| 対象 | 確認できたこと / 利用方針 |
| --- | --- |
| [foot 背景透過の記録](../../evidence/experiments/foot-transparency-quest-20261213.md) | Build 265 のキャプチャで通常窓・透過窓と切替を確認済み。装着可読性、配色、IME 候補操作の受入とは別 |
| [renderer](../../../native/render/src/compositor.rs) | `preserve_client_alpha` に応じて黒い下敷きと本文 backdrop を省略できる。glyph / 文字属性は持たず、Wayland の完成画像を合成する層 |
| [SpatialPanelAdapter](../../../android/app/src/main/java/io/github/tinmachine/eidolon/SpatialPanelAdapter.kt) | `enableClientAlpha` が premultiplied alpha と `ALPHA_BLEND` を設定し、foot の通常 panel と装飾 panel から利用される |
| [Android IME](../android-ime/README.md) | 既存の composition・候補・focus の責務を確認し、native terminal への確定先を追加する。Wayland IME 経路へ偽の surface を作らない |
| [性能計画](../../development/performance/performance-observability-plan-20261120.md) / [実機収集](../../development/performance/performance-observability-quest-runbook-20261120.md) | 既存の観測方法を使い、PoC の measured / unknown を区別する |

現行の terminal は foot がすでに描画した画像を受け取る。新しい PoC は既知の文字マスクから描き、後段の透明 panel・配置・縮小の条件を現行経路とそろえる。
foot との同時比較は製品体験の参考とし、フォント rasterizer や rendering path の差を輪郭処理だけの効果と解釈しない。

## 最初に着手すること

最新 main と上記 baseline の差を読み、PoC パネルの本文に背景画素が残らないことを確認する。
続いて同一マスクによる通常 / 内側輪郭 / 芯保護の比較を作り、実際の候補アルゴリズムを動かして負荷を測る。
画像の見本だけで性能の結論を出さず、[評価テンプレート](poc-evaluation-template.md)に方式選定の理由を残してから本格実装へ進む。

固定文字を使う描画 PoC と固定入力の core probe を実装した。製品 renderer の採用方式は、装着での読み取り結果を含めて判断する。

開発版での起動方法と比較条件は[Quest 3 で内側輪郭を比較する](quest-outline-poc.md)を参照。
