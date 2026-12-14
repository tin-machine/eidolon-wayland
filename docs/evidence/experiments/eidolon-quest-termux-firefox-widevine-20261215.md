# Quest 3 の Widevine 再生調査 — Termux の Firefox・Chromium と Quest Browser

2026年12月15日、Eidolon Build 271 から起動した Termux 版 Firefox 161.0（aarch64）で確認した。普段使いのプロファイルでは DRM の再生許可がすでに有効だった。同じ作品の通常版は再生でき、Widevine 版はプレーヤーのエラー 6001 で停止した。

## 確認手順

1. Eidolon のアプリ一覧で「このQuestのTermux」の「Firefox (Termux)」を起動する。
2. Firefox のアドレスバーで `about:config` を開き、`media.eme.enabled` の値を確認する。`true` は DRM 再生の許可を表す。今回のパッケージでは `browser.eme.ui.enabled` の既定値が `false` のため、設定画面で DRM のチェックボックスが見えないことがある。[Mozilla の DRM 設定案内](https://support.mozilla.org/ja/kb/enable-drm)
3. Shaka Player のデモで「Angel One (multicodec, multilingual)」を再生する。次に「Angel One (multicodec, multilingual, Widevine)」を選び、同じブラウザーで再生する。Widevine の動作確認には後者を使う。[Shaka Player デモ](https://shaka-player-demo.appspot.com/demo/)

## 実機で得た結果

検証には Shaka Player 5.3.8 と公式デモの DASH 配信を使った。通常版、Widevine 版ともに配信情報（MPD）の取得に成功した。[公式サンプルの定義](https://github.com/shaka-project/shaka-player/blob/v5.3.8/demo/common/assets.js)

| 確認項目 | 普段使いのプロファイル | DRM を明示的に許可した一時プロファイル |
| --- | --- | --- |
| 通常版の動画 | 再生時刻が2秒以上進み、複数フレームを描画 | 同左 |
| Widevine の利用要求（MP4/H.264 と WebM/VP9） | 両方とも `NotSupportedError` | 同左 |
| Widevine 版の動画 | エラー 6001 | 同左 |

エラー 6001 は、ブラウザーが要求された DRM の構成を提供できなかったことを表す。今回の普段使いのプロファイルに Widevine CDM は入っていなかった。Firefox に同梱された Widevine 配布表の Linux 用バイナリは x86-64 向けだった。[Shaka Player のエラー定義](https://github.com/shaka-project/shaka-player/blob/v5.3.8/lib/util/error.js)

## Raspberry Pi で使えた手順の適用条件

ARM64 Gentoo の Raspberry Pi で使われた Asahi Linux のインストーラーは、glibc 2.36 以降を要求する。今回の Termux 版 Firefox は Android の Bionic とリンクしている。CPU が同じ ARM64 でも、このインストーラーを既存の Termux 版 Firefox にそのまま適用して再生する手順は成立しない。[使用された版の前提条件](https://github.com/AsahiLinux/widevine-installer/blob/eab8c668ad3f9db27a444ee1f94b82d8f3ab5336/README.md)・[Termux の実行環境](https://github.com/termux/termux-packages/wiki/Termux-execution-environment)

## Termux 版 Chromium でも試した結果

Build 271 のランチャーに登録された Chromium 158.0.8127.88（aarch64、Wayland）を普段のプロファイルで起動した。Shaka Player 5.3.8 の Angel One を同じ端末で比較した。

| 方式 | 実機の結果 |
| --- | --- |
| 通常版 | 再生時刻が 2.23 秒進み、59 フレーム |
| ClearKey | ライセンスを受信し、2.22 秒・59 フレーム。選択された鍵方式は `org.w3.clearkey` |
| Widevine | MPD の取得に成功。MP4/H.264・WebM/VP9 とも鍵方式の要求で `NotSupportedError`。プレーヤーは 6001 |

これで通常のデコードと別の暗号化方式は動作すると分かった。調べた Chromium のインストール先に Widevine CDM は見つからなかった。Android 版 Chromium のソースには OS の MediaDrm に Widevine を登録する経路があるが、Termux のデスクトップ版はこの実機でその鍵方式を提供できなかった。ブラウザーの入れ替えだけでは解決しなかった。[Chromium の Android CDM 登録](https://chromium.googlesource.com/chromium/src/+/main/components/cdm/common/android_cdm_registration.cc)

## Firefox の改修案と工数がかかる理由

既存の Termux 版 Firefox と Eidolon の Wayland 窓を維持する場合、検討した案は Quest OS の Widevine を Android の MediaDrm 経由で使うこと。Widevine CDM は Google が配布するバイナリで、Firefox のソースを再ビルドするだけでは生成できない。Gecko の Android 版には MediaDrm を呼ぶコードがあり、デスクトップ版とはビルド条件とプロセス構成が異なる。[Mozilla の Widevine 説明](https://support.mozilla.org/ja/kb/enable-drm)・[Gecko の鍵方式選択](https://github.com/mozilla/gecko-dev/blob/master/dom/media/eme/MediaKeySystemAccess.cpp)・[GeckoView のプロセス構成](https://firefox-source-docs.mozilla.org/mobile/android/geckoview/contributor/geckoview-architecture.html)

1. 小さな Android アプリで公開テスト動画の鍵セッション、ライセンス応答、デコード、保護された出力先の要件を確認する。
2. Termux 版 Gecko からその経路を呼ぶ仕組みを設計する。鍵の要求と応答に加え、暗号化された映像をデコーダーへ渡し、必要な保護を満たす出力先を用意できるかを判断する。
3. Termux の Firefox を変更してビルドし、Quest で再生・停止・復帰を試す。時間がかかる主因はブラウザーの再ビルドと、複数プロセス・映像出力をまたぐ実機検証の反復。この案の実装・所要時間の実測は未実施。

## Quest Browser を scrcpy で Eidolon の窓に映す案

既存の「Quest Browser で開く」では実機の Eidolon は XR 入力フォーカスを失い、戻ると再取得した。記事の ScrcpyForAndroid は別の Android 端末の画面を Quest の Android アプリに映す構成。今回評価するのは、同じ Quest 上の Termux で scrcpy クライアントを動かし、Quest Browser 用の独立した仮想ディスプレイを Eidolon に表示する構成。[記事の該当手順](https://qiita.com/legokichi/items/66975c203aebb5a4121c#quest3-から-android-を操作する方法)・[scrcpy のアプリ起動](https://github.com/Genymobile/scrcpy/blob/master/doc/device.md#start-android-app)

実機では順に、仮想ディスプレイの作成、Quest Browser が実際に割り当てられたディスプレイ、Eidolon の XR フォーカス、受信窓の画面と入力を確認する。動画は同じ作品の通常版を対照にし、Widevine 版の鍵・ライセンス・再生時刻・フレームの進行と、受信窓に動画の絵が届くかを別々に判定する。Android の保護された映像は通常の画面転送で空白になり得る。[Android の保護画面](https://developer.android.com/reference/android/view/Display#FLAG_SECURE)

### 実機で判明した表示先と再生結果

Quest 3（Android 14、Eidolon Build 271）に Termux パッケージの scrcpy 5.1 と SDL 3.4.22 を導入した。再生元は実機にある Meta Quest Browser（`com.oculus.browser`）。Android 版 Google Chrome（`com.android.chrome`）はこの端末に入っていなかった。検証ではログイン不要の公開サンプルを使い、音声転送は無効にした。

| 確認対象 | 観測結果 |
| --- | --- |
| Quest Browser 自身の再生 | 通常版は 2.07 秒・54 フレーム。Widevine 版はライセンス応答を受け、`com.widevine.alpha` を選び、2.22 秒・60 フレーム。別の試行でも 2.24 秒・59 フレーム |
| 通常の Android アプリによる対照 | 同じ Termux 版 scrcpy の仮想画面に Android アプリの `com.termux/.app.TermuxActivity` を開くと、クライアントは 960 × 640 のテクスチャを作成。録画をデコードして 14.79 秒・60 フレームを確認。この間 Eidolon は `FOCUSED` を維持した |
| ブラウザーの起動先 | scrcpy が 960 × 640 の仮想ディスプレイを作成。`--start-app=com.oculus.browser` のほか、ディスプレイ ID を指定してサンプル URL を開いた。`am start -W` は成功を返したが、最終的な `com.oculus.browser/.BrowserActivity` の窓を Android が載せたのはディスプレイ 0 だった |
| Eidolon 内の独立した窓 | Quest 上の Termux で scrcpy クライアントを起動し、既存の Eidolon ワークスペースの Wayland ソケットに接続。Quest Browser が前面になった試行では XR 状態は `VISIBLE`。ブラウザーだけを起動した仮想画面の録画には最初の映像ヘッダーも届かず、0 バイトで終了。ブラウザーの通常ページの表示・クリック・スクロールは確認できなかった |
| 映像が届いている仮想画面を再利用 | Android 版 Termux が仮想画面に表示され、Eidolon が `FOCUSED` のまま同じ画面番号でブラウザーに URL を送った。受理後も WindowManager 上の配置は Termux が仮想画面、`BrowserActivity` が 0 のまま。既に映っている画面にもブラウザーは移らなかった |
| ディスプレイ 0 のミラー | PC 側の scrcpy で 1280 × 684、約 40 秒の映像を取得。テストページでは再生方式ごとに動画の枠を紫・緑・水色に変えた。ブラウザー側でページの表示と再生を確認したが、録画を毎秒抽出しても各色の枠を識別できなかった |

この構成には、ブラウザーが再生できることと、その絵が Eidolon の窓に届くことの間に表示先の問題がある。通常版のページも仮想画面に届いていないので、Widevine 動画の部分だけが黒くなるかは判定できない。配信サービスごとの端末認証・再生画質も今回の公開サンプルの対象外。

端末自身からの初回 ADB 認証は試験中に成立せず、PC を外した状態での起動は未確認。試験用のタブとプロセス、ADB 転送を片付け、Quest の境界が有効、Eidolon が `FOCUSED` に戻ったことを確認した。Termux には scrcpy を導入した状態で引き継いだ。

### 同じ検証を再開するには

1. Termux で `scrcpy --version` と `adb version` を個別に確認する。今回の `android-tools 37.0.1` はこの Quest で `adb version` の段階で C++ ランタイムの再帰初期化エラーを出して終了した。記事の ScrcpyForAndroid v1.7.0 APK に同梱の ARM64 版 adb 34 は起動し、端末自身への接続は初回のデバッグ承認を要求した。[ScrcpyForAndroid の配布物](https://github.com/zwc456baby/ScrcpyForAndroid/releases/tag/v1.7.0)
2. 単体で再試験する場合は、Termux から接続した対象が `adb -s 127.0.0.1:5555 get-state` で `device` になることを確認する。スリープや再起動後の ADB 設定は[実機の事前確認](../../development/quest-development-preflight.md)に従う。今回の別経路では認証済み Ubuntu ホストの ADB で接続を準備し、映像接続を同ホスト経由で同じ Quest の Termux クライアントに戻した。PC 側受信による録画とも比較した。
3. Eidolon の Termux 窓で、同じ Wayland 環境を引き継いで以下を実行する。仮想画面の番号は起動ごとに取得する。ブラウザーの起動ログだけで成功とせず、`dumpsys window windows` で `BrowserActivity` の `mDisplayId` を照合する。

   ```sh
   SDL_VIDEODRIVER=wayland scrcpy -s 127.0.0.1:5555 \
     --new-display=960x640/180 --start-app=com.oculus.browser --no-audio
   ```

4. 通常ページが正しい窓に映った場合は、Eidolon の端末と並べてクリック・スクロールを試す。その後に同じサンプルの通常版と Widevine 版を切り替え、ブラウザー側の再生時刻・フレーム数と、受信窓で実際に見える絵を照合する。
