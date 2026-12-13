# foot の背景透過と Quest 3 での可読性確認計画

[実装版の開き方・黒背景への復帰・Quest 3 の検証記録](../../evidence/experiments/foot-transparency-quest-20261213.md)

- 作成日: 2026-12-13 JST
- 計画作成時点の状態: **実装・評価の計画。** その後の実装と検証結果は上記の実機記録に記載する。
- 調査基準: [main `f88c1b31257c6d9d51343e4ab4c28fdc22c5613d`](https://github.com/tin-machine/eidolon-wayland/commit/f88c1b31257c6d9d51343e4ab4c28fdc22c5613d)
- 文書登録: 未登録の提案。[文書入口](../../overview/README.md)から手動で参照する。既存 Phase、task ID、受入結果は変更しない。

## 目的と今回の範囲

現在使えている foot の背景 alpha を Eidolon の表示経路で保持し、Quest 3 の現実空間に文字が浮いて見える表示を試す。
文字全体の opacity は下げず、既存のウィンドウ移動、日本語入力、選択、コピー、tmux / Neovim を維持する。
最終判断は「背景が透明になったこと」と「日常の作業で読めること」に分ける。

対象は、現在の Termux foot / footclient、Waypipe、Wayland SHM、Rust renderer、Spatial SDK panel の経路である。
まず既存 foot を利用して、完全透明が有用な場面と、文字の輪郭・影などの追加装飾が必要な場面を把握する。
自作ターミナルへの置換、terminal core の選定、縁取り shader、SDF/MSDF、背景 blur、自動コントラスト調整は本計画の実装条件に含めない。
透明な文字を描くための新しい OpenXR session や、文字ごとの独立 panel も導入しない。

この文書を追加する PR の成果は計画と導線であり、以下の実装・実機評価を完了したという意味ではない。

## 現行ソースで確認できたこと

以下は上記 SHA のソース調査である。実機に導入済みのバイナリや、HMD 上の見え方を保証するものではない。
実装開始時には、その時点の main との差分を確認する。

| 境界・ソース | 現行の動作 | 今回の扱い |
| --- | --- | --- |
| [Termux launcher](../../../scripts/termux/eidolon-session.py) の `child_command` / `terminal_command` | `foot --server` を起動し、各 terminal を `footclient --server-socket=… --no-wait` で開く。起動時に terminal 固有の識別子を渡す | 新規 terminal 単位で透過設定を渡す。共有 server やユーザーの `foot.ini` を一括変更しない |
| 同 launcher と [transport launcher](../../../native/transport/src/launcher.rs) | foot / footclient の版照合は 1.28.0 を要求 | 実機の版・対応 option を確認する。透過のために版照合を外したり、無条件に更新したりしない |
| [SHM copy](../../../native/core/src/compositor/shm.rs) の `layout` / `copy_rows` | ARGB8888 の alpha を保持し、XRGB8888 は alpha=255 にする | 元の premultiplied alpha を維持する。背景色から透明度を推定しない |
| [OwnedRgba](../../../native/model/src/pixels.rs) と [commit copy](../../../native/core/src/compositor/protocol.rs) | packed premultiplied RGBA8 を所有し、commit 時には buffer 全体を copy する | 現行の所有境界を使う。今回 partial damage 最適化を追加する必要はない |
| [renderer](../../../native/render/src/compositor.rs) の `paint_decorated_inner` | 装飾なしは canvas を不透明黒で clear。装飾ありも app 矩形へ不透明黒を敷く。texture の描画 opacity は 1 | 透明対象だけ黒い下敷きを除く。texture 全体の opacity=1 は維持する |
| 同 renderer の `decoration_pass` | back pass の開始時に canvas を透明黒で clear する | この clear と前後の描画順を維持する。前フレームを残さない |
| [装飾描画](../../../native/render/src/decoration.rs) / [theme canvas](../../../native/render/src/theme_state.rs) | `WindowBackdrop` は app より後ろに描画され、canvas 全体を覆い得る | 初回評価は本文の背景画素へ backdrop が寄与しないテーマを固定する。テーマが見えている状態と現実空間への透過を区別する |
| [Android EGL](../../../native/render/src/egl.rs) | alpha 8 bits を要求し、実際の RGBA bits を取得する | 要求値と実 config を照合する。これだけで SDK 最終表示の成功とはしない |
| [SpatialPanelAdapter](../../../android/app/src/main/java/io/github/tinmachine/eidolon/SpatialPanelAdapter.kt) の `decorationRegistration` | `PREMULTIPLIED`、`enableTransparent=true`、`forceSceneTexture=true`、RGB/alpha とも `ONE / ONE_MINUS_SOURCE_ALPHA`、`ALPHA_BLEND` を明示 | 装飾ありの現行経路を最初の確認対象にする |
| 同 adapter の `registration` | 装飾なしは `VideoSurfacePanelRegistration` / `MediaPanelSettings` を使い、上記と同等の透過設定は明示されていない | SDK の対応を調べる。装飾なしも既に透過可能とは扱わない |
| [render owner](../../../native/render/src/lib.rs) | 同じ `FrameSeq` で `needs_redraw=false`、装飾変化もなければ描画を省略する | 合成方針の切替えでは再描画を要求する。foot の新しい出力を待たず、`FrameSeq` も偽造しない |
| [panel lifecycle](../../../native/core/src/panels.rs) | layout 変更と Surface 世代を管理して panel を再作成する | SDK 経路の変更が必要な場合も、既存の再作成・retirement を通す |

最新 baseline の描画面長辺上限は 4096 px である。評価中は buffer size、表示サイズ、距離、フォントをそろえ、解像度の違いを透過の効果と取り違えない。

## 表示と設定の方針

### 新しい terminal ごとに選ぶ

通常起動の既定値は現行どおりとし、評価用 terminal を明示的に選んで開く。
既存の起動操作から「通常」「背景透過」の評価 preset を選べる最小限の導線を設ける。
任意の shell command や config 文字列を UI から渡す仕組みは増やさず、alpha 値と mode を型付き・範囲検証済みの設定として渡す。

[footclient のマニュアル](https://manpages.debian.org/testing/foot/footclient.1.en.html)は `--override=[SECTION.]KEY=VALUE` を提供している。
これを現在の `terminal_command` で、新しく開く client に限って適用する方針とする。
共有 foot server の起動引数、既存 client、ユーザーの `foot.ini` は変更しない。
既存の terminal 起動・acceptance 経路と識別子を保ち、別の手動起動経路で window ownership を迂回しない。

実装時に同じ 1.28.0 の実バイナリで option の受理を確認し、active な color section に合わせて override を組み立てる。
dark / light を切り替える運用なら両 section の alpha と mode をそろえる。色、フォント、fallback、gamma 設定は比較中に変えない。
想定する option の例は `--override=colors-dark.alpha=0.0` と `--override=colors-dark.alpha-mode=default` であり、
この例だけを独立実行して製品の起動経路を置き換えるものではない。

### 「どの背景を消すか」を比較する

[foot.ini のマニュアル](https://manpages.debian.org/testing/foot/foot.ini.5.en.html)に基づき、次を別々の条件として扱う。

| 条件 | foot の指定 | 確認したいこと |
| --- | --- | --- |
| A: 不透明の比較基準 | alpha=1.0 | 現在の作業表示と操作の基準。通常設定が異なる場合は元の値も記録する |
| B: 既定背景を完全透明 | alpha=0.0 / alpha-mode=default | terminal の既定背景だけを抜く。アプリが明示した同じ RGB の背景は対象外 |
| C: 同色の明示背景も透明 | alpha=0.0 / alpha-mode=matching | 既定背景と、同じ色を明示した背景を抜く。tmux / Neovim の背景指定の影響を確認 |
| D: すべてのセル背景を透明 | alpha=0.0 / alpha-mode=all | セル背景を全面的に抜いたとき、選択・検索・状態表示の情報がどれだけ失われるか確認 |
| E: 必要な場合の半透明比較 | 例 alpha=0.2 または 0.4 / mode は固定 | 完全透明で読みにくかった条件だけ再比較し、読みやすさとの妥協点を記録 |

`all` は文字、カーソル、画像、別の popup surface まで必ず透明にする指定ではない。
本文全域が透明であることと、TUI の色付き背景・反転表示が使えることには両立しない場面があり得る。
アプリの設定を変えて結果をよく見せず、まず通常の tmux / Neovim 設定で残る背景と失われる情報を記録する。
TUI 側の背景指定を調整する場合は、追加の比較条件として扱う。

### Eidolon は client の alpha を保持する

window 単位の合成方針として、現在の不透明黒と client alpha 保持を選べるようにする。
名称案は `OpaqueBlack` / `PreserveClientAlpha` であり、現時点の API 名ではない。
既定は前者、透過 preset で受理された terminal のみ後者とする。

選択は既存の論理 session / window に結び付け、SDK 適用時には現在の target / scene / generation を照合する。
[foot の受理済み識別子](../../../native/core/src/window_groups.rs)を使い、title や app-id の一致だけで他 window を自動透過させない。
window の終了で一時設定を破棄し、slot 再利用で別 window へ漏らさない。
surface 再作成や GL context 再構築でも同じ論理 window の方針を再適用する。
初回評価に、設定の新しい永続化 schema は必須としない。

premultiplied alpha の source-over は、`Cout = Cs + Cd × (1 − As)`、`Aout = As + Ad × (1 − As)` とする。
source RGB に再び alpha を掛けたり、surface 全体へ opacity を掛けたりしない。
字形内部の不透明な部分と、アンチエイリアスのため中間 alpha を持つ輪郭を区別する。輪郭まで alpha=255 に固定しない。
黒い文字や Sixel の黒い画素を背景色とみなして消す処理は入れない。

透明でも入力面は既存の矩形を維持する。移動・resize・選択・keyboard focus を使え、透明部分への入力を背後へ自動的に通さない。
ウィンドウ枠や既存の操作部品の表示と本文背景の透明度は独立して扱う。
IME 候補など別の UI の背景を透明にすることは、この評価の条件にしない。

## 実装する順序

### 1. 実行条件と通常表示を記録する

実装開始時の main、APK / launcher の一致、Quest OS / SDK、foot / footclient / Waypipe の版を確認する。
実際の font / fallback、color section、既存 override、装飾テーマ、surface size と空間配置を記録する。
起動時に読み込まれた config と、後から編集されたファイルを同一視しない。
まず通常表示で同じ評価用の文章・画面・操作を確認する。

Quest 操作を始める際は [Quest development preflight](../../development/quest-development-preflight.md) に従う。
文書編集と host 検証は Quest 接続を待たずに進められる。

### 2. 新規 footclient の透過 preset と window 設定を接続する

起動要求から `terminal_command` まで、検証済み alpha / mode と論理 terminal の対応を保つ。
通常起動、評価用起動、同一 server 上の両者の併存を確認する。
option 非対応・設定拒否・起動失敗は区別して表示し、成功したことにして不透明表示へ黙って置き換えない。
現在の `--no-wait` の終了コードだけで描画成功とはせず、既存の window 受理・描画結果まで確認する。

### 3. renderer の背景合成を window 単位で切り替える

装飾なしでは、透過対象の canvas を transparent black `[0, 0, 0, 0]` で clear する。
装飾ありでは、既存 back pass の透明 clear と装飾の順序を保ち、透過対象の本文への不透明黒の下敷きを省く。
どちらも現在の snapshot を再合成し、不透明 pixel が次フレームで透明になったときに前の文字を残さない。
padding、resize、popup 消失、unmap / remap を含めて検査する。
現行の全体 copy / texture update / redraw を利用し、buffer-age や partial damage の最適化は追加しない。

初回の完全透明評価では、本文の背景画素へ `WindowBackdrop` が寄与しない既存テーマを固定し、その識別子を記録する。
該当領域では backdrop を描画しないか alpha=0 とする。半透明の backdrop も、完全透明の比較条件には含めない。
適するテーマがなければ、評価対象に限定して本文の backdrop を外す最小限の対応を行う。
装飾ありの全テーマが透過対応したとは扱わず、対応を確認したテーマを評価結果に明記する。
半透明 backdrop を含むテーマは、別の条件で source-over の期待値と比較する。

合成方針の変更は owner に再描画を要求し、同じ content `FrameSeq` でも present に反映する。
非表示時の callback 停止、描画予算、Surface 世代照合、retirement の契約を維持する。

### 4. SDK の両方の panel 経路を確認する

装飾ありの既存 premultiplied 設定で、実際の EGL config と panel 表示への alpha 伝播を確認する。
装飾なしは使用中の SDK 版で `VideoSurfacePanelRegistration` の透過対応を調査し、利用可能な設定を明示する。
同経路で実現できなければ、既存の透明対応 panel 経路へ寄せる案を検証する。
その場合も通常の panel 再作成・旧世代解放・SDK ack を通し、既存の window geometry / hit target を引き継ぐ。

装飾ありだけ成功した場合は、その範囲の成功と、装飾なしの未解決点を別々に報告する。
RGBA readback、SDK VISIBLE / FOCUSED、passthrough と重なる HMD 表示をそれぞれ確認する。
SDK 可視性の成功だけで、背景透過や可読性が成功したとは判定しない。

### 5. 画素・状態遷移の検証後、Quest 装着で比較する

次の自動検証と実機比較を行い、透過の成立、操作の回帰、可読性の制約を記録する。
設定を戻した通常表示との比較まで行って評価を終える。

## 自動検証で確かめること

既存の [SHM 検査](../../../native/core/src/compositor/shm.rs)、[Host EGL 基盤](../../../native/render/tests/host_egl.rs)、
[owned-image 検証記録](owned-image-render-checks.md)を利用する。
SHM の ARGB / XRGB 検査は既にあるため、同じテストを無用に作り直さない。
新しい境界は、client 単位の設定、window 単位の合成、実 EGL readback、同じ frame での再描画である。

現行の `reference_pixel` は不透明黒から始めて RGB だけを合成し、出力 alpha を 255 に保つ。
[Rust fixture](../../../scripts/fixtures/linux-real-app-v3-renderer/src/main.rs)、[Python oracle](../../../scripts/linux_real_app_v3_renderer.py)、
[fixture 契約](../../../scripts/fixtures/linux-real-app-v3-renderer/README.md)、[theme GL probe](../../../native/render/examples/theme-gl-probe.rs)も既存の不透明本文を前提にする。
既存の期待値を一括で alpha=0 に書き換えず、不透明 mode の検査を維持したうえで透過 mode の独立した既知 RGBA fixture を追加する。
実装と同じ関数で期待値を作らず、固定画素と手計算可能な合成結果を根拠にする。

| 検証対象 | 期待する結果 |
| --- | --- |
| 透明背景 / padding | 字形・枠・他の装飾と重ならない ROI で、背景 RGBA が `[0, 0, 0, 0]` |
| 不透明な字形相当の画素 | 元の RGB と alpha=255 を維持 |
| 中間 alpha の既知画素 | 透明 destination 上の `[128, 0, 0, 128]` がそのまま残り、RGB を二重に減衰させない |
| 複数 surface の重なり | premultiplied source-over の RGB と alpha の両方が既知期待値に一致 |
| 不透明から透明への更新 | 古い画素・文字が消える。scroll、clear、popup 消失でも残像がない |
| 透明から不透明への合成切替え | 黒い下敷きと従来の合成が復元される |
| 同じ `FrameSeq` で設定変更 | foot の追加入力がなくても新しい present に反映 |
| 二つの window の併存 | 選んだ window だけが透明で、別の foot / GUI は従来どおり |
| resize / Surface 再作成 / GL context 再構築 | 方針が対象 window に再適用され、旧サイズ・旧世代の画素が残らない |
| window 終了と slot 再利用 | 透明設定が別 window へ漏れない |
| 装飾あり / なし | 両経路の対象画素を検証し、backdrop と本文・枠の alpha を区別 |

readback は対応する target / generation / present に結び付ける。整数丸めの許容差が必要なら、理由と値を fixture 側に明記する。
評価用の固定パターンを使い、通常 terminal の内容を診断ログへ追加しない。
host の画素合格は Android / SDK / HMD の合格を代替しない。

## Quest 3 での比較項目

最初に A と B を同じ条件で比較する。TUI の明示背景が残る場面で C / D を追加し、読みにくかった条件で必要なら E を試す。
全条件の総当たりではなく、問題が出た条件を絞って再現し、透明度以外を同時に変えない。

| 観点 | 比較・操作 | 記録する内容 |
| --- | --- | --- |
| 現実背景 | 明るい壁、暗い場所、文字や模様の多い背景 | 文字や ANSI 色が背景へ埋もれる条件、目を凝らす必要、読み間違い |
| 空間配置 | 普段の距離、近い / 遠い位置、斜めからの視認、移動中と停止後 | 距離・角度による変化。既存の移動・resize が使えるか |
| window の重なり | 透明な本文の背後へ別の Eidolon window を置き、前後の配置を動かす | 背後の window が透明部分から見え、前後関係・移動後の表示・矩形入力面が維持されるか |
| 文字 | ASCII、日本語、数字・記号、細い罫線、使用中の Nerd Font glyph | 不透明基準との差、輪郭や色の見分けやすさ、fallback 差 |
| shell / ログ | プロンプト、ANSI 色、複数行ログ、連続出力、scroll / clear | 背景透過、字形の薄まり、ちらつき、残像 |
| Neovim | 通常編集、検索 highlight、visual selection、補完 popup | 背景色に依存する情報が読めるか。default / matching / all の差 |
| tmux | pane 境界、status line、active pane、copy mode | 領域・選択・状態を判別できるか |
| 日本語入力 | IME preedit、候補表示、確定・取消、再入力 | 文字と候補を識別でき、既存入力経路が変わらないか |
| その他の操作 | cursor、マウス選択、コピー / paste、keyboard focus | 透明部分でも既存の矩形入力面を操作できるか |
| 画像 | 現在使っている Sixel 等の表示 | 画像の不透明部分・背景と terminal 背景を混同しない。既存動作からの回帰 |
| 負荷と復帰 | 通常作業、連続出力、非表示 / 再表示、Activity 復帰 | 不透明基準からの描画遅延・ちらつき・余分な更新の変化 |

固定の普遍的な可読性閾値は設けず、「その条件で通常の操作を続けられるか」「不透明表示へ戻したくなるか」を本人が記録する。
画面のスクリーンショットや PC ミラーだけで合格にせず、Quest を装着して評価する。
HMD の観察は読みやすさの証拠、RGBA readback は alpha 保持の証拠として扱う。
性能差が観測された場合は [既存の性能観測計画](../../development/performance/performance-observability-plan-20261120.md)を使って原因を絞る。
この評価のために新しい常時監視を必須にはしない。

## 通常表示へ戻す方法

1. 新規 terminal の起動 preset を通常へ戻し、以後は実験用 override を渡さない。
2. 開いている透明 terminal は、Eidolon の合成方針を `OpaqueBlack` へ戻して、その場で黒い下敷きを復元できるようにする。
   これは shell を維持したまま可読性を回復する操作であり、foot が既に透明化した各セルの背景色までは復元しない。
3. foot 自身の設定も元どおりにする必要がある場合は、対応を確認済みの実行時変更手段があれば使う。
   未確認の live reload は前提にせず、通常 preset の新しい terminal を開いて確認する。
   実行中の作業を失わないように、既存の shell / tmux を整理してから評価用 window を閉じる。共有 server は再起動しない。
4. 同じ内容・操作を通常表示で再確認し、元の設定、他 window、日本語入力が維持されていることを記録する。

合成方針の即時復帰と、foot の元のセル背景色を含む完全復帰は異なる。この区別を操作説明にも残す。
元の `foot.ini` を書き換えない方式なので、ファイルを戻すための退避コピーには依存しない。

## 完了条件と評価記録

本計画の作成時点では、以下はすべて未実施である。

- [ ] 実行条件を記録し、通常表示の比較基準を用意した。
- [ ] 対象 terminal の背景 alpha が source、owned RGBA、EGL、SDK 最終表示まで保持された。
- [ ] 字形全体の opacity を下げておらず、不透明字形と中間 alpha の輪郭を検証した。
- [ ] 透明更新、resize、Surface 再作成、popup 消失、同じ `FrameSeq` での切替えで残像がない。
- [ ] 装飾あり・なしを評価し、テーマ / SDK 経路に制限があれば具体的に記録した。
- [ ] 他 window の不透明表示と既存 lifecycle / 入力 / 日本語入力が維持された。
- [ ] Quest 装着で shell / tmux / Neovim の操作と、現実背景・配置による読みやすさを比較した。
- [ ] 通常表示へ戻す操作と、foot 設定までの完全復帰を確認した。
- [ ] 次の判断を、実測の範囲・未確認事項とともに残した。

| 判断 | 必要な根拠 | 次の検討 |
| --- | --- | --- |
| 完全透明を使える | 対象条件で経路と操作が成立し、本人が作業できる | 有効な mode / テーマ / 配置を運用設定として整理 |
| 完全透明には可読性の制約がある | 経路は成立するが、背景・色・TUI 情報が作業を妨げる | 半透明の使い分け、文字の輪郭・影など別の改善計画を検討 |
| 透過経路が一部成立しない | alpha が失われる境界、SDK 経路、設定の問題を特定 | その境界を修正し、可読性の結論は保留 |

### 1 回の評価に残す項目

| 項目 | 記入内容 |
| --- | --- |
| 対象 | 実施日、実装 commit、APK build / digest、launcher の一致 |
| 実行環境 | Quest OS / SDK、foot / footclient / Waypipe の版、装飾経路とテーマ |
| 表示設定 | font / fallback / size、color section、alpha / mode、既存 override、surface size、表示寸法・距離 |
| 環境と操作 | 背景の種類、角度・移動条件、比較した文章 / アプリ / 操作 |
| 画素・SDK | 実 EGL config、RGBA fixture と present の対応、SDK 適用結果、成功 / 未実施 / 失敗理由 |
| 装着評価 | 読めた条件、読みづらかった条件、失われた TUI 情報、操作・入力の回帰 |
| 復帰 | 即時の黒背景復帰、foot 設定の完全復帰、他 window の状態 |
| 結論 | 適用可能な範囲、制限、次の改善の要否。未実施を成功として扱わない |

新しい実施記録は [evidence](../../evidence/) 配下に日付付きで残し、この計画からリンクする。
室内映像・個人の terminal 内容・認証情報を公開資料へ含めず、再現用の文章と必要な設定・観察結果を記録する。

## 参照資料

外部資料は 2026-12-13 に確認。foot のリンクは upstream のマニュアルを Debian が配布するものを参照し、実機の同版 option 確認を別途行う。

- [foot.ini(5)](https://manpages.debian.org/testing/foot/foot.ini.5.en.html): `colors-dark` / `colors-light`、`alpha`、`alpha-mode`。
- [footclient(1)](https://manpages.debian.org/testing/foot/footclient.1.en.html): 新規 terminal の起動と `--override`。現在の `--no-wait` 利用では長寿命の client process を前提にしない。
- [foot(1)](https://manpages.debian.org/testing/foot/foot.1.en.html): server と設定・起動 option。
- [Wayland protocol](https://wayland.freedesktop.org/docs/html/apa.html): `wl_shm` の premultiplied alpha、`wl_surface` の input region と opaque region。見た目の透明度と入力領域は別の指定。
- [実 foot 接続と更新通知](foot-render-checks.md): native instrumentation、通常 SDK、HMD 視認の証拠範囲。
- [Termux の Wayland tools](../termux/termux-wayland-tools.md): 版・導入経路の既存記録。
- [Android IME 設計](../android-ime/android-ime-wayland-plan-20261107.md): 日本語入力の既存経路。
- [CI の変更範囲](../../development/ci/ci-change-scope-20261113.md): 計画のみの PR は文書検証、実装時は実際の変更範囲に応じた gate を使用する。
