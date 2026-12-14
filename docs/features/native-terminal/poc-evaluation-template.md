# 内側輪郭 PoC — 評価記録テンプレート

[計画入口](README.md) / [PoC 詳細](inner-outline-poc-plan-20261213.md) / [最終設計](native-terminal-detailed-design-20261213.md)

状態: **テンプレート。結果はすべて未測定。** コピーして日付付き記録を作る。数値や判定を実測前に埋めない。
収集した生データ・画面・端末識別子は既存 runbook の扱いに従い、このテンプレートには私的な端末情報や実セッション内容を含めない。

## 1. 実行条件

| 項目 | 記録 |
| --- | --- |
| 日時 / 実装 commit / APK build | 未記入 |
| Quest 型 / Horizon OS / SDK / GPU driver | 未記入 |
| 対象 refresh rate / 実際の FPS / eye buffer | 未記入 |
| panel mode / blend / premultiplication / color space | 未記入 |
| panel pixel size / 物理サイズ / 距離 / 傾き | 未記入 |
| 字体名・版・hash / fallback / ppem / hinting / AA | 未記入 |
| glyph atlas 形式・サイズ・padding / mip | 未記入 |
| 元画像縮小・panel filter / SDK filtering / feathering | 未記入 |
| 本文背景 alpha | **0 を確認した証拠: 未記入** |
| text / outline material opacity、AA coverage | **1 / coverage 保持を確認した証拠: 未記入** |
| 距離適応 | **無効・未実装を確認: 未記入** |
| sample / replay ID / seed / glyph 集合 | 未記入 |
| 入力経路 / VT parser の有無 / 実 Sixel decode の有無 | 未記入 |
| 電源・計測開始時の温度傾向・CPU/GPU level / 観測負荷 | 未記入 |

輪郭幅の値には単位を付ける。font em / atlas texel / panel pixel / 推定投影 pixel を混同しない。
通常の minification filtering と、距離による style 自動変更を区別する。

## 2. 比較条件とデータの出所

| run ID | 表示 A/B/C | backend | 同一 coverage / native coverage | 幅・保護設定 | warm / cold | 実 shader / 事前画像 |
| --- | --- | --- | --- | --- | --- | --- |
| 未記入 | 未記入 | 未記入 | 未記入 | 未記入 | 未記入 | 未記入 |

実 shader の負荷測定と、事前生成画像による見え方の確認を別の run にする。
実際に実行していない backend は「未実装」、計測できなかった指標は「取得不可」と理由を書く。0 として扱わない。

## 3. 画素の不変条件

| 確認 | 結果 / 証拠 |
| --- | --- |
| 同一 coverage 比較で、幅変更前後の alpha が同じ | 未測定 |
| 描画領域、advance、bearing、セル位置が不変 | 未測定 |
| `y` の内部への尖った食い込みを抑えている | 未測定 |
| 重複 contour の継ぎ目を描いていない | 未測定 |
| `o` などの穴が元の形を維持している | 未測定 |
| 点・細線・漢字・結合文字の前景色が残る | 未測定 |
| alpha=0 の画素の premultiplied RGB=0 | 未測定 |
| color emoji / 画像へ文字用の輪郭を適用しない | 未測定 |
| 装飾あり / なし、前フレームの残像、Surface 再作成 | 未測定 |

native coverage 比較で別方式の alpha が完全一致しない場合、差を方式固有の字形品質として別に記録する。
画素検証の成功を HMD の読みやすさと同一視しない。

## 4. Quest 装着での読みやすさ

| 条件 | 通常 | 内側輪郭 | 芯保護あり | 誤読 / ちらつき / 所見 |
| --- | --- | --- | --- | --- |
| 明るい単調な背景 | 未測定 | 未測定 | 未測定 | 未記入 |
| 暗い単調な背景 | 未測定 | 未測定 | 未測定 | 未記入 |
| 本棚・ケーブルなど細かい背景 | 未測定 | 未測定 | 未測定 | 未記入 |
| 正面 / 斜め | 未測定 | 未測定 | 未測定 | 未記入 |
| 静止 / 頭の左右移動 / 前後移動 | 未測定 | 未測定 | 未測定 | 未記入 |
| 静止文字 / ゆっくりした scroll | 未測定 | 未測定 | 未測定 | 未記入 |
| 通常サイズ / 小 / 大 | 未測定 | 未測定 | 未測定 | 未記入 |
| `Ready y` / 漢字 / 細い記号 | 未測定 | 未測定 | 未測定 | 未記入 |
| ANSI foreground / Bold / faint | 未測定 | 未測定 | 未測定 | 未記入 |
| 背景色を使わない選択 / 検索 / preedit 表示 | 未測定 | 未測定 | 未測定 | 未記入 |

背景透過率はすべて 100% 固定。背景 opacity を変えて結果を改善しない。
同じ位置で切り替え、読み取り課題は同等の難易度で文字列と順序を変える。
誤読数・対象発見時間・ちらつき・読む負担を記録する。少人数の個人用評価を一般集団での有意差とは表現しない。

## 5. 実アルゴリズムの性能

| backend / run | workload / 窓数 | App GPU / 計測した pass GPU | CPU p50/p95/p99 | stale / dropped | cache / RAM / GPU bytes | cold glyph p95/p99 |
| --- | --- | --- | --- | --- | --- | --- |
| 未記入 | 未記入 | 未測定 | 未測定 | 未測定 | 未測定 | 未測定 |

GPU timer が非対応・disjoint のときは取得不可とする。CPU の submit 時間を GPU 実行時間と呼ばない。
GPU timer を同期 readback して通常描画を止めない。profiler / キャプチャありと、通常実行の結果を区別する。
refresh rate と frame budget は実測環境に対応させる。閾値を結果に合わせて事後変更しない。

| workload | 調べること | 結果 |
| --- | --- | --- |
| idle | glyph生成・upload・panel再描画の不要な増加がないか | 未測定 |
| warm ASCII / CJK scroll | 同一入力量に対する定常負荷 | 未測定 |
| cold CJK・絵文字の追加 | 初回生成、fallback、queue待ち、最大停止 | 未測定 |
| 過大 replay 入力 / RGBA 画像負荷 | キュー・cache 上限、操作応答。実 VT / Sixel を接続した場合は別に記録 | 未測定 |
| 単窓 / 代表的な複数窓 | GPU / memory / composition負荷の増え方 | 未測定 |
| 手動resize / 強い縮小 / 斜め表示 | filter別の画質・負荷、再生成費用 | 未測定 |
| Surface再作成 / 再表示 | cache再利用・GPU再upload・残存資源 | 未測定 |

## 6. 方式選定の結論

- **推奨 backend:** 未決定。
- **推奨する理由:** 未記入。画質が合格した方式の間で比較する。
- **輪郭幅・芯保護の設定と単位:** 未決定。
- **性能差の幅 / 再現性:** 未測定。
- **メモリ予算 / eviction / cold生成の対策:** 未決定。
- **使用できる縮小率・文字サイズ・傾きの範囲:** 未測定。
- **不採用候補と理由:** 未記入。未実装と不合格を区別する。
- **必要なら hybrid にする条件:** 未決定。
- **Android組込み / terminal core build probe:** 未実施。
- **既知の限界 / 取得できなかった指標:** 未記入。
- **本格実装へ進むための変更:** 未記入。

実用的な方式が得られなかった場合も、その条件と改善余地を結論にする。
距離適応や背景の半透明化を追加して今回の条件を満たしたことにしない。
