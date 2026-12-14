# フェーズ1 — 内側輪郭の Quest 3 PoC と方式選定

[計画入口と最終形](README.md) / [フェーズ2の詳細設計](native-terminal-detailed-design-20261213.md) / [評価記録テンプレート](poc-evaluation-template.md)

- 作成日: 2026-12-13 JST
- 状態: **固定 fixture の描画 PoC を実装**。[実機での操作と計測方法](quest-outline-poc.md)。以下の候補順位は試験前の仮説。
- 調査基準: [main `1f2782f4581a596a25e42d5866512ce26c430482`](https://github.com/tin-machine/eidolon-wayland/commit/1f2782f4581a596a25e42d5866512ce26c430482)。最新 main との差分を実装開始時に確認する。

## この PoC で決めること

背景透過率 100%、文字の材質 opacity = 1 の条件で、字形を太らせない内側輪郭が読みやすさを改善するかを確かめる。
合わせて、どのアルゴリズムが小さい日本語・記号・縮小・頭の移動に耐え、生成費用と定常描画費用を現実的に抑えられるかを決める。

成果は見本の画像だけではなく、**実際に動く候補 renderer と測定表、推奨する方式・設定・適用範囲・不採用理由**とする。
初回の見え方確認に事前生成画像を使うことはできるが、その状態の性能から実アルゴリズムの性能を結論づけない。

## 試験パネルと操作

同一のパネル位置で次の表示を切り替える。表示方式と生成 backend は別の設定にする。

| 表示 | 内容 | 比較の意図 |
| --- | --- | --- |
| A | 通常描画 | 各 backend の基準 |
| B | 境界までの真の距離に対応する一定幅の内側輪郭 | 輪郭そのものの価値 |
| C | 細い画・合流部の前景色を保護した内側輪郭 | `y`・記号・日本語での追加効果 |

設定は、A/B/C、backend、輪郭幅、固定/自動輪郭色、保護の強さ、手動の文字サイズ、sample/replay、scroll の開始・停止を中心にする。
自動輪郭色は**最終的な文字色**の明るさを使う黒/白候補から始める。背景カメラ画像を解析して色を変更する機能は不要。
選択・reverse・faint で表示色を解決してから輪郭色を選び、フレームごとの色判定による揺れを増やさない。

起動オプションで文字サイズ（panel px/em）、文字色、内側輪郭色を個別に指定する。同じ窓で指定項目だけを更新し、サイズ固定での配色比較と、配色固定でのサイズ比較を記録する。

背景 opacity のスライダーは PoC に設けない。通常比較・装着評価・性能評価とも本文背景 alpha=0 を固定する。
輪郭を弱める操作は色分割または輪郭色の混合で行い、文字/パネルの全体 opacity を変更しない。
試験操作用の説明と controls は本文の背後へ置かず、計測中は非表示にできるようにする。

同じ場所でのワンボタン切替を主比較にする。左右に置く場合は、レンズ内位置と背景が変わるため、字形の概要確認の補助とする。
レイアウト・正規化した入力座標・window identity は切替で変えず、同じ Surface 内で再描画する。

## 現行 Eidolon への載せ方

main の [透過対応](../../evidence/experiments/foot-transparency-quest-20261213.md)を基準に、既知のグリフマスクを描く専用 source を追加する。
[SpatialPanelAdapter](../../../android/app/src/main/java/io/github/tinmachine/eidolon/SpatialPanelAdapter.kt) の `enableClientAlpha` と、[renderer](../../../native/render/src/compositor.rs) の `preserve_client_alpha` に対応する透明合成条件を利用する。
現行の `preserve_client_alpha` と通常 SDK panel の透過判定は foot の起動所有に結びついている。PoC には固有の panel 登録を与え、透明な描画先と premultiplied alpha の SDK style をその登録だけに割り当てる。既存 foot の起動判定を流用しない。初回試験では空白部の alpha と Quest 上の背景、隣接する通常窓の描画、および閉じて開き直したときの描画先を確認する。
本格実装と共有できる小さな glyph renderer 境界を作り、既存の window 配置・Surface 世代・render owner・回収経路へ接続する。

Wayland が受信した foot の完成 RGBA 画像から文字を推定して輪郭を付ける方式は、この PoC の方式比較に混ぜない。
既存 foot は現行の使い心地との参考比較に利用できるが、font rasterizer・hinting・文字サイズ・中間 texture の違いを分けて記録する。
本文領域へのテーマ backdrop と黒い下敷きが無いことを alpha readback で先に確かめる。装飾自体は本文外へ残せる。

PoC の初回に必要なのは文字 source、glyph renderer、透明 panel、replay、計測である。実用的な SSH/PTY/IME 一式はフェーズ2に置く。
同時に `wezterm-term` の固定 revision を Android arm64 へ組み込めるか、少量の VT/Sixel 入力を与えられるかの限定した build probe を行う。
この probe の成功を通常ターミナル機能や Quest 可読性の成功とは扱わない。

## 試験データと観察

最初のフォントは現行実機記録の Utatane Regular / Bold と Symbols Nerd Font Mono を候補にし、実際に使った版・hash・fallback を記録する。
個人の font/config ファイルを無断でリポジトリへ入れず、再配布する font はライセンスと同梱条件を確認する。
単色 glyph の初期 AA は grayscale coverage を使う。任意背景や回転・縮小のあるパネルに、固定 LCD subpixel 配列を前提とする色付き AA を持ち込まない。

```text
Ready  y v w x k K M N A R
0O  1lI  8B  rn m  cl d
. , : ; ! | / \ _ - = < >
日本語入力・構築・監視・障害・機器・識別
INFO  prod-01  latency=18ms
ERROR prod-O1  errno=13
```

固定した字形 sample と、同じ難易度で内容を変える読取り課題を分ける。合流部を拡大した確認も用意するが、合否は普段の文字サイズでも判断する。
結合濁点、幅2の文字、emoji/ZWJ、Nerd Font、罫線、Powerline、反転/太字/faint も対象を増やすときの候補とする。
最初の全方式比較は主な単色 glyph に絞り、カラー画像・特殊 glyph の経路は必要に応じて個別確認する。

| 条件 | 評価 |
| --- | --- |
| 明るい単調な背景 / 暗い単調な背景 / 本棚・机の細かな模様 | 文字が似た色に重なった瞬間の誤読・対象発見時間 |
| 同じパネルで静止 / 頭をゆっくり左右・前後へ動かす | 輪郭の点滅、色の揺れ、細い芯の消失 |
| 静止文字 / scroll | 動作中の追いやすさ、ちらつき |
| 通常の文字サイズ / 小 / 大 | 使用できるサイズと調整の余裕 |
| 正面 / 斜め、手動の距離・表示倍率変更 | 縮小と斜め方向の sampling の限界 |
| ANSI foreground・太字・暗い色 | 色の区別、本来の文字色が輪郭に覆われないか |
| 選択・検索・preedit を模した下線/括弧/端の印 | 本文の背景を透明に保った状態で状態を識別できるか |

ANSI 明示背景や block cursor の互換性はフェーズ2の独立した画面で検証する。PoC の同一字形比較で opaque なセル背景を重ねて読みやすさを補わない。
背景は再現可能な人工パターンでも確認し、最終判断には実パススルーを使う。背景取得の Camera2 等を PoC の前提にしない。
スクリーンショット/録画は設定と問題箇所を残す証拠とし、レンズを通した装着評価を置き換えない。

## 実施順と終了条件

フェーズ1内では次の順に作業する。これは追加の製品フェーズではない。

1. 同一マスク、背景 alpha=0、文字 material opacity=1、alpha を保持する合成式を host と Quest の対象 panel で確認する。
2. A/B/C を同じ位置で切替可能にし、`y`、細い記号、漢字、文字色を少数条件で装着評価する。
3. 下記の実 backend を動かす。まず二 coverage bitmap と true SDF / MTSDF を比較し、Stroker と runtime morphology は生成費用/参照用として必要な差を確かめる。
4. 同じ replay と解像度で cold/warm・縮小・複数窓を自動計測する。PoC の入力イベント→shaping→draw の計時と、将来の SSH/VT を含む全経路の計時を区別する。
5. 有望な候補に絞って再度装着評価し、[評価記録](poc-evaluation-template.md)の方式選定を埋める。

測定前に refresh rate・既存の余裕・代表的な文字量から予算を置く。品質を満たし、継続的な stale 増加や frame budget 超過を起こさず、cold 生成や cache 回収でも操作を妨げない候補を残す。
差が測定のばらつき以内なら、生成/実行経路が単純で保守しやすい方式を優先する。絶対に最速であるという一般論へ拡張しない。
採否を決めるに足りる結果が得られたら、追加の全組合せ試験を必須にしない。
実機が使えない場合は build/host 検証と文書を進め、HMD 欄を未検証のまま残す。

以下はアルゴリズムと測定の詳細である。

## 固定する表示契約

- 試験パネルの本文背景は透過率 100%（背景 alpha=0）。パネル全体の opacity は 1 とする。
- 文字の材質としての透過率は 0%（opacity=1）。グリフの coverage によるアンチエイリアスは維持し、輪郭画素を二値化しない。「文字が不透明」と「全境界画素の alpha=1」を同一視しない。
- 距離に応じた輪郭幅・色・強度・フォントサイズの自動変更は PoC、本実装の今回範囲とも導入しない。縮小の試験ではパネル距離・姿勢・表示倍率を手動で固定する。通常のテクスチャフィルタとアンチエイリアスは利用できるが、視点距離による見た目の制御とは区別する。
- 文字の advance、bearing、cell occupancy、折返し位置は輪郭の有無で変えない。穴の周囲を含む完成字形の実境界を対象とし、重複 contour の内部継ぎ目は縁取らない。
- 色付き絵文字、Sixel 等の画像、背景、装飾、罫線は別の描画分類を持つ。最初の内側輪郭は通常の単色グリフだけに適用する。罫線の調整が必要なら文字への効果と別に評価する。

## 比較を二つに分ける

**色分割の比較:** 同一のシェーピング結果と元 coverage `A` を用い、通常表示、一定幅の内側輪郭、細部を保護する内側輪郭を比較する。全文字の alpha とレイアウトを一致させ、交点・細線の着色方法だけの効果を見る。

**実装方式全体の比較:** bitmap、vector stroker、SDF、MTSDF それぞれの通常描画を基準に、輪郭 ON/OFF の双方を測る。SDF/MSDF の外形再構成はヒンティング済み bitmap と画素単位では一致しないため、方式間で alpha 一致を偽の必須条件にしない。各方式内では輪郭 ON/OFF で出力 alpha を同一にし、方式間では外形・細部・読みやすさと性能を比較する。

同一の `A` を併用するハイブリッド SDF も可能だが、その追加テクスチャ・sample・帯域を測定に含める。通常の MTSDF 一枚と同じコストとは扱わない。

## 共通の合成式

`A` を元のグリフ coverage、`F` を本来の文字色を保つ内部領域の coverage とする。`0 <= F <= A <= 1` を保証し、輪郭部分は `E=A-F` として定義する。色は計算する空間へ正しく変換する。

```glsl
// 概念式。実際の入力・出力色空間は EGL / SDK の経路に合わせて検証する。
float a = originalCoverage;
float f = clamp(coreCoverage, 0.0, a);
float e = a - f;
vec3 premulRgb = fgLinear * f + edgeLinear * e;
vec4 outputColor = vec4(premulRgb, a);
```

この分割なら、輪郭色・輪郭幅を変更しても alpha は `A` のままである。色の強さを弱めるときは `edgeLinear` を文字色へ近づける。グリフ全体の alpha を下げる方法を代用しない。
輪郭幅が 0 または輪郭が無効なら明示的に `F=A` とし、通常描画と同じ RGB/alpha になるようにする。MTSDF の外形用 coverage と true SDF の coverage の差を、幅 0 の残った縁として表示しない。

FreeType の grayscale bitmap は coverage map であり、色を正しい空間で合成する必要がある。mask と距離データ自体には sRGB decode を適用しない。MTSDF の alpha チャンネルは距離データであって、最終出力の不透明度ではない。[A1][A3]

## アルゴリズム候補と測るべき費用

| 候補 | キャッシュ生成 | 通常描画時の処理 | 強みとして検証する仮説 | 主な確認点 |
| --- | --- | --- | --- | --- |
| **Bitmap の二つの coverage（初期の第一候補）** | 元 mask `A` と収縮/保護後の `F` を同じグリッドへ生成し RG8 等へ格納 | 同じ座標から一回 sample して色を分割 | 一定のフォントサイズで小さく表示するターミナルには、ヒンティングを維持しつつ追加の shader 計算を抑えやすい | RG8 実対応、量子化、幅変更時の再生成、CJK のキャッシュ容量、縮小品質 |
| **FreeType Stroker の内側 border** | 元 outline から内側 border を生成し `F` をラスタライズしてキャッシュ | Bitmap 二 coverage と同じ描画へ合流可能 | ベクトルで内側領域を作る既存 API を使える | round join、重複 contour、極小穴、自己交差、元 `A` との位置合わせ、cold 費用 |
| **True SDF** | 完成字形から真の符号付き距離を生成。必要なら元 `A` を別保持 | 距離から帯と coverage を求める | 幅変更に再生成を要しにくく、角から過大に食い込まない内側帯を定義しやすい | 小さい角・漢字の再現、距離の量子化と range、ヒンティング差、追加 `A` の費用 |
| **MTSDF** | RGB に MSDF、別チャンネルに true SDF を生成 | 外形は MSDF、内側の距離判定は true SDF | 字形の鋭い角を保つことと、内側帯の角の食い込み抑制を両立できる可能性 | 生成時間・RGBA 帯域、atlas padding、細い線、縮小の安定性、shader 費用 |
| **実行時の近傍サンプリングによる収縮** | `A` のみ保持 | 周辺 mask を複数回 sample し最小値等を取る | 前処理を減らす比較用の簡易実装 | sample 数に応じた GPU 費用、方向依存、subpixel 幅、細線の消失。主要候補の改善理由を測る診断用とする |

ここでの「一回 sample」は shader からの texture lookup の回数であり、bilinear filtering の実際の texel access が一回という意味ではない。RG8 の理論的な容量は同寸法の R8 の二倍、RGBA8 の半分だが、実際の GL 内部形式、alignment、ページ余白、ドライバの使用量を別に記録する。

Stroker は毎フレーム呼ばない。`FT_Glyph_StrokeBorder(..., inside=true, ...)` は内側 border を返すための API であり、それだけで全ての字形に対して画素不変条件や細部の保護が成立するとはみなさない。[A2]

SDF の内側距離は符号と単位を明示する。MSDF の RGB median を真のユークリッド距離と同一視しない。公式実装は true distance を用いる効果と perpendicular distance を用いる効果を区別し、MTSDF は双方を保持する。[A3]

## Bitmap の初期実装案

1. シェーピング済み glyph を、選んだフォント・サイズ・ヒンティング・AA 条件で読み込み、元 coverage `A` を確定する。
2. 完成字形を対象に、円形の近傍による収縮または距離変換から内側領域を求める。fractional 幅が必要なら一時的な高解像度 mask を使って `F` を生成する。高解像度で再生成した輪郭の coverage を元 `A` へ無条件に置き換えない。
3. `F=min(F,A)` として、元マスクの外へ出ないようにする。`y` の谷への過大な三角形の食い込みが無いことを確認する。
4. `A/F` を同じ atlas 座標へ詰める。文字色と輪郭色は draw 時に与え、ANSI 色ごとに mask を複製しない。
5. 幅・フォントサイズ等の mask 生成条件を cache key に含める。連続スライダー操作中は生成要求をまとめ、不要になった旧要求を破棄する。無制限に幅違い atlas を保持しない。

距離変換を使う場合は、グリッド上の Euclidean distance transform に線形時間の既存手法がある。[A4] ただし、文字単位の小さい入力では初期化やメモリアクセスの費用が支配的な場合もあり、計算量だけで実測の優劣を決めない。

## 細い画と合流部の保護

局所線幅 `t` に対して帯が両側から占めるため、一定幅 `w` では `2w >= t` の場所で元の文字色がなくなり得る。固定幅 erosion だけで色の連結性が保証されるとはしない。

PoC では次の順で比較し、採用する最小限の処理を決める。

- 距離場/元マスクから局所的な細い部分を見つけ、その場所だけ輪郭幅を制限する。
- それで改善が不足する場合に、字形の medial axis などから細い保護領域 `P` を作り、`F'=min(A,max(F,P))` とする案を比較する。これはグリフ生成時の処理とし、毎フレーム骨格を抽出しない。
- 骨格由来の枝・孤立点や句読点を不自然に白くしないことを確認する。CJK 全体の skeleton 実装を PoC の開始条件にはしない。

保護処理は元の shape、穴、字間を変えず色分割だけに適用する。極端に小さい投影では一画素内の二色は平均化されるため、全ての倍率で「輪郭と芯が別々に見える」ことを成功条件にしない。

## 縮小処理の比較

グリフ atlas → パネル用 RGBA → XR compositor → HMD 表示、の各縮小を分けて観測する。パネル用 RGBA にした後の XR 再サンプリングを、SDF の利用だけで解決したとは扱わない。shader の `fwidth` も、通常はその shader が描いているターゲット上の変化量であり、後段 HMD の物理画素数ではない。

初期比較ではパネル解像度と位置を固定し、同じ表示倍率を各候補へ与える。その後に、通常位置・通常文字サイズを基準として表示倍率を手動で 1.0 / 0.75 / 0.5、斜めを正面 / 約 30 度へ変える。これらは試験の出発点であり最適値ではない。距離による輪郭幅変更は実装しない。

| 対象 | 比較・記録すること |
| --- | --- |
| mask の縮小 | `A/F` に同じ filter を使い、`0<=F<=A` を維持。no mip と coverage を平均する mip の双方を必要な縮小条件で比較 |
| atlas の隣接 glyph | bilinear/mip の参照範囲に足りる padding を用意。隣の glyph 色や距離が入る汚染を確認。mip の各段で安全な余白/packing が必要 |
| SDF/MTSDF の縮小 | 平均化した距離値の mip を coverage の mip と同一視しない。高い縮小率で薄線・穴・角が消える場合を明示し、native bitmap 候補との比較結果を残す |
| RGBA パネル画像 | premultiplied alpha と color space を揃えて filter する。透明背景画素の RGB を黒へ正規化し、二重 premultiply や誤った sRGB decode による halo を区別 |
| SDK layer | Layer/Mesh、alpha blend、feathering、sharpening/supersampling の設定を比較中は固定・記録。問題が残るときだけ個別に変更する |

Meta の Composition Layer Filtering は高コントラスト境界のちらつきを対象にする。normal と quality には時間方向のサンプリングを含むかの違いがあるため、静止画像の評価だけでなく頭の移動とスクロールを含める。フィルタ設定を変えた測定は輪郭方式を変えた測定と区別する。[A5]

## 性能評価の条件

まず視覚品質を満たす候補を残し、その中で継続コスト・初出コスト・メモリ・実装複雑さを比較する。

| ワークロード | 分けて測るもの |
| --- | --- |
| 静止・warm cache | idle 再描画、CPU/GPU の通常負荷、不要な atlas upload |
| 英数の連続スクロール | PoC の replay/input→shaping→draw と text draw 単体、frame time、damage 更新。実 VT parser を接続した場合の計時は別に記録 |
| 日本語の新規 glyph が連続して現れる | raster/距離場生成時間、queue 待ち、upload、最大停止、cache miss 数 |
| キャッシュ上限到達後の往復 | eviction、再生成、atlas page 数、メモリ上限と停止の発生 |
| 複数パネル・画像併用 | Sixel 相当の RGBA 画像負荷を同じ文字量と画像量で与え、総コストと cache の競合を測る。実 Sixel decoder の計測有無を明記 |
| Surface 再作成 | 再 upload の費用、旧 generation の参照、復帰までの時間 |

フォント・ヒンティング・AA・テキスト種・パネル解像度・表示姿勢・SDK filter・refresh rate・render scale を固定する。初期の文字量は 80×24 と 160×48、パネル数は 1 と 4 など、普段の利用量と増加時の二点から始め、採用候補の差が不明な条件だけ追加する。

各候補に cache cold/warm を明示し、十分な warm-up 後に同じ入力列を複数回再生する。初期案は各条件 60 秒×3 回とするが、測定ノイズが小さければ短縮できる。機器状態、温度による変化、実際の clock/refresh rate、母数と欠損を記録し、順番による発熱差を減らすよう候補順を入れ替える。

記録する指標は、CPU stage time、glyph 生成/atlas upload、text draw GPU time、App GPU Time、frame/stale counts、p50/p95/p99 と最大値、cache miss/eviction、atlas 容量、プロセスのメモリ増分である。GL call を呼んだ CPU 時間を GPU 時間と表記しない。

GPU timing は実機に対応 extension がある場合に非同期 query を使い、disjoint を報告した区間を無効として扱う。`glFinish` や毎フレーム readback で pipeline を同期させた測定を通常性能の値にしない。[A6] App GPU Time と text draw の区間は包含関係を確認し、単純に足して総時間にしない。XR compositor 側のコストが測れない場合は unknown とし、app の値で代用しない。

実機で確認した FPS、App GPU Time、stale frame は既存の観測導線または OVR Metrics Tool から得る。値の単位・集計区間・再利用フレームの意味を確認し、推定値は実測値と分ける。[A7]

## PoC の結論として残すもの

結果表には方式名だけでなく、再現条件と採否の理由を残す。

| 項目 | 記録内容 |
| --- | --- |
| 採用候補 | bitmap 二 coverage / stroker 生成 mask / SDF / MTSDF / 必要なら用途を限定した併用 |
| 適用範囲 | 試験したフォント、文字サイズ、解像度、縮小倍率、日本語・記号・色の条件 |
| 品質 | `y` の合流、穴、細線、記号、ANSI 色、頭の動き、スクロール、誤読の結果 |
| 継続コスト | 同じ workload で通常描画から増えた frame time と GPU/CPU 費用 |
| 初出コスト | CJK glyph 生成、upload、cache 回収で生じる停止 |
| メモリ | cache budget、page 数、最大使用量、eviction 後の挙動 |
| 不採用理由 | 品質不足、縮小不安定、cold 費用、メモリ、実装コスト、計測不能を区別 |
| 未確定 | 測れていない条件と、次に必要な比較だけを残す |

初期仮説は「固定文字サイズでは、前処理をキャッシュした二 coverage bitmap が実用的な第一候補」である。視覚品質が同等なら描画経路が単純で継続費用が小さい候補を選ぶ。MTSDF が明確に有利な表示範囲を実測できた場合に採用・併用を検討する。結論を事前に MTSDF に固定しない。品質を満たす候補がなければ、残った問題と原因を記録し、無理に採用判定を出さない。

## 一次資料

- **[A1] FreeType — Glyph Retrieval / FT_Render_Glyph:** https://freetype.org/freetype2/docs/reference/ft2-glyph_retrieval.html#ft_render_glyph — coverage map、linear blending、レンダリングモード。2026-12-13 確認。
- **[A2] FreeType — Glyph Stroker:** https://freetype.org/freetype2/docs/reference/ft2-glyph_stroker.html#ft_glyph_strokeborder — inside border と join の API。2026-12-13 確認。
- **[A3] msdf-atlas-gen:** https://github.com/Chlumsky/msdf-atlas-gen#atlas-types / https://github.com/Chlumsky/msdfgen — true/perpendicular distance、MTSDF の構成、距離データの linear 解釈。2026-12-13 確認。
- **[A4] Felzenszwalb / Huttenlocher, Distance Transforms of Sampled Functions (2012):** https://cs.brown.edu/people/pfelzens/papers/dt-final.pdf — sampled grid の Euclidean distance transform 等の線形時間手法。
- **[A5] Meta — Composition Layer Filtering:** https://developers.meta.com/vr/documentation/native/android/mobile-openxr-composition-layer-filtering/ — 高コントラスト境界、filter の時間方向処理と GPU コスト。2026-12-13 確認。
- **[A6] Khronos — EXT_disjoint_timer_query:** https://registry.khronos.org/OpenGL/extensions/EXT/EXT_disjoint_timer_query.txt — 非同期 GPU 計時、CPU timing / glFinish の限界、disjoint。2026-12-13 確認。
- **[A7] Meta — OVR Metrics Tool Stats Definition Guide:** https://developers.meta.com/vr/documentation/native/android/ts-ovrstats/ — App GPU Time、stale frame、実際の eye buffer の観測。2026-12-13 確認。
