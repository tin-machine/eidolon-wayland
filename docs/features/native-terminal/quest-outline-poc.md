# Quest 3 で内側輪郭を比較する

開発版 Eidolon の操作パネルで **文字輪郭 PoC** を選ぶ。比較窓は既存の foot と同時に開ける。本文をトリガーで押すと、同じ窓で A（通常）→ B（一定幅の内側輪郭）→ C（細い画の芯を保護）を切り替える。グリップで移動できる。下端の操作列で方式、幅、文字サイズ、スクロールを変更できる。HIDE で操作列を隠し、本文を一度押して戻す。

## 起動オプション

Wi-Fi ADB を管理するホストで、照合済みの Quest の transport を `quest_serial` に設定して実行する。次の例は本文の文字を 32 px、文字色を淡い青、内側輪郭を濃紺にする。起動中の窓にも同じコマンドが届き、位置を保ったまま指定した項目だけを更新する。

```sh
adb -s "$quest_serial" shell am start -W --activity-single-top \
  -n io.github.tinmachine.eidolon/.MainActivity \
  -a io.github.tinmachine.eidolon.OUTLINE_POC \
  --ei text_size_px 32 --es text_color C0E8FF --es outline_color 162438 --es mode C
```

| extra | 値 | 初期値 |
| --- | --- | --- |
| `text_size_px`（int） | 8〜96。描画面の px/em。手動設定で、視距離には追従しない | 40 |
| `text_color`（string） | sRGB の6桁 RRGGBB または `ansi`（行ごとの配色） | ansi |
| `outline_color`（string） | sRGB の6桁 RRGGBB または `auto`（文字色に応じた黒/白） | auto |
| `mode`（string） | A / B / C | C |
| `backend`（string） | BITMAP / SDF / MTSDF / STROKER / MORPH | BITMAP |
| `outline_width`（int） | 0 / 1 / 2、40 px/em の atlas 上の px。0 は通常描画 | 1 |
| `scroll`, `dense`, `controls`（bool） | スクロール、横に繰り返す高密度 replay、下端の操作列 | false / false / true |
| `windows`（int） | 1 / 4。独立した描画面で同じ fixture を描く | 1 |
| `operation`（string） | show / verify / close | show |

サイズだけを変える場合は `--ei text_size_px 24`、配色だけを変える場合は `--es text_color FFFFFF --es outline_color 000000` を起動コマンドに渡す。背景 alpha は常に 0。文字色・輪郭色には不透明な色を指定する。別の Activity 起動を挟んだ場合も現在の Eidolon を前面に戻してから比較する。

実機で照合したサイズ・配色と描画時間は[Build 267 の測定記録](../../evidence/experiments/native-terminal-outline-quest-20261213.md)を参照。

## 描画と測定

1024×640 の専用 premultiplied alpha パネルを使う。Utatane Regular v1.2.1 の 116 文字を固定 fixture とし、40 px/em で作った atlas を指定サイズでサンプリングする。BITMAP は元 coverage と半径1・2の円盤収縮、STROKER は FreeType の内側 border、MORPH はシェーダーで近傍を読む。SDF は MTSDF の true distance、MTSDF は外周に RGB の中央値を使う。C は保護 mask の分だけ前景色を戻す。いずれも幅 0、または A で元の外形と色に戻る。SDF 単独の最小テクスチャ容量、任意文字の実行時 shaping や cache 回収はこの固定 fixture の測定範囲外。

`--es operation verify` は5方式それぞれの A/B/C で、実機の GL 描画面から本文領域を読み戻し、設定に戻る。実験中に許容する条件は、空白の色と alpha が 0、AA 画素が存在し、同じ方式内で本文 alpha の CRC が一致すること。輪郭幅と色に差がある設定では RGB の変化も確認する。スクロール中、GL_EXT_disjoint_timer_query が利用できる場合は本文 draw の GPU 時間を非同期で取得し、disjoint 区間を破棄する。CPU 側の描画・swap 経過時間、GPU 計測の有無と atlas 読込み時間は `adb -s "$quest_serial" logcat -s EidolonOutline:I` に出る。通常の描画に画素読戻しを含めない。装着評価と最終選定には[評価票](poc-evaluation-template.md)を使う。

画素検証の完了後に単窓のログを保存し、以下で最終回の15件を照合できる。文字色と輪郭色が異なる試験には明暗差のある配色を使う。両色が同じ場合、または輪郭幅 0 の試験には `--same-color` を付ける。

```sh
adb -s "$quest_serial" logcat -d -v raw -s EidolonOutline:I > outline-run.log
python3 probes/native-terminal/check_readback.py outline-run.log
```

## 再生成と端末コアの確認

`probes/native-terminal/generate_atlas.py FONT MSDF_ATLAS_GEN OUTPUT` は Python 3、Pillow、numpy、C コンパイラ、pkg-config、FreeType、msdf-atlas-gen v1.4 を使う。FONT は Utatane v1.2.1 の Utatane-Regular.ttf。生成先は `android/app/src/debug/assets/terminal-outline`。atlas は APK に収録し、Quest での初回 upload とホストでの atlas 生成は個別に測る。

端末コアの probe は WezTerm の固定 commit `520c8a7daa3a112b63eb8ddf4f32c747c6f23167` の作業用コピーに `probes/native-terminal/core_probe.rs` を `term/examples/eidolon_probe.rs` として置く。Android NDK の arm64/API 34 linker と C コンパイラを設定し、`cargo build --locked --target aarch64-linux-android -p wezterm-term --example eidolon_probe` で生成した実行ファイルを開発用 Quest で実行する。固定した VT 文字列と小さい Sixel のセル付着を確認する。この probe に SSH 入力は接続しない。製品で有効にする前に[送信・機能応答・画像制限の試験](native-terminal-detailed-design-20261213.md)を行う。
