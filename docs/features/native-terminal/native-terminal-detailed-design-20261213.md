# フェーズ2 — 専用ターミナルの最終形と詳細設計

[計画入口](README.md) / [フェーズ1の PoC](inner-outline-poc-plan-20261213.md) / [評価記録テンプレート](poc-evaluation-template.md)

- 作成日: 2026-12-13 JST
- 状態: **専用ターミナル本体の設計提案。** 固定入力の core probe は Android arm64 でビルドし、Quest 3 で VT 文字と Sixel のセル付着を確認した。Termux 用 SSH PTY と文字描画の初回実装は[専用端末の操作](termux-shell.md)を参照。以降は画像や IME を含む最終形の設計。

> 設計提案。Eidolon の調査基準は `1f2782f4581a596a25e42d5866512ce26c430482`、外部 terminal core の調査基準は WezTerm `520c8a7daa3a112b63eb8ddf4f32c747c6f23167`。依存の採用、Android ビルド、実機動作、装着した状態での受入はこの文書によって完了とはならない。以下の型名・配置は責務を説明する仮名であり、実装者は現行コードに合わせて変更できる。

## 最終形

Eidolon 内に、文字セル・フォント・glyph・入力状態を直接保持する `TerminalWindow` を追加する。Quest 上の Termux またはリモート Linux の SSH PTY に接続し、既存の foot / Waypipe ウィンドウと同じ作業空間へ配置できるようにする。接続先の選択、移動、サイズ変更、フォーカス、最小化、閉じる操作は共通にし、端末の内容を描く部分と入力を届ける部分を backend として分ける。

通常の文字は foreground の色と不透明度を保ったまま、glyph の内側にだけ別の色を置く。外周形状とセル幅は変えない。装着して比較した結果から、本体の描画方式は細線保護 C と FreeType STROKER の組合せを第一候補とし、任意の文字と縮小時の見え方を本体で確認する。窓の設定画面で輪郭のオン / オフ、強さ、輪郭色の自動 / 固定色を選べるようにする。既定は輪郭オン・自動色。製品の自動色は、表示する文字の色ごとに補色を候補とし、文字の芯と縁の明暗差を確保する。無彩色の文字では明るさを基に明色か暗色を選ぶ。PoC の自動色は白または黒を選ぶ方式で、補色の使用感は本体で評価する。距離に応じた輪郭幅・色・強さ・文字サイズ・atlas 解像度の自動変更は今回の二つのフェーズの対象外とする。手動の表示変更と通常の縮小フィルタは利用できる。

最終形で欲しいのは、透過した背景の上で日本語、シェル、Neovim、tmux、Sixel を日常利用できる端末である。画面に配置した native terminal の隣で、従来の foot や Linux GUI アプリも利用できる。既存経路を比較対象・代替経路として残すことで、terminal core や文字描画に未対応があっても作業環境全体を置き換える必要はない。

main の PR #149 では既存 foot の alpha を Android の表示先まで伝える変更が入り、Build 265 の記録で透過 / 通常の二窓が共存している。ここから先の専用ターミナルは、透明化のためだけでなく、glyph 内部の色を正確に制御し、文字の処理と性能を自分たちで評価するための追加経路である。既存 foot の装着可読性、IME、tmux の受入まで済んだという意味ではない。[E1]

## terminal core の候補と採用判断

第一候補は `wezterm-term`。自作する範囲を VT parser から始めず、端末状態・画面更新・キーエンコードを既存 core に任せ、Eidolon はフォント、描画、空間内の操作、SSH、IME の統合に集中する。

| 領域 | 調査で確認できたこと | Eidolon で必要なこと |
| --- | --- | --- |
| 端末の基本状態 | README は VT escape parser、keyboard / mouse encoding、screen / scrollback、cell attributes、OSC 8 を挙げている | 対応を広告する端末機能を定め、実際のアプリ出力で検証する |
| 接続 | GUI と PTY 管理は提供しない。`Terminal::new` に `std::io::Write` を渡し、受信した byte 列を `advance_bytes` に入力する | SSH PTY、入出力キュー、終了・切断、PTY resize を実装する |
| 描画の更新 | 行・セル・sequence と変更行を扱う API がある | 可視範囲の snapshot、shaping、glyph cache、描画の差分更新を実装する |
| 画像 | Sixel / iTerm2 の対応が README にある。Sixel 実装は画像を RGBA にし、セルへ配置する | 実際に画像を取り出し、表示・scroll・消去・再配置できる renderer を作る。Sixel は本格実装の必須受入項目とする |
| キーボード拡張 | traditional / CSI-u / kitty などは端末側の設定・アプリからの要求と関係する | 交渉と有効な mode に従って選択し、無条件に全拡張を有効化しない |
| 日本語・IME・GUI | WezTerm アプリ全体の機能と core crate の責務は異なる | IME、fallback、カラー emoji、選択、検索、clipboard、空間 UI を統合する |
| Android | この調査では cross build を実施していない | Android 向けの依存解決、ビルド、リンク、APK への同梱を確認して採用を確定する |

この区別は、core の README、`Terminal` と `Screen` の API、Sixel 実装に基づく。WezTerm 本体の機能一覧だけを根拠に、core を依存へ追加すれば GUI 機能が一式完成すると判断しない。[W1–W5]

`term/Cargo.toml` は workspace 内の複数 crate に依存している。採用時には、互換性を確認した commit と依存解決結果を固定し、必要な crate / feature の閉包を確認する。単独の `term/` ディレクトリだけをコピーしたり、同じ package version を持つ公開 crate と調査した main を同一視したりしない。`aarch64-linux-android`、採用中の Rust / NDK / API level で最小の端末状態処理をビルドし、画像デコーダや native library の増分も含めて判断する。[W2]

HarfBuzz の shaping と FreeType 等の rasterizer は描画側の候補であり、`wezterm-term` 採用に付随して必要になる GUI 一式とは扱わない。C / C++ の依存を減らした別実装が同じ文字品質を満たす場合も採用できる。採用版・feature・同梱フォントの license を pin とともに記録し、必要な notices を配布物へ含める。参考として、調査した `wezterm-term` は MIT、HarfBuzz のトップレベル COPYING は Old MIT、FreeType は FTL 等の選択肢を示す。最終的には採用する版と各同梱ファイルの条件を確認する。[W2][F1–F3]

## 接続・モデル・描画の境界

```mermaid
flowchart TD
  P["Termux / Linux の PTY"] <--> I["SSH I/O owner"]
  I <--> T["Terminal model owner"]
  K["キー / IME / ポインター"] --> R["入力先と世代の照合"]
  R --> T
  T --> S["可視 snapshot / damage"]
  S --> G["shaping / glyph・画像 cache"]
  G --> D["Terminal renderer"]
  D --> W["共通 window / panel"]
  L["既存 Wayland window"] --> W
```

`Terminal model owner` は端末の byte parser、画面、mode、scrollback と入力 encoding の所有者とする。SSH の受信、キー、mouse、IME commit、resize を順序づけて処理する。描画側は immutable な可視 snapshot を読む。スクロールバック全体を毎フレーム Kotlin / JNI / renderer へ複製しない。

| 所有する責務 | 境界で渡すもの | 重要な性質 |
| --- | --- | --- |
| SSH / PTY | 受信 byte 列、送信 byte 列、終了、サイズ更新 | 接続・channel・認証は I/O owner が所有する。GL thread で socket を待たない |
| Terminal core adapter | visible rows、cell attributes、cursor、画像参照、変更 sequence | 書込みと読み出しを競合させず、描画中に mutable core を保持しない |
| Text layout / font worker | glyph ID、位置、cluster と cell の対応、atlas 参照 | 語形・fallback の結果を cache し、同じ行を毎フレーム再 shape しない |
| Renderer | monochrome glyph、emoji / Sixel、装飾の draw data | GL 資源は renderer が所有し、surface / context の世代と結び付ける |
| Window / input router | terminal ID、window ID、session ID、focus / input epoch | 遅延した入力や画像 upload が別ウィンドウへ移るのを防ぐ |

既存の window snapshot、空間配置、panel 作成、フォーカス、lifecycle の考え方を再利用する。ただし現在の model には Wayland surface を前提とする箇所があるため、`WindowContent::Wayland` / `WindowContent::Terminal` のように backend を区別する拡張を検討する。native terminal にダミーの `wl_surface`、buffer、Waypipe session を作って既存型へ押し込まない。表示先が Android Surface であることと、入力元が Wayland surface であることは分ける。[E2]

### PTY と入出力の所有

SSH は既存の profile、credential、host-key policy、接続の所有・回収規則を利用する。現行 `session.rs` にある GUI / Waypipe の経路に、PTY backend が既に完成しているとは扱わない。PTY request、shell start、window-change、EOF、exit status、channel close を terminal 用に追加する。Termux にも同じ抽象を使い、Eidolon の Android アプリ sandbox 内から Termux のファイルや shell へ直接アクセスできるとは仮定しない。[E3]

受信 byte 列を捨てて負荷を落としてはいけない。途中の escape sequence や UTF-8 を失うと端末状態そのものが壊れる。受信・送信・画像 decode に上限を設け、受信を抑制する backpressure を I/O owner まで戻す。省略可能なのは中間の描画 snapshot や重複 resize であり、端末の byte stream ではない。出力が連続する場合も、model 処理の一回当たりの量を区切り、入力・close・cancel を進める。

`std::io::Write` adapter は user input と terminal answerback の両方を扱う。同期 API を async SSH に橋渡しする際、renderer を待たせず、キュー満杯時の挙動と上流 core の write error 処理を確認する。専用 model worker が容量を待つ方式などを選べるが、I/O owner が受信キューへの送信待ちで送信側も止まる循環待ちは作らない。受理できなかった送信を成功扱いして落とさない。サイズや負荷の上限に達したときの挙動も端末エラーとして観測可能にする。[W3]

固定版の [ThreadedWriter](https://github.com/wezterm/wezterm/blob/520c8a7daa3a112b63eb8ddf4f32c747c6f23167/term/src/terminalstate/mod.rs#L469-L521) は無制限の channel を挟み、下流の部分書込みの残りを再送しない。採用試験では送信待ちの総バイト数に上限を設けた writer と、完了・失敗を所有者へ通知する経路を用意する。遅い受信先と部分書込みで paste / 自動応答が順番どおり末尾まで届き、close が完了することを製品接続前に確認する。

shell の `TERM` と必要な terminfo は実装と一致させる。起動する shell、作業ディレクトリ、locale、必要な環境変数は接続 profile と remote の shell 起動規則に従わせ、Quest アプリ側の環境をそのまま持ち込まない。Sixel、mouse、bracketed paste、truecolor、keyboard extension などは、実際に通る機能だけを広告する。remote 側への terminfo 配置や tmux 設定が必要なら通常のセットアップ手順で説明する。tmux control mode を必須にせず、通常の PTY 内で tmux / Neovim を使えることを目標にする。[W6][W7]

固定版の [DA1 応答](https://github.com/wezterm/wezterm/blob/520c8a7daa3a112b63eb8ddf4f32c747c6f23167/term/src/terminalstate/mod.rs#L1411-L1422) は Sixel と clipboard を常に広告する。端末が実行時に返す DA1 / XTGETTCAP、remote の terminfo と実装を同じ有効機能の表に合わせる。無効時・有効時の応答と実際の操作を照合する。

## 文字モデルと描画

端末の文字列、文字幅、glyph は別の情報として保持する。terminal core の列占有と Unicode 幅の方針を正とし、shaper の glyph advance だけで端末の列数を変えない。HarfBuzz 等で得た glyph と cluster の対応から、描画範囲、選択、cursor、hit-test を cell へ戻せるようにする。UAX #29 の grapheme と端末の表示幅も別であり、grapheme 一個を常に一列と扱わない。[F1][U1]

候補 core の調査版は `unicode_version`、ambiguous width、出力の NFC normalization 等を設定できる。default を無条件に採用せず、使用するフォントと remote の主要アプリで、全角、結合文字、emoji、罫線の列位置を合わせる。入力・copy 内容を見栄えのために勝手に正規化しない。互換性評価には幅の異なる設定や remote 側との不一致がどう見えるかも含める。[W8]

窓の設定画面で本文のフォント、Nerd Font 記号用のフォント、文字サイズを個別に選べるようにする。本文と記号の片方だけを変更でき、カラー emoji には専用の fallback を使う。PoC と既存 foot の比較では、可能な範囲で現在の Utatane Regular / Bold と Symbols Nerd Font Mono を基準にして、方式差とフォント差を混同しない。native への同梱は license と Android のロード方法を別途確認する。[E1]

結合文字・濁点・ZWJ emoji の途中で fallback や run を分けないよう cluster を扱い、shape が必要な文字列には文脈を渡す。ligature は有効 / 無効を評価し、有効時も cursor、選択、Neovim の部分更新が cell と一致する必要がある。italic のはみ出しや全角の左右半分を描画できるよう、cell の所有と glyph の ink bounds を区別する。[F1]

描画は少なくとも次の素材を区別する。

| 素材 | 内側輪郭の扱い |
| --- | --- |
| 単色の通常 glyph | PoC で選定した輪郭方式を適用する。coverage と元の外周を保つ |
| 単色の記号・罫線 | つながりや細線が壊れないかを評価し、必要なら個別に適用を調整する |
| カラー emoji / bitmap glyph | 元の色と alpha を描く経路を用意する。単色文字の recolor を無条件に流用しない |
| Sixel などの画像 | glyph 用輪郭処理から分離し、元の画素と alpha を扱う |
| cursor / selection / preedit の装飾 | 文字とは別の意味を持つ overlay として描く |

glyph cache のキーには font と face、glyph ID、raster size / hinting、必要な variation、選定方式に必要な生成パラメーターを含める。foreground / outline の色だけの変更で glyph を再生成しない。rasterizer と cache の境界は、PoC で採用した距離場・mask・通常 bitmap のいずれにも対応できる程度にし、複数方式の永久保守を目的に一般化しない。

### 透明度と意味のあるセル背景

PoC は `canvas alpha = 0`、文字 material opacity `= 1` に固定する。antialiasing 端の coverage はそのまま使い、すべての覆われた sample を alpha 1 に二値化しない。最終形でも通常の端末背景の初期値は透明とする。

一方、TUI の SGR 背景色、逆転表示、検索結果、選択範囲は意味を伝える。core には default background と明示 background の違い、および元の属性を保持する。製品の既定は「端末の既定背景は完全に透明、アプリが明示した背景色は表示」とする。Neovim では本文を透かし、差分・選択・ステータス行の明示背景を残せることを確認する。テーマに透過設定があればそれを使い、必要に応じて配色の読込み後に本文のハイライト（Normal、必要なら NormalNC）の背景を NONE にする。PTY から届くセル属性には Neovim のハイライトグループ名が含まれないため、同じ明示色で塗られた本文と装飾を色だけで識別することはできない。テーマでの調整が難しい場合は窓単位の完全透過も選べるようにする。完全透過を選んだ場合も、選択や検索に underline・細枠・cursor 形状など別の手掛かりを用意する。PoC の比較中に背景パネルや自動 backplate を足して輪郭方式の結果を隠さない。

文字 opacity の設定を window 全体へ掛けてしまうと、emoji、Sixel、装飾、選択まで同時に変わる。canvas、monochrome text、image、semantic decoration の opacity は素材側で制御し、premultiplied / straight alpha の規約を renderer から panel まで統一する。色だけを変える内側輪郭は元の glyph coverage を変えない、という確認点を pixel test と HMD 評価で共有する。

## IME・キーボード・mouse

既存の `TerminalImeController`、`ImeEditorView`、focus / generation の考え方を共通 frontend として利用する。現在の `ImeTarget` は Wayland の `SurfaceId` を含み、Termux IME 接続も Waypipe の経路を持つため、そのまま native terminal に結び付くとは扱わない。入力先を Wayland text-input と native terminal に区別する adapter を追加し、snapshot と transaction が同じ window・session・activation・input epoch を指すことを検証する。遅延した commit を現在フォーカス中の別ウィンドウへ付け替えない。[E4]

preedit は Quest 側で保持して cursor 付近へ描く。未確定文字を shell の PTY に送って、取消時に backspace で戻す実装にはしない。確定文字だけを一度送信し、composition 更新、取消、確定、focus loss、window close を区別する。入力 method の候補 UI は、その IME / editor が提供する実経路で表示し、配置と HMD 上での可読性を確かめる。Android `InputConnection` が一般的な候補一覧をアプリに渡す API だとは仮定しない。[A1]

端末の表示済み画面は、通常の編集可能文書と同じ surrounding text ではない。shell / TUI の編集状態を推測して全 scrollback を IME へ渡したり、`deleteSurroundingText` を任意の画面位置への破壊的操作へ変換したりしない。確実に所有する composition / local editing buffer の範囲を返し、不明な surrounding は不明として扱う。Android の UTF-16 offset と native の UTF-8 offset / grapheme の対応を明示する。物理キーと IME commit の二重送信も試験対象にする。[A1][E4]

通常入力は terminal core の mode に従った encoder を通す。Ctrl / Alt / Meta、左右 modifier、dead key、repeat、application cursor / keypad mode、paste、必要な keyboard protocol を確認する。`Ctrl+C` のようなアプリ入力と copy command の衝突は既存操作との整合を取る。bracketed paste はアプリが有効にした場合に encoder 側で適用し、IME commit と paste の経路を不用意に混ぜない。[W1][W7]

pointer の ray hit を terminal の行・列と必要な pixel 座標へ変換し、mouse reporting が有効ならアプリへ伝える。ローカル選択へ切り替える操作も設ける。drag selection、double click、wheel、Neovim / tmux 内の mouse 操作、scrollback 閲覧中の入力を検証する。clipboard は既存 coordinator の所有・フォーカス規則に接続し、OSC 52 / hyperlinks 等の遠隔出力から起動する操作も既存 policy に従わせる。

## 端末としての必須機能

| 項目 | 最終形の要件 |
| --- | --- |
| Screen / scrollback | 通常 screen と alternate screen、設定された scrollback 上限、scroll 中の新着出力、clear、cursor の更新を正しく扱う |
| 選択 / copy / paste | 全角の途中・結合文字・ligature を壊さずに選択する。選択した論理文字を取り出し、soft wrap と明示改行を区別する |
| 検索 | scrollback を含めた検索と match 移動。検索を描画 frame の lock 内で長時間実行しない |
| Resize / reflow | 行列数変更で core を resize し、SSH PTY へ rows / cols と必要な pixel 寸法を伝える。copy、選択、検索、scroll 位置の扱いを定義する |
| Sixel | decode した画像の表示、alpha、位置、scroll、消去、alternate screen、resize を実際の renderer で受け入れる |
| 端末互換性 | shell、Neovim、tmux、ANSI color / truecolor、mouse、paste、キー組合せを実アプリで確認する |
| 接続先の識別 | 信頼できる profile / host / session の表示を共通装飾に残す。OSC title はアプリから受信した表示名として区別する |

`Screen` の stable row index や sequence を利用して差分を得られる。選択・検索のアンカーは viewport 上の座標だけでなく、行の識別と論理文字 / grapheme の位置を保持する。ただし reflow / scrollback eviction 後にそれらが自動で正しいとは仮定しない。core の更新前後を基に対応づけるか、維持できない状態を明示して解消する。[W4]

空間内での panel の移動・距離の変更と、terminal の論理行列数の変更を分ける。head pose の変化で毎フレーム PTY resize を送らない。窓の端をドラッグしたときは文字サイズを固定して新しい表示面に収まる行数・列数を求め、その寸法で描き直す。文字の拡大・縮小は設定画面での独立した操作とする。ユーザーが terminal の列数・行数や内容サイズを変えた場合に resize を実行し、ドラッグ中の高頻度イベントは最新状態へ集約する。受理した寸法に sequence を付け、model の resize / reflow と PTY の window-change を同じ順序で進める。SSH へ通知できない状態や、その間に届く旧サイズで描かれた出力も含めて評価する。表示先の再生成でも cell metrics と viewport が一致することを確認する。

Sixel では glyph atlas と画像 cache を分け、画像寸法、decoded bytes、同時数、scrollback に残る量に上限を設ける。上限内の画像を表示できることと、上限超過が無制限の allocation / decode を招かないことを両方確認する。後段の画像 cache 上限だけでは、core 内の一時的な巨大 allocation を防げない。寸法・decoded bytes と入力 command の蓄積上限を decode / allocation 前に適用できるか、フェーズ1の限定した core probe で確認する。必要な hook がなければ adapter または vendor 側を変更し、checked arithmetic と上限超過時の sequence 終端までの処理を確認してから画像対応を有効にする。tmux 内外の Sixel は別の経路なので、それぞれ使用版と設定を残して確認する。upstream の説明が preliminary / incomplete としている箇所は Eidolon の受入結果で範囲を埋める。未検証の Kitty / iTerm2 image protocol は Sixel が動いたことから対応済みとしない。[W5][W6]

画像の総量制限はすべての入力形式に適用する。固定版では [iTerm2 の受信パーサー](https://github.com/wezterm/wezterm/blob/520c8a7daa3a112b63eb8ddf4f32c747c6f23167/wezterm-escape-parser/src/osc.rs#L971-L1001) が画像を Base64 展開する。初版で採用しない iTerm2 / Kitty 画像は入力蓄積・展開の前に識別し、分割受信でも終端まで有界に読み飛ばす。直後の通常文字が表示されることを確認する。固定 fixture の core probe と、任意の SSH 出力を許可する製品経路の受入は別々に記録する。

## lifecycle と運用

panel の surface 再生成、Activity の状態変化、XR focus loss と SSH session の終了を区別する。アプリ process 内で model を保持できる範囲では、surface を再作成して画面を復元する。GL cache が無効になったときは世代を切り替え、失効した texture 参照を再利用しない。window を閉じたら、PTY channel、worker、IME owner、画像 cache、panel を所有順序に沿って回収する。[E2–E4]

ネットワーク切断後も最後の内容と切断表示を残せるようにするが、再接続しただけで失われた PTY が復元されるとは保証しない。復旧後の新しい session と古い scrollback を混同しない。shell を維持する用途では tmux の利用を通常の選択肢として説明する。

性能評価では glyph 描画だけでなく、PTY 受信から parser、snapshot、shaping、upload、frame 提示までの時間を分ける。大量ログ、複数窓、初めて出る日本語、Sixel、cache eviction、resize でボトルネックが変わるためである。既存の可観測性へ terminal ID と集約した計測値を追加し、入力本文、clipboard、秘密情報を通常 log へ記録しない。

## 本格実装フェーズの進め方と受入

PoC の結果を受けて、採用する方式と適用条件を決めてから製品の backend へ組み込む。本格実装では、依存の最小 Android build、core と SSH PTY、文字 renderer、入力と IME、Sixel と互換性、lifecycle と複数窓を順に接続する。最初の実機確認では、既存の foot と並べて専用端末から Quest 内の Termux に接続し、普段のシェルと tmux で入出力・リサイズ・プロンプトの記号を比較する。一度にすべてを実装する必要はなく、各変更を review できる単位の PR にする。これは本格実装フェーズ内の作業順序であり、新しい承認フェーズを増やすものではない。

| 評価 | 確認する結果 |
| --- | --- |
| PoC からの移植 | 選定方式の coverage、`y` の交点、細線・穴、縮小時の見え方と計測を同じ fixture で再現できる |
| 実接続 | Termux と remote Linux に接続し、prompt、出力、入力、resize、正常終了、切断が成立する |
| 日本語・font | 全角、結合文字、濁点、異体字、emoji、Nerd Font 記号、fallback、ligature の cell と cursor が一致する |
| IME | preedit、候補 UI、commit、取消、focus 移動、close、遅延 transaction を確認し、二重確定・別窓への誤送信がない |
| 日常アプリ | Neovim / tmux でキー、paste、mouse、alternate screen、resize、選択・copy が成立する |
| Sixel | direct / tmux 経由、画像 alpha、scroll、消去、resize、容量上限を確認する |
| 複数窓 | native terminal と既存 foot / GUI が同時に動き、装飾から接続先を識別し、入力先を取り違えない |
| 長時間 / 復帰 | 大量ログ、cache の入替え、window 開閉、surface 再生成、切断・再接続で資源と入力所有が回収される |
| Quest での使用感 | 透過背景での文字判読、色の識別、候補 UI、selection を装着して確認し、PoC の性能予算を満たす |

Host test、Android build、Quest の capture、装着評価は別の結果として残す。Sixel と日本語 IME の実用上の未完が残る間は、完成した専用ターミナルとは扱わない。一方、部分的に使える native terminal を opt-in で試し、既存 foot と並べて改善することは妨げない。

## 参照元

- **E1**: [foot 透過の Quest 記録](https://github.com/tin-machine/eidolon-wayland/blob/1f2782f4581a596a25e42d5866512ce26c430482/docs/evidence/experiments/foot-transparency-quest-20261213.md) — Build 265 の観測と未評価項目。
- **E2**: [window model](https://github.com/tin-machine/eidolon-wayland/blob/1f2782f4581a596a25e42d5866512ce26c430482/native/model/src/window.rs) — immutable window snapshot、surface / buffer 座標の現行境界。
- **E3**: [SSH session](https://github.com/tin-machine/eidolon-wayland/blob/1f2782f4581a596a25e42d5866512ce26c430482/native/transport/src/session.rs)、[host key](https://github.com/tin-machine/eidolon-wayland/blob/1f2782f4581a596a25e42d5866512ce26c430482/native/transport/src/host_key.rs) — 既存 transport の所有・認証。
- **E4**: [IME model](https://github.com/tin-machine/eidolon-wayland/blob/1f2782f4581a596a25e42d5866512ce26c430482/native/model/src/ime.rs)、[TerminalImeController](https://github.com/tin-machine/eidolon-wayland/blob/1f2782f4581a596a25e42d5866512ce26c430482/android/app/src/main/java/io/github/tinmachine/eidolon/TerminalImeController.kt)、[Termux IME 接続](https://github.com/tin-machine/eidolon-wayland/blob/1f2782f4581a596a25e42d5866512ce26c430482/native/core/src/termux_ime.rs) — frontend と Wayland 入力先の現行境界。
- **W1**: [`wezterm-term` README](https://github.com/wezterm/wezterm/blob/520c8a7daa3a112b63eb8ddf4f32c747c6f23167/term/README.md) — 提供機能、GUI / PTY 管理を含まないこと。
- **W2**: [`term/Cargo.toml`](https://github.com/wezterm/wezterm/blob/520c8a7daa3a112b63eb8ddf4f32c747c6f23167/term/Cargo.toml) — workspace 依存、feature、license。
- **W3**: [`terminal.rs`](https://github.com/wezterm/wezterm/blob/520c8a7daa3a112b63eb8ddf4f32c747c6f23167/term/src/terminal.rs) — `Terminal`、writer、`advance_bytes`、clipboard / alert hooks。
- **W4**: [`screen.rs`](https://github.com/wezterm/wezterm/blob/520c8a7daa3a112b63eb8ddf4f32c747c6f23167/term/src/screen.rs) — resize、stable row、変更行の API。
- **W5**: [`sixel.rs`](https://github.com/wezterm/wezterm/blob/520c8a7daa3a112b63eb8ddf4f32c747c6f23167/term/src/terminalstate/sixel.rs) — RGBA decode と cell attachment。
- **W6**: [WezTerm escape sequences](https://wezterm.org/escape-sequences.html) — 対応する sequence と画像対応の注記。
- **W7**: [WezTerm key encoding](https://wezterm.org/config/key-encoding.html) — mode と keyboard protocol。
- **W8**: [`config.rs`](https://github.com/wezterm/wezterm/blob/520c8a7daa3a112b63eb8ddf4f32c747c6f23167/term/src/config.rs) — width、normalization、kitty 等の設定。
- **F1**: [HarfBuzz の役割](https://harfbuzz.github.io/what-does-harfbuzz-do.html)、[buffer と文脈](https://harfbuzz.github.io/adding-text-to-the-buffer.html) — shaping と文字列の文脈。
- **F2**: [HarfBuzz COPYING](https://github.com/harfbuzz/harfbuzz/blob/main/COPYING) — 採用版で再確認する license 条件。
- **F3**: [FreeType licenses](https://freetype.org/license) — FTL 等の選択肢と attribution。
- **U1**: [Unicode Standard Annex #29](https://www.unicode.org/reports/tr29/) — grapheme segmentation。
- **A1**: [Android InputConnection](https://developer.android.com/reference/android/view/inputmethod/InputConnection) — composing / commit / surrounding text の API。
